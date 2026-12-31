import type { components, paths } from "../generated/openapi.js";

export type LendingMetricsView = components["schemas"]["LendingMetricsView"];
export type LendingDashboardSummaryView = components["schemas"]["LendingDashboardSummaryView"];
export type BusinessKpiCardView = components["schemas"]["BusinessKpiCardView"];
export type WalletListResponse = components["schemas"]["WalletListResponse"];
export type WalletSummaryView = components["schemas"]["WalletSummaryView"];
export type LoanListResponse = components["schemas"]["LoanListResponse"];
export type LoanSummaryView = components["schemas"]["LoanSummaryView"];
export type LoanDetailView = components["schemas"]["LoanDetailView"];
export type LoanPaymentRequest = components["schemas"]["LoanPaymentRequest"];
export type LoanServicingInstallmentView = components["schemas"]["LoanServicingInstallmentView"];
export type HitlApprovalListResponse = components["schemas"]["HitlApprovalListResponse"];
export type HitlOfferApprovalView = components["schemas"]["HitlOfferApprovalView"];
export type HitlOfferDecisionRequest = components["schemas"]["HitlOfferDecisionRequest"];
export type BnplPurchaseListResponse = components["schemas"]["BnplPurchaseListResponse"];
export type BnplPurchaseView = components["schemas"]["BnplPurchaseView"];
export type BnplInstalmentView = components["schemas"]["BnplInstalmentView"];
export type UpdateBnplFundingSourceRequest = components["schemas"]["UpdateBnplFundingSourceRequest"];
export type BnplCollectionSweepView = components["schemas"]["BnplCollectionSweepView"];
export type DirhamRenderedAmountView = components["schemas"]["DirhamRenderedAmountView"];
export type FormatDirhamAmountHttpRequest = components["schemas"]["FormatDirhamAmountHttpRequest"];
export type DdhWalletDisplayView = components["schemas"]["DdhWalletDisplayView"];
export type DdhStatementRecordView = components["schemas"]["DdhStatementRecordView"];
export type DdhStatementListResponse = components["schemas"]["DdhStatementListResponse"];
export type ProblemDetail = components["schemas"]["ProblemDetail"];

export type OpenApiPathKey = keyof paths;

export const OPENAPI_ENDPOINTS = {
  metrics: "/api/v1/lend/metrics" satisfies OpenApiPathKey,
  dashboardSummary: "/api/v1/lend/dashboard/summary" satisfies OpenApiPathKey,
  wallets: "/api/v1/wallets" satisfies OpenApiPathKey,
  loans: "/api/v1/loans" satisfies OpenApiPathKey,
  loanDetail: "/api/v1/loans/{loanId}" satisfies OpenApiPathKey,
  loanPayments: "/api/v1/loans/{loanId}/payments" satisfies OpenApiPathKey,
  bnplPurchases: "/api/v1/bnpl/purchases" satisfies OpenApiPathKey,
  updateBnplFundingSource: "/api/v1/bnpl/purchases/{purchaseId}/funding-source" satisfies OpenApiPathKey,
  retryBnplDunning: "/api/v1/bnpl/purchases/{purchaseId}/dunning/retry" satisfies OpenApiPathKey,
  hitlApprovals: "/api/v1/lend/mcp/hitl-approvals" satisfies OpenApiPathKey,
  decideHitlApproval: "/api/v1/lend/mcp/hitl-approvals/{approvalId}/decide" satisfies OpenApiPathKey,
  ddhSymbolFormatPreview: "/api/v1/lend/ddh/symbol/format-preview" satisfies OpenApiPathKey,
  ddhSymbolWalletDisplay: "/api/v1/lend/ddh/symbol/wallets/{holderId}/{walletId}/display" satisfies OpenApiPathKey,
  ddhSymbolHolderStatements: "/api/v1/lend/ddh/symbol/holders/{holderId}/statements" satisfies OpenApiPathKey,
} as const;

export interface CreateMarketplaceOfferRequest {
  customerRef: string;
  walletId: string;
  requestedAmountMinorUnits: number;
  currency: string;
  termMonths: number;
  consentGranted: boolean;
  dryRun: boolean;
}

