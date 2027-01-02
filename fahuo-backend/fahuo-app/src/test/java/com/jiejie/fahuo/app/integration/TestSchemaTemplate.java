package com.jiejie.fahuo.app.integration;

import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.MySQLContainer;

import java.net.URI;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Migrate once per Testcontainer; restore seed snapshot per test.
 * Safety: only the exact running container passed in (id+host+port+db+user
 * verified against the live connection before any destructive write). */
final class TestSchemaTemplate {
    private record Snapshot(MySQLContainer<?> container, String historyFingerprint, Map<String, List<Object[]>> rows,
                            Map<String, List<String>> columns) {}
    private static final Map<String, Snapshot> SNAPSHOTS = new ConcurrentHashMap<>();
    private TestSchemaTemplate() {}

    static synchronized void reset(MySQLContainer<?> container, JdbcTemplate jdbc) {
        reset(container, jdbc, null);
    }

    // faultHookForTest runs inside restore after FK checks are disabled;
    // used only by TestSchemaTemplateTest to prove same-session recovery.
    static synchronized void reset(MySQLContainer<?> container, JdbcTemplate jdbc,
                                   Runnable faultHookForTest) {
        SNAPSHOTS.entrySet().removeIf(e -> !e.getValue().container().isRunning());
        String key = validate(container, jdbc);
        Snapshot snap = SNAPSHOTS.get(key);
        if (snap != null && !historyExists(jdbc)) {
            SNAPSHOTS.remove(key);
            throw new IllegalStateException(
                    "Flyway history table lost while snapshot exists; refusing reset (possible pollution)");
        }
        if (snap == null) {
            Flyway.configure().dataSource(jdbc.getDataSource())
                    .locations("classpath:db/migration").cleanDisabled(false).load().clean();
            Flyway.configure().dataSource(jdbc.getDataSource())
                    .locations("classpath:db/migration").load().migrate();
            snap = takeSnapshot(container, jdbc);
            SNAPSHOTS.put(key, snap);
            return;
        }
        if (!snap.historyFingerprint().equals(historyFingerprint(jdbc))) {
            SNAPSHOTS.remove(key);
            throw new IllegalStateException("Flyway history diverged from snapshot; refusing restore");
        }
        try {
            restore(jdbc, snap, faultHookForTest);
            verifySeeds(jdbc, snap);
        } catch (RuntimeException e) {
            SNAPSHOTS.remove(key);
            throw e;
        }
    }

