package com.retail.config;

import com.retail.service.JwtService;
import com.retail.platform.PlatformAccessService;


import org.springframework.beans.factory.ObjectProvider;
import com.retail.tenancy.TenantContext;
import com.retail.tenancy.TenantInfo;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;
import java.util.UUID;

@Component
public class JwtAuthenticationFilter extends OncePerRequestFilter {
    private final JwtService jwtService;
    private final ObjectProvider<PlatformAccessService> platformAccessProvider;


    public JwtAuthenticationFilter(JwtService jwtService,
                                   ObjectProvider<PlatformAccessService> platformAccessProvider) {
        this.jwtService = jwtService;
        this.platformAccessProvider = platformAccessProvider;

    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        TenantContext.clear();
        String authorization = request.getHeader("Authorization");
        if (authorization != null && authorization.startsWith("Bearer ")) {
            try {
                Claims claims = jwtService.parse(authorization.substring(7));
                UUID userId = UUID.fromString(claims.getSubject());
                PlatformAccessService platformAccess = platformAccessProvider.getIfAvailable();
                if (platformAccess == null) {
                    throw new IllegalArgumentException("Platform authorization is required");
                } else {
                    Number tokenVersion = claims.get("ver", Number.class);
                    Number membershipVersion = claims.get("mver", Number.class);
                    String tenantClaim = claims.get("tenant_id", String.class);
                    Number storeClaim = claims.get("store_id", Number.class);
                    if (tenantClaim == null || storeClaim == null) {
                        throw new IllegalArgumentException("Tenant claims are required");
                    }
                    UUID tenantId = UUID.fromString(tenantClaim);

                    String role = claims.get("role", String.class);
                    PlatformAccessService.PlatformUser user = platformAccess.findUserById(userId);
                    PlatformAccessService.TenantRecord tenant = platformAccess.findTenantById(tenantId);
                    PlatformAccessService.MembershipRecord membership =
                            platformAccess.findActiveMembership(userId, tenantId);
                    if (user == null || !"ACTIVE".equals(user.status())
                            || tenant == null || !"ACTIVE".equals(tenant.status())
                            || !"READY".equals(tenant.provisioningState())
                            || membership == null || !"ACTIVE".equals(membership.status())
                            || tokenVersion == null || !tokenVersion.toString().equals(Integer.toString(user.tokenVersion()))
                            || membershipVersion == null || !membershipVersion.toString().equals(Integer.toString(membership.membershipVersion()))
                            || !storeClaim.toString().equals(Long.toString(tenant.storeId()))
                            || role == null || !role.equals(membership.role())) {
                        throw new IllegalArgumentException("Tenant authorization is no longer active");
                    }
                    TenantContext.set(new TenantInfo(
                            tenant.id(), tenant.storeId(), tenant.schemaName(), user.id(),
                            membership.role(), user.tokenVersion(), membership.membershipVersion()));
                    var authorities = new java.util.ArrayList<org.springframework.security.core.GrantedAuthority>();
                    authorities.add(new SimpleGrantedAuthority("ROLE_" + membership.role()));
                    if (user.platformAdmin()) authorities.add(new SimpleGrantedAuthority("PLATFORM_ADMIN"));
                    var authentication = new UsernamePasswordAuthenticationToken(
                            user.email(), null, authorities);
                    SecurityContextHolder.getContext().setAuthentication(authentication);
                }
            } catch (JwtException | IllegalArgumentException ignored) {
                SecurityContextHolder.clearContext();
                TenantContext.clear();
            }
        }
        try {
            filterChain.doFilter(request, response);
        } finally {
            TenantContext.clear();
        }
    }

}
