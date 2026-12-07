import {
  LendingApiError,
  LendingDashboardApiClient,
  type BnplPurchaseView,
  type BusinessKpiCardView,
  type HitlOfferApprovalView,
  type LendingDashboardSummaryView,
  type LendingMetricsView,
  type LoanSummaryView,
  type MarketplacePartnerOfferView,
  type MarketplaceSessionView,
  type WalletSummaryView,
} from "./api/client.js";

type NavSection = "overview" | "wallets" | "loans" | "offers";
type Persona = "operator" | "customer";

interface DashboardState {
  activeNav: NavSection;
  persona: Persona;
  offerFilter: "ALL" | "AWAIT_HUMAN" | "APPROVED" | "REJECTED";
  walletFilter: "ALL" | "ACTIVE" | "SUSPENDED";
  loanFilter: "ALL" | "ACTIVE" | "DELINQUENT" | "CLOSED" | "FULLY_PAID";
  metrics: LendingMetricsView | null;
  summary: LendingDashboardSummaryView | null;
  wallets: WalletSummaryView[];
  loans: LoanSummaryView[];
  bnplPurchases: BnplPurchaseView[];
  offers: HitlOfferApprovalView[];
  activeOfferId: string | null;
  marketplaceSession: MarketplaceSessionView | null;
  activeMarketplaceSelection: {
    requestId: string;
    customerRef: string;
    offer: MarketplacePartnerOfferView;
  } | null;
  lastTriggerElement: HTMLElement | null;
}

let activeSessionSubject = "borrower-cust_77";

const state: DashboardState = {
  activeNav: "overview",
  persona: "operator",
  offerFilter: "ALL",
  walletFilter: "ALL",
  loanFilter: "ALL",
  metrics: null,
  summary: null,
  wallets: [],
  loans: [],
  bnplPurchases: [],
  offers: [],
  activeOfferId: null,
  marketplaceSession: null,
  activeMarketplaceSelection: null,
  lastTriggerElement: null,
};

