package com.retail.platform;

import com.retail.dto.OwnerOnboardingRequest;
import com.retail.tenancy.TenantContext;
import com.retail.tenancy.TenantInfo;
import org.springframework.beans.factory.annotation.Qualifier;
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
    private final DataSource platformSource;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final DataSource tenantSource;
    private final PasswordEncoder encoder;

    public record OwnerOnboardingResult(UUID tenantId, UUID userId, String state) {}
    private record Identity(UUID id, String name, String email, String hash, String google,
                            String status, int version, String theme) {}
    private record Intent(Identity user, UUID operation, TenantInfo tenant) {}

    public TenantOwnerOnboardingService(@Qualifier("platformDataSource") DataSource platformSource,
                                        @Qualifier("tenantDataSource") DataSource tenantSource,
                                        PasswordEncoder encoder) {
        this.platformSource=platformSource;
        this.jdbc=new JdbcTemplate(platformSource);
        this.tx=new TransactionTemplate(new DataSourceTransactionManager(platformSource));
        this.tenantSource=tenantSource;
        this.encoder=encoder;
    }

    public OwnerOnboardingResult onboard(UUID actor, OwnerOnboardingRequest request) {
        Long store=jdbc.queryForObject("SELECT store_id FROM platform.tenants WHERE id=?",Long.class,request.tenantId());
        return ProvisioningGuard.run(platformSource,store,actor,()->onboardLocked(actor,request));
    }

    private OwnerOnboardingResult onboardLocked(UUID actor, OwnerOnboardingRequest request) {
        String email=request.email().trim().toLowerCase(Locale.ROOT);
        String name=request.name().trim();
        String password=blankToNull(request.password());
        String google=blankToNull(request.googleSub());
        if (name.isBlank() || email.isBlank() || (password!=null && password.length()<8))
            throw new IllegalArgumentException("Invalid owner identity");

        // Commit a durable identity and membership intent before touching the other database.
        // FAILED tenants cannot authenticate. Retaining this intent makes retries non-destructive.
        Intent intent=tx.execute(status -> {
            var rows=jdbc.query("SELECT store_id,schema_name,status,provisioning_state FROM platform.tenants WHERE id=? FOR UPDATE",
                    (r,n)->new String[]{r.getString(1),r.getString(2),r.getString(3),r.getString(4)},request.tenantId());
            if (rows.isEmpty()) throw new IllegalArgumentException("Unknown tenant");
            var row=rows.getFirst();
            if (!"ACTIVE".equals(row[2]) || !("PENDING".equals(row[3]) || "FAILED".equals(row[3])))
                throw new IllegalStateException("Tenant is not ready for owner onboarding");
            long store=Long.parseLong(row[0]);
            if (!("s"+store).equals(row[1])) throw new IllegalStateException("Invalid tenant identity");
            TenantInfo tenant=new TenantInfo(request.tenantId(),store,row[1],new UUID(0,0),"OWNER",0,0);
            // Serialize reuse of the same identity across different stores as well.
            jdbc.queryForObject("SELECT pg_advisory_xact_lock(hashtext(?))",Object.class,"owner:"+email);
            var users=jdbc.query("SELECT id,name,email,password_hash,google_sub,status,token_version,workspace_theme FROM platform.users WHERE lower(email)=? FOR UPDATE",
                    (r,n)->new Identity(r.getObject(1,UUID.class),r.getString(2),r.getString(3),r.getString(4),r.getString(5),r.getString(6),r.getInt(7),r.getString(8)),email);
            Identity user;
            if (users.isEmpty()) {
                if (password==null && google==null) throw new IllegalArgumentException("A password or Google identity is required for a new owner");
                user=new Identity(UUID.randomUUID(),name,email,password==null?null:encoder.encode(password),google,"ACTIVE",0,"forest");
                jdbc.update("INSERT INTO platform.users(id,name,email,password_hash,google_sub,status) VALUES (?,?,?,?,?,'ACTIVE')",
                        user.id(),user.name(),user.email(),user.hash(),user.google());
            } else {
                user=users.getFirst();
                if (!"ACTIVE".equals(user.status()) || !name.equals(user.name())
                        || (password!=null && (user.hash()==null || !encoder.matches(password,user.hash())))
                        || (google!=null && !google.equals(user.google())))
                    throw new IllegalArgumentException("Existing owner identity must be reused without changes");
            }
            var memberships=jdbc.query("SELECT role,status FROM platform.tenant_memberships WHERE user_id=? AND tenant_id=? FOR UPDATE",
                    (r,n)->new String[]{r.getString(1),r.getString(2)},user.id(),request.tenantId());
            // The password was verified above. A caller-supplied Google subject is not proof of control.
            if (!users.isEmpty() && memberships.isEmpty() && password==null)
                throw new IllegalArgumentException("Existing account password verification is required for a new membership");
            if (!memberships.isEmpty() && !("OWNER".equals(memberships.getFirst()[0]) && "ACTIVE".equals(memberships.getFirst()[1])))
                throw new IllegalArgumentException("Existing membership cannot be promoted or reactivated by onboarding");
            Integer otherOwners=jdbc.queryForObject("SELECT count(*) FROM platform.tenant_memberships WHERE tenant_id=? AND role='OWNER' AND user_id<>?",
                    Integer.class,request.tenantId(),user.id());
            if (otherOwners!=null && otherOwners>0) throw new IllegalStateException("Retry onboarding with the original owner identity");
            if (memberships.isEmpty()) jdbc.update("INSERT INTO platform.tenant_memberships(id,user_id,tenant_id,role,status,membership_version) VALUES (gen_random_uuid(),?,?,'OWNER','ACTIVE',0)",user.id(),request.tenantId());
            UUID operation=UUID.randomUUID();
            jdbc.update("UPDATE platform.provisioning_operations SET state='FAILED',detail='Interrupted attempt; superseded by retry',completed_at=CURRENT_TIMESTAMP WHERE tenant_id=? AND operation='OWNER_ONBOARDING' AND state='PENDING' AND completed_at IS NULL",request.tenantId());
            jdbc.update("INSERT INTO platform.provisioning_operations(id,tenant_id,operation,state,actor_user_id) VALUES (?,?,'OWNER_ONBOARDING','PENDING',?)",operation,request.tenantId(),actor);
            audit(actor,request.tenantId(),"TENANT_OWNER_ONBOARDING_STARTED");
            return new Intent(user,operation,tenant);
        });

        var previous=TenantContext.get();
        try {
            TenantProvisioningService.verifyMigration(tenantSource,intent.tenant());
            TenantContext.set(intent.tenant());
            var user=intent.user();
            var tenantJdbc=new JdbcTemplate(tenantSource);
            new TransactionTemplate(new DataSourceTransactionManager(tenantSource)).executeWithoutResult(status -> {
                // Never update an existing local account. Reconcile a prior successful projection on retry.
                tenantJdbc.update("INSERT INTO app_users(id,name,email,password_hash,google_sub,active,token_version,role,workspace_theme,created_at) VALUES (?,?,?,?,?,TRUE,?,'OWNER',?,CURRENT_TIMESTAMP) ON CONFLICT (id) DO NOTHING",
                        user.id(),user.name(),user.email(),user.hash(),user.google(),user.version(),user.theme());
                Boolean matches=tenantJdbc.queryForObject("SELECT name=? AND email=? AND password_hash IS NOT DISTINCT FROM ? AND google_sub IS NOT DISTINCT FROM ? AND active AND role='OWNER' AND token_version=? AND workspace_theme=? FROM app_users WHERE id=?",
                        Boolean.class,user.name(),user.email(),user.hash(),user.google(),user.version(),user.theme(),user.id());
                if (!Boolean.TRUE.equals(matches)) throw new IllegalStateException("Existing tenant owner projection conflicts with platform identity");
            });
            tx.executeWithoutResult(status -> {
                // Recheck security state at finalization; never revive an independently revoked membership.
                var active=jdbc.query("SELECT u.id FROM platform.users u JOIN platform.tenant_memberships m ON m.user_id=u.id JOIN platform.tenants t ON t.id=m.tenant_id WHERE u.id=? AND t.id=? AND u.status='ACTIVE' AND u.token_version=? AND m.role='OWNER' AND m.status='ACTIVE' AND t.status='ACTIVE' FOR UPDATE OF u,m,t",
                        (r,n)->r.getObject(1,UUID.class),user.id(),request.tenantId(),user.version());
                if (active.isEmpty()) throw new IllegalStateException("Owner access changed during onboarding");
                jdbc.update("UPDATE platform.tenants SET provisioning_state='READY',updated_at=CURRENT_TIMESTAMP WHERE id=?",request.tenantId());
                jdbc.update("UPDATE platform.provisioning_operations SET state='READY',detail='Owner onboarding completed',completed_at=CURRENT_TIMESTAMP WHERE id=?",intent.operation());
                audit(actor,request.tenantId(),"TENANT_OWNER_ONBOARDING_COMPLETED");
            });
            return new OwnerOnboardingResult(request.tenantId(),user.id(),"READY");
        } catch (RuntimeException failure) {
            try {
                tx.executeWithoutResult(status -> {
                    jdbc.update("UPDATE platform.tenants SET provisioning_state='FAILED',updated_at=CURRENT_TIMESTAMP WHERE id=?",request.tenantId());
                    jdbc.update("UPDATE platform.provisioning_operations SET state='FAILED',detail='Owner onboarding incomplete; retry original identity',completed_at=CURRENT_TIMESTAMP WHERE id=?",intent.operation());
                    audit(actor,request.tenantId(),"TENANT_OWNER_ONBOARDING_FAILED");
                });
            } catch (RuntimeException recordingFailure) { failure.addSuppressed(recordingFailure); }
            throw new IllegalStateException("Owner onboarding incomplete; retained intent and projection require reconciliation on retry",failure);
        } finally { TenantContext.set(previous); }
    }

    private void audit(UUID actor,UUID tenant,String action) {
        jdbc.update("INSERT INTO platform.audit_logs(actor,action,target,metadata) VALUES (?,?,?,'{}'::jsonb)",actor,action,tenant.toString());
    }
    private static String blankToNull(String value) { return value==null || value.isBlank()?null:value; }
}
