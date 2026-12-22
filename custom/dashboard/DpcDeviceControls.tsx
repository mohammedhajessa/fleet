import React, { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { useQuery } from "react-query";
import { CellProps, Column } from "react-table";

import ActionsDropdown from "components/ActionsDropdown";
import Button from "components/buttons/Button";
import Card from "components/Card";
import CardHeader from "components/CardHeader";
import EmptyState from "components/EmptyState";
import DropdownWrapper from "components/forms/fields/DropdownWrapper";
import InputField from "components/forms/fields/InputField";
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
import { isDpcHost } from "fleetcustom/DpcMonitoring";
import { IDropdownOption } from "interfaces/dropdownOption";
import { IHost } from "interfaces/host";
import sendRequest from "services";

export interface IDpcDeviceApp {
  package_name: string;
  display_name: string;
  version_name: string;
  version_code: number;
  managed_by_fleet: boolean;
  catalog_package_name?: string;
  hidden?: boolean;
  enabled?: boolean;
  suspended?: boolean;
  requested_permissions?: string[];
  permission_states?: Record<string, string>;
  last_command_uuid?: string;
  last_command_type?: string;
  last_command_status?: string;
  last_command_error?: string;
  last_command_at?: string;
}

export interface IDpcCommandRecord {
  command_uuid: string;
  command_type: string;
  payload?: Record<string, unknown>;
  status: string;
  error_code?: string;
  error_message?: string;
  created_at: string;
  resolved_at?: string;
}

type IndicatorTone = "success" | "warning" | "error" | "indeterminate";

const PROTECTED_DPC_PACKAGE = "com.fleet.dpc";

const extractError = (err: unknown, fallback: string): string => {
  if (err && typeof err === "object") {
    const resp = err as { data?: { error?: string }; message?: string };
    if (resp.data?.error) return resp.data.error;
    if (resp.message) return resp.message;
  }
  return fallback;
};

const formatCommandLabel = (cmdType: string): string => {
  switch (cmdType) {
    case "set_app_hidden":
      return "Hide / Unhide app";
    case "set_app_suspended":
      return "Suspend / Unsuspend app";
    case "set_app_enabled":
      return "Enable / Disable app";
    case "launch_app":
      return "Launch app";
    case "set_app_permission":
      return "App permission";
    case "set_permission_policy":
      return "Permission policy";
    case "install_app":
      return "Install app";
    case "update_app":
      return "Update app";
    case "uninstall_app":
      return "Uninstall app";
    case "lock":
      return "Lock device";
    case "reboot":
      return "Reboot device";
    case "wipe":
      return "Wipe device";
    case "inventory":
      return "Refresh inventory";
    default:
      return cmdType.replace(/_/g, " ");
  }
};

const commandTone = (status?: string): IndicatorTone => {
  if (status === "acknowledged") return "success";
  if (status === "error") return "error";
  return "indeterminate";
};

const shortPermissionName = (permission: string): string => {
  const idx = permission.lastIndexOf(".");
  return idx >= 0 ? permission.slice(idx + 1) : permission;
};

const permissionStateTone = (state?: string): IndicatorTone => {
  if (state === "granted") return "success";
  if (state === "denied") return "error";
  return "indeterminate";
};

const permissionStateLabel = (state?: string): string => {
  if (state === "granted") return "Granted";
  if (state === "denied") return "Denied";
  return "Prompt / Unknown";
};

const formatCommandTarget = (cmd: IDpcCommandRecord): string => {
  const payload = cmd.payload;
  if (!payload) return "";
  const pkg = typeof payload.package_name === "string" ? payload.package_name : "";
  if (cmd.command_type === "set_app_hidden" && pkg) {
    return `${payload.hidden ? "Hide" : "Unhide"} ${pkg}`;
  }
  if (cmd.command_type === "set_app_suspended" && pkg) {
    return `${payload.suspended ? "Suspend" : "Unsuspend"} ${pkg}`;
  }
  if (cmd.command_type === "set_app_enabled" && pkg) {
    return `${payload.enabled ? "Enable" : "Disable"} ${pkg}`;
  }
  if (cmd.command_type === "set_app_permission" && pkg) {
    const perm =
      typeof payload.permission === "string"
        ? shortPermissionName(payload.permission)
        : "";
    const st = typeof payload.state === "string" ? payload.state : "";
    return `${pkg} · ${perm} → ${st}`;
  }
  if (cmd.command_type === "set_permission_policy") {
    const pol = typeof payload.policy === "string" ? payload.policy : "";
    return pol ? `Default: ${pol}` : "";
  }
  return pkg;
};

/**
 * Host Details -> Details tab card for Android DPC device actions:
 * default runtime permission policy, lock, reboot, wipe (with explicit confirmation),
 * and recent durable command receipts.
 */
export const DpcHostControls = ({
  host,
  canManage,
  className,
}: {
  host: IHost;
  canManage: boolean;
  className?: string;
}) => {
  const isDpc = isDpcHost(host);
  const [permPolicy, setPermPolicy] = useState<string>("prompt");
  const [busyAction, setBusyAction] = useState<string | null>(null);
  const [showRebootModal, setShowRebootModal] = useState(false);
  const [showWipeModal, setShowWipeModal] = useState(false);
  const [wipeConfirmText, setWipeConfirmText] = useState("");

  const { data, isLoading, refetch } = useQuery<{
    commands: IDpcCommandRecord[];
  }>(
    ["dpc-host-commands", host.id],
    () => sendRequest("GET", `/v1/fleet/android_dpc/hosts/${host.id}/commands?limit=8`),
    {
      enabled: isDpc,
      refetchInterval: (resp) =>
        resp?.commands?.some((c) => c.status === "pending") ? 4000 : false,
    }
  );

  const policyOptions = useMemo(
    () => [
      {
        label: "Prompt user (Default)",
        value: "prompt",
        helpText: "User chooses when an app asks for a runtime permission",
      },
      {
        label: "Auto-grant",
        value: "auto_grant",
        helpText: "Automatically grants runtime permission requests silently",
      },
      {
        label: "Auto-deny",
        value: "auto_deny",
        helpText: "Automatically denies runtime permission requests silently",
      },
    ],
    []
  );

  const runDeviceAction = useCallback(
    async (
      action: "lock" | "reboot" | "wipe" | "set_permission_policy",
      extra?: Record<string, unknown>
    ) => {
      setBusyAction(action);
      try {
        await sendRequest(
          "POST",
          `/v1/fleet/android_dpc/hosts/${host.id}/device-actions`,
          { action, ...extra }
        );
        if (action === "lock") {
          notify.success("Queued Lock command. Device will lock via Wake.");
        } else if (action === "reboot") {
          notify.success("Queued Reboot command. Device will reboot after acknowledging.");
          setShowRebootModal(false);
        } else if (action === "wipe") {
          notify.success("Queued Factory Wipe command.");
          setShowWipeModal(false);
          setWipeConfirmText("");
        } else {
          notify.success("Queued default permission policy update.");
        }
        await refetch();
      } catch (err) {
        notify.error(extractError(err, `Could not queue ${action} command.`));
      } finally {
        setBusyAction(null);
      }
    },
    [host.id, refetch]
  );

  if (!isDpc) {
    return null;
  }

  const commands = data?.commands || [];
  const expectedWipeToken = host.display_name || host.hostname || "WIPE";
  const wipeConfirmed =
    wipeConfirmText.trim() === expectedWipeToken ||
    wipeConfirmText.trim().toUpperCase() === "WIPE";

  return (
    <Card
      paddingSize="xlarge"
      className={`dpc-host-controls ${className || ""}`.trim()}
    >
      <div className="dpc-host-controls__header">
        <CardHeader
          header="Android DPC controls"
          subheader="Send durable Device Owner actions and permission policies via Wake."
        />
        <Button
          variant="secondary"
          size="small"
          onClick={() => refetch()}
          disabled={isLoading}
        >
          Refresh status
        </Button>
      </div>

      {canManage && (
        <div className="dpc-host-controls__grid">
          <div className="dpc-host-controls__panel">
            <h3 className="dpc-host-controls__panel-title">
              Default permission policy
            </h3>
            <p className="dpc-host-controls__panel-hint">
              Controls how Android responds to new runtime permission requests on
              this device.
            </p>
            <div className="dpc-host-controls__row">
              <div className="dpc-host-controls__policy-select">
                <DropdownWrapper
                  name="dpc-permission-policy"
                  options={policyOptions}
                  value={permPolicy}
                  isDisabled={busyAction !== null}
                  onChange={(opt) => opt && setPermPolicy(String(opt.value))}
                />
              </div>
              <Button
                variant="secondary"
                size="small"
                isLoading={busyAction === "set_permission_policy"}
                disabled={busyAction !== null}
                onClick={() =>
                  runDeviceAction("set_permission_policy", { policy: permPolicy })
                }
              >
                Apply
              </Button>
            </div>
          </div>

          <div className="dpc-host-controls__panel">
            <h3 className="dpc-host-controls__panel-title">
              Power &amp; security actions
            </h3>
            <p className="dpc-host-controls__panel-hint">
              Lock immediately, schedule a 5-second reboot, or factory wipe this
              Device Owner device.
            </p>
            <div className="dpc-host-controls__row">
              <Button
                variant="secondary"
                size="small"
                isLoading={busyAction === "lock"}
                disabled={busyAction !== null}
                onClick={() => runDeviceAction("lock")}
              >
                Lock device
              </Button>
              <Button
                variant="secondary"
                size="small"
                disabled={busyAction !== null}
                onClick={() => setShowRebootModal(true)}
              >
                Reboot
              </Button>
              <Button
                variant="alert"
                size="small"
                disabled={busyAction !== null}
                onClick={() => {
                  setWipeConfirmText("");
                  setShowWipeModal(true);
                }}
              >
                Wipe device
              </Button>
            </div>
          </div>
        </div>
      )}

      <div className="dpc-host-controls__commands">
        <div className="dpc-host-controls__commands-header">
          <h3 className="dpc-host-controls__panel-title">Recent DPC commands</h3>
          <span className="dpc-host-controls__command-meta">
            {commands.length} recent
          </span>
        </div>

        {isLoading ? (
          <Spinner />
        ) : commands.length === 0 ? (
          <p className="dpc-host-controls__panel-hint">
            No recent DPC commands recorded for this host yet.
          </p>
        ) : (
          <div className="dpc-host-controls__commands-list">
            {commands.map((cmd) => {
              const target = formatCommandTarget(cmd);
              return (
                <div
                  key={cmd.command_uuid}
                  className="dpc-host-controls__command-item"
                >
                  <div className="dpc-host-controls__command-main">
                    <StatusIndicator
                      value={`${formatCommandLabel(cmd.command_type)} · ${
                        cmd.status
                      }`}
                      customIndicatorType={commandTone(cmd.status)}
                    />
                    {target && (
                      <span className="dpc-host-controls__command-meta">
                        {target}
                      </span>
                    )}
                    {cmd.error_message && (
                      <span
                        className={
                          cmd.status === "error"
                            ? "dpc-host-controls__command-error"
                            : "dpc-host-controls__command-meta"
                        }
                      >
                        {cmd.error_message}
                      </span>
                    )}
                  </div>
                  <span className="dpc-host-controls__command-meta">
                    <HumanTimeDiffWithDateTip
                      timeString={cmd.resolved_at || cmd.created_at}
                    />
                  </span>
                </div>
              );
            })}
          </div>
        )}
      </div>

      {showRebootModal && (
        <Modal
          title="Reboot Android device"
          onExit={() => setShowRebootModal(false)}
          width="medium"
        >
          <div className="dpc-confirm-modal__body">
            <p className="dpc-confirm-modal__text">
              Reboot{" "}
              <strong>{host.display_name || host.hostname}</strong>? The device
              will acknowledge the command and reboot 5 seconds later.
            </p>
            <div className="modal-cta-wrap">
              <Button
                isLoading={busyAction === "reboot"}
                disabled={busyAction !== null}
                onClick={() => runDeviceAction("reboot")}
              >
                Reboot device
              </Button>
              <Button
                variant="secondary"
                disabled={busyAction !== null}
                onClick={() => setShowRebootModal(false)}
              >
                Cancel
              </Button>
            </div>
          </div>
        </Modal>
      )}

      {showWipeModal && (
        <Modal
          title="Factory wipe Android device"
          onExit={() => setShowWipeModal(false)}
          width="medium"
        >
          <div className="dpc-confirm-modal__body">
            <InfoBanner color="yellow">
              This will permanently erase all user data and unenroll{" "}
              <strong>{host.display_name || host.hostname}</strong>. This action
              cannot be undone.
            </InfoBanner>
            <InputField
              name="dpc-wipe-confirm"
              label={`Type "${expectedWipeToken}" or "WIPE" to confirm`}
              placeholder={expectedWipeToken}
              value={wipeConfirmText}
              onChange={(val: string) => setWipeConfirmText(val)}
            />
            <div className="modal-cta-wrap">
              <Button
                variant="alert"
                isLoading={busyAction === "wipe"}
                disabled={!wipeConfirmed || busyAction !== null}
                onClick={() =>
                  runDeviceAction("wipe", {
                    confirm_wipe: true,
                    wipe_external_storage: true,
                  })
                }
              >
                Wipe device
              </Button>
              <Button
                variant="secondary"
                disabled={busyAction !== null}
                onClick={() => setShowWipeModal(false)}
              >
                Cancel
              </Button>
            </div>
          </div>
        </Modal>
      )}
    </Card>
  );
};

type DeviceAppFilter =
  | "all"
  | "hidden"
  | "suspended"
  | "disabled"
  | "managed"
  | "permissions";

/**
 * Host Details -> Software tab card showing EVERY installed (and hidden) app on
 * the Android DPC device, with live Hide/Unhide, Suspend/Unsuspend, Enable/Disable,
 * Launch, and per-app Runtime Permissions management.
 */
export const DpcDeviceApps = ({
  host,
  canManageApps,
}: {
  host: IHost;
  canManageApps: boolean;
}) => {
  const isDpc = isDpcHost(host);
  const [searchQuery, setSearchQuery] = useState("");
  const [filterMode, setFilterMode] = useState<DeviceAppFilter>("all");
  const [busyPackage, setBusyPackage] = useState<string | null>(null);
  const [permModalPkg, setPermModalPkg] = useState<string | null>(null);
  const [busyPermKey, setBusyPermKey] = useState<string | null>(null);

  const { data, isLoading, error, refetch } = useQuery<{
    apps: IDpcDeviceApp[];
  }>(
    ["dpc-device-apps", host.id],
    () => sendRequest("GET", `/v1/fleet/android_dpc/hosts/${host.id}/device-apps`),
    {
      enabled: isDpc,
      refetchInterval: (resp) =>
        resp?.apps?.some((a) => a.last_command_status === "pending")
          ? 4000
          : false,
    }
  );

  const allApps = data?.apps || [];

  const filterOptions = useMemo(
    () => [
      { label: `All device apps (${allApps.length})`, value: "all" },
      {
        label: `Hidden (${allApps.filter((a) => a.hidden === true).length})`,
        value: "hidden",
      },
      {
        label: `Suspended (${
          allApps.filter((a) => a.suspended === true).length
        })`,
        value: "suspended",
      },
      {
        label: `Disabled (${allApps.filter((a) => a.enabled === false).length})`,
        value: "disabled",
      },
      {
        label: `Fleet-managed (${
          allApps.filter((a) => a.managed_by_fleet).length
        })`,
        value: "managed",
      },
      {
        label: `With runtime permissions (${
          allApps.filter((a) => (a.requested_permissions?.length || 0) > 0)
            .length
        })`,
        value: "permissions",
      },
    ],
    [allApps]
  );

  const filteredApps = useMemo(() => {
    const needle = searchQuery.trim().toLowerCase();
    return allApps.filter((app) => {
      if (filterMode === "hidden" && app.hidden !== true) return false;
      if (filterMode === "suspended" && app.suspended !== true) return false;
      if (filterMode === "disabled" && app.enabled !== false) return false;
      if (filterMode === "managed" && !app.managed_by_fleet) return false;
      if (
        filterMode === "permissions" &&
        (app.requested_permissions?.length || 0) === 0
      ) {
        return false;
      }
      if (
        needle &&
        !app.display_name.toLowerCase().includes(needle) &&
        !app.package_name.toLowerCase().includes(needle)
      ) {
        return false;
      }
      return true;
    });
  }, [allApps, filterMode, searchQuery]);

  const activePermApp = useMemo(
    () => allApps.find((a) => a.package_name === permModalPkg) || null,
    [allApps, permModalPkg]
  );

  const refreshTimersRef = useRef<number[]>([]);
  const scheduleFollowUpRefresh = useCallback(() => {
    refreshTimersRef.current.forEach((id) => window.clearTimeout(id));
    refreshTimersRef.current = [
      window.setTimeout(() => refetch(), 2500),
      window.setTimeout(() => refetch(), 5500),
    ];
  }, [refetch]);

  useEffect(() => {
    return () => {
      refreshTimersRef.current.forEach((id) => window.clearTimeout(id));
    };
  }, []);

  const runAppControl = useCallback(
    async (
      app: IDpcDeviceApp,
      action:
        | "hide"
        | "unhide"
        | "suspend"
        | "unsuspend"
        | "disable"
        | "enable"
        | "launch"
    ) => {
      setBusyPackage(app.package_name);
      try {
        await sendRequest(
          "POST",
          `/v1/fleet/android_dpc/hosts/${host.id}/device-apps/action`,
          {
            action,
            package_name: app.package_name,
          }
        );
        notify.success(
          `Queued ${action} for ${app.display_name}. Device will apply via Wake.`
        );
        await refetch();
        scheduleFollowUpRefresh();
      } catch (err) {
        notify.error(
          extractError(err, `Could not ${action} ${app.display_name}.`)
        );
      } finally {
        setBusyPackage(null);
      }
    },
    [host.id, refetch, scheduleFollowUpRefresh]
  );

  const runPermissionChange = useCallback(
    async (
      app: IDpcDeviceApp,
      permission: string,
      state: "grant" | "deny" | "reset"
    ) => {
      const key = `${permission}:${state}`;
      setBusyPermKey(key);
      try {
        await sendRequest(
          "POST",
          `/v1/fleet/android_dpc/hosts/${host.id}/device-apps/action`,
          {
            action: "set_permission",
            package_name: app.package_name,
            permission,
            state,
          }
        );
        notify.success(
          `Queued ${state} for ${shortPermissionName(permission)} on ${
            app.display_name
          }.`
        );
        await refetch();
        scheduleFollowUpRefresh();
      } catch (err) {
        notify.error(
          extractError(
            err,
            `Could not update permission ${shortPermissionName(permission)}.`
          )
        );
      } finally {
        setBusyPermKey(null);
      }
    },
    [host.id, refetch, scheduleFollowUpRefresh]
  );

  const runBulkPermissions = useCallback(
    async (
      app: IDpcDeviceApp,
      action: "lock_all_permissions" | "unlock_all_permissions"
    ) => {
      setBusyPermKey(action);
      try {
        const res = (await sendRequest(
          "POST",
          `/v1/fleet/android_dpc/hosts/${host.id}/device-apps/action`,
          {
            action,
            package_name: app.package_name,
          }
        )) as { count?: number };
        const count = res?.count ?? app.requested_permissions?.length ?? 0;
        notify.success(
          action === "lock_all_permissions"
            ? `Queued Admin-only lock for ${count} permissions on ${app.display_name}. Users can no longer edit them in Android Settings.`
            : `Queued unlock (user-editable) for ${count} permissions on ${app.display_name}.`
        );
        await refetch();
        scheduleFollowUpRefresh();
      } catch (err) {
        notify.error(
          extractError(
            err,
            `Could not update all permissions on ${app.display_name}.`
          )
        );
      } finally {
        setBusyPermKey(null);
      }
    },
    [host.id, refetch, scheduleFollowUpRefresh]
  );

  const columns = useMemo<Column<IDpcDeviceApp>[]>(() => {
    const cols: Column<IDpcDeviceApp>[] = [
      {
        Header: () => <HeaderCell value="Application" />,
        accessor: "display_name",
        disableSortBy: true,
        Cell: ({ row }: CellProps<IDpcDeviceApp>) => (
          <div>
            <div className="software-dpc-apps__app-name">
              <TooltipTruncatedText value={row.original.display_name} />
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
        Cell: ({ row }: CellProps<IDpcDeviceApp>) => (
          <div>
            <div>{row.original.version_name || "—"}</div>
            {row.original.version_code > 0 && (
              <div className="software-dpc-apps__app-subtext">
                Code {row.original.version_code}
              </div>
            )}
          </div>
        ),
      },
      {
        Header: () => <HeaderCell value="State" />,
        accessor: "hidden",
        disableSortBy: true,
        Cell: ({ row }: CellProps<IDpcDeviceApp>) => {
          const app = row.original;
          const badges: Array<{ label: string; cls: string }> = [];
          if (app.hidden === true) {
            badges.push({
              label: "Hidden",
              cls: "dpc-device-apps__badge--danger",
            });
          } else if (app.hidden === false) {
            badges.push({
              label: "Visible",
              cls: "dpc-device-apps__badge--visible",
            });
          }
          if (app.suspended === true) {
            badges.push({
              label: "Suspended",
              cls: "dpc-device-apps__badge--danger",
            });
          }
          if (app.enabled === false) {
            badges.push({
              label: "Disabled",
              cls: "dpc-device-apps__badge--danger",
            });
          }
          if (app.managed_by_fleet) {
            badges.push({
              label: "Fleet-managed",
              cls: "dpc-device-apps__badge--muted",
            });
          }
          if (badges.length === 0) {
            return <span className="software-dpc-apps__app-subtext">—</span>;
          }
          return (
            <div className="dpc-device-apps__states">
              {badges.map((b) => (
                <span
                  key={b.label}
                  className={`dpc-device-apps__badge ${b.cls}`}
                >
                  {b.label}
                </span>
              ))}
            </div>
          );
        },
      },
      {
        Header: () => <HeaderCell value="Permissions" />,
        accessor: "requested_permissions",
        disableSortBy: true,
        Cell: ({ row }: CellProps<IDpcDeviceApp>) => {
          const app = row.original;
          const perms = app.requested_permissions || [];
          if (perms.length === 0) {
            return <span className="software-dpc-apps__app-subtext">None</span>;
          }
          const granted = perms.filter(
            (p) => app.permission_states?.[p] === "granted"
          ).length;
          return (
            <div className="dpc-device-apps__perm-cell">
              <span className="software-dpc-apps__app-subtext">
                {granted}/{perms.length} granted
              </span>
              <Button
                variant="subdued"
                size="small"
                onClick={() => setPermModalPkg(app.package_name)}
              >
                {canManageApps ? "Manage" : "View"}
              </Button>
            </div>
          );
        },
      },
      {
        Header: () => <HeaderCell value="Latest action" />,
        accessor: "last_command_status",
        disableSortBy: true,
        Cell: ({ row }: CellProps<IDpcDeviceApp>) => {
          const app = row.original;
          if (!app.last_command_type) {
            return <span className="software-dpc-apps__app-subtext">—</span>;
          }
          return (
            <div>
              <StatusIndicator
                value={`${formatCommandLabel(app.last_command_type)} · ${
                  app.last_command_status || "pending"
                }`}
                customIndicatorType={commandTone(app.last_command_status)}
              />
              {app.last_command_at && (
                <div className="software-dpc-apps__app-subtext">
                  <HumanTimeDiffWithDateTip timeString={app.last_command_at} />
                </div>
              )}
              {app.last_command_error && (
                <div className="dpc-host-controls__command-error">
                  {app.last_command_error}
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
        Cell: ({ row }: CellProps<IDpcDeviceApp>) => {
          const app = row.original;
          const isProtected =
            app.package_name.toLowerCase() === PROTECTED_DPC_PACKAGE;
          const options: IDropdownOption[] = [
            app.hidden === true
              ? { label: "Unhide app", value: "unhide" }
              : { label: "Hide app", value: "hide" },
          ];
          if (!isProtected) {
            options.push(
              app.suspended === true
                ? { label: "Unsuspend app", value: "unsuspend" }
                : { label: "Suspend app (Stop use)", value: "suspend" },
              app.enabled === false
                ? { label: "Enable app", value: "enable" }
                : { label: "Disable app", value: "disable" }
            );
          }
          if (
            app.hidden !== true &&
            app.suspended !== true &&
            app.enabled !== false
          ) {
            options.push({ label: "Launch app", value: "launch" });
          }
          if ((app.requested_permissions?.length || 0) > 0) {
            options.push({
              label: "Manage permissions…",
              value: "permissions",
            });
          }
          return (
            <ActionsDropdown
              options={options}
              placeholder="Actions"
              disabled={busyPackage === app.package_name}
              onChange={(val: string) => {
                if (val === "permissions") {
                  setPermModalPkg(app.package_name);
                } else if (
                  val === "hide" ||
                  val === "unhide" ||
                  val === "suspend" ||
                  val === "unsuspend" ||
                  val === "disable" ||
                  val === "enable" ||
                  val === "launch"
                ) {
                  runAppControl(app, val);
                }
              }}
            />
          );
        },
      });
    }

    return cols;
  }, [busyPackage, canManageApps, runAppControl]);

  if (!isDpc) {
    return null;
  }

  return (
    <Card
      paddingSize="xlarge"
      className="dpc-device-apps"
    >
      <div className="dpc-device-apps__header">
        <CardHeader
          header="Installed device apps & permissions"
          subheader="Hide, suspend, disable, launch, or manage runtime permissions for any app reported by this Android DPC device."
        />
        <Button
          variant="secondary"
          size="small"
          onClick={() => refetch()}
          disabled={isLoading}
        >
          Refresh apps
        </Button>
      </div>

      {Boolean(error) && (
        <InfoBanner color="yellow">
          Could not load installed device apps for this host.
        </InfoBanner>
      )}

      <div className="dpc-device-apps__toolbar">
        <div className="dpc-device-apps__search">
          <InputField
            name="dpc-device-apps-search"
            placeholder="Search installed apps by name or package ID"
            value={searchQuery}
            onChange={(val: string) => setSearchQuery(val)}
          />
        </div>
        <div className="dpc-device-apps__filter">
          <DropdownWrapper
            name="dpc-device-apps-filter"
            options={filterOptions}
            value={filterMode}
            onChange={(opt) =>
              opt && setFilterMode(String(opt.value) as DeviceAppFilter)
            }
          />
        </div>
      </div>

      {isLoading ? (
        <Spinner />
      ) : (
        <TableContainer
          columnConfigs={columns}
          data={filteredApps}
          isLoading={isLoading}
          defaultSortHeader="display_name"
          defaultSortDirection="asc"
          showMarkAllPages={false}
          isAllPagesSelected={false}
          disablePagination={false}
          pageSize={25}
          isClientSidePagination
          isClientSideFilter={false}
          disableMultiRowSelect
          renderCount={() => (
            <TableCount name="apps" count={filteredApps.length} />
          )}
          emptyComponent={() => (
            <EmptyState
              header="No matching apps on this device"
              info="Apps reported in the latest Android DPC inventory will appear here."
            />
          )}
        />
      )}

      {activePermApp && (
        <Modal
          title={`Permissions — ${activePermApp.display_name}`}
          onExit={() => setPermModalPkg(null)}
          width="large"
        >
          <div className="dpc-permissions-modal__body">
            <InfoBanner icon="info-outline" iconColor="ui-fleet-black-50">
              Package: <strong>{activePermApp.package_name}</strong>. Setting a
              permission to <strong>Grant</strong> or <strong>Deny</strong>{" "}
              locks it as admin-only in Android Settings so users cannot change
              it.
            </InfoBanner>

            {canManageApps && (
              <div className="dpc-permissions-modal__bulk-bar">
                <Button
                  variant="secondary"
                  size="small"
                  isLoading={busyPermKey === "lock_all_permissions"}
                  disabled={busyPermKey !== null}
                  onClick={() =>
                    runBulkPermissions(activePermApp, "lock_all_permissions")
                  }
                >
                  Lock all permissions (Admin-only)
                </Button>
                <Button
                  variant="subdued"
                  size="small"
                  isLoading={busyPermKey === "unlock_all_permissions"}
                  disabled={busyPermKey !== null}
                  onClick={() =>
                    runBulkPermissions(activePermApp, "unlock_all_permissions")
                  }
                >
                  Unlock all (User-editable)
                </Button>
              </div>
            )}

            <div className="dpc-permissions-modal__list">
              {(activePermApp.requested_permissions || []).map((perm) => {
                const state = activePermApp.permission_states?.[perm];
                return (
                  <div key={perm} className="dpc-permissions-modal__row">
                    <div className="dpc-permissions-modal__perm-info">
                      <span className="dpc-permissions-modal__perm-short">
                        {shortPermissionName(perm)}
                      </span>
                      <span className="dpc-permissions-modal__perm-full">
                        {perm}
                      </span>
                    </div>

                    <div className="dpc-permissions-modal__perm-actions">
                      <StatusIndicator
                        value={permissionStateLabel(state)}
                        customIndicatorType={permissionStateTone(state)}
                      />
                      {canManageApps && (
                        <>
                          <Button
                            variant="secondary"
                            size="small"
                            isLoading={busyPermKey === `${perm}:grant`}
                            disabled={busyPermKey !== null}
                            onClick={() =>
                              runPermissionChange(activePermApp, perm, "grant")
                            }
                          >
                            Grant
                          </Button>
                          <Button
                            variant="secondary"
                            size="small"
                            isLoading={busyPermKey === `${perm}:deny`}
                            disabled={busyPermKey !== null}
                            onClick={() =>
                              runPermissionChange(activePermApp, perm, "deny")
                            }
                          >
                            Deny
                          </Button>
                          <Button
                            variant="subdued"
                            size="small"
                            isLoading={busyPermKey === `${perm}:reset`}
                            disabled={busyPermKey !== null}
                            onClick={() =>
                              runPermissionChange(activePermApp, perm, "reset")
                            }
                          >
                            Reset
                          </Button>
                        </>
                      )}
                    </div>
                  </div>
                );
              })}
            </div>

            <div className="modal-cta-wrap">
              <Button
                variant="secondary"
                onClick={() => setPermModalPkg(null)}
              >
                Done
              </Button>
            </div>
          </div>
        </Modal>
      )}
    </Card>
  );
};
