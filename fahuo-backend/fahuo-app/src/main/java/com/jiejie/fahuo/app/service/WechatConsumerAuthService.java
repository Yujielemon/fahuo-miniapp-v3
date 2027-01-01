package com.jiejie.fahuo.app.service;

import com.jiejie.fahuo.app.wechat.WechatCodeSessionClient;
import com.jiejie.fahuo.auth.dto.ConsumerAuthTokenResponse;
import com.jiejie.fahuo.auth.dto.ConsumerProfile;
import com.jiejie.fahuo.auth.model.ConsumerPrincipal;
import com.jiejie.fahuo.auth.service.JwtTokenService;
import com.jiejie.fahuo.common.exception.BusinessException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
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
public class WechatConsumerAuthService {
    private static final SecureRandom RANDOM = new SecureRandom();

    private final JdbcTemplate jdbc;
    private final JwtTokenService jwtTokens;
    private final WechatCodeSessionClient wechat;
    private final CustomerNumberService customerNumbers;
    private final String merchantCode;

    public WechatConsumerAuthService(
            JdbcTemplate jdbc,
            JwtTokenService jwtTokens,
            WechatCodeSessionClient wechat,
            CustomerNumberService customerNumbers,
            @Value("${fahuo.consumer.merchant-code:fahuo}") String merchantCode
    ) {
        this.jdbc = jdbc;
        this.jwtTokens = jwtTokens;
        this.wechat = wechat;
        this.customerNumbers = customerNumbers;
        this.merchantCode = merchantCode;
    }

    // Exchange the one-time code before touching the database so the remote
    // WeChat call never holds a database transaction open.
    public ConsumerAuthTokenResponse login(String code, String ipAddress, String userAgent) {
        if (!StringUtils.hasText(code) || code.length() > 128) {
            throw BusinessException.badRequest("WECHAT_CODE_INVALID", "微信登录凭证不能为空或长度不正确");
        }

        // code is one-time and is exchanged only by the backend.
        WechatCodeSessionClient.WechatCodeSession session = wechat.exchange(code.trim());
        if (!StringUtils.hasText(session.openId()) || session.openId().length() > 128) {
            throw BusinessException.unauthorized("WECHAT_IDENTITY_INVALID", "无法识别当前微信用户");
        }

        long merchantId = requireMerchantId();

        // Allocate a readable customer number only when this WeChat identity
        // does not already exist. INSERT IGNORE still makes concurrent first
        // logins converge on the unique (merchant_id, wx_openid) identity.
        CustomerAccount customer = findByOpenId(merchantId, session.openId());
        if (customer == null) {
            String customerNo = customerNumbers.nextCustomerNo(merchantId);
            jdbc.update("""
                    INSERT IGNORE INTO customer
                        (merchant_id, customer_no, wx_openid, unionid, display_name, status, last_login_at)
                    VALUES (?, ?, ?, ?, '微信用户', 1, NOW(3))
                    """, merchantId, customerNo, session.openId(), session.unionId());
            customer = findByOpenId(merchantId, session.openId());
        }
        if (customer == null) {
            throw new IllegalStateException("微信身份已验证，但未能创建或读取客户记录");
        }
        if (customer.status() != 1) {
            throw BusinessException.forbidden("CUSTOMER_ACCOUNT_DISABLED", "当前客户账户已停用，请联系商家");
        }
        if (StringUtils.hasText(session.unionId())
                && StringUtils.hasText(customer.unionId())
                && !session.unionId().equals(customer.unionId())) {
            throw BusinessException.unauthorized("WECHAT_IDENTITY_CONFLICT", "微信身份信息不一致，请联系商家");
        }

        jdbc.update("""
                UPDATE customer
                SET unionid=COALESCE(unionid, ?), last_login_at=NOW(3)
                WHERE merchant_id=? AND id=? AND status=1 AND auth_version=?
                """, session.unionId(), merchantId, customer.id(),customer.authVersion());

        CustomerAccount refreshed = findById(merchantId, customer.id());
        if(refreshed==null||refreshed.status()!=1||refreshed.authVersion()!=customer.authVersion())throw BusinessException.forbidden("CUSTOMER_ACCOUNT_DISABLED","客户会话已失效");
        return createTokenPair(refreshed, UUID.randomUUID().toString(), ipAddress, userAgent);
    }

