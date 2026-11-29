package com.retail.service;

import com.retail.dto.AuthResponse;
import com.retail.dto.MultipleStoreSelectionResponse;
import com.retail.dto.StoreMembershipResponse;
import com.retail.dto.StoreSelectionRequest;
import com.retail.dto.RefreshRequest;
import com.retail.dto.CreateReceptionistRequest;
import com.retail.model.AppUser;
import com.retail.model.UserRole;
import com.retail.repository.AppUserRepository;
import com.retail.platform.PlatformAccessService;
import com.retail.platform.RefreshTokenService;
import com.retail.tenancy.TenantContext;
import com.retail.tenancy.TenantInfo;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.data.domain.Sort;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

@Service
@RequiredArgsConstructor(onConstructor_ = @org.springframework.beans.factory.annotation.Autowired)
public class AuthService {
    private static final Set<String> WORKSPACE_THEMES = Set.of("forest", "ocean", "berry", "clay");

    private final AppUserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;
    private final GoogleIdentityVerifier googleIdentityVerifier;
    private final JdbcTemplate jdbcTemplate;
    private final GoogleLoginService googleLoginService;
    private final PlatformAccessService platformAccessService;
    private final RefreshTokenService refreshTokenService;

    public AuthService(AppUserRepository userRepository,
                       PasswordEncoder passwordEncoder,
                       JwtService jwtService,
                       GoogleIdentityVerifier googleIdentityVerifier,
                       JdbcTemplate jdbcTemplate,
                       GoogleLoginService googleLoginService) {
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
        this.googleIdentityVerifier = googleIdentityVerifier;
        this.jdbcTemplate = jdbcTemplate;
        this.googleLoginService = googleLoginService;
        this.platformAccessService = null;
        this.refreshTokenService = null;
    }

    @org.springframework.beans.factory.annotation.Autowired
    private com.retail.platform.PlatformStaffService staff;
    @org.springframework.beans.factory.annotation.Autowired
    private com.retail.notification.realtime.NotificationStreamService streams;

    public Object login(String email, String password) {
        PlatformAccessService.PlatformUser user =
                platformAccessService.findUserByEmail(normalizeEmail(email));
        if (user == null || !"ACTIVE".equals(user.status())
                || user.passwordHash() == null
                || !passwordEncoder.matches(password, user.passwordHash())) {
            throw new InvalidCredentialsException();
        }
        return loginWithMembershipSelection(user);
    }

