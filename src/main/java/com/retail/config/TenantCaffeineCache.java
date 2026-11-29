package com.retail.config;

import com.github.benmanes.caffeine.cache.Cache;
import com.retail.tenancy.TenantContext;
import org.springframework.cache.caffeine.CaffeineCache;

/** Bulk invalidation from a tenant mutation must not evict another store's entries. */
final class TenantCaffeineCache extends CaffeineCache {
    TenantCaffeineCache(String name, Cache<Object,Object> cache) { super(name,cache,false); }
    @Override public void clear() {
        if (!TenantContext.hasTenant()) { super.clear(); return; }
        String prefix=TenantContext.require().tenantId()+":";
        getNativeCache().asMap().keySet().removeIf(key -> key.toString().startsWith(prefix));
    }
    @Override public boolean invalidate() { clear(); return true; }
}
