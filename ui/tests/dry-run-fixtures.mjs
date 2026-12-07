import http from "node:http";
import fs from "node:fs";
import path from "node:path";

const TRACEPARENT_RE = /^00-(?!0{32})[0-9a-f]{32}-(?!0{16})[0-9a-f]{16}-[0-9a-f]{2}$/;
const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
const IDEM_RE = /^[a-zA-Z0-9_-]{16,64}$/;

export const STRICT_CSP =
  "default-src 'none'; script-src 'self'; style-src 'self'; connect-src 'self'; " +
  "img-src 'self'; object-src 'none'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'";

const MIME_TYPES = {
  ".html": "text/html; charset=utf-8",
  ".css": "text/css; charset=utf-8",
  ".js": "application/javascript; charset=utf-8",
  ".mjs": "application/javascript; charset=utf-8",
  ".json": "application/json; charset=utf-8",
  ".svg": "image/svg+xml",
  ".png": "image/png",
};

function applySecurityHeaders(res) {
  res.setHeader("Content-Security-Policy", STRICT_CSP);
  res.setHeader("X-Frame-Options", "DENY");
  res.setHeader("X-Content-Type-Options", "nosniff");
  res.setHeader("Referrer-Policy", "no-referrer");
  res.setHeader("Cache-Control", "no-store");
}

