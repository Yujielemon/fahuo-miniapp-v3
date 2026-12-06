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

    public JwtAuthenticationFilter(JwtTokenService jwtTokenService) {
        this.jwtTokenService = jwtTokenService;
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
                    authorities.add(new SimpleGrantedAuthority("ROLE_STAFF"));
                    staff.roles().forEach(role -> authorities.add(new SimpleGrantedAuthority("ROLE_" + role)));
                    staff.permissions().forEach(permission -> authorities.add(new SimpleGrantedAuthority(permission)));
                } else if (principal instanceof ConsumerPrincipal) {
                    authorities.add(new SimpleGrantedAuthority("ROLE_CONSUMER"));
                } else {
                    throw new IllegalArgumentException("未知的登录主体");
                }

                UsernamePasswordAuthenticationToken authentication =
                        new UsernamePasswordAuthenticationToken(principal, null, authorities);
                authentication.setDetails(new WebAuthenticationDetailsSource().buildDetails(request));
                SecurityContextHolder.getContext().setAuthentication(authentication);
            } catch (JwtException | IllegalArgumentException ex) {
                SecurityContextHolder.clearContext();
            }
        }
        filterChain.doFilter(request, response);
    }
}