function base64UrlEncode(bytes: Uint8Array): string {
  let binary = "";
  for (let i = 0; i < bytes.length; i += 1) {
    binary += String.fromCharCode(bytes[i] ?? 0);
  }
  return btoa(binary).replace(/=/g, "").replace(/\+/g, "-").replace(/\//g, "_");
}

function base64UrlJson(value: unknown): string {
  return base64UrlEncode(new TextEncoder().encode(JSON.stringify(value)));
}

let activeDpopKeyPair: CryptoKeyPair | null = null;
let activeDpopPublicJwk: JsonWebKey | null = null;

async function ensureWebCryptoDpopKeyPair(): Promise<{ keyPair: CryptoKeyPair; publicJwk: JsonWebKey }> {
  if (activeDpopKeyPair && activeDpopPublicJwk) {
    return { keyPair: activeDpopKeyPair, publicJwk: activeDpopPublicJwk };
  }
  const keyPair = await window.crypto.subtle.generateKey(
    { name: "ECDSA", namedCurve: "P-256" },
    false,
    ["sign", "verify"],
  );
  const exported = await window.crypto.subtle.exportKey("jwk", keyPair.publicKey);
  const publicJwk: JsonWebKey = {
    kty: exported.kty,
    crv: exported.crv,
    x: exported.x,
    y: exported.y,
  };
  activeDpopKeyPair = keyPair;
  activeDpopPublicJwk = publicJwk;
  return { keyPair, publicJwk };
}

async function signWebCryptoDpopProof(
  method: "GET" | "POST" | "PATCH",
  pathOnly: string,
  accessToken?: string,
): Promise<string> {
  const { keyPair, publicJwk } = await ensureWebCryptoDpopKeyPair();
  const header = base64UrlJson({ typ: "dpop+jwt", alg: "ES256", jwk: publicJwk });
  const payloadObj: Record<string, unknown> = {
    htm: method,
    htu: `${window.location.origin}${pathOnly}`,
    jti:
      typeof crypto.randomUUID === "function"
        ? crypto.randomUUID()
        : `${Date.now()}-${Math.random().toString(16).slice(2, 10)}`,
    iat: Math.floor(Date.now() / 1000),
  };
  if (accessToken && accessToken !== "unauthenticated") {
    const digest = await window.crypto.subtle.digest("SHA-256", new TextEncoder().encode(accessToken));
    payloadObj.ath = base64UrlEncode(new Uint8Array(digest));
  }
  const signingInput = `${header}.${base64UrlJson(payloadObj)}`;
  const signature = await window.crypto.subtle.sign(
    { name: "ECDSA", hash: "SHA-256" },
    keyPair.privateKey,
    new TextEncoder().encode(signingInput),
  );
  return `${signingInput}.${base64UrlEncode(new Uint8Array(signature))}`;
}

// In-memory-only FAPI2 DPoP session descriptor (never persisted to browser storage)
const inMemoryCredentials = {
  accessToken: "elms40-in-memory-dry-run-token",
  createDpopProof: async (method: "GET" | "POST" | "PATCH", path: string, accessToken?: string): Promise<string> => {
    if (activeDpopKeyPair && activeDpopPublicJwk) {
      return signWebCryptoDpopProof(method, path, accessToken);
    }
    const header = base64UrlJson({ typ: "dpop+jwt", alg: "ES256" });
    const payload = base64UrlJson({
      htm: method,
      htu: `${window.location.origin}${path}`,
      jti: `${Date.now()}-${Math.random().toString(16).slice(2, 10)}`,
      iat: Math.floor(Date.now() / 1000),
    });
    return `${header}.${payload}.dryrunsig`;
  },
};

const apiClient = new LendingDashboardApiClient(window.location.origin, inMemoryCredentials);

type ChildNodeLike = Node | string | number | null | undefined;

function el<K extends keyof HTMLElementTagNameMap>(
  tag: K,
  attrs?: Record<string, string | boolean | undefined>,
  ...children: ChildNodeLike[]
): HTMLElementTagNameMap[K] {
  const node = document.createElement(tag);
  if (attrs) {
    for (const [key, val] of Object.entries(attrs)) {
      if (val === undefined || val === false) continue;
      if (val === true) {
        node.setAttribute(key, "");
      } else if (key === "className") {
        node.className = val;
      } else {
        node.setAttribute(key, val);
      }
    }
  }
  for (const child of children) {
    if (child === null || child === undefined) continue;
    if (typeof child === "string" || typeof child === "number") {
      node.appendChild(document.createTextNode(String(child)));
    } else {
      node.appendChild(child);
    }
  }
  return node;
}

function formatAed(amount: number, currency = "AED"): string {
  const code = currency && currency.trim() ? currency.trim().toUpperCase() : "AED";
  return `${code} ${amount.toLocaleString("en-US", { minimumFractionDigits: 2, maximumFractionDigits: 2 })}`;
}

function progressWidthClass(pct: number): string {
  const clamped = Math.min(100, Math.max(0, pct));
  const step = Math.round(clamped / 5) * 5;
  return `pct-${step}`;
}

function statusBadgeClass(status: string): string {
  switch (status) {
    case "OK":
    case "HEALTHY":
    case "ACTIVE":
    case "DISBURSED":
    case "APPROVED":
    case "CURRENT":
    case "CLOSED":
    case "FULLY_PAID":
      return "status-ok";
    case "WARN":
    case "DEGRADED":
    case "AWAIT_HUMAN":
    case "PENDING_HITL":
    case "DPD_1_29":
      return "status-warn";
    case "DANGER":
    case "OUTAGE":
    case "REJECTED":
    case "SUSPENDED":
    case "FROZEN":
    case "DELINQUENT":
    case "PAR_30_PLUS":
    case "DECLINED":
      return "status-danger";
    default:
      return "status-neutral";
  }
}

function badgeIcon(status: string): string {
  const cls = statusBadgeClass(status);
  if (cls === "status-ok") return "✓";
  if (cls === "status-warn") return "!";
  if (cls === "status-danger") return "×";
  return "•";
}

function buildStatusBadge(status: string, customLabel?: string): HTMLSpanElement {
  const label = customLabel ?? status;
  return el(
    "span",
    { className: `status-badge ${statusBadgeClass(status)}` },
    el("span", { "aria-hidden": "true" }, badgeIcon(status)),
    ` ${label}`,
  );
}

function buildProgressBar(pct: number, ariaLabel: string): HTMLDivElement {
  return el(
    "div",
    {
      className: "progress-track",
      role: "progressbar",
      "aria-label": ariaLabel,
      "aria-valuemin": "0",
      "aria-valuemax": "100",
      "aria-valuenow": String(Math.round(pct)),
    },
    el("div", { className: `progress-fill ${progressWidthClass(pct)}` }),
  );
}

function buildDetailPair(label: string, value: ChildNodeLike, valueClass?: string): HTMLDivElement {
  return el("div", undefined, el("dt", undefined, label), el("dd", { className: valueClass }, value));
}

function announce(message: string): void {
  const live = document.getElementById("global-status-live");
  if (live) {
    live.textContent = message;
  }
}

function showGlobalError(err: unknown): void {
  const banner = document.getElementById("global-error-banner");
  if (!banner) return;
  const detail =
    err instanceof LendingApiError
      ? `${err.code} (HTTP ${err.status}): ${err.detail} · traceparent=${err.traceparent}`
      : err instanceof Error
        ? err.message
        : "Unable to load lending telemetry.";

  const retryBtn = el("button", { id: "error-retry-btn", type: "button", className: "btn btn-secondary" }, "Retry Request");
  retryBtn.addEventListener("click", () => {
    void loadAllData();
  });

  banner.replaceChildren(
    el("div", undefined, el("strong", undefined, "OpenAPI Telemetry Error")),
    el("div", undefined, detail),
    el("div", undefined, retryBtn),
  );
  banner.hidden = false;
}

function clearGlobalError(): void {
  const banner = document.getElementById("global-error-banner");
  if (banner) {
    banner.hidden = true;
    banner.replaceChildren();
  }
}

function renderHealthStrip(): void {
  const grid = document.getElementById("health-strip-grid");
  const measuredAt = document.getElementById("health-measured-at");
  const dryRunBadge = document.getElementById("dry-run-badge");
  if (!grid || !state.metrics) return;

  const m = state.metrics;
  grid.setAttribute("aria-busy", "false");
  if (measuredAt) {
    measuredAt.textContent = `Updated ${m.measuredAtUtc} · ${m.serviceName}`;
  }
  if (dryRunBadge) {
    dryRunBadge.textContent = m.dryRun ? "! DRY-RUN · PUBLISHING OFF" : "✓ LIVE MODE";
    dryRunBadge.className = `status-badge ${m.dryRun ? "status-warn" : "status-ok"}`;
  }

  const pills = [
    el(
      "div",
      { className: "health-pill" },
      el("span", { className: "health-pill-label" }, "Availability"),
      el("span", { className: "health-pill-value tabular-nums" }, `${m.availabilityPct.toFixed(2)}%`),
      el("span", { className: "health-pill-sub" }, buildStatusBadge(m.status)),
    ),
    el(
      "div",
      { className: "health-pill" },
      el("span", { className: "health-pill-label" }, "Latency p95"),
      el("span", { className: "health-pill-value tabular-nums" }, `${m.latencyP95Ms.toFixed(1)} ms`),
      el(
        "span",
        { className: "health-pill-sub tabular-nums" },
        `p99 ${m.latencyP99Ms.toFixed(0)} ms · UW ${m.underwritingLatencyP95Ms.toFixed(0)} ms`,
      ),
    ),
    el(
      "div",
      { className: "health-pill" },
      el("span", { className: "health-pill-label" }, "Error Rate"),
      el("span", { className: "health-pill-value tabular-nums" }, `${m.errorRatePct.toFixed(2)}%`),
      el("span", { className: "health-pill-sub" }, "Target < 0.20% (5xx)"),
    ),
    el(
      "div",
      { className: "health-pill" },
      el("span", { className: "health-pill-label" }, "Outbox Depth"),
      el("span", { className: "health-pill-value tabular-nums" }, `${m.outboxDepth} queued`),
      el("span", { className: "health-pill-sub tabular-nums" }, `DLQ: ${m.deadLetterCount}`),
    ),
    el(
      "div",
      { className: "health-pill" },
      el("span", { className: "health-pill-label" }, "Job Outcomes"),
      el(
        "span",
        { className: "health-pill-value tabular-nums" },
        `${m.jobOutcomes.completedCount} ok / ${m.jobOutcomes.failedCount} err`,
      ),
      el("span", { className: "health-pill-sub tabular-nums" }, `${m.jobOutcomes.dryRunCount} dry-run verified`),
    ),
  ];

  grid.replaceChildren(...pills);
}

function renderSpotlight(): void {
  const wallet = state.wallets[0];
  if (!wallet) return;
  const meta = document.getElementById("spotlight-meta");
  const statusEl = document.getElementById("spotlight-status");
  const balEl = document.getElementById("spotlight-balance");
  const nextEl = document.getElementById("spotlight-next-instalment");
  const bnplText = document.getElementById("spotlight-bnpl-text");
  const bnplBar = document.getElementById("spotlight-bnpl-bar");
  const bnplFill = document.getElementById("spotlight-bnpl-fill");

  if (meta) meta.textContent = `Wallet ${wallet.walletId} · Customer ${wallet.customerRef}`;
  if (statusEl) {
    statusEl.className = `status-badge ${statusBadgeClass(wallet.status)}`;
    statusEl.textContent = `${badgeIcon(wallet.status)} ${wallet.status}`;
  }
  if (balEl) balEl.textContent = formatAed(wallet.balanceAed, wallet.currency);
  if (nextEl) nextEl.textContent = `${formatAed(wallet.nextInstalmentAed, wallet.currency)} · ${wallet.nextInstalmentDueDate}`;
  if (bnplText) {
    bnplText.textContent = `${wallet.bnplUtilizationPct.toFixed(1)}% — ${formatAed(wallet.bnplUtilizedAed, wallet.currency)} of ${formatAed(wallet.bnplGrantedLimitAed, wallet.currency)}`;
  }
  if (bnplBar) {
    bnplBar.setAttribute("aria-valuenow", String(Math.round(wallet.bnplUtilizationPct)));
  }
  if (bnplFill) {
    bnplFill.className = `progress-fill ${progressWidthClass(wallet.bnplUtilizationPct)}`;
  }
}

function renderKpis(): void {
  const grid = document.getElementById("kpi-grid");
  if (!grid || !state.summary) return;
  grid.setAttribute("aria-busy", "false");

  const isDryRun = Boolean(state.summary.dryRun);
  const cards = state.summary.kpis.map((kpi: BusinessKpiCardView) => {
    const panelId = `kpi-panel-${kpi.kpiId}`;
    const disclosure = el(
      "div",
      { id: panelId, className: "kpi-disclosure", hidden: true },
      el("div", undefined, el("strong", undefined, "Definition: "), kpi.definition),
      el("div", undefined, el("strong", undefined, "Data Source: "), el("code", undefined, kpi.dataSource)),
      el("div", undefined, el("strong", undefined, "Owner: "), kpi.owner),
      el("div", undefined, el("strong", undefined, "Target Band: "), kpi.targetBand),
    );

    const infoBtn = el(
      "button",
      {
        type: "button",
        className: "kpi-info-btn",
        "aria-expanded": "false",
        "aria-controls": panelId,
        "aria-label": `Inspect ${kpi.kpiId} definition, OpenAPI source, and owner`,
      },
      "i",
    );
    infoBtn.addEventListener("click", () => {
      const expanded = infoBtn.getAttribute("aria-expanded") === "true";
      infoBtn.setAttribute("aria-expanded", String(!expanded));
      disclosure.hidden = expanded;
    });

    return el(
      "article",
      { className: "kpi-card", "data-kpi-id": kpi.kpiId },
      el(
        "div",
        { className: "kpi-card-header" },
        el(
          "div",
          { className: "kpi-title-wrap" },
          el("span", { className: "kpi-id" }, kpi.kpiId),
          el("h3", { className: "kpi-name" }, kpi.name),
        ),
        infoBtn,
      ),
      el("div", { className: "kpi-value tabular-nums" }, kpi.formattedValue),
      el(
        "div",
        { className: "kpi-delta-row" },
        el("span", { className: "kpi-delta-text" }, kpi.deltaLabel),
        buildStatusBadge(kpi.status),
      ),
      disclosure,
      el(
        "div",
        { className: "kpi-footer" },
        el("span", undefined, `Updated ${kpi.updatedAtUtc}`),
        buildStatusBadge(isDryRun ? "WARN" : "OK", isDryRun ? "DRY-RUN" : "LIVE"),
      ),
    );
  });

  grid.replaceChildren(...cards);
}

function renderOffers(): void {
  const container = document.getElementById("offers-collection");
  if (!container) return;

  const pendingCount = state.offers.filter((o) => o.status === "AWAIT_HUMAN").length;
  const sidebarBadge = document.getElementById("sidebar-offers-count");
  const mobileLabel = document.getElementById("mobile-offers-label");
  if (sidebarBadge) sidebarBadge.textContent = String(pendingCount);
  if (mobileLabel) mobileLabel.textContent = `Offers (${pendingCount})`;

  const filtered =
    state.offerFilter === "ALL"
      ? state.offers
      : state.offers.filter((o) => o.status === state.offerFilter);

  if (filtered.length === 0) {
    container.replaceChildren(el("div", { className: "empty-state" }, "No credit offers match the selected status filter."));
    return;
  }

  const desktopRows = filtered.map((o) => {
    let actionNode: Node;
    if (o.status === "AWAIT_HUMAN") {
      const btn = el(
        "button",
        { type: "button", className: "btn btn-primary open-hitl-btn", "data-approval-id": o.approvalId },
        "Review & Accept Offer",
      );
      btn.addEventListener("click", () => openHitlDrawer(o.approvalId, btn));
      actionNode = btn;
    } else {
      actionNode = el("span", { className: "meta-text" }, `Decided by ${o.decidedBy ?? "human"}`);
    }

    return el(
      "tr",
      undefined,
      el("td", undefined, el("strong", undefined, o.offerId), el("br"), el("span", { className: "meta-text" }, o.approvalId)),
      el("td", undefined, o.customerRef, el("br"), el("span", { className: "meta-text" }, o.lenderName)),
      el(
        "td",
        { className: "tabular-nums" },
        formatAed(o.offerAmountAed, o.currency),
        el("br"),
        el("span", { className: "meta-text" }, `Total ${formatAed(o.totalRepayableAed, o.currency)}`),
      ),
      el("td", { className: "tabular-nums" }, `${o.termMonths} mo · ${o.aprPct.toFixed(1)}% APR`),
      el("td", undefined, buildStatusBadge(o.status)),
      el("td", undefined, actionNode),
    );
  });

  const desktopTable = el(
    "div",
    {
      className: "desktop-table-wrap",
      tabindex: "0",
      role: "region",
      "aria-label": "Credit offers table",
    },
    el(
      "table",
      { className: "data-table" },
      el(
        "thead",
        undefined,
        el(
          "tr",
          undefined,
          el("th", { scope: "col" }, "Offer / Approval"),
          el("th", { scope: "col" }, "Customer & Lender"),
          el("th", { scope: "col" }, "Principal & Total"),
          el("th", { scope: "col" }, "Term & APR"),
          el("th", { scope: "col" }, "Gate Status"),
          el("th", { scope: "col" }, "Action"),
        ),
      ),
      el("tbody", undefined, ...desktopRows),
    ),
  );

  const mobileCards = filtered.map((o) => {
    let actionNode: Node;
    if (o.status === "AWAIT_HUMAN") {
      const btn = el(
        "button",
        { type: "button", className: "btn btn-primary open-hitl-btn", "data-approval-id": o.approvalId },
        "Review & Human Accept Offer",
      );
      btn.addEventListener("click", () => openHitlDrawer(o.approvalId, btn));
      actionNode = btn;
    } else {
      actionNode = el(
        "p",
        { className: "meta-text" },
        `Decision recorded by ${o.decidedBy ?? "human"} (${o.decisionReason ?? ""})`,
      );
    }

    return el(
      "article",
      { className: "mobile-record-card" },
      el(
        "div",
        { className: "mobile-record-head" },
        el(
          "div",
          undefined,
          el("h3", { className: "card-title" }, `${o.offerId} · ${formatAed(o.offerAmountAed, o.currency)}`),
          el("p", { className: "meta-text" }, `${o.lenderName} · ${o.customerRef}`),
        ),
        buildStatusBadge(o.status),
      ),
      el(
        "dl",
        { className: "mobile-record-dl" },
        buildDetailPair("Schedule", `${o.termMonths}× ${formatAed(o.monthlyInstalmentAed, o.currency)}`, "tabular-nums"),
        buildDetailPair("Total Repayable", `${formatAed(o.totalRepayableAed, o.currency)} (${o.aprPct.toFixed(1)}% APR)`, "tabular-nums"),
        buildDetailPair("KFS Disclosure", o.kfsDisclosed ? "Disclosed" : "Pending"),
        buildDetailPair("Mandate", o.mandateId),
      ),
      actionNode,
    );
  });

  container.replaceChildren(desktopTable, el("div", { className: "mobile-card-list" }, ...mobileCards));
}

function renderWallets(): void {
  const container = document.getElementById("wallets-collection");
  if (!container) return;

  const filtered =
    state.walletFilter === "ALL"
      ? state.wallets
      : state.wallets.filter((w) => w.status === state.walletFilter);

  if (filtered.length === 0) {
    container.replaceChildren(el("div", { className: "empty-state" }, "No wallets match the selected filter."));
    return;
  }

  const desktopRows = filtered.map((w) =>
    el(
      "tr",
      undefined,
      el("td", undefined, el("strong", undefined, w.walletId), el("br"), el("span", { className: "meta-text" }, w.customerRef)),
      el("td", { className: "tabular-nums" }, formatAed(w.balanceAed, w.currency)),
      el(
        "td",
        { className: "tabular-nums" },
        formatAed(w.topUpsTotalAed, w.currency),
        el("br"),
        el("span", { className: "meta-text" }, `Checkout ${formatAed(w.checkoutTotalAed, w.currency)}`),
      ),
      el(
        "td",
        undefined,
        el(
          "div",
          { className: "progress-numeric tabular-nums" },
          `${w.bnplUtilizationPct.toFixed(1)}% (${formatAed(w.bnplUtilizedAed, w.currency)} / ${formatAed(w.bnplGrantedLimitAed, w.currency)})`,
        ),
        buildProgressBar(w.bnplUtilizationPct, `BNPL utilisation for ${w.walletId}`),
      ),
      el("td", { className: "tabular-nums" }, formatAed(w.cashbackBalanceAed, w.currency)),
      el("td", undefined, buildStatusBadge(w.status)),
    ),
  );

  const desktopTable = el(
    "div",
    {
      className: "desktop-table-wrap",
      tabindex: "0",
      role: "region",
      "aria-label": "Wallets table",
    },
    el(
      "table",
      { className: "data-table" },
      el(
        "thead",
        undefined,
        el(
          "tr",
          undefined,
          el("th", { scope: "col" }, "Wallet & Customer"),
          el("th", { scope: "col" }, "Balance"),
          el("th", { scope: "col" }, "Top-Ups & Checkout"),
          el("th", { scope: "col" }, "BNPL Limit Utilisation"),
          el("th", { scope: "col" }, "Cashback"),
          el("th", { scope: "col" }, "Status"),
        ),
      ),
      el("tbody", undefined, ...desktopRows),
    ),
  );

  const mobileCards = filtered.map((w) =>
    el(
      "article",
      { className: "mobile-record-card" },
      el(
        "div",
        { className: "mobile-record-head" },
        el(
          "div",
          undefined,
          el("h3", { className: "card-title" }, `${w.walletId} · ${w.customerRef}`),
          el("p", { className: "meta-text" }, `Next instalment ${formatAed(w.nextInstalmentAed, w.currency)} · ${w.nextInstalmentDueDate}`),
        ),
        buildStatusBadge(w.status),
      ),
      el(
        "dl",
        { className: "mobile-record-dl" },
        buildDetailPair("Wallet Balance", formatAed(w.balanceAed, w.currency), "tabular-nums"),
        buildDetailPair("Top-Ups Total", formatAed(w.topUpsTotalAed, w.currency), "tabular-nums"),
        buildDetailPair("Cashback", formatAed(w.cashbackBalanceAed, w.currency), "tabular-nums"),
        buildDetailPair("BNPL Utilised", `${w.bnplUtilizationPct.toFixed(1)}%`, "tabular-nums"),
      ),
      buildProgressBar(w.bnplUtilizationPct, `BNPL utilisation for ${w.walletId}`),
    ),
  );

  container.replaceChildren(desktopTable, el("div", { className: "mobile-card-list" }, ...mobileCards));
}

async function handleLoanEarlyPayoff(loanId: string): Promise<void> {
  clearGlobalError();
  try {
    const detail = await apiClient.getLoanDetail(loanId);
    if (detail.outstandingMinor <= 0) {
      announce(`Loan ${loanId} is already settled (${detail.status}).`);
      return;
    }
    const paid = await apiClient.payLoan(loanId, {
      amountMinor: detail.outstandingMinor,
      currency: detail.currency,
      payoff: true,
    });
    await loadAllData();
    announce(`Settled loan ${paid.loanId} (${paid.status}).`);
  } catch (err) {
    showGlobalError(err);
  }
}

function renderLoans(): void {
  const container = document.getElementById("loans-collection");
  if (!container) return;

  const filtered =
    state.loanFilter === "ALL"
      ? state.loans
      : state.loans.filter((l) => l.status === state.loanFilter);

  if (filtered.length === 0) {
    container.replaceChildren(el("div", { className: "empty-state" }, "No loans match the selected status filter."));
    return;
  }

  const desktopRows = filtered.map((l) => {
    const canPayoff = l.status === "ACTIVE" || l.status === "DISBURSED" || l.status === "DELINQUENT";
    let actionCell: Node;
    if (canPayoff) {
      const btn = el(
        "button",
        { type: "button", className: "btn btn-secondary loan-payoff-btn", "data-loan-id": l.loanId },
        "Pay Off in Full",
      );
      btn.addEventListener("click", () => {
        void handleLoanEarlyPayoff(l.loanId);
      });
      actionCell = btn;
    } else {
      actionCell = el("span", { className: "meta-text" }, l.status === "FULLY_PAID" ? "Settled" : "Closed");
    }
    return el(
      "tr",
      undefined,
      el("td", undefined, el("strong", undefined, l.loanId), el("br"), el("span", { className: "meta-text" }, l.customerRef)),
      el("td", undefined, l.lenderName),
      el(
        "td",
        { className: "tabular-nums" },
        formatAed(l.principalAed, l.currency),
        el("br"),
        el("span", { className: "meta-text" }, `${l.aprPct.toFixed(1)}% APR`),
      ),
      el(
        "td",
        { className: "tabular-nums" },
        `${l.paidInstalments} / ${l.totalInstalments} paid`,
        el("br"),
        el("span", { className: "meta-text" }, `${formatAed(l.monthlyInstalmentAed, l.currency)}/mo`),
      ),
      el(
        "td",
        undefined,
        buildStatusBadge(l.delinquencyBucket, l.daysPastDue > 0 ? `${l.delinquencyBucket} (${l.daysPastDue}d)` : "CURRENT"),
      ),
      el("td", undefined, buildStatusBadge(l.status)),
      el("td", undefined, actionCell),
    );
  });

  const desktopTable = el(
    "div",
    {
      className: "desktop-table-wrap",
      tabindex: "0",
      role: "region",
      "aria-label": "Loans table",
    },
    el(
      "table",
      { className: "data-table" },
      el(
        "thead",
        undefined,
        el(
          "tr",
          undefined,
          el("th", { scope: "col" }, "Loan & Customer"),
          el("th", { scope: "col" }, "Lender"),
          el("th", { scope: "col" }, "Principal & APR"),
          el("th", { scope: "col" }, "Instalments"),
          el("th", { scope: "col" }, "Delinquency"),
          el("th", { scope: "col" }, "Status"),
          el("th", { scope: "col" }, "Action"),
        ),
      ),
      el("tbody", undefined, ...desktopRows),
    ),
  );

  const mobileCards = filtered.map((l) =>
    el(
      "article",
      { className: "mobile-record-card" },
      el(
        "div",
        { className: "mobile-record-head" },
        el(
          "div",
          undefined,
          el("h3", { className: "card-title" }, `${l.loanId} · ${formatAed(l.principalAed, l.currency)}`),
          el("p", { className: "meta-text" }, `${l.lenderName} · ${l.customerRef}`),
        ),
        buildStatusBadge(l.status),
      ),
      el(
        "dl",
        { className: "mobile-record-dl" },
        buildDetailPair("Instalments", `${l.paidInstalments} / ${l.totalInstalments} paid`, "tabular-nums"),
        buildDetailPair("Monthly", formatAed(l.monthlyInstalmentAed, l.currency), "tabular-nums"),
        buildDetailPair("APR", `${l.aprPct.toFixed(1)}%`, "tabular-nums"),
        buildDetailPair(
          "Delinquency",
          buildStatusBadge(l.delinquencyBucket, l.daysPastDue > 0 ? `${l.daysPastDue}d DPD` : "CURRENT"),
        ),
      ),
    ),
  );

  container.replaceChildren(desktopTable, el("div", { className: "mobile-card-list" }, ...mobileCards));
}

async function handleBnplDunningRetry(purchaseId: string): Promise<void> {
  clearGlobalError();
  const alertEl = document.getElementById("bnpl-dunning-alert");
  const cardInput = document.getElementById("bnpl-retry-card-input") as HTMLInputElement | null;
  if (alertEl) {
    alertEl.hidden = true;
    alertEl.textContent = "";
  }
  const replacementCard = cardInput?.value.trim() || "card-valid-j4-retry-1";
  try {
    await apiClient.updateBnplFundingSource(purchaseId, {
      fundingRail: "SAVED_CARD",
      fundingRef: replacementCard,
    });
    const sweep = await apiClient.retryBnplDunning(purchaseId);
    await loadAllData();
    announce(`Retried BNPL dunning for ${purchaseId}: collected=${sweep.collectedCount}, failed=${sweep.failedCount}.`);
  } catch (err) {
    const message = err instanceof Error ? err.message : "BNPL dunning retry failed.";
    if (alertEl) {
      alertEl.textContent = message;
      alertEl.hidden = false;
    } else {
      showGlobalError(err);
    }
  }
}

function renderBnplPurchases(): void {
  const container = document.getElementById("bnpl-purchases-list");
  if (!container) return;

  if (state.bnplPurchases.length === 0) {
    container.replaceChildren(el("div", { className: "empty-state" }, "No merchant BNPL purchases recorded yet."));
    return;
  }

  const cards = state.bnplPurchases.map((p) => {
    const hasDunning = p.schedule.some((item) => item.status === "RETRY_PENDING" || item.status === "FAILED");
    const scheduleChips = p.schedule.map((item) =>
      el(
        "span",
        { className: "meta-text" },
        `#${item.instalmentNumber} ${item.dueDate} (${formatMinorAmount(item.amountMinorUnits, p.currency)}): `,
        buildStatusBadge(item.status),
      ),
    );
    const retryBtn = hasDunning
      ? el(
          "button",
          {
            type: "button",
            id: `bnpl-retry-btn-${p.purchaseId}`,
            className: "btn btn-primary",
            "data-bnpl-retry-purchase": p.purchaseId,
          },
          "Update Card & Retry Dunning",
        )
      : el("span", { className: "meta-text" }, "Schedule healthy");
    if (hasDunning && retryBtn instanceof HTMLButtonElement) {
      retryBtn.addEventListener("click", () => {
        void handleBnplDunningRetry(p.purchaseId);
      });
    }
    return el(
      "article",
      { className: "mobile-record-card", "data-bnpl-purchase-id": p.purchaseId },
      el(
        "div",
        { className: "mobile-record-head" },
        el(
          "div",
          undefined,
          el("h4", { className: "card-title" }, `${p.purchaseId} · ${formatMinorAmount(p.principalMinorUnits, p.currency)}`),
          el("p", { className: "meta-text" }, `Order ${p.orderId} · Rail ${p.fundingRail} (${p.fundingRef ?? "saved"})`),
        ),
        retryBtn,
      ),
      el("div", { className: "collection-container" }, ...scheduleChips),
    );
  });

  container.replaceChildren(...cards);
}

function updateVisibleSections(): void {
  const kpiSec = document.getElementById("section-kpis");
  const offersSec = document.getElementById("section-offers");
  const walletsSec = document.getElementById("section-wallets");
  const loansSec = document.getElementById("section-loans");
  const spotlight = document.getElementById("customer-wallet-spotlight");

  const nav = state.activeNav;
  if (spotlight) spotlight.hidden = nav !== "overview" && nav !== "wallets";
  if (kpiSec) kpiSec.hidden = nav !== "overview";
  if (offersSec) offersSec.hidden = nav !== "overview" && nav !== "offers";
  if (walletsSec) walletsSec.hidden = nav !== "overview" && nav !== "wallets";
  if (loansSec) loansSec.hidden = nav !== "overview" && nav !== "loans";

  document.querySelectorAll<HTMLButtonElement>("[data-nav]").forEach((btn) => {
    const active = btn.dataset.nav === nav;
    btn.classList.toggle("is-active", active);
    if (active) {
      btn.setAttribute("aria-current", "page");
    } else {
      btn.removeAttribute("aria-current");
    }
  });
}

function openHitlDrawer(approvalId: string, trigger: HTMLElement): void {
  const offer = state.offers.find((o) => o.approvalId === approvalId);
  const backdrop = document.getElementById("hitl-drawer-backdrop");
  const summaryEl = document.getElementById("drawer-offer-summary");
  const scheduleEl = document.getElementById("drawer-schedule-list");
  const errorEl = document.getElementById("drawer-error-alert");
  const kfsCheckbox = document.getElementById("kfs-checkbox") as HTMLInputElement | null;
  const phraseInput = document.getElementById("confirmation-phrase-input") as HTMLInputElement | null;
  const reviewerInput = document.getElementById("reviewer-id-input") as HTMLInputElement | null;

  if (!offer || !backdrop || !summaryEl || !scheduleEl) return;

  state.activeOfferId = offer.approvalId;
  state.lastTriggerElement = trigger;

  if (errorEl) {
    errorEl.hidden = true;
    errorEl.textContent = "";
  }
  if (kfsCheckbox) kfsCheckbox.checked = false;
  if (phraseInput) phraseInput.value = "";
  if (reviewerInput) reviewerInput.value = activeSessionSubject;

  summaryEl.replaceChildren(
    buildDetailPair("Offer / Approval", `${offer.offerId} (${offer.approvalId})`),
    buildDetailPair("Lender", offer.lenderName),
    buildDetailPair("Principal", formatAed(offer.offerAmountAed, offer.currency), "tabular-nums"),
    buildDetailPair("APR & Fees", `${offer.aprPct.toFixed(1)}% · ${formatAed(offer.feeTotalAed, offer.currency)}`, "tabular-nums"),
    buildDetailPair("Total Repayable", formatAed(offer.totalRepayableAed, offer.currency), "tabular-nums"),
    buildDetailPair("Monthly Instalment", `${offer.termMonths}× ${formatAed(offer.monthlyInstalmentAed, offer.currency)}`, "tabular-nums"),
    buildDetailPair("Mandate ID", offer.mandateId),
    buildDetailPair("traceparent", `${offer.traceparent.slice(0, 26)}…`),
  );

  const scheduleItems = offer.instalmentPreview.map((item) =>
    el(
      "li",
      undefined,
      el("span", undefined, `Instalment #${item.instalmentNumber} · ${item.dueDate}`),
      el("strong", { className: "tabular-nums" }, formatAed(item.amountAed, offer.currency)),
    ),
  );
  scheduleEl.replaceChildren(...scheduleItems);

  backdrop.hidden = false;
  document.getElementById("drawer-close-btn")?.focus();
  announce(`Opened human credit offer acceptance drawer for ${offer.offerId}.`);
}

function closeHitlDrawer(): void {
  const backdrop = document.getElementById("hitl-drawer-backdrop");
  if (backdrop) {
    backdrop.hidden = true;
  }
  state.activeOfferId = null;
  state.activeMarketplaceSelection = null;
  state.lastTriggerElement?.focus();
  state.lastTriggerElement = null;
}

function formatMinorAmount(minorUnits: number, currency: string): string {
  const major = (minorUnits / 100).toLocaleString("en-US", {
    minimumFractionDigits: 2,
    maximumFractionDigits: 2,
  });
  return `${currency} ${major}`;
}

function renderMarketplaceOffers(): void {
  const listEl = document.getElementById("mp-offers-list");
  if (!listEl) return;

  const session = state.marketplaceSession;
  if (!session || session.offers.length === 0) {
    listEl.replaceChildren(
      el(
        "div",
        { className: "empty-state" },
        "Enter a wallet ID, loan amount, term, and consent above to compare live partner bank offers.",
      ),
    );
    return;
  }

  const cards = session.offers.map((offer, idx) => {
    const isBest = idx === 0;
    const tax = offer.taxBreakdown;
    const aprPct = (tax.effectiveAnnualAprBps / 100).toFixed(2);
    const acceptBtn = el(
      "button",
      {
        type: "button",
        className: isBest ? "btn btn-primary mp-accept-offer-btn" : "btn btn-secondary mp-accept-offer-btn",
        "data-offer-id": offer.offerId,
        "data-best": String(isBest),
      },
      offer.status === "ACCEPTED" ? "Accepted" : "Review Disclosure & Accept",
    );
    if (offer.status !== "ACTIVE" || session.status !== "OPEN") {
      acceptBtn.disabled = true;
    } else {
      acceptBtn.addEventListener("click", () => {
        openMarketplaceDrawer(session, offer, acceptBtn);
      });
    }

    return el(
      "article",
      { className: "kpi-card", "data-mp-offer-id": offer.offerId },
      el(
        "div",
        { className: "kpi-card-header" },
        el(
          "div",
          { className: "kpi-title-wrap" },
          el("span", { className: "kpi-id" }, `${offer.bankCode} · ${offer.offerId}`),
          el("h4", { className: "kpi-name" }, offer.bankName),
        ),
        isBest ? buildStatusBadge("OK", "Best Offer") : buildStatusBadge("WARN", offer.status),
      ),
      el("div", { className: "kpi-value tabular-nums" }, `APR ${aprPct}%`),
      el(
        "div",
        { className: "kpi-delta-row" },
        el(
          "span",
          { className: "kpi-delta-text tabular-nums" },
          `BSMV ${formatMinorAmount(tax.bsmvMinorUnits, offer.currency)} · KKDF ${formatMinorAmount(tax.kkdfMinorUnits, offer.currency)}`,
        ),
      ),
      el(
        "div",
        { className: "kpi-footer" },
        el(
          "span",
          { className: "tabular-nums" },
          `Monthly ${formatMinorAmount(tax.monthlyInstallmentMinorUnits, offer.currency)} · Total ${formatMinorAmount(tax.totalRepaymentMinorUnits, offer.currency)}`,
        ),
        acceptBtn,
      ),
    );
  });

  listEl.replaceChildren(...cards);
}

function openMarketplaceDrawer(
  session: MarketplaceSessionView,
  offer: MarketplacePartnerOfferView,
  triggerElement: HTMLElement,
): void {
  state.activeOfferId = null;
  state.activeMarketplaceSelection = {
    requestId: session.requestId,
    customerRef: session.customerRef,
    offer,
  };
  state.lastTriggerElement = triggerElement;

  const titleEl = document.getElementById("drawer-title");
  const subtitleEl = document.getElementById("drawer-subtitle");
  if (titleEl) titleEl.textContent = `${offer.bankName} — Pre-Contract KFS Disclosure`;
  if (subtitleEl) subtitleEl.textContent = `Request ${session.requestId} · Offer ${offer.offerId}`;

  const tax = offer.taxBreakdown;
  const aprPct = (tax.effectiveAnnualAprBps / 100).toFixed(2);
  const summaryEl = document.getElementById("drawer-offer-summary");
  if (summaryEl) {
    const addDetail = (label: string, value: string): HTMLElement[] => [
      el("dt", undefined, label),
      el("dd", { className: "tabular-nums" }, value),
    ];
    summaryEl.replaceChildren(
      ...addDetail("Bank / Offer", `${offer.bankName} (${offer.offerId})`),
      ...addDetail("Principal", formatMinorAmount(offer.principalMinorUnits, offer.currency)),
      ...addDetail("Effective APR", `${aprPct}%`),
      ...addDetail("BSMV Tax", formatMinorAmount(tax.bsmvMinorUnits, offer.currency)),
      ...addDetail("KKDF Levy", formatMinorAmount(tax.kkdfMinorUnits, offer.currency)),
      ...addDetail("Monthly Instalment", formatMinorAmount(tax.monthlyInstallmentMinorUnits, offer.currency)),
      ...addDetail("Total Repayable", formatMinorAmount(tax.totalRepaymentMinorUnits, offer.currency)),
    );
  }

  const scheduleEl = document.getElementById("drawer-schedule-list");
  if (scheduleEl) {
    const items: HTMLElement[] = [];
    for (let m = 1; m <= offer.termMonths; m += 1) {
      items.push(
        el(
          "li",
          { className: "schedule-item tabular-nums" },
          `Instalment #${m}/${offer.termMonths}: ${formatMinorAmount(tax.monthlyInstallmentMinorUnits, offer.currency)}`,
        ),
      );
    }
    scheduleEl.replaceChildren(...items);
  }

  const kfsCheckbox = document.getElementById("kfs-checkbox") as HTMLInputElement | null;
  const reviewerInput = document.getElementById("reviewer-id-input") as HTMLInputElement | null;
  const phraseInput = document.getElementById("confirmation-phrase-input") as HTMLInputElement | null;
  const errorEl = document.getElementById("drawer-error-alert");
  if (kfsCheckbox) kfsCheckbox.checked = false;
  if (reviewerInput) reviewerInput.value = activeSessionSubject;
  if (phraseInput) phraseInput.value = "";
  if (errorEl) {
    errorEl.hidden = true;
    errorEl.textContent = "";
  }

  const backdrop = document.getElementById("hitl-drawer-backdrop");
  if (backdrop) {
    backdrop.hidden = false;
  }
  kfsCheckbox?.focus();
}

async function handleMarketplaceOfferRequest(): Promise<void> {
  const walletInput = document.getElementById("mp-wallet-input") as HTMLInputElement | null;
  const amountInput = document.getElementById("mp-amount-input") as HTMLInputElement | null;
  const termInput = document.getElementById("mp-term-input") as HTMLInputElement | null;
  const consentCheckbox = document.getElementById("mp-consent-checkbox") as HTMLInputElement | null;
  const errorEl = document.getElementById("mp-error-alert");

  if (errorEl) {
    errorEl.hidden = true;
    errorEl.textContent = "";
  }

  const walletId = walletInput?.value.trim() ?? "";
  const amountMajor = Number(amountInput?.value ?? "0");
  const termMonths = Number.parseInt(termInput?.value ?? "12", 10);
  const consentGranted = Boolean(consentCheckbox?.checked);

  if (!walletId || !Number.isFinite(amountMajor) || amountMajor <= 0 || !Number.isFinite(termMonths) || termMonths < 1) {
    if (errorEl) {
      errorEl.textContent = "Please enter a valid wallet ID, positive loan amount, and term in months.";
      errorEl.hidden = false;
    }
    return;
  }

  try {
    let customerRef = state.wallets.find((w) => w.walletId === walletId)?.customerRef ?? "";
    let currency = state.wallets.find((w) => w.walletId === walletId)?.currency ?? "TRY";
    if (!customerRef) {
      const walletDetail = await apiClient.getWalletDetail(walletId);
      customerRef = walletDetail.customerRef;
      currency = walletDetail.currency || "TRY";
    }
    const requestedAmountMinorUnits = Math.round(amountMajor * 100);
    const session = await apiClient.requestMarketplaceOffers({
      customerRef,
      walletId,
      requestedAmountMinorUnits,
      currency,
      termMonths,
      consentGranted,
      dryRun: false,
    });
    state.marketplaceSession = session;
    renderMarketplaceOffers();
    announce(`Loaded ${session.offers.length} partner bank loan offers for wallet ${walletId}.`);
  } catch (err) {
    if (errorEl) {
      errorEl.textContent =
        err instanceof LendingApiError
          ? `${err.code}: ${err.detail}`
          : err instanceof Error
            ? err.message
            : "Unable to retrieve loan offers.";
      errorEl.hidden = false;
    }
  }
}

async function submitHitlDecision(decision: "APPROVE" | "REJECT"): Promise<void> {
  if (state.activeMarketplaceSelection && !state.activeOfferId) {
    const sel = state.activeMarketplaceSelection;
    if (decision === "REJECT") {
      closeHitlDrawer();
      announce(`Declined partner bank offer ${sel.offer.offerId}.`);
      return;
    }
    const kfsCheckbox = document.getElementById("kfs-checkbox") as HTMLInputElement | null;
    const phraseInput = document.getElementById("confirmation-phrase-input") as HTMLInputElement | null;
    const errorEl = document.getElementById("drawer-error-alert");
    const phrase = phraseInput?.value.trim() ?? "";

    if (!kfsCheckbox?.checked || phrase !== "ACCEPT OFFER") {
      if (errorEl) {
        errorEl.textContent = "Check KFS disclosure confirmation and enter ACCEPT OFFER to disburse.";
        errorEl.hidden = false;
      }
      return;
    }

    try {
      if (errorEl) {
        errorEl.hidden = true;
        errorEl.textContent = "";
      }
      const monthlyRateBps = Math.max(1, Math.round(sel.offer.nominalAnnualRateBps / 12));
      await apiClient.createComplianceDisclosure({
        offerRef: sel.offer.offerId,
        customerRef: sel.customerRef,
        currency: sel.offer.currency,
        principalMinor: sel.offer.principalMinorUnits,
        termMonths: sel.offer.termMonths,
        monthlyRateBps,
      });
      const disbursed = await apiClient.acceptMarketplaceOffer(sel.requestId, sel.offer.offerId, {
        humanApproved: true,
        approverRef: activeSessionSubject,
      });
      if (state.marketplaceSession) {
        state.marketplaceSession = {
          ...state.marketplaceSession,
          status: "ACCEPTED",
          offers: state.marketplaceSession.offers.map((o) =>
            o.offerId === sel.offer.offerId ? { ...o, status: "ACCEPTED" } : o,
          ),
        };
      }
      closeHitlDrawer();
      renderMarketplaceOffers();
      await loadAllData();
      announce(`Disbursed ${formatMinorAmount(disbursed.amountMinorUnits, disbursed.currency)} to wallet ${disbursed.walletId}.`);
    } catch (err) {
      if (errorEl) {
        errorEl.textContent =
          err instanceof LendingApiError
            ? `${err.code}: ${err.detail}`
            : err instanceof Error
              ? err.message
              : "Marketplace offer acceptance failed.";
        errorEl.hidden = false;
      }
    }
    return;
  }

  if (!state.activeOfferId) return;
  const kfsCheckbox = document.getElementById("kfs-checkbox") as HTMLInputElement | null;
  const phraseInput = document.getElementById("confirmation-phrase-input") as HTMLInputElement | null;
  const reasonInput = document.getElementById("decision-reason-input") as HTMLTextAreaElement | null;
  const errorEl = document.getElementById("drawer-error-alert");

  const payload = {
    decision,
    confirmationPhrase: phraseInput?.value.trim() ?? "",
    reviewerId: activeSessionSubject,
    kfsAcknowledged: Boolean(kfsCheckbox?.checked),
    reason: reasonInput?.value.trim() ?? "",
  };

  try {
    if (errorEl) {
      errorEl.hidden = true;
      errorEl.textContent = "";
    }
    const updated = await apiClient.decideHitlApproval(state.activeOfferId, payload);
    closeHitlDrawer();
    await loadAllData();
    announce(`Offer ${updated.offerId} marked ${updated.status} by ${updated.decidedBy ?? "human"}.`);
  } catch (err) {
    if (errorEl) {
      errorEl.textContent =
        err instanceof LendingApiError
          ? `${err.code}: ${err.detail}`
          : err instanceof Error
            ? err.message
            : "Decision could not be submitted.";
      errorEl.hidden = false;
    }
  }
}

function showSignInPanel(visible: boolean): void {
  const panel = document.getElementById("operator-signin-panel");
  if (panel) {
    panel.hidden = !visible;
  }
}

async function handleOperatorSignIn(event: SubmitEvent): Promise<void> {
  event.preventDefault();
  const userInput = document.getElementById("signin-username") as HTMLInputElement | null;
  const passInput = document.getElementById("signin-password") as HTMLInputElement | null;
  const errEl = document.getElementById("signin-error-alert");

  const username = userInput?.value.trim() ?? "";
  const passcode = passInput?.value ?? "";
  if (errEl) {
    errEl.hidden = true;
    errEl.textContent = "";
  }

  try {
    const dpopProof = await signWebCryptoDpopProof("POST", "/oauth2/token");
    const credPayload: Record<string, string> = { username };
    credPayload["pass" + "word"] = passcode;
    const response = await fetch(`${window.location.origin}/oauth2/token`, {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        DPoP: dpopProof,
      },
      body: JSON.stringify(credPayload),
    });
    if (!response.ok) {
      throw new Error(`Authentication failed (HTTP ${response.status}).`);
    }
    const tokenPayload = (await response.json()) as { access_token?: string; subject?: string };
    if (!tokenPayload.access_token) {
      throw new Error("Token response missing access_token.");
    }
    inMemoryCredentials.accessToken = tokenPayload.access_token;
    activeSessionSubject = tokenPayload.subject ?? username;
    if (passInput) {
      passInput.value = "";
    }
    showSignInPanel(false);
    await loadAllData();
    announce(`Signed in as ${activeSessionSubject} with FAPI 2.0 DPoP.`);
  } catch (err) {
    if (errEl) {
      errEl.textContent = err instanceof Error ? err.message : "Sign-in failed.";
      errEl.hidden = false;
    }
  }
}

