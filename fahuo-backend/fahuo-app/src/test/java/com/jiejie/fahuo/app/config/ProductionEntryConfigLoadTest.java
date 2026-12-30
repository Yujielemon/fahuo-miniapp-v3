package com.jiejie.fahuo.app.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P0-7 v2: production-entry guard through the real Spring Boot config-data
 * loading path (packaged application.yml / application-dev.yml /
 * application-prod.yml), not a hand-built MockEnvironment.
 *
 * <p>The systemd unit passes {@code --fahuo.production-entry=true} on the
 * ExecStart command line and {@code Environment=SPRING_PROFILES_ACTIVE=prod}
 * as the default. Per systemd.exec, a same-name variable in EnvironmentFile
 * overrides the unit's Environment= value, so the env file can still turn
 * the final profile into dev; the marker is what makes that fail fast.
 * Here the final SPRING_PROFILES_ACTIVE value (after systemd precedence)
 * and the mock-payment switch are supplied as synthetic default properties,
 * and the marker as a real command-line argument, exactly as ExecStart does.
 *
 * <p>Only the guard bean is imported: no datasource, Redis or web server is
 * started, and all values are synthetic.
 */
class ProductionEntryConfigLoadTest {

    @Configuration
    @Import(ProductionConfigGuard.class)
    static class GuardOnlyConfig {
    }

    @Test
    void envFileOmitsProfileUnitDefaultProdStartsWithDocsAndMockOff() {
        // env file has no SPRING_PROFILES_ACTIVE: unit Environment=prod wins.
        try (ConfigurableApplicationContext ctx = run(true,
                "SPRING_PROFILES_ACTIVE=prod")) {
            assertEquals(List.of("prod"),
                    List.of(ctx.getEnvironment().getActiveProfiles()));
            assertEquals(Boolean.FALSE, ctx.getEnvironment().getProperty(
                    "springdoc.api-docs.enabled", Boolean.class),
                    "application-prod.yml must disable API docs by default");
            assertEquals(Boolean.FALSE, ctx.getEnvironment().getProperty(
                    "springdoc.swagger-ui.enabled", Boolean.class));
            assertEquals(Boolean.FALSE, ctx.getEnvironment().getProperty(
                    "fahuo.share.mock-payment-enabled", Boolean.class));
            assertEquals(Boolean.TRUE, ctx.getEnvironment().getProperty(
                    "fahuo.production-entry", Boolean.class));
        }
    }

    @Test
    void productionEntryWithExplicitDevFromEnvFileFails() {
        // .env.example copied to production: EnvironmentFile dev overrides
        // the unit's Environment=prod; only the marker can catch this.
        assertStartupFails("production-entry", true,
                "SPRING_PROFILES_ACTIVE=dev");
    }

    @Test
    void productionEntryWithMixedProdDevFails() {
        assertStartupFails("prod", true,
                "SPRING_PROFILES_ACTIVE=prod,dev");
    }

    @Test
    void productionEntryWithoutProdFails() {
        assertStartupFails("production-entry", true,
                "SPRING_PROFILES_ACTIVE=staging");
    }

    @Test
    void productionEntryProdWithMockPaymentEnabledFails() {
        assertStartupFails("mock-payment", true,
                "SPRING_PROFILES_ACTIVE=prod",
                "FAHUO_SHARE_MOCK_PAYMENT_ENABLED=true");
    }

    @Test
    void productionEntryProdPlusAuxiliaryProfileStarts() {
        // No auxiliary profile exists in the repo today (only dev/prod
        // config files); a non-dev auxiliary alongside prod must not be
        // rejected, so future profiles are not collateral damage.
        try (ConfigurableApplicationContext ctx = run(true,
                "SPRING_PROFILES_ACTIVE=prod,metrics")) {
            assertTrue(List.of(ctx.getEnvironment().getActiveProfiles())
                    .contains("prod"));
            assertFalse(List.of(ctx.getEnvironment().getActiveProfiles())
                    .contains("dev"));
        }
    }

    @Test
    void localDevWithMockPaymentStillStartsWithoutMarker() {
        try (ConfigurableApplicationContext ctx = run(false,
                "SPRING_PROFILES_ACTIVE=dev",
                "FAHUO_SHARE_MOCK_PAYMENT_ENABLED=true")) {
            assertEquals(List.of("dev"),
                    List.of(ctx.getEnvironment().getActiveProfiles()));
            assertEquals(Boolean.TRUE, ctx.getEnvironment().getProperty(
                    "fahuo.share.mock-payment-enabled", Boolean.class));
        }
    }

    @Test
    void noProfileNoMarkerKeepsLocalDevDefault() {
        // Local/CI default from application.yml must be preserved.
        try (ConfigurableApplicationContext ctx = run(false)) {
            assertEquals(List.of("dev"),
                    List.of(ctx.getEnvironment().getActiveProfiles()));
        }
    }

    @Test
    void devPlusStagingWithMockPaymentFails() {
        // Pure-dev rule: mock payment accepts exactly [dev], nothing else.
        assertStartupFails("mock-payment", false,
                "SPRING_PROFILES_ACTIVE=dev,staging",
                "FAHUO_SHARE_MOCK_PAYMENT_ENABLED=true");
    }

    private ConfigurableApplicationContext run(boolean productionEntry,
                                               String... properties) {
        String[] defaults = new String[properties.length + 3];
        System.arraycopy(properties, 0, defaults, 0, properties.length);
        // Synthetic placeholders required by application.yml; never connected to.
        defaults[properties.length] = "FAHUO_DB_PASSWORD=synthetic-test-only";
        defaults[properties.length + 1] = "FAHUO_REDIS_PASSWORD=synthetic-test-only";
        defaults[properties.length + 2] =
                "FAHUO_JWT_SECRET_BASE64=c3ludGhldGljLXRlc3Qtb25seQ==";
        SpringApplicationBuilder builder = new SpringApplicationBuilder(GuardOnlyConfig.class)
                .web(WebApplicationType.NONE)
                .properties(defaults)
                .logStartupInfo(false);
        return productionEntry
                ? builder.run("--fahuo.production-entry=true")
                : builder.run();
    }

    private void assertStartupFails(String expectedInChain, boolean productionEntry,
                                    String... properties) {
        Exception ex = assertThrows(Exception.class,
                () -> run(productionEntry, properties).close());
        StringBuilder chain = new StringBuilder();
        for (Throwable t = ex; t != null; t = t.getCause()) {
            chain.append(t.getClass().getSimpleName()).append(": ")
                    .append(t.getMessage()).append('\n');
        }
        assertTrue(chain.toString().contains(expectedInChain),
                "startup failure chain should mention " + expectedInChain
                        + " but was:\n" + chain);
    }
}
