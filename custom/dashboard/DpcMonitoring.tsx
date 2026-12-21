import React, { useEffect } from "react";
import { useQueryClient } from "react-query";

import Card from "components/Card";
import CardHeader from "components/CardHeader";
import DataSet from "components/DataSet";
import { HumanTimeDiffWithDateTip } from "components/HumanTimeDiffWithDateTip";
import StatusIndicator from "components/StatusIndicator";
import TooltipTruncatedText from "components/TooltipTruncatedText";
import { IHost } from "interfaces/host";

export const isDpcHost = (host: IHost) =>
  host.platform === "android" && host.mdm?.android_provider === "fleet_dpc";

export const androidHostStatus = (host: IHost) => {
  const report = host.mdm?.android_dpc;
  if (host.status === "unknown") {
    return { status: "Unknown", management: "Unknown" };
  }
  if (host.status !== "online") {
    return { status: "Offline", management: "Unknown" };
  }
  const mode = host.mdm?.android_management_mode;
  const owner =
    mode === "device_owner"
      ? report?.device_owner
      : mode === "profile_owner"
      ? report?.profile_owner
      : undefined;
  return {
    status: "Online",
    management:
      typeof owner === "boolean"
        ? owner
          ? "Management intact"
          : "Owner Role Lost"
        : "Unknown",
  };
};

// Refresh the existing dashboard queries as a group, not once per table row
// or status widget. Only the server interprets heartbeat freshness.
export const useHostConnectivityRefresh = (enabled: boolean) => {
  const queryClient = useQueryClient();
  useEffect(() => {
    if (!enabled) return undefined;
    const timer = window.setInterval(() => {
      if (document.visibilityState !== "visible") return;
      queryClient.refetchQueries({
        active: true,
        predicate: ({ queryKey, state }) => {
          if (!Array.isArray(queryKey)) return false;
          const [key] = queryKey;
          if (key === "host") {
            const data = state.data as { host?: IHost } | undefined;
            return !!data?.host && isDpcHost(data.host);
          }
          return (
            key === "host summary" ||
            key?.scope === "hosts" ||
            key?.scope === "hosts_count"
          );
        },
      });
    }, 15000);
    return () => window.clearInterval(timer);
  }, [enabled, queryClient]);
};

const showDate = (text?: string | null) =>
  text && Number.isFinite(Date.parse(text))
    ? <HumanTimeDiffWithDateTip timeString={text} />
    : "Unknown";

const statusIndicator = (value: string) => {
  if (value === "Online" || value === "Management intact") {
    return "success";
  }
  if (value === "Owner Role Lost") {
    return "error";
  }
  return "indeterminate";
};

export const DpcMonitoring = ({
  host,
  className,
}: {
  host: IHost;
  className: string;
}) => {
  if (!isDpcHost(host)) {
    return null;
  }
  const report = host.mdm.android_dpc;
  const { status, management } = androidHostStatus(host);
  const mode =
    host.mdm.android_management_mode === "device_owner"
      ? "Device Owner"
      : host.mdm.android_management_mode === "profile_owner"
      ? "Profile Owner"
      : "Unknown";
  return (
    <Card className={`vitals-card ${className}`} paddingSize="xlarge">
      <div className="vitals-card__header">
        <CardHeader header="Android Agent" />
      </div>
      <div className="vitals-card__info-grid">
        <DataSet
          title="Status"
          value={<StatusIndicator value={status} indicator={statusIndicator(status)} />}
        />
        <DataSet
          title="Management"
          value={
            <StatusIndicator
              value={management}
              indicator={statusIndicator(management)}
            />
          }
        />
        <DataSet
          title="Expected management"
          value={<TooltipTruncatedText value={mode} />}
          textOnly
        />
        <DataSet title="Last seen" value={showDate(report?.last_seen)} textOnly />
        <DataSet
          title="Inventory updated"
          value={showDate(report?.inventory_at)}
          textOnly
        />
        <DataSet
          title="Last owner observation"
          value={showDate(report?.owner_observed_at)}
          textOnly
        />
        <DataSet
          title="Version"
          value={<TooltipTruncatedText value={report?.dpc_version || "Unknown"} />}
          textOnly
        />
        <DataSet
          title="Assignment-To"
          value={<TooltipTruncatedText value={host.assignment_to || "Not assigned"} />}
          textOnly
        />
      </div>
    </Card>
  );
};
