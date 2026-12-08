package com.jiejie.fahuo.auth.service;

import com.jiejie.fahuo.auth.dto.AuthTokenResponse;
import com.jiejie.fahuo.auth.dto.LoginRequest;
import com.jiejie.fahuo.auth.dto.UserProfile;
import com.jiejie.fahuo.auth.model.StaffPrincipal;
import com.jiejie.fahuo.common.exception.BusinessException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

@Service
public class AuthService {
    private static final SecureRandom RANDOM = new SecureRandom();

    private final JdbcTemplate jdbc;
    private final PasswordEncoder passwordEncoder;
    private final JwtTokenService jwtTokenService;
    private final TransactionTemplate tx;

    public AuthService(JdbcTemplate jdbc, PasswordEncoder passwordEncoder, JwtTokenService jwtTokenService) {
        this(jdbc, passwordEncoder, jwtTokenService, fallbackTxManager(jdbc));
    }

    @Autowired
    public AuthService(
            JdbcTemplate jdbc,
            PasswordEncoder passwordEncoder,
            JwtTokenService jwtTokenService,
            PlatformTransactionManager transactionManager
    ) {
        this.jdbc = jdbc;
        this.passwordEncoder = passwordEncoder;
        this.jwtTokenService = jwtTokenService;
        this.tx = transactionManager == null ? null : new TransactionTemplate(transactionManager);
    }

    private static PlatformTransactionManager fallbackTxManager(JdbcTemplate jdbc) {
        DataSource dataSource = jdbc == null ? null : jdbc.getDataSource();
        return dataSource == null ? null : new DataSourceTransactionManager(dataSource);
    }

    public AuthTokenResponse login(LoginRequest request, String ipAddress, String userAgent) {
        Long merchantId = findMerchantId(request.merchantCode());
        if (merchantId == null) {
            recordLogin(null, null, request.username(), false, "INVALID_CREDENTIALS", ipAddress, userAgent);
            throw BusinessException.unauthorized("AUTH_INVALID_CREDENTIALS", "商家编码、账号或密码错误");
        }

        StaffAccount staff = findStaff(merchantId, request.username());
        if (staff == null) {
            recordLogin(merchantId, null, request.username(), false, "INVALID_CREDENTIALS", ipAddress, userAgent);
            throw BusinessException.unauthorized("AUTH_INVALID_CREDENTIALS", "商家编码、账号或密码错误");
        }

        if (staff.lockedUntil() != null && staff.lockedUntil().isAfter(LocalDateTime.now())) {
            recordLogin(merchantId, staff.id(), request.username(), false, "ACCOUNT_LOCKED", ipAddress, userAgent);
            throw BusinessException.unauthorized("AUTH_ACCOUNT_LOCKED", "账号已暂时锁定，请稍后重试");
        }
        if (staff.status() != 1) {
            recordLogin(merchantId, staff.id(), request.username(), false, "ACCOUNT_DISABLED", ipAddress, userAgent);
            throw BusinessException.unauthorized("AUTH_ACCOUNT_DISABLED", "账号不可用");
        }
        if (!passwordEncoder.matches(request.password(), staff.passwordHash())) {
            jdbc.update("""
                    UPDATE sys_staff
                    SET failed_login_count = CASE
                        WHEN locked_until IS NOT NULL AND locked_until <= NOW(3) THEN 1
                        ELSE failed_login_count + 1
                    END,
                    locked_until = CASE
                        WHEN locked_until IS NOT NULL AND locked_until <= NOW(3) THEN NULL
                        WHEN failed_login_count >= 5 THEN DATE_ADD(NOW(3), INTERVAL 15 MINUTE)
                        ELSE locked_until
                    END
                    WHERE id = ?
                    """, staff.id());
            recordLogin(merchantId, staff.id(), request.username(), false, "INVALID_CREDENTIALS", ipAddress, userAgent);
            throw BusinessException.unauthorized("AUTH_INVALID_CREDENTIALS", "商家编码、账号或密码错误");
        }

        jdbc.update("""
                UPDATE sys_staff
                SET failed_login_count = 0, locked_until = NULL, last_login_at = NOW(3)
                WHERE id = ?
                """, staff.id());
        recordLogin(merchantId, staff.id(), request.username(), true, null, ipAddress, userAgent);

        return createTokenPair(buildPrincipal(staff), UUID.randomUUID().toString(), ipAddress, userAgent);
    }

    public AuthTokenResponse refresh(String rawToken, String ipAddress, String userAgent) {
        if (!StringUtils.hasText(rawToken)) {
            throw BusinessException.unauthorized("AUTH_REFRESH_INVALID", "刷新令牌无效或已过期");
        }

        RefreshOutcome outcome = tx != null
                ? tx.execute(status -> doRefresh(rawToken, ipAddress, userAgent))
                : doRefresh(rawToken, ipAddress, userAgent);
        if (outcome.error() != null) {
            throw outcome.error();
        }
        return outcome.response();
    }