    @Transactional
    public ConsumerAuthTokenResponse refresh(String rawToken, String ipAddress, String userAgent) {
        if (!StringUtils.hasText(rawToken)) {
            throw BusinessException.unauthorized("CONSUMER_REFRESH_INVALID", "刷新令牌无效或已过期");
        }

        // Mirror the staff flow (V7-003): serialize refresh and logout on
        // the customer row so a logout racing a refresh either waits for
        // the successor token and revokes the whole family, or lands
        // first and the refresh re-read below sees the revocation.
        RefreshRecord found = findRefreshToken(sha256(rawToken), false);
        if (found == null) {
            throw BusinessException.unauthorized("CONSUMER_REFRESH_INVALID", "刷新令牌无效或已过期");
        }
        lockCustomerRow(found.merchantId(), found.customerId());
        List<RefreshRecord> records = jdbc.query("""
                SELECT id, customer_id, merchant_id, family_id, expires_at, revoked_at, auth_version
                FROM customer_refresh_token
                WHERE token_hash=?
                FOR UPDATE
                """, (rs, rowNum) -> new RefreshRecord(
                rs.getLong("id"),
                rs.getLong("customer_id"),
                rs.getLong("merchant_id"),
                rs.getString("family_id"),
                rs.getTimestamp("expires_at").toLocalDateTime(),
                rs.getTimestamp("revoked_at") == null
                        ? null : rs.getTimestamp("revoked_at").toLocalDateTime(),rs.getLong("auth_version")
        ), sha256(rawToken));

        if (records.isEmpty()) {
            throw BusinessException.unauthorized("CONSUMER_REFRESH_INVALID", "刷新令牌无效或已过期");
        }

        RefreshRecord old = records.get(0);
        if (old.revokedAt() != null || !old.expiresAt().isAfter(LocalDateTime.now())) {
            throw BusinessException.unauthorized("CONSUMER_REFRESH_INVALID", "刷新令牌无效或已过期");
        }

        CustomerAccount customer = findActiveCustomer(old.merchantId(), old.customerId());
        if (customer == null || customer.authVersion()!=old.authVersion()) {
            jdbc.update("""
                    UPDATE customer_refresh_token SET revoked_at=NOW(3)
                    WHERE id=? AND revoked_at IS NULL
                    """, old.id());
            throw BusinessException.unauthorized("CUSTOMER_ACCOUNT_DISABLED", "客户账户不可用");
        }

        String nextRefreshToken = generateRefreshToken();
        String nextHash = sha256(nextRefreshToken);
        int revoked = jdbc.update("""
                UPDATE customer_refresh_token
                SET revoked_at=NOW(3), replaced_by_hash=?
                WHERE id=? AND revoked_at IS NULL
                """, nextHash, old.id());
        if (revoked != 1) {
            throw BusinessException.unauthorized("CONSUMER_REFRESH_INVALID", "刷新令牌已被使用");
        }

        insertRefreshToken(customer, nextHash, old.familyId(), ipAddress, userAgent);
        return tokenResponse(customer, nextRefreshToken);
    }

    /**
     * Logout revokes the whole session family of the presented refresh
     * token, including a successor minted by a concurrent refresh; other
     * devices (other families) are untouched. The access token may have
     * expired, so this does not depend on an authenticated principal:
     * when a principal is present its ownership is checked, otherwise
     * holding the refresh token is the credential (same grade as the
     * refresh endpoint itself). Unknown tokens are a silent no-op.
     */
    @Transactional
    public void logout(String rawToken, ConsumerPrincipal principal) {
        if (!StringUtils.hasText(rawToken)) return;
        RefreshRecord found = findRefreshToken(sha256(rawToken), false);
        if (found == null) return;
        if (principal != null && (principal.customerId() != found.customerId()
                || principal.merchantId() != found.merchantId())) return;
        lockCustomerRow(found.merchantId(), found.customerId());
        jdbc.update("""
                UPDATE customer_refresh_token
                SET revoked_at=NOW(3)
                WHERE family_id=? AND customer_id=? AND merchant_id=? AND revoked_at IS NULL
                """, found.familyId(), found.customerId(), found.merchantId());
    }

    private RefreshRecord findRefreshToken(String tokenHash, boolean forUpdate) {
        List<RefreshRecord> records = jdbc.query("""
                SELECT id, customer_id, merchant_id, family_id, expires_at, revoked_at, auth_version
                FROM customer_refresh_token
                WHERE token_hash=?
                """ + (forUpdate ? " FOR UPDATE" : ""), (rs, rowNum) -> new RefreshRecord(
                rs.getLong("id"), rs.getLong("customer_id"), rs.getLong("merchant_id"),
                rs.getString("family_id"), rs.getTimestamp("expires_at").toLocalDateTime(),
                rs.getTimestamp("revoked_at") == null ? null
                        : rs.getTimestamp("revoked_at").toLocalDateTime(),
                rs.getLong("auth_version")), tokenHash);
        return records.isEmpty() ? null : records.get(0);
    }

