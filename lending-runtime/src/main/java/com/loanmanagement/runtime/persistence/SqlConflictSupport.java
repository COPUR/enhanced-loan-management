package com.loanmanagement.runtime.persistence;

import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.sql.Connection;
import java.util.Locale;

public final class SqlConflictSupport {

    private SqlConflictSupport() {
    }

    public static boolean isPostgreSql(JdbcTemplate jdbcTemplate) {
        DataSource ds = jdbcTemplate.getDataSource();
        if (ds == null) {
            return false;
        }
        try (Connection conn = ds.getConnection()) {
            String name = conn.getMetaData().getDatabaseProductName();
            return name != null && name.toLowerCase(Locale.ROOT).contains("postgresql");
        } catch (Exception ex) {
            return false;
        }
    }
}
