package com.loanmanagement.bnpl.infrastructure.adapter.persistence;

import com.loanmanagement.bnpl.application.exception.MandateViolationException;
import com.loanmanagement.bnpl.application.port.BnplMandatePort;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

@Component
public class InMemoryBnplMandatePolicy implements BnplMandatePort {

    private final long perTxCapMinorUnits;
    private final long dailyCapMinorUnits;
    private final Set<String> revokedMandates = ConcurrentHashMap.newKeySet();
    private final Map<String, AtomicLong> dailySpend = new ConcurrentHashMap<>();

    @Autowired
    public InMemoryBnplMandatePolicy() {
        this(10_000_000L, 50_000_000L);
    }

    public InMemoryBnplMandatePolicy(long perTxCapMinorUnits, long dailyCapMinorUnits) {
        this.perTxCapMinorUnits = perTxCapMinorUnits;
        this.dailyCapMinorUnits = dailyCapMinorUnits;
    }

    public void revoke(String mandateId) {
        if (mandateId != null && !mandateId.isBlank()) {
            revokedMandates.add(mandateId.trim());
        }
    }

    @Override
    public void verifyAllowed(String mandateId, String operation, long amountMinorUnits) {
        if (mandateId == null || mandateId.isBlank()) {
            return;
        }
        String normalized = mandateId.trim();
        if (revokedMandates.contains(normalized)) {
            throw new MandateViolationException("Agent mandate revoked: " + normalized);
        }
        if (amountMinorUnits > perTxCapMinorUnits) {
            throw new MandateViolationException("Amount exceeds per-tx mandate cap: " + normalized);
        }
        if ("CREATE_BNPL_PURCHASE".equals(operation) && amountMinorUnits > 0) {
            AtomicLong total = dailySpend.computeIfAbsent(normalized, k -> new AtomicLong(0L));
            long updated = total.addAndGet(amountMinorUnits);
            if (updated > dailyCapMinorUnits) {
                total.addAndGet(-amountMinorUnits);
                throw new MandateViolationException("Amount exceeds daily mandate cap: " + normalized);
            }
        }
    }
}
