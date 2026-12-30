package com.loanmanagement.runtime.repayment.recovery;

import com.loanmanagement.runtime.repayment.audit.RepaymentAuditRequest;

/**
 * Outbound port representing the downstream clearing/servicing synchronization participant.
 * Always invoked outside local database transaction boundaries per BIAN single-domain rules.
 */
@FunctionalInterface
public interface RepaymentDownstreamGateway {

    String notifyAndSyncRepayment(RepaymentAuditRequest request, int attemptNumber);
}
