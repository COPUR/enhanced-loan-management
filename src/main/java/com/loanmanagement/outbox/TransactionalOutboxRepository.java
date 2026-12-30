package com.loanmanagement.outbox;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

/**
 * RULE-BIAN-01 JPA repository for transactional outbox polling with FOR UPDATE SKIP LOCKED.
 */
public interface TransactionalOutboxRepository extends JpaRepository<TransactionalOutboxMessage, String> {

    @Query(
            value = "SELECT * FROM transactional_outbox WHERE status = 'PENDING' ORDER BY created_at ASC LIMIT :batchSize FOR UPDATE SKIP LOCKED",
            nativeQuery = true)
    List<TransactionalOutboxMessage> lockNextPendingBatch(@Param("batchSize") int batchSize);
}
