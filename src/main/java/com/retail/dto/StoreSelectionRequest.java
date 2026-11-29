package com.retail.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

import java.util.UUID;

public record StoreSelectionRequest(
        @Email String email,
        String password,
        @NotNull UUID tenantId, String selectionToken
) {
    public StoreSelectionRequest(String email, String password, UUID tenantId) { this(email,password,tenantId,null); }
}

