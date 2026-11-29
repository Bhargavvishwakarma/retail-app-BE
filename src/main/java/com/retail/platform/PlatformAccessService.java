package com.retail.platform;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

@Service
public class PlatformAccessService {
    private final JdbcTemplate jdbcTemplate;

    public PlatformAccessService(@Qualifier("platformDataSource") javax.sql.DataSource dataSource) {
        this.jdbcTemplate = new JdbcTemplate(dataSource);
    }

    public record PlatformUser(UUID id, String email, String passwordHash, String name, String status,
                               String googleSub, int tokenVersion, String workspaceTheme, java.time.LocalDateTime createdAt,
                               boolean platformAdmin) {
        public PlatformUser(UUID id,String email,String passwordHash,String name,String status,String googleSub,int tokenVersion,String workspaceTheme) { this(id,email,passwordHash,name,status,googleSub,tokenVersion,workspaceTheme,null,false); }
        public PlatformUser(UUID id,String email,String passwordHash,String name,String status,String googleSub,int tokenVersion,String workspaceTheme,java.time.LocalDateTime createdAt) { this(id,email,passwordHash,name,status,googleSub,tokenVersion,workspaceTheme,createdAt,false); }
    }

    public record TenantRecord(UUID id, long storeId, String storeName, String schemaName, String status,
                               String timezone, String currency, String provisioningState) {
        public TenantRecord(UUID id,long storeId,String storeName,String schemaName,String status,String timezone,String currency) {
            this(id,storeId,storeName,schemaName,status,timezone,currency,"READY");
        }
    }

    public record MembershipRecord(UUID id, UUID userId, UUID tenantId, String role, String status,
                                   int membershipVersion) {
    }

    public PlatformUser findUserByEmail(String email) {
        String normalized = email == null ? null : email.trim().toLowerCase(Locale.ROOT);
        if (normalized == null) return null;
        List<PlatformUser> users = jdbcTemplate.query(
                "SELECT id,email,password_hash,name,status,google_sub,token_version,workspace_theme,created_at,is_platform_admin " +
                        "FROM platform.users WHERE lower(email)=?",
                (resultSet, rowNum) -> userFrom(resultSet),
                normalized);
        return users.isEmpty() ? null : users.get(0);
    }

    public PlatformUser findUserByGoogleSub(String googleSub) {
        if (googleSub == null) return null;
        List<PlatformUser> users = jdbcTemplate.query(
                "SELECT id,email,password_hash,name,status,google_sub,token_version,workspace_theme,created_at,is_platform_admin " +
                        "FROM platform.users WHERE google_sub=?",
                (resultSet, rowNum) -> userFrom(resultSet),
                googleSub);
        return users.isEmpty() ? null : users.get(0);
    }

    public PlatformUser findUserById(UUID userId) {
        List<PlatformUser> users = jdbcTemplate.query(
                "SELECT id,email,password_hash,name,status,google_sub,token_version,workspace_theme,created_at,is_platform_admin " +
                        "FROM platform.users WHERE id=?",
                (resultSet, rowNum) -> userFrom(resultSet),
                userId);
        return users.isEmpty() ? null : users.get(0);
    }

    public List<TenantRecord> findActiveTenantsForUser(UUID userId) {
        return jdbcTemplate.query(
                "SELECT t.id,t.store_id,t.store_name,t.schema_name,t.status,t.timezone,t.currency,t.provisioning_state " +
                        "FROM platform.tenants t JOIN platform.tenant_memberships m ON m.tenant_id=t.id " +
                        "WHERE m.user_id=? AND m.status='ACTIVE' AND t.status='ACTIVE' "+
                        "AND t.provisioning_state='READY'",
                (resultSet, rowNum) -> new TenantRecord(
                        resultSet.getObject("id", UUID.class),
                        resultSet.getLong("store_id"),
                        resultSet.getString("store_name"),
                        resultSet.getString("schema_name"),
                        resultSet.getString("status"),
                        resultSet.getString("timezone"),
                        resultSet.getString("currency"),
                        resultSet.getString("provisioning_state")),
                userId);
    }

    public List<TenantRecord> findActiveTenants() {
        return jdbcTemplate.query(
                "SELECT id,store_id,store_name,schema_name,status,timezone,currency,provisioning_state " +
                "FROM platform.tenants WHERE status='ACTIVE' AND provisioning_state='READY' ORDER BY store_id",
                (resultSet, rowNum) -> new TenantRecord(
                        resultSet.getObject("id", UUID.class),
                        resultSet.getLong("store_id"),
                        resultSet.getString("store_name"),
                        resultSet.getString("schema_name"),
                        resultSet.getString("status"),
                        resultSet.getString("timezone"),
                        resultSet.getString("currency"),
                        resultSet.getString("provisioning_state")));
    }

