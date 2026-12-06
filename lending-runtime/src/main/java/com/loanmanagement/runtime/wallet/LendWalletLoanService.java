package com.loanmanagement.runtime.wallet;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.loanmanagement.dashboard.domain.model.AuthenticatedCaller;
import com.loanmanagement.dashboard.domain.model.DelinquencyBucket;
import com.loanmanagement.dashboard.domain.model.LoanStatus;
import com.loanmanagement.dashboard.domain.model.WalletStatus;
import com.loanmanagement.dashboard.domain.port.DashboardOutboxPort;
import com.loanmanagement.dashboard.domain.port.DashboardOutboxPort.OutboxRecord;
import com.loanmanagement.runtime.persistence.SqlConflictSupport;
import org.springframework.context.annotation.DependsOn;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Service
@DependsOn("lendRuntimeSchemaInitializer")
public class LendWalletLoanService {

    private static final Duration IDEM_TTL = Duration.ofHours(24);
    private static final String REDIS_IDEM_PREFIX = "lend:core:idem:";
    private static final Set<String> ALLOWED_WALLET_STATES = Set.of("ACTIVE", "CLOSED", "FROZEN", "SUSPENDED");

    private final JdbcTemplate jdbcTemplate;
    private final StringRedisTemplate redisTemplate;
    private final DashboardOutboxPort outboxPort;
    private final ObjectMapper objectMapper;

    public LendWalletLoanService(
            JdbcTemplate jdbcTemplate,
            StringRedisTemplate redisTemplate,
            DashboardOutboxPort outboxPort,
            ObjectMapper objectMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.redisTemplate = redisTemplate;
        this.outboxPort = outboxPort;
        this.objectMapper = objectMapper;
    }

    @Transactional
    public void setCustomerKyc(String customerRef, boolean passed) {
        Timestamp now = Timestamp.from(Instant.now());
        int updated = jdbcTemplate.update(
                "UPDATE lend_customers SET kyc_passed = ?, updated_at = ? WHERE customer_ref = ?",
                passed, now, customerRef);
        if (updated == 0) {
            jdbcTemplate.update(
                    "INSERT INTO lend_customers (customer_ref, kyc_passed, updated_at) VALUES (?, ?, ?)",
                    customerRef, passed, now);
        }
    }

    @Transactional
    public WalletView openWallet(
            OpenWalletRequest req,
            String idempotencyKey,
            String traceparent,
            String tenantId) {
        Boolean kycPassed = jdbcTemplate.query(
                "SELECT kyc_passed FROM lend_customers WHERE customer_ref = ?",
                rs -> rs.next() ? rs.getBoolean(1) : Boolean.FALSE,
                req.customerRef());
        if (!Boolean.TRUE.equals(kycPassed)) {
            throw new WalletDomainException(403, "KYC_REQUIRED",
                    "KYC verification required before opening wallet for " + req.customerRef());
        }

        String effectiveTenant = effectiveTenant(tenantId);
        String hash = sha256("OPEN_WALLET|" + req.walletId() + "|" + req.customerRef() + "|" + req.currency());
        Optional<WalletView> replay = findIdempotent(effectiveTenant, idempotencyKey, hash, WalletView.class);
        if (replay.isPresent()) {
            return replay.get();
        }

        Timestamp now = Timestamp.from(Instant.now());
        jdbcTemplate.update("""
                INSERT INTO lend_wallets (
                    wallet_id, tenant_id, customer_ref, status, balance_minor_units, currency,
                    top_ups_total, checkout_total, refunds_total, bnpl_limit, bnpl_utilized,
                    cashback_balance, cashback_clawed_back, next_instalment, next_instalment_date,
                    entry_count, updated_at
                ) VALUES (?, ?, ?, ?, 0, ?, 0, 0, 0, 0, 0, 0, 0, 0, ?, 0, ?)
                """,
                req.walletId(), effectiveTenant, req.customerRef(), WalletStatus.ACTIVE.name(),
                req.currency(), java.sql.Date.valueOf(LocalDate.now().plusDays(30)), now);

        WalletView view = new WalletView(req.walletId(), req.customerRef(), req.currency(), 0L, WalletStatus.ACTIVE.name());
        saveIdempotent(effectiveTenant, idempotencyKey, hash, view);
        publishEvent("evt.acc.account.v1", effectiveTenant, req.walletId(), traceparent,
                "{\"walletId\":\"" + req.walletId() + "\",\"customerRef\":\"" + req.customerRef() + "\"}");
        return view;
    }

