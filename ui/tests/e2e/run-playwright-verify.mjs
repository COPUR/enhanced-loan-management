import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { createRequire } from "node:module";
import { startDryRunHarnessServer } from "../dry-run-fixtures.mjs";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const uiRoot = path.resolve(__dirname, "../..");
const repoRoot = path.resolve(uiRoot, "..");
const publicDir = path.join(uiRoot, "public");
const evidenceDir = path.join(repoRoot, "docs/evidence/elms-40");

const require = createRequire(import.meta.url);
const { chromium } = require("playwright");
const { AxeBuilder } = require("@axe-core/playwright");

const ALLOWED_OPENAPI_PATHS = [
  /^\/api\/v1\/lend\/metrics$/,
  /^\/api\/v1\/lend\/dashboard\/summary$/,
  /^\/api\/v1\/wallets$/,
  /^\/api\/v1\/loans$/,
  /^\/api\/v1\/bnpl\/purchases$/,
  /^\/api\/v1\/lend\/mcp\/hitl-approvals$/,
  /^\/api\/v1\/lend\/mcp\/hitl-approvals\/[^/]+\/decide$/,
];

async function runAxeCheck(page, label) {
  const results = await new AxeBuilder({ page })
    .withTags(["wcag2a", "wcag2aa", "wcag21a", "wcag21aa", "wcag22aa"])
    .analyze();
  if (results.violations.length > 0) {
    console.error(`AXE VIOLATIONS [${label}]:`, JSON.stringify(results.violations, null, 2));
  }
  assert.equal(results.violations.length, 0, `Expected 0 axe violations in ${label}, got ${results.violations.length}`);
  console.log(`AXE PASS [${label}]: 0 violations (${results.passes.length} rules passed)`);
}

async function assertNoHorizontalOverflowAndTouchTargets(page, label) {
  const overflow = await page.evaluate(() => ({
    scrollWidth: document.documentElement.scrollWidth,
    innerWidth: window.innerWidth,
  }));
  assert.ok(
    overflow.scrollWidth <= overflow.innerWidth,
    `Horizontal overflow detected at ${label}: scrollWidth=${overflow.scrollWidth} > innerWidth=${overflow.innerWidth}`,
  );

  const undersized = await page.evaluate(() => {
    const controls = Array.from(
      document.querySelectorAll("button, select, input[type='text'], input[type='checkbox'], textarea, a[href]"),
    );
    const bad = [];
    for (const el of controls) {
      const style = window.getComputedStyle(el);
      if (style.display === "none" || style.visibility === "hidden" || el.closest("[hidden]")) continue;
      const rect = el.getBoundingClientRect();
      if (rect.width === 0 || rect.height === 0) continue;
      // Ignore off-screen skip-link while unfocused
      if (rect.right < 0) continue;
      if (rect.height < 44 || rect.width < 44) {
        bad.push({
          tag: el.tagName,
          type: el.getAttribute("type") || "",
          id: el.id,
          text: (el.textContent || "").trim().slice(0, 30),
          w: Math.round(rect.width),
          h: Math.round(rect.height),
        });
      }
    }
    return bad;
  });
  if (undersized.length > 0) {
    console.error(`UNDERSIZED TARGETS [${label}]:`, undersized);
  }
  assert.equal(undersized.length, 0, `All interactive controls (incl. checkboxes & links) must be >= 44x44px at ${label}`);
}

async function launchBrowser() {
  try {
    return await chromium.launch({ headless: true });
  } catch {
    return await chromium.launch({ headless: true, channel: "chrome" });
  }
}

