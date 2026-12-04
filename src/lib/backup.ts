import JSZip from "jszip";
import { ClipItem } from "./types";
import { utf8ByteLength, MAX_BACKUP_BYTES, MAX_ITEM_BYTES } from "./chunker";

export const BACKUP_FORMAT_NAME = "clipmax-backup";
export const BACKUP_FORMAT_VERSION = 2;

/**
 * Creates a valid ClipMax backup ZIP file adhering to ClipMax's v2 backup structure.
 * Stored paths:
 *   manifest.json (format header, version, itemCount, expiries)
 *   metadata/{id}.json (compatible with ClipStore.kt v2 JSON metadata reader)
 *   content/{id}.txt (raw UTF-8 content)
 *   manifest.txt (human-readable summary)
 */
export async function createZipBackup(items: ClipItem[]): Promise<Blob> {
  const zip = new JSZip();
  const metaFolder = zip.folder("metadata");
  const contentFolder = zip.folder("content");

  if (!metaFolder || !contentFolder) {
    throw new Error("Could not initialize ZIP folders");
  }

  const expiries: Record<string, number> = {};
  let totalContentBytes = 0;

  for (const item of items) {
    const contentFile = `${item.id}.txt`;
    const actualBytes = utf8ByteLength(item.content);
    totalContentBytes += actualBytes;

    const metaRecord: Record<string, unknown> = {
      magic: "CMAX",
      version: 2,
      id: item.id,
      title: item.title,
      createdAt: item.createdAt,
      modifiedAt: item.modifiedAt,
      characterCount: item.characterCount,
      sizeBytes: actualBytes,
      pinned: item.pinned,
      isExpiryLocked: Boolean(item.isExpiryLocked),
      contentFile,
    };
    if (!item.pinned && !item.isExpiryLocked && item.expiresAt && item.expiresAt > 0) {
      metaRecord.expiresAt = item.expiresAt;
      expiries[item.id] = item.expiresAt;
    }

    metaFolder.file(`${item.id}.json`, JSON.stringify(metaRecord, null, 2));
    contentFolder.file(contentFile, item.content);
  }

  const createdAt = Date.now();
  zip.file(
    "manifest.json",
    JSON.stringify(
      {
        format: BACKUP_FORMAT_NAME,
        backupVersion: BACKUP_FORMAT_VERSION,
        createdAt,
        itemCount: items.length,
        totalContentBytes,
        expiries,
      },
      null,
      2
    )
  );

  // Also include a human-readable manifest
  zip.file(
    "manifest.txt",
    `ClipMax Backup Archive\nExported: ${new Date(createdAt).toISOString()}\nItem Count: ${items.length}\nFormat: ${BACKUP_FORMAT_NAME} v${BACKUP_FORMAT_VERSION}`
  );

  return await zip.generateAsync({
    type: "blob",
    compression: "DEFLATE",
    compressionOptions: { level: 6 },
  });
}

export type RestoreResult = {
  restoredCount: number;
  items: ClipItem[];
  warnings: string[];
};

type ParsedMetaEntry = {
  id: string;
  title: string;
  createdAt: number;
  modifiedAt: number;
  characterCount: number;
  sizeBytes: number;
  pinned: boolean;
  isExpiryLocked: boolean;
  contentFile: string;
  expiresAt?: number | null;
};

/**
 * Decodes ClipStore's binary `CMAX` v1/v2 metadata record written by Kotlin `DataOutputStream`.
 */
function parseNativeBinaryMeta(bytes: Uint8Array): ParsedMetaEntry {
  const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
  let offset = 0;
  const decoder = new TextDecoder("utf-8", { fatal: true });

  const ensureBytes = (n: number) => {
    if (offset + n > bytes.byteLength) {
      throw new Error("Truncated binary metadata record");
    }
  };
  const readInt32 = () => {
    ensureBytes(4);
    const val = view.getInt32(offset, false);
    offset += 4;
    return val;
  };
  const readInt64 = () => {
    ensureBytes(8);
    const hi = view.getInt32(offset, false);
    const lo = view.getUint32(offset + 4, false);
    offset += 8;
    return hi * 4294967296 + lo;
  };
  const readUint16 = () => {
    ensureBytes(2);
    const val = view.getUint16(offset, false);
    offset += 2;
    return val;
  };
  const readBoolean = () => {
    ensureBytes(1);
    return bytes[offset++] !== 0;
  };
  const readUtf = () => {
    const len = readUint16();
    ensureBytes(len);
    const slice = bytes.subarray(offset, offset + len);
    offset += len;
    return decoder.decode(slice);
  };

  const magic = readInt32();
  if (magic !== 0x434d4158) {
    throw new Error("Unsupported metadata magic");
  }
  const version = readInt32();
  if (version !== 1 && version !== 2) {
    throw new Error(`Unsupported metadata version ${version}`);
  }
  const id = readUtf();
  const title = readUtf();
  const createdAt = readInt64();
  const modifiedAt = readInt64();
  const characterCount = readInt32();
  const sizeBytes = readInt64();
  const pinned = readBoolean();
  const contentFile = readUtf();
  const isExpiryLocked = version >= 2 ? readBoolean() : false;

  return {
    id,
    title,
    createdAt,
    modifiedAt,
    characterCount,
    sizeBytes,
    pinned,
    isExpiryLocked,
    contentFile,
  };
}