    public WalletView getWalletForUpdate(String walletId) {
        List<WalletView> rows = jdbcTemplate.query(
                "SELECT wallet_id, customer_ref, currency, balance_minor_units, status FROM lend_wallets WHERE wallet_id = ? FOR UPDATE",
                (rs, rowNum) -> new WalletView(
                        rs.getString("wallet_id"),
                        rs.getString("customer_ref"),
                        rs.getString("currency"),
                        rs.getLong("balance_minor_units"),
                        rs.getString("status")),
                walletId);
        if (rows.isEmpty()) {
            throw new WalletDomainException(404, "WALLET_NOT_FOUND", "Wallet not found: " + walletId);
        }
        return rows.get(0);
    }

    public WalletView getWallet(String walletId) {
        List<WalletView> rows = jdbcTemplate.query(
                "SELECT wallet_id, customer_ref, currency, balance_minor_units, status FROM lend_wallets WHERE wallet_id = ?",
                (rs, rowNum) -> new WalletView(
                        rs.getString("wallet_id"),
                        rs.getString("customer_ref"),
                        rs.getString("currency"),
                        rs.getLong("balance_minor_units"),
                        rs.getString("status")),
                walletId);
        if (rows.isEmpty()) {
            throw new WalletDomainException(404, "WALLET_NOT_FOUND", "Wallet not found: " + walletId);
        }
        return rows.get(0);
    }

    @Transactional
    public WalletView updateWalletState(String walletId, String status) {
        if (status == null || status.isBlank()) {
            throw new WalletDomainException(400, "INVALID_WALLET_STATUS", "Wallet status must not be blank");
        }
        String normalized = status.trim().toUpperCase(Locale.ROOT);
        if (!ALLOWED_WALLET_STATES.contains(normalized)) {
            throw new WalletDomainException(400, "INVALID_WALLET_STATUS", "Unsupported wallet status: " + normalized);
        }
        int updated = jdbcTemplate.update(
                "UPDATE lend_wallets SET status = ?, updated_at = ? WHERE wallet_id = ?",
                normalized, Timestamp.from(Instant.now()), walletId);
        if (updated == 0) {
            throw new WalletDomainException(404, "WALLET_NOT_FOUND", "Wallet not found: " + walletId);
        }
        return getWallet(walletId);
    }

    @Transactional
    public WalletTxnView topUpWallet(
            String walletId,
            AmountRequest req,
            String idempotencyKey,
            String traceparent,
            String tenantId) {
        if (req.amountMinor() <= 0) {
            throw new WalletDomainException(400, "INVALID_AMOUNT", "Top-up amount must be positive");
        }
        String effectiveTenant = effectiveTenant(tenantId);
        String hash = sha256("TOP_UP|" + walletId + "|" + req.amountMinor() + "|" + req.currency());
        WalletView wallet = getWalletForUpdate(walletId);
        Optional<WalletTxnView> replay = findIdempotent(effectiveTenant, idempotencyKey, hash, WalletTxnView.class);
        if (replay.isPresent()) {
            return replay.get();
        }

        long newBalance = wallet.balanceMinor() + req.amountMinor();
        jdbcTemplate.update("""
                UPDATE lend_wallets
                SET balance_minor_units = ?, top_ups_total = top_ups_total + ?, entry_count = entry_count + 1, updated_at = ?
                WHERE wallet_id = ?
                """, newBalance, req.amountMinor() / 100.0, Timestamp.from(Instant.now()), walletId);

        WalletTxnView view = new WalletTxnView(walletId, "TOP_UP", req.amountMinor(), newBalance, wallet.currency());
        saveIdempotent(effectiveTenant, idempotencyKey, hash, view);
        publishEvent("evt.wallet.topped-up.v1", effectiveTenant, walletId, traceparent,
                "{\"walletId\":\"" + walletId + "\",\"amountMinor\":" + req.amountMinor() + "}");
        return view;
    }

