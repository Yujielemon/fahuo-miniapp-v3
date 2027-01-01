package com.jiejie.fahuo.app.config;

import java.util.List;

import com.jiejie.fahuo.auth.security.JwtAuthenticationFilter;
import com.jiejie.fahuo.app.security.ApiAccessDeniedHandler;
import com.jiejie.fahuo.app.security.ApiAuthenticationEntryPoint;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

@Configuration
@EnableWebSecurity
@EnableMethodSecurity
public class SecurityConfig {
    private final Environment environment;

    public SecurityConfig(Environment environment) {
        this.environment = environment;
    }

    /**
     * API 文档只在纯 dev 环境公开（本地/测试联调），即激活 profile 恰好
     * 只有 dev。prod、dev+staging、未知 profile 或 dev+prod 混用时，
     * 即使运维显式重新开启 springdoc，也必须持员工令牌访问；
     * prod 默认由 application-prod.yml 关闭 springdoc。
     */
    boolean apiDocsPublic() {
        return List.of(environment.getActiveProfiles())
                .equals(List.of("dev"));
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder(12);
    }

    /*
     * JwtAuthenticationFilter 只应由 Spring Security FilterChain 调用，
     * 禁止 Spring Boot 再将同一个 Filter 注册为全局 Servlet Filter。
     */
    @Bean
    public FilterRegistrationBean<JwtAuthenticationFilter> jwtFilterRegistration(
            JwtAuthenticationFilter jwtFilter) {
        FilterRegistrationBean<JwtAuthenticationFilter> registration =
                new FilterRegistrationBean<>(jwtFilter);
        registration.setEnabled(false);
        return registration;
    }

    @Bean
    public SecurityFilterChain apiSecurityFilterChain(
            HttpSecurity http,
            JwtAuthenticationFilter jwtFilter,
            ApiAuthenticationEntryPoint entryPoint,
            ApiAccessDeniedHandler deniedHandler
    ) throws Exception {
        return http
                .csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(authorize -> {
                    authorize
                            .requestMatchers(
                                    "/api/v1/system/health",
                                    "/api/v1/system/branding/public",
                                    "/actuator/health",
                                    "/api/v1/auth/login",
                                    "/api/v1/auth/refresh",
                                    "/api/v1/auth/logout",
                                    "/api/v1/auth/wechat/login",
                                    "/api/v1/auth/wechat/refresh",
                                    "/api/v1/auth/wechat/logout",
                                    "/api/v1/share-events",
                                    "/api/v1/payments/wechat/notify",
                                    "/api/v1/payments/wechat/refund-notify",
                                    "/api/v1/logistics/kuaidi100/callback",
                                    "/api/v1/logistics/kuaidi100/label/callback",
                                    "/api/v1/logistics/kuaidi100/intercept/callback"
                            ).permitAll();
                    if (apiDocsPublic()) {
                        authorize.requestMatchers(
                                "/swagger-ui.html",
                                "/swagger-ui/**",
                                "/v3/api-docs/**"
                        ).permitAll();
                    } else {
                        authorize.requestMatchers(
                                "/swagger-ui.html",
                                "/swagger-ui/**",
                                "/v3/api-docs/**"
                        ).hasAuthority("ROLE_STAFF");
                    }
                    authorize
                            .requestMatchers("/api/v1/auth/me")
                            .hasAuthority("ROLE_STAFF")
                            .requestMatchers("/api/v1/consumer/**")
                            .hasAuthority("ROLE_CONSUMER")
                            .requestMatchers("/api/v1/admin/**", "/api/v1/system/**")
                            .hasAuthority("ROLE_STAFF")
                            // 消费者浏览商品及实时价格试算不要求登录；个人数据和交易写接口仍需认证。
                            .requestMatchers(HttpMethod.GET, "/api/v1/products/**", "/api/v1/skus/**").permitAll()
                            .requestMatchers(HttpMethod.POST, "/api/v1/pricing/quote").permitAll()
                            .requestMatchers(HttpMethod.OPTIONS, "/**").permitAll()
                            .anyRequest().authenticated();
                })
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint(entryPoint)
                        .accessDeniedHandler(deniedHandler))
                .addFilterBefore(jwtFilter, UsernamePasswordAuthenticationFilter.class)
                .build();
    }
}
