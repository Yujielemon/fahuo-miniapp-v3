package com.jiejie.fahuo.app.bootstrap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.List;

@Component
@ConditionalOnProperty(prefix = "fahuo.bootstrap", name = "enabled", havingValue = "true")
public class AuthBootstrapRunner implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(AuthBootstrapRunner.class);

    private final JdbcTemplate jdbc;
    private final PasswordEncoder passwordEncoder;
    private final String merchantCode;
    private final String merchantName;
    private final String adminUsername;
    private final String adminPassword;
    private final String adminDisplayName;

    public AuthBootstrapRunner(JdbcTemplate jdbc, PasswordEncoder passwordEncoder,
            @Value("${fahuo.bootstrap.merchant-code:}") String merchantCode,
            @Value("${fahuo.bootstrap.merchant-name:}") String merchantName,
            @Value("${fahuo.bootstrap.admin-username:}") String adminUsername,
            @Value("${fahuo.bootstrap.admin-password:}") String adminPassword,
            @Value("${fahuo.bootstrap.admin-display-name:系统管理员}") String adminDisplayName) {
        this.jdbc = jdbc;
        this.passwordEncoder = passwordEncoder;
        this.merchantCode = merchantCode;
        this.merchantName = merchantName;
        this.adminUsername = adminUsername;
        this.adminPassword = adminPassword;
        this.adminDisplayName = adminDisplayName;
    }

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        Long count = jdbc.queryForObject("SELECT COUNT(*) FROM sys_merchant", Long.class);
        if (count != null && count > 0) {
            log.info("认证初始化跳过：数据库中已经存在商家主体");
            return;
        }
        if (!StringUtils.hasText(merchantCode) || !StringUtils.hasText(merchantName)
                || !StringUtils.hasText(adminUsername) || !StringUtils.hasText(adminPassword)) {
            throw new IllegalStateException("首次初始化缺少商家编码、商家名称、管理员账号或管理员密码环境变量");
        }
        if (adminPassword.length() < 12 || adminPassword.length() > 64) {
            throw new IllegalStateException("首次管理员密码长度必须为12至64个字符");
        }

        KeyHolder merchantKey = new GeneratedKeyHolder();
        jdbc.update((Connection connection) -> {
            PreparedStatement ps = connection.prepareStatement(
                    "INSERT INTO sys_merchant (merchant_code, merchant_name, status) VALUES (?, ?, 1)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, merchantCode);
            ps.setString(2, merchantName);
            return ps;
        }, merchantKey);
        long merchantId = merchantKey.getKey().longValue();

        List<RoleSeed> roles = List.of(
                new RoleSeed("SUPER_ADMIN", "超级管理员"),
                new RoleSeed("MERCHANT_ADMIN", "商家管理员"),
                new RoleSeed("PRODUCT_MANAGER", "商品管理员"),
                new RoleSeed("ORDER_MANAGER", "订单管理员"),
                new RoleSeed("WAREHOUSE_MANAGER", "仓库管理员"),
                new RoleSeed("FINANCE_MANAGER", "财务人员"),
                new RoleSeed("CUSTOMER_SERVICE", "客服人员"),
                new RoleSeed("STAFF", "普通员工")
        );

        long superAdminRoleId = -1;
        long productManagerRoleId = -1;
        for (RoleSeed role : roles) {
            KeyHolder roleKey = new GeneratedKeyHolder();
            jdbc.update((Connection connection) -> {
                PreparedStatement ps = connection.prepareStatement("""
                        INSERT INTO sys_role (merchant_id, role_code, role_name, status)
                        VALUES (?, ?, ?, 1)
                        """, Statement.RETURN_GENERATED_KEYS);
                ps.setLong(1, merchantId);
                ps.setString(2, role.code());
                ps.setString(3, role.name());
                return ps;
            }, roleKey);
            if ("SUPER_ADMIN".equals(role.code())) {
                superAdminRoleId = roleKey.getKey().longValue();
            }
            if ("PRODUCT_MANAGER".equals(role.code())) {
                productManagerRoleId = roleKey.getKey().longValue();
            }
        }

        KeyHolder staffKey = new GeneratedKeyHolder();
        jdbc.update((Connection connection) -> {
            PreparedStatement ps = connection.prepareStatement("""
                    INSERT INTO sys_staff
                        (merchant_id, username, password_hash, display_name, status,
                         failed_login_count, password_changed_at)
                    VALUES (?, ?, ?, ?, 1, 0, NOW(3))
                    """, Statement.RETURN_GENERATED_KEYS);
            ps.setLong(1, merchantId);
            ps.setString(2, adminUsername);
            ps.setString(3, passwordEncoder.encode(adminPassword));
            ps.setString(4, adminDisplayName);
            return ps;
        }, staffKey);
        long staffId = staffKey.getKey().longValue();

        jdbc.update("INSERT INTO sys_staff_role (staff_id, role_id) VALUES (?, ?)", staffId, superAdminRoleId);
        jdbc.update("""
                INSERT INTO sys_role_permission (role_id, permission_id)
                SELECT ?, id FROM sys_permission WHERE status = 1
                """, superAdminRoleId);
        jdbc.update("""
                INSERT IGNORE INTO sys_role_permission (role_id, permission_id)
                SELECT ?, id FROM sys_permission
                WHERE status = 1 AND permission_code IN (
                    'PRODUCT_READ', 'PRODUCT_CREATE', 'PRODUCT_UPDATE',
                    'PRODUCT_PUBLISH', 'PRODUCT_SKU_MANAGE',
                    'PRODUCT_CATEGORY_MANAGE', 'PRICE_READ', 'PRICE_RULE_MANAGE',
                    'PRICE_ADJUST', 'PRICE_QUOTE'
                )
                """, productManagerRoleId);

        log.warn("首次管理员初始化完成：merchantCode={}, adminUsername={}。请立即关闭 bootstrap 开关并移除初始化密码。",
                merchantCode, adminUsername);
    }

    private record RoleSeed(String code, String name) {
    }
}
