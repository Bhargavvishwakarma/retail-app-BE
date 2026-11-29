package com.retail.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.UUID;

public record OwnerOnboardingRequest(
        @NotNull UUID tenantId,
        @NotBlank @Size(min = 1, max = 255) String name,
        @NotBlank @Email @Size(max = 255) String email,
        @Size(max = 255) String password,
        @Size(max = 255) String googleSub
) {
}
