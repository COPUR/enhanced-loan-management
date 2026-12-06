package com.loanmanagement.acceptance.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.loanmanagement.acceptance.application.LendContracts.CheckoutPaymentRequest;
import com.loanmanagement.acceptance.application.LendContracts.CreateDisclosureRequest;
import com.loanmanagement.acceptance.application.LendContracts.DisburseLoanRequest;
import com.loanmanagement.acceptance.application.LendContracts.LoanInstallmentView;
import com.loanmanagement.acceptance.application.LendContracts.LoanPaymentRequest;
import com.loanmanagement.acceptance.application.LendContracts.LoanSummaryView;
import com.loanmanagement.acceptance.application.LendContracts.OpenWalletRequest;
import com.loanmanagement.acceptance.application.LendContracts.PreContractDisclosureResponse;
import com.loanmanagement.acceptance.application.LendContracts.RefundWalletRequest;
import com.loanmanagement.acceptance.application.LendContracts.TopUpWalletRequest;
import com.loanmanagement.acceptance.application.LendContracts.WalletResponse;
import com.loanmanagement.acceptance.application.LendContracts.WalletTransactionResponse;
import com.loanmanagement.acceptance.application.LendDomainExceptions.DisclosureRequiredException;
import com.loanmanagement.acceptance.application.LendDomainExceptions.ExcessiveRefundException;
import com.loanmanagement.acceptance.application.LendDomainExceptions.InsufficientWalletFundsException;
import com.loanmanagement.acceptance.application.LendDomainExceptions.KycRequiredException;
import com.loanmanagement.acceptance.application.LendDomainExceptions.LendIdempotencyConflictException;
import com.loanmanagement.acceptance.application.LendDomainExceptions.LendNotFoundException;
import com.loanmanagement.acceptance.application.LendDomainExceptions.OverpaymentNotAllowedException;
import com.loanmanagement.acceptance.domain.TurkishConsumerCreditCalculator;
import com.loanmanagement.acceptance.domain.TurkishConsumerCreditCalculator.DisclosureComputation;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Service
@Transactional(noRollbackFor = {
        KycRequiredException.class,
        InsufficientWalletFundsException.class,
        ExcessiveRefundException.class,
        DisclosureRequiredException.class,
        OverpaymentNotAllowedException.class
})
public class LendCoreService {

    private static final String REDIS_IDEM_PREFIX = "lend:idem:";

    private final JdbcTemplate jdbcTemplate;
    private final StringRedisTemplate redisTemplate;
    private final LendEventPublisher kafkaPublisher;
    private final Clock businessClock;
    private final ObjectMapper objectMapper;

    public LendCoreService(
            JdbcTemplate jdbcTemplate,
            StringRedisTemplate redisTemplate,
            LendEventPublisher kafkaPublisher,
            @Qualifier("mutableLendClock") Clock businessClock,
            ObjectMapper objectMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.redisTemplate = redisTemplate;
        this.kafkaPublisher = kafkaPublisher;
        this.businessClock = businessClock;
        this.objectMapper = objectMapper;
    }

    public void setCustomerKyc(String customerRef, boolean passed) {
        Instant now = businessClock.instant();
        jdbcTemplate.update("""
                INSERT INTO lend_customers (customer_ref, kyc_passed, updated_at)
                VALUES (?, ?, ?)
                ON CONFLICT (customer_ref) DO UPDATE SET kyc_passed = EXCLUDED.kyc_passed, updated_at = EXCLUDED.updated_at
                """, customerRef, passed, java.sql.Timestamp.from(now));
    }

