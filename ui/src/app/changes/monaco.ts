/**
 * The Monaco diff editor for the changes page: the AMD loader (pinned to 0.52.2, the
 * last version whose AMD loader is also published as a WebJar) and the handles of the
 * editor and its models.
 *
 * The handles live here, outside the component, for the same reason the Alpine page
 * kept them out of its reactive data: the editor is created and reused across files
 * and nothing of it belongs in change detection.
 */
import { loadScript } from '../llm-log/browser';

/** Monaco, pinned to 0.52.2 (see the note above). */
export const MONACO_LOADER_URL =
  'https://cdn.jsdelivr.net/npm/monaco-editor@0.52.2/min/vs/loader.js';
const MONACO_VS_PATH = 'https://cdn.jsdelivr.net/npm/monaco-editor@0.52.2/min/vs';

export interface MonacoModel {
  dispose(): void;
}

export interface MonacoDiffEditor {
  updateOptions(options: Record<string, unknown>): void;
  setModel(model: { original: MonacoModel; modified: MonacoModel }): void;
  /** Scrolls to the first change (IDiffEditor, since Monaco 0.43). */
  revealFirstDiff?(): void;
  /** Fires once the diff for the current models has been computed. */
  onDidUpdateDiff?(listener: () => void): { dispose(): void };
  dispose(): void;
}

export interface MonacoApi {
  editor: {
    createDiffEditor(el: HTMLElement, options: Record<string, unknown>): MonacoDiffEditor;
    createModel(value: string, language: string): MonacoModel;
  };
}

/** Editor and models of the last rendered file; the editor is reused across files. */
export const monacoHandles: {
  editor: MonacoDiffEditor | null;
  originalModel: MonacoModel | null;
  modifiedModel: MonacoModel | null;
} = { editor: null, originalModel: null, modifiedModel: null };

/**
 * Set while a freshly set model waits for its diff to be computed, so the editor can
 * then scroll to the first change.
 */
let revealPending = false;

function revealFirstDiffNow(): void {
  if (!revealPending) return;
  revealPending = false;
  monacoHandles.editor?.revealFirstDiff?.();
}

/**
 * Scrolls the diff editor to the first change. Monaco computes the diff of newly set
 * models asynchronously, so the scroll waits for `onDidUpdateDiff`; the timer covers
 * an editor that does not fire that event.
 */
export function revealFirstDiff(): void {
  revealPending = true;
  setTimeout(() => revealFirstDiffNow(), 400);
}

/** Wires the diff-computed event of a freshly created editor to the pending scroll. */
export function watchDiffUpdates(editor: MonacoDiffEditor): void {
  editor.onDidUpdateDiff?.(() => revealFirstDiffNow());
}

/**
 * Renders are queued so two quick clicks cannot interleave: each one waits for the
 * diff container to be shown and then builds its own diff, in the order it was asked for.
 */
let renderChain: Promise<void> = Promise.resolve();

export function queueRender(render: () => Promise<void>): Promise<void> {
  renderChain = renderChain.then(render).catch(() => {});
  return renderChain;
}

/** Thrown when Monaco cannot be loaded; `scriptFailed` marks the CDN script itself. */
export class MonacoLoadError extends Error {
  constructor(
    message: string,
    readonly scriptFailed: boolean,
  ) {
    super(message);
    this.name = 'MonacoLoadError';
  }
}

interface AmdRequire {
  (deps: string[], onLoad: () => void, onError: (err: unknown) => void): void;
  config(config: { paths: Record<string, string> }): void;
}

let loading: Promise<void> | null = null;

/** Loads the Monaco AMD loader and the editor module once. */
export function loadMonaco(): Promise<void> {
  if (loading) {
    return loading;
  }
  loading = (async () => {
    try {
      await loadScript(MONACO_LOADER_URL);
    } catch {
      throw new MonacoLoadError('the CDN script did not load', true);
    }
    const req = (window as unknown as { require?: AmdRequire }).require;
    if (!req) {
      throw new MonacoLoadError('the CDN script did not load', true);
    }
    req.config({ paths: { vs: MONACO_VS_PATH } });
    await new Promise<void>((resolve, reject) => {
      req(
        ['vs/editor/editor.main'],
        () => resolve(),
        (err) =>
          reject(
            new MonacoLoadError(
              (err as { message?: string } | null)?.message || 'the module request failed',
              false,
            ),
          ),
      );
    });
    if (!monaco()) {
      throw new MonacoLoadError('the module did not define window.monaco', false);
    }
  })();
  return loading;
}

export function monaco(): MonacoApi | null {
  return (window as unknown as { monaco?: MonacoApi }).monaco ?? null;
}
