package com.jiejie.fahuo.product;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.jiejie.fahuo.common.exception.BusinessException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Consumer-facing multi-item price quote.
 *
 * The public quote endpoint deliberately does not accept customerId or quotedAt
 * from the client. If a valid consumer JWT is present, the controller passes
 * its verified customer and merchant IDs; otherwise the quote is anonymous.
 */
@Service
public class ConsumerPriceQuoteService {
    private static final int MAX_ITEMS = 50;
    private static final int MAX_QUANTITY = 999;

    private final JdbcTemplate jdbc;
    private final SchemeEPricingService pricing;
    private final String merchantCode;

    public ConsumerPriceQuoteService(
            JdbcTemplate jdbc,
            SchemeEPricingService pricing,
            @Value("${fahuo.consumer.merchant-code:fahuo}") String merchantCode
    ) {
        this.jdbc = jdbc;
        this.pricing = pricing;
        this.merchantCode = merchantCode;
    }

    public QuoteResult quote(List<QuoteItemCommand> commands) {
        return quote(commands, null, null);
    }

    /**
     * customerId and customerMerchantId must come from a verified ConsumerPrincipal,
     * never from the request body.
     */
    public QuoteResult quote(
            List<QuoteItemCommand> commands,
            Long customerId,
            Long customerMerchantId
    ) {
        if (commands == null || commands.isEmpty() || commands.size() > MAX_ITEMS) {
            throw BusinessException.badRequest(
                    "PRICE_QUOTE_ITEMS_INVALID", "一次报价必须包含1至50个商品规格");
        }

        List<Long> merchantIds = jdbc.queryForList("""
                SELECT id FROM sys_merchant
                WHERE merchant_code=? AND status=1
                """, Long.class, merchantCode);
        if (merchantIds.isEmpty()) {
            throw BusinessException.notFound(
                    "CONSUMER_MERCHANT_NOT_CONFIGURED", "消费者商城尚未配置有效商家");
        }
        long merchantId = merchantIds.get(0);
        if (customerId != null && (customerMerchantId == null || customerMerchantId != merchantId)) {
            throw BusinessException.forbidden(
                    "CONSUMER_MERCHANT_MISMATCH", "当前消费者身份不属于本商城");
        }

        for (QuoteItemCommand command : commands) {
            if (command == null || command.skuId() == null || command.skuId() < 1
                    || command.quantity() < 1 || command.quantity() > MAX_QUANTITY
                    || (command.livestreamActivityId() != null && command.livestreamActivityId() < 1)) {
                throw BusinessException.badRequest(
                        "PRICE_QUOTE_ITEM_INVALID", "商品规格、购买数量或直播活动参数不正确");
            }
        }
        requirePublicSkus(merchantId, commands);

        LocalDateTime quotedAt = LocalDateTime.now();
        List<QuoteLine> lines = new ArrayList<>();
        BigDecimal total = BigDecimal.ZERO;
        boolean allPricesAvailable = true;

        for (QuoteItemCommand command : commands) {

            SchemeEPricingService.PriceQuote quote = pricing.quote(
                    merchantId, command.skuId(), customerId,
                    command.livestreamActivityId(), quotedAt);

            BigDecimal unitPrice = quote.finalPrice();
            BigDecimal lineAmount = unitPrice == null
                    ? null : unitPrice.multiply(BigDecimal.valueOf(command.quantity()));
            boolean priceAvailable = unitPrice != null;
            if (priceAvailable) {
                total = total.add(lineAmount);
            } else {
                allPricesAvailable = false;
            }

            lines.add(new QuoteLine(
                    quote.productId(), quote.productName(), quote.skuId(), quote.skuCode(),
                    command.quantity(), command.livestreamActivityId(),
                    quote.productBasePrice(), quote.skuBasePrice(),
                    quote.customerPrice(), quote.livestreamPrice(),
                    unitPrice, lineAmount, quote.priceSource(),
                    priceAvailable, quote.resolutionReason()));
        }

        return new QuoteResult(
                allPricesAvailable ? "READY" : "PRICE_UNAVAILABLE",
                lines,
                allPricesAvailable ? total : null,
                quotedAt);
    }

    /**
     * Consumer quotes are catalogue-only (V7-028): a SHARE_ONLY product
     * must not be price-probed through the public quote endpoint by
     * guessing its SKU id, anonymously or logged in. Cart/order callers
     * already quote only sellable (PUBLIC) rows, so this gate changes
     * nothing for them; the admin Scheme E preview uses the pricing
     * service directly and is unaffected.
     */
    private void requirePublicSkus(long merchantId, List<QuoteItemCommand> commands) {
        Set<Long> requested = commands.stream()
                .map(QuoteItemCommand::skuId).collect(Collectors.toSet());
        String placeholders = String.join(",", java.util.Collections.nCopies(requested.size(), "?"));
        List<Object> args = new ArrayList<>();
        args.add(merchantId);
        args.addAll(requested);
        String sql = "SELECT s.id FROM product_sku s"
                + " JOIN product p ON p.merchant_id=s.merchant_id AND p.id=s.product_id"
                + " WHERE s.merchant_id=? AND s.id IN (" + placeholders + ")"
                + " AND s.deleted=0 AND s.status=1"
                + " AND p.status=1 AND p.deleted=0 AND p.visibility='PUBLIC'";
        Set<Long> publicSkuIds = new HashSet<>(
                jdbc.queryForList(sql, Long.class, args.toArray()));
        if (!publicSkuIds.containsAll(requested)) {
            throw BusinessException.notFound(
                    "SKU_NOT_FOUND", "商品规格不存在或当前不可销售");
        }
    }

    public record QuoteItemCommand(
            Long skuId,
            int quantity,
            Long livestreamActivityId
    ) {}

    public record QuoteResult(
            String status,
            List<QuoteLine> items,
            // No mini-program dependency (V7-028): the client renders
            // per-line amounts; the total and quote time stay available
            // to backend callers through the accessors only.
            @JsonIgnore BigDecimal totalAmount,
            @JsonIgnore LocalDateTime quotedAt
    ) {
        public QuoteResult {
            items = List.copyOf(items);
        }
    }

    public record QuoteLine(
            long productId,
            // Echo fields with no mini-program dependency (V7-028);
            // kept for backend snapshots via the accessors.
            @JsonIgnore String productName,
            long skuId,
            @JsonIgnore String skuCode,
            int quantity,
            Long livestreamActivityId,
            // Internal price composition (V7-028): kept for the order
            // snapshot, never serialized to the public quote caller.
            // The caller gets the payable unit price, its source, and
            // whether a livestream price hit -- not the base/customer
            // price ladder it could scrape anonymously.
            @JsonIgnore BigDecimal productBasePrice,
            @JsonIgnore BigDecimal skuBasePrice,
            @JsonIgnore BigDecimal customerPrice,
            @JsonIgnore BigDecimal livestreamPrice,
            BigDecimal unitPrice,
            BigDecimal lineAmount,
            String priceSource,
            boolean priceAvailable,
            // Internal resolution code (cart view maps it separately);
            // the public caller only needs priceAvailable.
            @JsonIgnore String unavailableReason
    ) {
        // Explicit property: a derived getter on a record is not
        // serialized by default, which silently broke the mini
        // program's livestream-hit notice (V7-028 verification).
        @JsonProperty
        public boolean livestreamPriceHit() { return livestreamPrice != null; }
    }
}
