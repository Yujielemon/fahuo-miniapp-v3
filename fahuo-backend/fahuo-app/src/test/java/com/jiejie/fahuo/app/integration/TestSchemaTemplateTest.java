package com.jiejie.fahuo.app.integration;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.junit.jupiter.api.Assertions.*;

@Testcontainers
class TestSchemaTemplateTest {
    @Container
    static final MySQLContainer<?> A = new MySQLContainer<>("mysql:8.4")
            .withDatabaseName("fahuo_test").withUsername("test").withPassword("test")
            .withCommand("--innodb-use-native-aio=0")
            .withTmpFs(java.util.Map.of("/var/lib/mysql", "rw,noexec,nosuid,size=4g"));
    @Container
    static final MySQLContainer<?> B = new MySQLContainer<>("mysql:8.4")
            .withDatabaseName("fahuo_test").withUsername("test").withPassword("test")
            .withCommand("--innodb-use-native-aio=0")
            .withTmpFs(java.util.Map.of("/var/lib/mysql", "rw,noexec,nosuid,size=4g"));

    private JdbcTemplate jdbc(MySQLContainer<?> c) {
        return new JdbcTemplate(new DriverManagerDataSource(c.getJdbcUrl(), c.getUsername(), c.getPassword()));
    }

    @Test
    void twoSameNameContainersInterleavedAndMismatchRejected() {
        JdbcTemplate a = jdbc(A), b = jdbc(B);
        TestSchemaTemplate.reset(A, a);
        TestSchemaTemplate.reset(B, b);
        a.update("INSERT INTO sys_merchant(merchant_code,merchant_name) VALUES('a-only','A')");
        b.update("INSERT INTO sys_merchant(merchant_code,merchant_name) VALUES('b-only','B')");
        TestSchemaTemplate.reset(B, b);
        b.update("INSERT INTO sys_merchant(merchant_code,merchant_name) VALUES('b-only','B')");
        assertEquals(0, b.queryForObject(
                "SELECT COUNT(*) FROM sys_merchant WHERE merchant_code='a-only'", Integer.class));
        // Mismatched container/connection rejected before destructive write.
        assertThrows(IllegalStateException.class, () -> TestSchemaTemplate.reset(A, b));
        assertEquals(1, a.queryForObject(
                "SELECT COUNT(*) FROM sys_merchant WHERE merchant_code='a-only'", Integer.class));
        assertEquals(1, b.queryForObject(
                "SELECT COUNT(*) FROM sys_merchant WHERE merchant_code='b-only'", Integer.class));
        // Insert+delete to empty, then reset: auto-increment back to fresh state.
        TestSchemaTemplate.reset(A, a);
        a.update("INSERT INTO sys_merchant(merchant_code,merchant_name) VALUES('tmp','T')");
        long id1 = a.queryForObject("SELECT id FROM sys_merchant WHERE merchant_code='tmp'", Long.class);
        a.update("DELETE FROM sys_merchant WHERE merchant_code='tmp'");
        TestSchemaTemplate.reset(A, a);
        a.update("INSERT INTO sys_merchant(merchant_code,merchant_name) VALUES('tmp2','T')");
        long id2 = a.queryForObject("SELECT id FROM sys_merchant WHERE merchant_code='tmp2'", Long.class);
        assertEquals(id1, id2);
        // Unique constraint still enforced after restore.
        assertThrows(DuplicateKeyException.class, () -> a.update(
                "INSERT INTO sys_merchant(merchant_code,merchant_name) VALUES('tmp2','dup')"));
        // Same-session fault injection: restore fails after FK disabled;
        // the SAME connection must get its original FK state back (both 1 and 0),
        // the failed snapshot must be evicted so the next reset re-migrates cleanly.
        for (int fk : new int[]{1, 0}) {
            SingleConnectionDataSource ds = new SingleConnectionDataSource(
                    A.getJdbcUrl(), A.getUsername(), A.getPassword(), true);
            JdbcTemplate same = new JdbcTemplate(ds);
            TestSchemaTemplate.reset(A, same);
            same.update("INSERT INTO sys_merchant(merchant_code,merchant_name) VALUES('keep','K')");
            same.execute("SET FOREIGN_KEY_CHECKS = " + fk);
            IllegalStateException ex = assertThrows(IllegalStateException.class, () ->
                    TestSchemaTemplate.reset(A, same,
                            () -> { throw new IllegalStateException("injected"); }));
            assertTrue(ex.getMessage().contains("Restore failed"));
            assertEquals(fk, same.queryForObject(
                    "SELECT @@SESSION.foreign_key_checks", Integer.class));
            same.execute("SET FOREIGN_KEY_CHECKS = 1");
            TestSchemaTemplate.reset(A, same); // evicted snapshot -> clean+migrate
            assertEquals(0, same.queryForObject(
                    "SELECT COUNT(*) FROM sys_merchant WHERE merchant_code='keep'", Integer.class));
            ds.destroy();
        }
        // History table lost while snapshot exists: refuse, do not silently clean.
        TestSchemaTemplate.reset(B, b);
        b.update("INSERT INTO sys_merchant(merchant_code,merchant_name) VALUES('b-keep','B')");
        b.execute("DROP TABLE flyway_schema_history");
        IllegalStateException hex = assertThrows(IllegalStateException.class,
                () -> TestSchemaTemplate.reset(B, b));
        assertTrue(hex.getMessage().contains("history table lost"));
        assertEquals(1, b.queryForObject(
                "SELECT COUNT(*) FROM sys_merchant WHERE merchant_code='b-keep'", Integer.class));
        TestSchemaTemplate.reset(B, b); // snapshot evicted -> clean+migrate recovers
        assertEquals(0, b.queryForObject(
                "SELECT COUNT(*) FROM sys_merchant WHERE merchant_code='b-keep'", Integer.class));
    }
}
