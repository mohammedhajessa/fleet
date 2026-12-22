import React, { useCallback, useContext, useMemo, useState } from "react";
import { useQuery } from "react-query";
import { InjectedRouter } from "react-router";
import { CellProps, Column } from "react-table";

import ActionsDropdown from "components/ActionsDropdown";
import Button from "components/buttons/Button";
import Card from "components/Card";
import CardHeader from "components/CardHeader";
import EmptyState from "components/EmptyState";
import FileUploader from "components/FileUploader";
import DropdownWrapper from "components/forms/fields/DropdownWrapper";
import InputField from "components/forms/fields/InputField";
import Radio from "components/forms/fields/Radio";
import { HumanTimeDiffWithDateTip } from "components/HumanTimeDiffWithDateTip";
import InfoBanner from "components/InfoBanner";
import Modal from "components/Modal";
import Spinner from "components/Spinner";
import StatusIndicator from "components/StatusIndicator";
import TableContainer from "components/TableContainer";
import HeaderCell from "components/TableContainer/DataTable/HeaderCell";
import TableCount from "components/TableContainer/TableCount";
import { notify } from "components/ToastNotification";
import TooltipTruncatedText from "components/TooltipTruncatedText";
import { AppContext } from "context/app";
import { isDpcHost } from "fleetcustom/DpcMonitoring";
import { IDropdownOption } from "interfaces/dropdownOption";
import { IHost } from "interfaces/host";
import PATHS from "router/paths";
import sendRequest, { sendRequestWithProgress } from "services";

