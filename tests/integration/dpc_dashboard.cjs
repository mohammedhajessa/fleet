// Real browser test of the isolated lab. Start at login and navigate both SPA
// entry points. TLS pinning is limited to this disposable loopback certificate.
const assert = require("node:assert/strict");
const { X509Certificate, createHash, randomUUID } = require("node:crypto");
const { readFileSync } = require("node:fs");
const { chromium } = require("playwright");

const apkDigest = "d958cbe075a30b1c280b8252bd7aa1780c81cbe35ea1907810b1928fdb750237";
const dpc = "/api/v1/fleet/android_dpc";
const qrPrefix = "android.app.extra.PROVISIONING_";
let step = "initialization";

async function hashDownload(page, name) {
  const downloaded = page.waitForEvent("download");
  await page.getByRole("link", { name, exact: true }).click();
  const download = await downloaded;
  const hash = createHash("sha256");
  for await (const chunk of await download.createReadStream()) hash.update(chunk);
  assert.equal(hash.digest("hex"), apkDigest);
}

async function withEnrollment(page, managed, assignment, check) {
  await page.getByRole("button", { name: "Add hosts", exact: true }).click();
  const dialog = page.locator(".add-hosts-modal");
  let popup;
  try {
    await dialog.getByRole("tab", { name: "Android", exact: true }).click();
    await dialog.getByText("Fleet DPC (no Google services)", { exact: true }).waitFor();
    if (managed) {
      await dialog.getByText("Company-owned (fully-managed)", { exact: true }).click();
    } else {
      await dialog.getByTestId("enroll-qr-code").locator("svg").waitFor();
    }
    const shared = new URL(await dialog.locator("input[name=enroll-link]").inputValue());
    assert.equal(shared.origin, new URL(page.url()).origin);
    assert.equal(shared.pathname, "/enroll");
    assert.equal(shared.searchParams.get("android_provider"), "fleet_dpc");
    assert.equal(shared.searchParams.get("fully_managed"), managed ? "true" : null);
    popup = await page.context().newPage();
    await popup.goto(shared.href);
    await popup.getByLabel("Employee ID (Assignment-To)").fill(assignment);
    const bootstrap = popup.waitForResponse(response =>
      new URL(response.url()).pathname === `${dpc}/bootstrap`);
    await popup.getByRole("button", { name: "Continue", exact: true }).click();
    const response = await bootstrap;
    assert.equal(response.status(), 200);
    return await check(popup, await response.json());
  } finally {
    if (popup) await popup.close();
    await dialog.getByRole("button", { name: "Close", exact: true }).click();
  }
}

async function enrollmentResult(page, token, assignment, mode) {
  return page.evaluate(async ({ path, token, assignment, mode, device }) => {
    const response = await fetch(path, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        token,
        assignment_to: assignment,
        device_identifier: device,
        management_mode: mode,
        dpc_version: "1.0.0",
        hostname: "P4-03 Dashboard synthetic device",
      }),
    });
    return { status: response.status, hasSecret: Boolean((await response.json()).secret) };
  }, { path: `${dpc}/enroll`, token, assignment, mode, device: `android-${randomUUID()}` });
}

