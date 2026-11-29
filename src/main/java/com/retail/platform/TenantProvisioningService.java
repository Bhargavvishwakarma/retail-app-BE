package com.retail.platform;

import com.retail.tenancy.*;
import org.flywaydb.core.Flyway;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import javax.sql.DataSource;
import java.util.UUID;

@Service
public class TenantProvisioningService {
    private final PlatformAccessService platform;
    private final DataSource source;
    public TenantProvisioningService(PlatformAccessService platform, @Qualifier("tenantDataSource") DataSource source) {
        this.platform=platform; this.source=source;
    }
    /** Only a registry ID is accepted. Existing versioned scripts are validated on every run. */
    public void migrate(UUID tenantId) {
        var tenant=platform.findTenantById(tenantId);
        if(tenant==null) throw new IllegalArgumentException("Unknown tenant");
        var previous=TenantContext.get();
        try {
            TenantContext.set(new TenantInfo(tenant.id(),tenant.storeId(),tenant.schemaName(),new UUID(0,0),"OWNER",0,0));
            Flyway.configure().dataSource(source).locations("classpath:db/tenant")
                    .schemas(tenant.schemaName()).defaultSchema(tenant.schemaName())
                    .table("flyway_tenant_history").load().migrate();
        } finally { TenantContext.set(previous); }
    }
}
