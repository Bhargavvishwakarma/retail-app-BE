package com.retail.config;

import com.retail.tenancy.TenantContext;
import org.hibernate.context.spi.CurrentTenantIdentifierResolver;
import org.hibernate.engine.jdbc.connections.spi.MultiTenantConnectionProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.orm.jpa.HibernatePropertiesCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import javax.sql.DataSource;
import java.sql.*;

@Configuration
public class HibernateTenancyConfiguration {
    @Bean
    HibernatePropertiesCustomizer tenantHibernateProperties(@Qualifier("platformDataSource") DataSource platform,
                                                            @Qualifier("tenantDataSource") DataSource tenants) {
        return properties -> {
            properties.put("hibernate.tenant_identifier_resolver", new CurrentTenantIdentifierResolver<String>() {
                public String resolveCurrentTenantIdentifier() {
                    return TenantContext.hasTenant() ? TenantContext.require().tenantId().toString() : "NO_TENANT";
                }
                public boolean validateExistingCurrentSessions() { return true; }
            });
            properties.put("hibernate.multi_tenant_connection_provider", new MultiTenantConnectionProvider<String>() {
                public Connection getAnyConnection() throws SQLException { return platform.getConnection(); }
                public void releaseAnyConnection(Connection connection) throws SQLException { connection.close(); }
                public Connection getConnection(String tenantId) throws SQLException {
                    if (!TenantContext.require().tenantId().toString().equals(tenantId))
                        throw new SQLException("Hibernate tenant context mismatch");
                    return tenants.getConnection();
                }
                public void releaseConnection(String tenantId, Connection connection) throws SQLException { connection.close(); }
                public boolean supportsAggressiveRelease() { return false; }
                public boolean isUnwrappableAs(Class<?> type) { return type.isInstance(this); }
                public <T> T unwrap(Class<T> type) { if(type.isInstance(this)) return type.cast(this); throw new IllegalArgumentException("Unsupported unwrap"); }
            });
        };
    }
}
