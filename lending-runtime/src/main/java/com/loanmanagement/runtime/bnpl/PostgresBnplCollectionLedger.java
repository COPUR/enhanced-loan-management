package com.loanmanagement.runtime.bnpl;

import com.loanmanagement.bnpl.domain.model.BnplFundingRail;
import com.loanmanagement.bnpl.domain.model.BnplInstalmentStatus;
import com.loanmanagement.bnpl.domain.port.BnplCollectionLedgerPort;
import com.loanmanagement.dashboard.domain.model.AuthenticatedCaller;
import com.loanmanagement.runtime.persistence.SqlConflictSupport;
import org.springframework.context.annotation.DependsOn;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Repository
@Primary
@DependsOn("lendRuntimeSchemaInitializer")
public class PostgresBnplCollectionLedger implements BnplCollectionLedgerPort {

    private final JdbcTemplate jdbcTemplate;

    public PostgresBnplCollectionLedger(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public boolean tryClaimForCollection(
            String purchaseId,
            int instalmentNumber,
            BnplFundingRail fundingRail,
            String fundingRef,
            long amountMinorUnits,
            Instant leaseExpiresAt,
            Instant now) {
        int updated = jdbcTemplate.update("""
                UPDATE lend_bnpl_collection_ledger
                SET status = 'IN_PROGRESS',
                    attempt_count = attempt_count + 1,
                    funding_rail = ?,
                    funding_ref = ?,
                    lease_expires_at = ?,
                    updated_at = ?
                WHERE purchase_id = ?
                  AND instalment_no = ?
                  AND (
                        status = 'RETRY_PENDING'
                     OR (status = 'IN_PROGRESS' AND lease_expires_at IS NOT NULL AND lease_expires_at <= ?)
                  )
                """,
                fundingRail.name(),
                fundingRef,
                Timestamp.from(leaseExpiresAt),
                Timestamp.from(now),
                purchaseId,
                instalmentNumber,
                Timestamp.from(now));
        if (updated > 0) {
            recordAttempt(purchaseId, instalmentNumber, fundingRail, fundingRef, "IN_PROGRESS", null, null, now);
            return true;
        }

        List<String> existing = jdbcTemplate.query(
                "SELECT status FROM lend_bnpl_collection_ledger WHERE purchase_id = ? AND instalment_no = ?",
                (rs, rowNum) -> rs.getString("status"),
                purchaseId,
                instalmentNumber);
        if (!existing.isEmpty()) {
            return false;
        }

        boolean pg = SqlConflictSupport.isPostgreSql(jdbcTemplate);
        String onConflict = pg ? " ON CONFLICT (purchase_id, instalment_no) DO NOTHING" : "";
        int inserted = jdbcTemplate.update("""
                INSERT INTO lend_bnpl_collection_ledger (
                    collection_id, purchase_id, instalment_no, tenant_id, status, attempt_count,
                    funding_rail, funding_ref, amount_minor, collection_ref, last_reason_code,
                    next_retry_at, lease_expires_at, updated_at
                ) VALUES (?, ?, ?, ?, 'IN_PROGRESS', 1, ?, ?, ?, NULL, NULL, NULL, ?, ?)
                """ + onConflict,
                "BNPL-COL-" + UUID.randomUUID().toString().substring(0, 12),
                purchaseId,
                instalmentNumber,
                AuthenticatedCaller.DEFAULT_TENANT,
                fundingRail.name(),
                fundingRef,
                amountMinorUnits,
                Timestamp.from(leaseExpiresAt),
                Timestamp.from(now));
        if (inserted > 0) {
            recordAttempt(purchaseId, instalmentNumber, fundingRail, fundingRef, "IN_PROGRESS", null, null, now);
            return true;
        }
        return false;
    }

    @Override
    public void markCollected(String purchaseId, int instalmentNumber, String collectionRef, Instant now) {
        jdbcTemplate.update("""
                UPDATE lend_bnpl_collection_ledger
                SET status = 'COLLECTED',
                    collection_ref = ?,
                    last_reason_code = NULL,
                    next_retry_at = NULL,
                    lease_expires_at = NULL,
                    updated_at = ?
                WHERE purchase_id = ? AND instalment_no = ? AND status = 'IN_PROGRESS'
                """,
                collectionRef,
                Timestamp.from(now),
                purchaseId,
                instalmentNumber);
        updateLatestAttempt(purchaseId, instalmentNumber, "COLLECTED", collectionRef, null, now);
    }

    @Override
    public void markFailed(
            String purchaseId,
            int instalmentNumber,
            String reasonCode,
            int retryAttempt,
            BnplInstalmentStatus nextStatus,
            Instant nextRetryAtUtc,
            Instant now) {
        String statusStr = nextStatus == BnplInstalmentStatus.FAILED ? "FAILED" : "RETRY_PENDING";
        jdbcTemplate.update("""
                UPDATE lend_bnpl_collection_ledger
                SET status = ?,
                    attempt_count = CASE WHEN attempt_count < ? THEN ? ELSE attempt_count END,
                    last_reason_code = ?,
                    next_retry_at = ?,
                    lease_expires_at = NULL,
                    updated_at = ?
                WHERE purchase_id = ? AND instalment_no = ?
                """,
                statusStr,
                retryAttempt,
                retryAttempt,
                reasonCode,
                nextRetryAtUtc != null ? Timestamp.from(nextRetryAtUtc) : null,
                Timestamp.from(now),
                purchaseId,
                instalmentNumber);
        updateLatestAttempt(purchaseId, instalmentNumber, statusStr, null, reasonCode, now);
    }

    @Override
    public void resetRetryBackoff(
            String purchaseId,
            int instalmentNumber,
            BnplFundingRail fundingRail,
            String fundingRef,
            Instant now) {
        jdbcTemplate.update("""
                UPDATE lend_bnpl_collection_ledger
                SET funding_rail = ?,
                    funding_ref = ?,
                    next_retry_at = ?,
                    updated_at = ?
                WHERE purchase_id = ? AND instalment_no = ? AND status = 'RETRY_PENDING'
                """,
                fundingRail.name(),
                fundingRef,
                Timestamp.from(now),
                Timestamp.from(now),
                purchaseId,
                instalmentNumber);
    }

    private void recordAttempt(
            String purchaseId,
            int instalmentNumber,
            BnplFundingRail fundingRail,
            String fundingRef,
            String status,
            String collectionRef,
            String reasonCode,
            Instant now) {
        Integer nextAttempt = jdbcTemplate.queryForObject("""
                SELECT COALESCE(MAX(attempt_no), 0) + 1
                FROM lend_bnpl_collection_attempts
                WHERE purchase_id = ? AND instalment_no = ?
                """,
                Integer.class,
                purchaseId,
                instalmentNumber);
        int attemptNo = nextAttempt != null ? nextAttempt : 1;
        boolean pg = SqlConflictSupport.isPostgreSql(jdbcTemplate);
        String onConflict = pg ? " ON CONFLICT (purchase_id, instalment_no, attempt_no) DO NOTHING" : "";
        jdbcTemplate.update("""
                INSERT INTO lend_bnpl_collection_attempts (
                    purchase_id, instalment_no, attempt_no, funding_rail, funding_ref,
                    status, collection_ref, reason_code, attempted_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """ + onConflict,
                purchaseId,
                instalmentNumber,
                attemptNo,
                fundingRail.name(),
                fundingRef,
                status,
                collectionRef,
                reasonCode,
                Timestamp.from(now));
    }

    private void updateLatestAttempt(
            String purchaseId,
            int instalmentNumber,
            String status,
            String collectionRef,
            String reasonCode,
            Instant now) {
        jdbcTemplate.update("""
                UPDATE lend_bnpl_collection_attempts
                SET status = ?, collection_ref = ?, reason_code = ?, attempted_at = ?
                WHERE purchase_id = ? AND instalment_no = ?
                  AND attempt_no = (
                      SELECT MAX(attempt_no) FROM lend_bnpl_collection_attempts
                      WHERE purchase_id = ? AND instalment_no = ?
                  )
                """,
                status,
                collectionRef,
                reasonCode,
                Timestamp.from(now),
                purchaseId,
                instalmentNumber,
                purchaseId,
                instalmentNumber);
    }
}
