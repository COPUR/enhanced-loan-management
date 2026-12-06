package com.loanmanagement.runtime.marketplace;

import com.loanmanagement.dashboard.domain.model.WalletStatus;
import com.loanmanagement.marketplace.domain.port.FamilyWalletCreditPort;
import org.springframework.context.annotation.DependsOn;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;

@Component("runtimeMarketplaceWalletCreditAdapter")
@Primary
@DependsOn("lendRuntimeSchemaInitializer")
public class PostgresFamilyWalletCreditAdapter implements FamilyWalletCreditPort {

    private record WalletState(String walletId, String currency, long balanceMinor, String status) {
    }

    private final JdbcTemplate jdbcTemplate;

    public PostgresFamilyWalletCreditAdapter(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    @Transactional(noRollbackFor = WalletCreditException.class)
    public void creditDisbursedLoan(String walletId, String disbursementId, long amountMinorUnits, String currency) {
        if (amountMinorUnits <= 0) {
            throw new WalletCreditException("INVALID_AMOUNT", "Disbursement amount must be positive");
        }
        String forUpdate = (!TransactionSynchronizationManager.isCurrentTransactionReadOnly()
                && TransactionSynchronizationManager.isActualTransactionActive())
                ? " FOR UPDATE"
                : "";
        List<WalletState> rows = jdbcTemplate.query(
                "SELECT wallet_id, currency, balance_minor_units, status FROM lend_wallets WHERE wallet_id = ?" + forUpdate,
                (rs, rowNum) -> new WalletState(
                        rs.getString("wallet_id"),
                        rs.getString("currency"),
                        rs.getLong("balance_minor_units"),
                        rs.getString("status")),
                walletId);
        if (rows.isEmpty()) {
            throw new WalletCreditException("WALLET_NOT_FOUND", "Target wallet not found: " + walletId);
        }
        WalletState wallet = rows.getFirst();
        if (!WalletStatus.ACTIVE.name().equalsIgnoreCase(wallet.status())) {
            throw new WalletCreditException("WALLET_NOT_ACTIVE", "Target wallet is not active: " + walletId);
        }
        if (!wallet.currency().equalsIgnoreCase(currency)) {
            throw new WalletCreditException(
                    "CURRENCY_MISMATCH",
                    "Wallet currency " + wallet.currency() + " does not match disbursement " + currency);
        }
        long updatedBalance = Math.addExact(wallet.balanceMinor(), amountMinorUnits);
        jdbcTemplate.update("""
                UPDATE lend_wallets
                SET balance_minor_units = ?, entry_count = entry_count + 1, updated_at = ?
                WHERE wallet_id = ?
                """,
                updatedBalance,
                Timestamp.from(Instant.now()),
                walletId);
    }
}
