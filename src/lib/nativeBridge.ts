import { ClipItem, Retention } from "./types";

export interface ClipMaxNativeBridge {
  isNative(): boolean;
  getItems(): string;
  getItem(id: string): string;
  saveItem(title: string, content: string, pinned: boolean): string;
  updateItem(id: string, title: string, content: string, pinned: boolean): string;
  deleteItem(id: string): boolean;
  setPinned(id: string, pinned: boolean): string;
  setExpiryLocked?(id: string, locked: boolean): string;
  syncItems(jsonArrayString: string): boolean;
  clearAllItems(): boolean;
  copyToClipboard(text: string): boolean;
  shareText(text: string, title: string): boolean;
  openImeSettings(): void;
  showImePicker(): void;
  getRetention(): string;
  setRetention(retention: string): void;
  getCustomRetentionDuration?(): number;
  getCustomRetentionUnit?(): string;
  setCustomRetention?(duration: number, unit: string): void;
  getCaptureEnabled(): boolean;
  setCaptureEnabled(enabled: boolean): void;
  setTheme(theme: string): void;
  getTheme(): string;
  getAppUiLocale?(): string;
  setAppUiLocale?(locale: string): void;
  getKeyboardLanguage?(): string;
  setKeyboardLanguage?(language: string): void;
  isSystemNightMode(): boolean;
  getOnboardingState?(): string;
  advanceOnboardingFromIntro?(): string;
  returnOnboardingToIntro?(): string;
  completeOnboarding?(): string;
  isClipMaxImeEnabled?(): boolean;
  isClipMaxImeSelected?(): boolean;
  areAnimationsReduced?(): boolean;
  openExternalUrl?(url: string): boolean;
  startBackupZipExport?(suggestedFilename: string): boolean;
  startClipTextExport?(itemId: string, suggestedFilename: string): boolean;
  startBackupRestore?(): boolean;
}

export type SafOperation = "backup_zip" | "export_txt" | "restore";

export type SafResultDetail = {
  op: SafOperation;
  status: "success" | "cancelled" | "error";
  errorCode?: string;
  errorMessage?: string;
  filename?: string;
  itemCount?: number;
  verifiedItems?: number;
  totalContentBytes?: number;
  bytesWritten?: number;
  restoredCount?: number;
  skippedCount?: number;
  warnings?: string[];
};

declare global {
  interface Window {
    ClipMaxNative?: ClipMaxNativeBridge;
  }
}

/** Check if running inside the native Android WebView with ClipStore bridge */
export function isNativeAndroid(): boolean {
  try {
    return typeof window !== "undefined" && Boolean(window.ClipMaxNative?.isNative?.());
  } catch {
    return false;
  }
}

export function subscribeSafResult(
  op: SafOperation | SafOperation[],
  handler: (detail: SafResultDetail) => void
): () => void {
  const ops = Array.isArray(op) ? op : [op];
  const listener = (e: Event) => {
    const detail = (e as CustomEvent<SafResultDetail>).detail;
    if (detail && ops.includes(detail.op)) {
      handler(detail);
    }
  };
  window.addEventListener("clipmax:safResult", listener);
  return () => window.removeEventListener("clipmax:safResult", listener);
}

/** Helper to safely invoke native clipboard copy */
export function nativeCopy(text: string): boolean {
  if (isNativeAndroid() && window.ClipMaxNative?.copyToClipboard) {
    try {
      return window.ClipMaxNative.copyToClipboard(text);
    } catch (e) {
      console.warn("Native copy failed, falling back to navigator.clipboard", e);
    }
  }
  if (typeof navigator !== "undefined" && navigator.clipboard?.writeText) {
    navigator.clipboard.writeText(text).catch(() => {});
    return true;
  }
  return false;
}

/** Helper to safely invoke native Android share sheet */
export function nativeShare(text: string, title: string = "ClipMax"): boolean {
  if (isNativeAndroid() && window.ClipMaxNative?.shareText) {
    try {
      return window.ClipMaxNative.shareText(text, title);
    } catch (e) {
      console.warn("Native share failed", e);
    }
  }
  if (typeof navigator !== "undefined" && navigator.share) {
    navigator.share({ title, text }).catch(() => {});
    return true;
  }
  return false;
}

/** Open an http/https URL in Android's default browser when inside the native WebView */
export function nativeOpenExternalUrl(url: string): boolean {
  if (isNativeAndroid() && window.ClipMaxNative?.openExternalUrl) {
    try {
      return Boolean(window.ClipMaxNative.openExternalUrl(url));
    } catch (e) {
      console.warn("Native openExternalUrl failed", e);
    }
  }
  return false;
}
