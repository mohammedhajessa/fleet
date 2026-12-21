// Real Dashboard acceptance against a certificate-pinned local Fleet listener.
const assert = require("node:assert/strict");
const { X509Certificate, createHash } = require("node:crypto");
const { readFileSync } = require("node:fs");
const { chromium } = require("playwright");

let step = "initialization";

async function main() {
  const [browserPath, passwordFile, certFile, base, hostID, assignment, name, mode = "reported",
    expectedStatus, nativeControls = "{}", teamID] =
    process.argv.slice(2);
  const url = new URL(base);
  assert.equal(url.protocol, "https:");
  assert.equal(url.hostname, "localhost");
  assert.match(hostID, /^\d+$/);
  assert(["reported", "unreported", "observed", "connectivity"].includes(mode));
  const cert = new X509Certificate(readFileSync(certFile));
  const spki = createHash("sha256")
    .update(cert.publicKey.export({ type: "spki", format: "der" }))
    .digest("base64");
  const browser = await chromium.launch({
    executablePath: browserPath,
    args: [
      "--disable-background-networking",
      `--ignore-certificate-errors-spki-list=${spki}`,
    ],
  });
  try {
    const context = await browser.newContext({
      serviceWorkers: "block",
      colorScheme: "light",
      viewport: { width: 1440, height: 1000 },
    });
    await context.route("**/*", (route) =>
      new URL(route.request().url()).origin === url.origin
        ? route.continue()
        : route.abort()
    );
    const page = await context.newPage();
    page.setDefaultTimeout(7500);
    step = "login";
    await page.goto(`${url.origin}/login`);
    await page.locator("input[type=email]").fill("operator@fleet-platform.invalid");
    await page.locator("input[type=password]").fill(readFileSync(passwordFile, "utf8"));
    await page.getByRole("button", { name: "Log in", exact: true }).click();
    await page.waitForURL((next) => next.pathname !== "/login");
    const apiResponse = (path) =>
      page.waitForResponse((response) =>
        new URL(response.url()).pathname === `/api/latest/fleet/${path}` &&
        response.request().method() === "GET"
      );
    step = "Android Agent host detail API";
    const detailResponse = apiResponse(`hosts/${hostID}`);
    await page.goto(`${url.origin}/hosts/${hostID}/details`);
    const detail = await detailResponse;
    assert.equal(detail.status(), 200);
    const { host } = await detail.json();
    assert.equal(host.id, Number(hostID));
    assert.equal(host.mdm.android_provider, "fleet_dpc");
    assert.equal(host.mdm.android_management_mode, "device_owner");
    assert(host.assignment_to);
    if (assignment) assert.equal(host.assignment_to, assignment);
    if (mode === "connectivity") {
      assert.equal(host.status, expectedStatus);
      assert(["unknown", "online", "offline"].includes(expectedStatus));
      const expectedLabel = expectedStatus[0].toUpperCase() + expectedStatus.slice(1);
      for (const selector of [".host-summary-card", ".vitals-card"]) {
        step = `details ${selector} ${expectedStatus}`;
        const cards = page.locator(selector);
        const card = selector === ".vitals-card"
          ? cards.filter({ has: page.getByRole("heading", { name: "Android Agent", exact: true }) })
          : cards;
        const field = card.locator(".data-set").filter({ has: page.getByText("Status", { exact: true }) });
        await field.getByText(expectedLabel, { exact: true }).waitFor();
      }
      const allHosts = { ...JSON.parse(nativeControls), [hostID]: expectedStatus };
      for (const filter of ["unknown", "online", "offline"]) {
        step = `Dashboard filter and count ${filter}`;
        const expected = Object.keys(allHosts).filter((id) => allHosts[id] === filter).map(Number);
        const filterResponse = (path) => page.waitForResponse((response) => {
          const requestUrl = new URL(response.url());
          return requestUrl.pathname === `/api/latest/fleet/${path}` &&
            requestUrl.searchParams.get("status") === filter &&
            response.request().method() === "GET";
        });
        const responses = Promise.all([filterResponse("hosts"), filterResponse("hosts/count")]);
        const query = new URLSearchParams({ status: filter, platform: "android" });
        if (teamID) query.set("fleet_id", teamID);
        await page.goto(`${url.origin}/hosts/manage?${query}`);
        const [listed, counted] = await responses;
        step = `Dashboard ${filter} list response (${listed.status()})`;
        assert.equal(listed.status(), 200);
        step = `Dashboard ${filter} count response (${counted.status()})`;
        assert.equal(counted.status(), 200);
        const { hosts, error } = await listed.json();
        step = `Dashboard ${filter} host stream`;
        assert(!error);
        const { count } = await counted.json();
        const requestParams = new URL(listed.url()).searchParams;
        const scope = ["fleet_id", "label_id", "platform", "mdm_id", "page", "per_page"].map((key) => `${key}=${requestParams.get(key) || "-"}`).join(" ");
        const actual = hosts.map((row) => row.id).sort();
        step = `Dashboard ${filter} host rows (${scope}; expected ${expected.join(",")}, got ${actual.join(",")})`;
        assert.deepEqual(actual, expected.sort());
        step = `Dashboard ${filter} count (expected ${expected.length}, got ${count})`;
        assert.equal(count, expected.length);
        step = `Dashboard ${filter} row status`;
        for (const row of hosts) assert.equal(row.status, filter);
        step = `Dashboard ${filter} displayed rows and count`;
        for (const id of expected) await page.locator(`a[href*="/hosts/${id}/details"]`).first().waitFor();
        if (expected.length > 0) {
          const label = `${expected.length} ${expected.length === 1 ? "host" : "hosts"}`;
          await page.locator(".table-count").filter({ hasText: new RegExp(`^${label}$`) }).waitFor();
        }
        if (expected.includes(Number(hostID))) {
          const link = page.locator(`a[href*="/hosts/${hostID}/details"]`).first();
          assert.equal(await link.getAttribute("title"), expectedLabel);
        }
      }
      console.log(`Edge ${expectedLabel}: native host summary, Android Agent, host rows and filtered counts agree.`);
      return;
    }
    step = "host list and Assignment-To";
    const listResponse = apiResponse("hosts");
    await page.goto(`${url.origin}/hosts/manage`);
    const list = await listResponse;
    assert.equal(list.status(), 200);
    const match = (await list.json()).hosts.find((entry) => entry.id === host.id);
    assert.equal(match?.assignment_to, host.assignment_to);
    assert.equal(match?.status, host.status);
    await page.getByText("Assignment-To", { exact: true }).waitFor();
    await page.getByText(host.assignment_to, { exact: true }).first().waitFor();
    const hostLink = page.locator(`a[href*="/hosts/${hostID}/details"]`).first();
    await hostLink.waitFor();
    if (mode === "observed") {
      assert.equal(await hostLink.getAttribute("title"), host.status === "online" ? "Online" : "Offline");
    }
    step = "Android Agent and device fields";
    await page.goto(`${url.origin}/hosts/${hostID}/details`);
    const card = page.locator(".vitals-card").filter({
      has: page.getByRole("heading", { name: "Android Agent", exact: true }),
    });
    const vitals = page.locator(".vitals-card").filter({
      has: page.getByRole("heading", { name: "Vitals", exact: true }),
    });
    const grid = card.locator(".vitals-card__info-grid");
    const fields = grid.locator(".data-set");
    await card.waitFor();
    await vitals.waitFor();
    if (name) await page.getByText(name, { exact: true }).first().waitFor();
    const report = host.mdm.android_dpc;
    const unreported = mode === "unreported";
    if (mode !== "reported") {
      assert.equal(host.team_id ?? host.fleet_id, 2);
    }
    if (unreported) {
      assert.equal(report.device_owner, null);
      assert.equal(report.last_seen, null);
      assert.equal(report.inventory_at, null);
      assert.equal(report.owner_observed_at, null);
    }
    const values = {
      Status: unreported ? "Unknown" : "Online",
      Management: unreported ? "Unknown" : "Management intact",
      "Expected management": "Device Owner",
      "Last seen": report.last_seen ? null : "Unknown",
      "Inventory updated": report.inventory_at ? null : "Unknown",
      "Last owner observation": report.owner_observed_at ? null : "Unknown",
      Version: report.dpc_version || "Unknown",
      "Assignment-To": host.assignment_to,
    };
    const appearance = (element) => {
      const css = getComputedStyle(element);
      return [css.padding, css.backgroundColor, css.color, css.fontFamily];
    };
    let light;
    for (const theme of ["light", "dark"]) {
      await page.emulateMedia({ colorScheme: theme });
      await page.waitForFunction(
        (dark) => document.body.classList.contains("dark-mode") === dark,
        theme === "dark"
      );
      await page.waitForFunction(() => !document.body.classList.contains("theme-transition"));
      let wideColumns;
      // Fleet's native host-details page is hidden below 768px.
      for (const width of [1440, 768]) {
        const view = `${theme} theme at ${width}px`;
        step = `${view}: native card styles`;
        await page.setViewportSize({ width, height: 1000 });
        assert.deepEqual(await card.evaluate(appearance), await vitals.evaluate(appearance));
        if (width === 1440) {
          const colors = (await card.evaluate(appearance)).slice(1, 3);
          if (theme === "light") light = colors;
          else assert.notDeepEqual(colors, light);
        }
        assert.equal(await fields.count(), 8);
        if (mode === "observed") {
          // Use the real persisted timestamp; never accelerate the tablet's clock.
          const age = await page.evaluate((seen) => Date.now() - Date.parse(seen), report.last_seen);
          const fresh = age >= -60000 && age <= 180000;
          values.Status = fresh ? "Online" : "Offline";
          values.Management = fresh && typeof report.device_owner === "boolean"
            ? report.device_owner ? "Management intact" : "Owner role lost"
            : "Unknown";
        }
        assert.equal(host.status, values.Status.toLowerCase());
        const summaryStatus = page.locator(".host-summary-card .data-set").filter({
          has: page.getByText("Status", { exact: true }),
        });
        await summaryStatus.getByText(values.Status, { exact: true }).waitFor();
        for (const [label, expected] of Object.entries(values)) {
          step = `${view}: ${label}`;
          const field = fields.filter({ has: page.getByText(label, { exact: true }) });
          const value = field.locator("dd");
          await value.waitFor();
          if (expected !== null) assert.equal((await value.innerText()).trim(), expected);
          else {
            const date = value.locator(".date-tooltip");
            await date.waitFor();
            if (width === 1440 && label === "Last seen") {
              await date.hover();
              await value.locator(".date-tooltip-text").waitFor();
              await page.mouse.move(0, 0);
            }
          }
        }
        step = `${view}: grid layout`;
        const layout = await grid.evaluate((element) => {
          const css = getComputedStyle(element);
          const rects = [...element.children].map((child) => child.getBoundingClientRect());
          return {
            display: css.display,
            gap: css.gap,
            columns: new Set(rects.map(({ left }) => left)).size,
            fits: element.scrollWidth <= element.clientWidth + 1,
          };
        });
        assert.equal(layout.display, "grid");
        assert.equal(layout.gap, await vitals.locator(".vitals-card__info-grid").evaluate(
          (element) => getComputedStyle(element).gap
        ));
        assert(layout.fits, "Android Agent grid has horizontal overflow");
        if (width === 1440) {
          assert(layout.columns > 1, "wide Android Agent is not multi-column");
          wideColumns = layout.columns;
        } else {
          assert(layout.columns < wideColumns, "narrow Android Agent did not reflow");
        }
        console.log(`Edge ${theme} ${width}px: ${layout.columns} columns; all eight fields match (${values.Status}).`);
      }
    }
  } finally {
    await browser.close();
  }
}

main().catch((err) => {
  // Avoid exposing browser call logs, fixture credentials or request contents.
  console.error(`Dashboard monitoring failed: ${step} (${err.name})`);
  process.exitCode = 1;
});
