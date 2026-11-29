package com.retail.tenancy;

public final class TenantContext {
    private static final ThreadLocal<TenantInfo> CURRENT = new ThreadLocal<>();

    private TenantContext() {
    }

    public static void set(TenantInfo tenant) {
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()
                && !java.util.Objects.equals(CURRENT.get(), tenant)) {
            throw new IllegalStateException("Cannot switch tenant within a transaction");
        }
        if (tenant == null) {
            clear();
            return;
        }
        CURRENT.set(tenant);
    }

    public static TenantInfo get() {
        return CURRENT.get();
    }

    public static TenantInfo require() {
        TenantInfo tenant = CURRENT.get();
        if (tenant == null) throw new IllegalStateException("Tenant context is required");
        return tenant;
    }

    public static void clear() {
        CURRENT.remove();
    }

    public static boolean hasTenant() {
        return CURRENT.get() != null && CURRENT.get().tenantId() != null;
    }
}
