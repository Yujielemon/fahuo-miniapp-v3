package com.jiejie.fahuo.auth.service;

import com.jiejie.fahuo.auth.model.StaffPrincipal;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.io.Decoders;
import io.jsonwebtoken.security.Keys;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.crypto.SecretKey;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.UUID;

@Service
public class JwtTokenService {
    private final SecretKey signingKey;
    private final String issuer;
    private final long accessTokenMinutes;
    private final long refreshTokenDays;

    public JwtTokenService(
            @Value("${fahuo.jwt.secret-base64}") String secretBase64,
            @Value("${fahuo.jwt.issuer:fahuo-backend}") String issuer,
            @Value("${fahuo.jwt.access-token-minutes:15}") long accessTokenMinutes,
            @Value("${fahuo.jwt.refresh-token-days:7}") long refreshTokenDays
    ) {
        byte[] keyBytes = Decoders.BASE64.decode(secretBase64);
        if (keyBytes.length < 32) {
            throw new IllegalArgumentException("JWT 密钥至少需要32字节随机数据");
        }
        this.signingKey = Keys.hmacShaKeyFor(keyBytes);
        this.issuer = issuer;
        this.accessTokenMinutes = accessTokenMinutes;
        this.refreshTokenDays = refreshTokenDays;
    }

    public String issueAccessToken(StaffPrincipal principal) {
        Instant now = Instant.now();
        return Jwts.builder()
                .issuer(issuer)
                .subject(Long.toString(principal.staffId()))
                .id(UUID.randomUUID().toString())
                .claim("merchantId", principal.merchantId())
                .claim("username", principal.username())
                .claim("displayName", principal.displayName())
                .claim("roles", principal.roles())
                .claim("permissions", principal.permissions())
                .issuedAt(Date.from(now))
                .expiration(Date.from(now.plusSeconds(accessTokenMinutes * 60)))
                .signWith(signingKey)
                .compact();
    }

    public StaffPrincipal parseAccessToken(String token) {
        Claims claims = Jwts.parser()
                .verifyWith(signingKey)
                .requireIssuer(issuer)
                .build()
                .parseSignedClaims(token)
                .getPayload();

        return new StaffPrincipal(
                Long.parseLong(claims.getSubject()),
                Long.parseLong(String.valueOf(claims.get("merchantId"))),
                claims.get("username", String.class),
                claims.get("displayName", String.class),
                toStringList(claims.get("roles")),
                toStringList(claims.get("permissions"))
        );
    }

    private List<String> toStringList(Object value) {
        if (!(value instanceof List<?> values)) {
            return List.of();
        }
        return values.stream().map(String::valueOf).toList();
    }

    public long accessTokenTtlSeconds() {
        return accessTokenMinutes * 60;
    }

    public long refreshTokenTtlSeconds() {
        return refreshTokenDays * 24 * 60 * 60;
    }

    public long refreshTokenTtlDays() {
        return refreshTokenDays;
    }
}
