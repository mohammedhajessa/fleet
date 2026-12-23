import React, {
  useCallback,
  useEffect,
  useMemo,
  useRef,
  useState,
} from "react";
import { useQuery } from "react-query";

import Button from "components/buttons/Button";
import Card from "components/Card";
import CardHeader from "components/CardHeader";
import DropdownWrapper from "components/forms/fields/DropdownWrapper";
import InputField from "components/forms/fields/InputField";
import { HumanTimeDiffWithDateTip } from "components/HumanTimeDiffWithDateTip";
import InfoBanner from "components/InfoBanner";
import Spinner from "components/Spinner";
import StatusIndicator from "components/StatusIndicator";
import { notify } from "components/ToastNotification";
import { isDpcHost } from "fleetcustom/DpcMonitoring";
import { IDropdownOption } from "interfaces/dropdownOption";
import { IHost } from "interfaces/host";
import sendRequest from "services";

export interface IDpcRemoteSession {
  session_uuid: string;
  host_id: number;
  actor_user_id: number;
  quality: "low" | "balanced" | "high";
  status: "requested" | "connecting" | "live" | "ended" | "failed";
  expires_at: string;
  started_at?: string;
  ended_at?: string;
  end_reason?: string;
  last_error?: string;
  created_at: string;
  updated_at: string;
}

export interface IDpcRemoteAuditEvent {
  id: number;
  session_uuid: string;
  host_id: number;
  actor_user_id: number;
  event_type: string;
  detail?: string;
  created_at: string;
}

interface IHostRemoteSessionsResponse {
  active_session: IDpcRemoteSession | null;
  sessions: IDpcRemoteSession[];
  audit: IDpcRemoteAuditEvent[];
}

interface IStartRemoteSessionResponse {
  session: IDpcRemoteSession;
  viewer_token: string;
  viewer_path: string;
  control_path: string;
}

interface IDeviceMetrics {
  capture_frames: number;
  capture_dropped: number;
  max_frame_ms: number;
  sum_frame_ms: number;
  input_events: number;
  max_input_ms: number;
  sum_input_ms: number;
}

type IndicatorTone = "success" | "warning" | "error" | "indeterminate";

const PROTOCOL_VERSION = 0x01;
const HEADER_SIZE = 16;
const CODEC_WEBP = 0x01;
const CODEC_JPEG = 0x02;
const FLAG_PLACEHOLDER = 0x01;

const DRAG_SLOP_PX = 8;
const LONG_PRESS_MS = 550;

const QUALITY_OPTIONS: IDropdownOption[] = [
  { label: "Low (640px — bandwidth saver)", value: "low" },
  { label: "Balanced (1080px — recommended)", value: "balanced" },
  { label: "High (1440px — crisp detail)", value: "high" },
];

const parseErrorMessage = (err: unknown, fallback: string): string => {
  if (!err || typeof err !== "object") return fallback;
  const e = err as {
    data?: { error?: string; message?: string };
    message?: string;
  };
  return e.data?.error || e.data?.message || e.message || fallback;
};

const sessionStatusMeta = (
  status: string
): { label: string; tone: IndicatorTone } => {
  switch (status) {
    case "live":
      return { label: "Live", tone: "success" };
    case "connecting":
    case "requested":
      return { label: "Connecting", tone: "warning" };
    case "failed":
      return { label: "Failed", tone: "error" };
    case "ended":
      return { label: "Ended", tone: "indeterminate" };
    default:
      return { label: status || "Idle", tone: "indeterminate" };
  }
};

const formatAuditEvent = (eventType: string): string => {
  switch (eventType) {
    case "session_started":
      return "Session started";
    case "device_connected":
      return "Device connected";
    case "viewer_connected":
      return "Viewer attached";
    case "control_connected":
      return "Control attached";
    case "session_stopped":
      return "Session ended";
    case "session_expired":
      return "Session expired";
    case "session_failed":
      return "Session failed";
    default:
      return eventType;
  }
};

