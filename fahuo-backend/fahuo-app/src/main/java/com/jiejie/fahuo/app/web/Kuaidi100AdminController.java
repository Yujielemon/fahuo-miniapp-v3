package com.jiejie.fahuo.app.web;

import com.jiejie.fahuo.app.logistics.Kuaidi100CredentialCipher;
import com.jiejie.fahuo.app.logistics.Kuaidi100ElectronicWaybillClient;
import com.jiejie.fahuo.app.logistics.Kuaidi100LogisticsGateway;
import com.jiejie.fahuo.app.logistics.Kuaidi100SubscriptionOutboxWorker;
import com.jiejie.fahuo.app.service.Kuaidi100AccountService;
import com.jiejie.fahuo.auth.model.StaffPrincipal;
import com.jiejie.fahuo.common.api.ApiResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1/admin/logistics/kuaidi100")
@PreAuthorize("hasAuthority('LOGISTICS_READ')")
public class Kuaidi100AdminController {
    private final Kuaidi100AccountService accounts;
    private final Kuaidi100CredentialCipher cipher;
    private final Kuaidi100ElectronicWaybillClient labelClient;
    private final Kuaidi100LogisticsGateway queryGateway;
    private final Kuaidi100SubscriptionOutboxWorker subscriptions;

    public Kuaidi100AdminController(Kuaidi100AccountService accounts,Kuaidi100CredentialCipher cipher,
            Kuaidi100ElectronicWaybillClient labelClient,Kuaidi100LogisticsGateway queryGateway,
            Kuaidi100SubscriptionOutboxWorker subscriptions) {
        this.accounts=accounts;this.cipher=cipher;this.labelClient=labelClient;this.queryGateway=queryGateway;this.subscriptions=subscriptions;
    }

    @GetMapping("/status")
    public ApiResponse<Kuaidi100Status> status() {
        return ApiResponse.success(new Kuaidi100Status(queryGateway.enabled(),queryGateway.subscriptionEnabled(),
                queryGateway.callbackEnabled(),labelClient.enabled(),cipher.configured()));
    }

    @PostMapping("/waybills/{id}/subscription-retry")
    @PreAuthorize("hasAuthority('LOGISTICS_READ') and hasAuthority('LOGISTICS_SYNC')")
    public ApiResponse<Kuaidi100SubscriptionOutboxWorker.JobView> retrySubscription(
            @AuthenticationPrincipal StaffPrincipal p,@PathVariable long id) {
        return ApiResponse.success(subscriptions.retry(p.merchantId(),p.staffId(),id));
    }

    @GetMapping("/carriers")
    public ApiResponse<List<Kuaidi100AccountService.Carrier>> carriers() {
        return ApiResponse.success(accounts.carriers());
    }

    @GetMapping("/accounts")
    public ApiResponse<List<Kuaidi100AccountService.AccountView>> accounts(
            @AuthenticationPrincipal StaffPrincipal p,@RequestParam long warehouseId) {
        return ApiResponse.success(accounts.accounts(p.merchantId(),warehouseId));
    }

    @PostMapping("/accounts")
    @PreAuthorize("hasAuthority('LOGISTICS_READ') and hasAuthority('LOGISTICS_ACCOUNT_MANAGE')")
    public ApiResponse<Kuaidi100AccountService.AccountView> createAccount(
            @AuthenticationPrincipal StaffPrincipal p,@RequestBody Kuaidi100AccountService.AccountCommand c) {
        return ApiResponse.success(accounts.saveAccount(p.merchantId(),p.staffId(),c));
    }

    @PutMapping("/accounts/{id}")
    @PreAuthorize("hasAuthority('LOGISTICS_READ') and hasAuthority('LOGISTICS_ACCOUNT_MANAGE')")
    public ApiResponse<Kuaidi100AccountService.AccountView> updateAccount(
            @AuthenticationPrincipal StaffPrincipal p,@PathVariable long id,@RequestBody Kuaidi100AccountService.AccountCommand c) {
        var command=new Kuaidi100AccountService.AccountCommand(id,c.warehouseId(),c.carrierCode(),
                c.accountName(),c.enabled(),c.credentials());
        return ApiResponse.success(accounts.saveAccount(p.merchantId(),p.staffId(),command));
    }

    @PostMapping("/accounts/{id}/disable")
    @PreAuthorize("hasAuthority('LOGISTICS_READ') and hasAuthority('LOGISTICS_ACCOUNT_MANAGE')")
    public ApiResponse<Void> disableAccount(@AuthenticationPrincipal StaffPrincipal p,@PathVariable long id) {
        accounts.disableAccount(p.merchantId(),id,p.staffId());
        return ApiResponse.success(null);
    }

    @GetMapping("/sender")
    public ApiResponse<Kuaidi100AccountService.SenderProfile> sender(
            @AuthenticationPrincipal StaffPrincipal p,@RequestParam long warehouseId) {
        return ApiResponse.success(accounts.sender(p.merchantId(),warehouseId));
    }

    @PutMapping("/sender")
    @PreAuthorize("hasAuthority('LOGISTICS_READ') and hasAuthority('LOGISTICS_ACCOUNT_MANAGE')")
    public ApiResponse<Kuaidi100AccountService.SenderProfile> saveSender(
            @AuthenticationPrincipal StaffPrincipal p,@RequestBody Kuaidi100AccountService.SenderCommand c) {
        return ApiResponse.success(accounts.saveSender(p.merchantId(),p.staffId(),c));
    }

    @GetMapping("/policies")
    public ApiResponse<List<Kuaidi100AccountService.PolicyView>> policies(
            @AuthenticationPrincipal StaffPrincipal p,@RequestParam long warehouseId) {
        return ApiResponse.success(accounts.policies(p.merchantId(),warehouseId));
    }

    @PutMapping("/policies")
    @PreAuthorize("hasAuthority('LOGISTICS_READ') and hasAuthority('LOGISTICS_POLICY_MANAGE')")
    public ApiResponse<List<Kuaidi100AccountService.PolicyView>> savePolicies(
            @AuthenticationPrincipal StaffPrincipal p,@RequestBody PolicyBatch c) {
        if(c==null||c.warehouseId()==null)throw new IllegalArgumentException("warehouseId is required");
        return ApiResponse.success(accounts.savePolicies(p.merchantId(),p.staffId(),c.warehouseId(),c.policies()));
    }

    public record PolicyBatch(Long warehouseId,List<Kuaidi100AccountService.PolicyCommand> policies) {}
    public record Kuaidi100Status(boolean queryEnabled,boolean subscriptionEnabled,
            boolean trackCallbackReady,boolean electronicWaybillApiEnabled,boolean accountEncryptionKeyConfigured) {}
}
