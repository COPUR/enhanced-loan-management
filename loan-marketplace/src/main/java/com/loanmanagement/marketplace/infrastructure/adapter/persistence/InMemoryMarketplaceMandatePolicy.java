package com.loanmanagement.marketplace.infrastructure.adapter.persistence;

import com.loanmanagement.marketplace.application.exception.MandateViolationException;
import com.loanmanagement.marketplace.application.port.MarketplaceMandatePort;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

@Component
public class InMemoryMarketplaceMandatePolicy implements MarketplaceMandatePort {

    private final long perTxCapMinorUnits;
    private final long dailyCapMinorUnits;
    private final Set<String> revokedMandates = ConcurrentHashMap.newKeySet();
    private final Map<String, AtomicLong> dailySpend = new ConcurrentHashMap<>();

    @Autowired
    public InMemoryMarketplaceMandatePolicy() {
        this(50_000_000L, 100_000_000L);
    }

    public InMemoryMarketplaceMandatePolicy(long perTxCapMinorUnits, long dailyCapMinorUnits) {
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
            throw new MandateViolationException("Amount exceeds per-transaction mandate cap: " + normalized);
        }
        if ("ACCEPT_AND_DISBURSE".equals(operation) && amountMinorUnits > 0) {
            AtomicLong total = dailySpend.computeIfAbsent(normalized, k -> new AtomicLong(0L));
            long updated = total.addAndGet(amountMinorUnits);
            if (updated > dailyCapMinorUnits) {
                total.addAndGet(-amountMinorUnits);
                throw new MandateViolationException("Amount exceeds daily mandate cap: " + normalized);
            }
        }
    }

    @Override
    public void releaseSpend(String mandateId, String operation, long amountMinorUnits) {
        if (mandateId == null || mandateId.isBlank()
                || !"ACCEPT_AND_DISBURSE".equals(operation)
                || amountMinorUnits <= 0) {
            return;
        }
        String normalized = mandateId.trim();
        dailySpend.computeIfPresent(normalized, (key, total) -> {
            total.updateAndGet(current -> Math.max(0L, current - amountMinorUnits));
            return total;
        });
    }

    public long currentDailySpend(String mandateId) {
        if (mandateId == null || mandateId.isBlank()) {
            return 0L;
        }
        AtomicLong total = dailySpend.get(mandateId.trim());
        return total == null ? 0L : total.get();
    }
}