const buildWsUrl = (path: string, token: string): string => {
  const proto = window.location.protocol === "https:" ? "wss:" : "ws:";
  const normalizedPath = path.startsWith("/") ? path : `/${path}`;
  return `${proto}//${window.location.host}${normalizedPath}?token=${encodeURIComponent(
    token
  )}`;
};

export interface IDpcRemoteControlProps {
  host?: IHost | null;
  canManage: boolean;
  className?: string;
}

export const DpcRemoteControl = ({
  host,
  canManage,
  className,
}: IDpcRemoteControlProps): JSX.Element | null => {
  const isDpc = isDpcHost(host);
  const hostId = host?.id;

  const [quality, setQuality] = useState<"low" | "balanced" | "high">(
    "balanced"
  );
  const [busyAction, setBusyAction] = useState<"start" | "stop" | null>(null);
  const [activeSessionUUID, setActiveSessionUUID] = useState<string | null>(
    null
  );
  const [liveState, setLiveState] = useState<
    "idle" | "connecting" | "live" | "protected" | "ended" | "failed"
  >("idle");
  const [streamError, setStreamError] = useState<string | null>(null);
  const [resolution, setResolution] = useState<{
    width: number;
    height: number;
  } | null>(null);
  const [fps, setFps] = useState<number>(0);
  const [rttMs, setRttMs] = useState<number | null>(null);
  const [deviceMetrics, setDeviceMetrics] = useState<IDeviceMetrics | null>(
    null
  );
  const [textDraft, setTextDraft] = useState<string>("");

  const canvasRef = useRef<HTMLCanvasElement | null>(null);
  const viewerWsRef = useRef<WebSocket | null>(null);
  const controlWsRef = useRef<WebSocket | null>(null);
  const pingTimerRef = useRef<number | null>(null);
  const seqRef = useRef<number>(0);
  const lastFrameIdRef = useRef<number>(0);
  const frameTimestampsRef = useRef<number[]>([]);
  const renderingRef = useRef<boolean>(false);
  const pendingFrameRef = useRef<{
    codec: number;
    bytes: Uint8Array;
    frameId: number;
    width: number;
    height: number;
  } | null>(null);

  const dragRef = useRef<{
    pointerId: number;
    startClientX: number;
    startClientY: number;
    startNormX: number;
    startNormY: number;
    downAt: number;
    dragging: boolean;
    lastMoveSentAt: number;
  } | null>(null);

  const {
    data,
    isLoading,
    refetch,
  } = useQuery<IHostRemoteSessionsResponse>(
    ["dpc-remote-sessions", hostId],
    () =>
      sendRequest(
        "GET",
        `/v1/fleet/android_dpc/hosts/${hostId}/remote/sessions`
      ),
    {
      enabled: Boolean(isDpc && hostId),
      refetchInterval:
        liveState === "connecting" || liveState === "live" ? 5000 : 15000,
      refetchOnWindowFocus: false,
    }
  );

  const closeSockets = useCallback(() => {
    if (pingTimerRef.current !== null) {
      window.clearInterval(pingTimerRef.current);
      pingTimerRef.current = null;
    }
    if (viewerWsRef.current) {
      try {
        viewerWsRef.current.onclose = null;
        viewerWsRef.current.onerror = null;
        viewerWsRef.current.close(1000, "viewer disconnect");
      } catch {
        // Ignore close errors.
      }
      viewerWsRef.current = null;
    }
    if (controlWsRef.current) {
      try {
        controlWsRef.current.onclose = null;
        controlWsRef.current.onerror = null;
        controlWsRef.current.close(1000, "control disconnect");
      } catch {
        // Ignore close errors.
      }
      controlWsRef.current = null;
    }
    pendingFrameRef.current = null;
    frameTimestampsRef.current = [];
    setFps(0);
    setRttMs(null);
  }, []);

  useEffect(() => {
    return () => {
      closeSockets();
    };
  }, [closeSockets]);

  // Surface immediate device errors (e.g. accessibility service disabled) reported via /results.
  useEffect(() => {
    if (!activeSessionUUID || !data?.sessions) return;
    const match = data.sessions.find(
      (s) => s.session_uuid === activeSessionUUID
    );
    if (!match) return;
    if (match.status === "failed") {
      setLiveState("failed");
      setStreamError(
        match.last_error || "Device failed to start remote session."
      );
      closeSockets();
    } else if (match.status === "ended" && liveState !== "idle") {
      setLiveState("ended");
      closeSockets();
    }
  }, [activeSessionUUID, closeSockets, data?.sessions, liveState]);

  const drawNextFrame = useCallback(async () => {
    if (renderingRef.current) return;
    const next = pendingFrameRef.current;
    if (!next) return;
    pendingFrameRef.current = null;
    renderingRef.current = true;

    try {
      const mime = next.codec === CODEC_JPEG ? "image/jpeg" : "image/webp";
      const blob = new Blob([next.bytes as BlobPart], { type: mime });
      const bitmap = await createImageBitmap(blob);
      try {
        const canvas = canvasRef.current;
        if (canvas) {
          const targetW = next.width || bitmap.width;
          const targetH = next.height || bitmap.height;
          if (canvas.width !== targetW || canvas.height !== targetH) {
            canvas.width = targetW;
            canvas.height = targetH;
          }
          const ctx = canvas.getContext("2d");
          if (ctx) {
            ctx.drawImage(bitmap, 0, 0, canvas.width, canvas.height);
          }
          lastFrameIdRef.current = next.frameId;
          setResolution((prev) =>
            prev && prev.width === targetW && prev.height === targetH
              ? prev
              : { width: targetW, height: targetH }
          );
          setLiveState("live");

          const now = performance.now();
          const recent = frameTimestampsRef.current.filter(
            (t) => now - t <= 2000
          );
          recent.push(now);
          frameTimestampsRef.current = recent;
          setFps(Math.round((recent.length / 2) * 10) / 10);
        }
      } finally {
        bitmap.close();
      }
    } catch {
      // Ignore corrupt frame and wait for next keyframe.
    } finally {
      renderingRef.current = false;
      if (pendingFrameRef.current) {
        void drawNextFrame();
      }
    }
  }, []);

  const handleBinaryFrame = useCallback(
    (buffer: ArrayBuffer) => {
      if (buffer.byteLength < HEADER_SIZE) return;
      const view = new DataView(buffer);
      const version = view.getUint8(0);
      if (version !== PROTOCOL_VERSION) return;
      const codec = view.getUint8(1);
      const flags = view.getUint8(2);
      const frameId = view.getUint32(4, false);
      const width = view.getUint16(8, false);
      const height = view.getUint16(10, false);

      if ((flags & FLAG_PLACEHOLDER) !== 0) {
        lastFrameIdRef.current = frameId;
        setLiveState("protected");
        return;
      }
      if (codec !== CODEC_WEBP && codec !== CODEC_JPEG) return;
      if (buffer.byteLength <= HEADER_SIZE) return;

      pendingFrameRef.current = {
        codec,
        bytes: new Uint8Array(buffer, HEADER_SIZE),
        frameId,
        width,
        height,
      };
      void drawNextFrame();
    },
    [drawNextFrame]
  );

  const sendControlJson = useCallback((obj: Record<string, unknown>) => {
    const ws = controlWsRef.current;
    if (!ws || ws.readyState !== WebSocket.OPEN) return false;
    try {
      ws.send(JSON.stringify(obj));
      return true;
    } catch {
      return false;
    }
  }, []);

  const sendPointerInput = useCallback(
    (payload: Record<string, unknown>) => {
      const seq = ++seqRef.current;
      sendControlJson({
        type: "input",
        seq,
        frame_id: lastFrameIdRef.current,
        payload: {
          kind: "pointer",
          ...payload,
        },
      });
    },
    [sendControlJson]
  );

  const sendNav = useCallback(
    (action: "back" | "home" | "recents") => {
      sendControlJson({ type: "nav", action });
    },
    [sendControlJson]
  );

  const sendText = useCallback(
    (text: string) => {
      if (!text) return;
      const seq = ++seqRef.current;
      sendControlJson({
        type: "input",
        seq,
        frame_id: lastFrameIdRef.current,
        payload: { kind: "text", text },
      });
    },
    [sendControlJson]
  );

  const sendKey = useCallback(
    (key: "backspace" | "enter") => {
      const seq = ++seqRef.current;
      sendControlJson({
        type: "input",
        seq,
        frame_id: lastFrameIdRef.current,
        payload: { kind: "key", key },
      });
    },
    [sendControlJson]
  );

  const attachSockets = useCallback(
    (viewerPath: string, controlPath: string, viewerToken: string) => {
      closeSockets();
      seqRef.current = 0;
      lastFrameIdRef.current = 0;

      const viewerWs = new WebSocket(buildWsUrl(viewerPath, viewerToken));
      viewerWs.binaryType = "arraybuffer";
      viewerWsRef.current = viewerWs;

      viewerWs.onopen = () => {
        try {
          viewerWs.send(JSON.stringify({ type: "stream" }));
        } catch {
          // Ignore send race.
        }
      };

      viewerWs.onmessage = (ev: MessageEvent) => {
        if (ev.data instanceof ArrayBuffer) {
          handleBinaryFrame(ev.data);
          return;
        }
        if (typeof ev.data === "string") {
          try {
            const msg = JSON.parse(ev.data) as Record<string, unknown>;
            if (msg.type === "state" && msg.state === "live") {
              setLiveState((prev) => (prev === "protected" ? prev : "live"));
              setStreamError(null);
            } else if (msg.type === "metrics") {
              setDeviceMetrics({
                capture_frames: Number(msg.capture_frames || 0),
                capture_dropped: Number(msg.capture_dropped || 0),
                max_frame_ms: Number(msg.max_frame_ms || 0),
                sum_frame_ms: Number(msg.sum_frame_ms || 0),
                input_events: Number(msg.input_events || 0),
                max_input_ms: Number(msg.max_input_ms || 0),
                sum_input_ms: Number(msg.sum_input_ms || 0),
              });
            } else if (msg.type === "error") {
              setStreamError(
                String(msg.message || msg.code || "Remote stream error")
              );
              setLiveState("failed");
            }
          } catch {
            // Ignore malformed text frame.
          }
        }
      };

      viewerWs.onclose = () => {
        setLiveState((prev) =>
          prev === "live" || prev === "connecting" || prev === "protected"
            ? "ended"
            : prev
        );
        void refetch();
      };

      const controlWs = new WebSocket(buildWsUrl(controlPath, viewerToken));
      controlWsRef.current = controlWs;

      controlWs.onopen = () => {
        pingTimerRef.current = window.setInterval(() => {
          if (controlWs.readyState === WebSocket.OPEN) {
            try {
              controlWs.send(JSON.stringify({ type: "ping", t: Date.now() }));
            } catch {
              // Ignore ping failure.
            }
          }
        }, 10000);
      };

      controlWs.onmessage = (ev: MessageEvent) => {
        if (typeof ev.data !== "string") return;
        try {
          const msg = JSON.parse(ev.data) as Record<string, unknown>;
          if (msg.type === "pong" && typeof msg.t === "number") {
            const delta = Math.max(0, Date.now() - msg.t);
            setRttMs(delta);
          }
        } catch {
          // Ignore non-JSON frame.
        }
      };
    },
    [closeSockets, handleBinaryFrame, refetch]
  );

  const handleStartSession = async () => {
    if (!hostId || !canManage) return;
    setBusyAction("start");
    setStreamError(null);
    setDeviceMetrics(null);
    setResolution(null);
    try {
      const resp = (await sendRequest(
        "POST",
        `/v1/fleet/android_dpc/hosts/${hostId}/remote/sessions`,
        { quality }
      )) as IStartRemoteSessionResponse;
      setActiveSessionUUID(resp.session.session_uuid);
      setLiveState("connecting");
      attachSockets(resp.viewer_path, resp.control_path, resp.viewer_token);
      notify.success("Remote session requested. Waiting for device stream...");
      void refetch();
    } catch (err) {
      const msg = parseErrorMessage(err, "Could not start remote session.");
      setStreamError(msg);
      setLiveState("failed");
      notify.error(msg);
    } finally {
      setBusyAction(null);
    }
  };

  const handleStopSession = async (sessionToStop?: string) => {
    const targetUUID =
      sessionToStop || activeSessionUUID || data?.active_session?.session_uuid;
    if (!hostId || !targetUUID || !canManage) return;
    setBusyAction("stop");
    try {
      await sendRequest(
        "POST",
        `/v1/fleet/android_dpc/hosts/${hostId}/remote/sessions/${encodeURIComponent(
          targetUUID
        )}/stop`,
        {}
      );
      closeSockets();
      setActiveSessionUUID(null);
      setLiveState("ended");
      notify.success("Remote session ended.");
      void refetch();
    } catch (err) {
      notify.error(parseErrorMessage(err, "Could not stop remote session."));
    } finally {
      setBusyAction(null);
    }
  };

  const normalizedPoint = (
    clientX: number,
    clientY: number
  ): { x: number; y: number } | null => {
    const canvas = canvasRef.current;
    if (!canvas) return null;
    const rect = canvas.getBoundingClientRect();
    if (rect.width <= 0 || rect.height <= 0) return null;
    const x = Math.min(1, Math.max(0, (clientX - rect.left) / rect.width));
    const y = Math.min(1, Math.max(0, (clientY - rect.top) / rect.height));
    return { x, y };
  };

  const onCanvasPointerDown = (e: React.PointerEvent<HTMLCanvasElement>) => {
    if (!canManage || liveState !== "live" || e.button !== 0) return;
    const pt = normalizedPoint(e.clientX, e.clientY);
    if (!pt) return;
    e.currentTarget.setPointerCapture(e.pointerId);
    e.currentTarget.focus();
    dragRef.current = {
      pointerId: e.pointerId,
      startClientX: e.clientX,
      startClientY: e.clientY,
      startNormX: pt.x,
      startNormY: pt.y,
      downAt: Date.now(),
      dragging: false,
      lastMoveSentAt: 0,
    };
  };

  const onCanvasPointerMove = (e: React.PointerEvent<HTMLCanvasElement>) => {
    const st = dragRef.current;
    if (!st || st.pointerId !== e.pointerId) return;
    const pt = normalizedPoint(e.clientX, e.clientY);
    if (!pt) return;

    const dx = e.clientX - st.startClientX;
    const dy = e.clientY - st.startClientY;
    const dist = Math.hypot(dx, dy);

    if (!st.dragging && dist >= DRAG_SLOP_PX) {
      st.dragging = true;
      const holdMs = Math.min(2000, Math.max(0, Date.now() - st.downAt));
      sendPointerInput({
        action: "down",
        x: st.startNormX,
        y: st.startNormY,
        hold_ms: holdMs,
      });
    }
    if (st.dragging) {
      const now = Date.now();
      if (now - st.lastMoveSentAt >= 32) {
        st.lastMoveSentAt = now;
        sendPointerInput({ action: "move", x: pt.x, y: pt.y });
      }
    }
  };

  const onCanvasPointerUp = (e: React.PointerEvent<HTMLCanvasElement>) => {
    const st = dragRef.current;
    if (!st || st.pointerId !== e.pointerId) return;
    dragRef.current = null;
    try {
      e.currentTarget.releasePointerCapture(e.pointerId);
    } catch {
      // Ignore if capture already released.
    }
    const pt = normalizedPoint(e.clientX, e.clientY);
    if (!pt) return;

    if (st.dragging) {
      sendPointerInput({ action: "up", x: pt.x, y: pt.y });
    } else {
      const held = Date.now() - st.downAt;
      sendPointerInput({
        action: held >= LONG_PRESS_MS ? "long_click" : "click",
        x: pt.x,
        y: pt.y,
      });
    }
  };

  const onCanvasWheel = (e: React.WheelEvent<HTMLCanvasElement>) => {
    if (!canManage || liveState !== "live") return;
    e.preventDefault();
    const pt = normalizedPoint(e.clientX, e.clientY);
    if (!pt) return;
    const dy = e.deltaY > 0 ? -1 : 1;
    sendPointerInput({ action: "scroll", x: pt.x, y: pt.y, dy });
  };

  const onCanvasKeyDown = (e: React.KeyboardEvent<HTMLCanvasElement>) => {
    if (!canManage || liveState !== "live") return;
    if (e.metaKey || e.ctrlKey || e.altKey) return;
    if (e.key === "Backspace") {
      e.preventDefault();
      sendKey("backspace");
    } else if (e.key === "Enter") {
      e.preventDefault();
      sendKey("enter");
    } else if (e.key === "Escape") {
      e.preventDefault();
      sendNav("back");
    } else if (e.key.length === 1) {
      e.preventDefault();
      sendText(e.key);
    }
  };

  const activeServerSession = data?.active_session || null;
  const hasActiveSession = Boolean(
    activeSessionUUID &&
      (liveState === "connecting" ||
        liveState === "live" ||
        liveState === "protected")
  );
  const canStopSession = Boolean(hasActiveSession || activeServerSession);

  const avgFrameMs = useMemo(() => {
    if (!deviceMetrics || deviceMetrics.capture_frames <= 0) return null;
    return Math.round(
      deviceMetrics.sum_frame_ms / deviceMetrics.capture_frames
    );
  }, [deviceMetrics]);

  const accessibilityMissing = Boolean(
    streamError &&
      streamError.toLowerCase().includes("accessibility service is not enabled")
  );

  if (!isDpc || !hostId) {
    return null;
  }

  const topStatus = sessionStatusMeta(
    liveState === "protected" ? "live" : liveState
  );

  return (
    <div className={`dpc-remote-control ${className || ""}`.trim()}>
      <Card paddingSize="xlarge" className="dpc-remote-control__card">
        <div className="dpc-remote-control__header">
          <CardHeader
            header="Remote control"
            subheader="Live screen viewing and touch/keyboard control over same-origin TLS WebSockets."
          />
          <div className="dpc-remote-control__status-cluster">
            <StatusIndicator
              value={
                liveState === "protected"
                  ? "Protected screen"
                  : topStatus.label
              }
              customIndicatorType={topStatus.tone}
            />
            {liveState === "live" && (
              <span className="dpc-remote-control__metric-pill">
                {fps.toFixed(1)} fps
              </span>
            )}
            {resolution && liveState === "live" && (
              <span className="dpc-remote-control__metric-pill">
                {resolution.width}×{resolution.height}
              </span>
            )}
            {avgFrameMs !== null && liveState === "live" && (
              <span className="dpc-remote-control__metric-pill">
                {avgFrameMs} ms frame
              </span>
            )}
            {rttMs !== null && liveState === "live" && (
              <span className="dpc-remote-control__metric-pill">
                {rttMs} ms RTT
              </span>
            )}
          </div>
        </div>

        <div className="dpc-remote-control__toolbar">
          <div className="dpc-remote-control__quality-select">
            <DropdownWrapper
              name="dpc-remote-quality"
              options={QUALITY_OPTIONS}
              value={quality}
              isDisabled={!canManage || hasActiveSession || busyAction !== null}
              onChange={(opt) => {
                if (opt) {
                  setQuality(String(opt.value) as "low" | "balanced" | "high");
                }
              }}
            />
          </div>

          {canManage ? (
            <div className="dpc-remote-control__actions">
              {!hasActiveSession ? (
                <Button
                  variant="default"
                  size="small"
                  isLoading={busyAction === "start"}
                  disabled={busyAction !== null}
                  onClick={handleStartSession}
                >
                  Start remote session
                </Button>
              ) : (
                <Button
                  variant="secondary"
                  size="small"
                  onClick={() => sendControlJson({ type: "stream" })}
                >
                  Refresh frame
                </Button>
              )}
              {canStopSession && (
                <Button
                  variant="alert"
                  size="small"
                  isLoading={busyAction === "stop"}
                  disabled={busyAction !== null}
                  onClick={() => handleStopSession()}
                >
                  End session
                </Button>
              )}
            </div>
          ) : (
            <span className="dpc-remote-control__readonly-note">
              Admin or maintainer permission is required to start remote control
              sessions.
            </span>
          )}
        </div>

        {streamError && (
          <div className="dpc-remote-control__banner">
            <InfoBanner color="yellow">
              <strong>Remote session notice:</strong> {streamError}
              {accessibilityMissing && (
                <>
                  {" "}
                  Enable <strong>Fleet DPC</strong> under{" "}
                  <strong>Settings → Accessibility</strong> on the device, then
                  start a new session.
                </>
              )}
            </InfoBanner>
          </div>
        )}

        {!hasActiveSession && activeServerSession && (
          <div className="dpc-remote-control__banner">
            <InfoBanner icon="info-outline" iconColor="ui-fleet-black-50">
              An active remote session ({activeServerSession.status},{" "}
              {activeServerSession.quality}) exists on this host from another
              tab or operator. Starting a new session will replace it, or click{" "}
              <strong>End session</strong> to terminate it.
            </InfoBanner>
          </div>
        )}

        <div className="dpc-remote-control__stage-wrapper">
          <div className="dpc-remote-control__stage">
            <canvas
              ref={canvasRef}
              tabIndex={0}
              className={`dpc-remote-control__canvas ${
                liveState === "live" ? "dpc-remote-control__canvas--live" : ""
              }`}
              onPointerDown={onCanvasPointerDown}
              onPointerMove={onCanvasPointerMove}
              onPointerUp={onCanvasPointerUp}
              onWheel={onCanvasWheel}
              onKeyDown={onCanvasKeyDown}
            />

            {liveState !== "live" && (
              <div className="dpc-remote-control__overlay">
                {liveState === "connecting" && (
                  <>
                    <Spinner />
                    <p className="dpc-remote-control__overlay-title">
                      Connecting to device screen…
                    </p>
                    <p className="dpc-remote-control__overlay-sub">
                      Wake hint sent. Waiting for Android DPC to attach to
                      Remote Gateway.
                    </p>
                  </>
                )}
                {liveState === "protected" && (
                  <>
                    <p className="dpc-remote-control__overlay-title">
                      Screen unavailable (protected window)
                    </p>
                    <p className="dpc-remote-control__overlay-sub">
                      The foreground Android window sets FLAG_SECURE (password,
                      banking, or secure dialog). Streaming resumes
                      automatically once closed.
                    </p>
                  </>
                )}
                {(liveState === "idle" ||
                  liveState === "ended" ||
                  liveState === "failed") && (
                  <>
                    <p className="dpc-remote-control__overlay-title">
                      {liveState === "ended"
                        ? "Remote session ended"
                        : liveState === "failed"
                        ? "Remote session failed"
                        : "No active remote session"}
                    </p>
                    <p className="dpc-remote-control__overlay-sub">
                      Click <strong>Start remote session</strong> to view and
                      control this Android device in real time.
                    </p>
                  </>
                )}
              </div>
            )}
          </div>

          <div className="dpc-remote-control__input-bar">
            <div className="dpc-remote-control__nav-buttons">
              <Button
                variant="secondary"
                size="small"
                disabled={!canManage || liveState !== "live"}
                onClick={() => sendNav("back")}
              >
                Back
              </Button>
              <Button
                variant="secondary"
                size="small"
                disabled={!canManage || liveState !== "live"}
                onClick={() => sendNav("home")}
              >
                Home
              </Button>
              <Button
                variant="secondary"
                size="small"
                disabled={!canManage || liveState !== "live"}
                onClick={() => sendNav("recents")}
              >
                Recents
              </Button>
            </div>

            <form
              className="dpc-remote-control__text-form"
              onSubmit={(e) => {
                e.preventDefault();
                if (textDraft) {
                  sendText(textDraft);
                  setTextDraft("");
                }
              }}
            >
              <InputField
                name="dpc-remote-text-input"
                placeholder="Type text to send to focused Android input…"
                value={textDraft}
                disabled={!canManage || liveState !== "live"}
                onChange={(val: string) => setTextDraft(val)}
              />
              <Button
                type="submit"
                variant="secondary"
                size="small"
                disabled={!canManage || liveState !== "live" || !textDraft}
              >
                Send
              </Button>
              <Button
                variant="secondary"
                size="small"
                disabled={!canManage || liveState !== "live"}
                onClick={() => sendKey("backspace")}
              >
                Backspace
              </Button>
              <Button
                variant="secondary"
                size="small"
                disabled={!canManage || liveState !== "live"}
                onClick={() => sendKey("enter")}
              >
                Enter
              </Button>
            </form>
          </div>
        </div>
      </Card>

      <Card paddingSize="xlarge" className="dpc-remote-control__history-card">
        <div className="dpc-remote-control__header">
          <CardHeader
            header="Remote session audit"
            subheader="Recorded start, connection, and stop events for this host."
          />
          <Button
            variant="secondary"
            size="small"
            onClick={() => refetch()}
            disabled={isLoading}
          >
            Refresh
          </Button>
        </div>

        {isLoading && !data ? (
          <Spinner />
        ) : !data?.sessions?.length ? (
          <p className="dpc-remote-control__empty">
            No remote sessions have been recorded for this host yet.
          </p>
        ) : (
          <div className="dpc-remote-control__tables">
            <table className="dpc-remote-control__table">
              <thead>
                <tr>
                  <th>Status</th>
                  <th>Quality</th>
                  <th>Started</th>
                  <th>Ended</th>
                  <th>Reason / Error</th>
                </tr>
              </thead>
              <tbody>
                {data.sessions.slice(0, 10).map((s) => {
                  const meta = sessionStatusMeta(s.status);
                  return (
                    <tr key={s.session_uuid}>
                      <td>
                        <StatusIndicator
                          value={meta.label}
                          customIndicatorType={meta.tone}
                        />
                      </td>
                      <td className="dpc-remote-control__mono">{s.quality}</td>
                      <td>
                        <HumanTimeDiffWithDateTip
                          timeString={s.started_at || s.created_at}
                        />
                      </td>
                      <td>
                        {s.ended_at ? (
                          <HumanTimeDiffWithDateTip timeString={s.ended_at} />
                        ) : (
                          "—"
                        )}
                      </td>
                      <td className="dpc-remote-control__reason">
                        {s.last_error || s.end_reason || "—"}
                      </td>
                    </tr>
                  );
                })}
              </tbody>
            </table>

            {data.audit && data.audit.length > 0 && (
              <div className="dpc-remote-control__audit-list">
                <h4 className="dpc-remote-control__audit-heading">
                  Recent audit events
                </h4>
                <ul>
                  {data.audit.slice(0, 12).map((ev) => (
                    <li key={ev.id}>
                      <span className="dpc-remote-control__audit-type">
                        {formatAuditEvent(ev.event_type)}
                      </span>
                      {ev.detail && (
                        <span className="dpc-remote-control__audit-detail">
                          {" "}
                          — {ev.detail}
                        </span>
                      )}
                      <span className="dpc-remote-control__audit-time">
                        <HumanTimeDiffWithDateTip timeString={ev.created_at} />
                      </span>
                    </li>
                  ))}
                </ul>
              </div>
            )}
          </div>
        )}
      </Card>
    </div>
  );
};

export default DpcRemoteControl;
