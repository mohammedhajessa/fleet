"""Build a disposable Fleet candidate with the P4-03 registration in WSL."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[2]
_COMPOSITION = json.loads((ROOT / "tooling/composition.json").read_text())
PIN = _COMPOSITION["commit"]
DEFAULT_VERSION = _COMPOSITION["tag"].removeprefix("fleet-v").removeprefix("v")
TARGET = Path("server/fleetcustom")
MDM = Path("frontend/pages/admin/IntegrationsPage/cards/MdmSettings/AndroidMdmPage/AndroidMdmPage.tsx")
MDM_SUMMARY = MDM.parents[1] / "components/MdmSettingsSection/MdmSettingsSection.tsx"
ANDROID = Path("frontend/components/AddHostsModal/PlatformWrapper/AndroidPanel/AndroidPanel.tsx")
IMPORT = '\tembedded "github.com/fleetdm/fleet/v4/server/fleetcustom/adapters/fleet"\n'
MAKE = ("apiHandler, err = service.MakeHandler(svc, config, httpLogger, limiterStore, redisPool, carveStore,\n"
        "\t\t\t[]endpointer.HandlerRoutesFunc{android_service.GetRoutes(svc, eeAndroidSvc), activityRoutes, "
        "notificationsRoutes, acmeRoutes, chartRoutes}, extra...)")
MAKE_V5 = ("apiHandler, err = service.MakeHandler(svc, config, httpLogger, limiterStore, redisPool, carveStore,\n"
           "\t\t\tservice.FeatureRoutes(android_service.GetRoutes(svc, eeAndroidSvc), activityRoutes, "
           "notificationsRoutes, acmeRoutes, chartRoutes), extra...)")


def sha(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def replace_once(contents, old, new):
    if contents.count(old) != 1:
        raise ValueError(f"unexpected anchor: {old[:80]!r}")
    return contents.replace(old, new, 1)


def replace_any_once(contents, variants):
    for old, new in variants:
        if contents.count(old) == 1:
            return contents.replace(old, new, 1)
    raise ValueError(f"unexpected anchor (none of {len(variants)} exact variants matched): {variants[0][0][:80]!r}")


def dashboard_digest(source):
    template = source / "frontend/templates/react.tmpl"
    entries = [template, *sorted((source / "assets").rglob("*"))]
    hashed = hashlib.sha256()
    for path in entries:
        if path.is_symlink():
            raise ValueError("unexpected symlink in the Dashboard export")
        if path.is_file():
            hashed.update(str(path.relative_to(source)).encode() + b"\0" + bytes.fromhex(sha(path)))
    return hashed.hexdigest()


def install_dashboard(source):
    dashboard = ROOT / "custom/dashboard"
    overlay = source / "frontend/fleetcustom"
    overlay.mkdir()
    for filename in ("DpcEnrollment.tsx", "enrollment-qr.js"):
        shutil.copyfile(dashboard / filename, overlay / filename)

    panel = source / ANDROID
    content = replace_once(
        panel.read_bytes(), b'import PATHS from "router/paths";',
        b'import { AndroidEnrollment } from "fleetcustom/DpcEnrollment";\nimport PATHS from "router/paths";',
    )
    content = replace_once(content, b"const AndroidPanel = ", b"const GoogleAndroidPanel = ")
    panel.write_bytes(replace_once(content, b"export default AndroidPanel;", b"""const AndroidPanel = (props: IAndroidPanelProps) => {
  const { isAndroidMdmEnabledAndConfigured } = useContext(AppContext);
  return (
    <AndroidEnrollment
      enrollSecret={props.enrollSecret}
      googleConfigured={!!isAndroidMdmEnabledAndConfigured}
    >
      <GoogleAndroidPanel {...props} />
    </AndroidEnrollment>
  );
};

export default AndroidPanel;"""))

    settings = source / MDM
    content = replace_once(
        settings.read_bytes(), b'import TurnOffAndroidMdmModal ',
        b'import { DpcEnrollmentSettings } from "fleetcustom/DpcEnrollment";\n\nimport TurnOffAndroidMdmModal ',
    )
    settings.write_bytes(replace_once(
        content, b"      {showTurnOffMdmModal && (", b"      <DpcEnrollmentSettings />\n      {showTurnOffMdmModal && (",
    ))
    summary = source / MDM_SUMMARY
    content = replace_once(
        summary.read_bytes(), b'import PATHS from "router/paths";',
        b'import { DpcEnrollmentSettingsLink } from "fleetcustom/DpcEnrollment";\nimport PATHS from "router/paths";',
    )
    summary.write_bytes(replace_once(
        content, b"        <AndroidMdmCard", b"        <DpcEnrollmentSettingsLink />\n        <AndroidMdmCard",
    ))


def install_android_pubsub(source):
    # Do not redirect POSTs from subscriptions already registered with a
    # double slash. Keep dispatch inside Fleet's original router and auth.
    serve = source / "cmd/fleet/serve.go"
    v4_anchor = b"\tsrv = config.Server.DefaultHTTPServer(ctx, handler)\n"
    v5_anchor = b"\tsrv = config.Server.DefaultHTTPServer(ctx, rootMux)\n"
    serve.write_bytes(replace_any_once(
        serve.read_bytes(),
        [
            (v4_anchor, b"\thandler = embedded.WithDPCTransferDeadlines(embedded.NormalizeAndroidPubSubPath(handler, config.Server.URLPrefix), config.Server.URLPrefix)\n" + v4_anchor),
            (v5_anchor, b"\tdpcHTTPHandler := embedded.WithDPCTransferDeadlines(embedded.NormalizeAndroidPubSubPath(rootMux, config.Server.URLPrefix), config.Server.URLPrefix)\n\tsrv = config.Server.DefaultHTTPServer(ctx, dpcHTTPHandler)\n"),
        ],
    ))
    # Generate a clean callback URL for new subscriptions.
    android = source / "server/mdm/android/service/service.go"
    android.write_bytes(replace_once(
        android.read_bytes(),
        b'PubSubPushURL:   appConfig.ServerSettings.ServerURL + pubSubPushPath + "?token=" + pubSubToken,',
        b'PubSubPushURL:   strings.TrimRight(appConfig.ServerSettings.ServerURL, "/") + pubSubPushPath + "?token=" + pubSubToken,',
    ))


def install_dpc_team_transfer(source):
    serve = source / "cmd/fleet/serve.go"
    anchor = b"\t\tapiHandler = service.WithMDMSSOCallbackRedirect(svc, logger, apiHandler)\n"
    serve.write_bytes(replace_once(
        serve.read_bytes(), anchor,
        b"\t\tapiHandler = embedded.WithDPCTransferReconciliation(apiHandler, ds, dpcDB)\n" + anchor,
    ))

    transfers = source / "server/service/hosts.go"
    original = replace_once(
        transfers.read_bytes(), b'\t"github.com/fleetdm/fleet/v4/server/fleet"\n',
        b'\t"github.com/fleetdm/fleet/v4/server/fleet"\n' + IMPORT.encode(),
    )
    anchor = b"\tif err := svc.ds.AddHostsToTeam(ctx, fleet.NewAddHostsToTeamParams(teamID, hostIDs)); err != nil {\n"
    if original.count(anchor) != 2:
        raise ValueError("unexpected Fleet transfer anchors")
    original = original.replace(anchor, b"\tif err := embedded.CheckDPCTeamTransfer(ctx, hostIDs, teamID); err != nil {\n\t\treturn err\n\t}\n" + anchor)
    for arg in (b"nil", b"hostNames"):
        call = b"svc.createTransferredHostsActivity(ctx, teamID, hostIDs, " + arg + b")"
        original = replace_once(
            original, b"\treturn " + call + b"\n",
            b"\tif err := " + call + b"; err != nil {\n\t\treturn err\n\t}\n"
            b"\treturn embedded.ReconcileDPCTeamTransfer(ctx, hostIDs, teamID)\n",
        )
    transfers.write_bytes(original)


def install_dpc_monitoring(source):
    models = source / "server/fleet/hosts.go"
    text = models.read_bytes()
    text = replace_once(text, b"type MDMHostData struct {\n", b"""type DPCMonitoringReport struct {
\tLastSeen *time.Time `json:"last_seen"`
\tInventoryAt *time.Time `json:"inventory_at"`
\tOwnerObservedAt *time.Time `json:"owner_observed_at"`
\tDeviceOwner *bool `json:"device_owner"`
\tProfileOwner *bool `json:"profile_owner"`
\tVersion string `json:"dpc_version,omitempty"`
}