    @Transactional
    public WalletTxnView checkoutPayment(
            String walletId,
            OrderPaymentRequest req,
            String idempotencyKey,
            String traceparent,
            String tenantId) {
        if (req.amountMinor() <= 0) {
            throw new WalletDomainException(400, "INVALID_AMOUNT", "Checkout amount must be positive");
        }
        String effectiveTenant = effectiveTenant(tenantId);
        String hash = sha256("CHECKOUT|" + walletId + "|" + req.orderId() + "|" + req.amountMinor());
        WalletView wallet = getWalletForUpdate(walletId);
        Optional<WalletTxnView> replay = findIdempotent(effectiveTenant, idempotencyKey, hash, WalletTxnView.class);
        if (replay.isPresent()) {
            return replay.get();
        }

        if (wallet.balanceMinor() < req.amountMinor()) {
            throw new WalletDomainException(422, "insufficient-funds", "Insufficient wallet balance for checkout");
        }
        long newBalance = wallet.balanceMinor() - req.amountMinor();
        jdbcTemplate.update("""
                UPDATE lend_wallets
                SET balance_minor_units = ?, checkout_total = checkout_total + ?, entry_count = entry_count + 1, updated_at = ?
                WHERE wallet_id = ?
                """, newBalance, req.amountMinor() / 100.0, Timestamp.from(Instant.now()), walletId);

        jdbcTemplate.update("""
                INSERT INTO lend_wallet_orders (order_id, wallet_id, paid_minor_units, refunded_minor_units, currency)
                VALUES (?, ?, ?, 0, ?)
                """, req.orderId(), walletId, req.amountMinor(), req.currency());

        WalletTxnView view = new WalletTxnView(walletId, "CHECKOUT", req.amountMinor(), newBalance, wallet.currency());
        saveIdempotent(effectiveTenant, idempotencyKey, hash, view);
        publishEvent("evt.wallet.debited.v1", effectiveTenant, walletId, traceparent,
                "{\"walletId\":\"" + walletId + "\",\"orderId\":\"" + req.orderId() + "\"}");
        return view;
    }

    @Transactional
    public WalletTxnView refundToWallet(
            String walletId,
            OrderPaymentRequest req,
            String idempotencyKey,
            String traceparent,
            String tenantId) {
        if (req.amountMinor() <= 0) {
            throw new WalletDomainException(400, "INVALID_AMOUNT", "Refund amount must be positive");
        }
        String effectiveTenant = effectiveTenant(tenantId);
        String hash = sha256("REFUND|" + walletId + "|" + req.orderId() + "|" + req.amountMinor());
        WalletView wallet = getWalletForUpdate(walletId);
        Optional<WalletTxnView> replay = findIdempotent(effectiveTenant, idempotencyKey, hash, WalletTxnView.class);
        if (replay.isPresent()) {
            return replay.get();
        }

        List<long[]> orderRows = jdbcTemplate.query(
                "SELECT paid_minor_units, refunded_minor_units FROM lend_wallet_orders WHERE order_id = ? AND wallet_id = ? FOR UPDATE",
                (rs, rowNum) -> new long[]{rs.getLong(1), rs.getLong(2)},
                req.orderId(), walletId);
        if (orderRows.isEmpty()) {
            throw new WalletDomainException(404, "ORDER_NOT_FOUND", "Order not found: " + req.orderId());
        }
        long paid = orderRows.get(0)[0];
        long refunded = orderRows.get(0)[1];
        if (refunded + req.amountMinor() > paid) {
            throw new WalletDomainException(422, "EXCESSIVE_REFUND", "Refund exceeds original paid amount");
        }

        long newBalance = wallet.balanceMinor() + req.amountMinor();
        jdbcTemplate.update(
                "UPDATE lend_wallet_orders SET refunded_minor_units = refunded_minor_units + ? WHERE order_id = ?",
                req.amountMinor(), req.orderId());
        jdbcTemplate.update("""
                UPDATE lend_wallets
                SET balance_minor_units = ?, refunds_total = refunds_total + ?, entry_count = entry_count + 1, updated_at = ?
                WHERE wallet_id = ?
                """, newBalance, req.amountMinor() / 100.0, Timestamp.from(Instant.now()), walletId);

        WalletTxnView view = new WalletTxnView(walletId, "REFUND", req.amountMinor(), newBalance, wallet.currency());
        saveIdempotent(effectiveTenant, idempotencyKey, hash, view);
        publishEvent("evt.wallet.refunded.v1", effectiveTenant, walletId, traceparent,
                "{\"walletId\":\"" + walletId + "\",\"orderId\":\"" + req.orderId() + "\"}");
        return view;
    }

