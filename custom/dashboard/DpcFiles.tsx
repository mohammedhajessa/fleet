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
  itemIndex?: number;
  itemCount?: number;
  currentFile?: string;
  status?: "active" | "preparing" | "paused" | "reconnecting" | "slow";
  speedBps?: number;
  diskStream?: boolean;
}

interface IDownloadItem {
  devicePath: string;
  relativePath: string;
  name: string;
  size: number;
  modified: number;
}

interface ISavedNavState {
  sessionUUID: string;
  currentRoot: string;
  currentPath: string;
}

interface IFileSystemWritable {
  write: (data: ArrayBuffer) => Promise<void>;
  close: () => Promise<void>;
  abort?: () => Promise<void>;
}

interface IFileSystemFileHandle {
  createWritable: () => Promise<IFileSystemWritable>;
}

interface ISavePickerWindow {
  showSaveFilePicker?: (opts: {
    suggestedName: string;
  }) => Promise<IFileSystemFileHandle>;
}

interface IDownloadSink {
  isDiskStream: boolean;
  write: (chunk: Uint8Array) => Promise<void>;
  close: () => Promise<void>;
  abort: () => Promise<void>;
}

type IndicatorTone = "success" | "warning" | "error" | "indeterminate";

const CHUNK_SIZE = 256 * 1024;
const MAX_UPLOAD_BYTES = 512 * 1024 * 1024;
const DISK_STREAM_THRESHOLD = 16 * 1024 * 1024; // 16 MiB: stream straight to disk when supported
const MAX_BLOB_FALLBACK_BYTES = 512 * 1024 * 1024; // 512 MiB safe browser RAM cap
const MAX_ARCHIVE_FILES = 2000;
const MAX_ARCHIVE_BYTES = 2 * 1024 * 1024 * 1024; // 2 GiB (standard 32-bit ZIP compatibility)
const RECONNECT_BACKOFF_MS = [2000, 4000, 8000, 12000, 15000];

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

