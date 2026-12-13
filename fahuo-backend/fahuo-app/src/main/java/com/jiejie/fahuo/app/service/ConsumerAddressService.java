package com.jiejie.fahuo.app.service;

import com.jiejie.fahuo.auth.model.ConsumerPrincipal;
import com.jiejie.fahuo.common.exception.BusinessException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;

@Service
public class ConsumerAddressService {
    private final JdbcTemplate jdbc;
    private final String merchantCode;

    public ConsumerAddressService(
            JdbcTemplate jdbc,
            @Value("${fahuo.consumer.merchant-code:fahuo}") String merchantCode
    ) {
        this.jdbc = jdbc;
        this.merchantCode = merchantCode;
    }

    @Transactional(readOnly = true)
    public List<AddressView> list(ConsumerPrincipal principal) {
        requireActiveCustomer(principal, false);
        return jdbc.query("""
                SELECT id, recipient_name, phone, province, city, district,
                       detail_address, postal_code, is_default, created_at, updated_at
                FROM customer_address
                WHERE merchant_id=? AND customer_id=?
                ORDER BY is_default DESC, updated_at DESC, id DESC
                """, (rs, rowNum) -> new AddressView(
                rs.getLong("id"),
                rs.getString("recipient_name"),
                rs.getString("phone"),
                rs.getString("province"),
                rs.getString("city"),
                rs.getString("district"),
                rs.getString("detail_address"),
                rs.getString("postal_code"),
                rs.getBoolean("is_default"),
                rs.getTimestamp("created_at").toLocalDateTime(),
                rs.getTimestamp("updated_at").toLocalDateTime()
        ), principal.merchantId(), principal.customerId());
    }

