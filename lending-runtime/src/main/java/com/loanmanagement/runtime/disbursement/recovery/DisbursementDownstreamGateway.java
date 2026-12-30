package com.loanmanagement.runtime.disbursement.recovery;

import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditRequest;

/**
 * Outbound port for synchronizing loan disbursement settlement outside local database transactions.
 */
@FunctionalInterface
public interface DisbursementDownstreamGateway {

    String notifyAndSyncDisbursement(DisbursementAuditRequest request, int attemptNumber);
}
