import React, { useContext, useMemo, useState } from "react";
import { useQuery } from "react-query";
import { CellProps, Column } from "react-table";

import ActionsDropdown from "components/ActionsDropdown";
import Button from "components/buttons/Button";
import Card from "components/Card";
import CardHeader from "components/CardHeader";
import EmptyState from "components/EmptyState";
import Checkbox from "components/forms/fields/Checkbox";
import DropdownWrapper from "components/forms/fields/DropdownWrapper";
import InputField from "components/forms/fields/InputField";
import { HumanTimeDiffWithDateTip } from "components/HumanTimeDiffWithDateTip";
import InfoBanner from "components/InfoBanner";
import Modal from "components/Modal";
import PageDescription from "components/PageDescription";
import SectionHeader from "components/SectionHeader";
import Spinner from "components/Spinner";
import StatusIndicator from "components/StatusIndicator";
import TableContainer from "components/TableContainer";
import HeaderCell from "components/TableContainer/DataTable/HeaderCell";
import TableCount from "components/TableContainer/TableCount";
import { notify } from "components/ToastNotification";
import TooltipTruncatedText from "components/TooltipTruncatedText";
import { AppContext } from "context/app";
import { isDpcHost } from "fleetcustom/DpcMonitoring";
import { IHost } from "interfaces/host";
import { ProfileStatusSummaryResponse } from "services/entities/mdm";
import { IOSSettingsCommonProps } from "pages/ManageControlsPage/OSSettings/OSSettingsNavItems";
import sendRequest from "services";

export interface IDpcProfileTarget {
  id: number;
  profile_id: number;
  scope_type: "global" | "team" | "host";
  scope_id: number;
  mode: "include" | "exclude";
  updated_by: number;
  created_at: string;
  updated_at: string;
}

export interface IDpcProfile {
  id: number;
  name: string;
  description: string;
  profile_json: Record<string, unknown>;
  checksum: string;
  enabled: boolean;
  created_by: number;
  updated_by: number;
  created_at: string;
  updated_at: string;
  targets: IDpcProfileTarget[];
}

interface IDpcProfileSummary {
  total_hosts: number;
  verified: number;
  verifying?: number;
  pending: number;
  failed: number;
  conflict: number;
  none: number;
}

export const useDpcProfilesSummary = (
  teamIdForApi: number | undefined,
  enabled: boolean
) => {
  const teamFilter = teamIdForApi && teamIdForApi > 0 ? teamIdForApi : 0;
  return useQuery<ProfileStatusSummaryResponse>(
    ["fleet-dpc-profiles-summary", teamFilter],
    async () => {
      const resp = (await sendRequest(
        "GET",
        teamFilter > 0
          ? `/v1/fleet/android_dpc/profiles/summary?team_id=${teamFilter}`
          : "/v1/fleet/android_dpc/profiles/summary"
      )) as { summary?: IDpcProfileSummary };
      const s = resp?.summary;
      return {
        verified: s?.verified ?? 0,
        verifying: s?.verifying ?? 0,
        pending: s?.pending ?? 0,
        failed: (s?.failed ?? 0) + (s?.conflict ?? 0),
      };
    },
    {
      enabled: enabled && teamIdForApi !== undefined,
      refetchOnWindowFocus: false,
      retry: false,
    }
  );
};

interface IDpcHostSummary {
  id: number;
  hostname: string;
  assignment_to: string;
  team_id: number;
  management_mode: string;
}

interface IDpcProfileRef {
  id: number;
  name: string;
  checksum: string;
}

interface IDpcVerificationSetting {
  key?: string;
  setting?: string;
  operation?: string;
  status?: string;
  verified?: boolean;
  error?: string;
  observed?: unknown;
}

interface IDpcHostProfileState {
  host_id: number;
  generation: number;
  status: "none" | "pending" | "verified" | "failed" | "conflict";
  desired_checksum: string;
  reported_checksum: string;
  read_back_checksum: string;
  desired_profile?: Record<string, unknown>;
  verification?: {
    checksum?: string;
    verified?: boolean;
    settings?: IDpcVerificationSetting[] | Record<string, IDpcVerificationSetting>;
    [key: string]: unknown;
  };
  last_command_uuid?: string;
  last_error?: string;
  updated_at?: string;
  applied_profiles: IDpcProfileRef[];
}

type IndicatorTone = "success" | "warning" | "error" | "indeterminate";

interface IProfileTemplate {
  id: string;
  label: string;
  name: string;
  description: string;
  payload: Record<string, unknown>;
}

const PROFILE_TEMPLATES: IProfileTemplate[] = [
  {
    id: "lock-app-info",
    label: "Lock App Info & Unknown Sources",
    name: "Lock App Info & Unknown Sources",
    description:
      "Locks Android Settings > App info (preventing users from stopping apps, clearing data, or editing app controls) and blocks unknown APK sources and user uninstalls.",
    payload: {
      fleetDpcAppsControlDisabled: true,
      fleetDpcAppInstallationPolicy: {
        userInstallationMode: "block_unknown_sources_globally",
        userUninstallDisabled: true,
      },
    },
  },
  {
    id: "hardware-security",
    label: "Hardware & Security Lockdown",
    name: "Hardware & Security Lockdown",
    description:
      "Disables camera, screenshots, USB file transfer, USB debugging, factory reset, and network reset.",
    payload: {
      cameraDisabled: true,
      screenCaptureDisabled: true,
      usbFileTransferDisabled: true,
      fleetDpcDebuggingDisabled: true,
      factoryResetDisabled: true,
      networkResetDisabled: true,
    },
  },
  {
    id: "app-permissions",
    label: "App Install & Permission Policy",
    name: "App Install & Permission Policy",
    description:
      "Blocks unknown sources, prevents user uninstalls, and enforces auto-grant runtime permissions.",
    payload: {
      fleetDpcAppInstallationPolicy: {
        userInstallationMode: "block_unknown_sources_globally",
        userUninstallDisabled: true,
        defaultPermissionPolicy: "auto_grant",
      },
    },
  },
  {
    id: "managed-browser",
    label: "Managed Browser (Chrome)",
    name: "Managed Chrome Policy",
    description:
      "Enforces Chrome managed restrictions with incognito disabled and APK downloads blocked.",
    payload: {
      fleetDpcBrowserPolicy: {
        blockMethod: "hide",
        managedBrowser: {
          packageName: "com.android.chrome",
          incognitoDisabled: true,
          downloads: {
            mode: "block_apk",
          },
        },
      },
    },
  },
  {
    id: "passcode-screen-lock",
    label: "Passcode & Screen Lock",
    name: "Passcode & Screen Lock",
    description:
      "Requires a medium-complexity screen lock, 5-minute auto-lock timeout, and hides lockscreen camera and unredacted notifications.",
    payload: {
      maximumTimeToLock: 300000,
      passwordPolicies: [
        {
          passwordScope: "SCOPE_DEVICE",
          passwordQuality: "COMPLEXITY_MEDIUM",
          minimumPasswordLength: 6,
        },
      ],
      keyguardDisabledFeatures: ["CAMERA", "UNREDACTED_NOTIFICATIONS"],
    },
  },
];