/**
 * Restores a backup ZIP (supports both web JSON metadata and native Kotlin `.bin` metadata)
 * with strict safeguards:
 * - 128 MiB maximum uncompressed archive limit (matching ClipStore.kt MAX_BACKUP_BYTES)
 * - 16 MiB maximum per item (matching ClipStore.kt MAX_ITEM_BYTES)
 * - Safe relative paths check (rejects path traversal and empty corrupt archives)
 */
export async function restoreZipBackup(
  zipBlob: Blob,
  existingItems: ClipItem[]
): Promise<RestoreResult> {
  if (!zipBlob || zipBlob.size === 0) {
    throw new Error("Selected backup archive is empty.");
  }
  const zip = new JSZip();
  const loaded = await zip.loadAsync(zipBlob);
  const warnings: string[] = [];

  let totalUnpackedBytes = 0;
  const existingMap = new Map(existingItems.map((c) => [c.id, c]));
  const restoredItems: ClipItem[] = [];

  const metaByStem = new Map<string, { kind: "bin" | "json"; file: JSZip.JSZipObject }>();
  const contentFiles = new Map<string, JSZip.JSZipObject>();
  let manifestJsonFile: JSZip.JSZipObject | null = null;
  let totalEntries = 0;

  loaded.forEach((relativePath, file) => {
    if (file.dir) return;
    totalEntries++;

    // Path safety validation matching ClipStore.kt
    if (relativePath.includes("..") || relativePath.startsWith("/")) {
      throw new Error(`Potentially malicious path in backup: ${relativePath}`);
    }

    if (relativePath === "manifest.json") {
      manifestJsonFile = file;
    } else if (relativePath === "manifest.txt") {
      // allowed informative file
    } else if (relativePath.startsWith("metadata/")) {
      const name = relativePath.slice("metadata/".length);
      if (name.endsWith(".bin")) {
        metaByStem.set(name.slice(0, -4), { kind: "bin", file });
      } else if (name.endsWith(".json")) {
        const stem = name.slice(0, -5);
        if (!metaByStem.has(stem)) {
          metaByStem.set(stem, { kind: "json", file });
        }
      }
    } else if (relativePath.startsWith("content/")) {
      const fileName = relativePath.slice("content/".length);
      contentFiles.set(fileName, file);
    }
  });

  if (totalEntries === 0) {
    throw new Error("The selected archive contains no ClipMax backup entries.");
  }

  let manifestExpiries: Record<string, number> = {};
  if (manifestJsonFile) {
    try {
      const manifestText = await (manifestJsonFile as JSZip.JSZipObject).async("string");
      totalUnpackedBytes += utf8ByteLength(manifestText);
      const parsed = JSON.parse(manifestText);
      if (parsed && typeof parsed.expiries === "object" && parsed.expiries !== null) {
        manifestExpiries = parsed.expiries;
      }
    } catch {
      warnings.push("Skipped unreadable manifest.json");
    }
  }

  if (metaByStem.size === 0 && !manifestJsonFile) {
    throw new Error("No valid ClipMax metadata entries were found in this archive.");
  }

  for (const [, entry] of metaByStem.entries()) {
    let metaObj: ParsedMetaEntry;
    try {
      if (entry.kind === "bin") {
        const bytes = await entry.file.async("uint8array");
        totalUnpackedBytes += bytes.byteLength;
        if (totalUnpackedBytes > MAX_BACKUP_BYTES) {
          throw new Error("Backup exceeds ClipMax's 128 MiB restore limit.");
        }
        metaObj = parseNativeBinaryMeta(bytes);
      } else {
        const metaText = await entry.file.async("string");
        totalUnpackedBytes += utf8ByteLength(metaText);
        if (totalUnpackedBytes > MAX_BACKUP_BYTES) {
          throw new Error("Backup exceeds ClipMax's 128 MiB restore limit.");
        }
        metaObj = JSON.parse(metaText);
      }
    } catch (e: any) {
      if (e?.message?.includes("128 MiB")) throw e;
      warnings.push(`Skipped malformed metadata file: ${entry.file.name}`);
      continue;
    }

    const contentFileName = metaObj.contentFile || `${metaObj.id}.txt`;
    const contentZipEntry =
      contentFiles.get(contentFileName) || contentFiles.get(`${metaObj.id}.txt`);

    if (!contentZipEntry) {
      warnings.push(`Skipped item missing content: ${metaObj.title || metaObj.id}`);
      continue;
    }

    const content = await contentZipEntry.async("string");
    const byteLen = utf8ByteLength(content);
    totalUnpackedBytes += byteLen;
    if (totalUnpackedBytes > MAX_BACKUP_BYTES) {
      throw new Error("Backup exceeds ClipMax's 128 MiB restore limit.");
    }

    if (byteLen > MAX_ITEM_BYTES) {
      warnings.push(`Item ${metaObj.title} exceeded 16 MiB limit and was skipped.`);
      continue;
    }

    const idExists = existingMap.has(metaObj.id);
    const finalId = idExists
      ? `restored-${Date.now().toString(36)}-${Math.random().toString(36).substring(2, 7)}`
      : metaObj.id || `restored-${Date.now().toString(36)}`;

    const finalTitle = idExists
      ? `${metaObj.title || "Untitled"} (restored)`.slice(0, 200)
      : (metaObj.title || "Untitled").slice(0, 200);

    const isExpiryLocked = Boolean(metaObj.isExpiryLocked);
    const resolvedExpiry =
      metaObj.expiresAt ?? manifestExpiries[metaObj.id] ?? null;

    const restoredItem: ClipItem = {
      id: finalId,
      title: finalTitle,
      content,
      createdAt: metaObj.createdAt || Date.now(),
      modifiedAt: metaObj.modifiedAt || Date.now(),
      characterCount: content.length,
      sizeBytes: byteLen,
      pinned: Boolean(metaObj.pinned),
      isExpiryLocked,
      expiresAt:
        isExpiryLocked || Boolean(metaObj.pinned) ? null : resolvedExpiry,
      contentFile: `${finalId}.txt`,
    };

    restoredItems.push(restoredItem);
  }

  // Merge restored items with existing items
  const merged = [...existingItems];
  for (const item of restoredItems) {
    const idx = merged.findIndex((x) => x.id === item.id);
    if (idx >= 0) {
      merged[idx] = item;
    } else {
      merged.unshift(item);
    }
  }

  return {
    restoredCount: restoredItems.length,
    items: merged,
    warnings,
  };
}

