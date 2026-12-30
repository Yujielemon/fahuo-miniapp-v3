package com.jiejie.fahuo.app.config;

import com.jiejie.fahuo.app.security.ApiAccessDeniedHandler;
import com.jiejie.fahuo.app.security.ApiAuthenticationEntryPoint;
import com.jiejie.fahuo.auth.security.JwtAuthenticationFilter;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ClassPathResource;
import org.springframework.mock.web.MockServletContext;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import org.yaml.snakeyaml.Yaml;

import java.io.InputStream;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * P0-7: profile boundary regression tests.
 *
 * The stub controller only stands in for endpoint existence; what is under
 * test is the real SecurityConfig authorization rules plus the packaged
 * profile configuration files. No database, Redis or external service is
 * involved.
 */
class ProductionProfileConfigTest {

    // ------------------------------------------------------------------
    // Packaged configuration files
    // ------------------------------------------------------------------

    @Test
    void baseConfigKeepsDevAsLocalDefaultAndDevProfileOnlyRaisesLogLevel() throws Exception {
        Map<String, Object> base = loadYaml("application.yml");
        Object active = nested(base, "spring", "profiles", "active");
        assertEquals("${SPRING_PROFILES_ACTIVE:dev}", String.valueOf(active),
                "local/CI startup without an explicit profile stays on dev");

        Map<String, Object> dev = loadYaml("application-dev.yml");
        assertEquals("DEBUG", String.valueOf(nested(dev, "logging", "level", "com.jiejie.fahuo")));
        assertEquals(1, dev.size(), "dev profile must not quietly enable other features");
    }

    @Test
    void prodProfileDisablesApiDocsAndMockPaymentByDefault() throws Exception {
        Map<String, Object> prod = loadYaml("application-prod.yml");
        assertEquals(Boolean.FALSE, nested(prod, "springdoc", "api-docs", "enabled"));
        assertEquals(Boolean.FALSE, nested(prod, "springdoc", "swagger-ui", "enabled"));
        // Mock payment defaults off but stays env-driven: a hard-coded false
        // would mask an env file's true from ProductionConfigGuard, which
        // must see it to reject startup in prod.
        assertEquals("${FAHUO_SHARE_MOCK_PAYMENT_ENABLED:false}",
                String.valueOf(nested(prod, "fahuo", "share", "mock-payment-enabled")));
    }

    // ------------------------------------------------------------------
    // Authorization rules per profile
    // ------------------------------------------------------------------

    @Test
    void devProfileKeepsDocsAndPublicBusinessReachableWithoutLogin() throws Exception {
        try (var ctx = context("dev")) {
            MockMvc mvc = mvc(ctx);
            mvc.perform(get("/v3/api-docs")).andExpect(status().isOk());
            mvc.perform(get("/swagger-ui.html")).andExpect(status().isOk());
            assertPublicBusinessReachable(mvc);
        }
    }

    @Test
    void prodProfileRequiresStaffForDocsButKeepsPublicBusinessAndHealthOpen() throws Exception {
        try (var ctx = context("prod")) {
            MockMvc mvc = mvc(ctx);
            // Docs are disabled by application-prod.yml; if an operator
            // re-enables springdoc explicitly, the endpoints must still not
            // be public: anonymous -> 401, staff -> 200.
            mvc.perform(get("/v3/api-docs")).andExpect(status().isUnauthorized());
            mvc.perform(get("/swagger-ui.html")).andExpect(status().isUnauthorized());
            mvc.perform(get("/v3/api-docs").header("X-Test-Role", "ROLE_STAFF"))
                    .andExpect(status().isOk());
            mvc.perform(get("/v3/api-docs").header("X-Test-Role", "ROLE_CONSUMER"))
                    .andExpect(status().isForbidden());
            assertPublicBusinessReachable(mvc);
            mvc.perform(get("/api/v1/admin/products")).andExpect(status().isUnauthorized());
        }
    }

    @Test
    void devPlusStagingDoesNotGetPublicDocs() throws Exception {
        // Pure-dev rule, same as mock payment: docs are public only when
        // dev is the sole active profile.
        try (var ctx = context("dev", "staging")) {
            MockMvc mvc = mvc(ctx);
            mvc.perform(get("/v3/api-docs")).andExpect(status().isUnauthorized());
            mvc.perform(get("/swagger-ui.html")).andExpect(status().isUnauthorized());
            assertPublicBusinessReachable(mvc);
        }
    }