    public WalletResponse openWallet(
            OpenWalletRequest req,
            String idempotencyKey,
            String traceparent,
            String mandateId) {
        Boolean kycPassed = jdbcTemplate.query(
                "SELECT kyc_passed FROM lend_customers WHERE customer_ref = ?",
                rs -> rs.next() ? rs.getBoolean(1) : Boolean.FALSE,
                req.customerRef());
        if (!Boolean.TRUE.equals(kycPassed)) {
            throw new KycRequiredException("KYC verification required before opening wallet for " + req.customerRef());
        }

        String hash = sha256("OPEN_WALLET|" + req.walletId() + "|" + req.customerRef() + "|" + req.currency());
        Optional<WalletResponse> replay = findIdempotent(idempotencyKey, hash, WalletResponse.class);
        if (replay.isPresent()) {
            return replay.get();
        }

        Instant now = businessClock.instant();
        jdbcTemplate.update("""
                INSERT INTO lend_wallets (wallet_id, customer_ref, status, balance_minor_units, currency, entry_count, updated_at)
                VALUES (?, ?, 'ACTIVE', 0, ?, 0, ?)
                ON CONFLICT (wallet_id) DO NOTHING
                """, req.walletId(), req.customerRef(), req.currency(), java.sql.Timestamp.from(now));

        String payloadJson = toJson(new WalletOpenedEventPayload(
                req.walletId(), req.customerRef(), "VERIFIED", req.currency(), "ACTIVE"));
        kafkaPublisher.publish("evt.acc.account.v1", req.walletId(), payloadJson, now, traceparent, mandateId);

        WalletResponse response = getWallet(req.walletId());
        saveIdempotent(idempotencyKey, hash, response);
        return response;
    }

    @Transactional(readOnly = true)
    public WalletResponse getWallet(String walletId) {
        List<WalletResponse> rows = jdbcTemplate.query("""
                SELECT wallet_id, customer_ref, status, balance_minor_units, currency, entry_count, updated_at
                FROM lend_wallets WHERE wallet_id = ?
                """,
                (rs, rowNum) -> new WalletResponse(
                        rs.getString("wallet_id"),
                        rs.getString("customer_ref"),
                        rs.getString("status"),
                        rs.getLong("balance_minor_units"),
                        rs.getString("currency"),
                        rs.getInt("entry_count"),
                        rs.getTimestamp("updated_at").toInstant()),
                walletId);
        if (rows.isEmpty()) {
            throw new LendNotFoundException("Wallet not found: " + walletId);
        }
        return rows.getFirst();
    }

    public WalletResponse updateWalletState(String walletId, String status) {
        String normalized = status.trim().toUpperCase();
        int updated = jdbcTemplate.update(
                "UPDATE lend_wallets SET status = ?, updated_at = ? WHERE wallet_id = ?",
                normalized, java.sql.Timestamp.from(businessClock.instant()), walletId);
        if (updated == 0) {
            throw new LendNotFoundException("Wallet not found: " + walletId);
        }
        return getWallet(walletId);
    }

    public WalletResponse setWalletBalance(String walletId, long balanceMinorUnits, String currency) {
        Instant now = businessClock.instant();
        int updated = jdbcTemplate.update(
                "UPDATE lend_wallets SET balance_minor_units = ?, updated_at = ? WHERE wallet_id = ?",
                balanceMinorUnits, java.sql.Timestamp.from(now), walletId);
        if (updated == 0) {
            jdbcTemplate.update("""
                    INSERT INTO lend_wallets (wallet_id, customer_ref, status, balance_minor_units, currency, entry_count, updated_at)
                    VALUES (?, 's-1', 'ACTIVE', ?, ?, 1, ?)
                    """, walletId, balanceMinorUnits, currency, java.sql.Timestamp.from(now));
        }
        return getWallet(walletId);
    }

    public WalletTransactionResponse topUpWallet(
            String walletId,
            TopUpWalletRequest req,
            String idempotencyKey,
            String traceparent,
            String mandateId) {
        String hash = sha256("TOP_UP|" + walletId + "|" + req.amountMinorUnits()
                + "|" + req.currency() + "|" + req.rail() + "|" + req.railReference());
        Optional<WalletTransactionResponse> replay = findIdempotent(
                idempotencyKey, hash, WalletTransactionResponse.class);
        if (replay.isPresent()) {
            return replay.get();
        }

        WalletResponse existing = getWallet(walletId);
        long newBalance = Math.addExact(existing.balanceMinorUnits(), req.amountMinorUnits());
        Instant now = businessClock.instant();
        jdbcTemplate.update(
                "UPDATE lend_wallets SET balance_minor_units = ?, entry_count = entry_count + 1, updated_at = ? WHERE wallet_id = ?",
                newBalance, java.sql.Timestamp.from(now), walletId);

        String txId = "TX-TU-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
        String payloadJson = toJson(new WalletBalanceChangeEventPayload(
                walletId, txId, req.amountMinorUnits(), newBalance, req.currency(), idempotencyKey, req.rail()));
        String eventId = kafkaPublisher.publish(
                "evt.wallet.topped-up.v1", walletId, payloadJson, now, traceparent, mandateId);

        WalletTransactionResponse response = new WalletTransactionResponse(
                walletId, txId, "CREDIT_TOP_UP", req.amountMinorUnits(), newBalance, req.currency(), eventId, now);
        saveIdempotent(idempotencyKey, hash, response);
        return response;
    }

