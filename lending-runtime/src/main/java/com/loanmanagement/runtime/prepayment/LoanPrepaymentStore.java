package com.loanmanagement.runtime.prepayment;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface LoanPrepaymentStore {

    Optional<LoanScheduleRecord> findByTenantAndLoanId(UUID tenantId, String loanId);

    boolean existsForAnyTenant(String loanId);

    LoanScheduleRecord saveScheduleAndOutboxAtomically(
            LoanScheduleRecord updatedSchedule,
            long expectedVersion,
            PrepaymentOutboxEvent outboxEvent);

    List<PrepaymentOutboxEvent> outboxEventsForTenant(UUID tenantId);
}
