package com.jiejie.fahuo.app.integration;

import com.jiejie.fahuo.app.service.ConsumerAddressService;
import com.jiejie.fahuo.app.service.ConsumerAddressService.AddressCommand;
import com.jiejie.fahuo.auth.model.ConsumerPrincipal;
import com.jiejie.fahuo.common.exception.BusinessException;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Mini-program P1 address fixes: P1-2 cancelling the default address in the
 * edit form must take effect, P1-3 duplicate addresses are rejected.
 * Docker is mandatory (no disabledWithoutDocker) so the CI gate can assert
 * these tests actually ran.
 */
@Testcontainers
class ConsumerAddressP1Test {
    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4")
            .withDatabaseName("fahuo_test").withUsername("test").withPassword("test")
            .withEnv("MYSQL_ROOT_HOST", "%");

    private record Fixture(JdbcTemplate jdbc, ConsumerAddressService addresses,
                           ConsumerPrincipal principal, TransactionTemplate tx) {}

    private Fixture fixture() {
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword()));
        Flyway.configure().dataSource(jdbc.getDataSource())
                .locations("classpath:db/migration")
                .cleanDisabled(false)
                .load()
                .clean();
        Flyway.configure().dataSource(jdbc.getDataSource())
                .locations("classpath:db/migration").load().migrate();
        jdbc.update("INSERT INTO sys_merchant(merchant_code,merchant_name) VALUES('addr-p1-test','地址P1测试商家')");
        Long merchantId = jdbc.queryForObject(
                "SELECT id FROM sys_merchant WHERE merchant_code='addr-p1-test'", Long.class);
        jdbc.update("""
                INSERT INTO customer(merchant_id,customer_no,wx_openid,display_name,status)
                VALUES(?,'addr-p1-buyer','addr-p1-openid','地址P1买家',1)
                """, merchantId);
        Long customerId = jdbc.queryForObject(
                "SELECT id FROM customer WHERE merchant_id=? AND wx_openid='addr-p1-openid'",
                Long.class, merchantId);
        return new Fixture(jdbc, new ConsumerAddressService(jdbc, "addr-p1-test"),
                new ConsumerPrincipal(customerId, merchantId, "addr-p1-buyer"),
                new TransactionTemplate(new DataSourceTransactionManager(jdbc.getDataSource())));
    }

    private AddressCommand command(String detail, boolean isDefault) {
        return new AddressCommand("张三", "13800138000", "山东省", "济南市", "历下区",
                detail, null, isDefault);
    }

    @Test
    void cancellingDefaultInEditFormTakesEffect() {
        Fixture f = fixture();
        var first = f.tx().execute(s -> f.addresses().create(f.principal(),
                command("泉城路1号", true)));
        var second = f.tx().execute(s -> f.addresses().create(f.principal(),
                command("泉城路2号", false)));
        assertTrue(first.isDefault());
        assertFalse(second.isDefault());

        var cancelled = f.tx().execute(s -> f.addresses().update(f.principal(), first.id(),
                command("泉城路1号", false)));
        assertFalse(cancelled.isDefault());
        assertEquals(0, f.jdbc().queryForObject("""
                SELECT COUNT(*) FROM customer_address
                WHERE merchant_id=? AND customer_id=? AND is_default=1
                """, Integer.class, f.principal().merchantId(), f.principal().customerId()));

        // Setting a default again still clears the previous one.
        var promoted = f.tx().execute(s -> f.addresses().update(f.principal(), second.id(),
                command("泉城路2号", true)));
        assertTrue(promoted.isDefault());
        assertEquals(1, f.jdbc().queryForObject("""
                SELECT COUNT(*) FROM customer_address
                WHERE merchant_id=? AND customer_id=? AND is_default=1
                """, Integer.class, f.principal().merchantId(), f.principal().customerId()));
    }

    @Test
    void duplicateCreateIsRejectedEvenWithFormattingDifferences() {
        Fixture f = fixture();
        f.tx().execute(s -> f.addresses().create(f.principal(), command("泉城路 1 号", true)));

        BusinessException error = assertThrows(BusinessException.class, () ->
                f.tx().execute(s -> f.addresses().create(f.principal(),
                        new AddressCommand(" 张三 ", "138-0013-8000", "山东省", "济南市",
                                "历下区", "泉城路 1 号", null, false))));
        assertEquals("CUSTOMER_ADDRESS_DUPLICATE", error.getCode());
        assertEquals(1, f.jdbc().queryForObject(
                "SELECT COUNT(*) FROM customer_address WHERE customer_id=?",
                Integer.class, f.principal().customerId()));
    }

    @Test
    void duplicateUpdateIsRejectedButEditingItselfIsAllowed() {
        Fixture f = fixture();
        var first = f.tx().execute(s -> f.addresses().create(f.principal(),
                command("泉城路1号", true)));
        var second = f.tx().execute(s -> f.addresses().create(f.principal(),
                command("泉城路2号", false)));

        // Re-saving an address unchanged must not trip the duplicate check.
        var resaved = f.tx().execute(s -> f.addresses().update(f.principal(), first.id(),
                command("泉城路1号", true)));
        assertEquals(first.id(), resaved.id());

        BusinessException error = assertThrows(BusinessException.class, () ->
                f.tx().execute(s -> f.addresses().update(f.principal(), second.id(),
                        command("泉城路1号", false))));
        assertEquals("CUSTOMER_ADDRESS_DUPLICATE", error.getCode());
    }
}
