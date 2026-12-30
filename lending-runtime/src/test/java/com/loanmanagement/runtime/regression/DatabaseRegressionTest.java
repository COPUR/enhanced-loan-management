package com.loanmanagement.runtime.regression;

import com.loanmanagement.bnpl.application.command.AssignBnplLimitCommand;
import com.loanmanagement.bnpl.application.command.CreateBnplPurchaseCommand;
import com.loanmanagement.bnpl.application.command.RunDueCollectionsCommand;
import com.loanmanagement.bnpl.application.command.UpdateBnplFundingSourceCommand;
import com.loanmanagement.bnpl.application.service.MerchantBnplService;
import com.loanmanagement.bnpl.application.view.BnplLimitView;
import com.loanmanagement.bnpl.application.view.BnplPurchaseView;
import com.loanmanagement.bnpl.application.view.CollectionSweepView;
import com.loanmanagement.bnpl.domain.model.BnplFundingRail;
import com.loanmanagement.bnpl.infrastructure.adapter.funding.SimulatedInFamilyFundingAdapter;
import com.loanmanagement.runtime.LendingRuntimeApplication;
import com.loanmanagement.runtime.persistence.PostgresOutboxRelay;
import com.loanmanagement.runtime.wallet.LendWalletLoanService;
import jakarta.persistence.OptimisticLockException;
import com.loanmanagement.runtime.wallet.LendWalletLoanService.AmountRequest;
import com.loanmanagement.runtime.wallet.LendWalletLoanService.CreateDisclosureRequest;
import com.loanmanagement.runtime.wallet.LendWalletLoanService.DisburseLoanRequest;
import com.loanmanagement.runtime.wallet.LendWalletLoanService.LoanDetailView;
import com.loanmanagement.runtime.wallet.LendWalletLoanService.LoanPaymentRequest;
import com.loanmanagement.runtime.wallet.LendWalletLoanService.OpenWalletRequest;
import com.loanmanagement.runtime.wallet.LendWalletLoanService.OrderPaymentRequest;
import com.loanmanagement.runtime.wallet.LendWalletLoanService.WalletDomainException;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallbackWithoutResult;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * PostgreSQL Database Regression Suite restored from {@code archive/backup-code} (ELMS-42)
 * against real Testcontainers PostgreSQL 17. Validates schema initialization, ACID transaction
 * rollback, referential integrity across wallets/loans/BNPL ledgers, and pessimistic row locking.
 */
