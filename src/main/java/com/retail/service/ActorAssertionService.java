package com.retail.service;

import com.retail.model.AppUser;
import com.retail.model.UserRole;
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
import com.retail.tenancy.TenantContext;
import com.retail.tenancy.TenantInfo;

@Service
public class ActorAssertionService {
    private final SecretKey key;

    public ActorAssertionService(@Value("${app.ai.actor-token-secret:${app.jwt.secret}}") String secret) {
        this.key = Keys.hmacShaKeyFor(Decoders.BASE64.decode(secret));
    }

    public String mint(AppUser user) {
        return mint(user, TenantContext.require());
    }

    public String mint(AppUser user, TenantInfo tenant) {
        if (tenant == null || !tenant.userId().equals(user.getId()) || !tenant.role().equals(user.getRole().name())) throw new IllegalArgumentException("Tenant actor mismatch");
        Instant now = Instant.now();
        var builder = Jwts.builder().subject(user.getId().toString())
                .claim("role", user.getRole().name()).claim("purpose", "ai-retail-data");
        if (tenant != null) {
            builder.claim("tenant_id", tenant.tenantId().toString())
                    .claim("store_id", tenant.storeId()).claim("ver", tenant.tokenVersion()).claim("mver", tenant.membershipVersion());
        }
        return builder
                .issuedAt(Date.from(now)).expiration(Date.from(now.plusSeconds(90)))
                .signWith(key).compact();
    }

    public Actor verify(String token) {
        Claims claims = Jwts.parser().verifyWith(key).build().parseSignedClaims(token).getPayload();
        if (!"ai-retail-data".equals(claims.get("purpose", String.class))) {
            throw new IllegalArgumentException("Invalid actor assertion");
        }
        if (claims.getExpiration() == null || claims.getIssuedAt() == null || claims.getIssuedAt().after(new Date())) throw new IllegalArgumentException("Invalid actor lifetime");
        String tenantId = claims.get("tenant_id", String.class);
        Number storeId = claims.get("store_id", Number.class);
        if (tenantId == null || storeId == null || claims.get("ver", Integer.class) == null || claims.get("mver", Integer.class) == null) throw new IllegalArgumentException("Tenant claims required");
        return new Actor(UUID.fromString(claims.getSubject()),
                UserRole.valueOf(claims.get("role", String.class)),
                tenantId == null ? null : UUID.fromString(tenantId),
                storeId.longValue(), claims.get("ver", Integer.class), claims.get("mver", Integer.class));
    }

    public record Actor(UUID userId, UserRole role, UUID tenantId, Long storeId, int tokenVersion, int membershipVersion) {
        public Actor(UUID userId, UserRole role) {
            this(userId, role, null, null, 0, 0);
        }
    }
}