interface IBoolToggleDef {
  key: string;
  label: string;
  hint: string;
}

const BOOL_TOGGLES: IBoolToggleDef[] = [
  {
    key: "fleetDpcAppsControlDisabled",
    label: "Lock App Info",
    hint: "Sets DISALLOW_APPS_CONTROL to prevent force-stopping apps, clearing app data, or resetting app preferences.",
  },
  {
    key: "fleetDpcDebuggingDisabled",
    label: "Disable USB debugging",
    hint: "Blocks ADB and developer debugging features.",
  },
  {
    key: "factoryResetDisabled",
    label: "Disable factory reset",
    hint: "Prevents factory reset from Android Settings.",
  },
  {
    key: "networkResetDisabled",
    label: "Disable network reset",
    hint: "Prevents resetting Wi-Fi, mobile, and Bluetooth settings.",
  },
  {
    key: "cameraDisabled",
    label: "Disable camera",
    hint: "Blocks camera access across the device.",
  },
  {
    key: "screenCaptureDisabled",
    label: "Disable screenshots",
    hint: "Blocks screenshots and screen recording.",
  },
  {
    key: "usbFileTransferDisabled",
    label: "Disable USB file transfer",
    hint: "Blocks MTP/PTP file transfers over USB.",
  },
  {
    key: "wifiConfigDisabled",
    label: "Lock Wi-Fi configuration",
    hint: "Prevents users from modifying Wi-Fi networks.",
  },
  {
    key: "bluetoothDisabled",
    label: "Disable Bluetooth",
    hint: "Disables Bluetooth radio on devices with Bluetooth hardware.",
  },
  {
    key: "bluetoothConfigDisabled",
    label: "Lock Bluetooth configuration",
    hint: "Prevents users from pairing or changing Bluetooth settings.",
  },
  {
    key: "dataRoamingDisabled",
    label: "Disable data roaming",
    hint: "Blocks cellular data roaming.",
  },
  {
    key: "smsDisabled",
    label: "Disable SMS",
    hint: "Blocks sending and receiving SMS messages.",
  },
  {
    key: "statusBarDisabled",
    label: "Disable status bar",
    hint: "Warning: hides the top notification shade and Quick Settings dropdown on the device.",
  },
  {
    key: "autoTimeRequired",
    label: "Require automatic time",
    hint: "Locks date and time to network-provided time.",
  },
  {
    key: "setWallpaperDisabled",
    label: "Lock wallpaper",
    hint: "Prevents users from changing the device wallpaper.",
  },
];

const extractError = (err: unknown, fallback: string): string => {
  if (err && typeof err === "object") {
    const resp = err as { data?: { error?: string }; message?: string };
    if (resp.data?.error) return resp.data.error;
    if (resp.message) return resp.message;
  }
  return fallback;
};

const shortHash = (h?: string): string => (h ? h.slice(0, 12) : "—");

const statusTone = (status?: string): IndicatorTone => {
  switch (status) {
    case "verified":
    case "verifying":
      return "success";
    case "pending":
      return "warning";
    case "failed":
    case "conflict":
      return "error";
    default:
      return "indeterminate";
  }
};

const statusLabel = (status?: string): string => {
  switch (status) {
    case "verified":
      return "Verified";
    case "verifying":
      return "Verifying";
    case "pending":
      return "Pending";
    case "failed":
      return "Failed";
    case "conflict":
      return "Conflict";
    default:
      return "No profile";
  }
};

const formatHostOptionLabel = (h: IDpcHostSummary): string => {
  const name = h.hostname || `Host #${h.id}`;
  return h.assignment_to
    ? `${name} (#${h.id} · ${h.assignment_to})`
    : `${name} (#${h.id})`;
};

const safeParseJsonObject = (text: string): Record<string, unknown> | null => {
  try {
    const parsed = JSON.parse(text);
    if (parsed && typeof parsed === "object" && !Array.isArray(parsed)) {
      return parsed as Record<string, unknown>;
    }
    return null;
  } catch {
    return null;
  }
};

const describeProfileSettings = (obj: Record<string, unknown>): string[] => {
  const keys = Object.keys(obj || {});
  if (keys.length === 0) return [];
  return keys.map((k) => {
    switch (k) {
      case "fleetDpcAppsControlDisabled":
        return "Lock App Info";
      case "fleetDpcAppInstallationPolicy":
        return "App install & permissions";
      case "fleetDpcBrowserPolicy":
        return "Managed browser";
      case "fleetDpcDebuggingDisabled":
        return "USB debugging";
      case "passwordPolicies":
      case "passwordRequirements":
        return "Passcode rules";
      case "keyguardDisabledFeatures":
        return "Lockscreen features";
      case "maximumTimeToLock":
        return "Auto-lock timeout";
      case "statusBarDisabled":
        return "Status bar disabled";
      default:
        return k;
    }
  });
};

export type IDpcProfilesCardProps = IOSSettingsCommonProps & {
  currentPage?: number;
};