async function main() {
  fs.mkdirSync(evidenceDir, { recursive: true });
  const harness = await startDryRunHarnessServer(publicDir);
  const browser = await launchBrowser();
  const consoleErrors = [];
  const pageErrors = [];

  try {
    // 1. Desktop 1280x800 Light & Dark + KPI Disclosure + HITL Drawer (including 44x44 checkbox check)
    const desktopCtx = await browser.newContext({ viewport: { width: 1280, height: 800 }, colorScheme: "light" });
    const page = await desktopCtx.newPage();
    page.on("console", (msg) => {
      if (msg.type() === "error" && !msg.text().includes("422")) {
        consoleErrors.push(msg.text());
      }
    });
    page.on("pageerror", (err) => pageErrors.push(err.message));

    await page.goto(harness.baseUrl, { waitUntil: "networkidle" });
    await page.waitForSelector(".kpi-card");

    await assertNoHorizontalOverflowAndTouchTargets(page, "1280x800-light");
    await runAxeCheck(page, "1280x800-light");

    const infoBtn = page.locator('[data-kpi-id="LEND-KPI-01"] .kpi-info-btn');
    await infoBtn.click();
    const disclosureText = await page.locator("#kpi-panel-LEND-KPI-01").textContent();
    assert.ok(disclosureText?.includes("business-architect"), "KPI disclosure must show owner business-architect");
    assert.ok(disclosureText?.includes("/api/v1/lend/dashboard/summary"), "KPI disclosure must show OpenAPI dataSource");

    await page.screenshot({ path: path.join(evidenceDir, "elms-40-desktop-1280-light.png"), fullPage: true });

    await page.click("#theme-toggle");
    assert.equal(await page.evaluate(() => document.documentElement.dataset.theme), "dark");
    await runAxeCheck(page, "1280x800-dark");
    await page.screenshot({ path: path.join(evidenceDir, "elms-40-desktop-1280-dark.png"), fullPage: true });

    await page.setViewportSize({ width: 1440, height: 900 });
    await assertNoHorizontalOverflowAndTouchTargets(page, "1440x900-dark");
    await runAxeCheck(page, "1440x900-dark");
    await page.setViewportSize({ width: 768, height: 900 });
    await assertNoHorizontalOverflowAndTouchTargets(page, "768x900-dark");
    await runAxeCheck(page, "768x900-dark");
    await page.click("#theme-toggle");
    await assertNoHorizontalOverflowAndTouchTargets(page, "768x900-light");
    await runAxeCheck(page, "768x900-light");

    await page.setViewportSize({ width: 1280, height: 800 });
    await page.locator('.desktop-table-wrap .open-hitl-btn[data-approval-id="apr_501"]').click();
    await page.waitForSelector("#hitl-drawer-backdrop:not([hidden])");
    await assertNoHorizontalOverflowAndTouchTargets(page, "1280x800-hitl-drawer");
    await runAxeCheck(page, "1280x800-hitl-drawer");
    await page.screenshot({ path: path.join(evidenceDir, "elms-40-desktop-1280-hitl-drawer.png") });

    await page.fill("#confirmation-phrase-input", "ACCEPT OFFER");
    await page.click("#drawer-approve-btn");
    await page.waitForSelector("#drawer-error-alert:not([hidden])");
    const errText = await page.locator("#drawer-error-alert").textContent();
    assert.ok(errText?.includes("HUMAN_CONFIRMATION_REQUIRED"), "Must block credit acceptance without KFS checkbox");

    await page.check("#kfs-checkbox");
    await page.click("#drawer-approve-btn");
    await page.waitForSelector("#hitl-drawer-backdrop", { state: "hidden" });
    assert.equal(await page.locator("#sidebar-offers-count").textContent(), "1", "Pending HITL count must drop to 1");

    const storageCounts = await page.evaluate(() => ({
      local: window.localStorage.length,
      session: window.sessionStorage.length,
    }));
    assert.equal(storageCounts.local, 0, "localStorage must not persist tokens or secrets");
    assert.equal(storageCounts.session, 0, "sessionStorage must not persist tokens or secrets");
    await desktopCtx.close();

    // 2. Mobile 360x800 Light & Dark + HITL Drawer
    const mobileCtx = await browser.newContext({ viewport: { width: 360, height: 800 }, colorScheme: "light" });
    const mobilePage = await mobileCtx.newPage();
    mobilePage.on("console", (msg) => {
      if (msg.type() === "error" && !msg.text().includes("422")) {
        consoleErrors.push(msg.text());
      }
    });
    mobilePage.on("pageerror", (err) => pageErrors.push(err.message));

    await mobilePage.goto(harness.baseUrl, { waitUntil: "networkidle" });
    await mobilePage.waitForSelector(".mobile-record-card");

    await assertNoHorizontalOverflowAndTouchTargets(mobilePage, "360x800-light");
    await runAxeCheck(mobilePage, "360x800-light");
    await mobilePage.screenshot({ path: path.join(evidenceDir, "elms-40-mobile-360-light.png") });

    await mobilePage.click("#theme-toggle");
    await assertNoHorizontalOverflowAndTouchTargets(mobilePage, "360x800-dark");
    await runAxeCheck(mobilePage, "360x800-dark");
    await mobilePage.screenshot({ path: path.join(evidenceDir, "elms-40-mobile-360-dark.png") });

    await mobilePage.click("#theme-toggle");
    await mobilePage.locator('.mobile-card-list .open-hitl-btn[data-approval-id="apr_502"]').click();
    await mobilePage.waitForSelector("#hitl-drawer-backdrop:not([hidden])");
    await assertNoHorizontalOverflowAndTouchTargets(mobilePage, "360x800-hitl-drawer");
    await runAxeCheck(mobilePage, "360x800-hitl-drawer");
    await mobilePage.screenshot({ path: path.join(evidenceDir, "elms-40-mobile-360-hitl-drawer.png") });
    await mobilePage.keyboard.press("Escape");
    await mobilePage.waitForSelector("#hitl-drawer-backdrop", { state: "hidden" });
    await mobileCtx.close();

    // 3. Assert ZERO CSP/console/page errors and ZERO private endpoints
    assert.equal(consoleErrors.length, 0, `Unexpected browser console/CSP errors: ${consoleErrors.join("; ")}`);
    assert.equal(pageErrors.length, 0, `Unexpected browser page errors: ${pageErrors.join("; ")}`);
    assert.ok(harness.observedApiCalls.length >= 10, "Expected live OpenAPI calls during UI verification");
    for (const call of harness.observedApiCalls) {
      const matched = ALLOWED_OPENAPI_PATHS.some((re) => re.test(call.path));
      assert.equal(matched, true, `UI invoked undocumented private endpoint: ${call.method} ${call.path}`);
    }
    console.log(`CSP + OPENAPI PURE PASS: 0 console/CSP errors, ${harness.observedApiCalls.length} API calls verified against api/openapi/lending-dashboard-v1.yaml`);
  } finally {
    await browser.close();
    await harness.close();
  }
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});
