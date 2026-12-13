package com.jiejie.fahuo.app.web;

import com.jiejie.fahuo.app.service.ConsumerAddressService;
import com.jiejie.fahuo.app.service.ConsumerAddressService.AddressCommand;
import com.jiejie.fahuo.app.service.ConsumerAddressService.AddressView;
import com.jiejie.fahuo.auth.model.ConsumerPrincipal;
import com.jiejie.fahuo.common.api.ApiResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@Validated
@RequestMapping("/api/v1/consumer/addresses")
public class ConsumerAddressController {
    private final ConsumerAddressService addresses;

    public ConsumerAddressController(ConsumerAddressService addresses) {
        this.addresses = addresses;
    }

    @GetMapping
    public ApiResponse<List<AddressView>> list(
            @AuthenticationPrincipal ConsumerPrincipal principal) {
        return ApiResponse.success(addresses.list(principal));
    }

    @PostMapping
    public ApiResponse<AddressView> create(
            @Valid @RequestBody AddressRequest request,
            @AuthenticationPrincipal ConsumerPrincipal principal) {
        return ApiResponse.success(addresses.create(principal, request.toCommand()));
    }

    @PutMapping("/{addressId}")
    public ApiResponse<AddressView> update(
            @PathVariable long addressId,
            @Valid @RequestBody AddressRequest request,
            @AuthenticationPrincipal ConsumerPrincipal principal) {
        return ApiResponse.success(addresses.update(principal, addressId, request.toCommand()));
    }

    @PutMapping("/{addressId}/default")
    public ApiResponse<AddressView> setDefault(
            @PathVariable long addressId,
            @AuthenticationPrincipal ConsumerPrincipal principal) {
        return ApiResponse.success(addresses.setDefault(principal, addressId));
    }

    @DeleteMapping("/{addressId}")
    public ApiResponse<Void> delete(
            @PathVariable long addressId,
            @AuthenticationPrincipal ConsumerPrincipal principal) {
        addresses.delete(principal, addressId);
        return ApiResponse.success();
    }

    public record AddressRequest(
            @NotBlank @Size(max = 64) String recipientName,
            @NotBlank @Pattern(regexp = "^[0-9+() -]{6,24}$") String phone,
            @NotBlank @Size(max = 64) String province,
            @NotBlank @Size(max = 64) String city,
            @NotBlank @Size(max = 64) String district,
            @NotBlank @Size(max = 255) String detailAddress,
            @Size(max = 16) String postalCode,
            boolean isDefault
    ) {
        AddressCommand toCommand() {
            return new AddressCommand(recipientName, phone, province, city, district,
                    detailAddress, postalCode, isDefault);
        }
    }
}
