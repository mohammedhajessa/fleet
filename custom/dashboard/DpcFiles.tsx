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
import InfoBanner from "components/InfoBanner";
import Modal from "components/Modal";
import Spinner from "components/Spinner";
import StatusIndicator from "components/StatusIndicator";
import { notify } from "components/ToastNotification";
import { isDpcHost } from "fleetcustom/DpcMonitoring";
import { IHost } from "interfaces/host";
import sendRequest from "services";

interface IDpcFileSession {
  session_uuid: string;
  host_id: number;
  actor_user_id: number;
  status: "requested" | "connecting" | "live" | "ended" | "failed";
  expires_at: string;
  last_error?: string;
  end_reason?: string;
  created_at: string;
}

interface IHostFileSessionsResponse {
  active_session: IDpcFileSession | null;
  sessions: IDpcFileSession[];
}

interface IStartFileSessionResponse {
  session: IDpcFileSession;
  client_token: string;
  client_path: string;
}

interface IFileRoot {
  name: string;
  path: string;
  readable: boolean;
  writable: boolean;
  total_bytes: number;
  free_bytes: number;
}

interface IFileEntry {
  name: string;
  path: string;
  directory: boolean;
  size: number;
  modified: number;
  mime: string;
  readable: boolean;
  writable: boolean;
}

interface IActiveTransfer {
  transferId: string;
  direction: "download" | "upload";
  name: string;
  transferred: number;
  total: number;
}

type IndicatorTone = "success" | "warning" | "error" | "indeterminate";

const CHUNK_SIZE = 256 * 1024;
const MAX_UPLOAD_BYTES = 512 * 1024 * 1024;

const FILTER_OPTIONS: { label: string; value: string }[] = [
  { label: "All types", value: "all" },
  { label: "Images", value: "image" },
  { label: "Videos", value: "video" },
  { label: "Audio", value: "audio" },
  { label: "Documents", value: "document" },
];

const SORT_OPTIONS: { label: string; value: string }[] = [
  { label: "Name (A–Z)", value: "name:asc" },
  { label: "Name (Z–A)", value: "name:desc" },
  { label: "Modified (newest)", value: "date:desc" },
  { label: "Size (largest)", value: "size:desc" },
  { label: "Type", value: "type:asc" },
];

const parseErrorMessage = (err: unknown, fallback: string): string => {
  if (!err || typeof err !== "object") return fallback;
  const e = err as {
    data?: { error?: string; message?: string };
    message?: string;
  };
  return e.data?.error || e.data?.message || e.message || fallback;
};

const formatBytes = (bytes: number): string => {
  if (!bytes || bytes <= 0) return "0 B";
  const units = ["B", "KB", "MB", "GB", "TB"];
  const exp = Math.min(
    units.length - 1,
    Math.floor(Math.log(bytes) / Math.log(1024))
  );
  const val = bytes / 1024 ** exp;
  return `${val >= 10 || exp === 0 ? val.toFixed(0) : val.toFixed(1)} ${
    units[exp]
  }`;
};

const formatModified = (ms: number): string => {
  if (!ms) return "—";
  try {
    return new Date(ms).toLocaleString();
  } catch {
    return "—";
  }
};

const buildWsUrl = (path: string, token: string): string => {
  const proto = window.location.protocol === "https:" ? "wss:" : "ws:";
  const normalizedPath = path.startsWith("/") ? path : `/${path}`;
  return `${proto}//${window.location.host}${normalizedPath}?token=${encodeURIComponent(
    token
  )}`;
};

const encodeBinaryEnvelope = (
  headerObj: Record<string, unknown>,
  payload: Uint8Array
): ArrayBuffer => {
  const encoder = new TextEncoder();
  const headerBytes = encoder.encode(JSON.stringify(headerObj));
  const buf = new ArrayBuffer(4 + headerBytes.length + payload.length);
  const out = new Uint8Array(buf);
  const view = new DataView(buf);
  view.setUint32(0, headerBytes.length, false);
  out.set(headerBytes, 4);
  out.set(payload, 4 + headerBytes.length);
  return buf;
};

const decodeBinaryEnvelope = (
  buffer: ArrayBuffer
): { header: Record<string, unknown>; payload: Uint8Array } | null => {
  if (buffer.byteLength < 4) return null;
  const view = new DataView(buffer);
  const hdrLen = view.getUint32(0, false);
  if (hdrLen <= 0 || hdrLen > 16384 || buffer.byteLength < 4 + hdrLen) {
    return null;
  }
  try {
    const hdrText = new TextDecoder().decode(new Uint8Array(buffer, 4, hdrLen));
    const header = JSON.parse(hdrText) as Record<string, unknown>;
    const payload = new Uint8Array(buffer, 4 + hdrLen);
    return { header, payload };
  } catch {
    return null;
  }
};

const toHex = (buf: ArrayBuffer): string =>
  Array.from(new Uint8Array(buf))
    .map((b) => b.toString(16).padStart(2, "0"))
    .join("");

const sha256Hex = async (data: ArrayBuffer | Uint8Array): Promise<string> => {
  if (!window.crypto?.subtle) return "";
  const bytes = data instanceof Uint8Array ? data : new Uint8Array(data);
  const digest = await window.crypto.subtle.digest(
    "SHA-256",
    bytes as unknown as BufferSource
  );
  return toHex(digest);
};

const joinPath = (dir: string, name: string): string => {
  const cleanDir = dir.replace(/\/+$/, "");
  return `${cleanDir}/${name}`;
};

const parentPath = (path: string): string => {
  const idx = path.lastIndexOf("/");
  return idx > 0 ? path.slice(0, idx) : "/";
};

