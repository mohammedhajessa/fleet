// Run with the composed template path and Fleet's frozen jsdom dependency.
const assert = require("node:assert/strict");
const { readFileSync } = require("node:fs");
const { test } = require("node:test");
const { JSDOM } = require("jsdom");

const page = readFileSync(process.argv[2], "utf8")
  .replaceAll("{{.URLPrefix}}", "/fleet")
  .replaceAll("{{.AndroidMDMEnabled}}", "true")
  .replaceAll("{{.ErrorMessage}}", "")
  .replace('import("/fleet/assets/fleet-dpc-enrollment-qr.js")', "window.testQRModule");

async function open(query, allowed = true, employeeID) {
  const calls = [];
  const qr = [];
  const server = "https://fixture.invalid/fleet";
  const dom = new JSDOM(page, {
    url: `${server}/enroll?enroll_secret=fixture&${query}`,
    runScripts: "dangerously",
    beforeParse(window) {
      window.QRCode = { toCanvas: (_, text) => qr.push(text) };
      window.testQRModule = { renderQR: (_, text) => qr.push(text) };
      window.fetch = async (path, options) => {
        calls.push({path, options});
        const mode = options.body && JSON.parse(options.body).management_mode;
        return {ok: allowed, json: async () => ({
          enrollment_token: "opaque+a", server_url: server, management_mode: mode,
          apk_url: `${server}/api/v1/fleet/android_dpc/apk`,
          provisioning_payload: "custom-qr", android_enrollment_qr_code: "native-qr",
        })};
      };
    },
  });
  await new Promise(resolve => setImmediate(resolve));
  const root = dom.window.document.querySelector("#main-content");
  if (employeeID !== undefined) {
    assert.equal(calls.length, 0);
    const input = root.querySelector('input[name="assignment_to"]');
    input.value = employeeID;
    root.querySelector("form").requestSubmit();
    await new Promise(resolve => setImmediate(resolve));
  }
  return { calls, qr, root };
}

test("BYOD handoff keeps the prefix and encodes the token once", async () => {
  const { calls, root } = await open("android_provider=fleet_dpc&fully_managed=false", true, "  LAB+A&B  ");
  assert.equal(calls.length, 1);
  assert.equal(calls[0].path, "/fleet/api/v1/fleet/android_dpc/bootstrap");
  assert.equal(calls[0].options.credentials, "same-origin");
  const link = new URL(root.querySelector(".enroll-link").href);
  assert.equal(link.protocol, "fleetdpc:");
  assert.equal(link.searchParams.get("enroll_token"), "opaque+a");
  assert.equal(link.searchParams.get("management_mode"), "profile_owner");
  assert.equal(link.searchParams.get("assignment_to"), "LAB+A&B");
  assert.equal(root.querySelector(".download-link").pathname, "/fleet/api/v1/fleet/android_dpc/apk");
});

test("managed Assignment-To and native QR stay separate", async () => {
  const custom = await open("android_provider=fleet_dpc&fully_managed=true&assignment_to=A%26B");
  assert.deepEqual(custom.qr, ["custom-qr"]);
  assert.equal(JSON.parse(custom.calls[0].options.body).assignment_to, "A&B");
  for (const query of ["fully_managed=true", "fully_managed=true&android_provider=google"]) {
    const native = await open(query);
    assert.deepEqual(native.qr, ["native-qr"]);
    assert.match(native.calls[0].path, /android_enterprise\/enrollment_token/);
  }
});

test("denied bootstrap never falls through to Google or publishes a link", async () => {
  const {calls, root} = await open("android_provider=fleet_dpc&assignment_to=LAB-1", false);
  assert.equal(calls.length, 1);
  assert.equal(root.querySelector(".enroll-link"), null);
  assert.match(root.textContent, /contact your IT admin/i);
});
