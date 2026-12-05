package com.loanmanagement.runtime.persistence;

import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.sql.Connection;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public final class SqlConflictSupport {

    private static final Map<DataSource, Boolean> POSTGRES_CACHE = new ConcurrentHashMap<>();

    private SqlConflictSupport() {
    }

    public static boolean isPostgreSql(JdbcTemplate jdbcTemplate) {
        DataSource ds = jdbcTemplate.getDataSource();
        if (ds == null) {
            return false;
        }
        return POSTGRES_CACHE.computeIfAbsent(ds, source -> {
            try (Connection conn = source.getConnection()) {
                String name = conn.getMetaData().getDatabaseProductName();
                return name != null && name.toLowerCase(Locale.ROOT).contains("postgresql");
            } catch (Exception ex) {
                return false;
            }
        });
    }
}
