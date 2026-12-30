package com.loanmanagement.outbox;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * RULE-BIAN-01 transactional outbox relay using SELECT ... FOR UPDATE SKIP LOCKED
 * for non-blocking disjoint concurrent batch claims.
 */
public class TransactionalOutboxRelay {

    private static final String CLAIM_SQL =
            "SELECT id, aggregate_type, aggregate_id, event_type, payload "
                    + "FROM transactional_outbox "
                    + "WHERE status = 'PENDING' "
                    + "ORDER BY created_at ASC "
                    + "LIMIT ? "
                    + "FOR UPDATE SKIP LOCKED";

    private static final String MARK_CLAIMED_SQL =
            "UPDATE transactional_outbox SET status = 'CLAIMED', claimed_by = ? WHERE id = ?";

    private final DataSource dataSource;

    public TransactionalOutboxRelay(DataSource dataSource) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource must not be null");
    }

    public List<String> claimNextBatch(String workerId, int batchSize) {
        if (workerId == null || workerId.isBlank()) {
            throw new IllegalArgumentException("workerId must not be blank");
        }
        if (batchSize <= 0) {
            return List.of();
        }
        List<String> claimedIds = new ArrayList<>();
        try (Connection conn = dataSource.getConnection()) {
            boolean prevAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try (PreparedStatement select = conn.prepareStatement(CLAIM_SQL);
                 PreparedStatement update = conn.prepareStatement(MARK_CLAIMED_SQL)) {
                select.setInt(1, batchSize);
                try (ResultSet rs = select.executeQuery()) {
                    while (rs.next()) {
                        String id = rs.getString("id");
                        claimedIds.add(id);
                        update.setString(1, workerId);
                        update.setString(2, id);
                        update.addBatch();
                    }
                }
                if (!claimedIds.isEmpty()) {
                    update.executeBatch();
                }
                conn.commit();
            } catch (SQLException ex) {
                conn.rollback();
                throw ex;
            } finally {
                conn.setAutoCommit(prevAutoCommit);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to claim outbox batch for worker " + workerId, ex);
        }
        return List.copyOf(claimedIds);
    }
}