    private static String validate(MySQLContainer<?> c, JdbcTemplate jdbc) {
        if (c == null || !c.isRunning() || c.getContainerId() == null)
            throw new IllegalStateException("Refusing reset: container not running");
        String expectedDb = c.getDatabaseName();
        String hostPort = c.getHost() + ":" + c.getMappedPort(3306);
        return jdbc.execute((Connection conn) -> {
            String user = conn.getMetaData().getUserName();
            String db;
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery("SELECT DATABASE()")) {
                rs.next(); db = rs.getString(1);
            }
            URI uri;
            try {
                uri = URI.create(conn.getMetaData().getURL().substring("jdbc:".length()));
            } catch (Exception e) {
                throw new IllegalStateException("Refusing reset: unparseable connection endpoint, expected "
                        + hostPort + "/" + expectedDb);
            }
            String actualHostPort = uri.getHost() + ":" + uri.getPort();
            String actualDb = uri.getPath() == null ? "" : uri.getPath().replaceFirst("^/", "");
            if (!expectedDb.equals(db) || !expectedDb.equals(actualDb)
                    || !hostPort.equals(actualHostPort)
                    || !(user.equals(c.getUsername()) || user.startsWith(c.getUsername() + "@")))
                throw new IllegalStateException("Refusing reset: connection does not match container "
                        + hostPort + "/" + expectedDb);
            return c.getContainerId() + "@" + hostPort + "/" + expectedDb;
        });
    }

    private static boolean historyExists(JdbcTemplate jdbc) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.TABLES "
                + "WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='flyway_schema_history'", Integer.class);
        return n != null && n > 0;
    }

    private static String historyFingerprint(JdbcTemplate jdbc) {
        List<String> parts = jdbc.query("SELECT version,checksum,success FROM flyway_schema_history ORDER BY installed_rank",
                (rs, i) -> rs.getString(1) + ":" + rs.getString(2) + ":" + rs.getInt(3));
        if (parts.isEmpty() || parts.stream().anyMatch(p -> p.endsWith(":0")))
            throw new IllegalStateException("Flyway history missing or has failures");
        return String.join("|", parts);
    }

    private static Snapshot takeSnapshot(MySQLContainer<?> container, JdbcTemplate jdbc) {
        Map<String, List<Object[]>> rows = new LinkedHashMap<>();
        Map<String, List<String>> columns = new LinkedHashMap<>();
        jdbc.execute((Connection conn) -> {
            try (Statement st = conn.createStatement()) {
                for (String table : tables(st)) {
                    if (table.equals("flyway_schema_history")) continue;
                    try (ResultSet rs = st.executeQuery("SELECT * FROM `" + table + "`")) {
                        int n = rs.getMetaData().getColumnCount();
                        List<String> cols = new ArrayList<>();
                        for (int i = 1; i <= n; i++) cols.add(rs.getMetaData().getColumnLabel(i));
                        List<Object[]> tr = new ArrayList<>();
                        while (rs.next()) {
                            Object[] row = new Object[n];
                            for (int i = 1; i <= n; i++) row[i - 1] = rs.getObject(i);
                            tr.add(row);
                        }
                        if (!tr.isEmpty()) { rows.put(table, tr); columns.put(table, cols); }
                    }
                }
            }
            return null;
        });
        return new Snapshot(container, historyFingerprint(jdbc), rows, columns);
    }

    private static void verifySeeds(JdbcTemplate jdbc, Snapshot snap) {
        snap.rows().forEach((table, rows) -> {
            Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM `" + table + "`", Integer.class);
            if (n == null || n != rows.size())
                throw new IllegalStateException("Seed count mismatch " + table);
        });
    }

    private static void restore(JdbcTemplate jdbc, Snapshot snap, Runnable faultHookForTest) {
        jdbc.execute((Connection conn) -> {
            try (Statement st = conn.createStatement()) {
                int originalFk;
                try (ResultSet rs = st.executeQuery("SELECT @@SESSION.foreign_key_checks")) {
                    rs.next(); originalFk = rs.getInt(1);
                }
                RuntimeException failure = null;
                try {
                    st.execute("SET FOREIGN_KEY_CHECKS = 0");
                    if (faultHookForTest != null) faultHookForTest.run();
                    for (String table : tables(st)) {
                        if (!table.equals("flyway_schema_history"))
                            st.execute("TRUNCATE TABLE `" + table + "`");
                    }
                    for (Map.Entry<String, List<Object[]>> e : snap.rows().entrySet()) {
                        List<String> cols = snap.columns().get(e.getKey());
                        String sql = "INSERT INTO `" + e.getKey() + "` (`"
                                + String.join("`,`", cols) + "`) VALUES ("
                                + String.join(",", java.util.Collections.nCopies(cols.size(), "?")) + ")";
                        try (PreparedStatement ps = conn.prepareStatement(sql)) {
                            for (Object[] row : e.getValue()) {
                                for (int i = 0; i < row.length; i++) ps.setObject(i + 1, row[i]);
                                ps.addBatch();
                            }
                            ps.executeBatch();
                        }
                    }
                } catch (Exception e) {
                    failure = new IllegalStateException("Restore failed", e);
                } finally {
                    try { st.execute("SET FOREIGN_KEY_CHECKS = " + originalFk); }
                    catch (Exception e) {
                        if (failure == null) failure = new IllegalStateException("FK restore failed", e);
                        else failure.addSuppressed(e);
                    }
                }
                if (failure != null) throw failure;
            }
            return null;
        });
    }

    private static List<String> tables(Statement st) throws java.sql.SQLException {
        List<String> names = new ArrayList<>();
        try (ResultSet rs = st.executeQuery("SELECT TABLE_NAME FROM information_schema.TABLES "
                + "WHERE TABLE_SCHEMA=DATABASE() AND TABLE_TYPE='BASE TABLE'")) {
            while (rs.next()) names.add(rs.getString(1));
        }
        return names;
    }
}