async function main() {
  const [browserPath, passwordFile, certFile, base = "https://localhost:19184"] =
    process.argv.slice(2);
  const origin = new URL(base).origin;
  assert.equal(new URL(base).protocol, "https:");
  const cert = new X509Certificate(readFileSync(certFile));
  const spki = createHash("sha256").update(
    cert.publicKey.export({ type: "spki", format: "der" })
  ).digest("base64");
  const browser = await chromium.launch({
    executablePath: browserPath,
    args: ["--disable-background-networking", `--ignore-certificate-errors-spki-list=${spki}`],
  });
  try {
    const context = await browser.newContext({ serviceWorkers: "block" });
    await context.route("**/*", route => new URL(route.request().url()).origin === origin
      ? route.continue()
      : route.abort());
    const page = await context.newPage();
    step = "Dashboard login";
    await page.goto(`${origin}/login`);
    await page.locator("input[type=email]").fill("operator@fleet-platform.invalid");
    await page.locator("input[type=password]").fill(readFileSync(passwordFile, "utf8"));
    await page.getByRole("button", { name: "Log in", exact: true }).click();
    await page.waitForURL(url => url.pathname !== "/login");

    step = "MDM settings navigation and APK download";
    const menu = page.getByTestId("user-menu");
    await menu.locator(".user-menu-select__control").click();
    await menu.getByRole("menuitem", { name: "Integrations", exact: true }).click();
    await page.getByRole("link", { name: "MDM", exact: true }).click();
    await page.getByRole("link", { name: "Fleet DPC enrollment settings" }).click();
    const section = page.getByRole("region", { name: "Fleet DPC enrollment settings" });
    await section.getByRole("heading", { name: "Fleet DPC enrollment" }).waitFor();
    assert.equal(await section.getByLabel("Fleet DPC server address").inputValue(), origin);
    assert.equal(await section.getByLabel("Published APK SHA-256").inputValue(), apkDigest);
    await hashDownload(page, "Download Fleet DPC APK");
    await page.getByRole("heading", { name: "Android Enterprise", exact: true }).waitFor();
    const signup = page.waitForResponse(response =>
      new URL(response.url()).pathname.endsWith("/android_enterprise/signup_url"));
    await page.getByRole("button", { name: "Connect", exact: true }).click();
    const signupResponse = await signup;
    assert.equal(signupResponse.status(), 400);
    const nativeError = await signupResponse.text();
    assert.match(nativeError, /Android Enterprise cannot be enabled with localhost server URL/i);
    console.log("Settings → MDM → Android: DPC configuration and APK verified; native Google Connect reached its loopback guard");

    await section.getByRole("link", { name: "Go to Hosts" }).click();
    await page.getByRole("button", { name: "Add hosts", exact: true }).waitFor();

    step = "Hosts Android managed provisioning";
    const managedId = `LAB-${randomUUID()}`;
    await withEnrollment(page, true, managedId, async (popup, data) => {
      const qr = popup.locator("svg").filter({
        has: popup.locator("title", { hasText: "Fleet DPC provisioning QR code" }),
      });
      await qr.locator("path").last().waitFor({ state: "attached" });
      const payload = JSON.parse(data.provisioning_payload);
      assert.equal(payload[`${qrPrefix}DEVICE_ADMIN_PACKAGE_CHECKSUM`],
        Buffer.from(apkDigest, "hex").toString("base64url"));
      assert.equal(payload[`${qrPrefix}DEVICE_ADMIN_PACKAGE_DOWNLOAD_LOCATION`], origin + dpc + "/apk");
      const extras = payload[`${qrPrefix}DEVICE_ADMIN_EXTRAS_BUNDLE`];
      assert.equal(extras.assignment_to, managedId);
      assert.deepEqual(await enrollmentResult(popup, extras.enroll_token, managedId, "device_owner"),
        { status: 200, hasSecret: true });
    });

    step = "Hosts Android BYOD and unique Assignment-To";
    const verifyBYOD = (assignment, status) => async (popup, data) => {
      const link = new URL(await popup.getByRole("link", {
        name: "Create work profile", exact: true,
      }).getAttribute("href"));
      assert.equal(link.protocol, "fleetdpc:");
      assert.equal(link.searchParams.get("assignment_to"), assignment);
      assert.equal(link.searchParams.get("enroll_token"), data.enrollment_token);
      assert.deepEqual(await enrollmentResult(popup, data.enrollment_token, assignment, "profile_owner"),
        { status, hasSecret: status === 200 });
    };
    const byodId = `LAB-${randomUUID()}+&`;
    await withEnrollment(page, false, byodId, async (popup, data) => {
      await hashDownload(popup, "Install Fleet DPC");
      await verifyBYOD(byodId, 200)(popup, data);
    });
    await withEnrollment(page, false, managedId, verifyBYOD(managedId, 409));
    console.log("Hosts → Add hosts → Android: managed SVG QR, BYOD APK/deep link, two synthetic enrollments and duplicate Assignment-To denial passed");
  } finally {
    await browser.close();
  }
}

main().catch(error => {
  // Browser error objects can include enrollment URLs and session credentials.
  console.error(`${step}: ${error.name}`);
  process.exitCode = 1;
});
