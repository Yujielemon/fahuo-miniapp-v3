package com.jiejie.fahuo.app.config;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P0-7: startup guard against a production entry point silently running
 * with development configuration. Synthetic properties only.
 */
class ProductionConfigGuardTest {

    @Test
    void devWithMockPaymentStarts() {
        assertDoesNotThrow(() -> guard(new String[]{"dev"}, true).validate());
    }

    @Test
    void prodWithoutMockPaymentStarts() {
        assertDoesNotThrow(() -> guard(new String[]{"prod"}, false).validate());
    }

    @Test
    void noExplicitProfileWithoutMockPaymentStarts() {
        // application.yml defaults the profile to dev for local/CI startup;
        // the guard itself must not break a plain context.
        assertDoesNotThrow(() -> guard(new String[]{}, false).validate());
    }

    @Test
    void prodAndDevTogetherFailFast() {
        var ex = assertThrows(IllegalStateException.class,
                () -> guard(new String[]{"prod", "dev"}, false).validate());
        assertTrue(ex.getMessage().contains("prod"));
    }

    @Test
    void prodWithMockPaymentFailsFast() {
        var ex = assertThrows(IllegalStateException.class,
                () -> guard(new String[]{"prod"}, true).validate());
        assertTrue(ex.getMessage().contains("mock-payment"));
    }

    @Test
    void unknownProfileWithMockPaymentFailsFast() {
        assertThrows(IllegalStateException.class,
                () -> guard(new String[]{"production"}, true).validate());
    }

    @Test
    void noProfileWithMockPaymentFailsFast() {
        assertThrows(IllegalStateException.class,
                () -> guard(new String[]{}, true).validate());
    }

    // ------------------------------------------------------------------
    // Production-entry marker (--fahuo.production-entry=true on ExecStart)
    // ------------------------------------------------------------------

    @Test
    void productionEntryWithOnlyDevFailsFast() {
        // systemd EnvironmentFile dev overrides the unit's Environment=prod,
        // leaving only dev active; the marker must catch exactly this.
        var ex = assertThrows(IllegalStateException.class,
                () -> guard(new String[]{"dev"}, false, true).validate());
        assertTrue(ex.getMessage().contains("production-entry"));
    }

    @Test
    void productionEntryWithoutProdFailsFast() {
        assertThrows(IllegalStateException.class,
                () -> guard(new String[]{"staging"}, false, true).validate());
        assertThrows(IllegalStateException.class,
                () -> guard(new String[]{}, false, true).validate());
    }

    @Test
    void productionEntryWithProdStarts() {
        assertDoesNotThrow(() -> guard(new String[]{"prod"}, false, true).validate());
    }

    @Test
    void productionEntryWithProdPlusAuxiliaryProfileStarts() {
        // No auxiliary profile exists in the repo today; prod plus a
        // non-dev auxiliary must not be rejected.
        assertDoesNotThrow(
                () -> guard(new String[]{"prod", "metrics"}, false, true).validate());
    }

    @Test
    void productionEntryExplicitlyFalseKeepsDevBehaviour() {
        assertDoesNotThrow(() -> guard(new String[]{"dev"}, true, false).validate());
    }

    // ------------------------------------------------------------------
    // Mock payment: pure dev only (exactly [dev])
    // ------------------------------------------------------------------

    @Test
    void devPlusStagingWithMockPaymentFailsFast() {
        assertThrows(IllegalStateException.class,
                () -> guard(new String[]{"dev", "staging"}, true).validate());
    }

    @Test
    void devPlusProdWithMockPaymentFailsFast() {
        assertThrows(IllegalStateException.class,
                () -> guard(new String[]{"dev", "prod"}, true).validate());
    }

    @Test
    void devPlusStagingWithoutMockPaymentStarts() {
        assertDoesNotThrow(
                () -> guard(new String[]{"dev", "staging"}, false).validate());
    }

    private ProductionConfigGuard guard(String[] profiles, boolean mockPayment) {
        return guard(profiles, mockPayment, null);
    }

    private ProductionConfigGuard guard(String[] profiles, boolean mockPayment,
                                        Boolean productionEntry) {
        MockEnvironment env = new MockEnvironment();
        env.setActiveProfiles(profiles);
        env.setProperty("fahuo.share.mock-payment-enabled", String.valueOf(mockPayment));
        if (productionEntry != null) {
            env.setProperty("fahuo.production-entry", String.valueOf(productionEntry));
        }
        return new ProductionConfigGuard(env);
    }
}