    private void lockCustomerRow(long merchantId, long customerId) {
        jdbc.query("SELECT id FROM customer WHERE merchant_id=? AND id=? FOR UPDATE",
                (rs, rowNum) -> rs.getLong("id"), merchantId, customerId);
    }

    public ConsumerProfile profile(ConsumerPrincipal principal) {
        if (principal == null) {
            throw BusinessException.unauthorized("CONSUMER_AUTH_REQUIRED", "请先登录");
        }
        CustomerAccount customer = findActiveCustomer(principal.merchantId(), principal.customerId());
        if (customer == null || customer.authVersion()!=principal.authVersion()) {
            throw BusinessException.unauthorized("CUSTOMER_ACCOUNT_DISABLED", "客户账户不可用");
        }
        return toProfile(customer);
    }

    @Transactional
    public ConsumerProfile updateProfile(ConsumerPrincipal principal, String displayName) {
        if (principal == null) {
            throw BusinessException.unauthorized("CONSUMER_AUTH_REQUIRED", "请先登录");
        }
        String normalized = normalizeDisplayName(displayName);
        CustomerAccount customer = findActiveCustomer(principal.merchantId(), principal.customerId());
        if (customer == null || customer.authVersion() != principal.authVersion()) {
            throw BusinessException.unauthorized("CUSTOMER_ACCOUNT_DISABLED", "客户账户不可用");
        }
        int updated = jdbc.update("""
                UPDATE customer
                SET display_name=?
                WHERE merchant_id=? AND id=? AND status=1 AND auth_version=?
                """, normalized, principal.merchantId(), principal.customerId(), principal.authVersion());
        if (updated != 1) {
            throw BusinessException.unauthorized("CUSTOMER_ACCOUNT_DISABLED", "客户账户不可用");
        }
        return toProfile(findById(principal.merchantId(), principal.customerId()));
    }

    @Transactional
    public ConsumerProfile updateAvatar(ConsumerPrincipal principal, String avatarUrl) {
        if (principal == null) {
            throw BusinessException.unauthorized("CONSUMER_AUTH_REQUIRED", "请先登录");
        }
        if (!StringUtils.hasText(avatarUrl) || avatarUrl.length() > 512
                || !(avatarUrl.startsWith("https://") || avatarUrl.startsWith("/uploads/"))) {
            throw BusinessException.badRequest("CUSTOMER_AVATAR_INVALID", "头像地址无效");
        }
        CustomerAccount customer = findActiveCustomer(principal.merchantId(), principal.customerId());
        if (customer == null || customer.authVersion() != principal.authVersion()) {
            throw BusinessException.unauthorized("CUSTOMER_ACCOUNT_DISABLED", "客户账户不可用");
        }
        int updated = jdbc.update("""
                UPDATE customer
                SET avatar_url=?
                WHERE merchant_id=? AND id=? AND status=1 AND auth_version=?
                """, avatarUrl, principal.merchantId(), principal.customerId(), principal.authVersion());
        if (updated != 1) {
            throw BusinessException.unauthorized("CUSTOMER_ACCOUNT_DISABLED", "客户账户不可用");
        }
        return toProfile(findById(principal.merchantId(), principal.customerId()));
    }

    private String normalizeDisplayName(String value) {
        if (!StringUtils.hasText(value)) {
            throw BusinessException.badRequest("CUSTOMER_DISPLAY_NAME_INVALID", "昵称不能为空");
        }
        String normalized = value.trim();
        if (normalized.length() > 32 || normalized.codePoints().anyMatch(Character::isISOControl)) {
            throw BusinessException.badRequest("CUSTOMER_DISPLAY_NAME_INVALID", "昵称不能超过32个字符或包含控制字符");
        }
        return normalized;
    }

    private long requireMerchantId() {
        List<Long> ids = jdbc.queryForList("""
                SELECT id FROM sys_merchant
                WHERE merchant_code=? AND status=1
                """, Long.class, merchantCode);
        if (ids.isEmpty()) {
            throw BusinessException.notFound("CONSUMER_MERCHANT_NOT_CONFIGURED", "消费者商城尚未配置有效商家");
        }
        return ids.get(0);
    }

