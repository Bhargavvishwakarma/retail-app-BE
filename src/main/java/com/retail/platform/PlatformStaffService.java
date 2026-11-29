package com.retail.platform;

import com.retail.dto.AuthResponse;
import com.retail.model.UserRole;
import com.retail.tenancy.TenantContext;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;
import javax.sql.DataSource;
import java.util.UUID;

/** Master membership and tenant-local recipient projection are changed atomically. */
@Service
public class PlatformStaffService {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    public PlatformStaffService(@Qualifier("platformDataSource") DataSource source) {
        jdbc = new JdbcTemplate(source);
        tx = new TransactionTemplate(new DataSourceTransactionManager(source));
    }
    public AuthResponse.UserInfo invite(String name, String email) {
        var tenant = TenantContext.require();
        return tx.execute(status -> {
            lock(tenant.tenantId());
            UUID id = jdbc.query("SELECT id FROM platform.users WHERE email=?", (rs,n)->rs.getObject(1,UUID.class),email)
                    .stream().findFirst().orElseGet(() -> {
                        UUID created = UUID.randomUUID();
                        jdbc.update("INSERT INTO platform.users(id,name,email) VALUES (?,?,?)",created,name,email);
                        return created;
                    });
            if (jdbc.queryForObject("SELECT count(*) FROM platform.tenant_memberships WHERE user_id=? AND tenant_id=?",Long.class,id,tenant.tenantId()) > 0)
                throw new ResponseStatusException(HttpStatus.CONFLICT,"Store membership already exists");
            jdbc.update("INSERT INTO platform.tenant_memberships(user_id,tenant_id,role) VALUES (?,?,'RECEPTIONIST')",id,tenant.tenantId());
            jdbc.update("INSERT INTO " + tenant.schemaName() + ".app_users(id,name,email,role,created_at) VALUES (?,?,?,'RECEPTIONIST',CURRENT_TIMESTAMP)",id,name,email);
            return info(id,tenant.schemaName());
        });
    }
    public AuthResponse.UserInfo change(UUID id, Boolean active, UserRole role) {
        var tenant = TenantContext.require();
        if (id.equals(tenant.userId())) throw new ResponseStatusException(HttpStatus.CONFLICT,"You cannot change your own account access");
        return tx.execute(status -> {
            lock(tenant.tenantId());
            var rows=jdbc.queryForList("SELECT role,status FROM platform.tenant_memberships WHERE user_id=? AND tenant_id=? FOR UPDATE",id,tenant.tenantId());
            if(rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND,"Store member not found");
            var old=rows.get(0);
            if ("OWNER".equals(old.get("role")) && "ACTIVE".equals(old.get("status"))
                    && (Boolean.FALSE.equals(active) || role == UserRole.RECEPTIONIST)
                    && jdbc.queryForObject("SELECT count(*) FROM platform.tenant_memberships WHERE tenant_id=? AND role='OWNER' AND status='ACTIVE'",Long.class,tenant.tenantId())<=1)
                throw new ResponseStatusException(HttpStatus.CONFLICT,"The last active owner cannot be removed");
            String newStatus=active==null?old.get("status").toString():active?"ACTIVE":"REVOKED";
            String newRole=role==null?old.get("role").toString():role.name();
            jdbc.update("UPDATE platform.tenant_memberships SET role=?,status=?,membership_version=membership_version+1,updated_at=CURRENT_TIMESTAMP WHERE user_id=? AND tenant_id=?",newRole,newStatus,id,tenant.tenantId());
            jdbc.update("UPDATE " + tenant.schemaName()+".app_users SET role=?,active=?,token_version=token_version+1 WHERE id=?",newRole,"ACTIVE".equals(newStatus),id);
            return info(id,tenant.schemaName());
        });
    }
    public void theme(UUID id,String theme) {
        var tenant=TenantContext.require();
        tx.executeWithoutResult(status -> {
            jdbc.update("UPDATE platform.users SET workspace_theme=?,updated_at=CURRENT_TIMESTAMP WHERE id=?",theme,id);
            jdbc.update("UPDATE "+tenant.schemaName()+".app_users SET workspace_theme=? WHERE id=?",theme,id);
        });
    }
    public void bootstrap(String name, String email) {
        tx.executeWithoutResult(status -> {
            UUID tenantId=jdbc.queryForObject("SELECT id FROM platform.tenants WHERE store_id=1625 FOR UPDATE",UUID.class);
            if(jdbc.queryForObject("SELECT count(*) FROM platform.tenant_memberships WHERE tenant_id=? AND role='OWNER'",Long.class,tenantId)>0) return;
            if(jdbc.queryForObject("SELECT count(*) FROM platform.users WHERE email=?",Long.class,email)>0)
                throw new IllegalStateException("Bootstrap email already belongs to an existing account");
            UUID id=UUID.randomUUID();
            jdbc.update("INSERT INTO platform.users(id,name,email) VALUES (?,?,?)",id,name,email);
            jdbc.update("INSERT INTO platform.tenant_memberships(user_id,tenant_id,role) VALUES (?,?,'OWNER')",id,tenantId);
            jdbc.update("INSERT INTO s1625.app_users(id,name,email,role,created_at) VALUES (?,?,?,'OWNER',CURRENT_TIMESTAMP)",id,name,email);
        });
    }
    private void lock(UUID tenantId) {
        jdbc.queryForObject("SELECT id FROM platform.tenants WHERE id=? FOR UPDATE",UUID.class,tenantId);
    }
    private AuthResponse.UserInfo info(UUID id,String schema) {
        return jdbc.queryForObject("SELECT * FROM "+schema+".app_users WHERE id=?",(r,n)->new AuthResponse.UserInfo(id,r.getString("name"),r.getString("email"),UserRole.valueOf(r.getString("role")),r.getString("workspace_theme"),r.getTimestamp("created_at").toLocalDateTime(),r.getBoolean("active")),id);
    }
}