    @Test
    void unknownProfileDoesNotGetPublicDocs() throws Exception {
        try (var ctx = context("production")) {
            MockMvc mvc = mvc(ctx);
            mvc.perform(get("/v3/api-docs")).andExpect(status().isUnauthorized());
            assertPublicBusinessReachable(mvc);
        }
    }

    private void assertPublicBusinessReachable(MockMvc mvc) throws Exception {
        mvc.perform(get("/actuator/health")).andExpect(status().isOk());
        mvc.perform(get("/api/v1/system/health")).andExpect(status().isOk());
        mvc.perform(get("/api/v1/products/catalog")).andExpect(status().isOk());
        mvc.perform(get("/api/v1/skus/1")).andExpect(status().isOk());
        mvc.perform(post("/api/v1/pricing/quote")).andExpect(status().isOk());
        mvc.perform(post("/api/v1/share-events")).andExpect(status().isOk());
    }

    // ------------------------------------------------------------------
    // Test harness
    // ------------------------------------------------------------------

    private AnnotationConfigWebApplicationContext context(String... profiles) {
        var ctx = new AnnotationConfigWebApplicationContext();
        ctx.setServletContext(new MockServletContext());
        ctx.getEnvironment().setActiveProfiles(profiles);
        ctx.register(TestConfig.class);
        ctx.refresh();
        return ctx;
    }

    private MockMvc mvc(AnnotationConfigWebApplicationContext ctx) {
        Filter security = ctx.getBean("springSecurityFilterChain", Filter.class);
        return MockMvcBuilders.webAppContextSetup(ctx).addFilters(security).build();
    }

    @Configuration
    @EnableWebMvc
    @Import(SecurityConfig.class)
    static class TestConfig {
        @Bean
        JwtAuthenticationFilter jwtAuthenticationFilter() throws Exception {
            JwtAuthenticationFilter filter = mock(JwtAuthenticationFilter.class);
            doAnswer(invocation -> {
                ServletRequest request = invocation.getArgument(0);
                ServletResponse response = invocation.getArgument(1);
                FilterChain chain = invocation.getArgument(2);
                String role = ((HttpServletRequest) request).getHeader("X-Test-Role");
                if (role != null) {
                    SecurityContextHolder.getContext().setAuthentication(
                            new UsernamePasswordAuthenticationToken("tester", null,
                                    List.of(new SimpleGrantedAuthority(role))));
                }
                chain.doFilter(request, response);
                return null;
            }).when(filter).doFilter(any(), any(), any());
            return filter;
        }

        @Bean
        ApiAuthenticationEntryPoint entryPoint() {
            return new ApiAuthenticationEntryPoint();
        }

        @Bean
        ApiAccessDeniedHandler deniedHandler() {
            return new ApiAccessDeniedHandler();
        }

        @Bean
        StubController stubController() {
            return new StubController();
        }
    }

    @RestController
    static class StubController {
        @GetMapping({"/v3/api-docs", "/swagger-ui.html", "/actuator/health",
                "/api/v1/system/health", "/api/v1/products/catalog", "/api/v1/skus/1",
                "/api/v1/admin/products"})
        String get() {
            return "ok";
        }

        @PostMapping({"/api/v1/pricing/quote", "/api/v1/share-events"})
        String post() {
            return "ok";
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> loadYaml(String name) throws Exception {
        ClassPathResource resource = new ClassPathResource(name);
        assertTrue(resource.exists(), name + " must be packaged");
        try (InputStream in = resource.getInputStream()) {
            Map<String, Object> loaded = new Yaml().load(in);
            assertNotNull(loaded, name + " must not be empty");
            return loaded;
        }
    }

    @SuppressWarnings("unchecked")
    private Object nested(Map<String, Object> map, String... keys) {
        Object current = map;
        for (String key : keys) {
            assertTrue(current instanceof Map, "missing key path " + String.join(".", keys));
            current = ((Map<String, Object>) current).get(key);
        }
        return current;
    }
}
