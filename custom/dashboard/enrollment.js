// Inserted inside Fleet's nonce-bearing enrollment handler after setup and error checks.
const dpcParams = new URLSearchParams(window.location.search);
if (dpcParams.get("android_provider") === "fleet_dpc") {
  const managed = dpcParams.get("fully_managed") === "true";
  const mode = managed ? "device_owner" : "profile_owner";
  try {
    const response = await fetch("{{.URLPrefix}}/api/v1/fleet/android_dpc/bootstrap", {
      method: "POST",
      credentials: "same-origin",
      redirect: "error",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        enroll_secret: getEnrollmentSecret(),
        management_mode: mode,
        assignment_to: dpcParams.get("assignment_to") || "",
      }),
    });
    if (!response.ok) throw new Error();
    const data = await response.json();
    const server = new URL(data.server_url);
    if (server.origin !== window.location.origin || server.protocol !== "https:" ||
        data.management_mode !== mode || !data.enrollment_token) throw new Error();
    if (managed) {
      if (!data.provisioning_payload) throw new Error();
      renderContent("fully-managed-template");
      renderQRCode(data.provisioning_payload, document.querySelector(".qr-code"),
        { width: 245, color: { dark: "#515774", light: "#fff" } });
    } else {
      if (data.apk_url !== data.server_url + "/api/v1/fleet/android_dpc/apk") throw new Error();
      const link = new URL("fleetdpc://enroll");
      link.searchParams.set("server_url", data.server_url);
      link.searchParams.set("enroll_token", data.enrollment_token);
      link.searchParams.set("management_mode", mode);
      renderContent("android-template");
      const enroll = document.querySelector(".android-content .enroll-link");
      const download = document.createElement("a");
      download.className = "download-link";
      download.textContent = "Install Fleet DPC";
      download.href = data.apk_url;
      enroll.before(download);
      enroll.textContent = "Create work profile";
      enroll.href = link.href;
      enroll.removeAttribute("target");
      enroll.parentElement.querySelector("p").textContent =
        "Install Fleet DPC, then create your work profile.";
    }
  } catch {
    renderError("Couldn't start Fleet DPC enrollment.", "Contact your IT admin.");
  }
  return;
}