    public WalletTransactionResponse checkoutPayment(
            String walletId,
            CheckoutPaymentRequest req,
            String idempotencyKey,
            String traceparent,
            String mandateId) {
        String hash = sha256("CHECKOUT|" + walletId + "|" + req.orderId()
                + "|" + req.orderTotalMinorUnits() + "|" + req.currency());
        Optional<WalletTransactionResponse> replay = findIdempotent(
                idempotencyKey, hash, WalletTransactionResponse.class);
        if (replay.isPresent()) {
            return replay.get();
        }

        WalletResponse existing = getWallet(walletId);
        if (existing.balanceMinorUnits() < req.orderTotalMinorUnits()) {
            throw new InsufficientWalletFundsException(
                    "Wallet " + walletId + " balance " + existing.balanceMinorUnits()
                            + " is below checkout total " + req.orderTotalMinorUnits());
        }

        long newBalance = existing.balanceMinorUnits() - req.orderTotalMinorUnits();
        Instant now = businessClock.instant();
        jdbcTemplate.update(
                "UPDATE lend_wallets SET balance_minor_units = ?, entry_count = entry_count + 1, updated_at = ? WHERE wallet_id = ?",
                newBalance, java.sql.Timestamp.from(now), walletId);
        jdbcTemplate.update("""
                INSERT INTO lend_wallet_orders (order_id, wallet_id, paid_minor_units, refunded_minor_units, currency)
                VALUES (?, ?, ?, 0, ?)
                ON CONFLICT (order_id) DO UPDATE SET paid_minor_units = EXCLUDED.paid_minor_units
                """, req.orderId(), walletId, req.orderTotalMinorUnits(), req.currency());

        String txId = "TX-DB-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
        String payloadJson = toJson(new WalletDebitedEventPayload(
                walletId, req.orderId(), req.orderTotalMinorUnits(), 0L, 0L, newBalance, req.currency()));
        String eventId = kafkaPublisher.publish(
                "evt.wallet.debited.v1", walletId, payloadJson, now, traceparent, mandateId);

        WalletTransactionResponse response = new WalletTransactionResponse(
                walletId, txId, "DEBIT_CHECKOUT", req.orderTotalMinorUnits(), newBalance, req.currency(), eventId, now);
        saveIdempotent(idempotencyKey, hash, response);
        return response;
    }

