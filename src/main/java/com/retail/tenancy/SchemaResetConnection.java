package com.retail.tenancy;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;

/** Use only a pool with an explicit neutral schema; Hikari resets JDBC schema on close. */
public final class SchemaResetConnection {
    private SchemaResetConnection() {}
    public static Connection get(DataSource dataSource, String schemaName) throws SQLException {
        if (schemaName == null || !schemaName.matches("^s[0-9]+$")) {
            throw new IllegalArgumentException("Invalid tenant schema");
        }
        Connection connection = dataSource.getConnection();
        try {
            connection.setSchema(schemaName);
            return connection;
        } catch (SQLException exception) {
            connection.close();
            throw exception;
        }
    }
}
