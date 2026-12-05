package com.loanmanagement.marketplace.infrastructure.adapter.wallet;

import com.loanmanagement.marketplace.domain.port.FamilyWalletCreditPort;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

@Component
public class SimulatedFamilyWalletCreditAdapter implements FamilyWalletCreditPort {

    private final Set<String> closedWallets = ConcurrentHashMap.newKeySet();
    private final Map<String, AtomicLong> creditedBalances = new ConcurrentHashMap<>();

    public void markWalletClosed(String walletId) {
        if (walletId != null && !walletId.isBlank()) {
            closedWallets.add(walletId.trim());
        }
    }

    @Override
    public void creditDisbursedLoan(String walletId, String disbursementId, long amountMinorUnits, String currency) {
        if (closedWallets.contains(walletId)) {
            throw new WalletCreditException(
                    "WALLET_CLOSED_OR_FROZEN",
                    "Family wallet cannot be credited because it is closed or frozen: " + walletId);
        }
        creditedBalances.computeIfAbsent(walletId, k -> new AtomicLong(0L)).addAndGet(amountMinorUnits);
    }
}