const toArrayBuffer = (bytes: Uint8Array): ArrayBuffer => {
  const copy = new ArrayBuffer(bytes.byteLength);
  new Uint8Array(copy).set(bytes);
  return copy;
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
    toArrayBuffer(bytes)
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

const navStorageKey = (hostId: number): string =>
  `fleet-dpc-files-nav:${hostId}`;

const loadSavedNav = (hostId: number): ISavedNavState | null => {
  try {
    const raw = window.sessionStorage.getItem(navStorageKey(hostId));
    if (!raw) return null;
    const parsed = JSON.parse(raw) as Partial<ISavedNavState>;
    if (!parsed || typeof parsed.sessionUUID !== "string" || !parsed.sessionUUID) {
      return null;
    }
    return {
      sessionUUID: parsed.sessionUUID,
      currentRoot: typeof parsed.currentRoot === "string" ? parsed.currentRoot : "",
      currentPath: typeof parsed.currentPath === "string" ? parsed.currentPath : "",
    };
  } catch {
    return null;
  }
};

const saveNav = (hostId: number, state: ISavedNavState): void => {
  try {
    window.sessionStorage.setItem(navStorageKey(hostId), JSON.stringify(state));
  } catch {
    // Ignore private-browsing storage restrictions.
  }
};

const clearSavedNav = (hostId: number): void => {
  try {
    window.sessionStorage.removeItem(navStorageKey(hostId));
  } catch {
    // Ignore storage errors.
  }
};

// Precomputed IEEE 802.3 CRC-32 table for streaming store-only ZIP archives.
const CRC32_TABLE = (() => {
  const table = new Uint32Array(256);
  for (let i = 0; i < 256; i++) {
    let c = i;
    for (let k = 0; k < 8; k++) {
      c = (c & 1) !== 0 ? 0xedb88320 ^ (c >>> 1) : c >>> 1;
    }
    table[i] = c >>> 0;
  }
  return table;
})();

const updateCrc32 = (crc: number, data: Uint8Array): number => {
  let c = crc >>> 0;
  for (let i = 0; i < data.length; i++) {
    c = CRC32_TABLE[(c ^ data[i]) & 0xff] ^ (c >>> 8);
  }
  return c >>> 0;
};

const toDosDateTime = (ms: number): { dosTime: number; dosDate: number } => {
  const d = ms > 0 ? new Date(ms) : new Date();
  const year = Math.max(1980, Math.min(2107, d.getFullYear()));
  const dosTime =
    ((d.getHours() & 0x1f) << 11) |
    ((d.getMinutes() & 0x3f) << 5) |
    ((d.getSeconds() >> 1) & 0x1f);
  const dosDate =
    (((year - 1980) & 0x7f) << 9) |
    (((d.getMonth() + 1) & 0x0f) << 5) |
    (d.getDate() & 0x1f);
  return { dosTime, dosDate };
};

const sanitizeZipPath = (raw: string): string => {
  const parts = raw
    .replace(/\\/g, "/")
    .split("/")
    .filter((p) => p && p !== "." && p !== "..");
  return parts.join("/") || "file";
};

interface IZipCentralRecord {
  nameBytes: Uint8Array;
  crc32: number;
  size: number;
  offset: number;
  dosTime: number;
  dosDate: number;
}

/**
 * Zero-dependency streaming PKZIP 2.0 store-only writer (UTF-8 + Bit 3 data
 * descriptors). Streams incoming chunks straight to an IDownloadSink so multi-
 * file and folder downloads never buffer the whole archive in browser RAM or
 * create temporary zip files on the Android tablet.
 */
class StreamingZipWriter {
  private readonly sink: IDownloadSink;

  private readonly encoder = new TextEncoder();

  private readonly records: IZipCentralRecord[] = [];

  private bytesWritten = 0;

  private currentEntry: {
    nameBytes: Uint8Array;
    offset: number;
    dosTime: number;
    dosDate: number;
    crc: number;
    size: number;
  } | null = null;

  constructor(sink: IDownloadSink) {
    this.sink = sink;
  }

  private async emit(bytes: Uint8Array): Promise<void> {
    if (bytes.byteLength === 0) return;
    await this.sink.write(bytes);
    this.bytesWritten += bytes.byteLength;
  }

  async beginEntry(relativePath: string, modMs: number): Promise<void> {
    const clean = sanitizeZipPath(relativePath);
    const nameBytes = this.encoder.encode(clean);
    const { dosTime, dosDate } = toDosDateTime(modMs);
    const offset = this.bytesWritten;

    const header = new Uint8Array(30 + nameBytes.length);
    const view = new DataView(header.buffer);
    view.setUint32(0, 0x04034b50, true); // Local file header signature
    view.setUint16(4, 20, true); // Version needed (2.0)
    view.setUint16(6, 0x0808, true); // Bit 3 (data descriptor) + Bit 11 (UTF-8)
    view.setUint16(8, 0, true); // Compression method 0 (Store)
    view.setUint16(10, dosTime, true);
    view.setUint16(12, dosDate, true);
    view.setUint32(14, 0, true); // CRC-32 written in data descriptor
    view.setUint32(18, 0, true); // Compressed size in data descriptor
    view.setUint32(22, 0, true); // Uncompressed size in data descriptor
    view.setUint16(26, nameBytes.length, true);
    view.setUint16(28, 0, true); // Extra field length
    header.set(nameBytes, 30);

    await this.emit(header);
    this.currentEntry = {
      nameBytes,
      offset,
      dosTime,
      dosDate,
      crc: 0xffffffff,
      size: 0,
    };
  }

  async writeChunk(data: Uint8Array): Promise<void> {
    if (!this.currentEntry || data.byteLength === 0) return;
    this.currentEntry.crc = updateCrc32(this.currentEntry.crc, data);
    this.currentEntry.size += data.byteLength;
    await this.emit(data);
  }

  async endEntry(): Promise<void> {
    const entry = this.currentEntry;
    if (!entry) return;
    this.currentEntry = null;
    const finalCrc = (entry.crc ^ 0xffffffff) >>> 0;

    const desc = new Uint8Array(16);
    const view = new DataView(desc.buffer);
    view.setUint32(0, 0x08074b50, true); // Data descriptor signature
    view.setUint32(4, finalCrc, true);
    view.setUint32(8, entry.size >>> 0, true);
    view.setUint32(12, entry.size >>> 0, true);
    await this.emit(desc);

    this.records.push({
      nameBytes: entry.nameBytes,
      crc32: finalCrc,
      size: entry.size,
      offset: entry.offset,
      dosTime: entry.dosTime,
      dosDate: entry.dosDate,
    });
  }

  async finish(): Promise<void> {
    const cdOffset = this.bytesWritten;
    let cdSize = 0;

    for (const rec of this.records) {
      const cd = new Uint8Array(46 + rec.nameBytes.length);
      const view = new DataView(cd.buffer);
      view.setUint32(0, 0x02014b50, true); // Central directory signature
      view.setUint16(4, 20, true); // Version made by
      view.setUint16(6, 20, true); // Version needed
      view.setUint16(8, 0x0808, true); // Flags (data descriptor + UTF-8)
      view.setUint16(10, 0, true); // Method (Store)
      view.setUint16(12, rec.dosTime, true);
      view.setUint16(14, rec.dosDate, true);
      view.setUint32(16, rec.crc32 >>> 0, true);
      view.setUint32(20, rec.size >>> 0, true);
      view.setUint32(24, rec.size >>> 0, true);
      view.setUint16(28, rec.nameBytes.length, true);
      view.setUint16(30, 0, true); // Extra length
      view.setUint16(32, 0, true); // Comment length
      view.setUint16(34, 0, true); // Disk number
      view.setUint16(36, 0, true); // Internal attrs
      view.setUint32(38, 0, true); // External attrs
      view.setUint32(42, rec.offset >>> 0, true);
      cd.set(rec.nameBytes, 46);
      await this.emit(cd);
      cdSize += cd.byteLength;
    }

    const eocd = new Uint8Array(22);
    const view = new DataView(eocd.buffer);
    view.setUint32(0, 0x06054b50, true); // End of central directory signature
    view.setUint16(4, 0, true);
    view.setUint16(6, 0, true);
    view.setUint16(8, this.records.length, true);
    view.setUint16(10, this.records.length, true);
    view.setUint32(12, cdSize >>> 0, true);
    view.setUint32(16, cdOffset >>> 0, true);
    view.setUint16(20, 0, true);
    await this.emit(eocd);
  }
}

const openDownloadSink = async (
  suggestedName: string,
  preferDiskStream: boolean
): Promise<IDownloadSink | "cancelled"> => {
  const pickerWin = window as unknown as ISavePickerWindow;
  if (preferDiskStream && typeof pickerWin.showSaveFilePicker === "function") {
    try {
      const handle = await pickerWin.showSaveFilePicker({ suggestedName });
      const writable = await handle.createWritable();
      let closed = false;
      return {
        isDiskStream: true,
        write: async (chunk: Uint8Array) => {
          if (closed || chunk.byteLength === 0) return;
          await writable.write(toArrayBuffer(chunk));
        },
        close: async () => {
          if (closed) return;
          closed = true;
          await writable.close();
        },
        abort: async () => {
          if (closed) return;
          closed = true;
          if (typeof writable.abort === "function") {
            await writable.abort().catch(() => undefined);
          } else {
            await writable.close().catch(() => undefined);
          }
        },
      };
    } catch (err) {
      const name =
        err && typeof err === "object" && "name" in err
          ? String((err as { name?: string }).name)
          : "";
      if (name === "AbortError") {
        return "cancelled";
      }
      // Fall through to Blob sink if picker is blocked/unavailable.
    }
  }

  const parts: ArrayBuffer[] = [];
  let total = 0;
  let closed = false;
  return {
    isDiskStream: false,
    write: async (chunk: Uint8Array) => {
      if (closed || chunk.byteLength === 0) return;
      total += chunk.byteLength;
      if (total > MAX_BLOB_FALLBACK_BYTES) {
        throw new Error(
          "Download exceeds browser in-memory limit (512 MiB). Use Chrome or Edge to stream large downloads directly to disk."
        );
      }
      parts.push(toArrayBuffer(chunk));
    },
    close: async () => {
      if (closed) return;
      closed = true;
      const blob = new Blob(parts, { type: "application/octet-stream" });
      parts.length = 0;
      const url = URL.createObjectURL(blob);
      const link = document.createElement("a");
      link.href = url;
      link.download = suggestedName;
      document.body.appendChild(link);
      link.click();
      document.body.removeChild(link);
      window.setTimeout(() => URL.revokeObjectURL(url), 5000);
    },
    abort: async () => {
      closed = true;
      parts.length = 0;
    },
  };
};

interface IDownloadJob {
  mode: "single" | "zip";
  archiveName: string;
  items: IDownloadItem[];
  itemIndex: number;
  itemReceived: number;
  completedBytes: number;
  totalBytes: number;
  transferId: string;
  sink: IDownloadSink;
  zip: StreamingZipWriter | null;
  entryStarted: boolean;
  writeChain: Promise<void>;
  paused: boolean;
  manualPaused: boolean;
  reconnecting: boolean;
  cancelled: boolean;
  lastChunkAt: number;
  speedSampleAt: number;
  speedSampleBytes: number;
  speedBps: number;
}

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
  const [graceNotice, setGraceNotice] = useState<string | null>(null);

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
  const sessionUUIDRef = useRef<string | null>(null);
  const manualDisconnectRef = useRef<boolean>(false);
  const autoReattachTriedRef = useRef<boolean>(false);
  const reconnectTimerRef = useRef<number | null>(null);
  const reconnectAttemptRef = useRef<number>(0);
  const restoreNavRef = useRef<{ root: string; path: string } | null>(null);
  const explorerBootstrappedRef = useRef<boolean>(false);
  const lastRewakeAtRef = useRef<number>(0);
  const disconnectedAtRef = useRef<number>(0);
  const startResumeRef = useRef<((job: IDownloadJob) => Promise<void>) | null>(
    null
  );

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

  const downloadJobRef = useRef<IDownloadJob | null>(null);
  const uploadCancelRef = useRef<{ transferId: string; cancelled: boolean } | null>(
    null
  );

  useEffect(() => {
    sessionUUIDRef.current = sessionUUID;
  }, [sessionUUID]);

  // Persist non-sensitive UI navigation state so returning within the 60s grace
  // window restores the exact folder path (tokens are NEVER persisted).
  useEffect(() => {
    if (!hostId || !sessionUUID || connState !== "connected") return;
    saveNav(hostId, {
      sessionUUID,
      currentRoot,
      currentPath,
    });
  }, [connState, currentPath, currentRoot, hostId, sessionUUID]);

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

  const clearReconnectTimer = useCallback(() => {
    if (reconnectTimerRef.current !== null) {
      window.clearTimeout(reconnectTimerRef.current);
      reconnectTimerRef.current = null;
    }
  }, []);

  const clearPending = useCallback((reason: string) => {
    pendingRef.current.forEach((p) => {
      window.clearTimeout(p.timer);
      p.reject(new Error(reason));
    });
    pendingRef.current.clear();
  }, []);

  const updateTransferSnapshot = useCallback(
    (job: IDownloadJob, overrideStatus?: IActiveTransfer["status"]) => {
      const currentItem = job.items[job.itemIndex];
      const status: IActiveTransfer["status"] =
        overrideStatus ||
        (job.reconnecting
          ? "reconnecting"
          : job.paused
          ? "paused"
          : "active");
      setTransfer({
        transferId: job.transferId,
        direction: "download",
        name: job.archiveName,
        transferred: job.completedBytes + job.itemReceived,
        total: job.totalBytes,
        itemIndex: job.mode === "zip" ? Math.min(job.itemIndex + 1, job.items.length) : undefined,
        itemCount: job.mode === "zip" ? job.items.length : undefined,
        currentFile: job.mode === "zip" && currentItem ? currentItem.name : undefined,
        status,
        speedBps: job.speedBps,
        diskStream: job.sink.isDiskStream,
      });
    },
    []
  );

  const abortDownloadJob = useCallback((job: IDownloadJob | null) => {
    if (!job) return;
    job.cancelled = true;
    if (downloadJobRef.current === job) {
      downloadJobRef.current = null;
    }
    void job.writeChain.finally(() => job.sink.abort());
    setTransfer(null);
  }, []);

  const closeSocket = useCallback(
    (abortTransfers = true) => {
      clearReconnectTimer();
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
      if (abortTransfers) {
        abortDownloadJob(downloadJobRef.current);
        if (uploadCancelRef.current) {
          uploadCancelRef.current.cancelled = true;
          uploadCancelRef.current = null;
        }
        setTransfer(null);
      }
    },
    [abortDownloadJob, clearPending, clearReconnectTimer]
  );

  // Leaving the Files tab closes the browser WebSocket cleanly WITHOUT calling
  // /stop, engaging the backend's 60-second grace period so quick returns
  // reattach instantly without losing the device connection.
  useEffect(() => {
    return () => {
      closeSocket(true);
    };
  }, [closeSocket]);

  const rewakeDeviceSession = useCallback(
    async (force = false) => {
      const activeSession = sessionUUIDRef.current;
      if (!hostId || !canManage || !activeSession || manualDisconnectRef.current) {
        return;
      }
      const now = Date.now();
      if (!force && now - lastRewakeAtRef.current < 20000) {
        return;
      }
      lastRewakeAtRef.current = now;
      try {
        await sendRequest(
          "POST",
          `/v1/fleet/android_dpc/hosts/${hostId}/files/sessions/${encodeURIComponent(
            activeSession
          )}/reattach`,
          { rewake: true }
        );
      } catch {
        // Session may have expired; ws/polling will reflect state cleanly.
      }
    },
    [canManage, hostId]
  );

  // Monitor slow downloads, silent half-open stalls, and long device Wi-Fi
  // outages so downloads resume seamlessly from the exact stopped byte offset.
  useEffect(() => {
    const timer = window.setInterval(() => {
      const job = downloadJobRef.current;
      if (!job || job.cancelled || job.manualPaused) return;
      const now = Date.now();

      if (job.reconnecting) {
        if (disconnectedAtRef.current > 0 && now - disconnectedAtRef.current >= 18000) {
          void rewakeDeviceSession(false);
        }
        return;
      }

      if (job.paused) return;

      const silentMs = now - job.lastChunkAt;
      if (silentMs >= 22000) {
        // Either the device TCP socket died silently or the transfer stalled:
        // attempt an immediate byte-offset resume (which transitions to
        // reconnecting + triggers rewake if the device is unreachable).
        job.lastChunkAt = now;
        updateTransferSnapshot(job, "slow");
        if (startResumeRef.current) {
          void startResumeRef.current(job);
        }
      } else if (silentMs >= 12000) {
        updateTransferSnapshot(job, "slow");
      }
    }, 5000);
    return () => window.clearInterval(timer);
  }, [rewakeDeviceSession, updateTransferSnapshot]);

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
      if (hostId) clearSavedNav(hostId);
      closeSocket(true);
    } else if (match.status === "ended" && connState !== "idle") {
      setConnState("idle");
      if (match.end_reason === "client_idle_timeout") {
        setGraceNotice(
          "Previous file session closed automatically after 60 seconds of inactivity. Click Connect to start a new session."
        );
      }
      if (hostId) clearSavedNav(hostId);
      closeSocket(true);
    }
  }, [closeSocket, connState, hostId, sessionUUID, sessionsData?.sessions]);

  const sendRequestWS = useCallback(
    (
      payload: Record<string, unknown>,
      timeoutMs = 25000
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
        cursor?: string;
        query?: string;
        filter?: string;
        sort?: string;
      }
    ) => {
      setLoadingDir(true);
      setBannerError(null);
      try {
        const res = await sendRequestWS({
          type: "files.list",
          path: targetPath,
          query: opts?.query !== undefined ? opts.query : searchQuery,
          filter: opts?.filter !== undefined ? opts.filter : filterType,
          sort: opts?.sort !== undefined ? opts.sort : sortSpec,
          limit: 200,
          cursor: opts?.cursor || "",
        });
        const items = Array.isArray(res.entries)
          ? (res.entries as IFileEntry[])
          : [];
        setCurrentPath(String(res.path || targetPath));
        setEntries((prev) => (opts?.append ? [...prev, ...items] : items));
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
        const saved = restoreNavRef.current;
        restoreNavRef.current = null;
        const matchedRoot =
          saved?.root && rootList.find((r) => r.path === saved.root)
            ? rootList.find((r) => r.path === saved.root)!
            : rootList[0];
        const targetPath =
          saved?.path &&
          (saved.path === matchedRoot.path ||
            saved.path.startsWith(`${matchedRoot.path}/`))
            ? saved.path
            : matchedRoot.path;

        setCurrentRoot(matchedRoot.path);
        setCurrentPath(targetPath);
        setFreeBytes(matchedRoot.free_bytes || 0);
        setTotalBytes(matchedRoot.total_bytes || 0);
        explorerBootstrappedRef.current = true;
        await loadDirectory(targetPath, {
          query: "",
          filter: "all",
          sort: "name:asc",
        });
      } else {
        explorerBootstrappedRef.current = true;
        setEntries([]);
        setCurrentPath("");
      }
    } catch (err) {
      setBannerError(
        parseErrorMessage(err, "Could not read device storage roots.")
      );
    }
  }, [loadDirectory, sendRequestWS]);

  const startOrResumeCurrentDownloadItem = useCallback(
    async (job: IDownloadJob) => {
      if (job.cancelled || job.manualPaused || downloadJobRef.current !== job) {
        return;
      }
      const item = job.items[job.itemIndex];
      if (!item) return;

      // Open the ZIP entry header once per item (byte-exact resume writes the
      // continuation bytes into the same already-opened ZIP entry!).
      if (job.zip && !job.entryStarted) {
        job.entryStarted = true;
        const zipWriter = job.zip;
        job.writeChain = job.writeChain.then(() =>
          zipWriter.beginEntry(item.relativePath, item.modified)
        );
      }

      const transferId = `dl-${Date.now()}-${Math.random()
        .toString(16)
        .slice(2, 8)}`;
      job.transferId = transferId;
      job.paused = false;
      job.reconnecting = false;
      job.lastChunkAt = Date.now();
      job.speedSampleAt = Date.now();
      job.speedSampleBytes = job.completedBytes + job.itemReceived;
      updateTransferSnapshot(job, "active");

      try {
        await sendRequestWS(
          {
            type: "files.download.start",
            transfer_id: transferId,
            path: item.devicePath,
            offset: job.itemReceived,
          },
          30000
        );
      } catch (err) {
        if (job.cancelled || downloadJobRef.current !== job) return;
        const msg = parseErrorMessage(
          err,
          `Paused while starting ${item.name}.`
        );
        if (
          msg.toLowerCase().includes("not connected") ||
          msg.toLowerCase().includes("disconnected") ||
          msg.toLowerCase().includes("timed out")
        ) {
          job.paused = true;
          job.reconnecting = true;
          job.transferId = "";
          if (disconnectedAtRef.current === 0) {
            disconnectedAtRef.current = Date.now();
          }
          updateTransferSnapshot(job, "reconnecting");
          void rewakeDeviceSession(false);
        } else {
          abortDownloadJob(job);
          notify.error(msg);
        }
      }
    },
    [abortDownloadJob, rewakeDeviceSession, sendRequestWS, updateTransferSnapshot]
  );

  useEffect(() => {
    startResumeRef.current = startOrResumeCurrentDownloadItem;
  }, [startOrResumeCurrentDownloadItem]);

  const completeCurrentDownloadItem = useCallback(
    (job: IDownloadJob, completedTransferId: string) => {
      if (
        job.cancelled ||
        downloadJobRef.current !== job ||
        !job.transferId ||
        job.transferId !== completedTransferId
      ) {
        return;
      }
      // Clear transferId immediately so a trailing files.download.complete text
      // frame after the binary EOF frame is safely ignored.
      job.transferId = "";

      const finishedItem = job.items[job.itemIndex];
      const received = job.itemReceived;
      if (job.zip && job.entryStarted) {
        const zipWriter = job.zip;
        job.writeChain = job.writeChain.then(() => zipWriter.endEntry());
      }

      job.completedBytes += received;
      job.itemIndex += 1;
      job.itemReceived = 0;
      job.entryStarted = false;

      if (job.itemIndex < job.items.length) {
        void job.writeChain
          .then(() => startOrResumeCurrentDownloadItem(job))
          .catch((err) => {
            abortDownloadJob(job);
            notify.error(
              parseErrorMessage(
                err,
                `Failed writing ${finishedItem?.name || job.archiveName}.`
              )
            );
          });
        return;
      }

      // All items complete: finalize ZIP central directory (if archive) & close sink.
      downloadJobRef.current = null;
      const finalize = job.writeChain
        .then(async () => {
          if (job.zip) {
            await job.zip.finish();
          }
          await job.sink.close();
        })
        .then(() => {
          setTransfer(null);
          if (job.mode === "zip") {
            notify.success(
              `Downloaded ${job.archiveName} (${job.items.length} file${
                job.items.length === 1 ? "" : "s"
              }, ${formatBytes(job.completedBytes)}).`
            );
          } else {
            notify.success(
              `Downloaded ${job.archiveName} (${formatBytes(
                job.completedBytes
              )}).`
            );
          }
        })
        .catch((err) => {
          void job.sink.abort();
          setTransfer(null);
          notify.error(
            parseErrorMessage(err, `Could not finish saving ${job.archiveName}.`)
          );
        });
      void finalize;
    },
    [abortDownloadJob, startOrResumeCurrentDownloadItem]
  );

  // Forward-declared ref so ws.onclose can trigger /reattach seamlessly during
  // an active transfer or transient network blip.
  const reattachActiveSessionRef = useRef<
    ((targetSessionUUID: string, silent: boolean) => Promise<boolean>) | null
  >(null);

  const attachClientSocket = useCallback(
    (clientPath: string, clientToken: string) => {
      closeSocket(false);
      const ws = new WebSocket(buildWsUrl(clientPath, clientToken));
      ws.binaryType = "arraybuffer";
      wsRef.current = ws;

      ws.onopen = () => {
        reconnectAttemptRef.current = 0;
        clearReconnectTimer();
        setConnState("waiting_device");
      };

      ws.onmessage = (ev: MessageEvent) => {
        if (ev.data instanceof ArrayBuffer) {
          const decoded = decodeBinaryEnvelope(ev.data);
          if (!decoded) return;
          const { header, payload } = decoded;
          if (header.type !== "files.transfer.chunk") return;
          const job = downloadJobRef.current;
          if (
            !job ||
            job.cancelled ||
            job.manualPaused ||
            header.transfer_id !== job.transferId
          ) {
            return;
          }

          const chunkOffset = Number(header.offset ?? job.itemReceived);
          if (payload.byteLength > 0) {
            // Byte-exact offset guard prevents duplicate chunks after resume.
            if (chunkOffset !== job.itemReceived) {
              return;
            }
            const chunkCopy = new Uint8Array(payload.byteLength);
            chunkCopy.set(payload);
            job.itemReceived += chunkCopy.byteLength;
            job.lastChunkAt = Date.now();

            const now = Date.now();
            const elapsedMs = now - job.speedSampleAt;
            if (elapsedMs >= 600) {
              const totalNow = job.completedBytes + job.itemReceived;
              const deltaBytes = totalNow - job.speedSampleBytes;
              const instBps = (deltaBytes * 1000) / elapsedMs;
              job.speedBps =
                job.speedBps > 0
                  ? Math.round(job.speedBps * 0.65 + instBps * 0.35)
                  : Math.round(instBps);
              job.speedSampleAt = now;
              job.speedSampleBytes = totalNow;
            }

            if (job.zip) {
              const zipWriter = job.zip;
              job.writeChain = job.writeChain
                .then(() => zipWriter.writeChunk(chunkCopy))
                .catch((err) => {
                  abortDownloadJob(job);
                  notify.error(
                    parseErrorMessage(err, `Failed saving ${job.archiveName}.`)
                  );
                });
            } else {
              job.writeChain = job.writeChain
                .then(() => job.sink.write(chunkCopy))
                .catch((err) => {
                  abortDownloadJob(job);
                  notify.error(
                    parseErrorMessage(err, `Failed saving ${job.archiveName}.`)
                  );
                });
            }
            updateTransferSnapshot(job, "active");
          }

          if (header.eof === true) {
            completeCurrentDownloadItem(job, String(header.transfer_id || ""));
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
            disconnectedAtRef.current = 0;
            setConnState("connected");
            setBannerError(null);
            setGraceNotice(null);
            const activeJob = downloadJobRef.current;
            if (
              activeJob &&
              !activeJob.cancelled &&
              !activeJob.manualPaused
            ) {
              // Device opened a fresh WebSocket (either after connected:false
              // or replacing a half-open TCP socket before ping timeout):
              // always resume from exact stopped byte offset.
              notify.success(
                `Device reconnected — resuming ${activeJob.archiveName} at ${formatBytes(
                  activeJob.completedBytes + activeJob.itemReceived
                )}.`
              );
              void startOrResumeCurrentDownloadItem(activeJob);
            } else if (!explorerBootstrappedRef.current) {
              void bootstrapExplorer();
            }
          } else {
            disconnectedAtRef.current = Date.now();
            setConnState("waiting_device");
            clearPending("Device disconnected from file channel.");
            const activeJob = downloadJobRef.current;
            if (activeJob && !activeJob.cancelled) {
              activeJob.paused = true;
              activeJob.reconnecting = true;
              activeJob.transferId = "";
              updateTransferSnapshot(activeJob, "reconnecting");
            }
          }
          return;
        }

        if (msg.type === "files.download.complete") {
          const job = downloadJobRef.current;
          if (job) {
            completeCurrentDownloadItem(job, String(msg.transfer_id || ""));
          }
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
                  msg.error ||
                    msg.error_message ||
                    "Device file operation failed."
                )
              )
            );
          } else {
            pending.resolve(msg);
          }
        }
      };

      ws.onclose = () => {
        wsRef.current = null;
        clearPending("File session disconnected.");

        const activeJob = downloadJobRef.current;
        const activeSession = sessionUUIDRef.current;

        // If a download is in progress (or browser socket blipped unexpectedly),
        // preserve the open sink and auto-reattach within the 60s grace window!
        if (
          activeJob &&
          !activeJob.cancelled &&
          activeSession &&
          !manualDisconnectRef.current &&
          reconnectAttemptRef.current < RECONNECT_BACKOFF_MS.length
        ) {
          activeJob.paused = true;
          activeJob.reconnecting = true;
          activeJob.transferId = "";
          updateTransferSnapshot(activeJob, "reconnecting");
          setConnState("connecting");

          const delay = RECONNECT_BACKOFF_MS[reconnectAttemptRef.current];
          reconnectAttemptRef.current += 1;
          clearReconnectTimer();
          reconnectTimerRef.current = window.setTimeout(() => {
            reconnectTimerRef.current = null;
            if (reattachActiveSessionRef.current && !manualDisconnectRef.current) {
              void reattachActiveSessionRef
                .current(activeSession, true)
                .then((ok) => {
                  if (!ok && downloadJobRef.current) {
                    abortDownloadJob(downloadJobRef.current);
                    setConnState("idle");
                    notify.error(
                      "File session ended before download could resume."
                    );
                  }
                });
            }
          }, delay);
          return;
        }

        setConnState((prev) => (prev === "failed" ? prev : "idle"));
        if (!activeJob) {
          setTransfer(null);
        }
        void refetchSessions();
      };
    },
    [
      abortDownloadJob,
      bootstrapExplorer,
      clearPending,
      clearReconnectTimer,
      closeSocket,
      completeCurrentDownloadItem,
      refetchSessions,
      startOrResumeCurrentDownloadItem,
      updateTransferSnapshot,
    ]
  );

  const reattachActiveSession = useCallback(
    async (targetSessionUUID: string, silent: boolean): Promise<boolean> => {
      if (!hostId || !canManage) return false;
      if (!silent) {
        setBusyConnect(true);
      }
      try {
        const resp = (await sendRequest(
          "POST",
          `/v1/fleet/android_dpc/hosts/${hostId}/files/sessions/${encodeURIComponent(
            targetSessionUUID
          )}/reattach`,
          {}
        )) as IStartFileSessionResponse;
        setSessionUUID(resp.session.session_uuid);
        setConnState("connecting");
        setBannerError(null);
        setGraceNotice(null);
        attachClientSocket(resp.client_path, resp.client_token);
        void refetchSessions();
        return true;
      } catch {
        return false;
      } finally {
        if (!silent) {
          setBusyConnect(false);
        }
      }
    },
    [attachClientSocket, canManage, hostId, refetchSessions]
  );

  useEffect(() => {
    reattachActiveSessionRef.current = reattachActiveSession;
  }, [reattachActiveSession]);

  // Auto-reattach seamlessly when returning to the Files tab within the 60s
  // grace window (and restore the exact folder path the admin was viewing).
  useEffect(() => {
    if (
      !hostId ||
      !canManage ||
      !sessionsData ||
      autoReattachTriedRef.current ||
      manualDisconnectRef.current ||
      connState !== "idle"
    ) {
      return;
    }

    const saved = loadSavedNav(hostId);
    const active = sessionsData.active_session;
    if (
      active &&
      (active.status === "live" || active.status === "connecting")
    ) {
      autoReattachTriedRef.current = true;
      if (saved && saved.sessionUUID === active.session_uuid) {
        restoreNavRef.current = {
          root: saved.currentRoot,
          path: saved.currentPath,
        };
      }
      explorerBootstrappedRef.current = false;
      void reattachActiveSession(active.session_uuid, false).then((ok) => {
        if (!ok && saved) {
          clearSavedNav(hostId);
        }
      });
      return;
    }

    if (saved) {
      autoReattachTriedRef.current = true;
      const ended = sessionsData.sessions.find(
        (s) => s.session_uuid === saved.sessionUUID
      );
      clearSavedNav(hostId);
      if (ended?.end_reason === "client_idle_timeout") {
        setGraceNotice(
          "Previous file session closed automatically after 60 seconds of inactivity. Click Connect to start a new session."
        );
      }
    }
  }, [canManage, connState, hostId, reattachActiveSession, sessionsData]);

  const handleConnect = async () => {
    if (!hostId || !canManage) return;
    manualDisconnectRef.current = false;
    explorerBootstrappedRef.current = false;
    setBusyConnect(true);
    setBannerError(null);
    setGraceNotice(null);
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
    manualDisconnectRef.current = true;
    explorerBootstrappedRef.current = false;
    const targetUUID =
      sessionUUID || sessionsData?.active_session?.session_uuid;
    if (hostId) clearSavedNav(hostId);
    closeSocket(true);
    setConnState("idle");
    setSessionUUID(null);
    setGraceNotice(null);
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

  // Recursively walks selected folders using cursor-paginated files.list to
  // build an ordered archive manifest without touching tablet storage.
  const collectDownloadManifest = useCallback(
    async (
      targets: IFileEntry[]
    ): Promise<{ items: IDownloadItem[]; totalBytes: number }> => {
      const items: IDownloadItem[] = [];
      let totalBytesAcc = 0;
      const seenRelative = new Set<string>();

      const uniqueRelative = (candidate: string): string => {
        let rel = sanitizeZipPath(candidate);
        if (!seenRelative.has(rel)) {
          seenRelative.add(rel);
          return rel;
        }
        let n = 2;
        while (seenRelative.has(`${rel} (${n})`)) n += 1;
        rel = `${rel} (${n})`;
        seenRelative.add(rel);
        return rel;
      };

      const walkFolder = async (folderPath: string, relPrefix: string) => {
        let cursor = "";
        let guardPages = 0;
        do {
          const res = await sendRequestWS(
            {
              type: "files.list",
              path: folderPath,
              query: "",
              filter: "all",
              sort: "name:asc",
              limit: 200,
              cursor,
            },
            30000
          );
          const list = Array.isArray(res.entries)
            ? (res.entries as IFileEntry[])
            : [];
          for (const child of list) {
            const childRel = relPrefix
              ? `${relPrefix}/${child.name}`
              : child.name;
            if (child.directory) {
              await walkFolder(child.path, childRel);
            } else {
              if (items.length >= MAX_ARCHIVE_FILES) {
                throw new Error(
                  `Archive exceeds maximum limit of ${MAX_ARCHIVE_FILES} files.`
                );
              }
              totalBytesAcc += Math.max(0, child.size || 0);
              if (totalBytesAcc > MAX_ARCHIVE_BYTES) {
                throw new Error(
                  "Archive exceeds maximum limit of 2 GiB. Download subfolders separately."
                );
              }
              items.push({
                devicePath: child.path,
                relativePath: uniqueRelative(childRel),
                name: child.name,
                size: Math.max(0, child.size || 0),
                modified: child.modified || 0,
              });
            }
          }
          cursor =
            res.has_more && typeof res.next_cursor === "string"
              ? res.next_cursor
              : "";
          guardPages += 1;
        } while (cursor && guardPages < 200);
      };

      for (const entry of targets) {
        if (entry.directory) {
          await walkFolder(entry.path, entry.name);
        } else {
          if (items.length >= MAX_ARCHIVE_FILES) {
            throw new Error(
              `Archive exceeds maximum limit of ${MAX_ARCHIVE_FILES} files.`
            );
          }
          totalBytesAcc += Math.max(0, entry.size || 0);
          if (totalBytesAcc > MAX_ARCHIVE_BYTES) {
            throw new Error(
              "Archive exceeds maximum limit of 2 GiB. Download fewer items at once."
            );
          }
          items.push({
            devicePath: entry.path,
            relativePath: uniqueRelative(entry.name),
            name: entry.name,
            size: Math.max(0, entry.size || 0),
            modified: entry.modified || 0,
          });
        }
      }
      return { items, totalBytes: totalBytesAcc };
    },
    [sendRequestWS]
  );

  const handleDownload = async (entry: IFileEntry) => {
    if (transfer) {
      notify.error("Wait for the active transfer to finish or cancel it first.");
      return;
    }

    if (entry.directory) {
      await handleDownloadArchive([entry], `${entry.name}.zip`);
      return;
    }

    const preferDisk = entry.size >= DISK_STREAM_THRESHOLD;
    const sink = await openDownloadSink(entry.name, preferDisk);
    if (sink === "cancelled") {
      return;
    }

    const job: IDownloadJob = {
      mode: "single",
      archiveName: entry.name,
      items: [
        {
          devicePath: entry.path,
          relativePath: entry.name,
          name: entry.name,
          size: entry.size,
          modified: entry.modified,
        },
      ],
      itemIndex: 0,
      itemReceived: 0,
      completedBytes: 0,
      totalBytes: entry.size,
      transferId: "",
      sink,
      zip: null,
      entryStarted: false,
      writeChain: Promise.resolve(),
      paused: false,
      manualPaused: false,
      reconnecting: false,
      cancelled: false,
      lastChunkAt: Date.now(),
      speedSampleAt: Date.now(),
      speedSampleBytes: 0,
      speedBps: 0,
    };
    downloadJobRef.current = job;
    await startOrResumeCurrentDownloadItem(job);
  };

  const handleDownloadArchive = async (
    targets: IFileEntry[],
    archiveName: string
  ) => {
    if (transfer) {
      notify.error("Wait for the active transfer to finish or cancel it first.");
      return;
    }
    if (targets.length === 0) return;

    // Open disk stream synchronously inside the user click gesture before any
    // WebSocket round-trip so showSaveFilePicker is permitted by the browser.
    const sink = await openDownloadSink(archiveName, true);
    if (sink === "cancelled") {
      return;
    }

    setTransfer({
      transferId: "preparing",
      direction: "download",
      name: archiveName,
      transferred: 0,
      total: 0,
      status: "preparing",
      diskStream: sink.isDiskStream,
    });

    try {
      const manifest = await collectDownloadManifest(targets);
      if (manifest.items.length === 0) {
        await sink.abort();
        setTransfer(null);
        notify.error("Selected folder has no files to download.");
        return;
      }

      if (!sink.isDiskStream && manifest.totalBytes > MAX_BLOB_FALLBACK_BYTES) {
        await sink.abort();
        setTransfer(null);
        notify.error(
          `Archive is ${formatBytes(
            manifest.totalBytes
          )} (exceeds 512 MiB in-memory browser limit). Use Chrome or Edge to stream large archives directly to disk.`
        );
        return;
      }

      const job: IDownloadJob = {
        mode: "zip",
        archiveName,
        items: manifest.items,
        itemIndex: 0,
        itemReceived: 0,
        completedBytes: 0,
        totalBytes: manifest.totalBytes,
        transferId: "",
        sink,
        zip: new StreamingZipWriter(sink),
        entryStarted: false,
        writeChain: Promise.resolve(),
        paused: false,
        manualPaused: false,
        reconnecting: false,
        cancelled: false,
        lastChunkAt: Date.now(),
        speedSampleAt: Date.now(),
        speedSampleBytes: 0,
        speedBps: 0,
      };
      downloadJobRef.current = job;
      await startOrResumeCurrentDownloadItem(job);
    } catch (err) {
      await sink.abort();
      setTransfer(null);
      notify.error(
        parseErrorMessage(err, `Could not prepare ${archiveName}.`)
      );
    }
  };

  const handlePauseOrResumeDownload = async () => {
    const job = downloadJobRef.current;
    if (!job || job.cancelled) return;

    if (job.reconnecting || transfer?.status === "slow") {
      job.manualPaused = false;
      if (connState !== "connected") {
        job.reconnecting = true;
        updateTransferSnapshot(job, "reconnecting");
        await rewakeDeviceSession(true);
        return;
      }
      await startOrResumeCurrentDownloadItem(job);
      return;
    }

    if (!job.paused) {
      job.manualPaused = true;
      job.paused = true;
      const oldId = job.transferId;
      job.transferId = "";
      updateTransferSnapshot(job, "paused");
      if (oldId && wsRef.current?.readyState === WebSocket.OPEN) {
        try {
          wsRef.current.send(
            JSON.stringify({
              type: "files.transfer.pause",
              transfer_id: oldId,
            })
          );
        } catch {
          // Ignore send failure while pausing.
        }
      }
      return;
    }

    job.manualPaused = false;
    if (connState !== "connected") {
      job.reconnecting = true;
      updateTransferSnapshot(job, "reconnecting");
      await rewakeDeviceSession(true);
      return;
    }
    await startOrResumeCurrentDownloadItem(job);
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
      status: "active",
    });

    try {
      const fullBuf = await file.arrayBuffer();
      const fullSha = await sha256Hex(fullBuf);
      await sendRequestWS({
        type: "files.upload.start",
        transfer_id: transferId,
        path: destPath,
        size: file.size,
        offset: 0,
      });

      let offset = 0;
      while (offset < file.size) {
        if (
          cancelState.cancelled ||
          !wsRef.current ||
          wsRef.current.readyState !== WebSocket.OPEN
        ) {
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
          status: "active",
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
    const job = downloadJobRef.current;
    const activeId = job?.transferId || active?.transferId || "";

    if (job) {
      abortDownloadJob(job);
    }
    if (uploadCancelRef.current) {
      uploadCancelRef.current.cancelled = true;
      uploadCancelRef.current = null;
    }
    setTransfer(null);
    if (activeId && activeId !== "preparing") {
      try {
        await sendRequestWS({
          type: "files.transfer.cancel",
          transfer_id: activeId,
        });
      } catch {
        // Ignore cancel ack timeout.
      }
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

  const selectedEntries = useMemo(
    () => entries.filter((e) => Boolean(selectedPaths[e.path])),
    [entries, selectedPaths]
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

  const transferHeading = useMemo(() => {
    if (!transfer) return "";
    if (transfer.direction === "upload") return "Uploading";
    if (transfer.status === "preparing") return "Indexing folder";
    if (transfer.status === "reconnecting") return "Paused · Reconnecting";
    if (transfer.status === "paused") return "Paused";
    if (transfer.status === "slow") return "Slow link · Downloading";
    if (transfer.itemCount && transfer.itemIndex) {
      return `Downloading (${transfer.itemIndex}/${transfer.itemCount})`;
    }
    return "Downloading";
  }, [transfer]);

  if (!isDpc || !hostId) {
    return null;
  }

  const isConnected = connState === "connected";
  const hasOpenSession =
    connState === "connecting" ||
    connState === "waiting_device" ||
    connState === "connected";
  const showWorkspace = isConnected || Boolean(transfer && downloadJobRef.current);

  return (
    <div className={`dpc-files ${className || ""}`.trim()}>
      <Card paddingSize="xlarge">
        <div className="dpc-files__header">
          <CardHeader
            header="Device files"
            subheader="Browse storage, stream files or folders, and manage directories over an on-demand encrypted session."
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

        {graceNotice && !hasOpenSession && (
          <div className="dpc-files__banner">
            <InfoBanner color="grey">{graceNotice}</InfoBanner>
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

        {!showWorkspace ? (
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
                  Sessions open on demand, preserve a 60-second grace window if
                  you switch tabs briefly, and close automatically when idle so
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
                  disabled={!isConnected || Boolean(transfer) || !currentPath}
                  onClick={() => fileInputRef.current?.click()}
                >
                  Upload file
                </Button>
                <Button
                  variant="secondary"
                  size="small"
                  disabled={!isConnected || !currentPath}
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
                  disabled={!isConnected || loadingDir || !currentPath}
                  onClick={() => void loadDirectory(currentPath)}
                >
                  Refresh
                </Button>
              </div>
            </div>

            {transfer && (
              <div className="dpc-files__transfer-bar">
                <div className="dpc-files__transfer-meta">
                  <strong>{transferHeading}:</strong>{" "}
                  <span>{transfer.name}</span>
                  {transfer.currentFile && (
                    <span className="dpc-files__muted">
                      ({transfer.currentFile})
                    </span>
                  )}
                  {transfer.status !== "preparing" && (
                    <span className="dpc-files__mono">
                      {formatBytes(transfer.transferred)} /{" "}
                      {formatBytes(transfer.total)} ({transferPct}%)
                    </span>
                  )}
                  {transfer.speedBps && transfer.speedBps > 0 && transfer.status === "active" ? (
                    <span className="dpc-files__transfer-badge">
                      {formatBytes(transfer.speedBps)}/s
                    </span>
                  ) : null}
                  {transfer.diskStream && (
                    <span className="dpc-files__transfer-badge">
                      Disk stream
                    </span>
                  )}
                </div>
                <div className="dpc-files__progress-track">
                  <div
                    className={`dpc-files__progress-fill ${
                      transfer.status === "paused" ||
                      transfer.status === "reconnecting"
                        ? "dpc-files__progress-fill--paused"
                        : ""
                    }`.trim()}
                    style={{ width: `${transferPct}%` }}
                  />
                </div>
                <div className="dpc-files__transfer-actions">
                  {transfer.direction === "download" &&
                    transfer.status !== "preparing" && (
                      <Button
                        variant="secondary"
                        size="small"
                        onClick={() => void handlePauseOrResumeDownload()}
                      >
                        {transfer.status === "reconnecting" ||
                        transfer.status === "slow"
                          ? "Retry now"
                          : transfer.status === "paused"
                          ? "Resume"
                          : "Pause"}
                      </Button>
                    )}
                  <Button
                    variant="secondary"
                    size="small"
                    onClick={() => void handleCancelTransfer()}
                  >
                    Cancel
                  </Button>
                </div>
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
                      disabled={!isConnected}
                      onClick={() => void loadDirectory(crumb.path)}
                    >
                      {crumb.label}
                    </button>
                  </React.Fragment>
                ))}
              </nav>

              <div className="dpc-files__filters">
                <div
                  className="dpc-files__search"
                  onKeyDown={(e) => {
                    if (e.key === "Enter" && isConnected) {
                      e.preventDefault();
                      void loadDirectory(currentPath, { query: searchQuery });
                    }
                  }}
                >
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
                      if (opt && isConnected) {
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
                      if (opt && isConnected) {
                        const next = String(opt.value);
                        setSortSpec(next);
                        void loadDirectory(currentPath, { sort: next });
                      }
                    }}
                  />
                </div>
              </div>
            </div>

            {selectedList.length > 0 && (
              <div className="dpc-files__bulk-bar">
                <span>
                  <strong>{selectedList.length}</strong> selected
                </span>
                <div className="dpc-files__bulk-actions">
                  <Button
                    variant="default"
                    size="small"
                    disabled={!isConnected || Boolean(transfer)}
                    onClick={() => {
                      if (
                        selectedEntries.length === 1 &&
                        !selectedEntries[0].directory
                      ) {
                        void handleDownload(selectedEntries[0]);
                      } else {
                        const baseName =
                          selectedEntries.length === 1
                            ? `${selectedEntries[0].name}.zip`
                            : `device-files-${selectedEntries.length}.zip`;
                        void handleDownloadArchive(selectedEntries, baseName);
                      }
                    }}
                  >
                    {selectedEntries.length === 1 &&
                    !selectedEntries[0].directory
                      ? "Download"
                      : "Download (.zip)"}
                  </Button>
                  <Button
                    variant="secondary"
                    size="small"
                    disabled={!isConnected}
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
                    disabled={!isConnected}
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
                    disabled={!isConnected}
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
                                disabled={!isConnected}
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
                                disabled={!isConnected}
                                onClick={() =>
                                  void handlePreviewThumbnail(entry)
                                }
                              >
                                Preview
                              </Button>
                            )}
                            <Button
                              variant="secondary"
                              size="small"
                              disabled={!isConnected || Boolean(transfer)}
                              onClick={() => void handleDownload(entry)}
                            >
                              {entry.directory ? "Download .zip" : "Download"}
                            </Button>
                            <Button
                              variant="secondary"
                              size="small"
                              disabled={!isConnected}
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
                              disabled={!isConnected}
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
                  disabled={!isConnected || loadingDir}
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
