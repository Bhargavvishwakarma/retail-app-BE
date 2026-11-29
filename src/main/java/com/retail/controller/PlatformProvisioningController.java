package com.retail.controller;

import com.retail.dto.OwnerOnboardingRequest;
import com.retail.dto.ProvisionTenantRequest;
import com.retail.platform.PlatformAccessService;
import com.retail.platform.TenantOwnerOnboardingService;
import com.retail.platform.TenantProvisioningService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.UUID;

@RestController
@RequestMapping("/api/platform")
public class PlatformProvisioningController {
    private final TenantProvisioningService provisioning;
    private final TenantOwnerOnboardingService ownerOnboarding;
    private final PlatformAccessService platform;

    public PlatformProvisioningController(TenantProvisioningService provisioning,
                                          TenantOwnerOnboardingService ownerOnboarding,
                                          PlatformAccessService platform) {
        this.provisioning=provisioning;
        this.ownerOnboarding=ownerOnboarding;
        this.platform=platform;
    }

    @PostMapping("/tenants")
    @ResponseStatus(HttpStatus.CREATED)
    public TenantProvisioningService.ProvisioningResult provision(
            Authentication authentication, @Valid @RequestBody ProvisionTenantRequest request) {
        UUID actorId=platformAdminId(authentication);
        return provisioning.provision(request.storeName(),request.storeId(),
                request.timezone(),request.currency(),actorId);
    }

    @PostMapping("/tenants/{tenantId}/owner")
    public TenantOwnerOnboardingService.OwnerOnboardingResult onboardOwner(
            Authentication authentication,
            @PathVariable UUID tenantId,
            @Valid @RequestBody OwnerOnboardingRequest request) {
        if (!tenantId.equals(request.tenantId()))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Tenant identity mismatch");
        UUID actorId=platformAdminId(authentication);
        return ownerOnboarding.onboard(actorId,request);
    }

    private UUID platformAdminId(Authentication authentication) {
        if (authentication==null || !authentication.isAuthenticated()
                || authentication instanceof org.springframework.security.authentication.AnonymousAuthenticationToken)
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,"Authentication is required");
        var user=platform.findUserByEmail(authentication.getName());
        if (user==null || !"ACTIVE".equals(user.status()) || !user.platformAdmin())
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,"Platform administration is required");
        return user.id();
    }
}
