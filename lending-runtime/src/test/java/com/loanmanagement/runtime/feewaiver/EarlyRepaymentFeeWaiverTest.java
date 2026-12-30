package com.loanmanagement.runtime.feewaiver;

import jakarta.persistence.OptimisticLockException;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class EarlyRepaymentFeeWaiverTest {

    @Test
    void calculatesEarlyRepaymentFeeAndWaivesHardshipFeeWithinTenantPolicyAtomically() {
        UUID tenantId = UUID.randomUUID();
        InMemoryFeeWaiverStore store = new InMemoryFeeWaiverStore();
        EarlyRepaymentFeeWaiverService service = new EarlyRepaymentFeeWaiverService(store);

        BigDecimal fee = service.calculateEarlyRepaymentFee(new BigDecimal("22500.00"), new BigDecimal("0.0200"));
        assertThat(fee).isEqualByComparingTo("450.00");

        FeeLedgerRecord seeded = store.seedFeeLedger(tenantId, "LN-140-1", fee, new BigDecimal("1000.00"));

        FeeWaiverResult result = service.applyHardshipWaiver(
                tenantId, "LN-140-1", fee, "HARDSHIP_MEDICAL", "ROLE_WAIVER_APPROVER",
                seeded.version(), "idem-140-1");

        assertThat(result.remainingFee()).isEqualByComparingTo("0.00");
        assertThat(result.waivedAmount()).isEqualByComparingTo("450.00");
        assertThat(result.newVersion()).isEqualTo(seeded.version() + 1);
        assertThat(result.outboxEventType()).isEqualTo("evt.ln.loan.fee-waived.v1");
        assertThat(store.outboxEventsForTenant(tenantId))
                .anySatisfy(evt -> {
                    assertThat(evt.eventType()).isEqualTo("evt.ln.loan.fee-waived.v1");
                    assertThat(evt.aggregateId()).isEqualTo("LN-140-1");
                    assertThat(evt.tenantId()).isEqualTo(tenantId);
                });
    }

    @Test
    void rejectsUnauthorizedRolePolicyLimitBreachStaleVersionAndCrossTenant() {
        UUID tenantA = UUID.randomUUID();
        UUID tenantB = UUID.randomUUID();
        InMemoryFeeWaiverStore store = new InMemoryFeeWaiverStore();
        EarlyRepaymentFeeWaiverService service = new EarlyRepaymentFeeWaiverService(store);

        store.seedFeeLedger(tenantA, "LN-140-2", new BigDecimal("1500.00"), new BigDecimal("1000.00"));

        assertThatThrownBy(() -> service.applyHardshipWaiver(
                tenantA, "LN-140-2", new BigDecimal("1200.00"), "HARDSHIP", "ROLE_WAIVER_APPROVER", 1L, "idem-limit"))
                .isInstanceOf(SecurityException.class);

        assertThatThrownBy(() -> service.applyHardshipWaiver(
                tenantA, "LN-140-2", new BigDecimal("500.00"), "HARDSHIP", "ROLE_VIEWER", 1L, "idem-role"))
                .isInstanceOf(SecurityException.class);

        assertThatThrownBy(() -> service.applyHardshipWaiver(
                tenantA, "LN-140-2", new BigDecimal("500.00"), "HARDSHIP", "ROLE_WAIVER_APPROVER", 99L, "idem-stale"))
                .isInstanceOf(OptimisticLockException.class);

        assertThatThrownBy(() -> service.applyHardshipWaiver(
                tenantB, "LN-140-2", new BigDecimal("500.00"), "HARDSHIP", "ROLE_WAIVER_APPROVER", 1L, "idem-tenant"))
                .isInstanceOf(SecurityException.class);

        assertThat(store.outboxEventsForTenant(tenantA)).isEmpty();
        assertThat(store.outboxEventsForTenant(tenantB)).isEmpty();
    }

    @Test
    void rlsMigrationEnforcesForceRlsAndCompositePrimaryKeys() throws Exception {
        Path root = Path.of("").toAbsolutePath().normalize();
        if (!Files.isDirectory(root.resolve("lending-runtime"))) {
            root = root.getParent();
        }
        Path migration = root.resolve(
                "lending-runtime/src/main/resources/db/migration/V3__lend_early_repayment_fee_waiver_rls.sql");
        assertThat(Files.isRegularFile(migration)).isTrue();
        String sql = Files.readString(migration, StandardCharsets.UTF_8);
        assertThat(sql)
                .contains("ENABLE ROW LEVEL SECURITY")
                .contains("FORCE ROW LEVEL SECURITY")
                .contains("NULLIF(current_setting('app.current_tenant', true), '')::uuid")
                .contains("PRIMARY KEY (tenant_id,");
    }
}
