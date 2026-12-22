import React, { useContext, useState } from "react";
import { useQuery } from "react-query";

import Button from "components/buttons/Button";
import Card from "components/Card";
import CardHeader from "components/CardHeader";
import InputField from "components/forms/fields/InputField";
import { HumanTimeDiffWithDateTip } from "components/HumanTimeDiffWithDateTip";
import Spinner from "components/Spinner";
import StatusIndicator from "components/StatusIndicator";
import TooltipTruncatedText from "components/TooltipTruncatedText";
import { AppContext } from "context/app";
import { isDpcHost } from "fleetcustom/DpcMonitoring";
import { IHost } from "interfaces/host";
import sendRequest, { sendRequestWithProgress } from "services";

export interface IDpcAppAssignment {
  id: number;
  app_id: number;
  scope_type: "global" | "team" | "host";
  scope_id: number;
  policy: "available" | "unavailable" | "required";
  updated_at: string;
}

export interface IDpcApp {
  id: number;
  package_name: string;
  app_name: string;
  version_code: string;
  real_version_code: number;
  version_name: string;
  file_name: string;
  sha256: string;
  size_bytes: number;
  apk_url?: string;
  global_policy: string;
  assignments?: IDpcAppAssignment[];
  created_at: string;
  updated_at: string;
}

export interface IDpcHostApp extends IDpcApp {
  effective_policy: string;
  effective_scope: string;
  host_policy: string;
  team_policy: string;
  installed: boolean;
  installed_package_name?: string;
  installed_version_code?: number;
  installed_version_name?: string;
  update_available: boolean;
  last_command_uuid?: string;
  last_command_type?: string;
  last_command_status?: string;
  last_command_error?: string;
  last_command_at?: string;
}

const formatBytes = (bytes: number): string => {
  if (!Number.isFinite(bytes) || bytes <= 0) return "0 B";
  if (bytes >= 1024 * 1024) return `${(bytes / (1024 * 1024)).toFixed(1)} MB`;
  if (bytes >= 1024) return `${Math.round(bytes / 1024)} KB`;
  return `${bytes} B`;
};

const extractError = (err: unknown, fallback: string): string => {
  if (err && typeof err === "object") {
    const resp = err as { data?: { error?: string }; message?: string };
    if (resp.data?.error) return resp.data.error;
    if (resp.message) return resp.message;
  }
  return fallback;
};

type IndicatorTone = "success" | "warning" | "error" | "indeterminate";

const policyIndicator = (policy: string): IndicatorTone => {
  if (policy === "available" || policy === "required") return "success";
  if (policy === "unavailable") return "error";
  return "indeterminate";
};

const commandIndicator = (status?: string): IndicatorTone => {
  if (status === "acknowledged") return "success";
  if (status === "error") return "error";
  return "indeterminate";
};

const tableWrapperStyle: React.CSSProperties = {
  overflowX: "auto",
  width: "100%",
};

const tableStyle: React.CSSProperties = {
  width: "100%",
  borderCollapse: "collapse",
  fontSize: "13px",
};

const cellStyle: React.CSSProperties = {
  padding: "12px 14px",
  borderBottom: "1px solid var(--ui-fleet-black-10, #e2e4ea)",
  textAlign: "left",
  verticalAlign: "middle",
};

const headerCellStyle: React.CSSProperties = {
  ...cellStyle,
  fontWeight: 700,
  fontSize: "12px",
  opacity: 0.85,
};

const selectStyle: React.CSSProperties = {
  padding: "6px 8px",
  borderRadius: "4px",
  border: "1px solid var(--ui-fleet-black-25, #c5c7d1)",
  background: "transparent",
  color: "inherit",
  fontSize: "13px",
};