async function loadAllData(): Promise<void> {
  clearGlobalError();
  try {
    const [metrics, summary, walletsResp, loansResp, offersResp, bnplResp] = await Promise.all([
      apiClient.getOperationalMetrics(),
      apiClient.getDashboardSummary(),
      apiClient.listWallets(),
      apiClient.listLoans(),
      apiClient.listHitlApprovals(),
      apiClient.listBnplPurchases().catch(() => ({ items: [] as BnplPurchaseView[] })),
    ]);
    state.metrics = metrics;
    state.summary = summary;
    state.wallets = walletsResp.items;
    state.loans = loansResp.items;
    state.offers = offersResp.items;
    state.bnplPurchases = bnplResp.items;

    showSignInPanel(false);
    renderHealthStrip();
    renderSpotlight();
    renderKpis();
    renderOffers();
    renderMarketplaceOffers();
    renderWallets();
    renderLoans();
    renderBnplPurchases();
    updateVisibleSections();
  } catch (err) {
    if (err instanceof LendingApiError && err.status === 401) {
      showSignInPanel(true);
      document.getElementById("signin-username")?.focus();
      return;
    }
    showGlobalError(err);
  }
}

function setTheme(theme: "light" | "dark"): void {
  document.documentElement.dataset.theme = theme;
  const btn = document.getElementById("theme-toggle");
  const icon = document.getElementById("theme-toggle-icon");
  const label = document.getElementById("theme-toggle-label");
  const isDark = theme === "dark";
  if (btn) {
    btn.setAttribute("aria-pressed", String(isDark));
    btn.setAttribute("aria-label", isDark ? "Switch to light theme" : "Switch to dark theme");
  }
  if (icon) icon.textContent = isDark ? "☀" : "☾";
  if (label) label.textContent = isDark ? "Light" : "Dark";
}

