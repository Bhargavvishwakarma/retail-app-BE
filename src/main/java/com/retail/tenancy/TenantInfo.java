package com.retail.tenancy;

import java.util.UUID;

public record TenantInfo(
        UUID tenantId,
        long storeId,
        String schemaName,
        UUID userId,
        String role,
        int tokenVersion,
        int membershipVersion
) {
    public TenantInfo {
        if (tenantId == null || userId == null) {
            throw new IllegalArgumentException("tenantId and userId are required");
        }
        if (schemaName == null || !schemaName.matches("^s[0-9]+$")) {
            throw new IllegalArgumentException("Invalid tenant schema");
        }
        if (storeId <= 0 || !schemaName.equals("s" + storeId) || tokenVersion < 0 || membershipVersion < 0) throw new IllegalArgumentException("Invalid tenant identity or version");
        if (!java.util.Set.of("OWNER", "RECEPTIONIST").contains(role)) {
            throw new IllegalArgumentException("tenant role is required");
        }
    }
}