    public WalletTransactionResponse refundToWallet(
            String walletId,
            RefundWalletRequest req,
            String idempotencyKey,
            String traceparent,
            String mandateId) {
        OrderBalanceRow order = jdbcTemplate.query(
                "SELECT paid_minor_units, refunded_minor_units FROM lend_wallet_orders WHERE order_id = ? AND wallet_id = ?",
                rs -> rs.next() ? new OrderBalanceRow(rs.getLong(1), rs.getLong(2)) : null,
                req.originalOrderId(), walletId);
        if (order == null) {
            throw new LendNotFoundException("Order not found for refund: " + req.originalOrderId());
        }
        long refundable = order.paidMinor() - order.refundedMinor();
        long refundAmount = req.refundAmountMinorUnits() > 0 ? req.refundAmountMinorUnits() : refundable;
        if (refundAmount <= 0 || refundAmount > refundable) {
            throw new ExcessiveRefundException(
                    "Refund " + refundAmount + " exceeds remaining refundable order balance " + refundable);
        }

        String hash = sha256("REFUND|" + walletId + "|" + req.originalOrderId() + "|" + refundAmount + "|" + req.currency());
        Optional<WalletTransactionResponse> replay = findIdempotent(
                idempotencyKey, hash, WalletTransactionResponse.class);
        if (replay.isPresent()) {
            return replay.get();
        }

        WalletResponse existing = getWallet(walletId);
        long newBalance = Math.addExact(existing.balanceMinorUnits(), refundAmount);
        Instant now = businessClock.instant();
        jdbcTemplate.update(
                "UPDATE lend_wallets SET balance_minor_units = ?, entry_count = entry_count + 1, updated_at = ? WHERE wallet_id = ?",
                newBalance, java.sql.Timestamp.from(now), walletId);
        jdbcTemplate.update(
                "UPDATE lend_wallet_orders SET refunded_minor_units = refunded_minor_units + ? WHERE order_id = ?",
                refundAmount, req.originalOrderId());

        String txId = "TX-RF-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
        String payloadJson = toJson(new WalletBalanceChangeEventPayload(
                walletId, txId, refundAmount, newBalance, req.currency(), req.originalOrderId(), "REFUND"));
        String eventId = kafkaPublisher.publish(
                "evt.wallet.refunded.v1", walletId, payloadJson, now, traceparent, mandateId);

        WalletTransactionResponse response = new WalletTransactionResponse(
                walletId, txId, "CREDIT_REFUND", refundAmount, newBalance, req.currency(), eventId, now);
        saveIdempotent(idempotencyKey, hash, response);
        return response;
    }

    public boolean creditDisbursedLoanToWallet(String walletId, long amountMinorUnits) {
        WalletResponse existing = getWallet(walletId);
        if ("CLOSED".equalsIgnoreCase(existing.status()) || "FROZEN".equalsIgnoreCase(existing.status())) {
            return false;
        }
        long newBalance = Math.addExact(existing.balanceMinorUnits(), amountMinorUnits);
        jdbcTemplate.update(
                "UPDATE lend_wallets SET balance_minor_units = ?, entry_count = entry_count + 1, updated_at = ? WHERE wallet_id = ?",
                newBalance, java.sql.Timestamp.from(businessClock.instant()), walletId);
        return true;
    }