export interface MarketplaceTaxBreakdownView {
  bsmvMinorUnits: number;
  kkdfMinorUnits: number;
  bsmvRateBps: number;
  kkdfRateBps: number;
  effectiveAnnualAprBps: number;
  totalInterestMinorUnits: number;
  monthlyInstallmentMinorUnits: number;
  totalRepaymentMinorUnits: number;
}

export interface MarketplacePartnerOfferView {
  offerId: string;
  bankCode: string;
  bankName: string;
  principalMinorUnits: number;
  currency: string;
  termMonths: number;
  nominalAnnualRateBps: number;
  taxBreakdown: MarketplaceTaxBreakdownView;
  expiresAtUtc: string;
  status: string;
}

export interface MarketplaceSessionView {
  requestId: string;
  customerRef: string;
  walletId: string;
  requestedAmountMinorUnits: number;
  currency: string;
  requestedTermMonths: number;
  createdAtUtc: string;
  preLimitExpiresAtUtc: string;
  status: string;
  offers: MarketplacePartnerOfferView[];
}

export interface CreateComplianceDisclosureRequest {
  offerRef: string;
  customerRef: string;
  currency: string;
  principalMinor: number;
  termMonths: number;
  monthlyRateBps: number;
}

export interface ComplianceDisclosureView {
  disclosureId: string;
  offerRef: string | null;
  customerRef: string;
  currency: string;
  principalMinor: number;
  baseInterestMinor: number;
  bsmvMinor: number;
  kkdfMinor: number;
  totalRepaymentMinor: number;
  effectiveAprBps: number;
  withdrawalRightsDays: number;
}

export interface MarketplaceAcceptRequest {
  humanApproved: boolean;
  approverRef: string;
}

export interface MarketplaceDisbursementView {
  disbursementId: string;
  requestId: string;
  offerId: string;
  bankCode: string;
  walletId: string;
  amountMinorUnits: number;
  currency: string;
  bankChannelRef: string;
  status: string;
  occurredAtUtc: string;
}

export interface RuntimeWalletDetailView {
  walletId: string;
  customerRef: string;
  currency: string;
  balanceMinor: number;
  status: string;
}

export interface InMemorySessionCredentials {
  accessToken: string;
  createDpopProof: (method: "GET" | "POST" | "PATCH", path: string, accessToken?: string) => string | Promise<string>;
}

export class LendingApiError extends Error {
  readonly status: number;
  readonly code: string;
  readonly title: string;
  readonly detail: string;
  readonly traceparent: string;

  constructor(problem: ProblemDetail, traceparent: string) {
    super(problem.detail || problem.title || `HTTP ${problem.status}`);
    this.name = "LendingApiError";
    this.status = problem.status;
    this.code = problem.code;
    this.title = problem.title;
    this.detail = problem.detail;
    this.traceparent = traceparent;
  }
}

export function generateInteractionId(): string {
  if (typeof crypto !== "undefined" && typeof crypto.randomUUID === "function") {
    return crypto.randomUUID();
  }
  return "11111111-2222-4333-8444-555555555555";
}

export function generateTraceparent(): string {
  const bytes = new Uint8Array(24);
  if (typeof crypto !== "undefined" && typeof crypto.getRandomValues === "function") {
    crypto.getRandomValues(bytes);
  } else {
    for (let i = 0; i < bytes.length; i += 1) {
      bytes[i] = (i * 17 + 41) & 0xff;
    }
  }
  // Ensure non-zero trace-id and span-id per W3C Trace Context spec
  bytes[0] = (bytes[0] ?? 1) | 0x01;
  bytes[16] = (bytes[16] ?? 1) | 0x01;
  const hex = Array.from(bytes, (b) => b.toString(16).padStart(2, "0")).join("");
  return `00-${hex.slice(0, 32)}-${hex.slice(32, 48)}-01`;
}

export function generateIdempotencyKey(prefix: string): string {
  const cleanPrefix = prefix.replace(/[^a-zA-Z0-9_-]/g, "").slice(0, 20) || "elms40";
  const suffix = generateInteractionId().replace(/-/g, "").slice(0, 24);
  return `${cleanPrefix}-${suffix}`;
}

