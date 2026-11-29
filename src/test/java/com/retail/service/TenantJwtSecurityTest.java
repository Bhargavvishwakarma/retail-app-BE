package com.retail.service;

import com.retail.tenancy.*;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.Test;
import java.util.*;
import java.time.Instant;
import static org.junit.jupiter.api.Assertions.*;

class TenantJwtSecurityTest {
    final byte[] bytes=new byte[32];
    final JwtService jwt=new JwtService(Base64.getEncoder().encodeToString(bytes),300);
    @Test void rejectsMissingExpirationAndFutureIssuedAt() {
        for(boolean future:List.of(false,true)) {
            var builder=Jwts.builder().issuer("retail-backend").audience().add("retail-api").and().subject(UUID.randomUUID().toString());
            if(future) builder.issuedAt(Date.from(Instant.now().plusSeconds(60))).expiration(Date.from(Instant.now().plusSeconds(300)));
            else builder.issuedAt(new Date());
            String token=builder.signWith(Keys.hmacShaKeyFor(bytes)).compact();
            assertThrows(RuntimeException.class,()->jwt.parse(token));
        }
    }
    @Test void rejectsWrongIssuerAudienceAndSignature() {
        for(int variant=0;variant<3;variant++) {
            byte[] secret=bytes.clone(); if(variant==2) secret[0]=1;
            String token=Jwts.builder().issuer(variant==0?"other":"retail-backend").audience().add(variant==1?"other":"retail-api").and().subject(UUID.randomUUID().toString()).issuedAt(new Date()).expiration(Date.from(Instant.now().plusSeconds(300))).signWith(Keys.hmacShaKeyFor(secret)).compact();
            assertThrows(RuntimeException.class,()->jwt.parse(token));
        }
    }
    @Test void selectionTicketCannotAuthorizeTenantApiAndTenantTokenCannotSelect() {
        UUID id=UUID.randomUUID();var tenant=new TenantInfo(UUID.randomUUID(),1625,"s1625",id,"OWNER",4,6);
        String token=jwt.createTenantToken(id,tenant);var claims=jwt.parse(token);
        assertEquals(id.toString(),claims.getSubject());assertEquals(4,claims.get("ver"));assertEquals(6,claims.get("mver"));assertEquals("OWNER",claims.get("role"));
        assertThrows(RuntimeException.class,()->jwt.parseSelection(token));assertThrows(RuntimeException.class,()->jwt.parse(jwt.createSelectionToken(id,4)));
    }
    @Test void refusesMismatchedSubject(){var tenant=new TenantInfo(UUID.randomUUID(),1625,"s1625",UUID.randomUUID(),"OWNER",0,0);assertThrows(IllegalArgumentException.class,()->jwt.createTenantToken(UUID.randomUUID(),tenant));}
}
