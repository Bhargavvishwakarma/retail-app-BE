package com.retail.tenancy;

import java.time.LocalDate;

public final class TenantCacheKeys {
    private TenantCacheKeys() {
    }

    public static String today() {
        TenantInfo tenant = TenantContext.get();
        if (tenant == null) throw new IllegalStateException("Tenant context is required for dashboard cache access");
        return tenant.tenantId() + ":" + com.retail.util.StoreTime.today();
    }

    public static String range(LocalDate from, LocalDate to) {
        TenantInfo tenant = TenantContext.get();
        if (tenant == null) throw new IllegalStateException("Tenant context is required for dashboard cache access");
        return tenant.tenantId() + ":" + from + ":" + to;
    }
}
