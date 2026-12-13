package com.jiejie.fahuo.app.web;

import com.jiejie.fahuo.auth.model.ConsumerPrincipal;
import com.jiejie.fahuo.common.api.ApiResponse;
import com.jiejie.fahuo.product.ConsumerPriceQuoteService;
import com.jiejie.fahuo.product.ConsumerPriceQuoteService.QuoteItemCommand;
import com.jiejie.fahuo.product.ConsumerPriceQuoteService.QuoteResult;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@Validated
@RequestMapping("/api/v1/pricing")
public class ConsumerPricingController {
    private final ConsumerPriceQuoteService quotes;

    public ConsumerPricingController(ConsumerPriceQuoteService quotes) {
        this.quotes = quotes;
    }

    /**
     * Public product quote endpoint. Customer identity and quote time are
     * deliberately server-controlled; clients cannot choose either value.
     */
    @PostMapping("/quote")
    public ApiResponse<QuoteResult> quote(
            @Valid @RequestBody PriceQuoteRequest request,
            @AuthenticationPrincipal ConsumerPrincipal principal
    ) {
        List<QuoteItemCommand> items = request.items().stream()
                .map(item -> new QuoteItemCommand(
                        item.skuId(), item.quantity(), item.livestreamActivityId()))
                .toList();
        return ApiResponse.success(quotes.quote(
                items,
                principal == null ? null : principal.customerId(),
                principal == null ? null : principal.merchantId()));
    }

    public record PriceQuoteRequest(
            @NotEmpty @Size(max = 50) List<@Valid QuoteItemRequest> items
    ) {}

    public record QuoteItemRequest(
            @NotNull @Min(1) Long skuId,
            @NotNull @Min(1) @Max(999) Integer quantity,
            @Min(1) Long livestreamActivityId
    ) {}
}
