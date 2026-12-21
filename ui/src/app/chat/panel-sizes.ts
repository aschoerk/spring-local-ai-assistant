/**
 * Sizes of the resizable areas of the chat page, kept in localStorage so a reload
 * comes back with the layout the user dragged out.
 *
 * One JSON object under one key: the panels are independent, but a single entry is
 * easy to inspect and to clear.
 */
export type PanelKey = 'sidebar' | 'thread' | 'input';

export interface PanelSize {
  w?: number;
  h?: number;
}

export type PanelSizes = Partial<Record<PanelKey, PanelSize>>;

const STORAGE_KEY = 'chatPanelSizes';

/** A stored value outside this range is a broken entry, not a size. */
const MIN_PX = 40;
const MAX_PX = 4096;

const KEYS: PanelKey[] = ['sidebar', 'thread', 'input'];

function px(value: unknown): number | undefined {
  const n = Number(value);
  if (!Number.isFinite(n) || n < MIN_PX || n > MAX_PX) return undefined;
  return Math.round(n);
}

/** Reads the stored sizes; a missing or broken entry yields an empty object. */
export function loadPanelSizes(): PanelSizes {
  let raw: string | null = null;
  try {
    raw = localStorage.getItem(STORAGE_KEY);
  } catch {
    return {};
  }
  if (!raw) return {};
  let parsed: unknown;
  try {
    parsed = JSON.parse(raw);
  } catch {
    return {};
  }
  if (!parsed || typeof parsed !== 'object') return {};
  const stored = parsed as Record<string, unknown>;
  const out: PanelSizes = {};
  for (const key of KEYS) {
    const entry = stored[key];
    if (!entry || typeof entry !== 'object') continue;
    const w = px((entry as Record<string, unknown>)['w']);
    const h = px((entry as Record<string, unknown>)['h']);
    if (w !== undefined || h !== undefined) {
      out[key] = { ...(w !== undefined ? { w } : {}), ...(h !== undefined ? { h } : {}) };
    }
  }
  return out;
}

/** Stores one panel's size and keeps the others. */
export function savePanelSize(key: PanelKey, size: PanelSize): void {
  const all = loadPanelSizes();
  const w = px(size.w);
  const h = px(size.h);
  const next: PanelSize = {};
  if (w !== undefined) next.w = w;
  if (h !== undefined) next.h = h;
  if (next.w === undefined && next.h === undefined) {
    delete all[key];
  } else {
    all[key] = next;
  }
  try {
    localStorage.setItem(STORAGE_KEY, JSON.stringify(all));
  } catch {
    // A full or blocked localStorage must not break the page.
  }
}
