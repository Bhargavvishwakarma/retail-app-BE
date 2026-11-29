package com.retail.dto;

import java.util.List;
import java.util.UUID;

public record MultipleStoreSelectionResponse(
        UUID userId,
        String name,
        String email,
        boolean requiresStoreSelection,
        List<StoreMembershipResponse> stores, String selectionToken
) {
}

