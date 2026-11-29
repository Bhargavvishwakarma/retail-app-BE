package com.retail.platform;

import com.retail.dto.OwnerOnboardingRequest;
import com.retail.tenancy.TenantContext;
import com.retail.tenancy.TenantInfo;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.util.Locale;
import java.util.UUID;

@Service
public class TenantOwnerOnboardingService {
    private final JdbcTemplate platformJdbc;
    private final TransactionTemplate platformTx;
    private final DataSource tenantDataSource;
    private final PasswordEncoder passwordEncoder;

    public record OwnerOnboardingResult(UUID tenantId, UUID userId, String state) {}

    public TenantOwnerOnboardingService(@Qualifier("platformDataSource") DataSource platformDataSource,
                                        @Qualifier("tenantDataSource") DataSource tenantDataSource,
                                        PasswordEncoder passwordEncoder) {
        this.platformJdbc=new JdbcTemplate(platformDataSource);
        this.platformTx=new TransactionTemplate(new DataSourceTransactionManager(platformDataSource));
        this.tenantDataSource=tenantDataSource;
        this.passwordEncoder=passwordEncoder;
    }

    public OwnerOnboardingResult onboard(UUID actorUserId, OwnerOnboardingRequest request) {
        String email=request.email().trim().toLowerCase(Locale.ROOT);
        String name=request.name().trim();
        if (name.isBlank() || email.isBlank())
            throw new IllegalArgumentException("Owner identity is required");
        if ((request.password()==null || request.password().isBlank())
                && (request.googleSub()==null || request.googleSub().isBlank()))
            throw new IllegalArgumentException("A password or Google identity is required");
        if (request.password()!=null && !request.password().isBlank() && request.password().length()<8)
            throw new IllegalArgumentException("Password does not meet the minimum length");

        PlatformWrite write;
        try {
            write=platformTx.execute(status -> {
                var tenantRows=platformJdbc.query(
                        "SELECT id,store_id,schema_name,provisioning_state,status "+
                        "FROM platform.tenants WHERE id=? FOR UPDATE",
                        (r,n)->new TenantRow(r.getObject("id",UUID.class),
                                r.getLong("store_id"),r.getString("schema_name"),
                                r.getString("provisioning_state"),r.getString("status")),
                        request.tenantId());
                if (tenantRows.isEmpty())
                    throw new IllegalArgumentException("Unknown tenant");
                var tenant=tenantRows.getFirst();
                if (!"ACTIVE".equals(tenant.status())
                        || (!"PENDING".equals(tenant.provisioning_state())
                        && !"FAILED".equals(tenant.provisioning_state())))
                    throw new IllegalStateException("Tenant is not ready for owner onboarding");
                if (!("s"+tenant.store_id()).equals(tenant.schema_name()))
                    throw new IllegalStateException("Tenant registry identity is invalid");

                var existing=platformJdbc.query(
                        "SELECT id FROM platform.users WHERE lower(email)=?",
                        (r,n)->r.getObject("id",UUID.class),email);
                UUID userId;
                boolean created;
                if (existing.isEmpty()) {
                    userId=UUID.randomUUID();
                    created=true;
                    String passwordHash=request.password()==null || request.password().isBlank()
                            ? null : passwordEncoder.encode(request.password());
                    platformJdbc.update(
                            "INSERT INTO platform.users(id,email,password_hash,name,status,google_sub,token_version,workspace_theme) "+
                            "VALUES (?,?,?,?,'ACTIVE',?,0,'forest')",
                            userId,email,passwordHash,name,
                            request.googleSub()==null || request.googleSub().isBlank()?null:request.googleSub().trim());
                } else {
                    userId=existing.getFirst();
                    created=false;
                    if (request.password()!=null && !request.password().isBlank())
                        platformJdbc.update("UPDATE platform.users SET password_hash=?,name=?,updated_at=CURRENT_TIMESTAMP WHERE id=?",
                                passwordEncoder.encode(request.password()),name,userId);
                    else
                        platformJdbc.update("UPDATE platform.users SET name=?,updated_at=CURRENT_TIMESTAMP WHERE id=?",name,userId);
                    if (request.googleSub()!=null && !request.googleSub().isBlank())
                        platformJdbc.update("UPDATE platform.users SET google_sub=?,updated_at=CURRENT_TIMESTAMP WHERE id=?",
                                request.googleSub().trim(),userId);
                }

                var priorMembership=platformJdbc.query(
                        "SELECT role,status,membership_version FROM platform.tenant_memberships "+
                        "WHERE user_id=(SELECT id FROM platform.users WHERE lower(email)=?) AND tenant_id=?",
                        (r,n)->new MembershipRow(r.getString("role"),r.getString("status"),r.getInt("membership_version")),
                        email,tenant.id);
                boolean membershipExisted=!priorMembership.isEmpty();
                String previousRole=membershipExisted?priorMembership.getFirst().role():null;
                String previousStatus=membershipExisted?priorMembership.getFirst().status():null;
                int previousVersion=membershipExisted?priorMembership.getFirst().membershipVersion():0;

                platformJdbc.update(
                        "INSERT INTO platform.tenant_memberships(id,user_id,tenant_id,role,status,membership_version) "+
                        "VALUES (gen_random_uuid(),?,?, 'OWNER','ACTIVE',0) "+
                        "ON CONFLICT (user_id,tenant_id) DO UPDATE SET role='OWNER',status='ACTIVE',"+
                        "membership_version=platform.tenant_memberships.membership_version+1,updated_at=CURRENT_TIMESTAMP",
                        userId,tenant.id);
                UUID operationId=UUID.randomUUID();
                platformJdbc.update(
                        "INSERT INTO platform.provisioning_operations(id,tenant_id,operation,state,actor_user_id) "+
                        "VALUES (?,?, 'OWNER_ONBOARDING','PENDING',?)",
                        operationId,tenant.id,actorUserId);
                return new PlatformWrite(userId,created,operationId,tenant.schema_name,tenant.store_id(),
                        membershipExisted,previousRole,previousStatus,previousVersion);
            });
        } catch (DataIntegrityViolationException failure) {
            throw new IllegalArgumentException("Owner identity conflicts with existing platform data",failure);
        }

        TenantInfo previous=TenantContext.get();
        try {
            TenantContext.set(new TenantInfo(request.tenantId(),write.storeId(),write.schemaName,
                    write.userId(),"OWNER",0,0));
            JdbcTemplate tenantJdbc=new JdbcTemplate(tenantDataSource);
            String passwordHash=request.password()==null || request.password().isBlank()
                    ? null : passwordEncoder.encode(request.password());
            String googleSub=request.googleSub()==null || request.googleSub().isBlank()
                    ? null : request.googleSub().trim();
            tenantJdbc.update(
                    "INSERT INTO app_users(id,name,email,password_hash,google_sub,active,token_version,role,workspace_theme,created_at) "+
                    "VALUES (?,?,?, ?,?,TRUE,0,'OWNER','forest',CURRENT_TIMESTAMP) "+
                    "ON CONFLICT (id) DO UPDATE SET name=EXCLUDED.name,email=EXCLUDED.email,"+
                    "password_hash=COALESCE(EXCLUDED.password_hash,app_users.password_hash),"+
                    "google_sub=COALESCE(EXCLUDED.google_sub,app_users.google_sub),active=TRUE,role='OWNER',workspace_theme=app_users.workspace_theme",
                    write.userId(),name,email,passwordHash,googleSub);
        } catch (RuntimeException failure) {
            compensateOnboarding(actorUserId,write,request.tenantId(),"Owner projection failed");
            throw new IllegalStateException("Owner onboarding failed; platform changes were compensated",failure);
        } finally {
            TenantContext.set(previous);
        }

        platformJdbc.update(
                "UPDATE platform.tenants SET provisioning_state='READY',updated_at=CURRENT_TIMESTAMP WHERE id=?",
                request.tenantId());
        platformJdbc.update(
                "UPDATE platform.provisioning_operations SET state='READY',detail='Owner onboarding completed',completed_at=CURRENT_TIMESTAMP WHERE id=?",
                write.operationId());
        platformJdbc.update(
                "INSERT INTO platform.audit_logs(actor,action,target,metadata) VALUES (?, 'TENANT_OWNER_ONBOARDING_COMPLETED', ?, '{}'::jsonb)",
                actorUserId,request.tenantId().toString());
        return new OwnerOnboardingResult(request.tenantId(),write.userId(),"READY");
    }

