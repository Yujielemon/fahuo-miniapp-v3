package com.jiejie.fahuo.product;

import com.jiejie.fahuo.common.exception.BusinessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * Generic Scheme E rule configuration and version history.
 *
 * Rule type, condition, action, precedence and stacking semantics remain data-driven.
 * This class intentionally does not invent or execute any business-specific rule
 * semantics before the original Scheme E catalogue has been restored.
 */
@Service
public class PriceRuleService {
    private final JdbcTemplate jdbc;

    public PriceRuleService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public PriceRulePage list(long merchantId, String keyword, String ruleType, Integer status,
                              int rawPage, int rawPageSize) {
        int page = Math.max(1, rawPage);
        int pageSize = Math.min(100, Math.max(1, rawPageSize));
        StringBuilder where = new StringBuilder(" WHERE merchant_id=? ");
        List<Object> args = new ArrayList<>();
        args.add(merchantId);
        if (StringUtils.hasText(keyword)) {
            where.append(" AND (rule_code LIKE ? OR rule_name LIKE ?)");
            String like = "%" + keyword.trim() + "%";
            args.add(like);
            args.add(like);
        }
        if (StringUtils.hasText(ruleType)) {
            where.append(" AND rule_type=?");
            args.add(ruleType.trim());
        }
        if (status != null) {
            where.append(" AND status=?");
            args.add(status);
        }
        Long totalValue = jdbc.queryForObject(
                "SELECT COUNT(*) FROM price_rule" + where, Long.class, args.toArray());
        long total = totalValue == null ? 0 : totalValue;
        List<Object> pageArgs = new ArrayList<>(args);
        pageArgs.add(pageSize);
        pageArgs.add((page - 1) * pageSize);
        List<PriceRuleView> items = jdbc.query("""
                SELECT id, rule_code, rule_name, rule_type, scope_type, scope_json,
                       condition_json, action_json, priority, stacking_policy,
                       effective_from, effective_to, version, status, created_at, updated_at
                FROM price_rule
                """ + where + " " + """
                ORDER BY updated_at DESC, id DESC
                LIMIT ? OFFSET ?
                """, (rs, rowNum) -> mapRule(rs), pageArgs.toArray());
        return new PriceRulePage(items, total, page, pageSize);
    }

    public PriceRuleView get(long merchantId, long ruleId) {
        List<PriceRuleView> rows = jdbc.query("""
                SELECT id, rule_code, rule_name, rule_type, scope_type, scope_json,
                       condition_json, action_json, priority, stacking_policy,
                       effective_from, effective_to, version, status, created_at, updated_at
                FROM price_rule WHERE merchant_id=? AND id=?
                """, (rs, rowNum) -> mapRule(rs), merchantId, ruleId);
        if (rows.isEmpty()) throw notFound();
        return rows.get(0);
    }

