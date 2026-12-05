import {
  LendingApiError,
  LendingDashboardApiClient,
  type BusinessKpiCardView,
  type HitlOfferApprovalView,
  type LendingDashboardSummaryView,
  type LendingMetricsView,
  type LoanSummaryView,
  type WalletSummaryView,
} from "./api/client.js";

type NavSection = "overview" | "wallets" | "loans" | "offers";
type Persona = "operator" | "customer";

interface DashboardState {
  activeNav: NavSection;
  persona: Persona;
  offerFilter: "ALL" | "AWAIT_HUMAN" | "APPROVED" | "REJECTED";
  walletFilter: "ALL" | "ACTIVE" | "SUSPENDED";
  loanFilter: "ALL" | "ACTIVE" | "DELINQUENT" | "CLOSED";
  metrics: LendingMetricsView | null;
  summary: LendingDashboardSummaryView | null;
  wallets: WalletSummaryView[];
  loans: LoanSummaryView[];
  offers: HitlOfferApprovalView[];
  activeOfferId: string | null;
  lastTriggerElement: HTMLElement | null;
}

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
  offers: [],
  activeOfferId: null,
  lastTriggerElement: null,
};

// In-memory-only FAPI2 DPoP session descriptor (never persisted to browser storage)
const inMemoryCredentials = {
  accessToken: "elms40-in-memory-dry-run-token",
  createDpopProof: (method: "GET" | "POST", path: string): string => {
    const header = btoa(JSON.stringify({ typ: "dpop+jwt", alg: "ES256" }))
      .replace(/=/g, "")
      .replace(/\+/g, "-")
      .replace(/\//g, "_");
    const payload = btoa(
      JSON.stringify({
        htm: method,
        htu: `${window.location.origin}${path}`,
        jti: `${Date.now()}-${Math.random().toString(16).slice(2, 10)}`,
        iat: Math.floor(Date.now() / 1000),
      }),
    )
      .replace(/=/g, "")
      .replace(/\+/g, "-")
      .replace(/\//g, "_");
    return `${header}.${payload}.dryrunsig`;
  },
};

const apiClient = new LendingDashboardApiClient(window.location.origin, inMemoryCredentials);

function formatAed(amount: number): string {
  return `AED ${amount.toLocaleString("en-US", { minimumFractionDigits: 2, maximumFractionDigits: 2 })}`;
}

function escapeHtml(raw: string): string {
  return raw
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;")
    .replace(/'/g, "&#39;");
}

function statusBadgeClass(status: string): string {
  switch (status) {
    case "OK":
    case "HEALTHY":
    case "ACTIVE":
    case "APPROVED":
    case "CURRENT":
    case "CLOSED":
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
    case "DELINQUENT":
    case "PAR_30_PLUS":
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

function renderStatusBadge(status: string, customLabel?: string): string {
  const label = customLabel ?? status;
  return `<span class="status-badge ${statusBadgeClass(status)}"><span aria-hidden="true">${badgeIcon(status)}</span> ${escapeHtml(label)}</span>`;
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
  banner.innerHTML = `
    <div><strong>OpenAPI Telemetry Error</strong></div>
    <div>${escapeHtml(detail)}</div>
    <div><button id="error-retry-btn" type="button" class="btn btn-secondary">Retry Request</button></div>
  `;
  banner.hidden = false;
  document.getElementById("error-retry-btn")?.addEventListener("click", () => {
    void loadAllData();
  });
}

function clearGlobalError(): void {
  const banner = document.getElementById("global-error-banner");
  if (banner) {
    banner.hidden = true;
    banner.innerHTML = "";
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

  grid.innerHTML = `
    <div class="health-pill">
      <span class="health-pill-label">Availability</span>
      <span class="health-pill-value tabular-nums">${m.availabilityPct.toFixed(2)}%</span>
      <span class="health-pill-sub">${renderStatusBadge(m.status)}</span>
    </div>
    <div class="health-pill">
      <span class="health-pill-label">Latency p95</span>
      <span class="health-pill-value tabular-nums">${m.latencyP95Ms.toFixed(1)} ms</span>
      <span class="health-pill-sub tabular-nums">p99 ${m.latencyP99Ms.toFixed(0)} ms · UW ${m.underwritingLatencyP95Ms.toFixed(0)} ms</span>
    </div>
    <div class="health-pill">
      <span class="health-pill-label">Error Rate</span>
      <span class="health-pill-value tabular-nums">${m.errorRatePct.toFixed(2)}%</span>
      <span class="health-pill-sub">Target &lt; 0.20% (5xx)</span>
    </div>
    <div class="health-pill">
      <span class="health-pill-label">Outbox Depth</span>
      <span class="health-pill-value tabular-nums">${m.outboxDepth} queued</span>
      <span class="health-pill-sub tabular-nums">DLQ: ${m.deadLetterCount}</span>
    </div>
    <div class="health-pill">
      <span class="health-pill-label">Job Outcomes</span>
      <span class="health-pill-value tabular-nums">${m.jobOutcomes.completedCount} ok / ${m.jobOutcomes.failedCount} err</span>
      <span class="health-pill-sub tabular-nums">${m.jobOutcomes.dryRunCount} dry-run verified</span>
    </div>
  `;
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
  if (balEl) balEl.textContent = formatAed(wallet.balanceAed);
  if (nextEl) nextEl.textContent = `${formatAed(wallet.nextInstalmentAed)} · ${wallet.nextInstalmentDueDate}`;
  if (bnplText) {
    bnplText.textContent = `${wallet.bnplUtilizationPct.toFixed(1)}% — ${formatAed(wallet.bnplUtilizedAed)} of ${formatAed(wallet.bnplGrantedLimitAed)}`;
  }
  if (bnplBar) {
    bnplBar.setAttribute("aria-valuenow", String(Math.round(wallet.bnplUtilizationPct)));
  }
  if (bnplFill) {
    bnplFill.style.width = `${Math.min(100, Math.max(0, wallet.bnplUtilizationPct))}%`;
  }
}

function renderKpis(): void {
  const grid = document.getElementById("kpi-grid");
  if (!grid || !state.summary) return;
  grid.setAttribute("aria-busy", "false");

  const cards = state.summary.kpis
    .map((kpi: BusinessKpiCardView) => {
      const panelId = `kpi-panel-${kpi.kpiId}`;
      return `
        <article class="kpi-card" data-kpi-id="${escapeHtml(kpi.kpiId)}">
          <div class="kpi-card-header">
            <div class="kpi-title-wrap">
              <span class="kpi-id">${escapeHtml(kpi.kpiId)}</span>
              <h3 class="kpi-name">${escapeHtml(kpi.name)}</h3>
            </div>
            <button
              type="button"
              class="kpi-info-btn"
              aria-expanded="false"
              aria-controls="${escapeHtml(panelId)}"
              aria-label="Inspect ${escapeHtml(kpi.kpiId)} definition, OpenAPI source, and owner"
            >i</button>
          </div>
          <div class="kpi-value tabular-nums">${escapeHtml(kpi.formattedValue)}</div>
          <div class="kpi-delta-row">
            <span class="kpi-delta-text">${escapeHtml(kpi.deltaLabel)}</span>
            ${renderStatusBadge(kpi.status)}
          </div>
          <div id="${escapeHtml(panelId)}" class="kpi-disclosure" hidden>
            <div><strong>Definition:</strong> ${escapeHtml(kpi.definition)}</div>
            <div><strong>Data Source:</strong> <code>${escapeHtml(kpi.dataSource)}</code></div>
            <div><strong>Owner:</strong> ${escapeHtml(kpi.owner)}</div>
            <div><strong>Target Band:</strong> ${escapeHtml(kpi.targetBand)}</div>
          </div>
          <div class="kpi-footer">
            <span>Updated ${escapeHtml(kpi.updatedAtUtc)}</span>
            ${renderStatusBadge(state.summary?.dryRun ? "WARN" : "OK", state.summary?.dryRun ? "DRY-RUN" : "LIVE")}
          </div>
        </article>
      `;
    })
    .join("");

  grid.innerHTML = cards;
  grid.querySelectorAll<HTMLButtonElement>(".kpi-info-btn").forEach((btn) => {
    btn.addEventListener("click", () => {
      const targetId = btn.getAttribute("aria-controls");
      if (!targetId) return;
      const panel = document.getElementById(targetId);
      if (!panel) return;
      const expanded = btn.getAttribute("aria-expanded") === "true";
      btn.setAttribute("aria-expanded", String(!expanded));
      panel.hidden = expanded;
    });
  });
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
    container.innerHTML = `<div class="empty-state">No credit offers match the selected status filter.</div>`;
    return;
  }

  const desktopRows = filtered
    .map((o) => {
      const actionHtml =
        o.status === "AWAIT_HUMAN"
          ? `<button type="button" class="btn btn-primary open-hitl-btn" data-approval-id="${escapeHtml(o.approvalId)}">Review &amp; Accept Offer</button>`
          : `<span class="meta-text">Decided by ${escapeHtml(o.decidedBy ?? "human")}</span>`;
      return `
        <tr>
          <td><strong>${escapeHtml(o.offerId)}</strong><br /><span class="meta-text">${escapeHtml(o.approvalId)}</span></td>
          <td>${escapeHtml(o.customerRef)}<br /><span class="meta-text">${escapeHtml(o.lenderName)}</span></td>
          <td class="tabular-nums">${formatAed(o.offerAmountAed)}<br /><span class="meta-text">Total ${formatAed(o.totalRepayableAed)}</span></td>
          <td class="tabular-nums">${o.termMonths} mo · ${o.aprPct.toFixed(1)}% APR</td>
          <td>${renderStatusBadge(o.status)}</td>
          <td>${actionHtml}</td>
        </tr>
      `;
    })
    .join("");

  const mobileCards = filtered
    .map((o) => {
      const actionHtml =
        o.status === "AWAIT_HUMAN"
          ? `<button type="button" class="btn btn-primary open-hitl-btn" data-approval-id="${escapeHtml(o.approvalId)}">Review &amp; Human Accept Offer</button>`
          : `<p class="meta-text">Decision recorded by ${escapeHtml(o.decidedBy ?? "human")} (${escapeHtml(o.decisionReason ?? "")})</p>`;
      return `
        <article class="mobile-record-card">
          <div class="mobile-record-head">
            <div>
              <h3 class="card-title">${escapeHtml(o.offerId)} · ${formatAed(o.offerAmountAed)}</h3>
              <p class="meta-text">${escapeHtml(o.lenderName)} · ${escapeHtml(o.customerRef)}</p>
            </div>
            ${renderStatusBadge(o.status)}
          </div>
          <dl class="mobile-record-dl">
            <div><dt>Schedule</dt><dd class="tabular-nums">${o.termMonths}× ${formatAed(o.monthlyInstalmentAed)}</dd></div>
            <div><dt>Total Repayable</dt><dd class="tabular-nums">${formatAed(o.totalRepayableAed)} (${o.aprPct.toFixed(1)}% APR)</dd></div>
            <div><dt>KFS Disclosure</dt><dd>${o.kfsDisclosed ? "Disclosed" : "Pending"}</dd></div>
            <div><dt>Mandate</dt><dd>${escapeHtml(o.mandateId)}</dd></div>
          </dl>
          ${actionHtml}
        </article>
      `;
    })
    .join("");

  container.innerHTML = `
    <div class="desktop-table-wrap">
      <table class="data-table">
        <thead>
          <tr>
            <th scope="col">Offer / Approval</th>
            <th scope="col">Customer &amp; Lender</th>
            <th scope="col">Principal &amp; Total</th>
            <th scope="col">Term &amp; APR</th>
            <th scope="col">Gate Status</th>
            <th scope="col">Action</th>
          </tr>
        </thead>
        <tbody>${desktopRows}</tbody>
      </table>
    </div>
    <div class="mobile-card-list">${mobileCards}</div>
  `;

  container.querySelectorAll<HTMLButtonElement>(".open-hitl-btn").forEach((btn) => {
    btn.addEventListener("click", () => {
      const approvalId = btn.dataset.approvalId;
      if (approvalId) {
        openHitlDrawer(approvalId, btn);
      }
    });
  });
}

function renderWallets(): void {
  const container = document.getElementById("wallets-collection");
  if (!container) return;

  const filtered =
    state.walletFilter === "ALL"
      ? state.wallets
      : state.wallets.filter((w) => w.status === state.walletFilter);

  if (filtered.length === 0) {
    container.innerHTML = `<div class="empty-state">No wallets match the selected filter.</div>`;
    return;
  }

  const desktopRows = filtered
    .map(
      (w) => `
      <tr>
        <td><strong>${escapeHtml(w.walletId)}</strong><br /><span class="meta-text">${escapeHtml(w.customerRef)}</span></td>
        <td class="tabular-nums">${formatAed(w.balanceAed)}</td>
        <td class="tabular-nums">${formatAed(w.topUpsTotalAed)}<br /><span class="meta-text">Checkout ${formatAed(w.checkoutTotalAed)}</span></td>
        <td>
          <div class="progress-numeric tabular-nums">${w.bnplUtilizationPct.toFixed(1)}% (${formatAed(w.bnplUtilizedAed)} / ${formatAed(w.bnplGrantedLimitAed)})</div>
          <div class="progress-track" role="progressbar" aria-label="BNPL utilisation for ${escapeHtml(w.walletId)}" aria-valuemin="0" aria-valuemax="100" aria-valuenow="${Math.round(w.bnplUtilizationPct)}">
            <div class="progress-fill" style="width: ${Math.min(100, w.bnplUtilizationPct)}%"></div>
          </div>
        </td>
        <td class="tabular-nums">${formatAed(w.cashbackBalanceAed)}</td>
        <td>${renderStatusBadge(w.status)}</td>
      </tr>
    `,
    )
    .join("");

  const mobileCards = filtered
    .map(
      (w) => `
      <article class="mobile-record-card">
        <div class="mobile-record-head">
          <div>
            <h3 class="card-title">${escapeHtml(w.walletId)} · ${escapeHtml(w.customerRef)}</h3>
            <p class="meta-text">Next instalment ${formatAed(w.nextInstalmentAed)} · ${escapeHtml(w.nextInstalmentDueDate)}</p>
          </div>
          ${renderStatusBadge(w.status)}
        </div>
        <dl class="mobile-record-dl">
          <div><dt>Wallet Balance</dt><dd class="tabular-nums">${formatAed(w.balanceAed)}</dd></div>
          <div><dt>Top-Ups Total</dt><dd class="tabular-nums">${formatAed(w.topUpsTotalAed)}</dd></div>
          <div><dt>Cashback</dt><dd class="tabular-nums">${formatAed(w.cashbackBalanceAed)}</dd></div>
          <div><dt>BNPL Utilised</dt><dd class="tabular-nums">${w.bnplUtilizationPct.toFixed(1)}%</dd></div>
        </dl>
        <div class="progress-track" role="progressbar" aria-label="BNPL utilisation for ${escapeHtml(w.walletId)}" aria-valuemin="0" aria-valuemax="100" aria-valuenow="${Math.round(w.bnplUtilizationPct)}">
          <div class="progress-fill" style="width: ${Math.min(100, w.bnplUtilizationPct)}%"></div>
        </div>
      </article>
    `,
    )
    .join("");

  container.innerHTML = `
    <div class="desktop-table-wrap">
      <table class="data-table">
        <thead>
          <tr>
            <th scope="col">Wallet &amp; Customer</th>
            <th scope="col">Balance</th>
            <th scope="col">Top-Ups &amp; Checkout</th>
            <th scope="col">BNPL Limit Utilisation</th>
            <th scope="col">Cashback</th>
            <th scope="col">Status</th>
          </tr>
        </thead>
        <tbody>${desktopRows}</tbody>
      </table>
    </div>
    <div class="mobile-card-list">${mobileCards}</div>
  `;
}

function renderLoans(): void {
  const container = document.getElementById("loans-collection");
  if (!container) return;

  const filtered =
    state.loanFilter === "ALL"
      ? state.loans
      : state.loans.filter((l) => l.status === state.loanFilter);

  if (filtered.length === 0) {
    container.innerHTML = `<div class="empty-state">No loans match the selected status filter.</div>`;
    return;
  }

  const desktopRows = filtered
    .map(
      (l) => `
      <tr>
        <td><strong>${escapeHtml(l.loanId)}</strong><br /><span class="meta-text">${escapeHtml(l.customerRef)}</span></td>
        <td>${escapeHtml(l.lenderName)}</td>
        <td class="tabular-nums">${formatAed(l.principalAed)}<br /><span class="meta-text">${l.aprPct.toFixed(1)}% APR</span></td>
        <td class="tabular-nums">${l.paidInstalments} / ${l.totalInstalments} paid<br /><span class="meta-text">${formatAed(l.monthlyInstalmentAed)}/mo</span></td>
        <td>${renderStatusBadge(l.delinquencyBucket, l.daysPastDue > 0 ? `${l.delinquencyBucket} (${l.daysPastDue}d)` : "CURRENT")}</td>
        <td>${renderStatusBadge(l.status)}</td>
      </tr>
    `,
    )
    .join("");

  const mobileCards = filtered
    .map(
      (l) => `
      <article class="mobile-record-card">
        <div class="mobile-record-head">
          <div>
            <h3 class="card-title">${escapeHtml(l.loanId)} · ${formatAed(l.principalAed)}</h3>
            <p class="meta-text">${escapeHtml(l.lenderName)} · ${escapeHtml(l.customerRef)}</p>
          </div>
          ${renderStatusBadge(l.status)}
        </div>
        <dl class="mobile-record-dl">
          <div><dt>Instalments</dt><dd class="tabular-nums">${l.paidInstalments} / ${l.totalInstalments} paid</dd></div>
          <div><dt>Monthly</dt><dd class="tabular-nums">${formatAed(l.monthlyInstalmentAed)}</dd></div>
          <div><dt>APR</dt><dd class="tabular-nums">${l.aprPct.toFixed(1)}%</dd></div>
          <div><dt>Delinquency</dt><dd>${renderStatusBadge(l.delinquencyBucket, l.daysPastDue > 0 ? `${l.daysPastDue}d DPD` : "CURRENT")}</dd></div>
        </dl>
      </article>
    `,
    )
    .join("");

  container.innerHTML = `
    <div class="desktop-table-wrap">
      <table class="data-table">
        <thead>
          <tr>
            <th scope="col">Loan &amp; Customer</th>
            <th scope="col">Lender</th>
            <th scope="col">Principal &amp; APR</th>
            <th scope="col">Instalments</th>
            <th scope="col">Delinquency</th>
            <th scope="col">Status</th>
          </tr>
        </thead>
        <tbody>${desktopRows}</tbody>
      </table>
    </div>
    <div class="mobile-card-list">${mobileCards}</div>
  `;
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
  if (reviewerInput) reviewerInput.value = `borrower-${offer.customerRef}`;

  summaryEl.innerHTML = `
    <div><dt>Offer / Approval</dt><dd>${escapeHtml(offer.offerId)} (${escapeHtml(offer.approvalId)})</dd></div>
    <div><dt>Lender</dt><dd>${escapeHtml(offer.lenderName)}</dd></div>
    <div><dt>Principal</dt><dd class="tabular-nums">${formatAed(offer.offerAmountAed)}</dd></div>
    <div><dt>APR &amp; Fees</dt><dd class="tabular-nums">${offer.aprPct.toFixed(1)}% · ${formatAed(offer.feeTotalAed)}</dd></div>
    <div><dt>Total Repayable</dt><dd class="tabular-nums">${formatAed(offer.totalRepayableAed)}</dd></div>
    <div><dt>Monthly Instalment</dt><dd class="tabular-nums">${offer.termMonths}× ${formatAed(offer.monthlyInstalmentAed)}</dd></div>
    <div><dt>Mandate ID</dt><dd>${escapeHtml(offer.mandateId)}</dd></div>
    <div><dt>traceparent</dt><dd>${escapeHtml(offer.traceparent.slice(0, 26))}…</dd></div>
  `;

  scheduleEl.innerHTML = offer.instalmentPreview
    .map(
      (item) =>
        `<li><span>Instalment #${item.instalmentNumber} · ${escapeHtml(item.dueDate)}</span><strong class="tabular-nums">${formatAed(item.amountAed)}</strong></li>`,
    )
    .join("");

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
  state.lastTriggerElement?.focus();
  state.lastTriggerElement = null;
}

async function submitHitlDecision(decision: "APPROVE" | "REJECT"): Promise<void> {
  if (!state.activeOfferId) return;
  const kfsCheckbox = document.getElementById("kfs-checkbox") as HTMLInputElement | null;
  const phraseInput = document.getElementById("confirmation-phrase-input") as HTMLInputElement | null;
  const reviewerInput = document.getElementById("reviewer-id-input") as HTMLInputElement | null;
  const reasonInput = document.getElementById("decision-reason-input") as HTMLTextAreaElement | null;
  const errorEl = document.getElementById("drawer-error-alert");

  const payload = {
    decision,
    confirmationPhrase: phraseInput?.value.trim() ?? "",
    reviewerId: reviewerInput?.value.trim() ?? "",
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

async function loadAllData(): Promise<void> {
  clearGlobalError();
  try {
    const [metrics, summary, walletsResp, loansResp, offersResp] = await Promise.all([
      apiClient.getOperationalMetrics(),
      apiClient.getDashboardSummary(),
      apiClient.listWallets(),
      apiClient.listLoans(),
      apiClient.listHitlApprovals(),
    ]);
    state.metrics = metrics;
    state.summary = summary;
    state.wallets = walletsResp.items;
    state.loans = loansResp.items;
    state.offers = offersResp.items;

    renderHealthStrip();
    renderSpotlight();
    renderKpis();
    renderOffers();
    renderWallets();
    renderLoans();
    updateVisibleSections();
  } catch (err) {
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
    if (event.key === "Escape" && state.activeOfferId) {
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
