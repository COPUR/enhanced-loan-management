export const OPENAPI_ENDPOINTS = {
    metrics: "/api/v1/lend/metrics",
    dashboardSummary: "/api/v1/lend/dashboard/summary",
    wallets: "/api/v1/wallets",
    loans: "/api/v1/loans",
    loanDetail: "/api/v1/loans/{loanId}",
    loanPayments: "/api/v1/loans/{loanId}/payments",
    bnplPurchases: "/api/v1/bnpl/purchases",
    updateBnplFundingSource: "/api/v1/bnpl/purchases/{purchaseId}/funding-source",
    retryBnplDunning: "/api/v1/bnpl/purchases/{purchaseId}/dunning/retry",
    hitlApprovals: "/api/v1/lend/mcp/hitl-approvals",
    decideHitlApproval: "/api/v1/lend/mcp/hitl-approvals/{approvalId}/decide",
    ddhSymbolFormatPreview: "/api/v1/lend/ddh/symbol/format-preview",
    ddhSymbolWalletDisplay: "/api/v1/lend/ddh/symbol/wallets/{holderId}/{walletId}/display",
    ddhSymbolHolderStatements: "/api/v1/lend/ddh/symbol/holders/{holderId}/statements",
};
export class LendingApiError extends Error {
    status;
    code;
    title;
    detail;
    traceparent;
    constructor(problem, traceparent) {
        super(problem.detail || problem.title || `HTTP ${problem.status}`);
        this.name = "LendingApiError";
        this.status = problem.status;
        this.code = problem.code;
        this.title = problem.title;
        this.detail = problem.detail;
        this.traceparent = traceparent;
    }
}
export function generateInteractionId() {
    if (typeof crypto !== "undefined" && typeof crypto.randomUUID === "function") {
        return crypto.randomUUID();
    }
    return "11111111-2222-4333-8444-555555555555";
}
export function generateTraceparent() {
    const bytes = new Uint8Array(24);
    if (typeof crypto !== "undefined" && typeof crypto.getRandomValues === "function") {
        crypto.getRandomValues(bytes);
    }
    else {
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
export function generateIdempotencyKey(prefix) {
    const cleanPrefix = prefix.replace(/[^a-zA-Z0-9_-]/g, "").slice(0, 20) || "elms40";
    const suffix = generateInteractionId().replace(/-/g, "").slice(0, 24);
    return `${cleanPrefix}-${suffix}`;
}
export class LendingDashboardApiClient {
    baseUrl;
    credentials;
    fetchFn;
    constructor(baseUrl, credentials, fetchFn = globalThis.fetch.bind(globalThis)) {
        this.baseUrl = baseUrl.replace(/\/+$/, "");
        this.credentials = credentials;
        this.fetchFn = fetchFn;
    }
    async getOperationalMetrics() {
        return this.request("GET", OPENAPI_ENDPOINTS.metrics);
    }
    async getDashboardSummary() {
        return this.request("GET", OPENAPI_ENDPOINTS.dashboardSummary);
    }
    async listWallets(status) {
        const query = status ? `?status=${encodeURIComponent(status)}` : "";
        return this.request("GET", `${OPENAPI_ENDPOINTS.wallets}${query}`);
    }
    async listLoans(status, customerRef) {
        const params = new URLSearchParams();
        if (status)
            params.set("status", status);
        if (customerRef)
            params.set("customerRef", customerRef);
        const qs = params.toString();
        return this.request("GET", `${OPENAPI_ENDPOINTS.loans}${qs ? `?${qs}` : ""}`);
    }
    async getLoanDetail(loanId) {
        const path = OPENAPI_ENDPOINTS.loanDetail.replace("{loanId}", encodeURIComponent(loanId));
        return this.request("GET", path);
    }
    async payLoan(loanId, payload, idempotencyKey = generateIdempotencyKey("lnpay")) {
        const path = OPENAPI_ENDPOINTS.loanPayments.replace("{loanId}", encodeURIComponent(loanId));
        return this.request("POST", path, payload, idempotencyKey);
    }
    async listHitlApprovals(status) {
        const query = status ? `?status=${encodeURIComponent(status)}` : "";
        return this.request("GET", `${OPENAPI_ENDPOINTS.hitlApprovals}${query}`);
    }
    async decideHitlApproval(approvalId, payload, idempotencyKey = generateIdempotencyKey("hitl")) {
        const path = OPENAPI_ENDPOINTS.decideHitlApproval.replace("{approvalId}", encodeURIComponent(approvalId));
        return this.request("POST", path, payload, idempotencyKey);
    }
    async getWalletDetail(walletId) {
        return this.request("GET", `/api/v1/wallets/${encodeURIComponent(walletId)}`);
    }
    async requestMarketplaceOffers(payload, idempotencyKey = generateIdempotencyKey("mkofr")) {
        return this.request("POST", "/api/v1/loan-marketplace/offer-requests", payload, idempotencyKey);
    }
    async createComplianceDisclosure(payload, idempotencyKey = generateIdempotencyKey("disc")) {
        return this.request("POST", "/api/v1/credit-compliance/disclosures", payload, idempotencyKey);
    }
    async acceptMarketplaceOffer(requestId, offerId, payload, idempotencyKey = generateIdempotencyKey("mkacc")) {
        return this.request("POST", `/api/v1/loan-marketplace/offer-requests/${encodeURIComponent(requestId)}/offers/${encodeURIComponent(offerId)}/accept`, payload, idempotencyKey);
    }
    async listBnplPurchases(customerRef, limitId) {
        const params = new URLSearchParams();
        if (customerRef)
            params.set("customerRef", customerRef);
        if (limitId)
            params.set("limitId", limitId);
        const qs = params.toString();
        return this.request("GET", `${OPENAPI_ENDPOINTS.bnplPurchases}${qs ? `?${qs}` : ""}`);
    }
    async updateBnplFundingSource(purchaseId, payload, idempotencyKey = generateIdempotencyKey("bnplcard")) {
        const path = OPENAPI_ENDPOINTS.updateBnplFundingSource.replace("{purchaseId}", encodeURIComponent(purchaseId));
        return this.request("PATCH", path, payload, idempotencyKey);
    }
    async retryBnplDunning(purchaseId, idempotencyKey = generateIdempotencyKey("bnplret")) {
        const path = OPENAPI_ENDPOINTS.retryBnplDunning.replace("{purchaseId}", encodeURIComponent(purchaseId));
        return this.request("POST", path, {}, idempotencyKey);
    }
    async request(method, pathWithQuery, body, idempotencyKey) {
        const pathOnly = pathWithQuery.split("?")[0] ?? pathWithQuery;
        const interactionId = generateInteractionId();
        const traceparent = generateTraceparent();
        const dpopProof = await this.credentials.createDpopProof(method, pathOnly, this.credentials.accessToken);
        const headers = {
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
            let problem = {
                status: response.status,
                title: response.statusText || "REQUEST_FAILED",
                detail: `Request to ${pathOnly} failed with HTTP ${response.status}`,
                code: `HTTP_${response.status}`,
            };
            try {
                const parsed = (await response.json());
                if (parsed && typeof parsed === "object") {
                    problem = {
                        status: parsed.status ?? response.status,
                        title: parsed.title ?? problem.title,
                        detail: parsed.detail ?? problem.detail,
                        code: parsed.code ?? problem.code,
                    };
                }
            }
            catch {
                // Fallback to default problem details
            }
            throw new LendingApiError(problem, traceparent);
        }
        return (await response.json());
    }
}