export function createSeededDataset() {
  const nowIso = "2026-12-05T08:00:00Z";
  const wallets = [
    {
      walletId: "w_912",
      customerRef: "cust_77",
      currency: "AED",
      balanceAed: 1450.0,
      topUpsTotalAed: 185000.0,
      topUpCount: 132,
      checkoutTotalAed: 98400.0,
      refundsTotalAed: 1850.0,
      bnplGrantedLimitAed: 5000.0,
      bnplUtilizedAed: 3075.0,
      bnplUtilizationPct: 61.5,
      cashbackBalanceAed: 420.5,
      cashbackClawedBackAed: 10.1,
      nextInstalmentAed: 850.0,
      nextInstalmentDueDate: "2026-12-15",
      status: "ACTIVE",
    },
    {
      walletId: "w_918",
      customerRef: "cust_84",
      currency: "AED",
      balanceAed: 4820.5,
      topUpsTotalAed: 152500.0,
      topUpCount: 114,
      checkoutTotalAed: 74200.0,
      refundsTotalAed: 1400.0,
      bnplGrantedLimitAed: 10000.0,
      bnplUtilizedAed: 6400.0,
      bnplUtilizationPct: 64.0,
      cashbackBalanceAed: 710.0,
      cashbackClawedBackAed: 17.05,
      nextInstalmentAed: 1120.0,
      nextInstalmentDueDate: "2026-12-20",
      status: "ACTIVE",
    },
    {
      walletId: "w_925",
      customerRef: "cust_91",
      currency: "AED",
      balanceAed: 690.0,
      topUpsTotalAed: 91000.0,
      topUpCount: 66,
      checkoutTotalAed: 42200.0,
      refundsTotalAed: 1000.0,
      bnplGrantedLimitAed: 4000.0,
      bnplUtilizedAed: 2210.0,
      bnplUtilizationPct: 55.3,
      cashbackBalanceAed: 195.25,
      cashbackClawedBackAed: 4.65,
      nextInstalmentAed: 440.0,
      nextInstalmentDueDate: "2026-12-28",
      status: "SUSPENDED",
    },
  ];

  const loans = [
    {
      loanId: "ln_401",
      customerRef: "cust_77",
      lenderName: "Al Noor Consumer Bank",
      currency: "AED",
      principalAed: 35000.0,
      aprPct: 6.4,
      termMonths: 12,
      monthlyInstalmentAed: 3018.4,
      paidInstalments: 6,
      totalInstalments: 12,
      dueInstalments: 6,
      onTimeInstalments: 6,
      daysPastDue: 0,
      delinquencyBucket: "CURRENT",
      status: "ACTIVE",
    },
    {
      loanId: "ln_402",
      customerRef: "cust_84",
      lenderName: "Emirates Horizon Credit",
      currency: "AED",
      principalAed: 52000.0,
      aprPct: 7.1,
      termMonths: 18,
      monthlyInstalmentAed: 3055.2,
      paidInstalments: 9,
      totalInstalments: 18,
      dueInstalments: 9,
      onTimeInstalments: 9,
      daysPastDue: 0,
      delinquencyBucket: "CURRENT",
      status: "ACTIVE",
    },
    {
      loanId: "ln_403",
      customerRef: "cust_63",
      lenderName: "Gulf Direct Lending",
      currency: "AED",
      principalAed: 24000.0,
      aprPct: 5.9,
      termMonths: 12,
      monthlyInstalmentAed: 2064.5,
      paidInstalments: 12,
      totalInstalments: 12,
      dueInstalments: 12,
      onTimeInstalments: 12,
      daysPastDue: 0,
      delinquencyBucket: "CURRENT",
      status: "CLOSED",
    },
    {
      loanId: "ln_404",
      customerRef: "cust_91",
      lenderName: "Al Noor Consumer Bank",
      currency: "AED",
      principalAed: 6000.0,
      aprPct: 8.2,
      termMonths: 6,
      monthlyInstalmentAed: 1024.0,
      paidInstalments: 2,
      totalInstalments: 6,
      dueInstalments: 3,
      onTimeInstalments: 2,
      daysPastDue: 38,
      delinquencyBucket: "PAR_30_PLUS",
      status: "DELINQUENT",
    },
    {
      loanId: "ln_405",
      customerRef: "cust_52",
      lenderName: "Crescent Retail Finance",
      currency: "AED",
      principalAed: 88000.0,
      aprPct: 6.8,
      termMonths: 24,
      monthlyInstalmentAed: 3930.1,
      paidInstalments: 10,
      totalInstalments: 24,
      dueInstalments: 11,
      onTimeInstalments: 10,
      daysPastDue: 12,
      delinquencyBucket: "DPD_1_29",
      status: "ACTIVE",
    },
    {
      loanId: "ln_406",
      customerRef: "cust_44",
      lenderName: "Emirates Horizon Credit",
      currency: "AED",
      principalAed: 45000.0,
      aprPct: 6.2,
      termMonths: 12,
      monthlyInstalmentAed: 3877.0,
      paidInstalments: 4,
      totalInstalments: 12,
      dueInstalments: 4,
      onTimeInstalments: 4,
      daysPastDue: 0,
      delinquencyBucket: "CURRENT",
      status: "ACTIVE",
    },
    {
      loanId: "ln_407",
      customerRef: "cust_39",
      lenderName: "Gulf Direct Lending",
      currency: "AED",
      principalAed: 15000.0,
      aprPct: 7.5,
      termMonths: 12,
      monthlyInstalmentAed: 1300.0,
      paidInstalments: 0,
      totalInstalments: 12,
      dueInstalments: 0,
      onTimeInstalments: 0,
      daysPastDue: 0,
      delinquencyBucket: "CURRENT",
      status: "DECLINED",
    },
  ];

  const offers = [
    {
      approvalId: "apr_501",
      offerId: "off_501",
      requestId: "req_8801",
      customerRef: "cust_77",
      lenderName: "Al Noor Consumer Bank",
      currency: "AED",
      offerAmountAed: 5000.0,
      aprPct: 5.9,
      feeTotalAed: 148.0,
      totalRepayableAed: 5148.0,
      termMonths: 6,
      monthlyInstalmentAed: 858.0,
      kfsDisclosed: true,
      autonomousBinding: false,
      mandateId: "mnd_ln_7701",
      traceparent: "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01",
      status: "AWAIT_HUMAN",
      expiresAtUtc: "2026-12-20T12:00:00Z",
      decidedAtUtc: null,
      decidedBy: null,
      decisionReason: null,
      instalmentPreview: [
        { instalmentNumber: 1, dueDate: "2027-01-05", amountAed: 858.0 },
        { instalmentNumber: 2, dueDate: "2027-02-05", amountAed: 858.0 },
        { instalmentNumber: 3, dueDate: "2027-03-05", amountAed: 858.0 },
        { instalmentNumber: 4, dueDate: "2027-04-05", amountAed: 858.0 },
        { instalmentNumber: 5, dueDate: "2027-05-05", amountAed: 858.0 },
        { instalmentNumber: 6, dueDate: "2027-06-05", amountAed: 858.0 },
      ],
    },
    {
      approvalId: "apr_502",
      offerId: "off_502",
      requestId: "req_8802",
      customerRef: "cust_84",
      lenderName: "Emirates Horizon Credit",
      currency: "AED",
      offerAmountAed: 12000.0,
      aprPct: 6.5,
      feeTotalAed: 420.0,
      totalRepayableAed: 12420.0,
      termMonths: 12,
      monthlyInstalmentAed: 1035.0,
      kfsDisclosed: true,
      autonomousBinding: false,
      mandateId: "mnd_ln_8402",
      traceparent: "00-7cf92f3577b34da6a3ce929d0e0e4999-11f067aa0ba903a1-01",
      status: "AWAIT_HUMAN",
      expiresAtUtc: "2026-12-22T12:00:00Z",
      decidedAtUtc: null,
      decidedBy: null,
      decisionReason: null,
      instalmentPreview: [
        { instalmentNumber: 1, dueDate: "2027-01-10", amountAed: 1035.0 },
        { instalmentNumber: 2, dueDate: "2027-02-10", amountAed: 1035.0 },
        { instalmentNumber: 3, dueDate: "2027-03-10", amountAed: 1035.0 },
        { instalmentNumber: 4, dueDate: "2027-04-10", amountAed: 1035.0 },
      ],
    },
    {
      approvalId: "apr_500",
      offerId: "off_500",
      requestId: "req_8795",
      customerRef: "cust_63",
      lenderName: "Gulf Direct Lending",
      currency: "AED",
      offerAmountAed: 8000.0,
      aprPct: 5.5,
      feeTotalAed: 220.0,
      totalRepayableAed: 8220.0,
      termMonths: 6,
      monthlyInstalmentAed: 1370.0,
      kfsDisclosed: true,
      autonomousBinding: false,
      mandateId: "mnd_ln_6300",
      traceparent: "00-9af92f3577b34da6a3ce929d0e0e4111-22f067aa0ba901c2-01",
      status: "APPROVED",
      expiresAtUtc: "2026-12-18T12:00:00Z",
      decidedAtUtc: "2026-12-04T09:15:00Z",
      decidedBy: "borrower-cust_63",
      decisionReason: "Borrower confirmed KFS and accepted offer terms",
      instalmentPreview: [
        { instalmentNumber: 1, dueDate: "2027-01-04", amountAed: 1370.0 },
        { instalmentNumber: 2, dueDate: "2027-02-04", amountAed: 1370.0 },
      ],
    },
  ];

  const outboxEvents = [
    { eventId: "evt-seed-001", eventType: "evt.lend.hitl.offer.queued.v1", deadLettered: false },
    { eventId: "evt-seed-002", eventType: "evt.lend.hitl.offer.queued.v1", deadLettered: false },
  ];

  function computeMetrics() {
    return {
      serviceName: "svc-ln-enhanced-loan-management",
      environmentMode: "DRY_RUN",
      dryRun: true,
      status: "HEALTHY",
      availabilityPct: 99.94,
      latencyP95Ms: 92.4,
      latencyP99Ms: 214.0,
      underwritingLatencyP95Ms: 410.5,
      errorRatePct: 0.14,
      outboxDepth: outboxEvents.filter((e) => !e.deadLettered).length,
      deadLetterCount: outboxEvents.filter((e) => e.deadLettered).length,
      jobOutcomes: {
        completedCount: 94,
        failedCount: 2,
        dryRunCount: 18,
      },
      measuredAtUtc: nowIso,
    };
  }

  function computeSummary() {
    const walletTopUpsTotalAed = Number(wallets.reduce((a, w) => a + w.topUpsTotalAed, 0).toFixed(2));
    const walletCheckoutTotalAed = Number(wallets.reduce((a, w) => a + w.checkoutTotalAed, 0).toFixed(2));
    const walletRefundsTotalAed = Number(wallets.reduce((a, w) => a + w.refundsTotalAed, 0).toFixed(2));
    const walletRefundRatioPct = Number(((walletRefundsTotalAed * 100) / walletCheckoutTotalAed).toFixed(2));
    const walletTopUpCount = wallets.reduce((a, w) => a + w.topUpCount, 0);

    const pendingHitlOffersCount = offers.filter((o) => o.status === "AWAIT_HUMAN").length;
    const acceptedHitlOffersCount = offers.filter((o) => o.status === "APPROVED").length;
    const rejectedOffers = offers.filter((o) => o.status === "REJECTED").length;
    const kfsDisclosureCoveragePct = Number(
      ((offers.filter((o) => o.kfsDisclosed).length * 100) / offers.length).toFixed(1),
    );
    const autonomousBindingsCount = offers.filter((o) => o.status === "APPROVED" && o.autonomousBinding).length;
    const humanOfferAcceptanceCompliancePct =
      acceptedHitlOffersCount === 0
        ? 100.0
        : Number((((acceptedHitlOffersCount - autonomousBindingsCount) * 100) / acceptedHitlOffersCount).toFixed(1));

    const fundedLoansCount = loans.filter((l) => l.status !== "DECLINED").length;
    const declinedLoanRecords = loans.filter((l) => l.status === "DECLINED").length;
    const approvedLoansCount = fundedLoansCount + acceptedHitlOffersCount;
    const declinedLoansCount = declinedLoanRecords + rejectedOffers;
    const loanApplicationsCount = approvedLoansCount + pendingHitlOffersCount + declinedLoansCount;
    const approvalRatePct = Number(((approvedLoansCount * 100) / loanApplicationsCount).toFixed(1));

    const dueInstalmentsCount = loans.reduce((a, l) => a + l.dueInstalments, 0);
    const paidOnTimeCount = loans.reduce((a, l) => a + l.onTimeInstalments, 0);
    const instalmentOnTimeRatePct = Number(((paidOnTimeCount * 100) / dueInstalmentsCount).toFixed(1));
    const collectionsOpenCount = loans.filter((l) => l.delinquencyBucket === "PAR_30_PLUS").length;
    const totalPortfolioPrincipal = loans
      .filter((l) => l.status !== "DECLINED")
      .reduce((a, l) => a + l.principalAed, 0);
    const par30Principal = loans
      .filter((l) => l.delinquencyBucket === "PAR_30_PLUS")
      .reduce((a, l) => a + l.principalAed, 0);
    const par30RatePct = Number(((par30Principal * 100) / totalPortfolioPrincipal).toFixed(1));

    const bnplGrantedLimitTotalAed = Number(wallets.reduce((a, w) => a + w.bnplGrantedLimitAed, 0).toFixed(2));
    const bnplOutstandingTotalAed = Number(wallets.reduce((a, w) => a + w.bnplUtilizedAed, 0).toFixed(2));
    const bnplLimitUtilizationPct = Number(((bnplOutstandingTotalAed * 100) / bnplGrantedLimitTotalAed).toFixed(1));
    const cashbackEarnedTotalAed = Number(wallets.reduce((a, w) => a + w.cashbackBalanceAed, 0).toFixed(2));
    const cashbackClawedBack = wallets.reduce((a, w) => a + w.cashbackClawedBackAed, 0);
    const cashbackClawbackRatePct = Number(((cashbackClawedBack * 100) / cashbackEarnedTotalAed).toFixed(1));

    return {
      asOfUtc: nowIso,
      currency: "AED",
      dryRun: true,
      externalPublishingEnabled: false,
      walletTopUpsTotalAed,
      walletCheckoutTotalAed,
      walletRefundsTotalAed,
      walletRefundRatioPct,
      walletTopUpCount,
      loanApplicationsCount,
      approvedLoansCount,
      underReviewLoansCount: pendingHitlOffersCount,
      declinedLoansCount,
      approvalRatePct,
      kfsDisclosureCoveragePct,
      humanOfferAcceptanceCompliancePct,
      autonomousBindingsCount,
      pendingHitlOffersCount,
      acceptedHitlOffersCount,
      instalmentOnTimeRatePct,
      par30RatePct,
      collectionsOpenCount,
      dueInstalmentsCount,
      paidOnTimeCount,
      bnplLimitUtilizationPct,
      bnplGrantedLimitTotalAed,
      bnplOutstandingTotalAed,
      cashbackEarnedTotalAed,
      cashbackClawbackRatePct,
      kpis: [
        {
          kpiId: "LEND-KPI-01",
          name: "Wallet Top-Up Volume & Checkout",
          formattedValue: `AED ${walletTopUpsTotalAed.toLocaleString("en-US", { minimumFractionDigits: 2 })}`,
          deltaLabel: `${walletTopUpCount} top-ups · Refund ratio ${walletRefundRatioPct.toFixed(2)}% (target < 5%)`,
          definition: "Count and total monetary volume of wallet top-ups, checkout payments, and refunds across active family wallets.",
          dataSource: "GET /api/v1/lend/dashboard/summary & GET /api/v1/wallets",
          owner: "business-architect",
          targetBand: "Refund ratio < 5%, settlement failures < 0.5%",
          status: "OK",
          updatedAtUtc: nowIso,
        },
        {
          kpiId: "LEND-KPI-02",
          name: "Loan Applications & Approval Rate",
          formattedValue: `${loanApplicationsCount} apps · ${approvalRatePct.toFixed(1)}%`,
          deltaLabel: `${kfsDisclosureCoveragePct.toFixed(1)}% APR/KFS pre-disbursement disclosure`,
          definition: "Submitted loan applications and approval conversion rate with mandatory Key Facts Statement (KFS) disclosure coverage.",
          dataSource: "GET /api/v1/lend/dashboard/summary & GET /api/v1/loans",
          owner: "business-architect",
          targetBand: "Approval band 35%–65% (+ dry-run showcase), 100% KFS coverage",
          status: "OK",
          updatedAtUtc: nowIso,
        },
        {
          kpiId: "LEND-KPI-03",
          name: "Human Credit Offer Acceptance (LN-J1..J4)",
          formattedValue: `${humanOfferAcceptanceCompliancePct.toFixed(1)}% · ${pendingHitlOffersCount} pending`,
          deltaLabel: `${autonomousBindingsCount} autonomous credit bindings`,
          definition: "Percentage of accepted credit offers holding an explicit human acceptance record; zero autonomous credit binding allowed.",
          dataSource: "GET /api/v1/lend/mcp/hitl-approvals & POST /api/v1/lend/mcp/hitl-approvals/{approvalId}/decide",
          owner: "business-architect",
          targetBand: "Mandatory 100% human offer acceptance (0 autonomous bindings)",
          status: pendingHitlOffersCount > 0 ? "WARN" : "OK",
          updatedAtUtc: nowIso,
        },
        {
          kpiId: "LEND-KPI-04",
          name: "Instalment Performance & PAR30",
          formattedValue: `${instalmentOnTimeRatePct.toFixed(1)}% on-time · ${par30RatePct.toFixed(1)}% PAR30`,
          deltaLabel: `${paidOnTimeCount}/${dueInstalmentsCount} due on-time · ${collectionsOpenCount} collections open`,
          definition: "On-time instalment collection rate, Portfolio-At-Risk > 30 days (PAR30), and active collections recovery queue.",
          dataSource: "GET /api/v1/lend/dashboard/summary & GET /api/v1/loans",
          owner: "business-architect",
          targetBand: "On-time >= 95%, PAR30 <= 3.0% (Alert > 4.5%)",
          status: par30RatePct <= 3.0 ? "OK" : "WARN",
          updatedAtUtc: nowIso,
        },
        {
          kpiId: "LEND-KPI-05",
          name: "Merchant BNPL Limit Utilisation",
          formattedValue: `${bnplLimitUtilizationPct.toFixed(1)}% utilised`,
          deltaLabel: `AED ${bnplOutstandingTotalAed.toLocaleString("en-US", { minimumFractionDigits: 2 })} of AED ${bnplGrantedLimitTotalAed.toLocaleString("en-US", { minimumFractionDigits: 2 })} · ${cashbackClawbackRatePct.toFixed(1)}% clawback`,
          definition: "Aggregate Merchant BNPL outstanding balance divided by granted BNPL credit limits plus net cashback vs clawback ratio.",
          dataSource: "GET /api/v1/lend/dashboard/summary & GET /api/v1/wallets",
          owner: "business-architect",
          targetBand: "Healthy utilisation 40%–75% (Alert > 85% or clawback > 8%)",
          status: "OK",
          updatedAtUtc: nowIso,
        },
      ],
    };
  }

  return { wallets, loans, offers, outboxEvents, computeMetrics, computeSummary };
}

