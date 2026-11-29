package com.retail.config;

import com.retail.tenancy.TenantContext;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.flywaydb.core.Flyway;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.datasource.AbstractDataSource;
import javax.sql.DataSource;
import java.sql.*;

@Configuration
public class DataSourceConfiguration {
    private HikariDataSource pool(String url, String username, String password, String name, String schema) {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(url);
        config.setUsername(username);
        config.setPassword(password);
        config.setPoolName(name);
        config.setSchema(schema);
        config.setMaximumPoolSize(10);
        config.setConnectionTimeout(5000);
        return new HikariDataSource(config);
    }

    @Bean
    HikariDataSource platformDataSource(@Value("${spring.datasource.url}") String url,
            @Value("${spring.datasource.username}") String username,
            @Value("${spring.datasource.password}") String password) {
        return pool(url, username, password, "platform-hikari", "platform");
    }

    @Bean
    HikariDataSource tenantPool(@Value("${spring.datasource.url}") String url,
            @Value("${spring.datasource.username}") String username,
            @Value("${spring.datasource.password}") String password) {
        return pool(url, username, password, "tenant-hikari", "pg_catalog");
    }

    @Bean(name = {"tenantDataSource", "routingDataSource"})
    @Primary
    DataSource tenantDataSource(@Qualifier("tenantPool") HikariDataSource pool) {
        return new TenantSchemaDataSource(pool);
    }

    @Bean
    Flyway platformFlyway(@Qualifier("platformDataSource") DataSource dataSource) {
        Flyway flyway = Flyway.configure().dataSource(dataSource)
                .locations("classpath:db/migration/platform").schemas("platform")
                .defaultSchema("platform").table("flyway_platform_history").load();
        flyway.migrate();
        return flyway;
    }

    public static final class TenantSchemaDataSource extends AbstractDataSource {
        private final HikariDataSource pool;
        public TenantSchemaDataSource(HikariDataSource pool) { this.pool = pool; }
        @Override
        public Connection getConnection() throws SQLException {
            var tenant = TenantContext.require();
            Connection connection = pool.getConnection();
            try {
                // JDBC setSchema is tracked by Hikari; close rolls back before resetting it.
                // Never use raw SET search_path, which bypasses Hikari's dirty-state tracking.
                connection.setSchema(tenant.schemaName());
                return connection;
            } catch (SQLException exception) {
                pool.evictConnection(connection);
                connection.close();
                throw exception;
            }
        }
        @Override
        public Connection getConnection(String username, String password) throws SQLException {
            throw new SQLFeatureNotSupportedException("Alternate credentials are not supported");
        }
    }
}
