package com.jiejie.fahuo.auth.service;

import com.jiejie.fahuo.auth.dto.AuthTokenResponse;
import com.jiejie.fahuo.auth.dto.LoginRequest;
import com.jiejie.fahuo.auth.dto.UserProfile;
import com.jiejie.fahuo.auth.model.StaffPrincipal;
import com.jiejie.fahuo.common.exception.BusinessException;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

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

    public AuthService(JdbcTemplate jdbc, PasswordEncoder passwordEncoder, JwtTokenService jwtTokenService) {
        this.jdbc = jdbc;
        this.passwordEncoder = passwordEncoder;
        this.jwtTokenService = jwtTokenService;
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
            throw BusinessException.unauthorized("AUTH_INVALID_CREDENTIALS", "账号或密码错误");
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
                    SET locked_until = CASE
                        WHEN failed_login_count >= 4 THEN DATE_ADD(NOW(3), INTERVAL 15 MINUTE)
                        ELSE locked_until
                    END,
                    failed_login_count = failed_login_count + 1
                    WHERE id = ?
                    """, staff.id());
            recordLogin(merchantId, staff.id(), request.username(), false, "INVALID_CREDENTIALS", ipAddress, userAgent);
            throw BusinessException.unauthorized("AUTH_INVALID_CREDENTIALS", "账号或密码错误");
        }

        jdbc.update("""
                UPDATE sys_staff
                SET failed_login_count = 0, locked_until = NULL, last_login_at = NOW(3)
                WHERE id = ?
                """, staff.id());
        recordLogin(merchantId, staff.id(), request.username(), true, null, ipAddress, userAgent);

        return createTokenPair(buildPrincipal(staff), UUID.randomUUID().toString(), ipAddress, userAgent);
    }

    @Transactional
    public AuthTokenResponse refresh(String rawToken, String ipAddress, String userAgent) {
        if (!StringUtils.hasText(rawToken)) {
            throw BusinessException.unauthorized("AUTH_REFRESH_INVALID", "刷新令牌无效或已过期");
        }

        RefreshRecord found = findRefreshToken(sha256(rawToken), false);
        if (found == null) {
            throw BusinessException.unauthorized("AUTH_REFRESH_INVALID", "刷新令牌无效或已过期");
        }

        // 与退出登录共用员工行锁串行化：刷新要么在退出前完整提交
        // （后继令牌已落库，随后被退出整族注销），要么在退出后
        // 重新核对时发现令牌已注销而失败。不会出现退出注销完
        // 旧令牌、刷新又插入后继令牌的窗口。其他设备的会话族不受影响，
        // 只是刷新时短暂等待同一员工行锁。
        lockStaffRow(found.merchantId(), found.staffId());
        RefreshRecord old = findRefreshToken(sha256(rawToken), true);
        if (old == null || old.revokedAt() != null || old.expiresAt().isBefore(LocalDateTime.now())) {
            throw BusinessException.unauthorized("AUTH_REFRESH_INVALID", "刷新令牌无效或已过期");
        }

        StaffAccount staff = findStaffById(old.merchantId(), old.staffId());
        if (staff == null || staff.status() != 1 || staff.authVersion()!=old.authVersion()) {
            jdbc.update("UPDATE sys_refresh_token SET revoked_at = NOW(3) WHERE id = ? AND revoked_at IS NULL", old.id());
            throw BusinessException.unauthorized("AUTH_ACCOUNT_DISABLED", "账号不可用");
        }

        String newRawToken = generateRefreshToken();
        String newHash = sha256(newRawToken);
        int updated = jdbc.update("""
                UPDATE sys_refresh_token
                SET revoked_at = NOW(3), replaced_by_hash = ?
                WHERE id = ? AND revoked_at IS NULL
                """, newHash, old.id());
        if (updated != 1) {
            throw BusinessException.unauthorized("AUTH_REFRESH_INVALID", "刷新令牌已被使用");
        }

        StaffPrincipal principal = buildPrincipal(staff);
        String accessToken = jwtTokenService.issueAccessToken(principal);
        LocalDateTime expiresAt = LocalDateTime.now().plusDays(jwtTokenService.refreshTokenTtlDays());
        jdbc.update("""
                INSERT INTO sys_refresh_token
                    (staff_id, merchant_id, token_hash, family_id, expires_at, ip_address, user_agent, auth_version, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, NOW(3))
                """, staff.id(), staff.merchantId(), newHash, old.familyId(),
                Timestamp.valueOf(expiresAt), safeIp(ipAddress), safeUserAgent(userAgent),staff.authVersion());

        return new AuthTokenResponse("Bearer", accessToken, jwtTokenService.accessTokenTtlSeconds(),
                newRawToken, jwtTokenService.refreshTokenTtlSeconds(), toProfile(principal));
    }

    /**
     * 退出登录：凭 refreshToken 注销其整个会话族（family），
     * 包括并发刷新刚签发的后继令牌；同一员工其他设备的会话族不受影响。
     * accessToken 可能已过期，因此不依赖登录主体：
     * principalStaffId 非空时校验令牌归属，为空时以持有 refreshToken 为凭据
     * （与刷新接口同一凭据等级，持有者本就能刷新续期）。
     */
    @Transactional
    public void logout(String rawToken, Long principalStaffId) {
        if (!StringUtils.hasText(rawToken)) return;
        RefreshRecord found = findRefreshToken(sha256(rawToken), false);
        if (found == null) return;
        if (principalStaffId != null && principalStaffId != found.staffId()) return;

        // 与刷新共用员工行锁：等在途刷新提交或回滚后再整族注销，
        // 确保后继令牌不会漏网
        lockStaffRow(found.merchantId(), found.staffId());
        jdbc.update("""
                UPDATE sys_refresh_token SET revoked_at = NOW(3)
                WHERE family_id = ? AND staff_id = ? AND merchant_id = ? AND revoked_at IS NULL
                """, found.familyId(), found.staffId(), found.merchantId());
    }

    private RefreshRecord findRefreshToken(String tokenHash, boolean forUpdate) {
        List<RefreshRecord> records = jdbc.query("""
                SELECT id, staff_id, merchant_id, family_id, expires_at, revoked_at, auth_version
                FROM sys_refresh_token WHERE token_hash = ?
                """ + (forUpdate ? " FOR UPDATE" : ""), (rs, rowNum) -> new RefreshRecord(
                rs.getLong("id"), rs.getLong("staff_id"), rs.getLong("merchant_id"),
                rs.getString("family_id"), rs.getTimestamp("expires_at").toLocalDateTime(),
                rs.getTimestamp("revoked_at") == null ? null : rs.getTimestamp("revoked_at").toLocalDateTime(), rs.getLong("auth_version")
        ), tokenHash);
        return records.isEmpty() ? null : records.get(0);
    }

    private void lockStaffRow(long merchantId, long staffId) {
        jdbc.query("SELECT id FROM sys_staff WHERE merchant_id = ? AND id = ? FOR UPDATE",
                (rs, rowNum) -> rs.getLong("id"), merchantId, staffId);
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

    public UserProfile profile(StaffPrincipal p) {
        return toProfile(p);
    }

    private UserProfile toProfile(StaffPrincipal p) {
        return new UserProfile(p.staffId(), p.merchantId(), findMerchantCode(p.merchantId()),
                p.username(), p.displayName(), p.roles(), p.permissions());
    }

    private String findMerchantCode(long merchantId) {
        List<String> rows = jdbc.queryForList(
                "SELECT merchant_code FROM sys_merchant WHERE id = ?", String.class, merchantId);
        return rows.isEmpty() ? null : rows.get(0);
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

    private record StaffAccount(long id, long merchantId, String username, String passwordHash,
                                String displayName, int status, LocalDateTime lockedUntil,long authVersion) {
    }

    private record RefreshRecord(long id, long staffId, long merchantId, String familyId,
                                 LocalDateTime expiresAt, LocalDateTime revokedAt,long authVersion) {
    }
}
