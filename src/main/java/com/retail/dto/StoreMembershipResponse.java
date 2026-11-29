package com.retail.dto;

import java.util.UUID;

public record StoreMembershipResponse(UUID tenantId, long storeId, String storeName, String role) {
}