    private void compensateOnboarding(UUID actorUserId, PlatformWrite write, UUID tenantId, String detail) {
        platformTx.executeWithoutResult(status -> {
            if (write.membershipExisted()) {
                platformJdbc.update(
                        "UPDATE platform.tenant_memberships SET role=?,status=?,membership_version=?,updated_at=CURRENT_TIMESTAMP "+
                        "WHERE user_id=? AND tenant_id=?",
                        write.previousRole(),write.previousStatus(),write.previousVersion(),write.userId(),tenantId);
            } else {
                platformJdbc.update("DELETE FROM platform.tenant_memberships WHERE user_id=? AND tenant_id=?",write.userId(),tenantId);
            }
            if (write.created()) platformJdbc.update("DELETE FROM platform.users WHERE id=?",write.userId());
            platformJdbc.update("UPDATE platform.tenants SET provisioning_state='FAILED',updated_at=CURRENT_TIMESTAMP WHERE id=?",tenantId);
            platformJdbc.update("UPDATE platform.provisioning_operations SET state='FAILED',detail=?,completed_at=CURRENT_TIMESTAMP WHERE id=?",
                    detail,write.operationId());
            platformJdbc.update(
                    "INSERT INTO platform.audit_logs(actor,action,target,metadata) VALUES (?, 'TENANT_OWNER_ONBOARDING_FAILED', ?, '{}'::jsonb)",
                    actorUserId,tenantId.toString());
        });
    }

    private record TenantRow(UUID id,long store_id,String schema_name,String provisioning_state,String status) {}
    private record MembershipRow(String role,String status,int membershipVersion) {}
    private record PlatformWrite(UUID userId, boolean created, UUID operationId, String schemaName,
                                 long storeId, boolean membershipExisted, String previousRole,
                                 String previousStatus, int previousVersion) {}
}
