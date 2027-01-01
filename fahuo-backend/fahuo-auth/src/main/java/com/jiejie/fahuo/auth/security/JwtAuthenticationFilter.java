package com.jiejie.fahuo.auth.security;

import com.jiejie.fahuo.auth.model.ConsumerPrincipal;
import com.jiejie.fahuo.auth.model.StaffPrincipal;
import com.jiejie.fahuo.auth.service.JwtTokenService;
import io.jsonwebtoken.JwtException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.WebAuthenticationDetailsSource;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

@Component
public class JwtAuthenticationFilter extends OncePerRequestFilter {
    private final JwtTokenService jwtTokenService;

    private final org.springframework.jdbc.core.JdbcTemplate jdbc;
    public JwtAuthenticationFilter(JwtTokenService jwtTokenService,org.springframework.jdbc.core.JdbcTemplate jdbc) {
        this.jwtTokenService = jwtTokenService;this.jdbc=jdbc;
    }

    public boolean isCurrentConsumer(ConsumerPrincipal c){
        return java.util.Objects.equals(jdbc.queryForObject("""
            SELECT COUNT(*) FROM customer c JOIN sys_merchant m ON m.id=c.merchant_id AND m.status=1
            WHERE c.merchant_id=? AND c.id=? AND c.status=1 AND c.auth_version=?
            """,Long.class,c.merchantId(),c.customerId(),c.authVersion()),1L);
    }
    public boolean isCurrentStaff(StaffPrincipal p){
        return java.util.Objects.equals(jdbc.queryForObject("""
            SELECT COUNT(*) FROM sys_staff s JOIN sys_merchant m ON m.id=s.merchant_id AND m.status=1
            WHERE s.id=? AND s.merchant_id=? AND s.status=1 AND s.deleted=0 AND s.auth_version=?
            """,Long.class,p.staffId(),p.merchantId(),p.authVersion()),1L);
    }
    private boolean isPricingQuote(HttpServletRequest request) {
        String uri = request.getRequestURI();
        return "POST".equalsIgnoreCase(request.getMethod())
                && uri != null && uri.endsWith("/api/v1/pricing/quote");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String header = request.getHeader("Authorization");
        if (header != null && header.startsWith("Bearer ")
                && SecurityContextHolder.getContext().getAuthentication() == null) {
            try {
                Object principal = jwtTokenService.parsePrincipal(header.substring(7).trim());
                List<SimpleGrantedAuthority> authorities = new ArrayList<>();
                if (principal instanceof StaffPrincipal staff) {
                    if(!isCurrentStaff(staff))throw new IllegalArgumentException("员工会话已失效");
                    authorities.add(new SimpleGrantedAuthority("ROLE_STAFF"));
                    staff.roles().forEach(role -> authorities.add(new SimpleGrantedAuthority("ROLE_" + role)));
                    staff.permissions().forEach(permission -> authorities.add(new SimpleGrantedAuthority(permission)));
                } else if (principal instanceof ConsumerPrincipal consumer) {
                    if(!isCurrentConsumer(consumer))throw new IllegalArgumentException("客户会话已失效");
                    authorities.add(new SimpleGrantedAuthority("ROLE_CONSUMER"));
                } else {
                    throw new IllegalArgumentException("未知的登录主体");
                }

                UsernamePasswordAuthenticationToken authentication =
                        new UsernamePasswordAuthenticationToken(principal, null, authorities);
                authentication.setDetails(new WebAuthenticationDetailsSource().buildDetails(request));
                SecurityContextHolder.getContext().setAuthentication(authentication);
            } catch (JwtException | IllegalArgumentException | org.springframework.dao.DataAccessException ex) {
                SecurityContextHolder.clearContext();
                if (isPricingQuote(request)) {
                    // A quote request that carries a credential must never
                    // silently degrade to the anonymous price: the client
                    // would show a guest price to a logged-in customer
                    // whose access token merely expired. 401 lets the
                    // client refresh once and re-quote as the customer;
                    // a request without any Authorization header is a
                    // genuine guest and still quotes anonymously below.
                    response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                    response.setCharacterEncoding("UTF-8");
                    response.setContentType("application/json;charset=UTF-8");
                    response.getWriter().write(
                            "{\"code\":\"UNAUTHORIZED\",\"message\":\"请先登录或登录状态已过期\",\"data\":null}");
                    return;
                }
            }
        }
        filterChain.doFilter(request, response);
    }
}
