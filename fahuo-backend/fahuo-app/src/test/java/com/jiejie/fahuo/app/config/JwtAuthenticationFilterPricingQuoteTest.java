package com.jiejie.fahuo.app.config;

import com.jiejie.fahuo.auth.model.ConsumerPrincipal;
import com.jiejie.fahuo.auth.security.JwtAuthenticationFilter;
import com.jiejie.fahuo.auth.service.JwtTokenService;
import io.jsonwebtoken.ExpiredJwtException;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * V7-001: a pricing quote that carries an expired/invalid credential must
 * return 401 so the mini program refreshes once and re-quotes as the
 * customer, instead of silently receiving the anonymous guest price.
 * Genuine guests (no Authorization header) still quote anonymously, and
 * identity-independent public reads keep their previous behaviour.
 * No database is involved: token parsing and the currency check are mocked.
 */
class JwtAuthenticationFilterPricingQuoteTest {

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    private JwtAuthenticationFilter filterWithExpiredToken() {
        JwtTokenService jwt = mock(JwtTokenService.class);
        when(jwt.parsePrincipal(anyString()))
                .thenThrow(new ExpiredJwtException(null, null, "expired"));
        return new JwtAuthenticationFilter(jwt, mock(JdbcTemplate.class));
    }

    private MockHttpServletRequest request(String method, String uri, String bearer) {
        MockHttpServletRequest request = new MockHttpServletRequest(method, uri);
        if (bearer != null) {
            request.addHeader("Authorization", "Bearer " + bearer);
        }
        return request;
    }

    @Test
    void expiredCredentialOnQuoteReturns401AndStopsChain() throws Exception {
        FilterChain chain = mock(FilterChain.class);
        MockHttpServletResponse response = new MockHttpServletResponse();

        filterWithExpiredToken().doFilter(
                request("POST", "/api/v1/pricing/quote", "expired-token"), response, chain);

        assertEquals(401, response.getStatus());
        assertTrue(response.getContentAsString().contains("\"code\":\"UNAUTHORIZED\""));
        verify(chain, never()).doFilter(any(), any());
    }

    @Test
    void guestQuoteWithoutCredentialStillPassesAnonymously() throws Exception {
        FilterChain chain = mock(FilterChain.class);
        MockHttpServletResponse response = new MockHttpServletResponse();

        filterWithExpiredToken().doFilter(
                request("POST", "/api/v1/pricing/quote", null), response, chain);

        assertEquals(200, response.getStatus());
        verify(chain).doFilter(any(), any());
    }

    @Test
    void expiredCredentialOnIdentityIndependentReadStillPasses() throws Exception {
        FilterChain chain = mock(FilterChain.class);
        MockHttpServletResponse response = new MockHttpServletResponse();

        filterWithExpiredToken().doFilter(
                request("GET", "/api/v1/products/1", "expired-token"), response, chain);

        assertEquals(200, response.getStatus());
        verify(chain).doFilter(any(), any());
    }

    @Test
    void validConsumerOnQuotePassesWithConsumerAuthority() throws Exception {
        JwtTokenService jwt = mock(JwtTokenService.class);
        when(jwt.parsePrincipal("good-token"))
                .thenReturn(new ConsumerPrincipal(7L, 1L, "customer", 3L));
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject(anyString(), eq(Long.class), any(), any(), any()))
                .thenReturn(1L);
        FilterChain chain = mock(FilterChain.class);
        MockHttpServletResponse response = new MockHttpServletResponse();

        new JwtAuthenticationFilter(jwt, jdbc).doFilter(
                request("POST", "/api/v1/pricing/quote", "good-token"), response, chain);

        assertEquals(200, response.getStatus());
        verify(chain).doFilter(any(), any());
        assertNotNull(SecurityContextHolder.getContext().getAuthentication());
        assertTrue(SecurityContextHolder.getContext().getAuthentication().getAuthorities()
                .stream().anyMatch(a -> "ROLE_CONSUMER".equals(a.getAuthority())));
    }
}