function toWalletApiView(w) {
  const { topUpCount, cashbackClawedBackAed, ...view } = w;
  return view;
}

function toLoanApiView(l) {
  const { dueInstalments, onTimeInstalments, ...view } = l;
  return view;
}

function toOfferApiView(o) {
  const { autonomousBinding, ...view } = o;
  return view;
}

export function startDryRunHarnessServer(publicDir) {
  const data = createSeededDataset();
  const observedApiCalls = [];

  const server = http.createServer(async (req, res) => {
    applySecurityHeaders(res);
    const url = new URL(req.url || "/", "http://127.0.0.1");
    const pathname = url.pathname;

    if (pathname.startsWith("/api/")) {
      observedApiCalls.push({ method: req.method, path: pathname });
      const auth = req.headers.authorization || "";
      const dpop = req.headers.dpop || "";
      const interactionId = req.headers["x-fapi-interaction-id"] || "";
      const traceparent = req.headers.traceparent || "";

      if (!/^DPoP\s+\S+$/.test(auth) || String(dpop).length < 10) {
        return sendProblem(res, 401, "UNAUTHORIZED", "Missing or invalid FAPI2 DPoP Authorization headers");
      }
      if (!UUID_RE.test(String(interactionId)) || !TRACEPARENT_RE.test(String(traceparent))) {
        return sendProblem(res, 400, "INVALID_REQUEST", "X-FAPI-Interaction-ID (UUID) and valid W3C traceparent required");
      }

      res.setHeader("X-FAPI-Interaction-ID", String(interactionId));
      res.setHeader("traceparent", String(traceparent));

      if (req.method === "GET" && pathname === "/api/v1/lend/metrics") {
        return sendJson(res, 200, data.computeMetrics());
      }
      if (req.method === "GET" && pathname === "/api/v1/lend/dashboard/summary") {
        return sendJson(res, 200, data.computeSummary());
      }
      if (req.method === "GET" && pathname === "/api/v1/wallets") {
        const status = url.searchParams.get("status");
        const items = (status ? data.wallets.filter((w) => w.status === status) : data.wallets).map(toWalletApiView);
        return sendJson(res, 200, { items, totalCount: items.length, dryRun: true });
      }
      if (req.method === "GET" && pathname === "/api/v1/loans") {
        const status = url.searchParams.get("status");
        const items = (status ? data.loans.filter((l) => l.status === status) : data.loans).map(toLoanApiView);
        return sendJson(res, 200, { items, totalCount: items.length, dryRun: true });
      }
      if (req.method === "GET" && pathname === "/api/v1/bnpl/purchases") {
        return sendJson(res, 200, { items: [], totalCount: 0 });
      }
      if (req.method === "GET" && pathname === "/api/v1/lend/mcp/hitl-approvals") {
        const status = url.searchParams.get("status");
        const items = (status ? data.offers.filter((o) => o.status === status) : data.offers).map(toOfferApiView);
        return sendJson(res, 200, { items, totalCount: items.length, dryRun: true });
      }

      const decideMatch = pathname.match(/^\/api\/v1\/lend\/mcp\/hitl-approvals\/([^/]+)\/decide$/);
      if (req.method === "POST" && decideMatch) {
        const idem = String(req.headers["idempotency-key"] || "");
        if (!IDEM_RE.test(idem)) {
          return sendProblem(res, 400, "INVALID_REQUEST", "Valid Idempotency-Key header is required");
        }
        const rawBody = await readBody(req);
        let body;
        try {
          body = JSON.parse(rawBody);
        } catch {
          return sendProblem(res, 400, "INVALID_REQUEST", "Malformed JSON body");
        }

        const approvalId = decodeURIComponent(decideMatch[1]);
        const offer = data.offers.find((o) => o.approvalId === approvalId);
        if (!offer) {
          data.outboxEvents.push({ eventId: `evt-deny-${Date.now()}`, eventType: "evt.lend.hitl.offer.denied.v1", deadLettered: false });
          return sendProblem(res, 404, "HITL_APPROVAL_NOT_FOUND", `Approval ${approvalId} not found`);
        }
        if (offer.status !== "AWAIT_HUMAN") {
          data.outboxEvents.push({ eventId: `evt-deny-${Date.now()}`, eventType: "evt.lend.hitl.offer.denied.v1", deadLettered: false });
          return sendProblem(res, 409, "OFFER_ALREADY_DECIDED", `Offer ${approvalId} is already ${offer.status}`);
        }
        const phrase = String(body.confirmationPhrase || "").trim().toUpperCase();
        if (body.decision === "APPROVE") {
          if (body.kfsAcknowledged !== true) {
            data.outboxEvents.push({ eventId: `evt-deny-${Date.now()}`, eventType: "evt.lend.hitl.offer.denied.v1", deadLettered: false });
            return sendProblem(res, 422, "HUMAN_CONFIRMATION_REQUIRED", "Explicit KFS/APR acknowledgement is mandatory before accepting a credit offer");
          }
          if (phrase !== "ACCEPT OFFER") {
            data.outboxEvents.push({ eventId: `evt-deny-${Date.now()}`, eventType: "evt.lend.hitl.offer.denied.v1", deadLettered: false });
            return sendProblem(res, 422, "HUMAN_CONFIRMATION_REQUIRED", "Explicit confirmation phrase 'ACCEPT OFFER' is required");
          }
          offer.status = "APPROVED";
          data.outboxEvents.push({ eventId: `evt-app-${Date.now()}`, eventType: "evt.lend.hitl.offer.approved.v1", deadLettered: false });
        } else if (body.decision === "REJECT") {
          if (phrase !== "REJECT OFFER") {
            data.outboxEvents.push({ eventId: `evt-deny-${Date.now()}`, eventType: "evt.lend.hitl.offer.denied.v1", deadLettered: false });
            return sendProblem(res, 422, "HUMAN_CONFIRMATION_REQUIRED", "Explicit confirmation phrase 'REJECT OFFER' is required");
          }
          offer.status = "REJECTED";
          data.outboxEvents.push({ eventId: `evt-rej-${Date.now()}`, eventType: "evt.lend.hitl.offer.rejected.v1", deadLettered: false });
        } else {
          return sendProblem(res, 400, "INVALID_REQUEST", "Unsupported decision value");
        }
        offer.traceparent = String(traceparent);
        offer.decidedAtUtc = "2026-12-05T08:05:00Z";
        offer.decidedBy = String(body.reviewerId || "borrower-cust_77");
        offer.decisionReason = String(body.reason || "Confirmed");
        return sendJson(res, 200, toOfferApiView(offer));
      }

      return sendProblem(res, 404, "NOT_FOUND", `Undocumented endpoint: ${pathname}`);
    }

    const safeRel = pathname === "/" ? "index.html" : pathname.replace(/^\/+/, "");
    const targetPath = path.resolve(publicDir, safeRel);
    if (!targetPath.startsWith(path.resolve(publicDir)) || !fs.existsSync(targetPath)) {
      res.writeHead(404);
      res.end("Not found");
      return;
    }
    const ext = path.extname(targetPath);
    res.writeHead(200, { "Content-Type": MIME_TYPES[ext] || "application/octet-stream" });
    fs.createReadStream(targetPath).pipe(res);
  });

  return new Promise((resolve) => {
    server.listen(0, "127.0.0.1", () => {
      const addr = server.address();
      resolve({
        server,
        baseUrl: `http://127.0.0.1:${addr.port}`,
        observedApiCalls,
        close: () => new Promise((done) => server.close(done)),
      });
    });
  });
}

function sendJson(res, status, body) {
  res.writeHead(status, { "Content-Type": "application/json; charset=utf-8" });
  res.end(JSON.stringify(body));
}

function sendProblem(res, status, code, detail) {
  res.writeHead(status, { "Content-Type": "application/problem+json; charset=utf-8" });
  res.end(JSON.stringify({ status, title: code, detail, code }));
}

function readBody(req) {
  return new Promise((resolve, reject) => {
    let buf = "";
    req.on("data", (chunk) => {
      buf += chunk;
    });
    req.on("end", () => resolve(buf));
    req.on("error", reject);
  });
}