type MDMHostData struct {
\tAndroidProvider string `json:"android_provider,omitempty" db:"-" csv:"-"`
\tAndroidManagementMode string `json:"android_management_mode,omitempty" db:"-" csv:"-"`
\tAndroidDPC *DPCMonitoringReport `json:"android_dpc,omitempty" db:"-" csv:"-"`
""")
    text = replace_once(text, b"type Host struct {\n",
        b'type Host struct {\n\tAssignmentTo *string `json:"assignment_to,omitempty" db:"-" csv:"-"`\n'
        b'\tDPCStatus HostStatus `json:"-" db:"-" csv:"-"`\n')
    text = replace_once(text, b'\tStatusOffline = HostStatus("offline")\n',
        b'\tStatusOffline = HostStatus("offline")\n'
        b'\t// StatusUnknown is returned for a Custom DPC without usable report evidence.\n'
        b'\tStatusUnknown = HostStatus("unknown")\n')
    text = replace_once(text, b"case StatusOnline, StatusOffline, StatusNew, StatusMissing, StatusMIA, StatusEnrolled:",
        b"case StatusOnline, StatusOffline, StatusUnknown, StatusNew, StatusMissing, StatusMIA, StatusEnrolled:")
    text = replace_once(text, b"type HostSummary struct {\n",
        b'type HostSummary struct {\n\tUnknownCount uint `json:"unknown_count" db:"dpc_unknown"`\n')
    anchor = b"func (h *Host) Status(now time.Time) HostStatus {\n"
    models.write_bytes(replace_once(text, anchor,
        anchor + b"\tif h.DPCStatus != \"\" {\n\t\treturn h.DPCStatus\n\t}\n"))
    (source / "server/fleet/dpc_connectivity.go").write_text("""package fleet

import (
    "context"
    "strconv"
    "strings"
)

type dpcConnectivityContextKey struct{}
type DPCConnectivity map[string]HostStatus

func DPCConnectivityKey(id uint64, uuid string, team uint64) string {
    return strconv.FormatUint(id, 10) + ":" + strings.ToLower(uuid) + ":" + strconv.FormatUint(team, 10)
}

func WithDPCConnectivity(ctx context.Context, statuses DPCConnectivity) context.Context {
    return context.WithValue(ctx, dpcConnectivityContextKey{}, statuses)
}

func DPCConnectivityFromContext(ctx context.Context) (DPCConnectivity, bool) {
    statuses, ok := ctx.Value(dpcConnectivityContextKey{}).(DPCConnectivity)
    return statuses, ok
}

const CustomDPCPlatformLike = "fleet-dpc"

func IsCustomDPCConnectivityHost(h *Host) bool {
    return h.Platform == "android" && h.PlatformLike == CustomDPCPlatformLike &&
        h.NodeKey == nil && h.OrbitNodeKey == nil && h.OsqueryHostID == nil
}
""", encoding="utf-8")

    host_service = source / "server/service/hosts.go"
    text = host_service.read_bytes()
    if text.count(IMPORT.encode()) != 1:
        raise ValueError("the DPC Fleet import is required")
    anchor = b"func hostDetailResponseForHost(ctx context.Context, svc fleet.Service, host *fleet.HostDetail) (*fleet.HostDetailResponse, error) {\n"
    text = replace_once(text, anchor,
        b"""// applyDPCMonitoring runs only after native Fleet selected an authorized host.
func applyDPCMonitoring(ctx context.Context, host *fleet.Host) error {
\tview, err := embedded.ObserveDPC(ctx, host)
\tif err != nil {
\t\treturn err
\t}
\tif view == nil {
\t\tembedded.ApplyDPCConnectivity(ctx, host, time.Now(), nil)
\t\treturn nil
\t}
\tembedded.ApplyDPCConnectivity(ctx, host, time.Now(), view.ConnectivitySeen)
\thost.AssignmentTo = &view.Assignment
\thost.MDM.AndroidProvider = "fleet_dpc"
\thost.MDM.AndroidManagementMode = view.Mode
\thost.MDM.AndroidDPC = &fleet.DPCMonitoringReport{
\t\tLastSeen: view.Report.LastSeen, InventoryAt: view.Report.InventoryAt,
\t\tOwnerObservedAt: view.Report.OwnerObservedAt, DeviceOwner: view.Report.DeviceOwner,
\t\tProfileOwner: view.Report.ProfileOwner, Version: view.Report.Version,
\t}
\treturn nil
}

""" + anchor + b"\tif err := applyDPCMonitoring(ctx, &host.Host); err != nil {\n\t\treturn nil, err\n\t}\n")
    for anchor, return_error in (
        (b"\thosts, err := svc.ds.ListHosts(ctx, filter, opt)\n", b"nil, err"),
        (b"\tvar count int\n\tvar err error\n\tif labelID != nil {\n", b"0, err"),
        (b"\thostSummary, err := svc.ds.GenerateHostStatusStatistics(ctx, filter, svc.clock.Now(), platform, lowDiskSpace)\n", b"nil, err"),
    ):
        text = replace_once(text, anchor,
            b"\tdpcCtx, err := embedded.WithDPCConnectivity(ctx, svc.clock.Now())\n"
            b"\tif err != nil {\n\t\treturn " + return_error + b"\n\t}\n\tctx = dpcCtx\n" +
            anchor.replace(b"\tvar err error\n", b""))
    anchor = b"\t\t\t\tif !yield(host, nil) {\n"
    host_service.write_bytes(replace_once(text, anchor,
        b"\t\t\t\tif err := applyDPCMonitoring(ctx, host); err != nil {\n\t\t\t\t\tyield(nil, err)\n\t\t\t\t\treturn\n\t\t\t\t}\n" + anchor))

    labels = source / "server/service/labels.go"
    text = replace_once(labels.read_bytes(), b'\t"github.com/fleetdm/fleet/v4/server/fleet"\n',
        b'\t"github.com/fleetdm/fleet/v4/server/fleet"\n' + IMPORT.encode())
    anchor = b"\thosts, err := svc.ds.ListHostsInLabel(ctx, filter, lid, opt)\n\tif err != nil {\n\t\treturn nil, err\n\t}\n"
    labels.write_bytes(replace_once(text, anchor,
        b"\tctx, err := embedded.WithDPCConnectivity(ctx, svc.clock.Now())\n"
        b"\tif err != nil {\n\t\treturn nil, err\n\t}\n" + anchor +
        b"\tfor _, host := range hosts {\n\t\tif err := applyDPCMonitoring(ctx, host); err != nil {\n\t\t\treturn nil, err\n\t\t}\n\t}\n"))
    install_dpc_connectivity_transport(source)
    install_dpc_connectivity_sql(source)


def install_dpc_connectivity_transport(source):
    transport = source / "server/service/transport.go"
    transport.write_bytes(replace_once(transport.read_bytes(),
        b"case fleet.StatusNew, fleet.StatusOnline, fleet.StatusOffline, fleet.StatusMIA, fleet.StatusMissing, fleet.StatusEnrolled:",
        b"case fleet.StatusNew, fleet.StatusOnline, fleet.StatusOffline, fleet.StatusUnknown, fleet.StatusMIA, fleet.StatusMissing, fleet.StatusEnrolled:"))


def install_dpc_connectivity_sql(source):
    mysql = source / "server/datastore/mysql"
    hosts = mysql / "hosts.go"
    text = hosts.read_bytes()
    if b'\t"encoding/json"\n' not in text:
        text = replace_once(text, b'\t"context"\n', b'\t"context"\n\t"encoding/json"\n')
    anchor = b"func filterHostsByStatus(now time.Time, sql string, opt fleet.HostListOptions, params []interface{}) (string, []interface{}) {\n"
    text = replace_once(text, anchor, b"""// Use a single bound JSON object rather than one placeholder per device.
// The Fleet account never reads the Custom schema. The same snapshot used
// to populate the API response is applied before native pagination or counts.
const customDPCRow = `h.platform = 'android' AND h.platform_like = '` + fleet.CustomDPCPlatformLike + `' AND
    h.node_key IS NULL AND h.orbit_node_key IS NULL AND h.osquery_host_id IS NULL`
const customDPCStatus = `COALESCE(JSON_UNQUOTE(JSON_EXTRACT(?, CONCAT('$."', h.id, ':', LOWER(h.uuid), ':', COALESCE(h.team_id,0), '"'))), 'unknown')`

func customDPCSnapshot(ctx context.Context) (string, bool) {
    m, ok := fleet.DPCConnectivityFromContext(ctx)
    if !ok {
        return "", false
    }
    // The map has string keys and values, so it always encodes.
    b, _ := json.Marshal(m)
    return string(b), true
}

func filterHostsByStatusFromContext(ctx context.Context, now time.Time, q string, opt fleet.HostListOptions, args []any) (string, []any) {
    snapshot, ok := customDPCSnapshot(ctx)
    if opt.StatusFilter == fleet.StatusUnknown {
        if !ok {
            return q + " AND 1=0", args
        }
        return q + " AND (" + customDPCRow + ") AND " + customDPCStatus + " = 'unknown'", append(args, snapshot)
    }
    if !ok || (opt.StatusFilter != fleet.StatusOnline && opt.StatusFilter != fleet.StatusOffline) {
        return filterHostsByStatus(now, q, opt, args)
    }
    native, nativeArgs := filterHostsByStatus(now, "", opt, nil)
    q += " AND (CASE WHEN " + customDPCRow + " THEN " + customDPCStatus + " = ?" +
        " ELSE (" + strings.TrimPrefix(native, "AND ") + ") END)"
    return q, append(append(args, snapshot, string(opt.StatusFilter)), nativeArgs...)
}

""" + anchor)
    text = replace_once(text, b"= filterHostsByStatus(now, sqlStmt, opt, whereParams)",
        b"= filterHostsByStatusFromContext(ctx, now, sqlStmt, opt, whereParams)")
    anchor = b"\tstmt, args, err := sqlx.In(sqlStatement, args...)\n"
    begin = text.index(b"func (ds *Datastore) GenerateHostStatusStatistics(")
    end = text.index(b"\n\t// get the counts per platform", begin)
    part = replace_once(text[begin:end], anchor, b"""    if snapshot, ok := customDPCSnapshot(ctx); ok {
        sqlStatement = strings.Replace(sqlStatement, "COUNT(*) total,",
            "COUNT(*) total, COALESCE(SUM(CASE WHEN " + customDPCRow + " THEN " + customDPCStatus + " = 'unknown' ELSE 0 END), 0) dpc_unknown,", 1)
        sqlStatement = strings.Replace(sqlStatement, "WHEN h.platform IN ('ios','ipados','android')",
            "WHEN " + customDPCRow + " THEN " + customDPCStatus + " = 'offline'\\n WHEN h.platform IN ('ios','ipados','android')", 1)
        // The second mobile branch is the online aggregate.
        index := strings.LastIndex(sqlStatement, "WHEN h.platform IN ('ios','ipados','android')")
        sqlStatement = sqlStatement[:index] + "WHEN " + customDPCRow + " THEN " + customDPCStatus + " = 'online'\\n " + sqlStatement[index:]
        args = append([]any{snapshot, now, now, snapshot, now, now, snapshot}, args[4:]...)
    }
""" + anchor)
    hosts.write_bytes(text[:begin] + part + text[end:])
    labels = mysql / "labels.go"
    labels.write_bytes(replace_once(labels.read_bytes(),
        b"= filterHostsByStatus(ds.clock.Now(), query, opt, whereParams)",
        b"= filterHostsByStatusFromContext(ctx, ds.clock.Now(), query, opt, whereParams)"))


def install_dpc_monitoring_dashboard(source, dashboard):
    shutil.copyfile(dashboard / "DpcMonitoring.tsx", source / "frontend/fleetcustom/DpcMonitoring.tsx")
    core = source / "frontend/layouts/CoreLayout/CoreLayout.tsx"
    text = replace_once(core.read_bytes(), b'import paths from "router/paths";',
        b'import { useHostConnectivityRefresh } from "fleetcustom/DpcMonitoring";\nimport paths from "router/paths";')
    core.write_bytes(replace_once(text, b"  if (!currentUser || !config) {\n",
        b"  useHostConnectivityRefresh(!!currentUser && !!config);\n\n  if (!currentUser || !config) {\n"))
    models = source / "frontend/interfaces/host.ts"
    text = replace_once(models.read_bytes(), b"export interface IHost {\n",
                        b"export interface IHost {\n  assignment_to?: string;\n")
    text = replace_once(text, b'export type HostStatus = "online" | "offline" | "new" | "missing";',
        b'export type HostStatus = "online" | "offline" | "unknown" | "new" | "missing";')
    models.write_bytes(replace_once(text, b"export interface IHostMdmData {\n", b"""export interface IHostMdmData {
  android_provider?: string;
  android_management_mode?: string;
  android_dpc?: {
    last_seen: string | null;
    inventory_at: string | null;
    owner_observed_at: string | null;
    device_owner: boolean | null;
    profile_owner: boolean | null;
    dpc_version?: string;
  };
"""))
    hosts = source / "frontend/pages/hosts/ManageHostsPage"
    config = hosts / "HostsPageConfig.tsx"
    config.write_bytes(replace_once(config.read_bytes(), b'    {\n      disabled: false,\n      label: "Missing hosts",',
        b'''    {
      disabled: false,
      label: "Unknown hosts",
      value: "unknown",
      helpText: "Custom DPC hosts without usable connectivity evidence.",
    },
    {
      disabled: false,
      label: "Missing hosts",'''))
    helpers = hosts / "helpers.ts"
    helpers.write_bytes(replace_once(helpers.read_bytes(), b'    filter === "offline" ||',
        b'    filter === "offline" ||\n    filter === "unknown" ||'))
    table = hosts / "HostTableConfig.tsx"
    text = replace_once(table.read_bytes(), b'import PATHS from "router/paths";',
        b'import { androidHostStatus, isDpcHost } from "fleetcustom/DpcMonitoring";\nimport PATHS from "router/paths";')
    text = replace_once(text,
        b"""          title={lastSeenTime(
            cellProps.row.original.status,
            cellProps.row.original.seen_time,
            cellProps.row.original.platform
          )}
""",
        b"""          title={
            isDpcHost(cellProps.row.original)
              ? androidHostStatus(cellProps.row.original).status
              : lastSeenTime(
                  cellProps.row.original.status,
                  cellProps.row.original.seen_time,
                  cellProps.row.original.platform
                )
          }
""")
    text = replace_once(text,
        b"""    accessor: "primary_mac",
    id: "primary_mac",
    Cell: (cellProps: IHostTableStringCellProps) => {
      // TODO(android): is iOS/iPadOS supported?
      if (isAndroid(cellProps.row.original.platform)) {
        return NotSupported;
      }
      return <TextCell value={cellProps.cell.value} />;
    },""",
        b"""    accessor: "primary_mac",
    id: "primary_mac",
    Cell: (cellProps: IHostTableStringCellProps) => {
      // TODO(android): is iOS/iPadOS supported?
      if (isAndroid(cellProps.row.original.platform) && !isDpcHost(cellProps.row.original)) {
        return NotSupported;
      }
      return <TextCell value={cellProps.cell.value} />;
    },""")
    text = replace_once(text,
        b"""    accessor: "primary_ip",
    id: "primary_ip",
    Cell: (cellProps: IHostTableStringCellProps) => {
      if (isMobilePlatform(cellProps.row.original.platform)) {
        return NotSupported;
      }
      return <TextCell value={cellProps.cell.value} />;
    },""",
        b"""    accessor: "primary_ip",
    id: "primary_ip",
    Cell: (cellProps: IHostTableStringCellProps) => {
      if (isMobilePlatform(cellProps.row.original.platform) && !isDpcHost(cellProps.row.original)) {
        return NotSupported;
      }
      return <TextCell value={cellProps.cell.value} />;
    },""")
    text = replace_once(text,
        b"""    accessor: "public_ip",
    id: "public_ip",
    Cell: (cellProps: IHostTableStringCellProps) => {
      if (isMobilePlatform(cellProps.row.original.platform)) {
        return NotSupported;
      }
      return (
        <TextCell value={cellProps.cell.value ?? DEFAULT_EMPTY_CELL_VALUE} />
      );
    },""",
        b"""    accessor: "public_ip",
    id: "public_ip",
    Cell: (cellProps: IHostTableStringCellProps) => {
      if (isMobilePlatform(cellProps.row.original.platform) && !isDpcHost(cellProps.row.original)) {
        return NotSupported;
      }
      return (
        <TextCell value={cellProps.cell.value ?? DEFAULT_EMPTY_CELL_VALUE} />
      );
    },""")
    text = replace_any_once(text, [
        (
            b"""    accessor: "last_restarted_at",
    id: "last_restarted_at",
    Cell: (cellProps: IHostTableStringCellProps) => {
      const { platform, last_restarted_at } = cellProps.row.original;

      if (isMobilePlatform(platform) || platform === "chrome") {
        return NotSupported;
      }""",
            b"""    accessor: "last_restarted_at",
    id: "last_restarted_at",
    Cell: (cellProps: IHostTableStringCellProps) => {
      const { platform, last_restarted_at } = cellProps.row.original;

      if ((isMobilePlatform(platform) && !isDpcHost(cellProps.row.original)) || platform === "chrome") {
        return NotSupported;
      }""",
        ),
        (
            b"""    accessor: "last_restarted_at",
    id: "last_restarted_at",
    Cell: (cellProps: IHostTableStringCellProps) => {
      const { platform, last_restarted_at } = cellProps.row.original;

      if (isMobilePlatform(platform)) {
        return NotSupported;
      }""",
            b"""    accessor: "last_restarted_at",
    id: "last_restarted_at",
    Cell: (cellProps: IHostTableStringCellProps) => {
      const { platform, last_restarted_at } = cellProps.row.original;

      if (isMobilePlatform(platform) && !isDpcHost(cellProps.row.original)) {
        return NotSupported;
      }""",
        ),
    ])
    table.write_bytes(replace_once(text, b"  // Fleet\n", b"""  {
    title: "Assignment-To",
    Header: () => <HeaderCell value="Assignment-To" />,
    accessor: "assignment_to",
    id: "assignment_to",
    disableSortBy: true,
    disableHidden: true,
    Cell: ({ value }) => <TextCell value={value || undefined} />,
  },
  // Fleet
"""))
    vitals = source / "frontend/pages/hosts/details/cards/Vitals/Vitals.tsx"
    vtext = replace_once(vitals.read_bytes(),
        b"  const isAndroidHost = isAndroid(vitalsData.platform);\n  const isChromeHost = isChrome(vitalsData.platform);\n",
        b'  const isAndroidHost = isAndroid(vitalsData.platform);\n  const isDpcAndroidHost = isAndroidHost && mdm?.android_provider === "fleet_dpc";\n  const isChromeHost = isChrome(vitalsData.platform);\n')
    vtext = replace_any_once(vtext, [
        (
            b"  // Last restarted\n  if (!isIosOrIpadosHost && !isAndroidHost && !isChromeHost) {\n",
            b"  // Last restarted\n  if (!isIosOrIpadosHost && (!isAndroidHost || isDpcAndroidHost) && !isChromeHost) {\n",
        ),
        (
            b"  // Last restarted\n  if (!isIosOrIpadosHost && !isAndroidHost) {\n",
            b"  // Last restarted\n  if (!isIosOrIpadosHost && (!isAndroidHost || isDpcAndroidHost)) {\n",
        ),
    ])
    vtext = replace_once(vtext,
        b"  // IP addresses\n  if (!isIosOrIpadosHost && !isAndroidHost) {\n",
        b"  // IP addresses\n  if (!isIosOrIpadosHost && (!isAndroidHost || isDpcAndroidHost)) {\n")
    vitals.write_bytes(vtext)
    details = source / "frontend/pages/hosts/details/HostDetailsPage/HostDetailsPage.tsx"
    text = replace_once(details.read_bytes(), b'import HostSummaryCard from "../cards/HostSummary";',
        b'import { DpcMonitoring } from "fleetcustom/DpcMonitoring";\nimport HostSummaryCard from "../cards/HostSummary";')
    details.write_bytes(replace_once(text, b"                <VitalsCard\n",
        b"                <DpcMonitoring host={host} className={fullWidthCardClass} />\n                <VitalsCard\n"))


def install_dpc_apps_dashboard(source, dashboard):
    shutil.copyfile(dashboard / "DpcApps.tsx", source / "frontend/fleetcustom/DpcApps.tsx")
    shutil.copyfile(dashboard / "_dpc-apps.scss", source / "frontend/fleetcustom/_dpc-apps.scss")
    shutil.copyfile(dashboard / "DpcDeviceControls.tsx", source / "frontend/fleetcustom/DpcDeviceControls.tsx")
    shutil.copyfile(dashboard / "_dpc-device-controls.scss", source / "frontend/fleetcustom/_dpc-device-controls.scss")
    shutil.copyfile(dashboard / "DpcProfiles.tsx", source / "frontend/fleetcustom/DpcProfiles.tsx")
    shutil.copyfile(dashboard / "_dpc-profiles.scss", source / "frontend/fleetcustom/_dpc-profiles.scss")
    shutil.copyfile(dashboard / "DpcRemoteControl.tsx", source / "frontend/fleetcustom/DpcRemoteControl.tsx")
    shutil.copyfile(dashboard / "_dpc-remote-control.scss", source / "frontend/fleetcustom/_dpc-remote-control.scss")
    shutil.copyfile(dashboard / "DpcFiles.tsx", source / "frontend/fleetcustom/DpcFiles.tsx")
    shutil.copyfile(dashboard / "_dpc-files.scss", source / "frontend/fleetcustom/_dpc-files.scss")

    index_scss = source / "frontend/index.scss"
    index_scss.write_bytes(replace_once(
        index_scss.read_bytes(),
        b'@import "pages/**/**/*.scss";\n',
        b'@import "pages/**/**/*.scss";\n@import "fleetcustom/_dpc-apps.scss";\n@import "fleetcustom/_dpc-device-controls.scss";\n@import "fleetcustom/_dpc-profiles.scss";\n@import "fleetcustom/_dpc-remote-control.scss";\n@import "fleetcustom/_dpc-files.scss";\n',
    ))

    paths = source / "frontend/router/paths.ts"
    text = replace_once(
        paths.read_bytes(),
        b'  SOFTWARE_VULNERABILITIES: `${URL_PREFIX}/software/vulnerabilities`,\n',
        b'  SOFTWARE_VULNERABILITIES: `${URL_PREFIX}/software/vulnerabilities`,\n'
        b'  SOFTWARE_DPC_APPS: `${URL_PREFIX}/software/dpc-apps`,\n',
    )
    text = replace_once(
        text,
        b'  HOST_CONTROLS: (id: number): string => {\n'
        b'    return `${URL_PREFIX}/hosts/${id}/controls`;\n'
        b'  },\n',
        b'  HOST_CONTROLS: (id: number): string => {\n'
        b'    return `${URL_PREFIX}/hosts/${id}/controls`;\n'
        b'  },\n'
        b'  HOST_REMOTE: (id: number): string => {\n'
        b'    return `${URL_PREFIX}/hosts/${id}/remote`;\n'
        b'  },\n'
        b'  HOST_FILES: (id: number): string => {\n'
        b'    return `${URL_PREFIX}/hosts/${id}/files`;\n'
        b'  },\n',
    )
    text = replace_once(
        text,
        b'  CONTROLS_CUSTOM_SETTINGS: `${URL_PREFIX}/controls/os-settings/configuration-profiles`,\n',
        b'  CONTROLS_CUSTOM_SETTINGS: `${URL_PREFIX}/controls/os-settings/configuration-profiles`,\n'
        b'  CONTROLS_ANDROID_DPC_PROFILES: `${URL_PREFIX}/controls/os-settings/android-dpc-profiles`,\n',
    )
    paths.write_bytes(replace_once(
        text,
        b'  SOFTWARE_ADD_PACKAGE: `${URL_PREFIX}/software/add/package`,\n',
        b'  SOFTWARE_ADD_PACKAGE: `${URL_PREFIX}/software/add/package`,\n'
        b'  SOFTWARE_ADD_ANDROID_DPC: `${URL_PREFIX}/software/add/android-dpc`,\n',
    ))

    os_settings_nav = source / "frontend/pages/ManageControlsPage/OSSettings/OSSettingsNavItems.tsx"
    text = replace_once(
        os_settings_nav.read_bytes(),
        b'import PATHS from "router/paths";\n',
        b'import { DpcProfilesCard } from "fleetcustom/DpcProfiles";\n'
        b'import PATHS from "router/paths";\n',
    )
    os_settings_nav.write_bytes(replace_once(
        text,
        b'    {\n'
        b'      title: "Configuration profiles",\n'
        b'      urlSection: "configuration-profiles",\n'
        b'      path: PATHS.CONTROLS_CUSTOM_SETTINGS,\n'
        b'      Card: ConfigurationProfiles,\n'
        b'    },\n',
        b'    {\n'
        b'      title: "Configuration profiles",\n'
        b'      urlSection: "configuration-profiles",\n'
        b'      path: PATHS.CONTROLS_CUSTOM_SETTINGS,\n'
        b'      Card: ConfigurationProfiles,\n'
        b'    },\n'
        b'    {\n'
        b'      title: "Android DPC profiles",\n'
        b'      urlSection: "android-dpc-profiles",\n'
        b'      path: PATHS.CONTROLS_ANDROID_DPC_PROFILES,\n'
        b'      Card: DpcProfilesCard,\n'
        b'      exclude: isTechnician,\n'
        b'    },\n',
    ))

    profile_agg = source / "frontend/pages/ManageControlsPage/OSSettings/ProfileStatusAggregate/ProfileStatusAggregate.tsx"
    text = replace_once(
        profile_agg.read_bytes(),
        b'interface ProfileStatusAggregateProps {\n'
        b'  isLoading: boolean;\n'
        b'  isError: boolean;\n'
        b'  teamId: number;\n'
        b'  aggregateProfileStatusData?: ProfileStatusSummaryResponse;\n'
        b'}\n',
        b'interface ProfileStatusAggregateProps {\n'
        b'  isLoading: boolean;\n'
        b'  isError: boolean;\n'
        b'  teamId: number;\n'
        b'  aggregateProfileStatusData?: ProfileStatusSummaryResponse;\n'
        b'  onSelectStatus?: (status: "verified" | "verifying" | "pending" | "failed") => void;\n'
        b'}\n',
    )
    text = replace_once(
        text,
        b'  aggregateProfileStatusData,\n'
        b'}: ProfileStatusAggregateProps) => {\n',
        b'  aggregateProfileStatusData,\n'
        b'  onSelectStatus,\n'
        b'}: ProfileStatusAggregateProps) => {\n',
    )
    profile_agg.write_bytes(replace_once(
        text,
        b'    return (\n'
        b'      <Card className={baseClass} path={path}>\n'
        b'        <ProfileStatusCount\n'
        b'          key={value}\n'
        b'          statusIcon={iconName}\n'
        b'          title={text}\n'
        b'          hostCount={count}\n'
        b'          tooltipText={tooltipText}\n'
        b'        />\n'
        b'      </Card>\n'
        b'    );\n',
        b'    if (onSelectStatus) {\n'
        b'      return (\n'
        b'        <div\n'
        b'          key={value}\n'
        b'          role="button"\n'
        b'          tabIndex={0}\n'
        b'          style={{ cursor: "pointer", flex: "1 1 0%", minWidth: 0, display: "flex" }}\n'
        b'          onClick={() => onSelectStatus(value)}\n'
        b'          onKeyDown={(e) => {\n'
        b'            if (e.key === "Enter" || e.key === " ") {\n'
        b'              e.preventDefault();\n'
        b'              onSelectStatus(value);\n'
        b'            }\n'
        b'          }}\n'
        b'        >\n'
        b'          <Card className={baseClass}>\n'
        b'            <ProfileStatusCount\n'
        b'              statusIcon={iconName}\n'
        b'              title={text}\n'
        b'              hostCount={count}\n'
        b'              tooltipText={tooltipText}\n'
        b'            />\n'
        b'          </Card>\n'
        b'        </div>\n'
        b'      );\n'
        b'    }\n'
        b'    return (\n'
        b'      <Card className={baseClass} path={path}>\n'
        b'        <ProfileStatusCount\n'
        b'          key={value}\n'
        b'          statusIcon={iconName}\n'
        b'          title={text}\n'
        b'          hostCount={count}\n'
        b'          tooltipText={tooltipText}\n'
        b'        />\n'
        b'      </Card>\n'
        b'    );\n',
    ))

    controls_page = source / "frontend/pages/ManageControlsPage/ManageControlsPage.tsx"
    text = replace_once(
        controls_page.read_bytes(),
        b'  const permittedControlsSubNav = useMemo(() => {\n'
        b'    let renderedSubNav = controlsSubNav;\n'
        b'    if (isTeamTechnician || isGlobalTechnician) {\n'
        b'      renderedSubNav = controlsSubNav.filter((navItem) => {\n'
        b'        return navItem.name === "OS settings" || navItem.name === "Scripts";\n'
        b'      });\n'
        b'    } else if (!isGlobalAdmin && !isTeamAdmin) {\n'
        b'      renderedSubNav = controlsSubNav.filter((navItem) => {\n'
        b'        return navItem.name !== "OS updates";\n'
        b'      });\n'
        b'    }\n'
        b'    return renderedSubNav;\n'
        b'  }, [isGlobalAdmin, isTeamAdmin, isTeamTechnician, isGlobalTechnician]);',
        b'  const permittedControlsSubNav = useMemo(() => {\n'
        b'    let renderedSubNav = controlsSubNav;\n'
        b'    if (isPremiumTier === false) {\n'
        b'      return controlsSubNav.filter((navItem) => navItem.name === "OS settings");\n'
        b'    }\n'
        b'    if (isTeamTechnician || isGlobalTechnician) {\n'
        b'      renderedSubNav = controlsSubNav.filter((navItem) => {\n'
        b'        return navItem.name === "OS settings" || navItem.name === "Scripts";\n'
        b'      });\n'
        b'    } else if (!isGlobalAdmin && !isTeamAdmin) {\n'
        b'      renderedSubNav = controlsSubNav.filter((navItem) => {\n'
        b'        return navItem.name !== "OS updates";\n'
        b'      });\n'
        b'    }\n'
        b'    return renderedSubNav;\n'
        b'  }, [isGlobalAdmin, isTeamAdmin, isTeamTechnician, isGlobalTechnician, isPremiumTier]);',
    )
    controls_page.write_bytes(text)

    os_settings_page = source / "frontend/pages/ManageControlsPage/OSSettings/OSSettings.tsx"
    text = replace_once(
        os_settings_page.read_bytes(),
        b'import React, { useContext, useMemo } from "react";\n',
        b'import React, { useContext, useMemo, useState } from "react";\n',
    )
    text = replace_once(
        text,
        b'import mdmAPI from "services/entities/mdm";\n',
        b'import { DpcProfileStatusHostsModal, useDpcProfilesSummary } from "fleetcustom/DpcProfiles";\n'
        b'import mdmAPI from "services/entities/mdm";\n',
    )
    text = replace_once(
        text,
        b'  const { isTeamTechnician, isGlobalTechnician } = useContext(AppContext);\n',
        b'  const { isTeamTechnician, isGlobalTechnician, isPremiumTier } = useContext(AppContext);\n'
        b'  const isAndroidDpcSection = section === "android-dpc-profiles" || (isPremiumTier === false && !section);\n'
        b'  const [selectedDpcStatus, setSelectedDpcStatus] = useState<"verified" | "verifying" | "pending" | "failed" | null>(null);\n'
        b'  const {\n'
        b'    data: dpcSummaryData,\n'
        b'    refetch: refetchDpcSummary,\n'
        b'    isError: isErrorDpcSummary,\n'
        b'    isLoading: isLoadingDpcSummary,\n'
        b'  } = useDpcProfilesSummary(teamIdForApi, isAndroidDpcSection);\n',
    )
    text = replace_once(
        text,
        b'      enabled: teamIdForApi !== undefined,\n',
        b'      enabled: teamIdForApi !== undefined && !isAndroidDpcSection,\n',
    )
    text = replace_once(
        text,
        b'  const filteredNavItems = useMemo(() => {\n'
        b'    return getOSSettingsNavItems(isTechnician);\n'
        b'  }, [isTechnician]);',
        b'  const filteredNavItems = useMemo(() => {\n'
        b'    const items = getOSSettingsNavItems(isTechnician);\n'
        b'    if (isPremiumTier === false) {\n'
        b'      return items.filter((item) => item.urlSection === "android-dpc-profiles");\n'
        b'    }\n'
        b'    return items;\n'
        b'  }, [isTechnician, isPremiumTier]);',
    )
    text = replace_once(
        text,
        b'      <ProfileStatusAggregate\n'
        b'        isLoading={isLoadingAggregateProfileStatus}\n'
        b'        isError={isErrorAggregateProfileStatus}\n'
        b'        teamId={teamIdForApi}\n'
        b'        aggregateProfileStatusData={aggregateProfileStatusData}\n'
        b'      />\n',
        b'      <ProfileStatusAggregate\n'
        b'        isLoading={isAndroidDpcSection ? isLoadingDpcSummary : isLoadingAggregateProfileStatus}\n'
        b'        isError={isAndroidDpcSection ? isErrorDpcSummary : isErrorAggregateProfileStatus}\n'
        b'        teamId={teamIdForApi}\n'
        b'        aggregateProfileStatusData={isAndroidDpcSection ? dpcSummaryData : aggregateProfileStatusData}\n'
        b'        onSelectStatus={isAndroidDpcSection ? (st) => setSelectedDpcStatus(st) : undefined}\n'
        b'      />\n'
        b'      {isAndroidDpcSection && (\n'
        b'        <DpcProfileStatusHostsModal\n'
        b'          status={selectedDpcStatus}\n'
        b'          teamId={teamIdForApi}\n'
        b'          onExit={() => setSelectedDpcStatus(null)}\n'
        b'        />\n'
        b'      )}\n',
    )
    os_settings_page.write_bytes(replace_once(
        text,
        b'            onMutation={refetchAggregateProfileStatus}\n',
        b'            onMutation={isAndroidDpcSection ? () => { void refetchDpcSummary(); } : refetchAggregateProfileStatus}\n',
    ))

    router = source / "frontend/router/index.tsx"
    text = replace_once(
        router.read_bytes(),
        b'import PATHS from "router/paths";\n',
        b'import { SoftwareAndroidDpcApk, SoftwareDpcAppsPage } from "fleetcustom/DpcApps";\n'
        b'import PATHS from "router/paths";\n',
    )
    text = replace_once(
        text,
        b'                <Route path="package" component={LazySoftwareCustomPackage} />\n',
        b'                <Route path="package" component={LazySoftwareCustomPackage} />\n'
        b'                <Route path="android-dpc" component={SoftwareAndroidDpcApk} />\n',
    )
    text = replace_once(
        text,
        b'              <Route path="policies" component={LazyHostDetailsPage} />\n',
        b'              <Route path="policies" component={LazyHostDetailsPage} />\n'
        b'              <Route path="remote" component={LazyHostDetailsPage} />\n'
        b'              <Route path="files" component={LazyHostDetailsPage} />\n',
    )
    router.write_bytes(replace_once(
        text,
        b'              <Route path="library" component={LazySoftwareLibrary} />\n',
        b'              <Route path="dpc-apps" component={SoftwareDpcAppsPage} />\n'
        b'              <Route path="library" component={LazySoftwareLibrary} />\n',
    ))

    add_page = source / "frontend/pages/SoftwarePage/SoftwareAddPage/SoftwareAddPage.tsx"
    text = replace_once(
        add_page.read_bytes(),
        b'  {\n    name: "Custom package",\n    pathname: PATHS.SOFTWARE_ADD_PACKAGE,\n  },\n];',
        b'  {\n    name: "Custom package",\n    pathname: PATHS.SOFTWARE_ADD_PACKAGE,\n  },\n'
        b'  {\n    name: "Android DPC APK",\n    pathname: PATHS.SOFTWARE_ADD_ANDROID_DPC,\n  },\n];',
    )
    text = replace_once(
        text,
        b'const getTabIndex = (path: string): number => {\n  return addSoftwareSubNav.findIndex((navItem) => {',
        b'const getTabIndex = (\n  path: string,\n  navItems: IAddSoftwareSubNavItem[] = addSoftwareSubNav\n): number => {\n  return navItems.findIndex((navItem) => {',
    )
    text = replace_once(
        text,
        b'  const { availableTeams } = useContext(AppContext);',
        b'  const { availableTeams, isPremiumTier } = useContext(AppContext);\n'
        b'  const visibleAddSoftwareSubNav =\n'
        b'    isPremiumTier === false\n'
        b'      ? addSoftwareSubNav.filter(\n'
        b'          (navItem) => navItem.pathname === PATHS.SOFTWARE_ADD_ANDROID_DPC\n'
        b'        )\n'
        b'      : addSoftwareSubNav;',
    )
    text = replace_once(
        text,
        b'      const navPath = getPathWithQueryParams(addSoftwareSubNav[i].pathname, {\n'
        b'        fleet_id: location.query.fleet_id,\n'
        b'      });\n'
        b'      router.replace(navPath);\n'
        b'    },\n'
        b'    [location.query.fleet_id, router, setSidePanelOpen]',
        b'      const navPath = getPathWithQueryParams(visibleAddSoftwareSubNav[i].pathname, {\n'
        b'        fleet_id: location.query.fleet_id,\n'
        b'      });\n'
        b'      router.replace(navPath);\n'
        b'    },\n'
        b'    [location.query.fleet_id, router, setSidePanelOpen, visibleAddSoftwareSubNav]',
    )
    text = replace_once(
        text,
        b'  const onOsqueryTableSelect = (tableName: string) => {',
        b'  if (\n'
        b'    isPremiumTier === false &&\n'
        b'    !location.pathname.startsWith(PATHS.SOFTWARE_ADD_ANDROID_DPC)\n'
        b'  ) {\n'
        b'    router.replace(\n'
        b'      getPathWithQueryParams(PATHS.SOFTWARE_ADD_ANDROID_DPC, {\n'
        b'        fleet_id: location.query.fleet_id || APP_CONTEXT_NO_TEAM_ID,\n'
        b'      })\n'
        b'    );\n'
        b'    return null;\n'
        b'  }\n\n'
        b'  const onOsqueryTableSelect = (tableName: string) => {',
    )
    text = replace_once(
        text,
        b'  const backUrl = getPathWithQueryParams(PATHS.SOFTWARE_LIBRARY, {\n    fleet_id: location.query.fleet_id,\n  });',
        b'  const backUrl = location.pathname.startsWith(PATHS.SOFTWARE_ADD_ANDROID_DPC)\n'
        b'    ? PATHS.SOFTWARE_DPC_APPS\n'
        b'    : getPathWithQueryParams(PATHS.SOFTWARE_LIBRARY, {\n'
        b'        fleet_id: location.query.fleet_id,\n'
        b'      });',
    )
    text = replace_once(
        text,
        b'          <PageDescription content="Add software to your library. You can add it to self service later." />',
        b'          <PageDescription\n'
        b'            content={\n'
        b'              location.pathname.startsWith(PATHS.SOFTWARE_ADD_ANDROID_DPC)\n'
        b'                ? "Upload and assign Android DPC APK packages to managed Android devices."\n'
        b'                : "Add software to your library. You can add it to self service later."\n'
        b'            }\n'
        b'          />',
    )
    text = replace_once(
        text,
        b'              selectedIndex={getTabIndex(location?.pathname || "")}\n'
        b'              onSelect={navigateToNav}\n'
        b'            >\n'
        b'              <TabList>\n'
        b'                {addSoftwareSubNav.map((navItem) => {',
        b'              selectedIndex={Math.max(\n'
        b'                0,\n'
        b'                getTabIndex(location?.pathname || "", visibleAddSoftwareSubNav)\n'
        b'              )}\n'
        b'              onSelect={navigateToNav}\n'
        b'            >\n'
        b'              <TabList>\n'
        b'                {visibleAddSoftwareSubNav.map((navItem) => {',
    )
    add_page.write_bytes(text)

    software = source / "frontend/pages/SoftwarePage/SoftwarePage.tsx"
    text = replace_once(
        software.read_bytes(),
        b'  {\n    name: "Vulnerabilities",\n    pathname: PATHS.SOFTWARE_VULNERABILITIES,\n  },\n];',
        b'  {\n    name: "Vulnerabilities",\n    pathname: PATHS.SOFTWARE_VULNERABILITIES,\n  },\n'
        b'  {\n    name: "Android DPC Apps",\n    pathname: PATHS.SOFTWARE_DPC_APPS,\n  },\n];',
    )
    text = replace_once(
        text,
        b'  const onAddSoftware = useCallback(() => {\n    if (currentTeamId === APP_CONTEXT_ALL_TEAMS_ID) {\n      setShowAddSoftwareModal(true);\n    } else {\n      router.push(\n        getPathWithQueryParams(PATHS.SOFTWARE_ADD_FLEET_MAINTAINED, {\n          fleet_id: currentTeamId,\n        })\n      );\n    }\n  }, [currentTeamId, router]);',
        b'  const isOnDpcAppsTab = location.pathname.startsWith(PATHS.SOFTWARE_DPC_APPS);\n'
        b'  const onAddSoftware = useCallback(() => {\n    if (isOnDpcAppsTab || isPremiumTier === false) {\n      router.push(\n        getPathWithQueryParams(PATHS.SOFTWARE_ADD_ANDROID_DPC, {\n          fleet_id: currentTeamId === APP_CONTEXT_ALL_TEAMS_ID ? 0 : currentTeamId,\n        })\n      );\n      return;\n    }\n    if (currentTeamId === APP_CONTEXT_ALL_TEAMS_ID) {\n      setShowAddSoftwareModal(true);\n    } else {\n      router.push(\n        getPathWithQueryParams(PATHS.SOFTWARE_ADD_FLEET_MAINTAINED, {\n          fleet_id: currentTeamId,\n        })\n      );\n    }\n  }, [currentTeamId, isOnDpcAppsTab, isPremiumTier, router]);',
    )
    software.write_bytes(replace_once(
        text,
        b'            disableTooltip={!isAllTeamsSelected}\n            position="top"\n            showArrow\n          >\n            <Button onClick={onAddSoftware} disabled={isAllTeamsSelected}>\n              <span>Add software</span>',
        b'            disableTooltip={isPremiumTier === false ? true : (!isAllTeamsSelected || isOnDpcAppsTab)}\n            position="top"\n            showArrow\n          >\n            <Button onClick={onAddSoftware} disabled={isPremiumTier === false ? false : (isAllTeamsSelected && !isOnDpcAppsTab)}>\n              <span>{isPremiumTier === false ? "Add Android DPC APK" : "Add software"}</span>',
    ))

    details = source / "frontend/pages/hosts/details/HostDetailsPage/HostDetailsPage.tsx"
    text = replace_once(
        details.read_bytes(),
        b'import HostSummaryCard from "../cards/HostSummary";',
        b'import { DpcHostApps } from "fleetcustom/DpcApps";\n'
        b'import { DpcDeviceApps, DpcHostControls } from "fleetcustom/DpcDeviceControls";\n'
        b'import { DpcFiles } from "fleetcustom/DpcFiles";\n'
        b'import { isDpcHost } from "fleetcustom/DpcMonitoring";\n'
        b'import { DpcHostProfileStatus } from "fleetcustom/DpcProfiles";\n'
        b'import { DpcRemoteControl } from "fleetcustom/DpcRemoteControl";\n'
        b'import HostSummaryCard from "../cards/HostSummary";',
    )
    text = replace_once(
        text,
        b'      </div>\n    );\n  };\n\n  const renderContent = (mainContentConfig: IMainContentConfig) => {',
        b'        <DpcHostApps host={host} canManageApps={isAdminOrMaintainer} />\n'
        b'        <DpcDeviceApps host={host} canManageApps={isAdminOrMaintainer} />\n'
        b'      </div>\n    );\n  };\n\n  const renderContent = (mainContentConfig: IMainContentConfig) => {',
    )
    text = replace_once(
        text,
        b'    ...(showPoliciesTab\n'
        b'      ? [\n'
        b'          {\n'
        b'            name: "Policies",\n'
        b'            title: "policies",\n'
        b'            pathname: PATHS.HOST_POLICIES(hostIdFromURL),\n'
        b'            count: failingPoliciesCount,\n'
        b'          },\n'
        b'        ]\n'
        b'      : []),\n'
        b'  ];\n',
        b'    ...(showPoliciesTab\n'
        b'      ? [\n'
        b'          {\n'
        b'            name: "Policies",\n'
        b'            title: "policies",\n'
        b'            pathname: PATHS.HOST_POLICIES(hostIdFromURL),\n'
        b'            count: failingPoliciesCount,\n'
        b'          },\n'
        b'        ]\n'
        b'      : []),\n'
        b'    ...(isDpcHost(host)\n'
        b'      ? [\n'
        b'          {\n'
        b'            name: "Remote",\n'
        b'            title: "remote",\n'
        b'            pathname: PATHS.HOST_REMOTE(hostIdFromURL),\n'
        b'          },\n'
        b'          {\n'
        b'            name: "Files",\n'
        b'            title: "files",\n'
        b'            pathname: PATHS.HOST_FILES(hostIdFromURL),\n'
        b'          },\n'
        b'        ]\n'
        b'      : []),\n'
        b'  ];\n',
    )
    text = replace_once(
        text,
        b'              {showControlsTab && (\n'
        b'                <TabPanel>\n'
        b'                  <ControlsCard\n',
        b'              {showControlsTab && (\n'
        b'                <TabPanel>\n'
        b'                  {isDpcHost(host) ? (\n'
        b'                    <DpcHostProfileStatus host={host} />\n'
        b'                  ) : (\n'
        b'                  <ControlsCard\n',
    )
    text = replace_once(
        text,
        b'                    router={router}\n'
        b'                  />\n'
        b'                </TabPanel>\n'
        b'              )}\n',
        b'                    router={router}\n'
        b'                  />\n'
        b'                  )}\n'
        b'                </TabPanel>\n'
        b'              )}\n',
    )
    text = replace_once(
        text,
        b'                </TabPanel>\n'
        b'              )}\n'
        b'            </Tabs>\n'
        b'          </TabNav>\n',
        b'                </TabPanel>\n'
        b'              )}\n'
        b'              {isDpcHost(host) && (\n'
        b'                <TabPanel>\n'
        b'                  <DpcRemoteControl\n'
        b'                    host={host}\n'
        b'                    canManage={isAdminOrMaintainer}\n'
        b'                  />\n'
        b'                </TabPanel>\n'
        b'              )}\n'
        b'              {isDpcHost(host) && (\n'
        b'                <TabPanel>\n'
        b'                  <DpcFiles\n'
        b'                    host={host}\n'
        b'                    canManage={isAdminOrMaintainer}\n'
        b'                  />\n'
        b'                </TabPanel>\n'
        b'              )}\n'
        b'            </Tabs>\n'
        b'          </TabNav>\n',
    )
    details.write_bytes(replace_once(
        text,
        b'                <VitalsCard\n',
        b'                <DpcHostControls\n'
        b'                  host={host}\n'
        b'                  canManage={isAdminOrMaintainer}\n'
        b'                  className={fullWidthCardClass}\n'
        b'                />\n'
        b'                <DpcHostProfileStatus\n'
        b'                  host={host}\n'
        b'                  className={fullWidthCardClass}\n'
        b'                />\n'
        b'                <VitalsCard\n',
    ))


DPC_REVOCATION_STARTUP = ("\t\tif dpcErr := embedded.CheckDPCRevocationStartup(ctx, dpcDB); dpcErr != nil {\n"
                          "\t\t\tinitFatal(dpcErr, \"protected DPC revocation startup\")\n\t\t}\n")


def build(source, apk, binary, go_bin, cache, dashboard, fleet_version=DEFAULT_VERSION, fleet_commit=PIN):
    serve = source / "cmd/fleet/serve.go"
    original = serve.read_bytes()
    if b'"database/sql"' not in original:
        original = original.replace(b'\t"database/sql/driver"\n',
                                    b'\t"database/sql"\n\t"database/sql/driver"\n', 1)
    original = original.replace(b'\t"github.com/fleetdm/fleet/v4/server/service"\n',
                                b'\t"github.com/fleetdm/fleet/v4/server/service"\n' + IMPORT.encode(), 1)
    hook = ("\t\tvar dpcDB *sql.DB\n\t\tdpcDB, dpcErr := embedded.CustomDatabase()\n"
            "\t\tif dpcErr != nil {\n\t\t\tinitFatal(dpcErr, \"custom enrollment database\")\n\t\t}\n"
            + DPC_REVOCATION_STARTUP + "\t\tdpcAPK, dpcErr := os.ReadFile(os.Getenv(\"FLEET_DPC_APK\"))\n"
            "\t\tif dpcErr != nil {\n\t\t\tinitFatal(dpcErr, \"DPC APK\")\n\t\t}\n")
    dpc_routes_call = (
        "embedded.DPCRoutes(ctx, logger, ds, redisWrapperDS, svc, config, "
        "redis_key_value.New(redisPool), clock.C, dpcDB, dpcAPK)"
    )
    if original.count(MAKE.encode()) == 1:
        replacement = (
            "\t\tapiHandler, err = service.MakeHandler(svc, config, httpLogger, limiterStore, "
            "redisPool, carveStore,\n"
            "\t\t\t[]endpointer.HandlerRoutesFunc{android_service.GetRoutes(svc, eeAndroidSvc), "
            "activityRoutes, notificationsRoutes, acmeRoutes, chartRoutes, "
            + dpc_routes_call + "}, extra...)"
        )
        mounted = original.replace(MAKE.encode(), (hook + replacement).encode(), 1)
    elif original.count(MAKE_V5.encode()) == 1:
        replacement = (
            "\t\tapiHandler, err = service.MakeHandler(svc, config, httpLogger, limiterStore, "
            "redisPool, carveStore,\n"
            "\t\t\tappend(service.FeatureRoutes(android_service.GetRoutes(svc, eeAndroidSvc), "
            "activityRoutes, notificationsRoutes, acmeRoutes, chartRoutes), "
            + dpc_routes_call + "), extra...)"
        )
        mounted = original.replace(MAKE_V5.encode(), (hook + replacement).encode(), 1)
    else:
        raise ValueError("unexpected MakeHandler anchor")
    wake_mount = b'\trootMux.Handle("/api/latest/fleet/scim/details", apiHandler)\n'
    serve.write_bytes(replace_once(mounted, wake_mount, wake_mount +
        b"\tembedded.MountDPCWake(rootMux, apiHandler, config.Server.URLPrefix)\n"))
    install_android_pubsub(source)
    install_dpc_team_transfer(source)
    install_dpc_monitoring(source)

    frontend = source / "server/service/frontend.go"
    content = replace_once(
        frontend.read_bytes(), b'\t"github.com/fleetdm/fleet/v4/server/fleet"\n',
        b'\t"github.com/fleetdm/fleet/v4/server/fleet"\n' + IMPORT.encode(),
    )
    anchor = b"\tssnID, ssnDurationSecs, idpURL, err := svc.InitiateMDMSSO"
    frontend.write_bytes(replace_once(content, anchor, b"\trequestURL += embedded.DPCEnrollmentReturnQuery(r)\n" + anchor))

    # Keep Fleet's UUID-based native Android matching away from DPC rows.
    # The marker is set only by the DPC host adapter and carries no credentials.
    mysql = source / "server/datastore/mysql"
    for path, anchor in (
        (mysql / "android.go", b"platform IN ('android', '') ORDER BY (node_key = ?)"),
        (mysql / "hosts.go", b"WHERE uuid = ? AND (platform = 'android') ORDER BY id LIMIT 1"),
    ):
        prefix, order = anchor.split(b" ORDER BY", 1)
        path.write_bytes(replace_once(
            path.read_bytes(), anchor, prefix + b" AND platform_like <> 'fleet-dpc' ORDER BY" + order,
        ))

    sys.path.insert(0, str(ROOT / "scripts"))
    import compose
    compose.install_enrollment_ui(source, (ROOT / "custom/dashboard/enrollment.js").read_bytes())
    install_dashboard(source)
    install_dpc_monitoring_dashboard(source, ROOT / "custom/dashboard")
    install_dpc_apps_dashboard(source, ROOT / "custom/dashboard")
    if sha(source / "yarn.lock") != sha(dashboard / "yarn.lock") or not (dashboard / "node_modules").is_dir():
        raise ValueError("cached Dashboard dependencies must match the pinned yarn.lock")

    go_ver_out = subprocess.check_output([str(go_bin), "env", "GOVERSION"], text=True).strip() or "go1.27.3"
    version = "github.com/fleetdm/fleet/v4/server/version"
    clean_ver = fleet_version.lstrip("fleet-").lstrip("v")
    flags = ("-s -w -X " + version + ".appName=fleet -X " + version + ".version=" + clean_ver + " -X "
             + version + ".revision=" + fleet_commit + " -X " + version + ".goVersion=" + go_ver_out)
    go_tags = "fleetembedded,fleetv5,full,fts5,netgo" if (source / "server/platform/endpointer/router.go").is_file() else "fleetembedded,full,fts5,netgo"
    # Build inside the verified offline toolchain image (provides gcc for CGO).
    command = ("set -e; export CGO_ENABLED=1 GOTOOLCHAIN=local GOPROXY=off GOWORK=off NODE_ENV=production; "
               "yarn --offline generate:osquery-sql-parser; "
               "yarn --offline run webpack; "
               "node_modules/.bin/esbuild frontend/fleetcustom/enrollment-qr.js --bundle --format=esm "
               "--minify --outfile=assets/fleet-dpc-enrollment-qr.js; "
               "/opt/go/bin/go run -mod=readonly github.com/kevinburke/go-bindata/go-bindata "
               "-pkg=bindata -tags full -o=server/bindata/generated.go "
               "frontend/templates/ assets/... server/mail/templates; "
               "/opt/go/bin/go build -mod=readonly -trimpath -tags " + go_tags + " "
               "-ldflags '" + flags + "' -o /out/fleet ./cmd/fleet")
    node_cache = binary.parent / "node-cache"
    node_cache.mkdir()
    # Docker cannot create the /src/node_modules/.cache mountpoint inside a
    # read-only bind-mount when yarn install did not already leave .cache behind.
    (dashboard / "node_modules" / ".cache").mkdir(exist_ok=True)
    subprocess.run(["docker", "--context", "default", "run", "--rm", "--pull=never", "--network=none",
                     "--user", f"{os.getuid()}:{os.getgid()}",
                     "-v", f"{source}:/src:rw", "-v", f"{go_bin.parent.parent}:/opt/go:ro",
                     "-v", f"{dashboard / 'node_modules'}:/src/node_modules:ro",
                     "-v", f"{node_cache}:/src/node_modules/.cache:rw",
                    "-v", f"{cache}:/home/lab:rw",
                    "-v", f"{binary.parent}:/out:rw", "-e", "HOME=/home/lab",
                    "-e", "PATH=/opt/go/bin:/usr/local/bin:/usr/bin:/bin",
                    "-w", "/src", "node@sha256:49f7adaf9f1574bc45c20ea317139b39a59d7e758d0e93745e112fd85cb42623",
                    "bash", "-ec", command], check=True)
    return {"fleet_source": fleet_commit, "fleet_version": clean_ver, "fleet_serve_sha256": sha(serve),
            "fleet_frontend_sha256": sha(frontend),
            "dashboard_sha256": dashboard_digest(source), "binary_sha256": sha(binary), "apk_sha256": sha(apk)}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path, help="new private Linux directory")
    parser.add_argument("--apk", type=Path, required=True)
    parser.add_argument("--fleet-source", type=Path, default=ROOT / "upstream/fleet")
    parser.add_argument("--fleet-version", default=DEFAULT_VERSION, help="Official Fleet version string (e.g. 4.96.1)")
    parser.add_argument("--fleet-commit", default=PIN, help="Exact official Fleet Git commit SHA to archive")
    parser.add_argument("--dashboard", type=Path, required=True, help="Gate 3 export with frozen Dashboard dependencies")
    parser.add_argument("--go", type=Path, default=Path.home() / "foundation-lab/go/bin/go")
    parser.add_argument("--cache", type=Path, default=Path.home() / "foundation-lab/cache")
    args = parser.parse_args()
    if not args.directory.is_absolute() or any((p / ".git").exists() for p in args.directory.resolve().parents):
        parser.error("use an absolute directory outside the checkout")
    args.directory.mkdir(mode=0o700, exist_ok=True)
    source = args.directory / "source"
    source.mkdir()
    archive = args.directory / "fleet-source.tar"
    subprocess.run(["git", "-C", args.fleet_source, "archive", "-o", archive, args.fleet_commit], check=True)
    subprocess.run(["tar", "xf", archive, "-C", source], check=True)
    archive.unlink()
    dst = source / TARGET
    shutil.copytree(ROOT / "custom/backend", dst, ignore=shutil.ignore_patterns("go.mod"))
    receipt = build(
        source, args.apk, args.directory / "fleet", args.go, args.cache,
        args.dashboard.resolve(), fleet_version=args.fleet_version, fleet_commit=args.fleet_commit,
    )
    (args.directory / "build.json").write_text(json.dumps(receipt, indent=2) + "\n")
    print(json.dumps(receipt, indent=2))


if __name__ == "__main__":
    main()