    private CustomerAccount findByOpenId(long merchantId, String openId) {
        List<CustomerAccount> rows = jdbc.query("""
                SELECT id, merchant_id, customer_no, wx_openid, unionid, display_name, avatar_url,
                       phone, status, created_at, auth_version
                FROM customer
                WHERE merchant_id=? AND wx_openid=?
                LIMIT 1
                """, this::mapCustomer, merchantId, openId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private CustomerAccount findById(long merchantId, long customerId) {
        List<CustomerAccount> rows = jdbc.query("""
                SELECT id, merchant_id, customer_no, wx_openid, unionid, display_name, avatar_url,
                       phone, status, created_at, auth_version
                FROM customer
                WHERE merchant_id=? AND id=?
                LIMIT 1
                """, this::mapCustomer, merchantId, customerId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private CustomerAccount findActiveCustomer(long merchantId, long customerId) {
        List<CustomerAccount> rows = jdbc.query("""
                SELECT c.id, c.merchant_id, c.customer_no, c.wx_openid, c.unionid,
                       c.display_name, c.avatar_url, c.phone, c.status, c.created_at, c.auth_version
                FROM customer c
                JOIN sys_merchant m ON m.id=c.merchant_id AND m.status=1
                WHERE c.merchant_id=? AND c.id=? AND c.status=1
                LIMIT 1
                """, this::mapCustomer, merchantId, customerId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private CustomerAccount mapCustomer(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        Timestamp createdAt = rs.getTimestamp("created_at");
        return new CustomerAccount(
                rs.getLong("id"),
                rs.getLong("merchant_id"),
                rs.getString("customer_no"),
                rs.getString("wx_openid"),
                rs.getString("unionid"),
                rs.getString("display_name"),
                rs.getString("avatar_url"),
                rs.getString("phone"),
                rs.getInt("status"),
                createdAt == null ? null : createdAt.toLocalDateTime(),rs.getLong("auth_version"));
    }

    private ConsumerAuthTokenResponse createTokenPair(
            CustomerAccount customer, String familyId, String ipAddress, String userAgent) {
        String refreshToken = generateRefreshToken();
        insertRefreshToken(customer, sha256(refreshToken), familyId, ipAddress, userAgent);
        return tokenResponse(customer, refreshToken);
    }

    private void insertRefreshToken(
            CustomerAccount customer, String tokenHash, String familyId, String ipAddress, String userAgent) {
        LocalDateTime expiresAt = LocalDateTime.now().plusDays(jwtTokens.refreshTokenTtlDays());
        jdbc.update("""
                INSERT INTO customer_refresh_token
                    (customer_id, merchant_id, token_hash, family_id, expires_at,
                     ip_address, user_agent, created_at,auth_version)
                VALUES (?, ?, ?, ?, ?, ?, ?, NOW(3),?)
                """, customer.id(), customer.merchantId(), tokenHash, familyId,
                Timestamp.valueOf(expiresAt), safeIp(ipAddress), safeUserAgent(userAgent),customer.authVersion());
    }

    private ConsumerAuthTokenResponse tokenResponse(CustomerAccount customer, String refreshToken) {
        ConsumerPrincipal principal = new ConsumerPrincipal(
                customer.id(), customer.merchantId(), displayName(customer.displayName()),customer.authVersion());
        String accessToken = jwtTokens.issueConsumerAccessToken(principal);
        return new ConsumerAuthTokenResponse(
                "Bearer",
                accessToken,
                jwtTokens.accessTokenTtlSeconds(),
                refreshToken,
                jwtTokens.refreshTokenTtlSeconds(),
                toProfile(customer));
    }

    private ConsumerProfile toProfile(CustomerAccount customer) {
        return new ConsumerProfile(
                customer.id(),
                customer.customerNo(),
                customer.merchantId(),
                displayName(customer.displayName()),
                customer.avatarUrl(),
                customer.phone(),
                customer.createdAt());
    }

    private String displayName(String value) {
        return StringUtils.hasText(value) ? value : "微信用户";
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

    private record CustomerAccount(
            long id,
            long merchantId,
            String customerNo,
            String openId,
            String unionId,
            String displayName,
            String avatarUrl,
            String phone,
            int status,
            LocalDateTime createdAt,long authVersion
    ) {
    }

    private record RefreshRecord(
            long id,
            long customerId,
            long merchantId,
            String familyId,
            LocalDateTime expiresAt,
            LocalDateTime revokedAt,long authVersion
    ) {
    }
}