    private RefreshOutcome doRefresh(String rawToken, String ipAddress, String userAgent) {
        List<RefreshRecord> records = jdbc.query("""
                SELECT id, staff_id, merchant_id, family_id, expires_at, revoked_at, auth_version
                FROM sys_refresh_token WHERE token_hash = ?
                FOR UPDATE
                """, (rs, rowNum) -> new RefreshRecord(
                rs.getLong("id"), rs.getLong("staff_id"), rs.getLong("merchant_id"),
                rs.getString("family_id"), rs.getTimestamp("expires_at").toLocalDateTime(),
                rs.getTimestamp("revoked_at") == null ? null : rs.getTimestamp("revoked_at").toLocalDateTime(),
                rs.getLong("auth_version")
        ), sha256(rawToken));

        if (records.isEmpty()) {
            return RefreshOutcome.fail(BusinessException.unauthorized("AUTH_REFRESH_INVALID", "刷新令牌无效或已过期"));
        }
        RefreshRecord old = records.get(0);
        if (old.revokedAt() != null) {
            jdbc.update("UPDATE sys_refresh_token SET revoked_at = NOW(3) WHERE family_id = ? AND revoked_at IS NULL",
                    old.familyId());
            return RefreshOutcome.fail(BusinessException.unauthorized("AUTH_REFRESH_INVALID", "刷新令牌无效或已过期"));
        }
        if (old.expiresAt().isBefore(LocalDateTime.now())) {
            return RefreshOutcome.fail(BusinessException.unauthorized("AUTH_REFRESH_INVALID", "刷新令牌无效或已过期"));
        }

        StaffAccount staff = findStaffById(old.merchantId(), old.staffId());
        if (staff == null || staff.status() != 1 || staff.authVersion() != old.authVersion()) {
            jdbc.update("UPDATE sys_refresh_token SET revoked_at = NOW(3) WHERE id = ? AND revoked_at IS NULL",
                    old.id());
            return RefreshOutcome.fail(BusinessException.unauthorized("AUTH_ACCOUNT_DISABLED", "账号不可用"));
        }

        String newRawToken = generateRefreshToken();
        String newHash = sha256(newRawToken);
        int updated = jdbc.update("""
                UPDATE sys_refresh_token
                SET revoked_at = NOW(3), replaced_by_hash = ?
                WHERE id = ? AND revoked_at IS NULL
                """, newHash, old.id());
        if (updated != 1) {
            return RefreshOutcome.fail(BusinessException.unauthorized("AUTH_REFRESH_INVALID", "刷新令牌已被使用"));
        }

        StaffPrincipal principal = buildPrincipal(staff);
        String accessToken = jwtTokenService.issueAccessToken(principal);
        LocalDateTime expiresAt = LocalDateTime.now().plusDays(jwtTokenService.refreshTokenTtlDays());
        jdbc.update("""
                INSERT INTO sys_refresh_token
                    (staff_id, merchant_id, token_hash, family_id, expires_at, ip_address, user_agent, auth_version, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, NOW(3))
                """, staff.id(), staff.merchantId(), newHash, old.familyId(),
                Timestamp.valueOf(expiresAt), safeIp(ipAddress), safeUserAgent(userAgent), staff.authVersion());

        return RefreshOutcome.ok(new AuthTokenResponse("Bearer", accessToken, jwtTokenService.accessTokenTtlSeconds(),
                newRawToken, jwtTokenService.refreshTokenTtlSeconds(), toProfile(principal)));
    }

    public void logout(String rawToken, long staffId) {
        if (!StringUtils.hasText(rawToken)) return;
        jdbc.update("""
                UPDATE sys_refresh_token SET revoked_at = NOW(3)
                WHERE token_hash = ? AND staff_id = ? AND revoked_at IS NULL
                """, sha256(rawToken), staffId);
    }

    private AuthTokenResponse createTokenPair(StaffPrincipal principal, String familyId,
                                               String ipAddress, String userAgent) {
        String accessToken = jwtTokenService.issueAccessToken(principal);
        String refreshToken = generateRefreshToken();
        LocalDateTime expiresAt = LocalDateTime.now().plusDays(jwtTokenService.refreshTokenTtlDays());

        jdbc.update("""
                INSERT INTO sys_refresh_token
                    (staff_id, merchant_id, token_hash, family_id, expires_at, ip_address, user_agent, auth_version, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, NOW(3))
                """, principal.staffId(), principal.merchantId(), sha256(refreshToken), familyId,
                Timestamp.valueOf(expiresAt), safeIp(ipAddress), safeUserAgent(userAgent),principal.authVersion());

        return new AuthTokenResponse("Bearer", accessToken, jwtTokenService.accessTokenTtlSeconds(),
                refreshToken, jwtTokenService.refreshTokenTtlSeconds(), toProfile(principal));
    }