export interface IDpcFilesProps {
  host?: IHost | null;
  canManage: boolean;
  className?: string;
}

export const DpcFiles = ({
  host,
  canManage,
  className,
}: IDpcFilesProps): JSX.Element | null => {
  const isDpc = Boolean(host && isDpcHost(host));
  const hostId = host?.id;

  const [sessionUUID, setSessionUUID] = useState<string | null>(null);
  const [connState, setConnState] = useState<
    "idle" | "connecting" | "waiting_device" | "connected" | "failed"
  >("idle");
  const [busyConnect, setBusyConnect] = useState<boolean>(false);
  const [bannerError, setBannerError] = useState<string | null>(null);

  const [allFilesAccess, setAllFilesAccess] = useState<boolean | null>(null);
  const [roots, setRoots] = useState<IFileRoot[]>([]);
  const [currentRoot, setCurrentRoot] = useState<string>("");
  const [currentPath, setCurrentPath] = useState<string>("");
  const [freeBytes, setFreeBytes] = useState<number>(0);
  const [totalBytes, setTotalBytes] = useState<number>(0);

  const [entries, setEntries] = useState<IFileEntry[]>([]);
  const [hasMore, setHasMore] = useState<boolean>(false);
  const [nextCursor, setNextCursor] = useState<string | null>(null);
  const [loadingDir, setLoadingDir] = useState<boolean>(false);

  const [searchQuery, setSearchQuery] = useState<string>("");
  const [filterType, setFilterType] = useState<string>("all");
  const [sortSpec, setSortSpec] = useState<string>("name:asc");
  const [selectedPaths, setSelectedPaths] = useState<Record<string, boolean>>(
    {}
  );

  const [transfer, setTransfer] = useState<IActiveTransfer | null>(null);

  // Modals
  const [showMkdirModal, setShowMkdirModal] = useState<boolean>(false);
  const [mkdirName, setMkdirName] = useState<string>("");

  const [renameTarget, setRenameTarget] = useState<IFileEntry | null>(null);
  const [renameDraft, setRenameDraft] = useState<string>("");

  const [destModal, setDestModal] = useState<{
    mode: "move" | "copy";
    paths: string[];
  } | null>(null);
  const [destPathDraft, setDestPathDraft] = useState<string>("");

  const [deleteTargets, setDeleteTargets] = useState<string[] | null>(null);

  const [previewModal, setPreviewModal] = useState<{
    name: string;
    dataUrl: string;
  } | null>(null);

  const [mutating, setMutating] = useState<boolean>(false);

  const wsRef = useRef<WebSocket | null>(null);
  const fileInputRef = useRef<HTMLInputElement | null>(null);
  const reqSeqRef = useRef<number>(0);
  const pendingRef = useRef<
    Map<
      string,
      {
        resolve: (msg: Record<string, unknown>) => void;
        reject: (err: Error) => void;
        timer: number;
      }
    >
  >(new Map());

  const downloadRef = useRef<{
    transferId: string;
    name: string;
    size: number;
    received: number;
    chunks: Uint8Array[];
    cancelled: boolean;
  } | null>(null);

  const uploadCancelRef = useRef<{ transferId: string; cancelled: boolean } | null>(
    null
  );

  const { data: sessionsData, refetch: refetchSessions } =
    useQuery<IHostFileSessionsResponse>(
      ["dpc-file-sessions", hostId],
      () =>
        sendRequest(
          "GET",
          `/v1/fleet/android_dpc/hosts/${hostId}/files/sessions`
        ),
      {
        enabled: Boolean(isDpc && hostId),
        refetchInterval:
          connState === "connecting" || connState === "waiting_device"
            ? 3000
            : 20000,
        refetchOnWindowFocus: false,
      }
    );

  const clearPending = useCallback((reason: string) => {
    pendingRef.current.forEach((p) => {
      window.clearTimeout(p.timer);
      p.reject(new Error(reason));
    });
    pendingRef.current.clear();
  }, []);

  const closeSocket = useCallback(() => {
    clearPending("file session closed");
    if (wsRef.current) {
      try {
        wsRef.current.onclose = null;
        wsRef.current.onerror = null;
        wsRef.current.close(1000, "client closed");
      } catch {
        // Ignore close error.
      }
      wsRef.current = null;
    }
    downloadRef.current = null;
    if (uploadCancelRef.current) {
      uploadCancelRef.current.cancelled = true;
      uploadCancelRef.current = null;
    }
    setTransfer(null);
  }, [clearPending]);

  useEffect(() => {
    return () => {
      closeSocket();
    };
  }, [closeSocket]);

  // Surface immediate start_file_session failures (e.g., older DPC APK < v158).
  useEffect(() => {
    if (!sessionUUID || !sessionsData?.sessions) return;
    const match = sessionsData.sessions.find(
      (s) => s.session_uuid === sessionUUID
    );
    if (!match) return;
    if (match.status === "failed") {
      setConnState("failed");
      setBannerError(
        match.last_error || "Device could not start file management session."
      );
      closeSocket();
    } else if (match.status === "ended" && connState !== "idle") {
      setConnState("idle");
      closeSocket();
    }
  }, [closeSocket, connState, sessionUUID, sessionsData?.sessions]);

  const sendRequestWS = useCallback(
    (
      payload: Record<string, unknown>,
      timeoutMs = 20000
    ): Promise<Record<string, unknown>> => {
      return new Promise((resolve, reject) => {
        const ws = wsRef.current;
        if (!ws || ws.readyState !== WebSocket.OPEN) {
          reject(new Error("File channel is not connected."));
          return;
        }
        const requestId = `req-${Date.now()}-${++reqSeqRef.current}`;
        const timer = window.setTimeout(() => {
          pendingRef.current.delete(requestId);
          reject(new Error("Request timed out waiting for device response."));
        }, timeoutMs);
        pendingRef.current.set(requestId, { resolve, reject, timer });
        try {
          ws.send(JSON.stringify({ ...payload, request_id: requestId }));
        } catch (err) {
          window.clearTimeout(timer);
          pendingRef.current.delete(requestId);
          reject(err instanceof Error ? err : new Error("Failed to send request."));
        }
      });
    },
    []
  );

  const loadDirectory = useCallback(
    async (
      targetPath: string,
      opts?: {
        append?: boolean;
        cursor?: string | null;
        query?: string;
        filter?: string;
        sort?: string;
      }
    ) => {
      if (!targetPath) return;
      setLoadingDir(true);
      setBannerError(null);
      const q = opts?.query !== undefined ? opts.query : searchQuery;
      const f = opts?.filter !== undefined ? opts.filter : filterType;
      const s = opts?.sort !== undefined ? opts.sort : sortSpec;
      const [sortField, direction] = s.split(":");
      try {
        const res = await sendRequestWS({
          type: "files.list",
          path: targetPath,
          limit: 100,
          sort: sortField || "name",
          direction: direction || "asc",
          query: q,
          filter: f,
          cursor: opts?.cursor || "",
        });
        const nextEntries = Array.isArray(res.entries)
          ? (res.entries as IFileEntry[])
          : [];
        setCurrentPath(String(res.path || targetPath));
        setEntries((prev) =>
          opts?.append ? [...prev, ...nextEntries] : nextEntries
        );
        setHasMore(Boolean(res.has_more));
        setNextCursor(
          typeof res.next_cursor === "string" && res.next_cursor
            ? res.next_cursor
            : null
        );
        if (typeof res.free_bytes === "number") setFreeBytes(res.free_bytes);
        if (typeof res.total_bytes === "number") setTotalBytes(res.total_bytes);
        if (!opts?.append) setSelectedPaths({});
      } catch (err) {
        setBannerError(
          parseErrorMessage(err, "Could not list directory contents.")
        );
      } finally {
        setLoadingDir(false);
      }
    },
    [filterType, searchQuery, sendRequestWS, sortSpec]
  );

  const bootstrapExplorer = useCallback(async () => {
    try {
      const [accessRes, rootsRes] = await Promise.all([
        sendRequestWS({ type: "files.access" }),
        sendRequestWS({ type: "files.roots" }),
      ]);
      setAllFilesAccess(Boolean(accessRes.all_files_access));
      const rootList = Array.isArray(rootsRes.roots)
        ? (rootsRes.roots as IFileRoot[])
        : [];
      setRoots(rootList);
      if (rootList.length > 0) {
        const first = rootList[0];
        setCurrentRoot(first.path);
        setCurrentPath(first.path);
        setFreeBytes(first.free_bytes || 0);
        setTotalBytes(first.total_bytes || 0);
        await loadDirectory(first.path, {
          query: "",
          filter: "all",
          sort: "name:asc",
        });
      } else {
        setEntries([]);
        setCurrentPath("");
      }
    } catch (err) {
      setBannerError(
        parseErrorMessage(err, "Could not read device storage roots.")
      );
    }
  }, [loadDirectory, sendRequestWS]);

  const finishDownloadBlob = useCallback(() => {
    const dl = downloadRef.current;
    if (!dl || dl.cancelled) return;
    downloadRef.current = null;
    setTransfer(null);
    const blob = new Blob(dl.chunks as unknown as BlobPart[], {
      type: "application/octet-stream",
    });
    const url = URL.createObjectURL(blob);
    const link = document.createElement("a");
    link.href = url;
    link.download = dl.name;
    document.body.appendChild(link);
    link.click();
    document.body.removeChild(link);
    window.setTimeout(() => URL.revokeObjectURL(url), 5000);
    notify.success(`Downloaded ${dl.name}.`);
  }, []);

  const attachClientSocket = useCallback(
    (clientPath: string, clientToken: string) => {
      closeSocket();
      const ws = new WebSocket(buildWsUrl(clientPath, clientToken));
      ws.binaryType = "arraybuffer";
      wsRef.current = ws;

      ws.onopen = () => {
        setConnState("waiting_device");
      };

      ws.onmessage = (ev: MessageEvent) => {
        if (ev.data instanceof ArrayBuffer) {
          const decoded = decodeBinaryEnvelope(ev.data);
          if (!decoded) return;
          const { header, payload } = decoded;
          if (header.type !== "files.transfer.chunk") return;
          const dl = downloadRef.current;
          if (!dl || dl.cancelled || header.transfer_id !== dl.transferId) {
            return;
          }
          if (payload.byteLength > 0) {
            dl.chunks.push(new Uint8Array(payload));
            dl.received += payload.byteLength;
            setTransfer({
              transferId: dl.transferId,
              direction: "download",
              name: dl.name,
              transferred: dl.received,
              total: dl.size,
            });
          }
          if (header.eof === true) {
            finishDownloadBlob();
          }
          return;
        }

        if (typeof ev.data !== "string") return;
        let msg: Record<string, unknown>;
        try {
          msg = JSON.parse(ev.data) as Record<string, unknown>;
        } catch {
          return;
        }

        if (msg.type === "files.peer" && msg.peer === "device") {
          if (msg.connected === true) {
            setConnState("connected");
            setBannerError(null);
            void bootstrapExplorer();
          } else {
            setConnState("waiting_device");
            clearPending("Device disconnected from file channel.");
          }
          return;
        }

        if (msg.type === "files.download.complete") {
          finishDownloadBlob();
          return;
        }

        const reqId = typeof msg.request_id === "string" ? msg.request_id : "";
        if (reqId && pendingRef.current.has(reqId)) {
          const pending = pendingRef.current.get(reqId)!;
          pendingRef.current.delete(reqId);
          window.clearTimeout(pending.timer);
          if (msg.ok === false || msg.type === "files.error") {
            pending.reject(
              new Error(
                String(
                  msg.error || msg.error_message || "Device file operation failed."
                )
              )
            );
          } else {
            pending.resolve(msg);
          }
        }
      };

      ws.onclose = () => {
        clearPending("File session disconnected.");
        setConnState((prev) => (prev === "failed" ? prev : "idle"));
        setTransfer(null);
        void refetchSessions();
      };
    },
    [
      bootstrapExplorer,
      clearPending,
      closeSocket,
      finishDownloadBlob,
      refetchSessions,
    ]
  );

  const handleConnect = async () => {
    if (!hostId || !canManage) return;
    setBusyConnect(true);
    setBannerError(null);
    try {
      const resp = (await sendRequest(
        "POST",
        `/v1/fleet/android_dpc/hosts/${hostId}/files/sessions`,
        {}
      )) as IStartFileSessionResponse;
      setSessionUUID(resp.session.session_uuid);
      setConnState("connecting");
      attachClientSocket(resp.client_path, resp.client_token);
      void refetchSessions();
    } catch (err) {
      const msg = parseErrorMessage(
        err,
        "Could not start device file session."
      );
      setBannerError(msg);
      setConnState("failed");
      notify.error(msg);
    } finally {
      setBusyConnect(false);
    }
  };

  const handleDisconnect = async () => {
    const targetUUID =
      sessionUUID || sessionsData?.active_session?.session_uuid;
    closeSocket();
    setConnState("idle");
    setSessionUUID(null);
    if (!hostId || !targetUUID || !canManage) return;
    setBusyConnect(true);
    try {
      await sendRequest(
        "POST",
        `/v1/fleet/android_dpc/hosts/${hostId}/files/sessions/${encodeURIComponent(
          targetUUID
        )}/stop`,
        {}
      );
      notify.success("File session disconnected.");
      void refetchSessions();
    } catch (err) {
      notify.error(parseErrorMessage(err, "Could not stop file session."));
    } finally {
      setBusyConnect(false);
    }
  };

  const handleDownload = async (entry: IFileEntry) => {
    if (transfer) {
      notify.error("Wait for the active transfer to finish or cancel it first.");
      return;
    }
    const transferId = `dl-${Date.now()}-${Math.random().toString(16).slice(2, 8)}`;
    downloadRef.current = {
      transferId,
      name: entry.name,
      size: entry.size,
      received: 0,
      chunks: [],
      cancelled: false,
    };
    setTransfer({
      transferId,
      direction: "download",
      name: entry.name,
      transferred: 0,
      total: entry.size,
    });
    try {
      await sendRequestWS({
        type: "files.download.start",
        transfer_id: transferId,
        path: entry.path,
        offset: 0,
      });
    } catch (err) {
      downloadRef.current = null;
      setTransfer(null);
      notify.error(parseErrorMessage(err, `Failed to download ${entry.name}.`));
    }
  };

  const handleUploadFile = async (file: File) => {
    if (!currentPath) return;
    if (transfer) {
      notify.error("Wait for the active transfer to finish or cancel it first.");
      return;
    }
    if (file.size > MAX_UPLOAD_BYTES) {
      notify.error("File exceeds the 512 MiB upload limit.");
      return;
    }
    const ws = wsRef.current;
    if (!ws || ws.readyState !== WebSocket.OPEN) {
      notify.error("File channel is not connected.");
      return;
    }
    const transferId = `ul-${Date.now()}-${Math.random().toString(16).slice(2, 8)}`;
    const destPath = joinPath(currentPath, file.name);
    const cancelState = { transferId, cancelled: false };
    uploadCancelRef.current = cancelState;
    setTransfer({
      transferId,
      direction: "upload",
      name: file.name,
      transferred: 0,
      total: file.size,
    });

    try {
      await sendRequestWS({
        type: "files.upload.start",
        transfer_id: transferId,
        path: destPath,
        size: file.size,
        offset: 0,
      });

      const fullBuf = await file.arrayBuffer();
      const fullSha = await sha256Hex(fullBuf);
      let offset = 0;

      while (offset < file.size) {
        if (cancelState.cancelled || !wsRef.current || wsRef.current.readyState !== WebSocket.OPEN) {
          throw new Error("Upload cancelled.");
        }
        while (wsRef.current.bufferedAmount > 512 * 1024 && !cancelState.cancelled) {
          await new Promise((r) => window.setTimeout(r, 20));
        }
        if (cancelState.cancelled) throw new Error("Upload cancelled.");

        const end = Math.min(file.size, offset + CHUNK_SIZE);
        const slice = new Uint8Array(fullBuf, offset, end - offset);
        const chunkSha = await sha256Hex(slice);
        const envelope = encodeBinaryEnvelope(
          {
            type: "files.transfer.chunk",
            transfer_id: transferId,
            offset,
            sha256: chunkSha,
          },
          slice
        );
        wsRef.current.send(envelope);
        offset = end;
        setTransfer({
          transferId,
          direction: "upload",
          name: file.name,
          transferred: offset,
          total: file.size,
        });
      }

      await sendRequestWS(
        {
          type: "files.upload.finish",
          transfer_id: transferId,
          sha256: fullSha,
        },
        30000
      );
      notify.success(`Uploaded ${file.name}.`);
      await loadDirectory(currentPath);
    } catch (err) {
      if (!cancelState.cancelled) {
        notify.error(parseErrorMessage(err, `Failed to upload ${file.name}.`));
      }
    } finally {
      uploadCancelRef.current = null;
      setTransfer(null);
    }
  };

  const handleCancelTransfer = async () => {
    const active = transfer;
    if (!active) return;
    if (downloadRef.current?.transferId === active.transferId) {
      downloadRef.current.cancelled = true;
      downloadRef.current = null;
    }
    if (uploadCancelRef.current?.transferId === active.transferId) {
      uploadCancelRef.current.cancelled = true;
      uploadCancelRef.current = null;
    }
    setTransfer(null);
    try {
      await sendRequestWS({
        type: "files.transfer.cancel",
        transfer_id: active.transferId,
      });
    } catch {
      // Ignore cancel ack timeout.
    }
  };

  const handlePreviewThumbnail = async (entry: IFileEntry) => {
    try {
      const res = await sendRequestWS({
        type: "files.thumbnail",
        path: entry.path,
      });
      const mime = String(res.mime || "image/jpeg");
      const data = String(res.data || "");
      if (!data) {
        notify.error("Preview is unavailable for this file.");
        return;
      }
      setPreviewModal({
        name: entry.name,
        dataUrl: `data:${mime};base64,${data}`,
      });
    } catch (err) {
      notify.error(parseErrorMessage(err, "Could not load image preview."));
    }
  };

  const handleCreateFolder = async () => {
    const clean = mkdirName.trim();
    if (!clean || !currentPath) return;
    setMutating(true);
    try {
      await sendRequestWS({
        type: "files.mkdir",
        path: currentPath,
        name: clean,
      });
      setShowMkdirModal(false);
      setMkdirName("");
      notify.success(`Created folder "${clean}".`);
      await loadDirectory(currentPath);
    } catch (err) {
      notify.error(parseErrorMessage(err, "Could not create folder."));
    } finally {
      setMutating(false);
    }
  };

  const handleRename = async () => {
    if (!renameTarget) return;
    const clean = renameDraft.trim();
    if (!clean || clean === renameTarget.name) return;
    setMutating(true);
    try {
      await sendRequestWS({
        type: "files.rename",
        path: renameTarget.path,
        destination: joinPath(parentPath(renameTarget.path), clean),
      });
      setRenameTarget(null);
      setRenameDraft("");
      notify.success(`Renamed to "${clean}".`);
      await loadDirectory(currentPath);
    } catch (err) {
      notify.error(parseErrorMessage(err, "Could not rename item."));
    } finally {
      setMutating(false);
    }
  };

  const handleMoveOrCopy = async () => {
    if (!destModal) return;
    const dest = destPathDraft.trim();
    if (!dest) return;
    setMutating(true);
    try {
      const isSingle = destModal.paths.length === 1;
      const targetDest = isSingle
        ? joinPath(dest, destModal.paths[0].split("/").pop() || "item")
        : dest;
      const res = await sendRequestWS({
        type: destModal.mode === "copy" ? "files.copy" : "files.move",
        paths: destModal.paths,
        destination: isSingle ? targetDest : dest,
      });
      const failed = Array.isArray(res.failed) ? res.failed.length : 0;
      const applied = Number(res.applied || 0);
      setDestModal(null);
      setDestPathDraft("");
      if (failed > 0) {
        notify.error(
          `${destModal.mode === "copy" ? "Copied" : "Moved"} ${applied}, failed ${failed}.`
        );
      } else {
        notify.success(
          `${destModal.mode === "copy" ? "Copied" : "Moved"} ${applied} item(s).`
        );
      }
      await loadDirectory(currentPath);
    } catch (err) {
      notify.error(
        parseErrorMessage(
          err,
          `Could not ${destModal.mode} selected item(s).`
        )
      );
    } finally {
      setMutating(false);
    }
  };

  const handleConfirmDelete = async () => {
    if (!deleteTargets || deleteTargets.length === 0) return;
    setMutating(true);
    try {
      const res = await sendRequestWS({
        type: "files.delete",
        paths: deleteTargets,
      });
      const failed = Array.isArray(res.failed) ? res.failed.length : 0;
      const applied = Number(res.applied || 0);
      setDeleteTargets(null);
      if (failed > 0) {
        notify.error(`Deleted ${applied}, failed ${failed}.`);
      } else {
        notify.success(`Deleted ${applied} item(s).`);
      }
      await loadDirectory(currentPath);
    } catch (err) {
      notify.error(parseErrorMessage(err, "Could not delete selected item(s)."));
    } finally {
      setMutating(false);
    }
  };

  const breadcrumbs = useMemo(() => {
    if (!currentPath || !currentRoot) return [];
    const rootObj = roots.find((r) => r.path === currentRoot);
    const items: { label: string; path: string }[] = [
      { label: rootObj?.name || currentRoot, path: currentRoot },
    ];
    if (currentPath.startsWith(`${currentRoot}/`)) {
      const rel = currentPath.slice(currentRoot.length + 1);
      const parts = rel.split("/").filter(Boolean);
      let acc = currentRoot;
      for (const part of parts) {
        acc = `${acc}/${part}`;
        items.push({ label: part, path: acc });
      }
    }
    return items;
  }, [currentPath, currentRoot, roots]);

  const selectedList = useMemo(
    () => Object.keys(selectedPaths).filter((p) => selectedPaths[p]),
    [selectedPaths]
  );

  const rootOptions = useMemo(
    () =>
      roots.map((r) => ({
        label: `${r.name} (${formatBytes(r.free_bytes)} free)`,
        value: r.path,
      })),
    [roots]
  );

  const statusMeta = useMemo((): { label: string; tone: IndicatorTone } => {
    switch (connState) {
      case "connected":
        return { label: "Connected", tone: "success" };
      case "connecting":
      case "waiting_device":
        return { label: "Connecting", tone: "warning" };
      case "failed":
        return { label: "Failed", tone: "error" };
      default:
        return { label: "Disconnected", tone: "indeterminate" };
    }
  }, [connState]);

  const transferPct = useMemo(() => {
    if (!transfer || transfer.total <= 0) return 0;
    return Math.min(100, Math.round((transfer.transferred / transfer.total) * 100));
  }, [transfer]);

  if (!isDpc || !hostId) {
    return null;
  }

  const isConnected = connState === "connected";
  const hasOpenSession =
    connState === "connecting" ||
    connState === "waiting_device" ||
    connState === "connected";

  return (
    <div className={`dpc-files ${className || ""}`.trim()}>
      <Card paddingSize="xlarge">
        <div className="dpc-files__header">
          <CardHeader
            header="Device files"
            subheader="Browse storage, transfer files, and manage folders over an on-demand encrypted session."
          />
          <div className="dpc-files__header-actions">
            <StatusIndicator
              value={statusMeta.label}
              indicator={statusMeta.tone}
            />
            {canManage ? (
              hasOpenSession ? (
                <Button
                  variant="alert"
                  size="small"
                  isLoading={busyConnect}
                  disabled={busyConnect}
                  onClick={handleDisconnect}
                >
                  Disconnect
                </Button>
              ) : (
                <Button
                  variant="default"
                  size="small"
                  isLoading={busyConnect}
                  disabled={busyConnect}
                  onClick={handleConnect}
                >
                  Connect to files
                </Button>
              )
            ) : (
              <span className="dpc-files__hint">
                Admin or maintainer role required.
              </span>
            )}
          </div>
        </div>

        {bannerError && (
          <div className="dpc-files__banner">
            <InfoBanner color="yellow">
              <strong>File management notice:</strong> {bannerError}
              {bannerError.toLowerCase().includes("unsupported command") && (
                <>
                  {" "}
                  Upgrade this device to <strong>Fleet DPC v158</strong> or
                  newer for on-demand scoped file sessions.
                </>
              )}
            </InfoBanner>
          </div>
        )}

        {isConnected && allFilesAccess === false && (
          <div className="dpc-files__banner">
            <InfoBanner color="yellow">
              <strong>All files access is not granted on this device.</strong>{" "}
              Shared storage folders may appear empty until{" "}
              <strong>Settings → Apps → Special app access → All files access → Fleet</strong>{" "}
              is enabled on the tablet.
            </InfoBanner>
          </div>
        )}

        {!isConnected ? (
          <div className="dpc-files__empty-stage">
            {connState === "connecting" || connState === "waiting_device" ? (
              <>
                <Spinner />
                <p className="dpc-files__empty-title">
                  Connecting to device file channel…
                </p>
                <p className="dpc-files__empty-sub">
                  Wake signal sent. Waiting for Android DPC to attach over TLS.
                </p>
              </>
            ) : (
              <>
                <p className="dpc-files__empty-title">
                  No active file session
                </p>
                <p className="dpc-files__empty-sub">
                  Sessions open on demand and close automatically when idle so
                  managed devices keep zero idle file sockets.
                </p>
                {canManage && (
                  <div className="dpc-files__empty-cta">
                    <Button
                      variant="default"
                      size="small"
                      isLoading={busyConnect}
                      disabled={busyConnect}
                      onClick={handleConnect}
                    >
                      Connect to files
                    </Button>
                  </div>
                )}
              </>
            )}
          </div>
        ) : (
          <div className="dpc-files__workspace">
            <div className="dpc-files__top-strip">
              <div className="dpc-files__root-picker">
                {rootOptions.length > 0 && (
                  <DropdownWrapper
                    name="dpc-file-root"
                    options={rootOptions}
                    value={currentRoot}
                    onChange={(opt) => {
                      if (opt) {
                        const nextRoot = String(opt.value);
                        setCurrentRoot(nextRoot);
                        void loadDirectory(nextRoot);
                      }
                    }}
                  />
                )}
              </div>

              <div className="dpc-files__storage-meta">
                {totalBytes > 0 && (
                  <span>
                    {formatBytes(freeBytes)} free of {formatBytes(totalBytes)}
                  </span>
                )}
              </div>

              <div className="dpc-files__top-buttons">
                <input
                  ref={fileInputRef}
                  type="file"
                  style={{ display: "none" }}
                  onChange={(e) => {
                    const f = e.target.files?.[0];
                    e.target.value = "";
                    if (f) {
                      void handleUploadFile(f);
                    }
                  }}
                />
                <Button
                  variant="default"
                  size="small"
                  disabled={Boolean(transfer) || !currentPath}
                  onClick={() => fileInputRef.current?.click()}
                >
                  Upload file
                </Button>
                <Button
                  variant="secondary"
                  size="small"
                  disabled={!currentPath}
                  onClick={() => {
                    setMkdirName("");
                    setShowMkdirModal(true);
                  }}
                >
                  New folder
                </Button>
                <Button
                  variant="secondary"
                  size="small"
                  disabled={loadingDir || !currentPath}
                  onClick={() => void loadDirectory(currentPath)}
                >
                  Refresh
                </Button>
              </div>
            </div>

            {transfer && (
              <div className="dpc-files__transfer-bar">
                <div className="dpc-files__transfer-meta">
                  <strong>
                    {transfer.direction === "upload"
                      ? "Uploading"
                      : "Downloading"}
                    :
                  </strong>{" "}
                  <span>{transfer.name}</span>
                  <span className="dpc-files__mono">
                    {formatBytes(transfer.transferred)} /{" "}
                    {formatBytes(transfer.total)} ({transferPct}%)
                  </span>
                </div>
                <div className="dpc-files__progress-track">
                  <div
                    className="dpc-files__progress-fill"
                    style={{ width: `${transferPct}%` }}
                  />
                </div>
                <Button
                  variant="secondary"
                  size="small"
                  onClick={() => void handleCancelTransfer()}
                >
                  Cancel
                </Button>
              </div>
            )}

            <div className="dpc-files__toolbar">
              <nav className="dpc-files__breadcrumbs" aria-label="Folder path">
                {breadcrumbs.map((crumb, idx) => (
                  <React.Fragment key={crumb.path}>
                    {idx > 0 && (
                      <span className="dpc-files__crumb-sep">/</span>
                    )}
                    <button
                      type="button"
                      className={`dpc-files__crumb ${
                        idx === breadcrumbs.length - 1
                          ? "dpc-files__crumb--current"
                          : ""
                      }`}
                      onClick={() => void loadDirectory(crumb.path)}
                    >
                      {crumb.label}
                    </button>
                  </React.Fragment>
                ))}
              </nav>

              <form
                className="dpc-files__filters"
                onSubmit={(e) => {
                  e.preventDefault();
                  void loadDirectory(currentPath, { query: searchQuery });
                }}
              >
                <div className="dpc-files__search">
                  <InputField
                    name="dpc-files-search"
                    placeholder="Filter by name…"
                    value={searchQuery}
                    onChange={(val: string) => setSearchQuery(val)}
                  />
                </div>
                <div className="dpc-files__select">
                  <DropdownWrapper
                    name="dpc-files-filter"
                    options={FILTER_OPTIONS}
                    value={filterType}
                    onChange={(opt) => {
                      if (opt) {
                        const next = String(opt.value);
                        setFilterType(next);
                        void loadDirectory(currentPath, { filter: next });
                      }
                    }}
                  />
                </div>
                <div className="dpc-files__select">
                  <DropdownWrapper
                    name="dpc-files-sort"
                    options={SORT_OPTIONS}
                    value={sortSpec}
                    onChange={(opt) => {
                      if (opt) {
                        const next = String(opt.value);
                        setSortSpec(next);
                        void loadDirectory(currentPath, { sort: next });
                      }
                    }}
                  />
                </div>
              </form>
            </div>

            {selectedList.length > 0 && (
              <div className="dpc-files__bulk-bar">
                <span>
                  <strong>{selectedList.length}</strong> selected
                </span>
                <div className="dpc-files__bulk-actions">
                  <Button
                    variant="secondary"
                    size="small"
                    onClick={() => {
                      setDestPathDraft(currentPath);
                      setDestModal({ mode: "move", paths: selectedList });
                    }}
                  >
                    Move
                  </Button>
                  <Button
                    variant="secondary"
                    size="small"
                    onClick={() => {
                      setDestPathDraft(currentPath);
                      setDestModal({ mode: "copy", paths: selectedList });
                    }}
                  >
                    Copy
                  </Button>
                  <Button
                    variant="alert"
                    size="small"
                    onClick={() => setDeleteTargets(selectedList)}
                  >
                    Delete
                  </Button>
                  <Button
                    variant="secondary"
                    size="small"
                    onClick={() => setSelectedPaths({})}
                  >
                    Clear
                  </Button>
                </div>
              </div>
            )}

            <div className="dpc-files__table-wrap">
              {loadingDir && entries.length === 0 ? (
                <div className="dpc-files__loading">
                  <Spinner />
                </div>
              ) : entries.length === 0 ? (
                <p className="dpc-files__empty-list">
                  This folder is empty or no items match the current filter.
                </p>
              ) : (
                <table className="dpc-files__table">
                  <thead>
                    <tr>
                      <th className="dpc-files__col-check">
                        <input
                          type="checkbox"
                          aria-label="Select all"
                          checked={
                            entries.length > 0 &&
                            selectedList.length === entries.length
                          }
                          onChange={(e) => {
                            if (e.target.checked) {
                              const all: Record<string, boolean> = {};
                              entries.forEach((item) => {
                                all[item.path] = true;
                              });
                              setSelectedPaths(all);
                            } else {
                              setSelectedPaths({});
                            }
                          }}
                        />
                      </th>
                      <th>Name</th>
                      <th>Size</th>
                      <th>Modified</th>
                      <th className="dpc-files__col-actions">Actions</th>
                    </tr>
                  </thead>
                  <tbody>
                    {entries.map((entry) => {
                      const isImage =
                        !entry.directory && entry.mime.startsWith("image/");
                      return (
                        <tr key={entry.path}>
                          <td className="dpc-files__col-check">
                            <input
                              type="checkbox"
                              aria-label={`Select ${entry.name}`}
                              checked={Boolean(selectedPaths[entry.path])}
                              onChange={(e) =>
                                setSelectedPaths((prev) => ({
                                  ...prev,
                                  [entry.path]: e.target.checked,
                                }))
                              }
                            />
                          </td>
                          <td>
                            {entry.directory ? (
                              <button
                                type="button"
                                className="dpc-files__folder-link"
                                onClick={() => void loadDirectory(entry.path)}
                              >
                                📁 {entry.name}
                              </button>
                            ) : (
                              <span className="dpc-files__file-name">
                                {isImage ? "🖼️ " : "📄 "}
                                {entry.name}
                              </span>
                            )}
                          </td>
                          <td className="dpc-files__mono">
                            {entry.directory ? "Folder" : formatBytes(entry.size)}
                          </td>
                          <td className="dpc-files__muted">
                            {formatModified(entry.modified)}
                          </td>
                          <td className="dpc-files__row-actions">
                            {isImage && (
                              <Button
                                variant="secondary"
                                size="small"
                                onClick={() =>
                                  void handlePreviewThumbnail(entry)
                                }
                              >
                                Preview
                              </Button>
                            )}
                            {!entry.directory && (
                              <Button
                                variant="secondary"
                                size="small"
                                disabled={Boolean(transfer)}
                                onClick={() => void handleDownload(entry)}
                              >
                                Download
                              </Button>
                            )}
                            <Button
                              variant="secondary"
                              size="small"
                              onClick={() => {
                                setRenameTarget(entry);
                                setRenameDraft(entry.name);
                              }}
                            >
                              Rename
                            </Button>
                            <Button
                              variant="alert"
                              size="small"
                              onClick={() => setDeleteTargets([entry.path])}
                            >
                              Delete
                            </Button>
                          </td>
                        </tr>
                      );
                    })}
                  </tbody>
                </table>
              )}
            </div>

            {hasMore && nextCursor && (
              <div className="dpc-files__load-more">
                <Button
                  variant="secondary"
                  size="small"
                  isLoading={loadingDir}
                  disabled={loadingDir}
                  onClick={() =>
                    void loadDirectory(currentPath, {
                      append: true,
                      cursor: nextCursor,
                    })
                  }
                >
                  Load more
                </Button>
              </div>
            )}
          </div>
        )}
      </Card>

      {showMkdirModal && (
        <Modal
          title="New folder"
          onExit={() => !mutating && setShowMkdirModal(false)}
          className="dpc-files-modal"
        >
          <div className="dpc-files-modal__body">
            <InputField
              name="dpc-files-mkdir-name"
              label="Folder name"
              placeholder="Reports"
              value={mkdirName}
              onChange={(val: string) => setMkdirName(val)}
            />
            <div className="dpc-files-modal__footer">
              <Button
                variant="secondary"
                disabled={mutating}
                onClick={() => setShowMkdirModal(false)}
              >
                Cancel
              </Button>
              <Button
                variant="default"
                isLoading={mutating}
                disabled={mutating || !mkdirName.trim()}
                onClick={() => void handleCreateFolder()}
              >
                Create folder
              </Button>
            </div>
          </div>
        </Modal>
      )}

      {renameTarget && (
        <Modal
          title="Rename item"
          onExit={() => !mutating && setRenameTarget(null)}
          className="dpc-files-modal"
        >
          <div className="dpc-files-modal__body">
            <InputField
              name="dpc-files-rename-input"
              label="New name"
              value={renameDraft}
              onChange={(val: string) => setRenameDraft(val)}
            />
            <div className="dpc-files-modal__footer">
              <Button
                variant="secondary"
                disabled={mutating}
                onClick={() => setRenameTarget(null)}
              >
                Cancel
              </Button>
              <Button
                variant="default"
                isLoading={mutating}
                disabled={
                  mutating ||
                  !renameDraft.trim() ||
                  renameDraft.trim() === renameTarget.name
                }
                onClick={() => void handleRename()}
              >
                Rename
              </Button>
            </div>
          </div>
        </Modal>
      )}

      {destModal && (
        <Modal
          title={
            destModal.mode === "copy"
              ? `Copy ${destModal.paths.length} item(s)`
              : `Move ${destModal.paths.length} item(s)`
          }
          onExit={() => !mutating && setDestModal(null)}
          className="dpc-files-modal"
        >
          <div className="dpc-files-modal__body">
            <InputField
              name="dpc-files-dest-input"
              label="Destination folder path"
              value={destPathDraft}
              onChange={(val: string) => setDestPathDraft(val)}
            />
            <div className="dpc-files-modal__footer">
              <Button
                variant="secondary"
                disabled={mutating}
                onClick={() => setDestModal(null)}
              >
                Cancel
              </Button>
              <Button
                variant="default"
                isLoading={mutating}
                disabled={mutating || !destPathDraft.trim()}
                onClick={() => void handleMoveOrCopy()}
              >
                {destModal.mode === "copy" ? "Copy" : "Move"}
              </Button>
            </div>
          </div>
        </Modal>
      )}

      {deleteTargets && (
        <Modal
          title="Delete selected item(s)"
          onExit={() => !mutating && setDeleteTargets(null)}
          className="dpc-files-modal"
        >
          <div className="dpc-files-modal__body">
            <InfoBanner color="yellow">
              Permanently delete <strong>{deleteTargets.length}</strong>{" "}
              item(s) from this Android device? This cannot be undone.
            </InfoBanner>
            <div className="dpc-files-modal__footer">
              <Button
                variant="secondary"
                disabled={mutating}
                onClick={() => setDeleteTargets(null)}
              >
                Cancel
              </Button>
              <Button
                variant="alert"
                isLoading={mutating}
                disabled={mutating}
                onClick={() => void handleConfirmDelete()}
              >
                Delete
              </Button>
            </div>
          </div>
        </Modal>
      )}

      {previewModal && (
        <Modal
          title={previewModal.name}
          onExit={() => setPreviewModal(null)}
          className="dpc-files-modal"
        >
          <div className="dpc-files-modal__body">
            <img
              src={previewModal.dataUrl}
              alt={previewModal.name}
              className="dpc-files-modal__preview"
            />
            <div className="dpc-files-modal__footer">
              <Button
                variant="secondary"
                onClick={() => setPreviewModal(null)}
              >
                Close
              </Button>
            </div>
          </div>
        </Modal>
      )}
    </div>
  );
};

export default DpcFiles;