    @Transactional
    public long create(long merchantId, long operatorId, PriceRuleCommand command) {
        validate(command);
        ensureUniqueCode(merchantId, command.ruleCode(), null);
        KeyHolder key = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            PreparedStatement ps = connection.prepareStatement("""
                    INSERT INTO price_rule
                      (merchant_id, rule_code, rule_name, rule_type, scope_type,
                       scope_json, condition_json, action_json, priority, stacking_policy,
                       effective_from, effective_to, version, status, created_by, updated_by,
                       created_at, updated_at)
                    VALUES (?, ?, ?, ?, ?, CAST(? AS JSON), CAST(? AS JSON), CAST(? AS JSON),
                            ?, ?, ?, ?, 1, 0, ?, ?, NOW(3), NOW(3))
                    """, Statement.RETURN_GENERATED_KEYS);
            ps.setLong(1, merchantId);
            ps.setString(2, command.ruleCode().trim());
            ps.setString(3, command.ruleName().trim());
            ps.setString(4, command.ruleType().trim());
            ps.setString(5, command.scopeType().trim());
            ps.setString(6, normalizedJson(command.scopeJson()));
            ps.setString(7, normalizedJson(command.conditionJson()));
            ps.setString(8, normalizedJson(command.actionJson()));
            ps.setInt(9, command.priority() == null ? 0 : command.priority());
            ps.setString(10, normalizedStackingPolicy(command.stackingPolicy()));
            ps.setObject(11, command.effectiveFrom());
            ps.setObject(12, command.effectiveTo());
            ps.setLong(13, operatorId);
            ps.setLong(14, operatorId);
            return ps;
        }, key);
        long id = generatedId(key);
        insertHistory(merchantId, id, 1, "CREATE", null, operatorId);
        return id;
    }

    @Transactional
    public void update(long merchantId, long operatorId, long ruleId, PriceRuleCommand command) {
        validate(command);
        PriceRuleView before = getForUpdate(merchantId, ruleId);
        ensureUniqueCode(merchantId, command.ruleCode(), ruleId);
        int nextVersion = before.version() + 1;
        jdbc.update("""
                UPDATE price_rule
                SET rule_code=?, rule_name=?, rule_type=?, scope_type=?,
                    scope_json=CAST(? AS JSON), condition_json=CAST(? AS JSON),
                    action_json=CAST(? AS JSON), priority=?, stacking_policy=?,
                    effective_from=?, effective_to=?, version=?, updated_by=?, updated_at=NOW(3)
                WHERE merchant_id=? AND id=?
                """,
                command.ruleCode().trim(), command.ruleName().trim(), command.ruleType().trim(),
                command.scopeType().trim(), normalizedJson(command.scopeJson()),
                normalizedJson(command.conditionJson()), normalizedJson(command.actionJson()),
                command.priority() == null ? 0 : command.priority(),
                normalizedStackingPolicy(command.stackingPolicy()),
                command.effectiveFrom(), command.effectiveTo(), nextVersion, operatorId,
                merchantId, ruleId);
        insertHistory(merchantId, ruleId, nextVersion, "UPDATE", before, operatorId);
    }

    @Transactional
    public void setStatus(long merchantId, long operatorId, long ruleId, int status) {
        if (status != 0 && status != 1) {
            throw BusinessException.badRequest("PRICE_RULE_STATUS_INVALID", "价格规则状态不正确");
        }
        PriceRuleView before = getForUpdate(merchantId, ruleId);
        if (before.status() == status) return;
        int nextVersion = before.version() + 1;
        jdbc.update("""
                UPDATE price_rule
                SET status=?, version=?, updated_by=?, updated_at=NOW(3)
                WHERE merchant_id=? AND id=?
                """, status, nextVersion, operatorId, merchantId, ruleId);
        insertHistory(merchantId, ruleId, nextVersion,
                status == 1 ? "ENABLE" : "DISABLE", before, operatorId);
    }

    public List<PriceRuleHistoryView> history(long merchantId, long ruleId) {
        get(merchantId, ruleId);
        return jdbc.query("""
                SELECT id, rule_version, change_type, before_snapshot, after_snapshot,
                       operator_id, created_at
                FROM price_rule_history
                WHERE merchant_id=? AND price_rule_id=?
                ORDER BY rule_version DESC
                LIMIT 100
                """, (rs, rowNum) -> new PriceRuleHistoryView(
                rs.getLong("id"),
                rs.getInt("rule_version"),
                rs.getString("change_type"),
                rs.getString("before_snapshot"),
                rs.getString("after_snapshot"),
                nullableLong(rs, "operator_id"),
                rs.getTimestamp("created_at").toLocalDateTime()
        ), merchantId, ruleId);
    }

    private PriceRuleView getForUpdate(long merchantId, long ruleId) {
        List<PriceRuleView> rows = jdbc.query("""
                SELECT id, rule_code, rule_name, rule_type, scope_type, scope_json,
                       condition_json, action_json, priority, stacking_policy,
                       effective_from, effective_to, version, status, created_at, updated_at
                FROM price_rule WHERE merchant_id=? AND id=? FOR UPDATE
                """, (rs, rowNum) -> mapRule(rs), merchantId, ruleId);
        if (rows.isEmpty()) throw notFound();
        return rows.get(0);
    }

    private void validate(PriceRuleCommand command) {
        if (command == null
                || !StringUtils.hasText(command.ruleCode())
                || !StringUtils.hasText(command.ruleName())
                || !StringUtils.hasText(command.ruleType())
                || !StringUtils.hasText(command.scopeType())) {
            throw BusinessException.badRequest("PRICE_RULE_REQUIRED", "规则编码、名称、类型和适用范围不能为空");
        }
        if (command.ruleCode().trim().length() > 64
                || command.ruleName().trim().length() > 128
                || command.ruleType().trim().length() > 32
                || command.scopeType().trim().length() > 32) {
            throw BusinessException.badRequest("PRICE_RULE_FIELD_TOO_LONG", "价格规则字段长度超出限制");
        }
        validateJson(command.scopeJson(), "适用范围");
        validateJson(command.conditionJson(), "触发条件");
        validateJson(command.actionJson(), "价格动作");
        String policy = normalizedStackingPolicy(command.stackingPolicy());
        if (policy.length() > 24) {
            throw BusinessException.badRequest("PRICE_RULE_POLICY_TOO_LONG", "规则叠加策略编码不能超过24个字符");
        }
        if (command.effectiveFrom() != null && command.effectiveTo() != null
                && !command.effectiveFrom().isBefore(command.effectiveTo())) {
            throw BusinessException.badRequest("PRICE_RULE_EFFECTIVE_PERIOD_INVALID", "规则生效时间必须早于失效时间");
        }
    }

    private void validateJson(String value, String field) {
        String json = normalizedJson(value);
        if (json.length() > 20000) {
            throw BusinessException.badRequest("PRICE_RULE_JSON_TOO_LONG", field + "配置不能超过20000个字符");
        }
        Integer valid = jdbc.queryForObject("SELECT JSON_VALID(?)", Integer.class, json);
        if (valid == null || valid != 1) {
            throw BusinessException.badRequest("PRICE_RULE_JSON_INVALID", field + "必须是有效的 JSON");
        }
    }

    private void ensureUniqueCode(long merchantId, String code, Long excludedId) {
        Integer count = excludedId == null
                ? jdbc.queryForObject("SELECT COUNT(*) FROM price_rule WHERE merchant_id=? AND rule_code=?",
                    Integer.class, merchantId, code.trim())
                : jdbc.queryForObject("SELECT COUNT(*) FROM price_rule WHERE merchant_id=? AND rule_code=? AND id<>?",
                    Integer.class, merchantId, code.trim(), excludedId);
        if (count != null && count > 0) {
            throw BusinessException.conflict("PRICE_RULE_CODE_EXISTS", "价格规则编码已存在");
        }
    }

    private void insertHistory(long merchantId, long ruleId, int version, String changeType,
                               PriceRuleView before, long operatorId) {
        String beforeJson = before == null ? null : jdbc.queryForObject("""
                SELECT JSON_OBJECT(
                    'ruleCode', ?, 'ruleName', ?, 'ruleType', ?, 'scopeType', ?,
                    'scope', CAST(? AS JSON), 'condition', CAST(? AS JSON), 'action', CAST(? AS JSON),
                    'priority', ?, 'stackingPolicy', ?, 'effectiveFrom', ?, 'effectiveTo', ?,
                    'version', ?, 'status', ?
                )
                """, String.class,
                before.ruleCode(), before.ruleName(), before.ruleType(), before.scopeType(),
                before.scopeJson(), before.conditionJson(), before.actionJson(),
                before.priority(), before.stackingPolicy(), before.effectiveFrom(), before.effectiveTo(),
                before.version(), before.status());
        jdbc.update("""
                INSERT INTO price_rule_history
                  (merchant_id, price_rule_id, rule_version, change_type,
                   before_snapshot, after_snapshot, operator_id, created_at)
                VALUES (?, ?, ?, ?, ?, (
                    SELECT JSON_OBJECT(
                        'ruleCode', rule_code, 'ruleName', rule_name, 'ruleType', rule_type,
                        'scopeType', scope_type, 'scope', scope_json, 'condition', condition_json,
                        'action', action_json, 'priority', priority, 'stackingPolicy', stacking_policy,
                        'effectiveFrom', effective_from, 'effectiveTo', effective_to,
                        'version', version, 'status', status
                    ) FROM price_rule WHERE merchant_id=? AND id=?
                ), ?, NOW(3))
                """, merchantId, ruleId, version, changeType, beforeJson, merchantId, ruleId, operatorId);
    }

    private static PriceRuleView mapRule(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new PriceRuleView(
                rs.getLong("id"), rs.getString("rule_code"), rs.getString("rule_name"),
                rs.getString("rule_type"), rs.getString("scope_type"),
                rs.getString("scope_json"), rs.getString("condition_json"),
                rs.getString("action_json"), rs.getInt("priority"),
                rs.getString("stacking_policy"), toLocalDateTime(rs.getTimestamp("effective_from")),
                toLocalDateTime(rs.getTimestamp("effective_to")), rs.getInt("version"),
                rs.getInt("status"), rs.getTimestamp("created_at").toLocalDateTime(),
                rs.getTimestamp("updated_at").toLocalDateTime());
    }

    private static String normalizedJson(String value) {
        return StringUtils.hasText(value) ? value.trim() : "{}";
    }

    private static String normalizedStackingPolicy(String value) {
        return StringUtils.hasText(value) ? value.trim().toUpperCase() : "UNSPECIFIED";
    }

    private static LocalDateTime toLocalDateTime(java.sql.Timestamp value) {
        return value == null ? null : value.toLocalDateTime();
    }

    private static Long nullableLong(java.sql.ResultSet rs, String column) throws java.sql.SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }

    private static long generatedId(KeyHolder key) {
        Number number = key.getKey();
        if (number == null) throw new IllegalStateException("数据库未返回新记录 ID");
        return number.longValue();
    }

    private static BusinessException notFound() {
        return BusinessException.notFound("PRICE_RULE_NOT_FOUND", "价格规则不存在");
    }

    public record PriceRuleCommand(
            String ruleCode, String ruleName, String ruleType, String scopeType,
            String scopeJson, String conditionJson, String actionJson, Integer priority,
            String stackingPolicy, LocalDateTime effectiveFrom, LocalDateTime effectiveTo
    ) {}

    public record PriceRulePage(List<PriceRuleView> items, long total, int page, int pageSize) {}

    public record PriceRuleView(
            long id, String ruleCode, String ruleName, String ruleType, String scopeType,
            String scopeJson, String conditionJson, String actionJson, int priority,
            String stackingPolicy, LocalDateTime effectiveFrom, LocalDateTime effectiveTo,
            int version, int status, LocalDateTime createdAt, LocalDateTime updatedAt
    ) {}

    public record PriceRuleHistoryView(
            long id, int ruleVersion, String changeType, String beforeSnapshot,
            String afterSnapshot, Long operatorId, LocalDateTime createdAt
    ) {}
}