    @Transactional
    public AddressView create(ConsumerPrincipal principal, AddressCommand command) {
        requireActiveCustomer(principal, true);
        requireNotDuplicate(principal, command, null);
        Integer count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM customer_address
                WHERE merchant_id=? AND customer_id=?
                """, Integer.class, principal.merchantId(), principal.customerId());
        boolean makeDefault = command.isDefault() || count == null || count == 0;
        if (makeDefault) clearDefault(principal);

        jdbc.update("""
                INSERT INTO customer_address
                    (merchant_id, customer_id, recipient_name, phone,
                     province, city, district, detail_address, postal_code, is_default)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                principal.merchantId(), principal.customerId(),
                command.recipientName().trim(), command.phone().trim(),
                command.province().trim(), command.city().trim(), command.district().trim(),
                command.detailAddress().trim(), blankToNull(command.postalCode()),
                makeDefault ? 1 : 0);
        Long id = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        return findOwned(principal, id);
    }

    @Transactional
    public AddressView update(
            ConsumerPrincipal principal, long addressId, AddressCommand command) {
        requireActiveCustomer(principal, true);
        findOwned(principal, addressId);
        requireNotDuplicate(principal, command, addressId);
        if (command.isDefault()) clearDefault(principal);
        // is_default follows the form switch exactly: turning it off on the
        // current default cancels the default (previously the CASE expression
        // could only set it, so cancelling silently did nothing). Cancelling
        // the only default leaves no default; checkout then asks the customer
        // to pick an address instead of guessing.
        jdbc.update("""
                UPDATE customer_address
                SET recipient_name=?, phone=?, province=?, city=?, district=?,
                    detail_address=?, postal_code=?,
                    is_default=?,
                    updated_at=NOW(3)
                WHERE merchant_id=? AND customer_id=? AND id=?
                """,
                command.recipientName().trim(), command.phone().trim(),
                command.province().trim(), command.city().trim(), command.district().trim(),
                command.detailAddress().trim(), blankToNull(command.postalCode()),
                command.isDefault() ? 1 : 0,
                principal.merchantId(), principal.customerId(), addressId);
        return findOwned(principal, addressId);
    }

    @Transactional
    public AddressView setDefault(ConsumerPrincipal principal, long addressId) {
        requireActiveCustomer(principal, true);
        findOwned(principal, addressId);
        clearDefault(principal);
        jdbc.update("""
                UPDATE customer_address SET is_default=1, updated_at=NOW(3)
                WHERE merchant_id=? AND customer_id=? AND id=?
                """, principal.merchantId(), principal.customerId(), addressId);
        return findOwned(principal, addressId);
    }

    @Transactional
    public void delete(ConsumerPrincipal principal, long addressId) {
        requireActiveCustomer(principal, true);
        AddressView address = findOwned(principal, addressId);
        jdbc.update("""
                DELETE FROM customer_address
                WHERE merchant_id=? AND customer_id=? AND id=?
                """, principal.merchantId(), principal.customerId(), addressId);
        if (address.isDefault()) {
            List<Long> next = jdbc.queryForList("""
                    SELECT id FROM customer_address
                    WHERE merchant_id=? AND customer_id=?
                    ORDER BY updated_at DESC, id DESC
                    LIMIT 1
                    """, Long.class, principal.merchantId(), principal.customerId());
            if (!next.isEmpty()) {
                jdbc.update("""
                        UPDATE customer_address SET is_default=1, updated_at=NOW(3)
                        WHERE merchant_id=? AND customer_id=? AND id=?
                        """, principal.merchantId(), principal.customerId(), next.get(0));
            }
        }
    }

    private void requireActiveCustomer(ConsumerPrincipal principal, boolean lock) {
        if (principal == null || principal.customerId() < 1 || principal.merchantId() < 1) {
            throw BusinessException.unauthorized("CONSUMER_AUTH_REQUIRED", "请先登录后管理收货地址");
        }
        Integer count = jdbc.queryForObject("""
                SELECT COUNT(*)
                FROM customer c
                JOIN sys_merchant m ON m.id=c.merchant_id
                WHERE c.merchant_id=? AND c.id=? AND c.status=1
                  AND m.status=1 AND m.merchant_code=?
                """, Integer.class, principal.merchantId(), principal.customerId(), merchantCode);
        if (count == null || count != 1) {
            throw BusinessException.forbidden("CUSTOMER_ACCOUNT_UNAVAILABLE", "当前客户账户不可用");
        }
        if (lock) {
            jdbc.queryForObject("""
                    SELECT id FROM customer
                    WHERE merchant_id=? AND id=? AND status=1
                    FOR UPDATE
                    """, Long.class, principal.merchantId(), principal.customerId());
        }
    }

    private void clearDefault(ConsumerPrincipal principal) {
        jdbc.update("""
                UPDATE customer_address SET is_default=0, updated_at=NOW(3)
                WHERE merchant_id=? AND customer_id=? AND is_default=1
                """, principal.merchantId(), principal.customerId());
    }

    private AddressView findOwned(ConsumerPrincipal principal, long addressId) {
        List<AddressView> rows = jdbc.query("""
                SELECT id, recipient_name, phone, province, city, district,
                       detail_address, postal_code, is_default, created_at, updated_at
                FROM customer_address
                WHERE merchant_id=? AND customer_id=? AND id=?
                """, (rs, rowNum) -> new AddressView(
                rs.getLong("id"),
                rs.getString("recipient_name"),
                rs.getString("phone"),
                rs.getString("province"),
                rs.getString("city"),
                rs.getString("district"),
                rs.getString("detail_address"),
                rs.getString("postal_code"),
                rs.getBoolean("is_default"),
                rs.getTimestamp("created_at").toLocalDateTime(),
                rs.getTimestamp("updated_at").toLocalDateTime()
        ), principal.merchantId(), principal.customerId(), addressId);
        if (rows.isEmpty()) {
            throw BusinessException.notFound("CUSTOMER_ADDRESS_NOT_FOUND", "收货地址不存在");
        }
        return rows.get(0);
    }

    /**
     * Reject an address that duplicates one the customer already saved
     * (same recipient, phone, region and detail after trimming/collapsing
     * whitespace and stripping phone separators). Runs under the customer
     * row lock taken by requireActiveCustomer(lock=true), so concurrent
     * saves of the same address cannot both pass. No unique index: existing
     * databases may already hold duplicates and must keep migrating.
     */
    private void requireNotDuplicate(
            ConsumerPrincipal principal, AddressCommand command, Long excludeId) {
        List<AddressView> existing = jdbc.query("""
                SELECT id, recipient_name, phone, province, city, district,
                       detail_address, postal_code, is_default, created_at, updated_at
                FROM customer_address
                WHERE merchant_id=? AND customer_id=? AND (? IS NULL OR id<>?)
                """, (rs, rowNum) -> new AddressView(
                rs.getLong("id"),
                rs.getString("recipient_name"),
                rs.getString("phone"),
                rs.getString("province"),
                rs.getString("city"),
                rs.getString("district"),
                rs.getString("detail_address"),
                rs.getString("postal_code"),
                rs.getBoolean("is_default"),
                rs.getTimestamp("created_at").toLocalDateTime(),
                rs.getTimestamp("updated_at").toLocalDateTime()
        ), principal.merchantId(), principal.customerId(), excludeId, excludeId);
        String key = duplicateKey(command.recipientName(), command.phone(),
                command.province(), command.city(), command.district(),
                command.detailAddress());
        for (AddressView address : existing) {
            if (key.equals(duplicateKey(address.recipientName(), address.phone(),
                    address.province(), address.city(), address.district(),
                    address.detailAddress()))) {
                throw BusinessException.conflict("CUSTOMER_ADDRESS_DUPLICATE",
                        "该收货地址已存在，请勿重复添加");
            }
        }
    }

    private static String duplicateKey(String recipient, String phone, String province,
                                       String city, String district, String detail) {
        return String.join("\u0001",
                normalize(recipient),
                phone == null ? "" : phone.replaceAll("[\\s()\\-]", ""),
                normalize(province), normalize(city), normalize(district),
                normalize(detail));
    }

    private static String normalize(String value) {
        return value == null ? "" : value.trim().replaceAll("\\s+", " ");
    }

    private String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    public record AddressCommand(
            String recipientName,
            String phone,
            String province,
            String city,
            String district,
            String detailAddress,
            String postalCode,
            boolean isDefault
    ) {}

    public record AddressView(
            long id,
            String recipientName,
            String phone,
            String province,
            String city,
            String district,
            String detailAddress,
            String postalCode,
            boolean isDefault,
            LocalDateTime createdAt,
            LocalDateTime updatedAt
    ) {}
}
