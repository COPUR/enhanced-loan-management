package com.loanmanagement.runtime.prepayment;

import jakarta.persistence.OptimisticLockException;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PartialPrepaymentReamortizationTest {

    @Test
    void partialPrepaymentReducesPrincipalReamortizesScheduleAndEmitsOutboxAtomically() {
        UUID tenantId = UUID.randomUUID();
        InMemoryLoanPrepaymentStore store = new InMemoryLoanPrepaymentStore();
        PartialPrepaymentService service = new PartialPrepaymentService(store);

        LoanScheduleRecord initial = store.seedLoan(
                tenantId, "LN-139-1", new BigDecimal("10000.00"), new BigDecimal("0.1200"), 12, LocalDate.of(2027, 1, 15));

        PrepaymentResult result = service.applyPartialPrepayment(
                tenantId, "LN-139-1", new BigDecimal("2500.00"), initial.version(), "idem-139-1");

        assertThat(result.remainingPrincipal()).isEqualByComparingTo("7500.00");
        assertThat(result.newVersion()).isEqualTo(initial.version() + 1);
        assertThat(result.schedule()).hasSize(12);
        BigDecimal sumPrincipal = result.schedule().stream()
                .map(ReamortizedInstalment::principalAmount)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        assertThat(sumPrincipal).isEqualByComparingTo("7500.00");
        assertThat(result.outboxEventType()).isEqualTo("evt.ln.loan.schedule-reamortized.v1");
        assertThat(store.outboxEventsForTenant(tenantId))
                .anySatisfy(evt -> {
                    assertThat(evt.eventType()).isEqualTo("evt.ln.loan.schedule-reamortized.v1");
                    assertThat(evt.aggregateId()).isEqualTo("LN-139-1");
                    assertThat(evt.tenantId()).isEqualTo(tenantId);
                });
    }

    @Test
    void rejectsStaleVersionCrossTenantAndInvalidPrepaymentAmounts() {
        UUID tenantA = UUID.randomUUID();
        UUID tenantB = UUID.randomUUID();
        InMemoryLoanPrepaymentStore store = new InMemoryLoanPrepaymentStore();
        PartialPrepaymentService service = new PartialPrepaymentService(store);

        store.seedLoan(tenantA, "LN-139-2", new BigDecimal("10000.00"), new BigDecimal("0.1200"), 6, LocalDate.of(2027, 1, 15));

        assertThatThrownBy(() -> service.applyPartialPrepayment(
                tenantA, "LN-139-2", new BigDecimal("1000.00"), 99L, "idem-stale"))
                .isInstanceOf(OptimisticLockException.class);

        assertThatThrownBy(() -> service.applyPartialPrepayment(
                tenantB, "LN-139-2", new BigDecimal("1000.00"), 1L, "idem-cross-tenant"))
                .isInstanceOf(SecurityException.class);

        assertThatThrownBy(() -> service.applyPartialPrepayment(
                tenantA, "LN-139-2", BigDecimal.ZERO, 1L, "idem-zero"))
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> service.applyPartialPrepayment(
                tenantA, "LN-139-2", new BigDecimal("10000.00"), 1L, "idem-full"))
                .isInstanceOf(IllegalArgumentException.class);

        assertThat(store.outboxEventsForTenant(tenantA)).isEmpty();
        assertThat(store.outboxEventsForTenant(tenantB)).isEmpty();
    }

    @Test
    void rlsMigrationEnforcesForceRlsCompositePrimaryKeysAndSetConfig() throws Exception {
        Path root = Path.of("").toAbsolutePath().normalize();
        if (!Files.isDirectory(root.resolve("lending-runtime"))) {
            root = root.getParent();
        }
        Path migration = root.resolve(
                "lending-runtime/src/main/resources/db/migration/V2__lend_partial_prepayment_rls_and_outbox.sql");
        assertThat(Files.isRegularFile(migration)).isTrue();
        String sql = Files.readString(migration, StandardCharsets.UTF_8);
        assertThat(sql)
                .contains("ENABLE ROW LEVEL SECURITY")
                .contains("FORCE ROW LEVEL SECURITY")
                .contains("NULLIF(current_setting('app.current_tenant', true), '')::uuid")
                .contains("PRIMARY KEY (tenant_id,");
    }
}