    @Transactional
    public DisclosureView createDisclosure(
            CreateDisclosureRequest req,
            String idempotencyKey,
            String traceparent,
            String tenantId) {
        if (req.principalMinor() <= 0 || req.termMonths() < 1 || req.termMonths() > 12) {
            throw new WalletDomainException(422, "INVALID_LOAN_TERMS",
                    "Principal must be positive and termMonths between 1 and 12");
        }
        String effectiveTenant = effectiveTenant(tenantId);
        String hash = sha256("DISC|" + req.offerRef() + "|" + req.customerRef() + "|" + req.principalMinor()
                + "|" + req.termMonths() + "|" + req.monthlyRateBps());
        Optional<DisclosureView> replay = findIdempotent(effectiveTenant, idempotencyKey, hash, DisclosureView.class);
        if (replay.isPresent()) {
            return replay.get();
        }

        // Turkish consumer credit disclosure math: 15% BSMV + 15% KKDF on contractual interest
        long baseInterest = Math.round(req.principalMinor() * (req.monthlyRateBps() / 10_000.0) * req.termMonths());
        long bsmvMinor = Math.round(baseInterest * 0.15);
        long kkdfMinor = Math.round(baseInterest * 0.15);
        long totalRepayment = req.principalMinor() + baseInterest + bsmvMinor + kkdfMinor;
        double monthlyFactor = 1.0 + (req.monthlyRateBps() / 10_000.0) * 1.30;
        int effectiveAprBps = (int) Math.round((Math.pow(monthlyFactor, 12) - 1.0) * 10_000.0);
        String disclosureId = "disc-" + UUID.randomUUID().toString().substring(0, 8);

        jdbcTemplate.update("""
                INSERT INTO lend_disclosures (
                    disclosure_id, offer_ref, customer_ref, currency, principal_minor,
                    term_months, monthly_rate_bps, effective_apr_bps, bsmv_minor, kkdf_minor,
                    total_interest_minor, total_repayment_minor, issued_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                disclosureId, req.offerRef(), req.customerRef(), req.currency(), req.principalMinor(),
                req.termMonths(), req.monthlyRateBps(), effectiveAprBps, bsmvMinor, kkdfMinor,
                baseInterest, totalRepayment, Timestamp.from(Instant.now()));

        DisclosureView view = new DisclosureView(
                disclosureId, req.offerRef(), req.customerRef(), req.currency(),
                req.principalMinor(), baseInterest, bsmvMinor, kkdfMinor, totalRepayment, effectiveAprBps, 14);
        saveIdempotent(effectiveTenant, idempotencyKey, hash, view);
        publishEvent("evt.ln.pre-contract-disclosed.v1", effectiveTenant, disclosureId, traceparent,
                "{\"disclosureId\":\"" + disclosureId + "\",\"bsmvMinor\":" + bsmvMinor
                        + ",\"kkdfMinor\":" + kkdfMinor + ",\"effectiveAprBps\":" + effectiveAprBps + "}");
        return view;
    }

    public DisclosureView getDisclosure(String disclosureId) {
        List<DisclosureView> rows = jdbcTemplate.query(
                "SELECT * FROM lend_disclosures WHERE disclosure_id = ?",
                (rs, rowNum) -> new DisclosureView(
                        rs.getString("disclosure_id"),
                        rs.getString("offer_ref"),
                        rs.getString("customer_ref"),
                        rs.getString("currency"),
                        rs.getLong("principal_minor"),
                        rs.getLong("total_interest_minor"),
                        rs.getLong("bsmv_minor"),
                        rs.getLong("kkdf_minor"),
                        rs.getLong("total_repayment_minor"),
                        rs.getInt("effective_apr_bps"),
                        14),
                disclosureId);
        if (rows.isEmpty()) {
            throw new WalletDomainException(404, "DISCLOSURE_NOT_FOUND", "Disclosure not found: " + disclosureId);
        }
        return rows.get(0);
    }

    @Transactional
    public LoanDisbursementView disburseLoan(
            DisburseLoanRequest req,
            String idempotencyKey,
            String traceparent,
            String tenantId) {
        if (req.principalMinor() <= 0 || req.termMonths() < 1 || req.termMonths() > 12) {
            throw new WalletDomainException(422, "INVALID_LOAN_TERMS",
                    "Principal must be positive and termMonths between 1 and 12");
        }
        String effectiveTenant = effectiveTenant(tenantId);
        String hash = sha256("DISB|" + req.loanId() + "|" + req.offerRef() + "|" + req.walletId() + "|" + req.principalMinor());
        WalletView wallet = getWalletForUpdate(req.walletId());
        Optional<LoanDisbursementView> replay = findIdempotent(effectiveTenant, idempotencyKey, hash, LoanDisbursementView.class);
        if (replay.isPresent()) {
            return replay.get();
        }

        Integer discCount = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM lend_disclosures
                WHERE offer_ref = ? AND customer_ref = ? AND currency = ? AND principal_minor = ? AND term_months = ? AND monthly_rate_bps = ?
                """,
                Integer.class, req.offerRef(), req.customerRef(), req.currency(), req.principalMinor(), req.termMonths(), req.monthlyRateBps());
        if (discCount == null || discCount == 0) {
            throw new WalletDomainException(422, "DISCLOSURE_REQUIRED",
                    "Pre-contract BSMV/KKDF disclosure with matching terms required before loan disbursement");
        }

        long newBalance = wallet.balanceMinor() + req.principalMinor();
        long baseInterest = Math.round(req.principalMinor() * (req.monthlyRateBps() / 10_000.0) * req.termMonths());
        long bsmvMinor = Math.round(baseInterest * 0.15);
        long kkdfMinor = Math.round(baseInterest * 0.15);
        long totalRepayment = req.principalMinor() + baseInterest + bsmvMinor + kkdfMinor;
        double monthlyInstalment = Math.round((totalRepayment / 100.0 / req.termMonths()) * 100.0) / 100.0;
        Timestamp now = Timestamp.from(Instant.now());

        jdbcTemplate.update("""
                UPDATE lend_wallets
                SET balance_minor_units = ?, entry_count = entry_count + 1, updated_at = ?
                WHERE wallet_id = ?
                """, newBalance, now, req.walletId());

        jdbcTemplate.update("""
                INSERT INTO lend_loans (
                    loan_id, tenant_id, customer_ref, lender_name, currency, principal_minor,
                    apr_pct, term_months, monthly_instalment, paid_instalments, due_instalments,
                    on_time_instalments, days_past_due, delinquency_bucket, total_repayment_minor,
                    outstanding_minor, status, created_at
                ) VALUES (?, ?, ?, 'Al Noor Consumer Bank', ?, ?, ?, ?, ?, 0, ?, 0, 0, ?, ?, ?, ?, ?)
                """,
                req.loanId(), effectiveTenant, req.customerRef(), req.currency(), req.principalMinor(),
                (req.monthlyRateBps() * 12.0) / 100.0, req.termMonths(), monthlyInstalment,
                req.termMonths(), DelinquencyBucket.CURRENT.name(),
                totalRepayment, totalRepayment, LoanStatus.ACTIVE.name(), now);

        persistLoanInstalmentSchedule(req.loanId(), effectiveTenant, req.termMonths(),
                req.principalMinor(), baseInterest, bsmvMinor, kkdfMinor, totalRepayment, now);

        LoanDisbursementView view = new LoanDisbursementView(
                req.loanId(), req.walletId(), req.principalMinor(), totalRepayment, newBalance, LoanStatus.ACTIVE.name());
        saveIdempotent(effectiveTenant, idempotencyKey, hash, view);
        publishEvent("evt.loan.disbursed.v1", effectiveTenant, req.loanId(), traceparent,
                "{\"loanId\":\"" + req.loanId() + "\",\"walletId\":\"" + req.walletId() + "\"}");
        return view;
    }