export type BrowserSaveResult = {
  status: "saved" | "cancelled";
  bytesWritten: number;
  filename: string;
};

/**
 * Saves a Blob cleanly in browser environments: prefers the File System Access API
 * (`showSaveFilePicker`) when supported so destination choice and cancellation are
 * reported accurately, and otherwise triggers a standard anchor download.
 */
export async function downloadFile(
  blob: Blob,
  filename: string
): Promise<BrowserSaveResult> {
  if (!blob) {
    throw new Error("No file data generated.");
  }
  const picker =
    typeof window !== "undefined"
      ? (window as unknown as { showSaveFilePicker?: (opts: unknown) => Promise<any> })
          .showSaveFilePicker
      : undefined;

  if (typeof picker === "function") {
    try {
      const ext = filename.endsWith(".zip") ? ".zip" : ".txt";
      const mime = ext === ".zip" ? "application/zip" : "text/plain";
      const handle = await picker({
        suggestedName: filename,
        types: [
          {
            description: ext === ".zip" ? "ClipMax ZIP Backup" : "Plain Text File",
            accept: { [mime]: [ext] },
          },
        ],
      });
      const writable = await handle.createWritable();
      await writable.write(blob);
      await writable.close();
      return {
        status: "saved",
        bytesWritten: blob.size,
        filename: handle.name || filename,
      };
    } catch (err: any) {
      if (err?.name === "AbortError") {
        return { status: "cancelled", bytesWritten: 0, filename };
      }
      throw err;
    }
  }

  const url = URL.createObjectURL(blob);
  const a = document.createElement("a");
  a.href = url;
  a.download = filename;
  a.style.display = "none";
  document.body.appendChild(a);
  a.click();
  setTimeout(() => {
    if (a.parentNode) a.parentNode.removeChild(a);
    URL.revokeObjectURL(url);
  }, 1000);
  return {
    status: "saved",
    bytesWritten: blob.size,
    filename,
  };
}
