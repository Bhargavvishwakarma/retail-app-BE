package com.retail.service;

import com.retail.model.AppUser;
import com.retail.tenancy.TenantInfo;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.io.Decoders;
import io.jsonwebtoken.security.Keys;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.crypto.SecretKey;
import java.time.Instant;
import java.util.Date;
import java.util.UUID;

@Service
public class JwtService {
    private final SecretKey signingKey;
    private final long expirationSeconds;

    public JwtService(@Value("${app.jwt.secret}") String secret,
                      @Value("${app.jwt.expiration-seconds:300}") long expirationSeconds) {
        this.signingKey = Keys.hmacShaKeyFor(Decoders.BASE64.decode(secret));
        this.expirationSeconds = expirationSeconds;
    }

    public String createToken(AppUser user) {
        Instant now = Instant.now();
        return Jwts.builder()
                .subject(user.getId().toString())
                .issuer("retail-backend")
                .claim("aud", "retail-api")
                .claim("ver", user.getTokenVersion())
                .issuedAt(Date.from(now))
                .expiration(Date.from(now.plusSeconds(expirationSeconds)))
                .signWith(signingKey)
                .compact();
    }

    public String createTenantToken(UUID userId, TenantInfo tenant) {
        if (!userId.equals(tenant.userId())) throw new IllegalArgumentException("Token subject mismatch");
        Instant now = Instant.now();
        return Jwts.builder()
                .subject(userId.toString())
                .issuer("retail-backend")
                .audience().add("retail-api").and()
                .claim("tenant_id", tenant.tenantId().toString())
                .claim("store_id", tenant.storeId())
                .claim("role", tenant.role())
                .claim("ver", tenant.tokenVersion())
                .claim("mver", tenant.membershipVersion())
                .issuedAt(Date.from(now))
                .expiration(Date.from(now.plusSeconds(expirationSeconds)))
                .signWith(signingKey)
                .compact();
    }

    public Claims parse(String token) {
        Claims claims = Jwts.parser().verifyWith(signingKey)
                .requireIssuer("retail-backend")
                .requireAudience("retail-api")
                .build()
                .parseSignedClaims(token).getPayload();
        validateTimes(claims);
        return claims;
    }

    private void validateTimes(Claims claims) {
        if (claims.getIssuedAt() == null || claims.getExpiration() == null
                || claims.getIssuedAt().after(new Date())
                || !claims.getExpiration().after(claims.getIssuedAt())) {
            throw new IllegalArgumentException("Invalid token lifetime");
        }
    }

    public String createSelectionToken(UUID userId, int version) {
        Instant now = Instant.now();
        return Jwts.builder().subject(userId.toString()).issuer("retail-backend")
                .audience().add("retail-store-selection").and().claim("ver", version)
                .issuedAt(Date.from(now)).expiration(Date.from(now.plusSeconds(120)))
                .signWith(signingKey).compact();
    }

    public Claims parseSelection(String token) {
        Claims claims = Jwts.parser().verifyWith(signingKey).requireIssuer("retail-backend")
                .requireAudience("retail-store-selection").build().parseSignedClaims(token).getPayload();
        validateTimes(claims);
        return claims;
    }

    public long getExpirationSeconds() {
        return expirationSeconds;
    }
}