export const DpcProfilesCard = ({
  currentTeamId,
  onMutation,
}: IDpcProfilesCardProps): JSX.Element => {
  const {
    isGlobalAdmin,
    isGlobalMaintainer,
    isTeamAdmin,
    isTeamMaintainer,
    availableTeams,
  } = useContext(AppContext);

  const canWriteProfiles = Boolean(isGlobalAdmin || isGlobalMaintainer);
  const canManageTargets = Boolean(
    canWriteProfiles || isTeamAdmin || isTeamMaintainer
  );

  const teamFilter = currentTeamId > 0 ? currentTeamId : 0;

  const {
    data: profilesData,
    isLoading: isLoadingProfiles,
    error: profilesError,
    refetch: refetchProfiles,
  } = useQuery<{ profiles: IDpcProfile[] }>(
    ["fleet-dpc-profiles", teamFilter],
    () =>
      sendRequest(
        "GET",
        teamFilter > 0
          ? `/v1/fleet/android_dpc/profiles?team_id=${teamFilter}`
          : "/v1/fleet/android_dpc/profiles"
      ),
    { retry: false }
  );

  const { data: dpcHostsData } = useQuery<{ hosts: IDpcHostSummary[] }>(
    ["fleet-dpc-hosts"],
    () => sendRequest("GET", "/v1/fleet/android_dpc/hosts"),
    { enabled: canManageTargets, retry: false }
  );

  const profiles = profilesData?.profiles || [];
  const dpcHosts = dpcHostsData?.hosts || [];
  const realTeams = useMemo(
    () => (availableTeams || []).filter((t) => t.id > 0),
    [availableTeams]
  );

  // Create / Edit modal state
  const [editorOpen, setEditorOpen] = useState(false);
  const [editingProfile, setEditingProfile] = useState<IDpcProfile | null>(null);
  const [formName, setFormName] = useState("");
  const [formDesc, setFormDesc] = useState("");
  const [lastTemplateId, setLastTemplateId] = useState<string | null>(null);
  const [editorMode, setEditorMode] = useState<"visual" | "json">("visual");
  const [formEnabled, setFormEnabled] = useState(true);
  const [formJsonText, setFormJsonText] = useState(
    JSON.stringify(PROFILE_TEMPLATES[0].payload, null, 2)
  );
  const [initScopeType, setInitScopeType] = useState<
    "none" | "global" | "team" | "host"
  >("global");
  const [initScopeId, setInitScopeId] = useState("");
  const [formError, setFormError] = useState<string | null>(null);
  const [saving, setSaving] = useState(false);

  // Targets modal state
  const [targetModalProfileId, setTargetModalProfileId] = useState<number | null>(
    null
  );
  const [targetScopeType, setTargetScopeType] = useState<
    "global" | "team" | "host"
  >(canWriteProfiles ? "global" : "team");
  const [targetScopeId, setTargetScopeId] = useState("");
  const [targetMode, setTargetMode] = useState<"include" | "exclude">("include");
  const [targetBusy, setTargetBusy] = useState(false);

  // Delete confirmation modal state
  const [deleteTarget, setDeleteTarget] = useState<IDpcProfile | null>(null);
  const [deleting, setDeleting] = useState(false);

  const activeTargetProfile = useMemo(
    () => profiles.find((p) => p.id === targetModalProfileId) || null,
    [profiles, targetModalProfileId]
  );

  const parsedFormJson = useMemo(
    () => safeParseJsonObject(formJsonText),
    [formJsonText]
  );

  const refreshAll = async () => {
    await refetchProfiles();
    if (onMutation) onMutation();
  };

  const formatTargetLabel = (t: IDpcProfileTarget): string => {
    const prefix = t.mode === "exclude" ? "Exclude: " : "";
    if (t.scope_type === "global") return `${prefix}All devices`;
    if (t.scope_type === "team") {
      const team = realTeams.find((x) => x.id === t.scope_id);
      return `${prefix}Fleet: ${team ? team.name : `#${t.scope_id}`}`;
    }
    const host = dpcHosts.find((x) => x.id === t.scope_id);
    return `${prefix}Device: ${host ? host.hostname || `#${host.id}` : `#${t.scope_id}`}`;
  };

  const openCreateModal = () => {
    setEditingProfile(null);
    setFormName(PROFILE_TEMPLATES[0].name);
    setFormDesc(PROFILE_TEMPLATES[0].description);
    setLastTemplateId(PROFILE_TEMPLATES[0].id);
    setFormEnabled(true);
    setFormJsonText(JSON.stringify(PROFILE_TEMPLATES[0].payload, null, 2));
    if (teamFilter > 0) {
      setInitScopeType("team");
      setInitScopeId(String(teamFilter));
    } else {
      setInitScopeType("global");
      setInitScopeId("");
    }
    setFormError(null);
    setEditorOpen(true);
  };

  const openEditModal = (p: IDpcProfile) => {
    setEditingProfile(p);
    setFormName(p.name);
    setFormDesc(p.description || "");
    setLastTemplateId(null);
    setFormEnabled(p.enabled);
    setFormJsonText(JSON.stringify(p.profile_json || {}, null, 2));
    setFormError(null);
    setEditorOpen(true);
  };

  const applyTemplate = (tpl: IProfileTemplate) => {
    const prevTpl = PROFILE_TEMPLATES.find((x) => x.id === lastTemplateId);
    if (!editingProfile && (!formName.trim() || formName === prevTpl?.name)) {
      setFormName(tpl.name);
    }
    if (!editingProfile && (!formDesc.trim() || formDesc === prevTpl?.description)) {
      setFormDesc(tpl.description);
    }
    setLastTemplateId(tpl.id);
    setFormJsonText(JSON.stringify(tpl.payload, null, 2));
    setFormError(null);
  };

  const toggleTopBool = (key: string, checked: boolean) => {
    const obj = safeParseJsonObject(formJsonText) || {};
    const next: Record<string, unknown> = { ...obj };
    if (checked) {
      next[key] = true;
    } else {
      delete next[key];
    }
    setFormJsonText(JSON.stringify(next, null, 2));
    setFormError(null);
  };

  const toggleAppInstallFlag = (
    flag: "userUninstallDisabled" | "blockUnknownSources",
    checked: boolean
  ) => {
    const obj = safeParseJsonObject(formJsonText) || {};
    const next: Record<string, unknown> = { ...obj };
    const existingPolicy =
      next.fleetDpcAppInstallationPolicy &&
      typeof next.fleetDpcAppInstallationPolicy === "object" &&
      !Array.isArray(next.fleetDpcAppInstallationPolicy)
        ? { ...(next.fleetDpcAppInstallationPolicy as Record<string, unknown>) }
        : {};

    if (flag === "userUninstallDisabled") {
      if (checked) {
        existingPolicy.userUninstallDisabled = true;
      } else {
        delete existingPolicy.userUninstallDisabled;
      }
    } else if (checked) {
      existingPolicy.userInstallationMode = "block_unknown_sources_globally";
    } else {
      delete existingPolicy.userInstallationMode;
    }

    if (Object.keys(existingPolicy).length > 0) {
      next.fleetDpcAppInstallationPolicy = existingPolicy;
    } else {
      delete next.fleetDpcAppInstallationPolicy;
    }
    setFormJsonText(JSON.stringify(next, null, 2));
    setFormError(null);
  };

  const currentAppInstallPolicy = useMemo(() => {
    const raw = parsedFormJson?.fleetDpcAppInstallationPolicy;
    if (raw && typeof raw === "object" && !Array.isArray(raw)) {
      return raw as Record<string, unknown>;
    }
    return {};
  }, [parsedFormJson]);

  const handleSaveProfile = async () => {
    const trimmedName = formName.trim();
    if (!trimmedName) {
      setFormError("Profile name is required.");
      return;
    }
    const parsed = safeParseJsonObject(formJsonText);
    if (!parsed || Object.keys(parsed).length === 0) {
      setFormError(
        "Profile JSON must be a valid JSON object containing at least one supported setting."
      );
      return;
    }
    const targets: { scope_type: string; scope_id: number; mode: string }[] = [];
    if (!editingProfile && initScopeType !== "none") {
      if (initScopeType === "global") {
        targets.push({ scope_type: "global", scope_id: 0, mode: "include" });
      } else {
        const sid = Number(initScopeId || "0");
        if (sid <= 0) {
          setFormError("Select a target fleet or device, or choose No target.");
          return;
        }
        targets.push({ scope_type: initScopeType, scope_id: sid, mode: "include" });
      }
    }

    setSaving(true);
    setFormError(null);
    try {
      if (editingProfile) {
        await sendRequest(
          "PUT",
          `/v1/fleet/android_dpc/profiles/${editingProfile.id}`,
          {
            name: trimmedName,
            description: formDesc.trim(),
            profile_json: parsed,
            enabled: formEnabled,
          }
        );
        notify.success(
          `Updated profile "${trimmedName}". Targeted devices will sync automatically.`
        );
      } else {
        await sendRequest("POST", "/v1/fleet/android_dpc/profiles", {
          name: trimmedName,
          description: formDesc.trim(),
          profile_json: parsed,
          enabled: formEnabled,
          targets,
        });
        notify.success(
          targets.length > 0
            ? `Created profile "${trimmedName}" and pushed to targeted devices.`
            : `Created profile "${trimmedName}". Add targets to apply it to devices.`
        );
      }
      setEditorOpen(false);
      await refreshAll();
    } catch (err) {
      const msg = extractError(err, "Could not save Android DPC profile.");
      setFormError(msg);
      notify.error(msg);
    } finally {
      setSaving(false);
    }
  };

  const handleSaveTarget = async () => {
    if (!activeTargetProfile) return;
    const scopeIdNum =
      targetScopeType === "global" ? 0 : Number(targetScopeId || "0");
    if (targetScopeType !== "global" && scopeIdNum <= 0) {
      notify.error("Please select a fleet or device.");
      return;
    }
    setTargetBusy(true);
    try {
      await sendRequest(
        "PUT",
        `/v1/fleet/android_dpc/profiles/${activeTargetProfile.id}/targets`,
        {
          scope_type: targetScopeType,
          scope_id: scopeIdNum,
          mode: targetScopeType === "global" ? "include" : targetMode,
        }
      );
      notify.success("Saved profile target. Targeted devices are syncing.");
      await refreshAll();
    } catch (err) {
      notify.error(extractError(err, "Could not save profile target."));
    } finally {
      setTargetBusy(false);
    }
  };

  const handleDeleteTarget = async (t: IDpcProfileTarget) => {
    if (!activeTargetProfile) return;
    setTargetBusy(true);
    try {
      await sendRequest(
        "DELETE",
        `/v1/fleet/android_dpc/profiles/${activeTargetProfile.id}/targets?scope_type=${encodeURIComponent(
          t.scope_type
        )}&scope_id=${t.scope_id}`
      );
      notify.success("Removed target. Device settings will reconcile automatically.");
      await refreshAll();
    } catch (err) {
      notify.error(extractError(err, "Could not remove target."));
    } finally {
      setTargetBusy(false);
    }
  };

  const handleResend = async (p: IDpcProfile) => {
    try {
      const resp = (await sendRequest(
        "POST",
        `/v1/fleet/android_dpc/profiles/${p.id}/resend`,
        {}
      )) as { pushed_hosts?: number };
      const count = resp?.pushed_hosts ?? 0;
      notify.success(
        count > 0
          ? `Resent "${p.name}" to ${count} device${count === 1 ? "" : "s"}.`
          : `No active targeted devices matched "${p.name}".`
      );
      await refreshAll();
    } catch (err) {
      notify.error(extractError(err, "Could not resend profile."));
    }
  };

  const handleConfirmDelete = async () => {
    if (!deleteTarget) return;
    setDeleting(true);
    try {
      await sendRequest(
        "DELETE",
        `/v1/fleet/android_dpc/profiles/${deleteTarget.id}`
      );
      notify.success(
        `Deleted profile "${deleteTarget.name}". Managed settings will be cleared on targeted devices.`
      );
      setDeleteTarget(null);
      await refreshAll();
    } catch (err) {
      notify.error(extractError(err, "Could not delete profile."));
    } finally {
      setDeleting(false);
    }
  };

  const columns: Column<IDpcProfile>[] = useMemo(
    () => [
      {
        Header: () => <HeaderCell value="Profile" />,
        accessor: "name",
        disableSortBy: true,
        Cell: ({ row }: CellProps<IDpcProfile>) => {
          const p = row.original;
          return (
            <div className="dpc-profiles__name-cell">
              <span className="dpc-profiles__name-title">{p.name}</span>
              {p.description && (
                <span className="dpc-profiles__name-desc">
                  <TooltipTruncatedText value={p.description} />
                </span>
              )}
            </div>
          );
        },
      },
      {
        Header: () => <HeaderCell value="Settings" />,
        id: "settings",
        disableSortBy: true,
        Cell: ({ row }: CellProps<IDpcProfile>) => {
          const labels = describeProfileSettings(row.original.profile_json || {});
          return (
            <div className="dpc-profiles__chips">
              {labels.slice(0, 3).map((lbl) => (
                <span key={lbl} className="dpc-profiles__chip">
                  {lbl}
                </span>
              ))}
              {labels.length > 3 && (
                <span className="dpc-profiles__chip dpc-profiles__chip--muted">
                  +{labels.length - 3} more
                </span>
              )}
            </div>
          );
        },
      },
      {
        Header: () => <HeaderCell value="Targets" />,
        id: "targets",
        disableSortBy: true,
        Cell: ({ row }: CellProps<IDpcProfile>) => {
          const targets = row.original.targets || [];
          if (targets.length === 0) {
            return (
              <span className="dpc-profiles__chip dpc-profiles__chip--muted">
                Unassigned
              </span>
            );
          }
          return (
            <div className="dpc-profiles__chips">
              {targets.map((t) => (
                <span
                  key={`${t.scope_type}-${t.scope_id}`}
                  className={`dpc-profiles__chip${
                    t.mode === "exclude" ? " dpc-profiles__chip--exclude" : ""
                  }`}
                >
                  {formatTargetLabel(t)}
                </span>
              ))}
            </div>
          );
        },
      },
      {
        Header: () => <HeaderCell value="State" />,
        accessor: "enabled",
        disableSortBy: true,
        Cell: ({ row }: CellProps<IDpcProfile>) => (
          <StatusIndicator
            value={row.original.enabled ? "Enabled" : "Disabled"}
            customIndicatorType={
              row.original.enabled ? "success" : "indeterminate"
            }
          />
        ),
      },
      {
        Header: () => <HeaderCell value="Updated" />,
        accessor: "updated_at",
        disableSortBy: true,
        Cell: ({ row }: CellProps<IDpcProfile>) => (
          <HumanTimeDiffWithDateTip timeString={row.original.updated_at} />
        ),
      },
      {
        Header: "",
        id: "actions",
        disableSortBy: true,
        Cell: ({ row }: CellProps<IDpcProfile>) => {
          const p = row.original;
          const options: { label: string; value: string; disabled?: boolean }[] = [];
          if (canWriteProfiles) {
            options.push({ label: "Edit profile", value: "edit" });
          }
          if (canManageTargets) {
            options.push({ label: "Manage targets", value: "targets" });
          }
          if (canWriteProfiles) {
            options.push({ label: "Resend to devices", value: "resend" });
            options.push({ label: "Delete", value: "delete" });
          }
          if (options.length === 0) return null;
          return (
            <ActionsDropdown
              options={options}
              placeholder="Actions"
              onChange={(val: string) => {
                if (val === "edit") openEditModal(p);
                else if (val === "targets") {
                  setTargetModalProfileId(p.id);
                  setTargetScopeType(canWriteProfiles ? "global" : "team");
                  setTargetScopeId("");
                  setTargetMode("include");
                } else if (val === "resend") {
                  void handleResend(p);
                } else if (val === "delete") {
                  setDeleteTarget(p);
                }
              }}
            />
          );
        },
      },
    ],
    // eslint-disable-next-line react-hooks/exhaustive-deps
    [canWriteProfiles, canManageTargets, realTeams, dpcHosts]
  );

  const scopeTypeOptions = useMemo(() => {
    const opts: { label: string; value: string }[] = [];
    if (canWriteProfiles) {
      opts.push({ label: "All devices", value: "global" });
    }
    opts.push({ label: "Specific fleet", value: "team" });
    opts.push({ label: "Specific device", value: "host" });
    return opts;
  }, [canWriteProfiles]);

  const initScopeOptions = useMemo(
    () => [
      { label: "All devices", value: "global" },
      { label: "Specific fleet", value: "team" },
      { label: "Specific device", value: "host" },
      { label: "No target yet (save draft)", value: "none" },
    ],
    []
  );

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

  const modeOptions = useMemo(
    () => [
      { label: "Include (apply profile)", value: "include" },
      { label: "Exclude (exempt from profile)", value: "exclude" },
    ],
    []
  );

  return (
    <div className="dpc-profiles">
      <SectionHeader
        title="Android DPC profiles"
        details={
          <div className="dpc-profiles__header-actions">
            <Button variant="secondary" size="small" onClick={() => void refreshAll()}>
              Refresh
            </Button>
            {canWriteProfiles && (
              <Button size="small" onClick={openCreateModal}>
                Add profile
              </Button>
            )}
          </div>
        }
      />

      <PageDescription
        variant="right-panel"
        content="Enforce Android Device Owner restrictions, App Info lock, unknown-source blocking, app permissions, managed browser, and passcode policies with OS read-back verification."
      />

      {Boolean(profilesError) && (
        <InfoBanner color="red">
          Could not load Android DPC profiles.
        </InfoBanner>
      )}

      {isLoadingProfiles ? (
        <Spinner />
      ) : (
        <TableContainer
          columnConfigs={columns}
          data={profiles}
          isLoading={isLoadingProfiles}
          defaultSortHeader="name"
          defaultSortDirection="asc"
          renderCount={() => <TableCount name="profiles" count={profiles.length} />}
          emptyComponent={() => (
            <EmptyState
              variant="header-list"
              header="No Android DPC profiles"
              info="Add a configuration profile to enforce device restrictions, App Info lock, unknown-source blocking, or passcode rules on Android DPC hosts."
              primaryButton={
                canWriteProfiles ? (
                  <Button onClick={openCreateModal}>Add profile</Button>
                ) : undefined
              }
            />
          )}
          showMarkAllPages={false}
          isAllPagesSelected={false}
          disablePagination
          isClientSideFilter={false}
          disableMultiRowSelect
        />
      )}

      {editorOpen && (
        <Modal
          title={
            editingProfile
              ? `Edit profile: ${editingProfile.name}`
              : "Add Android DPC profile"
          }
          onExit={() => !saving && setEditorOpen(false)}
          width="large"
        >
          <div className="dpc-profiles-modal__body">
            {formError && <InfoBanner color="red">{formError}</InfoBanner>}

            <InputField
              name="dpc-profile-name"
              label="Profile name"
              placeholder="e.g. Lock App Info & Unknown Sources"
              value={formName}
              onChange={(val: string) => setFormName(val)}
            />

            <InputField
              name="dpc-profile-desc"
              label="Description (optional)"
              placeholder="Short description of what this profile enforces"
              value={formDesc}
              onChange={(val: string) => setFormDesc(val)}
            />

            <Checkbox
              name="dpc-profile-enabled"
              value={formEnabled}
              onChange={(val: boolean) => setFormEnabled(val)}
            >
              Profile enabled (uncheck to pause enforcement without deleting)
            </Checkbox>

            {!editingProfile && (
              <div className="dpc-profiles-modal__section">
                <p className="dpc-profiles-modal__section-title">
                  Initial target
                </p>
                <div className="dpc-profiles-modal__row">
                  <div className="dpc-profiles-modal__field">
                    <DropdownWrapper
                      name="dpc-init-scope-type"
                      label="Apply to"
                      options={initScopeOptions}
                      value={initScopeType}
                      onChange={(opt) => {
                        if (!opt) return;
                        setInitScopeType(
                          String(opt.value) as "none" | "global" | "team" | "host"
                        );
                        setInitScopeId("");
                      }}
                    />
                  </div>
                  {initScopeType === "team" && (
                    <div className="dpc-profiles-modal__field">
                      <DropdownWrapper
                        name="dpc-init-team"
                        label="Fleet"
                        options={teamOptions}
                        value={initScopeId}
                        placeholder="Select fleet"
                        onChange={(opt) => opt && setInitScopeId(String(opt.value))}
                      />
                    </div>
                  )}
                  {initScopeType === "host" && (
                    <div className="dpc-profiles-modal__field">
                      <DropdownWrapper
                        name="dpc-init-host"
                        label="Device"
                        options={hostOptions}
                        value={initScopeId}
                        placeholder="Select Android DPC device"
                        onChange={(opt) => opt && setInitScopeId(String(opt.value))}
                      />
                    </div>
                  )}
                </div>
              </div>
            )}

            <div className="dpc-profiles-modal__section">
              <p className="dpc-profiles-modal__section-title">
                Quick templates
              </p>
              <p className="dpc-profiles-modal__hint">
                Click a preset to populate the JSON below, then customize with toggles or direct JSON edits.
              </p>
              <div className="dpc-profiles-modal__templates">
                {PROFILE_TEMPLATES.map((tpl) => (
                  <Button
                    key={tpl.id}
                    variant="secondary"
                    size="small"
                    type="button"
                    onClick={() => applyTemplate(tpl)}
                  >
                    {tpl.label}
                  </Button>
                ))}
              </div>
            </div>

            <div className="dpc-profiles-modal__section">
              <div className="dpc-profiles-modal__mode-tabs">
                <Button
                  variant={editorMode === "visual" ? "default" : "secondary"}
                  size="small"
                  type="button"
                  onClick={() => setEditorMode("visual")}
                >
                  Visual builder
                </Button>
                <Button
                  variant={editorMode === "json" ? "default" : "secondary"}
                  size="small"
                  type="button"
                  onClick={() => setEditorMode("json")}
                >
                  Raw JSON
                </Button>
              </div>
            </div>

            {editorMode === "visual" ? (
              <div className="dpc-profiles-modal__section">
                <p className="dpc-profiles-modal__section-title">
                  Common restrictions
                </p>
                <p className="dpc-profiles-modal__hint">
                  Hover any setting for details. Toggles stay synced with Raw JSON.
                </p>
                <div className="dpc-profiles-modal__toggles">
                  {BOOL_TOGGLES.map((t) => (
                    <Checkbox
                      key={t.key}
                      name={`toggle-${t.key}`}
                      value={Boolean(parsedFormJson?.[t.key] === true)}
                      onChange={(checked: boolean) => toggleTopBool(t.key, checked)}
                      labelTooltipContent={t.hint}
                    >
                      {t.label}
                    </Checkbox>
                  ))}
                  <Checkbox
                    name="toggle-user-uninstall-disabled"
                    value={currentAppInstallPolicy.userUninstallDisabled === true}
                    onChange={(checked: boolean) =>
                      toggleAppInstallFlag("userUninstallDisabled", checked)
                    }
                    labelTooltipContent="Sets DISALLOW_UNINSTALL_APPS so users cannot uninstall apps."
                  >
                    Block user uninstalls
                  </Checkbox>
                  <Checkbox
                    name="toggle-block-unknown-sources"
                    value={
                      currentAppInstallPolicy.userInstallationMode ===
                      "block_unknown_sources_globally"
                    }
                    onChange={(checked: boolean) =>
                      toggleAppInstallFlag("blockUnknownSources", checked)
                    }
                    labelTooltipContent="Sets DISALLOW_INSTALL_UNKNOWN_SOURCES_GLOBALLY while keeping Fleet installs enabled."
                  >
                    Block unknown APK sources
                  </Checkbox>
                </div>
              </div>
            ) : (
              <div className="dpc-profiles-modal__section">
                <p className="dpc-profiles-modal__section-title">
                  Profile JSON (Android DPC v155 schema)
                </p>
                <textarea
                  className="dpc-profiles-modal__json-editor"
                  value={formJsonText}
                  spellCheck={false}
                  onChange={(e) => setFormJsonText(e.target.value)}
                />
              </div>
            )}
          </div>

          <div className="dpc-profiles-modal__footer">
            <Button
              variant="secondary"
              disabled={saving}
              onClick={() => setEditorOpen(false)}
            >
              Cancel
            </Button>
            <Button isLoading={saving} onClick={() => void handleSaveProfile()}>
              {editingProfile ? "Save & sync" : "Create & sync"}
            </Button>
          </div>
        </Modal>
      )}

      {activeTargetProfile && (
        <Modal
          title={`Manage targets: ${activeTargetProfile.name}`}
          onExit={() => !targetBusy && setTargetModalProfileId(null)}
          width="large"
        >
          <div className="dpc-profiles-modal__body">
            <InfoBanner color="grey">
              Precedence: Device exclude &gt; Device include &gt; Fleet exclude &gt;
              Fleet include &gt; All devices. Target changes push immediately over Wake.
            </InfoBanner>

            <div className="dpc-profiles-modal__row">
              <div className="dpc-profiles-modal__field">
                <DropdownWrapper
                  name="dpc-target-scope-type"
                  label="Target scope"
                  options={scopeTypeOptions}
                  value={targetScopeType}
                  onChange={(opt) => {
                    if (!opt) return;
                    const next = String(opt.value) as "global" | "team" | "host";
                    setTargetScopeType(next);
                    setTargetScopeId("");
                    if (next === "global") setTargetMode("include");
                  }}
                />
              </div>

              {targetScopeType === "team" && (
                <div className="dpc-profiles-modal__field">
                  <DropdownWrapper
                    name="dpc-target-team"
                    label="Fleet"
                    options={teamOptions}
                    value={targetScopeId}
                    placeholder="Select fleet"
                    onChange={(opt) => opt && setTargetScopeId(String(opt.value))}
                  />
                </div>
              )}

              {targetScopeType === "host" && (
                <div className="dpc-profiles-modal__field">
                  <DropdownWrapper
                    name="dpc-target-host"
                    label="Device"
                    options={hostOptions}
                    value={targetScopeId}
                    placeholder="Select Android DPC device"
                    onChange={(opt) => opt && setTargetScopeId(String(opt.value))}
                  />
                </div>
              )}

              {targetScopeType !== "global" && (
                <div className="dpc-profiles-modal__field">
                  <DropdownWrapper
                    name="dpc-target-mode"
                    label="Rule"
                    options={modeOptions}
                    value={targetMode}
                    onChange={(opt) =>
                      opt && setTargetMode(String(opt.value) as "include" | "exclude")
                    }
                  />
                </div>
              )}

              <Button
                size="small"
                isLoading={targetBusy}
                onClick={() => void handleSaveTarget()}
              >
                Add target
              </Button>
            </div>

            <div className="dpc-profiles-modal__section">
              <p className="dpc-profiles-modal__section-title">
                Active targets ({activeTargetProfile.targets.length})
              </p>
              {activeTargetProfile.targets.length === 0 ? (
                <p className="dpc-profiles-modal__hint">
                  No targets assigned. This profile is currently inactive on all devices.
                </p>
              ) : (
                <div className="dpc-profiles-modal__target-list">
                  {activeTargetProfile.targets.map((t) => (
                    <div
                      key={`${t.scope_type}-${t.scope_id}`}
                      className="dpc-profiles-modal__target-item"
                    >
                      <span>{formatTargetLabel(t)}</span>
                      <Button
                        variant="alert"
                        size="small"
                        disabled={targetBusy}
                        onClick={() => void handleDeleteTarget(t)}
                      >
                        Remove
                      </Button>
                    </div>
                  ))}
                </div>
              )}
            </div>
          </div>

          <div className="dpc-profiles-modal__footer">
            <Button
              variant="secondary"
              disabled={targetBusy}
              onClick={() => setTargetModalProfileId(null)}
            >
              Done
            </Button>
          </div>
        </Modal>
      )}

      {deleteTarget && (
        <Modal
          title={`Delete profile: ${deleteTarget.name}`}
          onExit={() => !deleting && setDeleteTarget(null)}
        >
          <div className="dpc-profiles-modal__body">
            <InfoBanner color="yellow">
              Deleting this profile will automatically clear its managed settings on
              every targeted Android DPC device on next sync.
            </InfoBanner>
          </div>
          <div className="dpc-profiles-modal__footer">
            <Button
              variant="secondary"
              disabled={deleting}
              onClick={() => setDeleteTarget(null)}
            >
              Cancel
            </Button>
            <Button
              variant="alert"
              isLoading={deleting}
              onClick={() => void handleConfirmDelete()}
            >
              Delete profile
            </Button>
          </div>
        </Modal>
      )}
    </div>
  );
};