@SpringBootTest(classes = LendingRuntimeApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class DatabaseRegressionTest {

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) throws Exception {
        LendRegressionContainers.registerProperties(registry);
    }

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private TransactionTemplate transactionTemplate;

    @Autowired
    private LendWalletLoanService walletLoanService;

    @Autowired
    private MerchantBnplService merchantBnplService;

    @Autowired
    private SimulatedInFamilyFundingAdapter fundingAdapter;

    @Autowired
    private PostgresOutboxRelay postgresOutboxRelay;

    @Test
    @Order(1)
    void databaseConnectivityAndAllLendTablesExistInPostgres() {
        String version = jdbcTemplate.queryForObject("SELECT version()", String.class);
        assertNotNull(version);
        assertTrue(version.contains("PostgreSQL"), "Expected real PostgreSQL database, got " + version);

        List<String> expectedTables = List.of(
                "lend_customers",
                "lend_wallets",
                "lend_wallet_orders",
                "lend_idempotency",
                "lend_disclosures",
                "lend_loans",
                "lend_hitl_approvals",
                "lend_dashboard_idempotency",
                "lend_outbox_events",
                "lend_loan_instalments",
                "lend_bnpl_limits",
                "lend_bnpl_purchases",
                "lend_bnpl_instalments",
                "lend_marketplace_sessions",
                "lend_marketplace_offers",
                "lend_marketplace_disbursements",
                "lend_loan_payments",
                "lend_bnpl_collection_ledger",
                "lend_bnpl_collection_attempts"
        );
        for (String table : expectedTables) {
            Integer count = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = 'public' AND table_name = ?",
                    Integer.class,
                    table);
            assertEquals(1, count, "Missing required PostgreSQL table: " + table);
        }
    }

    @Test
    @Order(2)
    void postgresTransactionRollbackAndLoanServicingIntegrity() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String customer = "cust-dbreg-" + suffix;
        String walletId = "WL-DBREG-" + suffix;
        String offerRef = "OFR-DBREG-" + suffix;
        String loanId = "LN-DBREG-" + suffix;

        walletLoanService.setCustomerKyc(customer, true);
        transactionTemplate.executeWithoutResult(status -> {
            walletLoanService.openWallet(
                    new OpenWalletRequest(walletId, customer, "TRY"),
                    "idem-dbreg-rb-" + suffix,
                    LendRegressionContainers.TRACEPARENT,
                    "tenant-default");
            status.setRollbackOnly();
        });
        Integer afterRollback = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM lend_wallets WHERE wallet_id = ?", Integer.class, walletId);
        assertEquals(0, afterRollback, "Rolled-back wallet creation must not persist in PostgreSQL");

        walletLoanService.openWallet(
                new OpenWalletRequest(walletId, customer, "TRY"),
                "idem-dbreg-open-" + suffix,
                LendRegressionContainers.TRACEPARENT,
                "tenant-default");
        walletLoanService.createDisclosure(
                new CreateDisclosureRequest(offerRef, customer, "TRY", 100_000L, 6, 300),
                "idem-dbreg-disc-" + suffix,
                LendRegressionContainers.TRACEPARENT,
                "tenant-default");
        var disbursed = walletLoanService.disburseLoan(
                new DisburseLoanRequest(loanId, offerRef, customer, walletId, "TRY", 100_000L, 6, 300),
                "idem-dbreg-disb-" + suffix,
                LendRegressionContainers.TRACEPARENT,
                "tenant-default");
        assertEquals(100_000L, disbursed.walletBalanceMinor());

        LoanDetailView detailBefore = walletLoanService.getLoanDetail(loanId, "tenant-default");
        assertTrue(detailBefore.payoffAmountMinor() > 0L);

        WalletDomainException overpayment = assertThrows(WalletDomainException.class, () ->
                walletLoanService.payLoan(
                        loanId,
                        new LoanPaymentRequest(detailBefore.payoffAmountMinor() + 10_000L, "TRY", false),
                        "idem-dbreg-over-" + suffix,
                        LendRegressionContainers.TRACEPARENT,
                        "tenant-default"));
        assertEquals(422, overpayment.getStatus());

        LoanDetailView paid = walletLoanService.payLoan(
                loanId,
                new LoanPaymentRequest(detailBefore.payoffAmountMinor(), "TRY", true),
                "idem-dbreg-payoff-" + suffix,
                LendRegressionContainers.TRACEPARENT,
                "tenant-default");
        assertEquals("FULLY_PAID", paid.status());
        assertEquals(0L, paid.outstandingMinor());
    }

    @Test
    @Order(3)
    void postgresBnplCollectionLedgerAndReferentialIntegrity() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String customer = "cust-bnpldb-" + suffix;
        String badCard = "card-decline-dbreg-" + suffix;
        String goodCard = "card-ok-dbreg-" + suffix;
        LocalDate dueDate = LocalDate.of(2027, 2, 15);
        fundingAdapter.markFundingRefDeclined(badCard);

        BnplLimitView limit = merchantBnplService.assignLimit(
                new AssignBnplLimitCommand(customer, "MRC-DBREG", 500_000L, "TRY", 12, true),
                "idem-dbreg-lim-" + suffix,
                LendRegressionContainers.TRACEPARENT,
                "mandate-" + suffix);
        BnplPurchaseView purchase = merchantBnplService.createPurchase(
                new CreateBnplPurchaseCommand(
                        limit.limitId(),
                        "ORD-DBREG-" + suffix,
                        120_000L,
                        "TRY",
                        3,
                        BnplFundingRail.SAVED_CARD,
                        badCard,
                        dueDate.minusMonths(1)),
                "idem-dbreg-pur-" + suffix,
                LendRegressionContainers.TRACEPARENT,
                "mandate-" + suffix);
        assertEquals(380_000L, merchantBnplService.getLimit(limit.limitId()).availableMinorUnits());

        CollectionSweepView failedSweep = merchantBnplService.collectDueInstalments(
                new RunDueCollectionsCommand(dueDate),
                "idem-dbreg-sweep1-" + suffix,
                LendRegressionContainers.TRACEPARENT,
                "mandate-" + suffix);
        assertTrue(failedSweep.failedCount() >= 1);
        assertEquals(380_000L, merchantBnplService.getLimit(limit.limitId()).availableMinorUnits());

        merchantBnplService.updateFundingSource(
                purchase.purchaseId(),
                new UpdateBnplFundingSourceCommand(BnplFundingRail.SAVED_CARD, goodCard),
                "idem-dbreg-card-" + suffix,
                LendRegressionContainers.TRACEPARENT,
                "mandate-" + suffix);
        CollectionSweepView retrySweep = merchantBnplService.retryDunning(
                purchase.purchaseId(),
                "idem-dbreg-retry-" + suffix,
                LendRegressionContainers.TRACEPARENT,
                "mandate-" + suffix);
        assertEquals(1, retrySweep.collectedCount());
        assertEquals(420_000L, merchantBnplService.getLimit(limit.limitId()).availableMinorUnits());

        Integer ledgerRows = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM lend_bnpl_collection_ledger WHERE purchase_id = ? AND status = 'COLLECTED'",
                Integer.class,
                purchase.purchaseId());
        assertEquals(1, ledgerRows);

        Integer orphanedInstalments = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM lend_loan_instalments i
                LEFT JOIN lend_loans l ON i.loan_id = l.loan_id
                WHERE l.loan_id IS NULL
                """, Integer.class);
        assertEquals(0, orphanedInstalments);

        Integer orphanedBnplInstalments = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM lend_bnpl_instalments i
                LEFT JOIN lend_bnpl_purchases p ON i.purchase_id = p.purchase_id
                WHERE p.purchase_id IS NULL
                """, Integer.class);
        assertEquals(0, orphanedBnplInstalments);
    }

    @Test
    @Order(4)
    void postgresWalletForUpdateSerializesConcurrentCheckouts() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String customer = "cust-conc-" + suffix;
        String walletId = "WL-CONC-" + suffix;

        walletLoanService.setCustomerKyc(customer, true);
        walletLoanService.openWallet(
                new OpenWalletRequest(walletId, customer, "TRY"),
                "idem-conc-open-" + suffix,
                LendRegressionContainers.TRACEPARENT,
                "tenant-default");
        walletLoanService.topUpWallet(
                walletId,
                new AmountRequest(50_000L, "TRY", "CARD"),
                "idem-conc-topup-" + suffix,
                LendRegressionContainers.TRACEPARENT,
                "tenant-default");

        AtomicInteger succeeded = new AtomicInteger();
        AtomicInteger refused = new AtomicInteger();
        List<CompletableFuture<Void>> futures = new ArrayList<>();
        long startMs = System.currentTimeMillis();
        for (int i = 0; i < 8; i++) {
            final int idx = i;
            futures.add(CompletableFuture.runAsync(() -> {
                try {
                    walletLoanService.checkoutPayment(
                            walletId,
                            new OrderPaymentRequest("ORD-CONC-" + suffix + "-" + idx, 10_000L, "TRY"),
                            "idem-conc-pay-" + idx + "-" + suffix,
                            LendRegressionContainers.TRACEPARENT,
                            "tenant-default");
                    succeeded.incrementAndGet();
                } catch (WalletDomainException ex) {
                    assertEquals(422, ex.getStatus());
                    refused.incrementAndGet();
                }
            }));
        }
        CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).join();
        long elapsedMs = System.currentTimeMillis() - startMs;

        assertEquals(5, succeeded.get(), "Exactly 5 of 8 concurrent 100.00 TRY debits should fit in 500.00 TRY");
        assertEquals(3, refused.get(), "Remaining 3 concurrent debits must be refused with 422");
        assertEquals(0L, walletLoanService.getWallet(walletId).balanceMinor());
        assertTrue(elapsedMs < 5000L, "Concurrent Postgres checkout regression exceeded SLA: " + elapsedMs + "ms");
    }

    @Test
    @Order(5)
    void postgresOptimisticLockRejectsStaleVersionAndOutboxSkipLockedClaimsDisjointBatches() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String customer = "cust-opt-" + suffix;
        String walletId = "WL-OPT-" + suffix;

        walletLoanService.setCustomerKyc(customer, true);
        walletLoanService.openWallet(
                new OpenWalletRequest(walletId, customer, "TRY"),
                "idem-opt-open-" + suffix,
                LendRegressionContainers.TRACEPARENT,
                "tenant-default");

        // RULE-DB-12: optimistic lock advances version 0 -> 1 and rejects stale version 0
        long v1 = postgresOutboxRelay.saveWalletBalanceWithOptimisticLock(walletId, 0L, 25_000L);
        assertEquals(1L, v1);
        assertThrows(OptimisticLockException.class, () ->
                postgresOutboxRelay.saveWalletBalanceWithOptimisticLock(walletId, 0L, 99_999L));
        assertEquals(25_000L, walletLoanService.getWallet(walletId).balanceMinor());

        // RULE-BIAN-01: FOR UPDATE SKIP LOCKED yields non-blocking disjoint batches across concurrent workers
        jdbcTemplate.update("UPDATE lend_outbox_events SET claimed_by = 'pre-existing' WHERE published_at IS NULL AND claimed_by IS NULL");
        List<String> seededIds = new ArrayList<>();
        Instant base = Instant.now();
        for (int i = 0; i < 6; i++) {
            String eventId = "evt-skip-" + suffix + "-" + i;
            seededIds.add(eventId);
            jdbcTemplate.update("""
                    INSERT INTO lend_outbox_events (
                        event_id, tenant_id, event_type, source, occurred_at, traceparent,
                        aggregate_id, payload_json, dead_lettered
                    ) VALUES (?, 'tenant-default', 'evt.ln.loan.disbursed.v1', 'urn:lend:test', ?, ?, ?, '{}', FALSE)
                    """,
                    eventId,
                    Timestamp.from(base.plusMillis(i)),
                    LendRegressionContainers.TRACEPARENT,
                    walletId);
        }

        CountDownLatch workerALocked = new CountDownLatch(1);
        CountDownLatch releaseWorkerA = new CountDownLatch(1);

        CompletableFuture<List<String>> workerA = CompletableFuture.supplyAsync(() ->
                transactionTemplate.execute(status -> {
                    List<String> batch = postgresOutboxRelay.claimNextBatch("worker-A-" + suffix, 3);
                    workerALocked.countDown();
                    try {
                        assertTrue(releaseWorkerA.await(5, TimeUnit.SECONDS));
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(ex);
                    }
                    return batch;
                }));

        assertTrue(workerALocked.await(5, TimeUnit.SECONDS), "Worker A must hold SKIP LOCKED rows");
        List<String> batchB = postgresOutboxRelay.claimNextBatch("worker-B-" + suffix, 3);
        releaseWorkerA.countDown();
        List<String> batchA = workerA.get(5, TimeUnit.SECONDS);

        assertEquals(3, batchA.size());
        assertEquals(3, batchB.size());
        Set<String> intersection = new HashSet<>(batchA);
        intersection.retainAll(batchB);
        assertTrue(intersection.isEmpty(), "FOR UPDATE SKIP LOCKED batches must be disjoint, overlap=" + intersection);
        Set<String> union = new HashSet<>(batchA);
        union.addAll(batchB);
        assertEquals(new HashSet<>(seededIds), union);
    }
}