export interface IDpcAppAssignment {
  id: number;
  app_id: number;
  scope_type: "global" | "team" | "host";
  scope_id: number;
  policy: "available" | "unavailable" | "required" | "uninstall";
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

interface IDpcHostSummary {
  id: number;
  hostname: string;
  assignment_to: string;
  team_id: number;
  management_mode: string;
}

type IndicatorTone = "success" | "warning" | "error" | "indeterminate";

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

const policyLabel = (policy: string): string => {
  if (policy === "required") return "Required";
  if (policy === "available") return "Available";
  if (policy === "uninstall") return "Uninstall";
  if (policy === "unavailable") return "Unavailable";
  return "Unassigned";
};

const policyIndicator = (policy: string): IndicatorTone => {
  if (policy === "required" || policy === "available") return "success";
  if (policy === "uninstall" || policy === "unavailable") return "error";
  return "indeterminate";
};

const commandIndicator = (status?: string): IndicatorTone => {
  if (status === "acknowledged") return "success";
  if (status === "error") return "error";
  return "indeterminate";
};

const formatHostOptionLabel = (h: IDpcHostSummary): string => {
  const name = h.hostname || `Host #${h.id}`;
  return h.assignment_to
    ? `${name} (#${h.id} · ${h.assignment_to})`
    : `${name} (#${h.id})`;
};

const useDpcHosts = (enabled: boolean) =>
  useQuery<{ hosts: IDpcHostSummary[] }>(
    ["fleet-dpc-hosts"],
    () => sendRequest("GET", "/v1/fleet/android_dpc/hosts"),
    { enabled, retry: false }
  );

// ---------------------------------------------------------------------------
// 1. Add software -> Android DPC APK tab (/software/add/android-dpc)
// ---------------------------------------------------------------------------
export const SoftwareAndroidDpcApk = ({
  router,
  currentTeamId,
}: {
  router?: InjectedRouter;
  currentTeamId?: number;
}) => {
  const { isGlobalAdmin, isGlobalMaintainer, availableTeams } = useContext(
    AppContext
  );
  const canManageCatalog = Boolean(isGlobalAdmin || isGlobalMaintainer);

  const realTeams = useMemo(
    () => (availableTeams || []).filter((t) => t.id > 0),
    [availableTeams]
  );
  const initialTeamId =
    currentTeamId && currentTeamId > 0 ? String(currentTeamId) : "";

  const { data: dpcHostsData } = useDpcHosts(canManageCatalog);
  const dpcHosts = dpcHostsData?.hosts || [];

  const [selectedFile, setSelectedFile] = useState<File | null>(null);
  const [appName, setAppName] = useState("");
  const [policy, setPolicy] = useState<"available" | "required" | "unavailable">(
    "available"
  );
  const [scopeType, setScopeType] = useState<"global" | "team" | "host">(
    initialTeamId ? "team" : "global"
  );
  const [selectedTeamId, setSelectedTeamId] = useState<string>(initialTeamId);
  const [selectedHostId, setSelectedHostId] = useState<string>("");
  const [uploading, setUploading] = useState(false);
  const [uploadPct, setUploadPct] = useState<number | null>(null);

  const teamOptions = useMemo(
    () => realTeams.map((t) => ({ label: t.name, value: String(t.id) })),
    [realTeams]
  );
  const hostOptions = useMemo(
    () =>
      dpcHosts.map((h) => ({
        label: formatHostOptionLabel(h),
        value: String(h.id),
      })),
    [dpcHosts]
  );

  if (!canManageCatalog) {
    return (
      <div className="software-android-dpc-apk">
        <InfoBanner icon="info-outline" iconColor="ui-fleet-black-50">
          Only global admins and global maintainers can upload Android DPC APK
          packages.
        </InfoBanner>
      </div>
    );
  }

  const targetValid =
    scopeType === "global" ||
    (scopeType === "team" && Number(selectedTeamId) > 0) ||
    (scopeType === "host" && Number(selectedHostId) > 0);

  const handleSubmit = async (evt: React.FormEvent) => {
    evt.preventDefault();
    if (!selectedFile || !targetValid) return;
    setUploading(true);
    setUploadPct(0);
    try {
      const form = new FormData();
      form.append("apk", selectedFile, selectedFile.name);
      if (appName.trim()) form.append("app_name", appName.trim());
      form.append("policy", policy);
      form.append("scope_type", scopeType);
      form.append(
        "scope_id",
        scopeType === "team"
          ? selectedTeamId
          : scopeType === "host"
          ? selectedHostId
          : "0"
      );

      await sendRequestWithProgress({
        method: "POST",
        path: "/v1/fleet/android_dpc/apps",
        data: form,
        onUploadProgress: (progressEvt) => {
          if (progressEvt.total && progressEvt.total > 0) {
            setUploadPct(
              Math.round((progressEvt.loaded * 100) / progressEvt.total)
            );
          }
        },
      });
      notify.success(
        policy === "required"
          ? "APK uploaded. Auto-install queued for matching active Android DPC devices."
          : "APK uploaded to the Android DPC catalog."
      );
      if (router) {
        router.push(PATHS.SOFTWARE_DPC_APPS);
      }
    } catch (err) {
      notify.error(extractError(err, "Could not upload Android DPC APK."));
    } finally {
      setUploading(false);
      setUploadPct(null);
    }
  };

  return (
    <div className="software-android-dpc-apk">
      <form className="software-android-dpc-apk__form" onSubmit={handleSubmit}>
        <FileUploader
          graphicName="file-pkg"
          message="Android package (.apk)"
          additionalInfo="Package ID, real versionCode, and SHA-256 are parsed and verified from AndroidManifest.xml."
          accept=".apk"
          buttonMessage="Choose file"
          disabled={uploading}
          fileDetails={
            selectedFile
              ? {
                  name: selectedFile.name,
                  description: formatBytes(selectedFile.size),
                }
              : undefined
          }
          onFileUpload={(files) => setSelectedFile(files?.[0] || null)}
          onDeleteFile={() => setSelectedFile(null)}
        />

        <InputField
          name="dpc-app-display-name"
          label="Display name (optional)"
          placeholder="Defaults to Android package name"
          value={appName}
          onChange={(val: string) => setAppName(val)}
          disabled={uploading}
        />

        <fieldset className="software-android-dpc-apk__section">
          <legend className="software-android-dpc-apk__section-label">
            Installation policy
          </legend>
          <div className="software-android-dpc-apk__radio-group">
            <div>
              <Radio
                id="dpc-policy-available"
                name="dpcPolicy"
                value="available"
                label="Available (Self-service)"
                checked={policy === "available"}
                onChange={() => setPolicy("available")}
                disabled={uploading}
              />
              <p className="software-android-dpc-apk__radio-hint">
                Appears in the Fleet DPC app so end users can install or update
                on demand.
              </p>
            </div>
            <div>
              <Radio
                id="dpc-policy-required"
                name="dpcPolicy"
                value="required"
                label="Required (Auto-install)"
                checked={policy === "required"}
                onChange={() => setPolicy("required")}
                disabled={uploading}
              />
              <p className="software-android-dpc-apk__radio-hint">
                Automatically installed silently on targeted devices via Wake.
                Not shown in the Fleet DPC self-service catalog.
              </p>
            </div>
            <div>
              <Radio
                id="dpc-policy-unavailable"
                name="dpcPolicy"
                value="unavailable"
                label="Unavailable (Store only)"
                checked={policy === "unavailable"}
                onChange={() => setPolicy("unavailable")}
                disabled={uploading}
              />
              <p className="software-android-dpc-apk__radio-hint">
                Stores the verified APK without pushing or showing it until
                assigned.
              </p>
            </div>
          </div>
        </fieldset>

        <fieldset className="software-android-dpc-apk__section">
          <legend className="software-android-dpc-apk__section-label">
            Target
          </legend>
          <div className="software-android-dpc-apk__radio-group">
            <Radio
              id="dpc-scope-global"
              name="dpcScope"
              value="global"
              label="All Android DPC devices"
              checked={scopeType === "global"}
              onChange={() => setScopeType("global")}
              disabled={uploading}
            />
            <Radio
              id="dpc-scope-team"
              name="dpcScope"
              value="team"
              label="Specific fleet (group)"
              checked={scopeType === "team"}
              onChange={() => setScopeType("team")}
              disabled={uploading || teamOptions.length === 0}
            />
            <Radio
              id="dpc-scope-host"
              name="dpcScope"
              value="host"
              label="Specific device"
              checked={scopeType === "host"}
              onChange={() => setScopeType("host")}
              disabled={uploading || hostOptions.length === 0}
            />
          </div>

          {scopeType === "team" && (
            <div className="software-android-dpc-apk__target-picker">
              <DropdownWrapper
                name="dpc-target-team"
                label="Select fleet"
                placeholder="Choose a fleet..."
                options={teamOptions}
                value={selectedTeamId}
                isSearchable
                isDisabled={uploading}
                onChange={(opt) => setSelectedTeamId(opt?.value || "")}
              />
            </div>
          )}

          {scopeType === "host" && (
            <div className="software-android-dpc-apk__target-picker">
              <DropdownWrapper
                name="dpc-target-host"
                label="Select Android DPC device"
                placeholder="Choose a device..."
                options={hostOptions}
                value={selectedHostId}
                isSearchable
                isDisabled={uploading}
                onChange={(opt) => setSelectedHostId(opt?.value || "")}
              />
            </div>
          )}
        </fieldset>

        {policy === "required" && (
          <InfoBanner icon="info-outline" iconColor="ui-fleet-black-50">
            Matching active Android DPC devices will be woken immediately to
            silently install this APK. Newly enrolled devices receive it on
            their first inventory sync.
          </InfoBanner>
        )}

        <div className="software-android-dpc-apk__actions">
          <Button
            type="submit"
            disabled={!selectedFile || !targetValid || uploading}
            isLoading={uploading}
            loadingText={
              uploadPct !== null ? `Uploading ${uploadPct}%` : "Uploading"
            }
          >
            Add software
          </Button>
          <Button
            type="button"
            variant="secondary"
            disabled={uploading}
            onClick={() => router?.push(PATHS.SOFTWARE_DPC_APPS)}
          >
            Cancel
          </Button>
        </div>
      </form>
    </div>
  );
};

// ---------------------------------------------------------------------------
// 2. Software -> Android DPC Apps catalog table (/software/dpc-apps)
// ---------------------------------------------------------------------------
export const SoftwareDpcAppsPage = ({
  router,
}: {
  router?: InjectedRouter;
}) => {
  const {
    isGlobalAdmin,
    isGlobalMaintainer,
    isTeamAdmin,
    isTeamMaintainer,
    availableTeams,
  } = useContext(AppContext);
  const canManageCatalog = Boolean(isGlobalAdmin || isGlobalMaintainer);
  const canManageAssignments = Boolean(
    canManageCatalog || isTeamAdmin || isTeamMaintainer
  );

  const [searchQuery, setSearchQuery] = useState("");
  const [assignModalApp, setAssignModalApp] = useState<IDpcApp | null>(null);
  const [updateModalApp, setUpdateModalApp] = useState<IDpcApp | null>(null);
  const [updateFile, setUpdateFile] = useState<File | null>(null);
  const [busy, setBusy] = useState(false);

  // Assignment modal form state
  const [newScopeType, setNewScopeType] = useState<"global" | "team" | "host">(
    canManageCatalog ? "global" : "team"
  );
  const [newScopeId, setNewScopeId] = useState<string>("");
  const [newPolicy, setNewPolicy] = useState<
    "available" | "required" | "unavailable" | "uninstall"
  >("available");

  const { data, isLoading, refetch } = useQuery<{ apps: IDpcApp[] }>(
    ["fleet-dpc-apps"],
    () => sendRequest("GET", "/v1/fleet/android_dpc/apps"),
    { retry: false }
  );
  const { data: dpcHostsData } = useDpcHosts(canManageAssignments);

  const apps = data?.apps || [];
  const dpcHosts = dpcHostsData?.hosts || [];
  const realTeams = useMemo(
    () => (availableTeams || []).filter((t) => t.id > 0),
    [availableTeams]
  );

  const teamNameMap = useMemo(() => {
    const map: Record<number, string> = {};
    realTeams.forEach((t) => {
      map[t.id] = t.name;
    });
    return map;
  }, [realTeams]);

  const hostNameMap = useMemo(() => {
    const map: Record<number, string> = {};
    dpcHosts.forEach((h) => {
      map[h.id] = h.hostname ? `${h.hostname} (#${h.id})` : `Host #${h.id}`;
    });
    return map;
  }, [dpcHosts]);

  const formatScopeName = useCallback(
    (scopeType: string, scopeId: number): string => {
      if (scopeType === "global") return "All devices";
      if (scopeType === "team") {
        return teamNameMap[scopeId] || `Fleet #${scopeId}`;
      }
      return hostNameMap[scopeId] || `Host #${scopeId}`;
    },
    [teamNameMap, hostNameMap]
  );

  const filteredApps = useMemo(() => {
    const q = searchQuery.trim().toLowerCase();
    if (!q) return apps;
    return apps.filter(
      (a) =>
        a.app_name.toLowerCase().includes(q) ||
        a.package_name.toLowerCase().includes(q)
    );
  }, [apps, searchQuery]);

  const activeAssignApp = useMemo(
    () =>
      assignModalApp
        ? apps.find((a) => a.id === assignModalApp.id) || assignModalApp
        : null,
    [apps, assignModalApp]
  );

  const handleDeleteApp = useCallback(
    async (app: IDpcApp) => {
      setBusy(true);
      try {
        await sendRequest("DELETE", `/v1/fleet/android_dpc/apps/${app.id}`);
        notify.success(`Removed ${app.app_name} from the Android DPC catalog.`);
        await refetch();
      } catch (err) {
        notify.error(extractError(err, `Could not remove ${app.app_name}.`));
      } finally {
        setBusy(false);
      }
    },
    [refetch]
  );

  const handleSaveAssignment = async () => {
    if (!activeAssignApp) return;
    const scopeIdNum =
      newScopeType === "global" ? 0 : Number(newScopeId || "0");
    if (newScopeType !== "global" && scopeIdNum <= 0) {
      notify.error("Please select a target fleet or device.");
      return;
    }
    setBusy(true);
    try {
      await sendRequest(
        "PUT",
        `/v1/fleet/android_dpc/apps/${activeAssignApp.id}/assignments`,
        {
          scope_type: newScopeType,
          scope_id: scopeIdNum,
          policy: newPolicy,
        }
      );
      notify.success(
        newPolicy === "required"
          ? `Saved Required policy for ${formatScopeName(
              newScopeType,
              scopeIdNum
            )}. Auto-install triggered.`
          : newPolicy === "uninstall"
          ? `Saved Uninstall policy for ${formatScopeName(
              newScopeType,
              scopeIdNum
            )}. Auto-uninstall triggered.`
          : `Saved ${policyLabel(newPolicy)} policy for ${formatScopeName(
              newScopeType,
              scopeIdNum
            )}.`
      );
      await refetch();
    } catch (err) {
      notify.error(extractError(err, "Could not save assignment."));
    } finally {
      setBusy(false);
    }
  };

  const handleRemoveAssignment = async (asg: IDpcAppAssignment) => {
    if (!activeAssignApp) return;
    setBusy(true);
    try {
      await sendRequest(
        "DELETE",
        `/v1/fleet/android_dpc/apps/${activeAssignApp.id}/assignments?scope_type=${asg.scope_type}&scope_id=${asg.scope_id}`
      );
      notify.success("Assignment removed.");
      await refetch();
    } catch (err) {
      notify.error(extractError(err, "Could not remove assignment."));
    } finally {
      setBusy(false);
    }
  };

  const handleUpdateApkSubmit = async () => {
    if (!updateModalApp || !updateFile) return;
    setBusy(true);
    try {
      const form = new FormData();
      form.append("apk", updateFile, updateFile.name);
      await sendRequest(
        "PUT",
        `/v1/fleet/android_dpc/apps/${updateModalApp.id}`,
        form
      );
      notify.success(`Updated APK binary for ${updateModalApp.app_name}.`);
      setUpdateModalApp(null);
      setUpdateFile(null);
      await refetch();
    } catch (err) {
      notify.error(extractError(err, "Could not update APK."));
    } finally {
      setBusy(false);
    }
  };

  const columns = useMemo<Column<IDpcApp>[]>(() => {
    const baseCols: Column<IDpcApp>[] = [
      {
        Header: () => <HeaderCell value="Name" />,
        accessor: "app_name",
        disableSortBy: true,
        Cell: ({ row }: CellProps<IDpcApp>) => (
          <div>
            <div className="software-dpc-apps__app-name">
              <TooltipTruncatedText value={row.original.app_name} />
            </div>
            <div className="software-dpc-apps__app-subtext">
              <TooltipTruncatedText value={row.original.package_name} />
            </div>
          </div>
        ),
      },
      {
        Header: () => <HeaderCell value="Version" />,
        accessor: "version_name",
        disableSortBy: true,
        Cell: ({ row }: CellProps<IDpcApp>) => (
          <div>
            <div>{row.original.version_name}</div>
            <div className="software-dpc-apps__app-subtext">
              code {row.original.real_version_code}
            </div>
          </div>
        ),
      },
      {
        Header: () => <HeaderCell value="Size" />,
        accessor: "size_bytes",
        disableSortBy: true,
        Cell: ({ row }: CellProps<IDpcApp>) => (
          <div>
            <div>{formatBytes(row.original.size_bytes)}</div>
            <div className="software-dpc-apps__app-subtext">
              <TooltipTruncatedText value={row.original.sha256.slice(0, 12)} />
            </div>
          </div>
        ),
      },
      {
        Header: () => <HeaderCell value="Assignments" />,
        id: "assignments",
        disableSortBy: true,
        Cell: ({ row }: CellProps<IDpcApp>) => {
          const list = row.original.assignments || [];
          if (list.length === 0) {
            return (
              <StatusIndicator value="Unassigned" indicator="indeterminate" />
            );
          }
          return (
            <div className="software-dpc-apps__assignments">
              {list.map((asg) => (
                <span
                  key={`${asg.scope_type}-${asg.scope_id}`}
                  className={`software-dpc-apps__pill software-dpc-apps__pill--${asg.policy}`}
                >
                  {formatScopeName(asg.scope_type, asg.scope_id)}:{" "}
                  <strong>{policyLabel(asg.policy)}</strong>
                </span>
              ))}
            </div>
          );
        },
      },
      {
        Header: () => <HeaderCell value="Updated" />,
        accessor: "updated_at",
        disableSortBy: true,
        Cell: ({ row }: CellProps<IDpcApp>) => (
          <HumanTimeDiffWithDateTip timeString={row.original.updated_at} />
        ),
      },
    ];

    if (canManageAssignments) {
      baseCols.push({
        Header: "",
        id: "actions",
        disableSortBy: true,
        Cell: ({ row }: CellProps<IDpcApp>) => {
          const opts: IDropdownOption[] = [
            { label: "Manage assignments", value: "assignments" },
          ];
          if (canManageCatalog) {
            opts.push(
              { label: "Update APK", value: "update_apk" },
              { label: "Remove", value: "remove" }
            );
          }
          return (
            <ActionsDropdown
              options={opts}
              placeholder="Actions"
              disabled={busy}
              menuAlign="right"
              onChange={(val) => {
                if (val === "assignments") {
                  setNewScopeType(canManageCatalog ? "global" : "team");
                  setNewScopeId("");
                  setNewPolicy("available");
                  setAssignModalApp(row.original);
                } else if (val === "update_apk") {
                  setUpdateFile(null);
                  setUpdateModalApp(row.original);
                } else if (val === "remove") {
                  handleDeleteApp(row.original);
                }
              }}
            />
          );
        },
      });
    }
    return baseCols;
  }, [
    canManageAssignments,
    canManageCatalog,
    busy,
    formatScopeName,
    handleDeleteApp,
  ]);

  const scopeOptions = useMemo(() => {
    const list: { label: string; value: string }[] = [];
    if (canManageCatalog) {
      list.push({ label: "All devices", value: "global" });
    }
    if (realTeams.length > 0) {
      list.push({ label: "Specific fleet (group)", value: "team" });
    }
    if (dpcHosts.length > 0) {
      list.push({ label: "Specific device", value: "host" });
    }
    return list;
  }, [canManageCatalog, realTeams.length, dpcHosts.length]);

  const policyOptions = useMemo(
    () => [
      {
        label: "Available (Self-service)",
        value: "available",
        helpText: "Shown in the Fleet DPC app for manual install",
      },
      {
        label: "Required (Auto-install)",
        value: "required",
        helpText: "Silently installed on device; hidden from self-service",
      },
      {
        label: "Uninstall (Auto-uninstall)",
        value: "uninstall",
        helpText: "Silently uninstalls Fleet-managed app from matching devices",
      },
      {
        label: "Unavailable (Hide / block)",
        value: "unavailable",
        helpText: "Hides from self-service without uninstalling existing copies",
      },
    ],
    []
  );

  const renderEmpty = useCallback(
    () => (
      <EmptyState
        header={
          searchQuery.trim()
            ? "No Android DPC apps match your search"
            : "No Android DPC apps yet"
        }
        info={
          searchQuery.trim()
            ? "Try a different app name or package ID."
            : "Add an Android APK to distribute it as Required (auto-install) or Available (self-service) to all devices, a fleet, or a specific device."
        }
        primaryButton={
          canManageCatalog && !searchQuery.trim() && router ? (
            <Button onClick={() => router.push(PATHS.SOFTWARE_ADD_ANDROID_DPC)}>
              Add software
            </Button>
          ) : undefined
        }
      />
    ),
    [canManageCatalog, router, searchQuery]
  );

  return (
    <div className="software-dpc-apps">
      <TableContainer
        columnConfigs={columns}
        data={filteredApps}
        isLoading={isLoading}
        resultsTitle="items"
        searchable
        inputPlaceHolder="Search by name or package"
        onQueryChange={(q) => setSearchQuery(q.searchQuery || "")}
        renderCount={() => (
          <TableCount name="items" count={filteredApps.length} />
        )}
        emptyComponent={renderEmpty}
        showMarkAllPages={false}
        isAllPagesSelected={false}
        disableMultiRowSelect
        disablePagination
      />

      {activeAssignApp && (
        <Modal
          title={`Manage assignments: ${activeAssignApp.app_name}`}
          width="large"
          onExit={() => setAssignModalApp(null)}
        >
          <div className="dpc-assignments-modal__body">
            <InfoBanner icon="info-outline" iconColor="ui-fleet-black-50">
              Precedence: <strong>Device &gt; Fleet &gt; All devices</strong>.{" "}
              <strong>Required</strong> auto-installs silently,{" "}
              <strong>Available</strong> appears in the Fleet DPC app, and{" "}
              <strong>Uninstall</strong> auto-uninstalls Fleet-managed copies.
            </InfoBanner>

            <div className="dpc-assignments-modal__current-list">
              {(activeAssignApp.assignments || []).length === 0 ? (
                <p className="dpc-assignments-modal__empty">
                  No assignments configured yet.
                </p>
              ) : (
                (activeAssignApp.assignments || []).map((asg) => (
                  <div
                    key={`${asg.scope_type}-${asg.scope_id}`}
                    className="dpc-assignments-modal__current-row"
                  >
                    <div className="dpc-assignments-modal__current-meta">
                      <span className="dpc-assignments-modal__scope-label">
                        {formatScopeName(asg.scope_type, asg.scope_id)}
                      </span>
                      <StatusIndicator
                        value={policyLabel(asg.policy)}
                        indicator={policyIndicator(asg.policy)}
                      />
                    </div>
                    <Button
                      variant="subdued"
                      disabled={
                        busy || (asg.scope_type === "global" && !canManageCatalog)
                      }
                      onClick={() => handleRemoveAssignment(asg)}
                    >
                      Remove
                    </Button>
                  </div>
                ))
              )}
            </div>

            <div className="dpc-assignments-modal__add-grid">
              <DropdownWrapper
                name="dpc-assign-scope"
                label="Target type"
                options={scopeOptions}
                value={newScopeType}
                isDisabled={busy}
                onChange={(opt) => {
                  const next = (opt?.value || "global") as
                    | "global"
                    | "team"
                    | "host";
                  setNewScopeType(next);
                  setNewScopeId("");
                }}
              />

              {newScopeType === "team" && (
                <DropdownWrapper
                  name="dpc-assign-team"
                  label="Fleet (group)"
                  placeholder="Choose a fleet..."
                  options={realTeams.map((t) => ({
                    label: t.name,
                    value: String(t.id),
                  }))}
                  value={newScopeId}
                  isSearchable
                  isDisabled={busy}
                  onChange={(opt) => setNewScopeId(opt?.value || "")}
                />
              )}

              {newScopeType === "host" && (
                <DropdownWrapper
                  name="dpc-assign-host"
                  label="Device"
                  placeholder="Choose a device..."
                  options={dpcHosts.map((h) => ({
                    label: formatHostOptionLabel(h),
                    value: String(h.id),
                  }))}
                  value={newScopeId}
                  isSearchable
                  isDisabled={busy}
                  onChange={(opt) => setNewScopeId(opt?.value || "")}
                />
              )}

              <DropdownWrapper
                name="dpc-assign-policy"
                label="Policy"
                options={policyOptions}
                value={newPolicy}
                isDisabled={busy}
                onChange={(opt) =>
                  setNewPolicy(
                    (opt?.value || "available") as
                      | "available"
                      | "required"
                      | "unavailable"
                      | "uninstall"
                  )
                }
              />
            </div>

            <div className="modal-cta-wrap">
              <Button
                disabled={
                  busy || (newScopeType !== "global" && Number(newScopeId) <= 0)
                }
                isLoading={busy}
                onClick={handleSaveAssignment}
              >
                Save assignment
              </Button>
              <Button
                variant="secondary"
                disabled={busy}
                onClick={() => setAssignModalApp(null)}
              >
                Done
              </Button>
            </div>
          </div>
        </Modal>
      )}

      {updateModalApp && (
        <Modal
          title={`Update APK: ${updateModalApp.app_name}`}
          onExit={() => {
            setUpdateModalApp(null);
            setUpdateFile(null);
          }}
        >
          <div className="dpc-assignments-modal__body">
            <FileUploader
              graphicName="file-pkg"
              message="New Android package (.apk)"
              additionalInfo="Replaces the binary in place while keeping existing assignments. Required targets will auto-update."
              accept=".apk"
              buttonMessage="Choose file"
              disabled={busy}
              fileDetails={
                updateFile
                  ? {
                      name: updateFile.name,
                      description: formatBytes(updateFile.size),
                    }
                  : undefined
              }
              onFileUpload={(files) => setUpdateFile(files?.[0] || null)}
              onDeleteFile={() => setUpdateFile(null)}
            />
            <div className="modal-cta-wrap">
              <Button
                disabled={!updateFile || busy}
                isLoading={busy}
                onClick={handleUpdateApkSubmit}
              >
                Update APK
              </Button>
              <Button
                variant="secondary"
                disabled={busy}
                onClick={() => {
                  setUpdateModalApp(null);
                  setUpdateFile(null);
                }}
              >
                Cancel
              </Button>
            </div>
          </div>
        </Modal>
      )}
    </div>
  );
};

// ---------------------------------------------------------------------------
// 3. Host Details -> Software -> Android DPC Apps card
// ---------------------------------------------------------------------------
export const DpcHostApps = ({
  host,
  canManageApps,
}: {
  host: IHost;
  canManageApps: boolean;
}) => {
  const [busyAppId, setBusyAppId] = useState<number | null>(null);

  const enabled = isDpcHost(host);
  const { data, isLoading, refetch } = useQuery<{ apps: IDpcHostApp[] }>(
    ["fleet-dpc-host-apps", host.id],
    () => sendRequest("GET", `/v1/fleet/android_dpc/hosts/${host.id}/apps`),
    { enabled, retry: false }
  );

  const triggerAction = useCallback(
    async (app: IDpcHostApp, kind: "install" | "uninstall") => {
      setBusyAppId(app.id);
      try {
        const actionBody =
          kind === "install"
            ? {
                action:
                  app.installed && app.update_available
                    ? "update_app"
                    : "install_app",
              }
            : undefined;
        await sendRequest(
          "POST",
          `/v1/fleet/android_dpc/hosts/${host.id}/apps/${app.id}/${kind}`,
          actionBody
        );
        notify.success(
          kind === "install"
            ? `Queued ${
                app.installed && app.update_available ? "update" : "install"
              } for ${app.app_name}.`
            : `Queued uninstall for ${app.app_name}.`
        );
        await refetch();
      } catch (err) {
        notify.error(
          extractError(err, `Could not queue ${kind} for ${app.app_name}.`)
        );
      } finally {
        setBusyAppId(null);
      }
    },
    [host.id, refetch]
  );

  const setHostOverride = useCallback(
    async (app: IDpcHostApp, policy: string) => {
      setBusyAppId(app.id);
      try {
        if (policy === "inherit") {
          await sendRequest(
            "DELETE",
            `/v1/fleet/android_dpc/apps/${app.id}/assignments?scope_type=host&scope_id=${host.id}`
          );
          notify.success(`Cleared host override for ${app.app_name}.`);
        } else {
          await sendRequest(
            "PUT",
            `/v1/fleet/android_dpc/apps/${app.id}/assignments`,
            { scope_type: "host", scope_id: host.id, policy }
          );
          notify.success(
            policy === "required"
              ? `Set ${app.app_name} to Required on this device. Auto-install triggered.`
              : policy === "uninstall"
              ? `Set ${app.app_name} to Uninstall on this device. Auto-uninstall triggered.`
              : `Set ${app.app_name} to ${policyLabel(policy)} on this device.`
          );
        }
        await refetch();
      } catch (err) {
        notify.error(extractError(err, "Could not update host policy."));
      } finally {
        setBusyAppId(null);
      }
    },
    [host.id, refetch]
  );

  const columns = useMemo<Column<IDpcHostApp>[]>(() => {
    const cols: Column<IDpcHostApp>[] = [
      {
        Header: () => <HeaderCell value="Application" />,
        accessor: "app_name",
        disableSortBy: true,
        Cell: ({ row }: CellProps<IDpcHostApp>) => (
          <div>
            <div className="software-dpc-apps__app-name">
              <TooltipTruncatedText value={row.original.app_name} />
            </div>
            <div className="software-dpc-apps__app-subtext">
              {row.original.package_name} · v{row.original.version_name} (code{" "}
              {row.original.real_version_code})
            </div>
          </div>
        ),
      },
      {
        Header: () => <HeaderCell value="Status" />,
        id: "observed_status",
        disableSortBy: true,
        Cell: ({ row }: CellProps<IDpcHostApp>) => {
          const app = row.original;
          const label = !app.installed
            ? "Not installed"
            : app.update_available
            ? "Update available"
            : "Installed";
          const tone: IndicatorTone = !app.installed
            ? "indeterminate"
            : app.update_available
            ? "warning"
            : "success";
          return (
            <div>
              <StatusIndicator value={label} indicator={tone} />
              {app.installed && (
                <div className="software-dpc-apps__app-subtext">
                  Installed:{" "}
                  {app.installed_version_name || app.installed_version_code}
                </div>
              )}
            </div>
          );
        },
      },
      {
        Header: () => <HeaderCell value="Policy" />,
        id: "effective_policy",
        disableSortBy: true,
        Cell: ({ row }: CellProps<IDpcHostApp>) => {
          const app = row.original;
          const scopeText =
            app.effective_scope === "host"
              ? "Device"
              : app.effective_scope === "team"
              ? "Fleet"
              : app.effective_scope === "global"
              ? "All devices"
              : "";
          const label =
            app.effective_policy === "none"
              ? "Unassigned"
              : `${policyLabel(app.effective_policy)} (${scopeText})`;
          return (
            <StatusIndicator
              value={label}
              indicator={policyIndicator(app.effective_policy)}
            />
          );
        },
      },
      {
        Header: () => <HeaderCell value="Latest action" />,
        id: "latest_action",
        disableSortBy: true,
        Cell: ({ row }: CellProps<IDpcHostApp>) => {
          const app = row.original;
          if (!app.last_command_status) {
            return <span className="software-dpc-apps__app-subtext">None</span>;
          }
          return (
            <div>
              <StatusIndicator
                value={`${app.last_command_type} · ${app.last_command_status}`}
                indicator={commandIndicator(app.last_command_status)}
              />
              {app.last_command_at && (
                <div className="software-dpc-apps__app-subtext">
                  <HumanTimeDiffWithDateTip timeString={app.last_command_at} />
                </div>
              )}
              {app.last_command_error && (
                <div className="software-dpc-apps__app-subtext">
                  <TooltipTruncatedText value={app.last_command_error} />
                </div>
              )}
            </div>
          );
        },
      },
    ];

    if (canManageApps) {
      cols.push({
        Header: "",
        id: "actions",
        disableSortBy: true,
        Cell: ({ row }: CellProps<IDpcHostApp>) => {
          const app = row.original;
          const options: IDropdownOption[] = [
            {
              label: app.installed && app.update_available ? "Update" : "Install",
              value: "install",
            },
          ];
          if (
            app.installed ||
            app.last_command_type === "install_app" ||
            app.last_command_type === "update_app"
          ) {
            options.push({ label: "Uninstall", value: "uninstall" });
          }
          options.push(
            { label: "Policy: Required (Auto-install)", value: "policy_required" },
            { label: "Policy: Available (Self-service)", value: "policy_available" },
            { label: "Policy: Uninstall (Auto-uninstall)", value: "policy_uninstall" },
            { label: "Policy: Unavailable (Hide)", value: "policy_unavailable" }
          );
          if (app.host_policy && app.host_policy !== "none") {
            options.push({
              label: "Clear device policy override",
              value: "policy_inherit",
            });
          }
          return (
            <ActionsDropdown
              options={options}
              placeholder="Actions"
              disabled={busyAppId === app.id}
              menuAlign="right"
              onChange={(val) => {
                if (val === "install") triggerAction(app, "install");
                else if (val === "uninstall") triggerAction(app, "uninstall");
                else if (val === "policy_required")
                  setHostOverride(app, "required");
                else if (val === "policy_available")
                  setHostOverride(app, "available");
                else if (val === "policy_uninstall")
                  setHostOverride(app, "uninstall");
                else if (val === "policy_unavailable")
                  setHostOverride(app, "unavailable");
                else if (val === "policy_inherit")
                  setHostOverride(app, "inherit");
              }}
            />
          );
        },
      });
    }
    return cols;
  }, [canManageApps, busyAppId, triggerAction, setHostOverride]);

  const renderEmpty = useCallback(
    () => (
      <EmptyState
        header="No Android DPC apps uploaded yet"
        info="Add an APK under Software -> Add software -> Android DPC APK to manage it on this device."
      />
    ),
    []
  );

  if (!enabled) return null;

  const apps = data?.apps || [];

  return (
    <div className="dpc-host-apps">
      <Card paddingSize="xlarge">
        <div className="dpc-host-apps__header">
          <CardHeader
            header="Android DPC Apps"
            subheader="Observed installation state, effective policy, and durable per-host install/uninstall actions."
          />
        </div>
        {isLoading ? (
          <Spinner />
        ) : (
          <TableContainer
            columnConfigs={columns}
            data={apps}
            isLoading={isLoading}
            resultsTitle="apps"
            emptyComponent={renderEmpty}
            showMarkAllPages={false}
            isAllPagesSelected={false}
            disableMultiRowSelect
            disablePagination
            disableCount
          />
        )}
      </Card>
    </div>
  );
};