    public List<LoanInstalmentView> getLoanInstalments(String loanId) {
        Integer exists = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM lend_loans WHERE loan_id = ?", Integer.class, loanId);
        if (exists == null || exists == 0) {
            throw new WalletDomainException(404, "LOAN_NOT_FOUND", "Loan not found: " + loanId);
        }
        return jdbcTemplate.query("""
                SELECT instalment_no, due_date, amount_minor, principal_minor, interest_minor,
                       bsmv_minor, kkdf_minor, status
                FROM lend_loan_instalments
                WHERE loan_id = ?
                ORDER BY instalment_no
                """,
                (rs, rowNum) -> new LoanInstalmentView(
                        rs.getInt("instalment_no"),
                        rs.getDate("due_date").toLocalDate().toString(),
                        rs.getLong("amount_minor"),
                        rs.getLong("principal_minor"),
                        rs.getLong("interest_minor"),
                        rs.getLong("bsmv_minor"),
                        rs.getLong("kkdf_minor"),
                        rs.getString("status")),
                loanId);
    }

    @Transactional(readOnly = true)
    public LoanDetailView getLoanDetail(String loanId, String tenantId) {
        return loadLoanDetail(loanId, effectiveTenant(tenantId), false);
    }

    @Transactional(noRollbackFor = WalletDomainException.class)
    public LoanDetailView payLoan(
            String loanId,
            LoanPaymentRequest req,
            String idempotencyKey,
            String traceparent,
            String tenantId) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new WalletDomainException(400, "INVALID_REQUEST", "Idempotency-Key header is required");
        }
        if (req == null || req.amountMinor() <= 0) {
            throw new WalletDomainException(400, "INVALID_AMOUNT", "Payment amountMinor must be positive");
        }
        if (req.currency() == null || !req.currency().trim().matches("^[A-Z]{3}$")) {
            throw new WalletDomainException(400, "INVALID_CURRENCY", "Currency must be a 3-letter ISO code");
        }
        String effectiveTenant = effectiveTenant(tenantId);
        String normalizedCurrency = req.currency().trim().toUpperCase(Locale.ROOT);
        String hash = sha256("LOAN_PAY|" + effectiveTenant + "|" + loanId + "|"
                + req.amountMinor() + "|" + normalizedCurrency + "|" + Boolean.TRUE.equals(req.payoff()));
        Optional<LoanDetailView> replay = findIdempotent(effectiveTenant, idempotencyKey, hash, LoanDetailView.class);
        if (replay.isPresent()) {
            return replay.get();
        }

        LoanDetailView current = loadLoanDetail(loanId, effectiveTenant, true);
        if (!current.currency().equalsIgnoreCase(normalizedCurrency)) {
            throw new WalletDomainException(422, "CURRENCY_MISMATCH",
                    "Loan currency " + current.currency() + " does not match payment currency " + normalizedCurrency);
        }
        if (current.outstandingMinor() == 0L
                || LoanStatus.FULLY_PAID.name().equalsIgnoreCase(current.status())
                || LoanStatus.CLOSED.name().equalsIgnoreCase(current.status())
                || req.amountMinor() > current.outstandingMinor()) {
            throw new WalletDomainException(422, "OVERPAYMENT_NOT_ALLOWED",
                    "Payment " + req.amountMinor() + " exceeds remaining payoff balance " + current.outstandingMinor());
        }
        if (Boolean.TRUE.equals(req.payoff()) && req.amountMinor() != current.outstandingMinor()) {
            throw new WalletDomainException(422, "PAYOFF_AMOUNT_MISMATCH",
                    "Full payoff requires exact remaining balance " + current.outstandingMinor());
        }

        long remainingAfter = current.outstandingMinor() - req.amountMinor();
        boolean fullPayoff = remainingAfter == 0L;
        Instant now = Instant.now();
        Timestamp nowTs = Timestamp.from(now);

        if (fullPayoff) {
            jdbcTemplate.update("""
                    UPDATE lend_loans
                    SET outstanding_minor = 0, status = 'FULLY_PAID', paid_instalments = term_months,
                        due_instalments = 0, days_past_due = 0, paid_off_at = ?
                    WHERE loan_id = ? AND tenant_id = ?
                    """, nowTs, loanId, effectiveTenant);
            jdbcTemplate.update("""
                    UPDATE lend_loan_instalments
                    SET status = 'PAID'
                    WHERE loan_id = ? AND tenant_id = ? AND status <> 'PAID'
                    """, loanId, effectiveTenant);
        } else {
            jdbcTemplate.update("""
                    UPDATE lend_loans
                    SET outstanding_minor = ?
                    WHERE loan_id = ? AND tenant_id = ?
                    """, remainingAfter, loanId, effectiveTenant);
        }

        jdbcTemplate.update("""
                INSERT INTO lend_loan_payments (
                    payment_id, loan_id, tenant_id, idempotency_key, amount_minor, currency,
                    outstanding_before_minor, outstanding_after_minor, payment_kind, status, created_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'APPLIED', ?)
                """,
                "LPAY-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase(Locale.ROOT),
                loanId, effectiveTenant, idempotencyKey, req.amountMinor(), normalizedCurrency,
                current.outstandingMinor(), remainingAfter, fullPayoff ? "EARLY_PAYOFF" : "PARTIAL", nowTs);

        if (fullPayoff) {
            String payloadJson;
            try {
                payloadJson = objectMapper.writeValueAsString(new LoanFullyPaidEventPayload(
                        loanId, current.customerRef(), current.totalRepaymentMinor(), current.currency(), now.toString()));
            } catch (Exception ex) {
                throw new IllegalStateException("Failed to serialize LoanFullyPaid event", ex);
            }
            publishEvent("evt.ln.loan.fully-paid.v1", effectiveTenant, loanId, traceparent, payloadJson);
        }

        LoanDetailView updated = loadLoanDetail(loanId, effectiveTenant, false);
        saveIdempotent(effectiveTenant, idempotencyKey, hash, updated);
        return updated;
    }

    private LoanDetailView loadLoanDetail(String loanId, String tenantId, boolean forUpdate) {
        String lockClause = forUpdate ? " FOR UPDATE" : "";
        List<LoanDetailView> rows = jdbcTemplate.query("""
                SELECT loan_id, customer_ref, currency, principal_minor, term_months,
                       total_repayment_minor, outstanding_minor, status, paid_off_at
                FROM lend_loans
                WHERE loan_id = ? AND tenant_id = ?
                """ + lockClause,
                (rs, rowNum) -> {
                    long outstanding = rs.getLong("outstanding_minor");
                    Timestamp paidOffTs = rs.getTimestamp("paid_off_at");
                    return new LoanDetailView(
                            rs.getString("loan_id"),
                            rs.getString("customer_ref"),
                            rs.getString("currency"),
                            rs.getLong("principal_minor"),
                            rs.getInt("term_months"),
                            rs.getLong("total_repayment_minor"),
                            outstanding,
                            outstanding,
                            rs.getString("status"),
                            paidOffTs != null ? paidOffTs.toInstant().toString() : null,
                            List.of());
                },
                loanId, tenantId);
        if (rows.isEmpty()) {
            throw new WalletDomainException(404, "LOAN_NOT_FOUND", "Loan not found: " + loanId);
        }
        LoanDetailView header = rows.getFirst();
        List<LoanServicingInstallmentView> installments = jdbcTemplate.query("""
                SELECT instalment_no, due_date, amount_minor, status
                FROM lend_loan_instalments
                WHERE loan_id = ? AND tenant_id = ?
                ORDER BY instalment_no ASC
                """,
                (rs, rowNum) -> new LoanServicingInstallmentView(
                        rs.getInt("instalment_no"),
                        rs.getDate("due_date").toLocalDate().toString(),
                        rs.getLong("amount_minor"),
                        rs.getString("status")),
                loanId, tenantId);
        return new LoanDetailView(
                header.loanId(),
                header.customerRef(),
                header.currency(),
                header.principalMinor(),
                header.termMonths(),
                header.totalRepaymentMinor(),
                header.outstandingMinor(),
                header.payoffAmountMinor(),
                header.status(),
                header.paidOffAtUtc(),
                installments);
    }

    private void persistLoanInstalmentSchedule(
            String loanId,
            String tenantId,
            int termMonths,
            long principalMinor,
            long baseInterestMinor,
            long bsmvMinor,
            long kkdfMinor,
            long totalRepaymentMinor,
            Timestamp createdAt) {
        long basePrincipal = principalMinor / termMonths;
        long remPrincipal = principalMinor % termMonths;
        long baseInterest = baseInterestMinor / termMonths;
        long remInterest = baseInterestMinor % termMonths;
        long baseBsmv = bsmvMinor / termMonths;
        long remBsmv = bsmvMinor % termMonths;
        long baseKkdf = kkdfMinor / termMonths;
        long remKkdf = kkdfMinor % termMonths;

        long allocatedSum = 0L;
        LocalDate baseDate = LocalDate.now();
        for (int i = 1; i <= termMonths; i++) {
            long p = basePrincipal + (i <= remPrincipal ? 1L : 0L);
            long intr = baseInterest + (i <= remInterest ? 1L : 0L);
            long bsmv = baseBsmv + (i <= remBsmv ? 1L : 0L);
            long kkdf = baseKkdf + (i <= remKkdf ? 1L : 0L);
            long rowAmount = p + intr + bsmv + kkdf;
            if (i == termMonths) {
                rowAmount = totalRepaymentMinor - allocatedSum;
            }
            allocatedSum += rowAmount;
            String onConflict = SqlConflictSupport.isPostgreSql(jdbcTemplate)
                    ? " ON CONFLICT (loan_id, instalment_no) DO NOTHING" : "";
            jdbcTemplate.update("""
                    INSERT INTO lend_loan_instalments (
                        loan_id, tenant_id, instalment_no, due_date, amount_minor,
                        principal_minor, interest_minor, bsmv_minor, kkdf_minor, status, created_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'SCHEDULED', ?)
                    """ + onConflict,
                    loanId, tenantId, i, java.sql.Date.valueOf(baseDate.plusMonths(i)),
                    rowAmount, p, intr, bsmv, kkdf, createdAt);
        }
    }

    private void publishEvent(String eventType, String tenantId, String aggregateId, String traceparent, String payloadJson) {
        String validTrace = (traceparent != null && !traceparent.isBlank())
                ? traceparent
                : "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";
        String effectiveTenant = tenantId != null ? tenantId : AuthenticatedCaller.DEFAULT_TENANT;
        outboxPort.publish(new OutboxRecord(
                UUID.randomUUID().toString(),
                eventType,
                "urn:copur:lend:runtime",
                Instant.now(),
                validTrace,
                effectiveTenant,
                aggregateId,
                payloadJson,
                false));
    }

    private <T> Optional<T> findIdempotent(String tenantId, String key, String expectedHash, Class<T> type) {
        if (key == null || key.isBlank()) {
            return Optional.empty();
        }
        String scopedKey = effectiveTenant(tenantId) + ":" + key;
        List<String[]> rows = jdbcTemplate.query(
                "SELECT payload_hash, response_json, expires_at FROM lend_idempotency WHERE idem_key = ?",
                (rs, rowNum) -> {
                    Timestamp exp = rs.getTimestamp("expires_at");
                    return new String[]{
                            rs.getString(1),
                            rs.getString(2),
                            exp != null ? exp.toInstant().toString() : null
                    };
                },
                scopedKey);
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        if (rows.get(0)[2] != null && Instant.parse(rows.get(0)[2]).isBefore(Instant.now())) {
            jdbcTemplate.update("DELETE FROM lend_idempotency WHERE idem_key = ?", scopedKey);
            return Optional.empty();
        }
        String storedHash = rows.get(0)[0];
        if (!expectedHash.equals(storedHash)) {
            throw new WalletDomainException(409, "IDEMPOTENCY_CONFLICT",
                    "Idempotency-Key reused with different payload: " + key);
        }
        try {
            return Optional.of(objectMapper.readValue(rows.get(0)[1], type));
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to deserialize idempotent response", ex);
        }
    }

    private void saveIdempotent(String tenantId, String key, String hash, Object response) {
        if (key == null || key.isBlank()) {
            return;
        }
        String effectiveTenant = effectiveTenant(tenantId);
        String scopedKey = effectiveTenant + ":" + key;
        try {
            String json = objectMapper.writeValueAsString(response);
            Instant now = Instant.now();
            String onConflict = SqlConflictSupport.isPostgreSql(jdbcTemplate) ? " ON CONFLICT (idem_key) DO NOTHING" : "";
            int inserted = jdbcTemplate.update("""
                    INSERT INTO lend_idempotency (idem_key, tenant_id, payload_hash, response_json, created_at, expires_at)
                    VALUES (?, ?, ?, ?, ?, ?)
                    """ + onConflict, scopedKey, effectiveTenant, hash, json, Timestamp.from(now), Timestamp.from(now.plus(IDEM_TTL)));
            if (inserted == 0) {
                throw new WalletDomainException(409, "IDEMPOTENCY_CONFLICT",
                        "Concurrent duplicate Idempotency-Key detected: " + key);
            }
            try {
                redisTemplate.opsForValue().set(REDIS_IDEM_PREFIX + scopedKey, hash, IDEM_TTL);
            } catch (Exception ignored) {
                // Postgres durability remains primary
            }
        } catch (WalletDomainException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to persist idempotency record", ex);
        }
    }

    private static String effectiveTenant(String tenantId) {
        return (tenantId != null && !tenantId.isBlank()) ? tenantId : AuthenticatedCaller.DEFAULT_TENANT;
    }

    private static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (Exception ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    public record KycStatusRequest(boolean kycPassed) {}
    public record WalletStateRequest(String status) {}
    public record OpenWalletRequest(String walletId, String customerRef, String currency) {}
    public record AmountRequest(long amountMinor, String currency, String source) {}
    public record OrderPaymentRequest(String orderId, long amountMinor, String currency) {}
    public record LoanPaymentRequest(long amountMinor, String currency, Boolean payoff) {}
    public record CreateDisclosureRequest(
            String offerRef, String customerRef, String currency, long principalMinor, int termMonths, int monthlyRateBps) {}
    public record DisburseLoanRequest(
            String loanId, String offerRef, String customerRef, String walletId, String currency,
            long principalMinor, int termMonths, int monthlyRateBps) {}

    public record WalletView(String walletId, String customerRef, String currency, long balanceMinor, String status) {}
    public record WalletTxnView(String walletId, String type, long amountMinor, long balanceMinor, String currency) {}
    public record DisclosureView(
            String disclosureId, String offerRef, String customerRef, String currency,
            long principalMinor, long baseInterestMinor, long bsmvMinor, long kkdfMinor,
            long totalRepaymentMinor, int effectiveAprBps, int withdrawalRightsDays) {}
    public record LoanDisbursementView(
            String loanId, String walletId, long principalMinor, long totalRepaymentMinor,
            long walletBalanceMinor, String status) {}
    public record LoanInstalmentView(
            int instalmentNumber, String dueDate, long amountMinor, long principalMinor,
            long interestMinor, long bsmvMinor, long kkdfMinor, String status) {}
    public record LoanServicingInstallmentView(
            int installmentNumber, String dueDate, long amountMinor, String status) {}
    public record LoanDetailView(
            String loanId, String customerRef, String currency, long principalMinor, int termMonths,
            long totalRepaymentMinor, long outstandingMinor, long payoffAmountMinor,
            String status, String paidOffAtUtc, List<LoanServicingInstallmentView> installments) {}
    private record LoanFullyPaidEventPayload(
            String loanId, String customerRef, long totalPaidMinor, String currency, String paidOffAtUtc) {}

    public static class WalletDomainException extends RuntimeException {
        private final int status;
        private final String code;

        public WalletDomainException(int status, String code, String message) {
            super(message);
            this.status = status;
            this.code = code;
        }

        public int getStatus() {
            return status;
        }

        public String getCode() {
            return code;
        }
    }
}