export const SoftwareDpcAppsPage = () => {
  const { isGlobalAdmin, isGlobalMaintainer } = useContext(AppContext);
  const canManageCatalog = Boolean(isGlobalAdmin || isGlobalMaintainer);

  const [search, setSearch] = useState("");
  const [selectedFile, setSelectedFile] = useState<File | null>(null);
  const [appName, setAppName] = useState("");
  const [globalPolicy, setGlobalPolicy] = useState("available");
  const [uploading, setUploading] = useState(false);
  const [uploadPct, setUploadPct] = useState<number | null>(null);
  const [busyAppId, setBusyAppId] = useState<number | null>(null);
  const [feedback, setFeedback] = useState<string | null>(null);
  const [errorMsg, setErrorMsg] = useState<string | null>(null);

  const { data, isLoading, error, refetch } = useQuery<{ apps: IDpcApp[] }>(
    ["fleet-dpc-apps", search],
    () =>
      sendRequest(
        "GET",
        search.trim()
          ? `/v1/fleet/android_dpc/apps?query=${encodeURIComponent(search.trim())}`
          : "/v1/fleet/android_dpc/apps"
      ),
    { keepPreviousData: true, retry: false }
  );

  const apps = data?.apps || [];

  const handleUpload = async (evt: React.FormEvent) => {
    evt.preventDefault();
    if (!selectedFile || !canManageCatalog) return;
    setUploading(true);
    setUploadPct(0);
    setErrorMsg(null);
    setFeedback(null);
    try {
      const form = new FormData();
      form.append("apk", selectedFile, selectedFile.name);
      if (appName.trim()) form.append("app_name", appName.trim());
      if (globalPolicy && globalPolicy !== "none") {
        form.append("global_policy", globalPolicy);
      }
      await sendRequestWithProgress({
        method: "POST",
        path: "/v1/fleet/android_dpc/apps",
        data: form,
        onUploadProgress: (progressEvt) => {
          if (progressEvt.total && progressEvt.total > 0) {
            setUploadPct(Math.round((progressEvt.loaded * 100) / progressEvt.total));
          }
        },
      });
      setSelectedFile(null);
      setAppName("");
      setFeedback("APK uploaded and verified.");
      await refetch();
    } catch (err) {
      setErrorMsg(extractError(err, "Could not upload APK."));
    } finally {
      setUploading(false);
      setUploadPct(null);
    }
  };

  const handleGlobalPolicyChange = async (app: IDpcApp, nextPolicy: string) => {
    if (!canManageCatalog) return;
    setBusyAppId(app.id);
    setErrorMsg(null);
    setFeedback(null);
    try {
      if (nextPolicy === "none") {
        await sendRequest(
          "DELETE",
          `/v1/fleet/android_dpc/apps/${app.id}/assignments?scope_type=global&scope_id=0`
        );
      } else {
        await sendRequest(
          "PUT",
          `/v1/fleet/android_dpc/apps/${app.id}/assignments`,
          { scope_type: "global", scope_id: 0, policy: nextPolicy }
        );
      }
      setFeedback(`Updated global policy for ${app.app_name}.`);
      await refetch();
    } catch (err) {
      setErrorMsg(extractError(err, "Could not update app assignment."));
    } finally {
      setBusyAppId(null);
    }
  };

  const handleReplaceApk = async (app: IDpcApp, file: File) => {
    if (!canManageCatalog) return;
    setBusyAppId(app.id);
    setErrorMsg(null);
    setFeedback(null);
    try {
      const form = new FormData();
      form.append("apk", file, file.name);
      await sendRequestWithProgress({
        method: "PUT",
        path: `/v1/fleet/android_dpc/apps/${app.id}`,
        data: form,
      });
      setFeedback(`Updated APK binary for ${app.app_name}.`);
      await refetch();
    } catch (err) {
      setErrorMsg(extractError(err, "Could not update APK."));
    } finally {
      setBusyAppId(null);
    }
  };

  const handleDelete = async (app: IDpcApp) => {
    if (!canManageCatalog) return;
    setBusyAppId(app.id);
    setErrorMsg(null);
    setFeedback(null);
    try {
      await sendRequest("DELETE", `/v1/fleet/android_dpc/apps/${app.id}`);
      setFeedback(`Removed ${app.app_name} from the DPC catalog.`);
      await refetch();
    } catch (err) {
      setErrorMsg(extractError(err, "Could not remove app."));
    } finally {
      setBusyAppId(null);
    }
  };

  return (
    <div className="dpc-apps-page" style={{ display: "flex", flexDirection: "column", gap: "20px" }}>
      {canManageCatalog && (
        <Card paddingSize="large">
          <CardHeader
            header="Upload Android DPC APK"
            subheader="Package name, real version code, and SHA-256 are parsed and verified directly from the uploaded APK."
          />
          <form
            onSubmit={handleUpload}
            style={{ display: "flex", flexWrap: "wrap", gap: "16px", alignItems: "flex-end", marginTop: "12px" }}
          >
            <div>
              <label htmlFor="dpc-apk-file" style={{ display: "block", fontSize: "13px", fontWeight: 700, marginBottom: "6px" }}>
                APK file
              </label>
              <input
                id="dpc-apk-file"
                type="file"
                accept=".apk,application/vnd.android.package-archive"
                disabled={uploading}
                onChange={(e) => setSelectedFile(e.target.files?.[0] || null)}
              />
            </div>
            <div style={{ minWidth: "220px", flex: "1 1 220px" }}>
              <InputField
                name="dpc-app-name"
                label="Display name (optional)"
                placeholder="Defaults to package name"
                value={appName}
                onChange={(val: string) => setAppName(val)}
                disabled={uploading}
              />
            </div>
            <div>
              <label htmlFor="dpc-global-policy" style={{ display: "block", fontSize: "13px", fontWeight: 700, marginBottom: "6px" }}>
                Global catalog policy
              </label>
              <select
                id="dpc-global-policy"
                value={globalPolicy}
                onChange={(e) => setGlobalPolicy(e.target.value)}
                disabled={uploading}
                style={selectStyle}
              >
                <option value="available">Available to all devices</option>
                <option value="required">Required on all devices</option>
                <option value="unavailable">Unavailable (hidden)</option>
                <option value="none">None (assign per team/host)</option>
              </select>
            </div>
            <div>
              <Button
                type="submit"
                disabled={!selectedFile || uploading}
                isLoading={uploading}
                loadingText={uploadPct !== null ? `Uploading ${uploadPct}%` : "Uploading"}
              >
                Upload APK
              </Button>
            </div>
          </form>
        </Card>
      )}

      <Card paddingSize="large">
        <div style={{ display: "flex", flexWrap: "wrap", justifyContent: "space-between", alignItems: "center", gap: "12px", marginBottom: "12px" }}>
          <CardHeader
            header="Android DPC App Catalog"
            subheader="Managed APKs served directly to enrolled Fleet DPC devices via Keystore-signed requests."
          />
          <div style={{ minWidth: "240px" }}>
            <InputField
              name="dpc-apps-search"
              placeholder="Search by app or package name"
              value={search}
              onChange={(val: string) => setSearch(val)}
            />
          </div>
        </div>

        {feedback && <p role="status" style={{ marginBottom: "12px" }}>{feedback}</p>}
        {(errorMsg || error) && (
          <p role="alert" style={{ color: "var(--ui-error, #d66c7b)", marginBottom: "12px" }}>
            {errorMsg || "Could not load Android DPC catalog."}
          </p>
        )}

        {isLoading ? (
          <Spinner />
        ) : apps.length === 0 ? (
          <p style={{ opacity: 0.75 }}>
            {search.trim()
              ? "No Android DPC apps match your search."
              : "No Android DPC apps uploaded yet."}
          </p>
        ) : (
          <div style={tableWrapperStyle}>
            <table style={tableStyle}>
              <thead>
                <tr>
                  <th style={headerCellStyle}>Application</th>
                  <th style={headerCellStyle}>Version</th>
                  <th style={headerCellStyle}>Size &amp; SHA-256</th>
                  <th style={headerCellStyle}>Global Policy</th>
                  <th style={headerCellStyle}>Updated</th>
                  {canManageCatalog && <th style={headerCellStyle}>Actions</th>}
                </tr>
              </thead>
              <tbody>
                {apps.map((app) => (
                  <tr key={app.id}>
                    <td style={cellStyle}>
                      <div style={{ fontWeight: 700 }}>
                        <TooltipTruncatedText value={app.app_name} />
                      </div>
                      <div style={{ fontSize: "12px", opacity: 0.75 }}>
                        <TooltipTruncatedText value={app.package_name} />
                      </div>
                    </td>
                    <td style={cellStyle}>
                      <div>{app.version_name}</div>
                      <div style={{ fontSize: "12px", opacity: 0.75 }}>
                        code {app.real_version_code}
                      </div>
                    </td>
                    <td style={cellStyle}>
                      <div>{formatBytes(app.size_bytes)}</div>
                      <div style={{ fontSize: "12px", fontFamily: "monospace", opacity: 0.75 }}>
                        {app.sha256.slice(0, 12)}…
                      </div>
                    </td>
                    <td style={cellStyle}>
                      {canManageCatalog ? (
                        <select
                          aria-label={`Global policy for ${app.app_name}`}
                          value={app.global_policy || "none"}
                          disabled={busyAppId === app.id}
                          onChange={(e) => handleGlobalPolicyChange(app, e.target.value)}
                          style={selectStyle}
                        >
                          <option value="available">Available</option>
                          <option value="required">Required</option>
                          <option value="unavailable">Unavailable</option>
                          <option value="none">Unassigned</option>
                        </select>
                      ) : (
                        <StatusIndicator
                          value={app.global_policy || "Unassigned"}
                          indicator={policyIndicator(app.global_policy)}
                        />
                      )}
                    </td>
                    <td style={cellStyle}>
                      <HumanTimeDiffWithDateTip timeString={app.updated_at} />
                    </td>
                    {canManageCatalog && (
                      <td style={cellStyle}>
                        <div style={{ display: "flex", gap: "8px", flexWrap: "wrap", alignItems: "center" }}>
                          <label style={{ cursor: "pointer", fontSize: "13px", textDecoration: "underline" }}>
                            Update APK
                            <input
                              type="file"
                              accept=".apk,application/vnd.android.package-archive"
                              style={{ display: "none" }}
                              disabled={busyAppId === app.id}
                              onChange={(e) => {
                                const f = e.target.files?.[0];
                                if (f) handleReplaceApk(app, f);
                                e.target.value = "";
                              }}
                            />
                          </label>
                          <Button
                            variant="alert"
                            disabled={busyAppId === app.id}
                            onClick={() => handleDelete(app)}
                          >
                            Remove
                          </Button>
                        </div>
                      </td>
                    )}
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </Card>
    </div>
  );
};

export const DpcHostApps = ({
  host,
  canManageApps,
}: {
  host: IHost;
  canManageApps: boolean;
}) => {
  const [busyAppId, setBusyAppId] = useState<number | null>(null);
  const [feedback, setFeedback] = useState<string | null>(null);
  const [errorMsg, setErrorMsg] = useState<string | null>(null);

  const enabled = isDpcHost(host);
  const { data, isLoading, error, refetch } = useQuery<{ apps: IDpcHostApp[] }>(
    ["fleet-dpc-host-apps", host.id],
    () => sendRequest("GET", `/v1/fleet/android_dpc/hosts/${host.id}/apps`),
    { enabled, retry: false }
  );

  if (!enabled) return null;

  const apps = data?.apps || [];

  const triggerAction = async (app: IDpcHostApp, kind: "install" | "uninstall") => {
    setBusyAppId(app.id);
    setErrorMsg(null);
    setFeedback(null);
    try {
      const actionBody =
        kind === "install"
          ? { action: app.installed && app.update_available ? "update_app" : "install_app" }
          : undefined;
      await sendRequest(
        "POST",
        `/v1/fleet/android_dpc/hosts/${host.id}/apps/${app.id}/${kind}`,
        actionBody
      );
      setFeedback(
        kind === "install"
          ? `Queued ${app.installed && app.update_available ? "update" : "install"} for ${app.app_name}.`
          : `Queued uninstall for ${app.app_name}.`
      );
      await refetch();
    } catch (err) {
      setErrorMsg(extractError(err, `Could not queue ${kind} for ${app.app_name}.`));
    } finally {
      setBusyAppId(null);
    }
  };

  const setHostOverride = async (app: IDpcHostApp, policy: string) => {
    setBusyAppId(app.id);
    setErrorMsg(null);
    setFeedback(null);
    try {
      if (policy === "inherit") {
        await sendRequest(
          "DELETE",
          `/v1/fleet/android_dpc/apps/${app.id}/assignments?scope_type=host&scope_id=${host.id}`
        );
      } else {
        await sendRequest(
          "PUT",
          `/v1/fleet/android_dpc/apps/${app.id}/assignments`,
          { scope_type: "host", scope_id: host.id, policy }
        );
      }
      setFeedback(`Updated host policy override for ${app.app_name}.`);
      await refetch();
    } catch (err) {
      setErrorMsg(extractError(err, "Could not update host override."));
    } finally {
      setBusyAppId(null);
    }
  };

  return (
    <div style={{ marginTop: "20px" }}>
      <Card paddingSize="xlarge">
        <CardHeader
          header="Android DPC Apps"
          subheader="Catalog availability, observed installation state, and durable per-host install/uninstall actions."
        />

        {feedback && <p role="status" style={{ marginTop: "10px" }}>{feedback}</p>}
        {(errorMsg || error) && (
          <p role="alert" style={{ color: "var(--ui-error, #d66c7b)", marginTop: "10px" }}>
            {errorMsg || "Could not load Android DPC apps for this host."}
          </p>
        )}

        {isLoading ? (
          <Spinner />
        ) : apps.length === 0 ? (
          <p style={{ marginTop: "12px", opacity: 0.75 }}>
            No Android DPC catalog apps are available yet. Upload APKs under Software → Android DPC Apps.
          </p>
        ) : (
          <div style={{ ...tableWrapperStyle, marginTop: "12px" }}>
            <table style={tableStyle}>
              <thead>
                <tr>
                  <th style={headerCellStyle}>Application</th>
                  <th style={headerCellStyle}>Observed State</th>
                  <th style={headerCellStyle}>Catalog Policy</th>
                  <th style={headerCellStyle}>Latest Action</th>
                  {canManageApps && <th style={headerCellStyle}>Actions</th>}
                </tr>
              </thead>
              <tbody>
                {apps.map((app) => {
                  const stateLabel = !app.installed
                    ? "Not installed"
                    : app.update_available
                    ? "Update available"
                    : "Installed";
                  const stateTone: IndicatorTone = !app.installed
                    ? "indeterminate"
                    : app.update_available
                    ? "warning"
                    : "success";
                return (
                  <tr key={app.id}>
                    <td style={cellStyle}>
                      <div style={{ fontWeight: 700 }}>
                        <TooltipTruncatedText value={app.app_name} />
                      </div>
                      <div style={{ fontSize: "12px", opacity: 0.75 }}>
                        {app.package_name} · v{app.version_name} ({app.real_version_code})
                      </div>
                    </td>
                    <td style={cellStyle}>
                      <StatusIndicator value={stateLabel} indicator={stateTone} />
                      {app.installed && (
                        <div style={{ fontSize: "12px", opacity: 0.75 }}>
                          Installed: {app.installed_version_name || app.installed_version_code}
                        </div>
                      )}
                    </td>
                    <td style={cellStyle}>
                      <StatusIndicator
                        value={
                          app.effective_policy === "none"
                            ? "Not assigned"
                            : `${app.effective_policy} (${app.effective_scope})`
                        }
                        indicator={policyIndicator(app.effective_policy)}
                      />
                      {canManageApps && (
                        <div style={{ marginTop: "6px" }}>
                          <select
                            aria-label={`Host override for ${app.app_name}`}
                            value={app.host_policy && app.host_policy !== "none" ? app.host_policy : "inherit"}
                            disabled={busyAppId === app.id}
                            onChange={(e) => setHostOverride(app, e.target.value)}
                            style={selectStyle}
                          >
                            <option value="inherit">Inherit ({app.effective_scope === "host" ? "global/team" : app.effective_policy})</option>
                            <option value="available">Host: Available</option>
                            <option value="required">Host: Required</option>
                            <option value="unavailable">Host: Unavailable</option>
                          </select>
                        </div>
                      )}
                    </td>
                    <td style={cellStyle}>
                      {app.last_command_status ? (
                        <div>
                          <StatusIndicator
                            value={`${app.last_command_type} · ${app.last_command_status}`}
                            indicator={commandIndicator(app.last_command_status)}
                          />
                          {app.last_command_at && (
                            <div style={{ fontSize: "12px", opacity: 0.75 }}>
                              <HumanTimeDiffWithDateTip timeString={app.last_command_at} />
                            </div>
                          )}
                          {app.last_command_error && (
                            <div style={{ fontSize: "12px", color: "var(--ui-error, #d66c7b)" }}>
                              <TooltipTruncatedText value={app.last_command_error} />
                            </div>
                          )}
                        </div>
                      ) : (
                        <span style={{ opacity: 0.6 }}>None</span>
                      )}
                    </td>
                    {canManageApps && (
                      <td style={cellStyle}>
                        <div style={{ display: "flex", gap: "8px", flexWrap: "wrap" }}>
                          <Button
                            variant="default"
                            disabled={busyAppId === app.id}
                            onClick={() => triggerAction(app, "install")}
                          >
                            {app.installed && app.update_available ? "Update" : "Install"}
                          </Button>
                          {app.installed && (
                            <Button
                              variant="secondary"
                              disabled={busyAppId === app.id}
                              onClick={() => triggerAction(app, "uninstall")}
                            >
                              Uninstall
                            </Button>
                          )}
                        </div>
                      </td>
                    )}
                  </tr>
                );
              })}
            </tbody>
          </table>
          </div>
        )}
      </Card>
    </div>
  );
};
