package com.retail.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record ProvisionTenantRequest(
        @NotBlank @Size(min = 2, max = 255) String storeName,
        @Min(1) @Max(9999999999L) long storeId,
        @Size(max = 100) String timezone,
        @Size(max = 10) String currency
) {
}
