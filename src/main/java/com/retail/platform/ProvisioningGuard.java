package com.retail.platform;

import java.sql.SQLException;
import java.util.UUID;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;

/** A separate transaction holds a cross-process lock across the independently committed writes. */
final class ProvisioningGuard {
    static <T> T run(DataSource source, long storeId, UUID actor, Supplier<T> work) {
        Boolean allowed = new JdbcTemplate(source).queryForObject(
                "SELECT EXISTS(SELECT 1 FROM platform.users WHERE id=? AND status='ACTIVE' AND is_platform_admin)",
                Boolean.class, actor);
        if (!Boolean.TRUE.equals(allowed)) throw new AccessDeniedException("Active platform administrator required");
        try (var connection = source.getConnection()) {
            connection.setAutoCommit(false);
            try {
                try (var statement = connection.prepareStatement("SELECT pg_try_advisory_xact_lock(?)")) {
                    statement.setLong(1, -storeId);
                    try (var result = statement.executeQuery()) {
                        result.next();
                        if (!result.getBoolean(1)) throw new IllegalStateException("Tenant provisioning is already in progress");
                    }
                }
                return work.get();
            } finally {
                connection.rollback();
            }
        } catch (SQLException failure) {
            throw new IllegalStateException("Could not lock tenant provisioning", failure);
        }
    }
}
