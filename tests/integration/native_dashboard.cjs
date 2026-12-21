// Run from the Windows host with the lab's Playwright package and Edge.
const assert = require("node:assert/strict");
const { readFileSync } = require("node:fs");
const { chromium } = require("playwright");

async function check() {
  const [browserPath, passwordFile, mode, port = "19184"] = process.argv.slice(2);
  assert.match(port, /^\d{4,5}$/);
  assert.ok(["free", "premium"].includes(mode));
  const origin = `http://127.0.0.1:${port}`;
  const browser = await chromium.launch({
    executablePath: browserPath,
    args: ["--disable-background-networking"],
  });
  try {
    const context = await browser.newContext({ serviceWorkers: "block" });
    await context.route("**/*", route => {
      if (new URL(route.request().url()).origin === origin) return route.continue();
      return route.abort();
    });
    const page = await context.newPage();
    await page.goto(`${origin}/login`);
    await page.locator("input[type=email]").fill("operator@fleet-platform.invalid");
    await page.locator("input[type=password]").fill(readFileSync(passwordFile, "utf8"));
    const login = page.waitForResponse(response =>
      /\/fleet\/login$/.test(new URL(response.url()).pathname));
    await page.getByRole("button", { name: "Log in", exact: true }).click();
    assert.equal((await login).status(), 200);
    await page.waitForURL(url => url.pathname !== "/login");
    await page.goto(`${origin}/settings/fleets`);
    if (mode === "free") {
      await page.getByText("Access denied.", { exact: true }).waitFor();
    } else {
      await page.getByText("Fixture A", { exact: true }).first().waitFor();
      await page.getByText("Fixture B", { exact: true }).first().waitFor();
    }
    console.log(`${mode}: native Dashboard login and fleets deep link passed`);
  } finally {
    await browser.close();
  }
}

check().catch(error => {
  // Do not print browser traces, which may include login input.
  console.error(`${error.name}: native Dashboard case failed`);
  process.exitCode = 1;
});