interface IDpcProfileHostRow {
  host_id: number;
  team_id: number;
  assignment_to: string;
  status: string;
  generation: number;
  last_error?: string;
  updated_at?: string;
  applied_profiles: IDpcProfileRef[];
}

interface IDpcProfileStatusHostsModalProps {
  status: "verified" | "verifying" | "pending" | "failed" | null;
  teamId?: number;
  onExit: () => void;
}

export const DpcProfileStatusHostsModal = ({
  status,
  teamId,
  onExit,
}: IDpcProfileStatusHostsModalProps): JSX.Element | null => {
  const teamFilter = teamId && teamId > 0 ? teamId : 0;

  const { data, isLoading } = useQuery<{ hosts: IDpcProfileHostRow[] }>(
    ["fleet-dpc-profile-hosts", teamFilter, status],
    () =>
      sendRequest(
        "GET",
        `/v1/fleet/android_dpc/profiles/hosts?status=${encodeURIComponent(
          status || ""
        )}${teamFilter > 0 ? `&team_id=${teamFilter}` : ""}`
      ),
    { enabled: Boolean(status), retry: false }
  );

  const { data: dpcHostsData } = useQuery<{ hosts: IDpcHostSummary[] }>(
    ["fleet-dpc-hosts"],
    () => sendRequest("GET", "/v1/fleet/android_dpc/hosts"),
    { enabled: Boolean(status), retry: false }
  );

  if (!status) return null;

  const rows = data?.hosts || [];
  const hostMap = new Map<number, IDpcHostSummary>();
  for (const h of dpcHostsData?.hosts || []) {
    hostMap.set(h.id, h);
  }

  return (
    <Modal
      title={`Android DPC hosts — ${statusLabel(status)}`}
      onExit={onExit}
      width="large"
    >
      <div className="dpc-profiles-modal__body">
        {isLoading ? (
          <Spinner />
        ) : rows.length === 0 ? (
          <p className="dpc-profiles-modal__hint">
            No Android DPC hosts currently have status &ldquo;{statusLabel(status)}&rdquo;.
          </p>
        ) : (
          <div className="dpc-profiles-modal__target-list">
            {rows.map((r) => {
              const info = hostMap.get(r.host_id);
              const name = info?.hostname || `Host #${r.host_id}`;
              return (
                <div key={r.host_id} className="dpc-profiles-modal__host-row">
                  <div className="dpc-profiles-modal__host-main">
                    <a
                      href={`/hosts/${r.host_id}/controls`}
                      className="dpc-profiles-modal__host-link"
                    >
                      {name}
                    </a>
                    <span className="dpc-profiles__name-desc">
                      {r.assignment_to ? `${r.assignment_to} · ` : ""}
                      {r.applied_profiles.length > 0
                        ? r.applied_profiles.map((p) => p.name).join(", ")
                        : "No active profiles"}
                    </span>
                    {r.last_error && (
                      <span className="dpc-profiles__name-desc">
                        {r.last_error}
                      </span>
                    )}
                  </div>
                  <StatusIndicator
                    value={statusLabel(r.status)}
                    customIndicatorType={statusTone(r.status)}
                  />
                </div>
              );
            })}
          </div>
        )}
      </div>
      <div className="dpc-profiles-modal__footer">
        <Button variant="secondary" onClick={onExit}>
          Close
        </Button>
      </div>
    </Modal>
  );
};