export class LendingDashboardApiClient {
  private readonly baseUrl: string;
  private readonly credentials: InMemorySessionCredentials;
  private readonly fetchFn: typeof fetch;

  constructor(
    baseUrl: string,
    credentials: InMemorySessionCredentials,
    fetchFn: typeof fetch = globalThis.fetch.bind(globalThis),
  ) {
    this.baseUrl = baseUrl.replace(/\/+$/, "");
    this.credentials = credentials;
    this.fetchFn = fetchFn;
  }

  async getOperationalMetrics(): Promise<LendingMetricsView> {
    return this.request<LendingMetricsView>("GET", OPENAPI_ENDPOINTS.metrics);
  }

  async getDashboardSummary(): Promise<LendingDashboardSummaryView> {
    return this.request<LendingDashboardSummaryView>("GET", OPENAPI_ENDPOINTS.dashboardSummary);
  }

  async listWallets(status?: "ACTIVE" | "SUSPENDED"): Promise<WalletListResponse> {
    const query = status ? `?status=${encodeURIComponent(status)}` : "";
    return this.request<WalletListResponse>("GET", `${OPENAPI_ENDPOINTS.wallets}${query}`);
  }

  async listLoans(
    status?: "ACTIVE" | "DISBURSED" | "PENDING_HITL" | "DELINQUENT" | "CLOSED" | "FULLY_PAID",
    customerRef?: string,
  ): Promise<LoanListResponse> {
    const params = new URLSearchParams();
    if (status) params.set("status", status);
    if (customerRef) params.set("customerRef", customerRef);
    const qs = params.toString();
    return this.request<LoanListResponse>("GET", `${OPENAPI_ENDPOINTS.loans}${qs ? `?${qs}` : ""}`);
  }

  async getLoanDetail(loanId: string): Promise<LoanDetailView> {
    const path = OPENAPI_ENDPOINTS.loanDetail.replace("{loanId}", encodeURIComponent(loanId));
    return this.request<LoanDetailView>("GET", path);
  }

  async payLoan(
    loanId: string,
    payload: LoanPaymentRequest,
    idempotencyKey: string = generateIdempotencyKey("lnpay"),
  ): Promise<LoanDetailView> {
    const path = OPENAPI_ENDPOINTS.loanPayments.replace("{loanId}", encodeURIComponent(loanId));
    return this.request<LoanDetailView>("POST", path, payload, idempotencyKey);
  }

  async listHitlApprovals(status?: "AWAIT_HUMAN" | "APPROVED" | "REJECTED"): Promise<HitlApprovalListResponse> {
    const query = status ? `?status=${encodeURIComponent(status)}` : "";
    return this.request<HitlApprovalListResponse>("GET", `${OPENAPI_ENDPOINTS.hitlApprovals}${query}`);
  }

  async decideHitlApproval(
    approvalId: string,
    payload: HitlOfferDecisionRequest,
    idempotencyKey: string = generateIdempotencyKey("hitl"),
  ): Promise<HitlOfferApprovalView> {
    const path = OPENAPI_ENDPOINTS.decideHitlApproval.replace("{approvalId}", encodeURIComponent(approvalId));
    return this.request<HitlOfferApprovalView>("POST", path, payload, idempotencyKey);
  }

  async getWalletDetail(walletId: string): Promise<RuntimeWalletDetailView> {
    return this.request<RuntimeWalletDetailView>(
      "GET",
      `/api/v1/wallets/${encodeURIComponent(walletId)}`,
    );
  }

  async requestMarketplaceOffers(
    payload: CreateMarketplaceOfferRequest,
    idempotencyKey: string = generateIdempotencyKey("mkofr"),
  ): Promise<MarketplaceSessionView> {
    return this.request<MarketplaceSessionView>(
      "POST",
      "/api/v1/loan-marketplace/offer-requests",
      payload,
      idempotencyKey,
    );
  }

