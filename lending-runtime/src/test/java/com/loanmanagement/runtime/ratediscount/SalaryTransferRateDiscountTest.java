package com.loanmanagement.runtime.ratediscount;

import jakarta.persistence.OptimisticLockException;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SalaryTransferRateDiscountTest {

    private static final UUID TENANT_A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID TENANT_B = UUID.fromString("22222222-2222-2222-2222-222222222222");

    @Test
    void appliesVerifiedSalaryTransferDiscountAndEmitsOutboxEventAtomically() {
        InMemorySalaryTransferRateDiscountStore store = new InMemorySalaryTransferRateDiscountStore();
        UUID loanId = UUID.randomUUID();
        store.seedLoan(new LoanRateLedgerRecord(
                TENANT_A,
                loanId,
                new BigDecimal("0.0750"),
                new BigDecimal("0.0350"),
                3,
                new BigDecimal("15000.00"),
                new BigDecimal("0.0075"),
                0L
        ));

        SalaryTransferRateDiscountService service = new SalaryTransferRateDiscountService(store);

        RateDiscountResult result = service.applySalaryTransferDiscount(
                TENANT_A,
                loanId,
                3,
                new BigDecimal("18500.00"),
                0L
        );

        assertThat(result.previousRate()).isEqualByComparingTo("0.0750");
        assertThat(result.appliedDiscount()).isEqualByComparingTo("0.0075");
        assertThat(result.newRate()).isEqualByComparingTo("0.0675");
        assertThat(result.newVersion()).isEqualTo(1L);
        assertThat(result.outboxEvent().eventType()).isEqualTo("evt.ln.loan.rate-discount-applied.v1");
        assertThat(result.outboxEvent().tenantId()).isEqualTo(TENANT_A);
        assertThat(result.outboxEvent().loanId()).isEqualTo(loanId);

        LoanRateLedgerRecord persisted = store.findLoan(TENANT_A, loanId).orElseThrow();
        assertThat(persisted.annualInterestRate()).isEqualByComparingTo("0.0675");
        assertThat(persisted.version()).isEqualTo(1L);

        List<RateDiscountOutboxEvent> outbox = store.findOutboxEvents(TENANT_A);
        assertThat(outbox).hasSize(1);
        assertThat(outbox.get(0).eventType()).isEqualTo("evt.ln.loan.rate-discount-applied.v1");
    }

    @Test
    void respectsFloorRateWhenDiscountWouldExceedMarginFloor() {
        InMemorySalaryTransferRateDiscountStore store = new InMemorySalaryTransferRateDiscountStore();
        UUID loanId = UUID.randomUUID();
        store.seedLoan(new LoanRateLedgerRecord(
                TENANT_A,
                loanId,
                new BigDecimal("0.0380"),
                new BigDecimal("0.0350"),
                3,
                new BigDecimal("15000.00"),
                new BigDecimal("0.0075"),
                0L
        ));

        SalaryTransferRateDiscountService service = new SalaryTransferRateDiscountService(store);

        RateDiscountResult result = service.applySalaryTransferDiscount(
                TENANT_A,
                loanId,
                4,
                new BigDecimal("22000.00"),
                0L
        );

        assertThat(result.newRate()).isEqualByComparingTo("0.0350");
        assertThat(result.appliedDiscount()).isEqualByComparingTo("0.0030");
    }

    @Test
    void rejectsInsufficientSalaryDepositFrequencyWithoutWritingOutbox() {
        InMemorySalaryTransferRateDiscountStore store = new InMemorySalaryTransferRateDiscountStore();
        UUID loanId = UUID.randomUUID();
        store.seedLoan(new LoanRateLedgerRecord(
                TENANT_A,
                loanId,
                new BigDecimal("0.0750"),
                new BigDecimal("0.0350"),
                3,
                new BigDecimal("15000.00"),
                new BigDecimal("0.0075"),
                0L
        ));

        SalaryTransferRateDiscountService service = new SalaryTransferRateDiscountService(store);

        assertThatThrownBy(() -> service.applySalaryTransferDiscount(
                TENANT_A,
                loanId,
                2,
                new BigDecimal("18500.00"),
                0L
        ))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("frequency");

        assertThat(store.findOutboxEvents(TENANT_A)).isEmpty();
        assertThat(store.findLoan(TENANT_A, loanId).orElseThrow().annualInterestRate())
                .isEqualByComparingTo("0.0750");
    }

    @Test
    void rejectsSalaryBelowMinimumThresholdWithoutWritingOutbox() {
        InMemorySalaryTransferRateDiscountStore store = new InMemorySalaryTransferRateDiscountStore();
        UUID loanId = UUID.randomUUID();
        store.seedLoan(new LoanRateLedgerRecord(
                TENANT_A,
                loanId,
                new BigDecimal("0.0750"),
                new BigDecimal("0.0350"),
                3,
                new BigDecimal("15000.00"),
                new BigDecimal("0.0075"),
                0L
        ));

        SalaryTransferRateDiscountService service = new SalaryTransferRateDiscountService(store);

        assertThatThrownBy(() -> service.applySalaryTransferDiscount(
                TENANT_A,
                loanId,
                4,
                new BigDecimal("12000.00"),
                0L
        ))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("threshold");

        assertThat(store.findOutboxEvents(TENANT_A)).isEmpty();
    }

    @Test
    void rejectsStaleVersionWithOptimisticLockException() {
        InMemorySalaryTransferRateDiscountStore store = new InMemorySalaryTransferRateDiscountStore();
        UUID loanId = UUID.randomUUID();
        store.seedLoan(new LoanRateLedgerRecord(
                TENANT_A,
                loanId,
                new BigDecimal("0.0750"),
                new BigDecimal("0.0350"),
                3,
                new BigDecimal("15000.00"),
                new BigDecimal("0.0075"),
                0L
        ));

        SalaryTransferRateDiscountService service = new SalaryTransferRateDiscountService(store);

        assertThatThrownBy(() -> service.applySalaryTransferDiscount(
                TENANT_A,
                loanId,
                3,
                new BigDecimal("18500.00"),
                99L
        ))
                .isInstanceOf(OptimisticLockException.class);

        assertThat(store.findOutboxEvents(TENANT_A)).isEmpty();
    }

    @Test
    void blocksCrossTenantRateDiscountAccess() {
        InMemorySalaryTransferRateDiscountStore store = new InMemorySalaryTransferRateDiscountStore();
        UUID loanId = UUID.randomUUID();
        store.seedLoan(new LoanRateLedgerRecord(
                TENANT_A,
                loanId,
                new BigDecimal("0.0750"),
                new BigDecimal("0.0350"),
                3,
                new BigDecimal("15000.00"),
                new BigDecimal("0.0075"),
                0L
        ));

        SalaryTransferRateDiscountService service = new SalaryTransferRateDiscountService(store);

        assertThatThrownBy(() -> service.applySalaryTransferDiscount(
                TENANT_B,
                loanId,
                3,
                new BigDecimal("18500.00"),
                0L
        ))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("tenant");

        assertThat(store.findOutboxEvents(TENANT_A)).isEmpty();
        assertThat(store.findOutboxEvents(TENANT_B)).isEmpty();
    }

    @Test
    void flywayMigrationEnforcesPostgreSqlRlsWithCompositeTenantKeys() throws IOException {
        Path migration = Path.of("lending-runtime/src/main/resources/db/migration/V4__lend_salary_transfer_rate_discount_rls.sql");
        if (!Files.exists(migration)) {
            migration = Path.of("src/main/resources/db/migration/V4__lend_salary_transfer_rate_discount_rls.sql");
        }
        assertThat(migration).exists();
        String sql = Files.readString(migration);
        assertThat(sql).contains("PRIMARY KEY (tenant_id, id)");
        assertThat(sql).contains("ENABLE ROW LEVEL SECURITY");
        assertThat(sql).contains("FORCE ROW LEVEL SECURITY");
        assertThat(sql).contains("NULLIF(current_setting('app.current_tenant', true), '')::uuid");
        assertThat(sql).contains("evt.ln.loan.rate-discount-applied.v1");
    }
}
