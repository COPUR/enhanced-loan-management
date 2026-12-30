package com.loanmanagement.runtime.persistence;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class LendTenantRlsSessionContextTest {

    @Test
    void applyTenantInvokesParameterizedSetConfigAndRejectsNull() {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        UUID tenantId = UUID.randomUUID();
        when(jdbcTemplate.queryForObject(
                "SELECT set_config('app.current_tenant', ?, true)",
                String.class,
                tenantId.toString()))
                .thenReturn(tenantId.toString());

        LendTenantRlsSessionContext ctx = new LendTenantRlsSessionContext(jdbcTemplate);
        ctx.applyTenant(tenantId);

        verify(jdbcTemplate).queryForObject(
                "SELECT set_config('app.current_tenant', ?, true)",
                String.class,
                tenantId.toString());
        assertThatThrownBy(() -> ctx.applyTenant(null))
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    void recordComplianceAuditInsertsScopedAuditEvent() {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        UUID tenantId = UUID.randomUUID();
        LendTenantRlsSessionContext ctx = new LendTenantRlsSessionContext(jdbcTemplate);

        ctx.recordComplianceAudit(
                tenantId,
                "MEM-01",
                "borrower-42",
                "READ_METRICS",
                "/api/v1/lend/metrics",
                "ALLOWED");

        verify(jdbcTemplate).update(
                eq("INSERT INTO lend_compliance_audit_events (tenant_id, id, membership_id, actor_subject, action, resource_ref, outcome) VALUES (?, ?, ?, ?, ?, ?, ?)"),
                eq(tenantId),
                any(String.class),
                eq("MEM-01"),
                eq("borrower-42"),
                eq("READ_METRICS"),
                eq("/api/v1/lend/metrics"),
                eq("ALLOWED"));
    }
}