    private Object loginWithMembershipSelection(PlatformAccessService.PlatformUser user) {
        List<PlatformAccessService.TenantRecord> tenants =
                platformAccessService.findActiveTenantsForUser(user.id());
        if (tenants.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "No active store membership");
        }
        if (tenants.size() == 1) {
            PlatformAccessService.TenantRecord tenant = tenants.get(0);
            PlatformAccessService.MembershipRecord membership =
                    platformAccessService.findActiveMembership(user.id(), tenant.id());
            if (membership == null) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Store membership is inactive");
            }
            return tenantAuthResponse(user, tenant, membership);
        }
        List<StoreMembershipResponse> stores = tenants.stream()
                .map(tenant -> {
                    PlatformAccessService.MembershipRecord membership =
                            platformAccessService.findActiveMembership(user.id(), tenant.id());
                    return new StoreMembershipResponse(
                            tenant.id(), tenant.storeId(), tenant.storeName(),
                            membership == null ? null : membership.role());
                })
                .toList();
        return new MultipleStoreSelectionResponse(
                user.id(), user.name(), user.email(), true, stores, jwtService.createSelectionToken(user.id(), user.tokenVersion()));
    }

    public AuthResponse selectStore(StoreSelectionRequest request) {
        PlatformAccessService.PlatformUser user;
        if (request.selectionToken() != null && !request.selectionToken().isBlank()) {
            try {
                var claims = jwtService.parseSelection(request.selectionToken());
                user = platformAccessService.findUserById(UUID.fromString(claims.getSubject()));
                if (user == null || !"ACTIVE".equals(user.status()) || claims.get("ver",Integer.class) != user.tokenVersion()) throw new InvalidCredentialsException();
            } catch (RuntimeException exception) { throw new InvalidCredentialsException(); }
        } else {
            if (request.email() == null || request.password() == null) throw new InvalidCredentialsException();
            user = platformAccessService.findUserByEmail(normalizeEmail(request.email()));
            if (user == null || !"ACTIVE".equals(user.status()) || user.passwordHash() == null
                    || !passwordEncoder.matches(request.password(),user.passwordHash())) throw new InvalidCredentialsException();
        }        PlatformAccessService.TenantRecord tenant =
                platformAccessService.findTenantById(request.tenantId());
        PlatformAccessService.MembershipRecord membership =
                platformAccessService.findActiveMembership(user.id(), request.tenantId());
        if (tenant == null || !"ACTIVE".equals(tenant.status()) || !"READY".equals(tenant.provisioningState())
                || membership == null || !"ACTIVE".equals(membership.status())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Store membership is inactive");
        }
        return tenantAuthResponse(user, tenant, membership);
    }

    private AuthResponse tenantAuthResponse(PlatformAccessService.PlatformUser user,
                                            PlatformAccessService.TenantRecord tenant,
                                            PlatformAccessService.MembershipRecord membership) {
        if (!"ACTIVE".equals(user.status()) || !"ACTIVE".equals(tenant.status())
                || !"READY".equals(tenant.provisioningState()) || !"ACTIVE".equals(membership.status()))
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Inactive membership");
        if (streams != null) streams.disconnectUser(user.id());
        TenantInfo tenantInfo = new TenantInfo(
                tenant.id(), tenant.storeId(), tenant.schemaName(), user.id(),
                membership.role(), user.tokenVersion(), membership.membershipVersion());
        String token = jwtService.createTenantToken(user.id(), tenantInfo);
        String refreshToken = refreshTokenService == null ? null : refreshTokenService.issue(
                user.id(), tenant.id(), user.tokenVersion(), membership.membershipVersion());
        return new AuthResponse(token, "Bearer", jwtService.getExpirationSeconds(),
                new AuthResponse.UserInfo(user.id(),user.name(),user.email(),UserRole.valueOf(membership.role()),
                        user.workspaceTheme(),user.createdAt(),true),refreshToken);
    }
    public Object googleLogin(String idToken) {
        GoogleIdentityVerifier.VerifiedGoogleIdentity identity = googleIdentityVerifier.verify(idToken);
        if (!identity.emailVerified()) throw new GoogleIdentityVerifier.InvalidGoogleTokenException();
        if (platformAccessService == null) {
            return googleLoginService.complete(identity);
        }
        String email = normalizeEmail(identity.email());
        PlatformAccessService.PlatformUser user =
                platformAccessService.findUserByGoogleSub(identity.subject());
        if (user == null) {
            user = platformAccessService.findUserByEmail(email);
            if (user == null) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                        "This Google account has not been invited");
            }
            if (!"ACTIVE".equals(user.status()) || (user.googleSub() != null && !user.googleSub().equals(identity.subject()))) throw new GoogleIdentityVerifier.InvalidGoogleTokenException();
            platformAccessService.linkGoogleIdentity(user.id(), identity.subject());
            user = platformAccessService.findUserById(user.id());
        }
        if (!normalizeEmail(user.email()).equals(email)
                || !"ACTIVE".equals(user.status())) {
            throw new GoogleIdentityVerifier.InvalidGoogleTokenException();
        }
        return loginWithMembershipSelection(user);
    }

    public AuthResponse refresh(String email) {
        if (platformAccessService == null) {
            AppUser user = activeUser(email);
            return AuthResponse.from(jwtService.createToken(user), jwtService.getExpirationSeconds(), user);
        }
        PlatformAccessService.PlatformUser user =
                platformAccessService.findUserByEmail(normalizeEmail(email));
        if (user == null || !"ACTIVE".equals(user.status())) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Authentication is required");
        }
        if (TenantContext.get() == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Tenant context is required");
        }
        var context = TenantContext.get();
        PlatformAccessService.TenantRecord tenant =
                platformAccessService.findTenantById(context.tenantId());
        PlatformAccessService.MembershipRecord membership =
                platformAccessService.findActiveMembership(user.id(), context.tenantId());
        if (tenant == null || !"ACTIVE".equals(tenant.status()) || !"READY".equals(tenant.provisioningState())
                || membership == null || !"ACTIVE".equals(membership.status())) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Tenant authorization is inactive");
        }
        return tenantAuthResponse(user, tenant, membership);
    }

    public AuthResponse refreshSession(RefreshRequest request) {
        if (refreshTokenService == null || platformAccessService == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Refresh tokens are unavailable");
        }
        RefreshTokenService.TokenSession session =
                refreshTokenService.validateAndRevoke(request.refreshToken(), request.tenantId());
        if (session == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Refresh token is invalid or revoked");
        }
        PlatformAccessService.PlatformUser user =
                platformAccessService.findUserById(session.userId());
        if (user == null || !"ACTIVE".equals(user.status())
                || user.tokenVersion() != session.tokenVersion()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Authentication is required");
        }
        PlatformAccessService.TenantRecord tenant =
                platformAccessService.findTenantById(request.tenantId());
        PlatformAccessService.MembershipRecord membership =
                platformAccessService.findActiveMembership(user.id(), request.tenantId());
        if (tenant == null || !"ACTIVE".equals(tenant.status()) || !"READY".equals(tenant.provisioningState())
                || membership == null || !"ACTIVE".equals(membership.status())) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Tenant authorization is inactive");
        }
        if (membership == null || !"ACTIVE".equals(membership.status())
                || membership.membershipVersion() != session.membershipVersion()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Tenant authorization is inactive");
        }
        return tenantAuthResponse(user, tenant, membership);
    }

    public AuthResponse.UserInfo createReceptionist(CreateReceptionistRequest request) {
        String email = normalizeEmail(request.getEmail());
        if (staff != null) return staff.invite(request.getName().trim(), email);
        if (userRepository.existsByEmailIgnoreCase(email)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "An account with this email already exists");
        }
        AppUser user = new AppUser();
        user.setName(request.getName().trim());
        user.setEmail(email);
        user.setRole(UserRole.RECEPTIONIST);
        user.setActive(true);
        try {
            return AuthResponse.UserInfo.from(userRepository.saveAndFlush(user));
        } catch (DataIntegrityViolationException exception) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "An account with this email already exists", exception);
        }
    }

    public AuthResponse.UserInfo currentUser(String email) {
        if (platformAccessService == null) {
            return userRepository.findByEmailIgnoreCase(email).filter(candidate -> candidate.isActive())
                    .map(AuthResponse.UserInfo::from)
                    .orElseThrow(InvalidCredentialsException::new);
        }
        PlatformAccessService.PlatformUser user =
                platformAccessService.findUserByEmail(normalizeEmail(email));
        if (user == null || !"ACTIVE".equals(user.status())) {
            throw new InvalidCredentialsException();
        }
        var context = TenantContext.get();
        UserRole role = context == null ? null : UserRole.valueOf(context.role());
        return new AuthResponse.UserInfo(
                user.id(), user.name(), user.email(), role, user.workspaceTheme(),
                user.createdAt(), true);
    }

    public AuthResponse.UserInfo updateWorkspaceTheme(String email, String workspaceTheme) {
        String theme = workspaceTheme.trim().toLowerCase(Locale.ROOT);
        if (!WORKSPACE_THEMES.contains(theme)) {
            throw new IllegalArgumentException("Unsupported workspace theme");
        }
        if (staff != null) { staff.theme(TenantContext.require().userId(), theme); return currentUser(email); }
        AppUser user = userRepository.findByEmailIgnoreCase(email)
                .orElseThrow(InvalidCredentialsException::new);
        user.setWorkspaceTheme(theme);
        return AuthResponse.UserInfo.from(userRepository.save(user));
    }

    public List<AuthResponse.UserInfo> listUsers() {
        return userRepository.findAll(Sort.by(Sort.Direction.DESC, "createdAt")).stream()
                .map(AuthResponse.UserInfo::from)
                .toList();
    }

    public Page<AuthResponse.UserInfo> listUsers(int page, int size) {
        Pageable pageable = PageRequest.of(page, size, Sort.by(Sort.Direction.DESC, "createdAt"));
        return userRepository.findAll(pageable).map(AuthResponse.UserInfo::from);
    }

    public List<StoreMembershipResponse> stores(String email) {
        if (platformAccessService == null) {
            return List.of();
        }
        PlatformAccessService.PlatformUser user =
                platformAccessService.findUserByEmail(normalizeEmail(email));
        if (user == null || !"ACTIVE".equals(user.status())) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Authentication is required");
        }
        return platformAccessService.findActiveTenantsForUser(user.id()).stream()
                .map(tenant -> {
                    PlatformAccessService.MembershipRecord membership =
                            platformAccessService.findActiveMembership(user.id(), tenant.id());
                    return new StoreMembershipResponse(
                            tenant.id(), tenant.storeId(), tenant.storeName(),
                            membership == null ? null : membership.role());
                })
                .toList();
    }

    public void bootstrapInitialOwner(String name, String email) {
        if (email == null || email.isBlank()) return;
        if (staff != null) { staff.bootstrap(name, normalizeEmail(email)); return; }
        jdbcTemplate.execute("SELECT pg_advisory_xact_lock(624118730215)");
        if (userRepository.existsByRole(UserRole.OWNER)) return;
        String normalizedEmail = normalizeEmail(email);
        AppUser existing = userRepository.findByEmailIgnoreCase(normalizedEmail).orElse(null);
        if (existing != null) {
            throw new IllegalStateException("Configured bootstrap email already belongs to a non-owner account");
        }
        AppUser owner = new AppUser();
        owner.setName(name == null || name.isBlank() ? "Owner" : name.trim());
        owner.setEmail(normalizedEmail);
        owner.setRole(UserRole.OWNER);
        owner.setActive(true);
        userRepository.saveAndFlush(owner);
    }

    public void logout(String email) {
        if (platformAccessService == null) {
            AppUser user = userRepository.findByEmailIgnoreCase(email).filter(candidate -> candidate.isActive())
                    .orElseThrow(InvalidCredentialsException::new);
            user.setTokenVersion(user.getTokenVersion() + 1);
            userRepository.save(user);
            return;
        }
        PlatformAccessService.PlatformUser user =
                platformAccessService.findUserByEmail(normalizeEmail(email));
        if (user == null || !"ACTIVE".equals(user.status())) {
            throw new InvalidCredentialsException();
        }
        platformAccessService.incrementTokenVersion(user.id());
        if (streams != null) streams.disconnectUser(user.id());
    }

    public AuthResponse.UserInfo updateUserStatus(String actorEmail, UUID userId, boolean active) {
        if (staff != null) return staff.change(userId, active, null);
        AppUser actor = activeUser(actorEmail);
        AppUser target = userById(userId);
        preventSelfLockout(actor, target);
        if (!active && target.isActive() && target.getRole() == UserRole.OWNER
                && userRepository.countByRoleAndActiveTrue(UserRole.OWNER) <= 1) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "The last active owner cannot be deactivated");
        }
        if (target.isActive() != active) target.setTokenVersion(target.getTokenVersion() + 1);
        target.setActive(active);
        return AuthResponse.UserInfo.from(userRepository.save(target));
    }

    public AuthResponse.UserInfo updateUserRole(String actorEmail, UUID userId, UserRole role) {
        if (staff != null) return staff.change(userId, null, role);
        AppUser actor = activeUser(actorEmail);
        AppUser target = userById(userId);
        preventSelfLockout(actor, target);
        if (target.isActive() && target.getRole() == UserRole.OWNER && role != UserRole.OWNER
                && userRepository.countByRoleAndActiveTrue(UserRole.OWNER) <= 1) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "The last active owner cannot be demoted");
        }
        if (target.getRole() != role) target.setTokenVersion(target.getTokenVersion() + 1);
        target.setRole(role);
        return AuthResponse.UserInfo.from(userRepository.save(target));
    }

    private AppUser activeUser(String email) {
        return userRepository.findByEmailIgnoreCase(email).filter(candidate -> candidate.isActive())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED,
                        "Authentication is required"));
    }

    private AppUser userById(UUID id) {
        return userRepository.findById(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "User was not found"));
    }

    private void preventSelfLockout(AppUser actor, AppUser target) {
        if (actor.getId().equals(target.getId())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "You cannot change your own account access");
        }
    }

    private String normalizeEmail(String email) {
        return email.trim().toLowerCase(Locale.ROOT);
    }

    public static class InvalidCredentialsException extends RuntimeException {
        public InvalidCredentialsException() {
            super("Invalid email or password");
        }
    }
}
