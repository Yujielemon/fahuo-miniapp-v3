package com.jiejie.fahuo.app.integration;

import com.jiejie.fahuo.app.bootstrap.AuthBootstrapRunner;
import com.jiejie.fahuo.auth.dto.LoginRequest;
import com.jiejie.fahuo.auth.service.AuthService;
import com.jiejie.fahuo.auth.service.JwtTokenService;
import com.jiejie.fahuo.common.exception.BusinessException;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.Base64;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * C 批 #8：退出登录注销整个会话族。
 * accessToken 已过期时凭旧 refreshToken 退出，并发刷新签发的后继令牌
 * 也必须失效；同一员工其他设备的会话族不受影响。
 */
@Testcontainers(disabledWithoutDocker = true)
class AuthLogoutSessionFamilyTest {
    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4")
            .withDatabaseName("fahuo_test").withUsername("test").withPassword("test")
            .withEnv("MYSQL_ROOT_HOST", "%");

    private record Fixture(JdbcTemplate jdbc, TransactionTemplate tx, AuthService auth) {}

    private Fixture fixture() {
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword()));
        Flyway.configure().dataSource(jdbc.getDataSource())
                .locations("classpath:db/migration")
                .cleanDisabled(false)
                .load()
                .clean();
        Flyway.configure().dataSource(jdbc.getDataSource())
                .locations("classpath:db/migration")
                .load()
                .migrate();
        var encoder = new BCryptPasswordEncoder();
        var tx = new TransactionTemplate(new DataSourceTransactionManager(jdbc.getDataSource()));
        tx.executeWithoutResult(s -> new AuthBootstrapRunner(jdbc, encoder,
                "logout-test", "退出测试", "root-admin", "Test-Only-Password-123", "管理员")
                .run(new DefaultApplicationArguments(new String[0])));
        var jwt = new JwtTokenService(
                Base64.getEncoder().encodeToString(new byte[32]), "logout-test", 15, 7);
        return new Fixture(jdbc, tx, new AuthService(jdbc, encoder, jwt));
    }

    private com.jiejie.fahuo.auth.dto.AuthTokenResponse login(Fixture f) {
        return f.auth().login(new LoginRequest("logout-test", "root-admin", "Test-Only-Password-123"), null, null);
    }

    private com.jiejie.fahuo.auth.dto.AuthTokenResponse refresh(Fixture f, String token) {
        return f.tx().execute(s -> f.auth().refresh(token, null, null));
    }

    @Test
    void logoutWithOldTokenRevokesSuccessorButNotOtherDevice() {
        Fixture f = fixture();
        var device1 = login(f);
        var successor = refresh(f, device1.refreshToken());
        var device2 = login(f);

        // accessToken 已过期的退出：principal 为空，凭旧 refreshToken 注销整族
        f.tx().executeWithoutResult(s -> f.auth().logout(device1.refreshToken(), null));

        assertThrows(BusinessException.class, () -> refresh(f, successor.refreshToken()),
                "并发刷新产生的后继令牌必须随退出失效");
        assertThrows(BusinessException.class, () -> refresh(f, device1.refreshToken()));
        // 其他设备会话族不受影响，仍可刷新
        assertNotNull(refresh(f, device2.refreshToken()).refreshToken());
    }

    @Test
    void logoutWithPrincipalMismatchDoesNotRevoke() {
        Fixture f = fixture();
        var device1 = login(f);
        long staffId = f.jdbc().queryForObject(
                "SELECT id FROM sys_staff WHERE username='root-admin'", Long.class);
        f.tx().executeWithoutResult(s -> f.auth().logout(device1.refreshToken(), staffId + 99999));
        assertNotNull(refresh(f, device1.refreshToken()).refreshToken(),
                "主体不匹配时不得注销他人会话");
    }

    @Test
    void concurrentRefreshAndLogoutLeaveNoValidSuccessor() throws Exception {
        Fixture f = fixture();
        var otherDevice = login(f);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < 8; round++) {
                var session = login(f);
                CountDownLatch start = new CountDownLatch(1);
                Callable<String> doRefresh = () -> {
                    start.await();
                    try {
                        return refresh(f, session.refreshToken()).refreshToken();
                    } catch (BusinessException e) {
                        return null;
                    }
                };
                Callable<Void> doLogout = () -> {
                    start.await();
                    f.tx().executeWithoutResult(s -> f.auth().logout(session.refreshToken(), null));
                    return null;
                };
                Future<String> refreshFuture = pool.submit(doRefresh);
                Future<Void> logoutFuture = pool.submit(doLogout);
                start.countDown();
                String successor = refreshFuture.get(30, TimeUnit.SECONDS);
                logoutFuture.get(30, TimeUnit.SECONDS);
                if (successor != null) {
                    assertThrows(BusinessException.class, () -> refresh(f, successor),
                            "第 " + round + " 轮：退出后后继令牌仍有效");
                }
                assertThrows(BusinessException.class, () -> refresh(f, session.refreshToken()));
            }
        } finally {
            pool.shutdownNow();
        }
        // 全程其他设备不受影响
        assertNotNull(refresh(f, otherDevice.refreshToken()).refreshToken());
    }
}