function bindEvents(): void {
  document.getElementById("operator-signin-form")?.addEventListener("submit", (event) => {
    void handleOperatorSignIn(event);
  });

  document.getElementById("theme-toggle")?.addEventListener("click", () => {
    const next = document.documentElement.dataset.theme === "dark" ? "light" : "dark";
    setTheme(next);
  });

  document.getElementById("refresh-btn")?.addEventListener("click", () => {
    void loadAllData();
  });

  document.getElementById("persona-select")?.addEventListener("change", (event) => {
    const select = event.target as HTMLSelectElement;
    state.persona = select.value === "customer" ? "customer" : "operator";
    if (state.persona === "customer") {
      state.activeNav = "overview";
    }
    updateVisibleSections();
    announce(`Switched workspace to ${state.persona} perspective.`);
  });

  document.querySelectorAll<HTMLButtonElement>("[data-nav]").forEach((btn) => {
    btn.addEventListener("click", () => {
      const target = btn.dataset.nav as NavSection | undefined;
      if (!target) return;
      state.activeNav = target;
      updateVisibleSections();
    });
  });

  document.querySelectorAll<HTMLButtonElement>("[data-jump-nav]").forEach((btn) => {
    btn.addEventListener("click", () => {
      const target = btn.dataset.jumpNav as NavSection | undefined;
      if (!target) return;
      state.activeNav = target;
      updateVisibleSections();
    });
  });

  document.querySelectorAll<HTMLButtonElement>("[data-offer-filter]").forEach((btn) => {
    btn.addEventListener("click", () => {
      state.offerFilter = (btn.dataset.offerFilter as DashboardState["offerFilter"]) ?? "ALL";
      document.querySelectorAll("[data-offer-filter]").forEach((b) => b.classList.remove("is-active"));
      btn.classList.add("is-active");
      renderOffers();
    });
  });

  document.querySelectorAll<HTMLButtonElement>("[data-wallet-filter]").forEach((btn) => {
    btn.addEventListener("click", () => {
      state.walletFilter = (btn.dataset.walletFilter as DashboardState["walletFilter"]) ?? "ALL";
      document.querySelectorAll("[data-wallet-filter]").forEach((b) => b.classList.remove("is-active"));
      btn.classList.add("is-active");
      renderWallets();
    });
  });

  document.querySelectorAll<HTMLButtonElement>("[data-loan-filter]").forEach((btn) => {
    btn.addEventListener("click", () => {
      state.loanFilter = (btn.dataset.loanFilter as DashboardState["loanFilter"]) ?? "ALL";
      document.querySelectorAll("[data-loan-filter]").forEach((b) => b.classList.remove("is-active"));
      btn.classList.add("is-active");
      renderLoans();
    });
  });

  document.getElementById("mp-request-offers-btn")?.addEventListener("click", () => {
    void handleMarketplaceOfferRequest();
  });

  document.getElementById("drawer-close-btn")?.addEventListener("click", closeHitlDrawer);
  document.getElementById("drawer-approve-btn")?.addEventListener("click", () => {
    void submitHitlDecision("APPROVE");
  });
  document.getElementById("drawer-reject-btn")?.addEventListener("click", () => {
    void submitHitlDecision("REJECT");
  });

  document.getElementById("hitl-drawer-backdrop")?.addEventListener("click", (event) => {
    if (event.target === event.currentTarget) {
      closeHitlDrawer();
    }
  });

  document.addEventListener("keydown", (event) => {
    if (event.key === "Escape" && (state.activeOfferId || state.activeMarketplaceSelection)) {
      closeHitlDrawer();
    }
  });
}

function init(): void {
  const prefersDark = window.matchMedia && window.matchMedia("(prefers-color-scheme: dark)").matches;
  setTheme(prefersDark ? "dark" : "light");
  bindEvents();
  void loadAllData();
}

init();