    public MembershipRecord findActiveMembership(UUID userId, UUID tenantId) {
        List<MembershipRecord> memberships = jdbcTemplate.query(
                "SELECT id,user_id,tenant_id,role,status,membership_version " +
                        "FROM platform.tenant_memberships WHERE user_id=? AND tenant_id=?",
                (resultSet, rowNum) -> new MembershipRecord(
                        resultSet.getObject("id", UUID.class),
                        resultSet.getObject("user_id", UUID.class),
                        resultSet.getObject("tenant_id", UUID.class),
                        resultSet.getString("role"),
                        resultSet.getString("status"),
                        resultSet.getInt("membership_version")),
                userId, tenantId);
        return memberships.isEmpty() ? null : memberships.get(0);
    }

    public TenantRecord findTenantById(UUID tenantId) {
        List<TenantRecord> tenants = jdbcTemplate.query(
                "SELECT id,store_id,store_name,schema_name,status,timezone,currency,provisioning_state " +
                        "FROM platform.tenants WHERE id=?",
                (resultSet, rowNum) -> tenantFrom(resultSet),
                tenantId);
        return tenants.isEmpty() ? null : tenants.get(0);
    }

    public UUID createOrUpdateUser(String email, String passwordHash, String name, String googleSub) {
        UUID id = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO platform.users(id,email,password_hash,name,status,google_sub,token_version,workspace_theme) " +
                        "VALUES (?,?,?,?, 'ACTIVE',?,?, 'forest') " +
                        "ON CONFLICT (email) DO UPDATE SET name=EXCLUDED.name, " +
                        "password_hash=COALESCE(EXCLUDED.password_hash,platform.users.password_hash), " +
                        "google_sub=COALESCE(EXCLUDED.google_sub,platform.users.google_sub), " +
                        "updated_at=CURRENT_TIMESTAMP",
                id, email.trim().toLowerCase(Locale.ROOT), passwordHash, name, googleSub,
                0);
        return jdbcTemplate.queryForObject(
                "SELECT id FROM platform.users WHERE lower(email)=?",
                UUID.class, email.trim().toLowerCase(Locale.ROOT));
    }

    public void ensureFirstTenantAndMembership(UUID userId, String role) {
        UUID tenantId = jdbcTemplate.queryForObject(
                "SELECT id FROM platform.tenants WHERE store_id=?",
                UUID.class, 1625L);
        jdbcTemplate.update(
                "INSERT INTO platform.tenant_memberships " +
                        "(id,user_id,tenant_id,role,status,membership_version,created_at,updated_at) " +
                        "VALUES (?,?,?,?, 'ACTIVE',0,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP) " +
                        "ON CONFLICT (user_id,tenant_id) DO UPDATE SET role=EXCLUDED.role," +
                        "status='ACTIVE',updated_at=CURRENT_TIMESTAMP",
                UUID.randomUUID(), userId, tenantId, role);
    }

    public void incrementTokenVersion(UUID userId) {
        jdbcTemplate.update(
                "UPDATE platform.users SET token_version=token_version+1,updated_at=CURRENT_TIMESTAMP WHERE id=?",
                userId);
    }

    public void incrementMembershipVersion(UUID userId, UUID tenantId) {
        jdbcTemplate.update(
                "UPDATE platform.tenant_memberships SET membership_version=membership_version+1," +
                        "updated_at=CURRENT_TIMESTAMP WHERE user_id=? AND tenant_id=?",
                userId, tenantId);
    }

    public void linkGoogleIdentity(UUID userId, String googleSub) {
        jdbcTemplate.update(
                "UPDATE platform.users SET google_sub=?,updated_at=CURRENT_TIMESTAMP WHERE id=?",
                googleSub, userId);
    }

    public void revokeRefreshTokenHash(String tokenHash) {
        jdbcTemplate.update(
                "UPDATE platform.refresh_tokens SET revoked_at=CURRENT_TIMESTAMP WHERE token_hash=? AND revoked_at IS NULL",
                tokenHash);
    }

    public void recordAudit(UUID actor, String action, String target, String metadata) {
        jdbcTemplate.update(
                "INSERT INTO platform.audit_logs(id,actor,action,target,metadata,timestamp) " +
                        "VALUES (?,?,?,?,CAST(? AS jsonb),CURRENT_TIMESTAMP)",
                UUID.randomUUID(), actor, action, target, metadata == null ? "{}" : metadata);
    }

    private PlatformUser userFrom(ResultSet resultSet) throws SQLException {
        return new PlatformUser(
                resultSet.getObject("id", UUID.class),
                resultSet.getString("email"),
                resultSet.getString("password_hash"),
                resultSet.getString("name"),
                resultSet.getString("status"),
                resultSet.getString("google_sub"),
                resultSet.getInt("token_version"),
                resultSet.getString("workspace_theme"), resultSet.getTimestamp("created_at").toLocalDateTime(),
                resultSet.getBoolean("is_platform_admin"));
    }

    private TenantRecord tenantFrom(ResultSet resultSet) throws SQLException {
        return new TenantRecord(
                resultSet.getObject("id", UUID.class),
                resultSet.getLong("store_id"),
                resultSet.getString("store_name"),
                resultSet.getString("schema_name"),
                resultSet.getString("status"),
                resultSet.getString("timezone"),
                resultSet.getString("currency"),
                resultSet.getString("provisioning_state"));
    }
}

