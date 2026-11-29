package com.retail.platform;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.UUID;

@Service
public class RefreshTokenService {
    private final PlatformAccessService platformAccess;
    private final javax.sql.DataSource platformDataSource;
    private final SecureRandom random = new SecureRandom();

    public RefreshTokenService(PlatformAccessService platformAccess,
                               @Qualifier("platformDataSource") DataSource platformDataSource) {
        this.platformAccess = platformAccess;
        this.platformDataSource = platformDataSource;
    }

    public String issue(UUID userId, UUID tenantId, int tokenVersion, int membershipVersion) {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        String hash = hash(token);
        Instant expiry = Instant.now().plus(30, ChronoUnit.DAYS);
        try (var connection = platformDataSource.getConnection();
             var statement = connection.prepareStatement(
                     "INSERT INTO platform.refresh_tokens " +
                             "(id,user_id,tenant_id,session_id,token_hash,token_version,membership_version,expiry,created_at) " +
                             "VALUES (?,?,?,?,?,?,?,?,CURRENT_TIMESTAMP)")) {
            statement.setObject(1, UUID.randomUUID());
            statement.setObject(2, userId);
            statement.setObject(3, tenantId);
            statement.setObject(4, UUID.randomUUID());
            statement.setString(5, hash);
            statement.setInt(6, tokenVersion);
            statement.setInt(7, membershipVersion);
            statement.setTimestamp(8, Timestamp.from(expiry));
            statement.executeUpdate();
        } catch (Exception exception) {
            throw new IllegalStateException("Could not issue refresh token", exception);
        }
        platformAccess.recordAudit(userId, "REFRESH_TOKEN_ISSUED", tenantId.toString(), "{}");
        return token;
    }

    public boolean validateAndRevoke(String token, UUID userId, UUID tenantId) {
        String hash = hash(token);
        try (var connection = platformDataSource.getConnection();
             var statement = connection.prepareStatement(
                     "UPDATE platform.refresh_tokens SET revoked_at=CURRENT_TIMESTAMP " +
                             "WHERE token_hash=? AND user_id=? AND tenant_id=? AND revoked_at IS NULL " +
                             "AND expiry>CURRENT_TIMESTAMP RETURNING id")) {
            statement.setString(1, hash);
            statement.setObject(2, userId);
            statement.setObject(3, tenantId);
            try (var result = statement.executeQuery()) {
                return result.next();
            }
        } catch (Exception exception) {
            throw new IllegalStateException("Could not validate refresh token", exception);
        }
    }

    public record TokenSession(UUID userId, int tokenVersion, int membershipVersion) {
    }

    public TokenSession validateAndRevoke(String token, UUID tenantId) {
        String hash = hash(token);
        try (var connection = platformDataSource.getConnection();
             var statement = connection.prepareStatement(
                     "UPDATE platform.refresh_tokens SET revoked_at=CURRENT_TIMESTAMP " +
                             "WHERE token_hash=? AND tenant_id=? AND revoked_at IS NULL " +
                             "AND expiry>CURRENT_TIMESTAMP " +
                             "RETURNING user_id,token_version,membership_version")) {
            statement.setString(1, hash);
            statement.setObject(2, tenantId);
            try (var result = statement.executeQuery()) {
                if (!result.next()) return null;
                return new TokenSession(
                        result.getObject("user_id", UUID.class),
                        result.getInt("token_version"),
                        result.getInt("membership_version"));
            }
        } catch (Exception exception) {
            throw new IllegalStateException("Could not validate refresh token", exception);
        }
    }

    private String hash(String token) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(StandardCharsets.UTF_8));
            StringBuilder value = new StringBuilder(64);
            for (byte part : digest) value.append(String.format("%02x", part));
            return value.toString();
        } catch (Exception exception) {
            throw new IllegalStateException("Could not hash refresh token", exception);
        }
    }
}
