package com.loanmanagement.outbox;

import jakarta.persistence.OptimisticLockException;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.Objects;

/**
 * RULE-DB-12 optimistic locking helper for mutable aggregate persistence over JDBC DataSource.
 */
public class OptimisticLockAggregateStore {

    private final DataSource dataSource;

    public OptimisticLockAggregateStore(DataSource dataSource) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource must not be null");
    }

    public long saveWithOptimisticLock(String tableName, String id, long expectedVersion, String payload) {
        if (!tableName.matches("[a-zA-Z0-9_]+")) {
            throw new IllegalArgumentException("Invalid table name: " + tableName);
        }
        String sql = "UPDATE " + tableName
                + " SET payload = ?, version = version + 1 WHERE id = ? AND version = ?";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, payload);
            ps.setString(2, id);
            ps.setLong(3, expectedVersion);
            int updated = ps.executeUpdate();
            if (updated == 0) {
                throw new OptimisticLockException(
                        "Stale version " + expectedVersion + " for aggregate " + tableName + ":" + id);
            }
            return expectedVersion + 1;
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed optimistic lock update for " + tableName + ":" + id, ex);
        }
    }
}