interface IDpcHostProfileStatusProps {
  host: IHost;
  className?: string;
}

const EMPTY_POLICY_SHA256 =
  "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";

export const DpcHostProfileStatus = ({
  host,
  className,
}: IDpcHostProfileStatusProps): JSX.Element | null => {
  const [showDetails, setShowDetails] = useState(false);

  const enabled = isDpcHost(host);

  const { data, isLoading, refetch } = useQuery<{
    profile_status: IDpcHostProfileState;
  }>(
    ["fleet-dpc-host-profile-status", host.id],
    () =>
      sendRequest("GET", `/v1/fleet/android_dpc/hosts/${host.id}/profile-status`),
    {
      enabled,
      retry: false,
      refetchInterval: (latest) =>
        latest?.profile_status?.status === "pending" &&
        latest?.profile_status?.read_back_checksum !==
          latest?.profile_status?.desired_checksum
          ? 5000
          : 30000,
    }
  );

  if (!enabled) {
    return null;
  }

  const state = data?.profile_status;
  const isVerifying = Boolean(
    state &&
      state.status === "pending" &&
      state.desired_checksum &&
      state.desired_checksum !== EMPTY_POLICY_SHA256 &&
      state.read_back_checksum === state.desired_checksum
  );
  const displayStatus = isVerifying ? "verifying" : state?.status;
  const rawSettings = state?.verification?.settings;
  const verificationRows: IDpcVerificationSetting[] = Array.isArray(rawSettings)
    ? rawSettings
    : rawSettings && typeof rawSettings === "object"
    ? Object.entries(rawSettings).map(([k, v]) => ({
        key: k,
        ...(typeof v === "object" && v !== null ? v : { observed: v }),
      }))
    : [];

  return (
    <Card
      paddingSize="xlarge"
      className={`dpc-host-profile-status ${className || ""}`.trim()}
    >
      <div className="dpc-host-profile-status__header">
        <CardHeader
          header="Android DPC configuration profiles"
          subheader="Live merged profile enforcement and OS read-back verification."
        />
        <Button
          variant="secondary"
          size="small"
          onClick={() => void refetch()}
        >
          Refresh
        </Button>
      </div>

      {isLoading && !state ? (
        <Spinner />
      ) : !state ? null : (
        <>
          <div className="dpc-host-profile-status__meta-grid">
            <div className="dpc-host-profile-status__meta-item">
              <span className="dpc-host-profile-status__meta-label">Status</span>
              <span className="dpc-host-profile-status__meta-value">
                <StatusIndicator
                  value={statusLabel(displayStatus)}
                  customIndicatorType={statusTone(displayStatus)}
                />
              </span>
            </div>

            <div className="dpc-host-profile-status__meta-item">
              <span className="dpc-host-profile-status__meta-label">
                Applied profiles
              </span>
              <span className="dpc-host-profile-status__meta-value">
                {state.applied_profiles.length > 0
                  ? state.applied_profiles.map((p) => p.name).join(", ")
                  : "None"}
              </span>
            </div>

            <div className="dpc-host-profile-status__meta-item">
              <span className="dpc-host-profile-status__meta-label">
                Generation / Checksum
              </span>
              <span
                className="dpc-host-profile-status__meta-value dpc-profiles__mono"
                title={`Desired: ${state.desired_checksum}\nReported: ${state.reported_checksum || "none"}\nRead-back: ${state.read_back_checksum || "none"}`}
              >
                gen #{state.generation} · {shortHash(state.desired_checksum)}
              </span>
            </div>

            {state.updated_at && (
              <div className="dpc-host-profile-status__meta-item">
                <span className="dpc-host-profile-status__meta-label">
                  Last update
                </span>
                <span className="dpc-host-profile-status__meta-value">
                  <HumanTimeDiffWithDateTip timeString={state.updated_at} />
                </span>
              </div>
            )}
          </div>

          {state.last_error && (
            <InfoBanner
              color={
                isVerifying
                  ? "grey"
                  : state.status === "pending"
                  ? "yellow"
                  : "red"
              }
            >
              {state.last_error}
            </InfoBanner>
          )}

          {verificationRows.length > 0 && (
            <div className="dpc-host-profile-status__verification">
              <Button
                variant="link"
                size="small"
                onClick={() => setShowDetails((prev) => !prev)}
              >
                {showDetails
                  ? "Hide OS read-back verification details"
                  : `Show OS read-back verification (${verificationRows.length} settings)`}
              </Button>
              {showDetails && (
                <div className="dpc-host-profile-status__verification-list">
                  {verificationRows.map((row, idx) => {
                    const keyName = row.key || row.setting || `setting-${idx}`;
                    const ok =
                      row.verified === true ||
                      row.status === "verified" ||
                      (!row.error && row.status !== "failed");
                    return (
                      <div
                        key={`${keyName}-${idx}`}
                        className="dpc-host-profile-status__verification-row"
                      >
                        <span>
                          <strong>{keyName}</strong>
                          {row.operation ? ` (${row.operation})` : ""}
                        </span>
                        <StatusIndicator
                          value={
                            row.error
                              ? `Error: ${row.error}`
                              : row.status || (ok ? "Verified" : "Pending")
                          }
                          customIndicatorType={
                            row.error ? "error" : ok ? "success" : "warning"
                          }
                        />
                      </div>
                    );
                  })}
                </div>
              )}
            </div>
          )}
        </>
      )}
    </Card>
  );
};

export default DpcProfilesCard;