    public PreContractDisclosureResponse createDisclosure(
            CreateDisclosureRequest req,
            String idempotencyKey,
            String traceparent,
            String mandateId) {
        String hash = sha256("DISCLOSURE|" + req.customerRef() + "|" + req.offerRef()
                + "|" + req.principalMinor() + "|" + req.nominalMonthlyRateBps() + "|" + req.termMonths());
        Optional<PreContractDisclosureResponse> replay = findIdempotent(
                idempotencyKey, hash, PreContractDisclosureResponse.class);
        if (replay.isPresent()) {
            return replay.get();
        }

        Instant now = businessClock.instant();
        LocalDate today = now.atZone(ZoneOffset.UTC).toLocalDate();
        DisclosureComputation calc = TurkishConsumerCreditCalculator.calculate(
                req.principalMinor(), req.nominalMonthlyRateBps(), req.termMonths(), today);

        String disclosureId = "DISC-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
        jdbcTemplate.update("""
                INSERT INTO lend_disclosures (
                    disclosure_id, offer_ref, customer_ref, currency, principal_minor, term_months,
                    monthly_rate_bps, effective_apr_bps, bsmv_minor, kkdf_minor, total_interest_minor,
                    total_repayment_minor, issued_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                disclosureId, req.offerRef(), req.customerRef(), req.currency(), calc.principalMinor(),
                calc.termMonths(), calc.monthlyRateBps(), calc.effectiveAnnualAprBps(), calc.bsmvMinor(),
                calc.kkdfMinor(), calc.totalInterestMinor(), calc.totalRepaymentMinor(), java.sql.Timestamp.from(now));

        String payloadJson = toJson(new DisclosureEventPayload(
                disclosureId, req.customerRef(), req.currency(), calc.principalMinor(), calc.termMonths(),
                calc.monthlyRateBps(), calc.effectiveAnnualAprBps(), calc.bsmvBps(), calc.kkdfBps(),
                calc.totalInterestMinor(), calc.bsmvMinor(), calc.kkdfMinor(), calc.totalRepaymentMinor()));
        kafkaPublisher.publish("evt.ln.pre-contract-disclosed.v1", disclosureId, payloadJson, now, traceparent, mandateId);

        PreContractDisclosureResponse response = new PreContractDisclosureResponse(
                disclosureId,
                req.offerRef(),
                req.customerRef(),
                req.currency(),
                calc.principalMinor(),
                calc.termMonths(),
                calc.monthlyRateBps(),
                calc.effectiveAnnualAprBps(),
                calc.bsmvMinor(),
                calc.kkdfMinor(),
                calc.totalInterestMinor(),
                calc.totalRepaymentMinor(),
                now);
        saveIdempotent(idempotencyKey, hash, response);
        return response;
    }

    @Transactional(readOnly = true)
    public PreContractDisclosureResponse getDisclosure(String disclosureId) {
        List<PreContractDisclosureResponse> rows = jdbcTemplate.query("""
                SELECT disclosure_id, offer_ref, customer_ref, currency, principal_minor, term_months,
                       monthly_rate_bps, effective_apr_bps, bsmv_minor, kkdf_minor,
                       total_interest_minor, total_repayment_minor, issued_at
                FROM lend_disclosures WHERE disclosure_id = ?
                """,
                (rs, rowNum) -> new PreContractDisclosureResponse(
                        rs.getString("disclosure_id"),
                        rs.getString("offer_ref"),
                        rs.getString("customer_ref"),
                        rs.getString("currency"),
                        rs.getLong("principal_minor"),
                        rs.getInt("term_months"),
                        rs.getInt("monthly_rate_bps"),
                        rs.getInt("effective_apr_bps"),
                        rs.getLong("bsmv_minor"),
                        rs.getLong("kkdf_minor"),
                        rs.getLong("total_interest_minor"),
                        rs.getLong("total_repayment_minor"),
                        rs.getTimestamp("issued_at").toInstant()),
                disclosureId);
        if (rows.isEmpty()) {
            throw new LendNotFoundException("Disclosure not found: " + disclosureId);
        }
        return rows.getFirst();
    }

    public String acceptStandaloneOfferWithDisclosureCheck(String offerId) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM lend_disclosures WHERE offer_ref = ?",
                Integer.class, offerId);
        if (count == null || count == 0) {
            throw new DisclosureRequiredException(
                    "Pre-contract BSMV/KKDF disclosure is required before accepting offer " + offerId);
        }
        return offerId;
    }

    public LoanSummaryView disburseLoan(DisburseLoanRequest req) {
        Instant now = businessClock.instant();
        LocalDate startDate = now.atZone(ZoneOffset.UTC).toLocalDate();
        DisclosureComputation calc = TurkishConsumerCreditCalculator.calculate(
                req.principalMinor(), req.monthlyRateBps(), req.termMonths(), startDate);

        jdbcTemplate.update("DELETE FROM lend_loan_installments WHERE loan_id = ?", req.loanId());
        jdbcTemplate.update("DELETE FROM lend_loans WHERE loan_id = ?", req.loanId());

        jdbcTemplate.update("""
                INSERT INTO lend_loans (
                    loan_id, customer_ref, currency, principal_minor, term_months,
                    total_repayment_minor, outstanding_minor, status, created_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, 'DISBURSED', ?)
                """,
                req.loanId(), req.customerRef(), req.currency(), calc.principalMinor(), calc.termMonths(),
                calc.totalRepaymentMinor(), calc.totalRepaymentMinor(), java.sql.Timestamp.from(now));

        for (TurkishConsumerCreditCalculator.ScheduleLine line : calc.schedule()) {
            jdbcTemplate.update("""
                    INSERT INTO lend_loan_installments (loan_id, installment_number, due_date, amount_minor, status)
                    VALUES (?, ?, ?, ?, 'SCHEDULED')
                    """,
                    req.loanId(), line.installmentNumber(), java.sql.Date.valueOf(line.dueDate()), line.amountMinor());
        }
        return getLoan(req.loanId());
    }

    @Transactional(readOnly = true)
    public LoanSummaryView getLoan(String loanId) {
        List<LoanHeaderRow> headers = jdbcTemplate.query("""
                SELECT loan_id, customer_ref, currency, principal_minor, term_months,
                       total_repayment_minor, outstanding_minor, status
                FROM lend_loans WHERE loan_id = ?
                """,
                (rs, rowNum) -> new LoanHeaderRow(
                        rs.getString("loan_id"),
                        rs.getString("customer_ref"),
                        rs.getString("currency"),
                        rs.getLong("principal_minor"),
                        rs.getInt("term_months"),
                        rs.getLong("total_repayment_minor"),
                        rs.getLong("outstanding_minor"),
                        rs.getString("status")),
                loanId);
        if (headers.isEmpty()) {
            throw new LendNotFoundException("Loan not found: " + loanId);
        }
        LoanHeaderRow h = headers.getFirst();
        List<LoanInstallmentView> installments = jdbcTemplate.query("""
                SELECT installment_number, due_date, amount_minor, status
                FROM lend_loan_installments WHERE loan_id = ? ORDER BY installment_number ASC
                """,
                (rs, rowNum) -> new LoanInstallmentView(
                        rs.getInt("installment_number"),
                        rs.getDate("due_date").toLocalDate(),
                        rs.getLong("amount_minor"),
                        rs.getString("status")),
                loanId);
        return new LoanSummaryView(
                h.loanId(), h.customerRef(), h.currency(), h.principalMinor(),
                h.termMonths(), h.totalRepaymentMinor(), h.outstandingMinor(), h.status(), installments);
    }

    @Transactional(readOnly = true)
    public List<LoanSummaryView> listLoans(String customerRef, String status) {
        String trimmedCustomer = (customerRef != null && !customerRef.isBlank()) ? customerRef.trim() : null;
        String trimmedStatus = (status != null && !status.isBlank()) ? status.trim().toUpperCase() : null;
        StringBuilder sql = new StringBuilder("SELECT loan_id FROM lend_loans WHERE 1=1");
        java.util.List<Object> params = new java.util.ArrayList<>();
        if (trimmedCustomer != null) {
            sql.append(" AND customer_ref = ?");
            params.add(trimmedCustomer);
        }
        if (trimmedStatus != null) {
            sql.append(" AND status = ?");
            params.add(trimmedStatus);
        }
        sql.append(" ORDER BY created_at ASC, loan_id ASC");
        List<String> loanIds = jdbcTemplate.queryForList(sql.toString(), String.class, params.toArray());
        return loanIds.stream().map(this::getLoan).toList();
    }

    public LoanSummaryView payLoan(
            String loanId,
            LoanPaymentRequest req,
            String idempotencyKey,
            String traceparent,
            String mandateId) {
        String hash = sha256("LOAN_PAY|" + loanId + "|" + req.amountMinor() + "|" + req.currency());
        Optional<LoanSummaryView> replay = findIdempotent(idempotencyKey, hash, LoanSummaryView.class);
        if (replay.isPresent()) {
            return replay.get();
        }

        LoanSummaryView current = getLoan(loanId);
        if (req.amountMinor() <= 0) {
            throw new OverpaymentNotAllowedException("Payment amount must be positive");
        }
        if (current.outstandingMinor() == 0L || req.amountMinor() > current.outstandingMinor()) {
            throw new OverpaymentNotAllowedException(
                    "Payment " + req.amountMinor() + " exceeds remaining payoff balance " + current.outstandingMinor());
        }

        long remainingAfter = current.outstandingMinor() - req.amountMinor();
        String nextStatus = remainingAfter == 0L ? "FULLY_PAID" : "DISBURSED";
        jdbcTemplate.update(
                "UPDATE lend_loans SET outstanding_minor = ?, status = ? WHERE loan_id = ?",
                remainingAfter, nextStatus, loanId);
        if (remainingAfter == 0L) {
            jdbcTemplate.update(
                    "UPDATE lend_loan_installments SET status = 'PAID' WHERE loan_id = ?",
                    loanId);
            Instant now = businessClock.instant();
            String payloadJson = toJson(new LoanFullyPaidEventPayload(
                    loanId, current.customerRef(), current.totalRepaymentMinor(), current.currency(), now));
            kafkaPublisher.publish("evt.ln.loan.fully-paid.v1", loanId, payloadJson, now, traceparent, mandateId);
        }

        LoanSummaryView updated = getLoan(loanId);
        saveIdempotent(idempotencyKey, hash, updated);
        return updated;
    }

    private <T> Optional<T> findIdempotent(String idempotencyKey, String payloadHash, Class<T> targetType) {
        String redisVal = redisTemplate.opsForValue().get(REDIS_IDEM_PREFIX + idempotencyKey);
        if (redisVal != null) {
            int sep = redisVal.indexOf('|');
            if (sep > 0) {
                String storedHash = redisVal.substring(0, sep);
                String storedJson = redisVal.substring(sep + 1);
                if (!storedHash.equals(payloadHash)) {
                    throw new LendIdempotencyConflictException("Idempotency conflict on key " + idempotencyKey);
                }
                return Optional.of(fromJson(storedJson, targetType));
            }
        }
        List<IdemRow> rows = jdbcTemplate.query(
                "SELECT payload_hash, response_json FROM lend_idempotency WHERE idem_key = ?",
                (rs, rowNum) -> new IdemRow(rs.getString(1), rs.getString(2)),
                idempotencyKey);
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        IdemRow row = rows.getFirst();
        if (!row.payloadHash().equals(payloadHash)) {
            throw new LendIdempotencyConflictException("Idempotency conflict on key " + idempotencyKey);
        }
        return Optional.of(fromJson(row.responseJson(), targetType));
    }

    private void saveIdempotent(String idempotencyKey, String payloadHash, Object response) {
        String json = toJson(response);
        jdbcTemplate.update("""
                INSERT INTO lend_idempotency (idem_key, payload_hash, response_json, created_at)
                VALUES (?, ?, ?, ?)
                ON CONFLICT (idem_key) DO NOTHING
                """, idempotencyKey, payloadHash, json, java.sql.Timestamp.from(businessClock.instant()));
        redisTemplate.opsForValue().set(
                REDIS_IDEM_PREFIX + idempotencyKey,
                payloadHash + "|" + json,
                Duration.ofHours(24));
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to serialize JSON", ex);
        }
    }

    private <T> T fromJson(String json, Class<T> targetType) {
        try {
            return objectMapper.readValue(json, targetType);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to deserialize JSON", ex);
        }
    }

    private static String sha256(String raw) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private record OrderBalanceRow(long paidMinor, long refundedMinor) {}
    private record IdemRow(String payloadHash, String responseJson) {}
    private record LoanHeaderRow(
            String loanId, String customerRef, String currency, long principalMinor,
            int termMonths, long totalRepaymentMinor, long outstandingMinor, String status) {}

    private record WalletOpenedEventPayload(
            String walletId, String customerRef, String kycLevel, String currency, String status) {}

    private record WalletBalanceChangeEventPayload(
            String walletId, String transactionId, long amountMinorUnits,
            long balanceAfterMinorUnits, String currency, String referenceId, String rail) {}

    private record WalletDebitedEventPayload(
            String walletId, String orderId, long walletDebitedMinorUnits,
            long cardFallbackMinorUnits, long shoppingCreditMinorUnits,
            long balanceAfterMinorUnits, String currency) {}

    private record DisclosureEventPayload(
            String disclosureId, String customerRef, String currency, long principalMinor,
            int termMonths, int nominalMonthlyRateBps, int effectiveAnnualPercentageRateBps,
            int bsmvBps, int kkdfBps, long totalInterestMinor, long totalBsmvMinor,
            long totalKkdfMinor, long totalRepaymentMinor) {}

    private record LoanFullyPaidEventPayload(
            String loanId, String customerRef, long totalPaidMinor, String currency, Instant paidOffAtUtc) {}
}