    private StaffPrincipal buildPrincipal(StaffAccount staff) {
        List<String> roles = jdbc.queryForList("""
                SELECT r.role_code FROM sys_role r
                JOIN sys_staff_role sr ON sr.role_id = r.id
                WHERE sr.staff_id = ? AND r.merchant_id = ? AND r.status = 1
                ORDER BY r.role_code
                """, String.class, staff.id(), staff.merchantId());

        List<String> permissions = jdbc.queryForList("""
                SELECT DISTINCT p.permission_code
                FROM sys_permission p
                JOIN sys_role_permission rp ON rp.permission_id = p.id
                JOIN sys_staff_role sr ON sr.role_id = rp.role_id
                JOIN sys_role r ON r.id = rp.role_id
                WHERE sr.staff_id = ? AND r.merchant_id = ? AND r.status = 1 AND p.status = 1
                ORDER BY p.permission_code
                """, String.class, staff.id(), staff.merchantId());

        return new StaffPrincipal(staff.id(), staff.merchantId(), staff.username(),
                staff.displayName(), roles, permissions,staff.authVersion());
    }

    private UserProfile toProfile(StaffPrincipal p) {
        return new UserProfile(p.staffId(), p.merchantId(), p.username(), p.displayName(), p.roles(), p.permissions());
    }

    private Long findMerchantId(String merchantCode) {
        try {
            return jdbc.queryForObject("SELECT id FROM sys_merchant WHERE merchant_code = ? AND status = 1",
                    Long.class, merchantCode);
        } catch (EmptyResultDataAccessException ex) {
            return null;
        }
    }

    private StaffAccount findStaff(long merchantId, String username) {
        List<StaffAccount> rows = jdbc.query("""
                SELECT id, merchant_id, username, password_hash, display_name, status, locked_until, auth_version
                FROM sys_staff WHERE merchant_id = ? AND username = ? AND deleted = 0 LIMIT 1
                """, (rs, n) -> new StaffAccount(rs.getLong("id"), rs.getLong("merchant_id"),
                rs.getString("username"), rs.getString("password_hash"), rs.getString("display_name"),
                rs.getInt("status"), rs.getTimestamp("locked_until") == null ? null :
                rs.getTimestamp("locked_until").toLocalDateTime(),rs.getLong("auth_version")), merchantId, username);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private StaffAccount findStaffById(long merchantId, long staffId) {
        List<StaffAccount> rows = jdbc.query("""
                SELECT s.id, s.merchant_id, s.username, s.password_hash, s.display_name, s.status, s.locked_until,s.auth_version
                FROM sys_staff s
                JOIN sys_merchant m ON m.id = s.merchant_id AND m.status = 1
                WHERE s.merchant_id = ? AND s.id = ? AND s.deleted = 0
                LIMIT 1
                """, (rs, n) -> new StaffAccount(rs.getLong("id"), rs.getLong("merchant_id"),
                rs.getString("username"), rs.getString("password_hash"), rs.getString("display_name"),
                rs.getInt("status"), rs.getTimestamp("locked_until") == null ? null :
                rs.getTimestamp("locked_until").toLocalDateTime(),rs.getLong("auth_version")), merchantId, staffId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private void recordLogin(Long merchantId, Long staffId, String identifier, boolean success,
                             String reason, String ip, String userAgent) {
        jdbc.update("""
                INSERT INTO sys_login_log
                    (merchant_id, staff_id, login_identifier, login_type, success, failure_reason,
                     ip_address, user_agent, created_at)
                VALUES (?, ?, ?, 'STAFF_PASSWORD', ?, ?, ?, ?, NOW(3))
                """, merchantId, staffId, identifier, success ? 1 : 0, reason, safeIp(ip), safeUserAgent(userAgent));
    }

    private String generateRefreshToken() {
        byte[] bytes = new byte[48];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            throw new IllegalStateException("计算令牌摘要失败", ex);
        }
    }

    private String safeIp(String value) {
        if (!StringUtils.hasText(value)) return null;
        return value.length() > 45 ? value.substring(0, 45) : value;
    }

    private String safeUserAgent(String value) {
        if (!StringUtils.hasText(value)) return null;
        return value.length() > 512 ? value.substring(0, 512) : value;
    }

    private record RefreshOutcome(AuthTokenResponse response, BusinessException error) {
        static RefreshOutcome ok(AuthTokenResponse response) {
            return new RefreshOutcome(response, null);
        }

        static RefreshOutcome fail(BusinessException error) {
            return new RefreshOutcome(null, error);
        }
    }

    private record StaffAccount(long id, long merchantId, String username, String passwordHash,
                                String displayName, int status, LocalDateTime lockedUntil,long authVersion) {
    }

    private record RefreshRecord(long id, long staffId, long merchantId, String familyId,
                                 LocalDateTime expiresAt, LocalDateTime revokedAt,long authVersion) {
    }
}