  async createComplianceDisclosure(
    payload: CreateComplianceDisclosureRequest,
    idempotencyKey: string = generateIdempotencyKey("disc"),
  ): Promise<ComplianceDisclosureView> {
    return this.request<ComplianceDisclosureView>(
      "POST",
      "/api/v1/credit-compliance/disclosures",
      payload,
      idempotencyKey,
    );
  }

  async acceptMarketplaceOffer(
    requestId: string,
    offerId: string,
    payload: MarketplaceAcceptRequest,
    idempotencyKey: string = generateIdempotencyKey("mkacc"),
  ): Promise<MarketplaceDisbursementView> {
    return this.request<MarketplaceDisbursementView>(
      "POST",
      `/api/v1/loan-marketplace/offer-requests/${encodeURIComponent(requestId)}/offers/${encodeURIComponent(offerId)}/accept`,
      payload,
      idempotencyKey,
    );
  }

  async listBnplPurchases(customerRef?: string, limitId?: string): Promise<BnplPurchaseListResponse> {
    const params = new URLSearchParams();
    if (customerRef) params.set("customerRef", customerRef);
    if (limitId) params.set("limitId", limitId);
    const qs = params.toString();
    return this.request<BnplPurchaseListResponse>("GET", `${OPENAPI_ENDPOINTS.bnplPurchases}${qs ? `?${qs}` : ""}`);
  }

  async updateBnplFundingSource(
    purchaseId: string,
    payload: UpdateBnplFundingSourceRequest,
    idempotencyKey: string = generateIdempotencyKey("bnplcard"),
  ): Promise<BnplPurchaseView> {
    const path = OPENAPI_ENDPOINTS.updateBnplFundingSource.replace("{purchaseId}", encodeURIComponent(purchaseId));
    return this.request<BnplPurchaseView>("PATCH", path, payload, idempotencyKey);
  }

  async retryBnplDunning(
    purchaseId: string,
    idempotencyKey: string = generateIdempotencyKey("bnplret"),
  ): Promise<BnplCollectionSweepView> {
    const path = OPENAPI_ENDPOINTS.retryBnplDunning.replace("{purchaseId}", encodeURIComponent(purchaseId));
    return this.request<BnplCollectionSweepView>("POST", path, {}, idempotencyKey);
  }

  private async request<T>(
    method: "GET" | "POST" | "PATCH",
    pathWithQuery: string,
    body?: unknown,
    idempotencyKey?: string,
  ): Promise<T> {
    const pathOnly = pathWithQuery.split("?")[0] ?? pathWithQuery;
    const interactionId = generateInteractionId();
    const traceparent = generateTraceparent();
    const dpopProof = await this.credentials.createDpopProof(method, pathOnly, this.credentials.accessToken);
    const headers: Record<string, string> = {
      Accept: "application/json, application/problem+json",
      Authorization: `DPoP ${this.credentials.accessToken}`,
      DPoP: dpopProof,
      "X-FAPI-Interaction-ID": interactionId,
      traceparent,
    };
    if (body !== undefined) {
      headers["Content-Type"] = "application/json";
    }
    if (idempotencyKey) {
      headers["Idempotency-Key"] = idempotencyKey;
    }

    const response = await this.fetchFn(`${this.baseUrl}${pathWithQuery}`, {
      method,
      headers,
      body: body !== undefined ? JSON.stringify(body) : undefined,
    });

    if (!response.ok) {
      let problem: ProblemDetail = {
        status: response.status,
        title: response.statusText || "REQUEST_FAILED",
        detail: `Request to ${pathOnly} failed with HTTP ${response.status}`,
        code: `HTTP_${response.status}`,
      };
      try {
        const parsed = (await response.json()) as Partial<ProblemDetail>;
        if (parsed && typeof parsed === "object") {
          problem = {
            status: parsed.status ?? response.status,
            title: parsed.title ?? problem.title,
            detail: parsed.detail ?? problem.detail,
            code: parsed.code ?? problem.code,
          };
        }
      } catch {
        // Fallback to default problem details
      }
      throw new LendingApiError(problem, traceparent);
    }

    return (await response.json()) as T;
  }
}
