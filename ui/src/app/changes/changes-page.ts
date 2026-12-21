import {
  ChangeDetectionStrategy,
  Component,
  ElementRef,
  OnInit,
  inject,
  signal,
  viewChild,
} from '@angular/core';
import { FormsModule } from '@angular/forms';
import { ChangedFile, ChangesApi, FileDiff } from './changes-api';
import {
  MonacoLoadError,
  monaco,
  monacoHandles,
  loadMonaco,
  queueRender,
} from './monaco';

@Component({
  selector: 'app-changes-page',
  imports: [FormsModule],
  changeDetection: ChangeDetectionStrategy.OnPush,
  templateUrl: './changes-page.html',
  styles: [
    `
      #diff {
        height: 70vh;
        min-height: 24rem;
        border: 1px solid #e5e7eb;
        border-radius: 0.375rem;
      }
    `,
  ],
})
export class ChangesPage implements OnInit {
  private readonly api = inject(ChangesApi);

  readonly apiToken = signal('');
  readonly files = signal<ChangedFile[]>([]);
  readonly selected = signal('');
  readonly diff = signal<FileDiff | null>(null);
  readonly error = signal('');
  readonly sideBySide = signal(true);

  private monacoReady = false;

  /** The container Monaco renders into; always in the DOM, hidden while no diff is open. */
  private readonly diffHost = viewChild<ElementRef<HTMLElement>>('diffHost');

  ngOnInit(): void {
    this.apiToken.set(this.api.readToken());
    // The AMD loader is asynchronous; load Monaco while the list is fetched.
    void this.loadList();
    loadMonaco().then(
      () => {
        this.monacoReady = true;
        const diff = this.diff();
        if (diff) {
          void this.scheduleRender(diff);
        }
      },
      (e: unknown) => {
        const detail =
          e instanceof MonacoLoadError ? e.message : (e instanceof Error ? e.message : String(e));
        this.error.set(
          e instanceof MonacoLoadError && e.scriptFailed
            ? 'Could not load the Monaco editor (the CDN script did not load). ' +
                'The diff cannot be shown.'
            : 'Could not load the Monaco editor: ' + detail + '.',
        );
      },
    );
  }

  saveApiToken(): void {
    const token = (this.apiToken() || '').trim();
    this.apiToken.set(token);
    this.api.writeToken(token);
    void this.loadList();
  }

  async loadList(): Promise<void> {
    this.error.set('');
    try {
      const files = await this.api.list();
      this.files.set(files);
      if (this.selected() && !files.some((f) => f.path === this.selected())) {
        this.selected.set('');
        this.diff.set(null);
      }
    } catch (e) {
      this.error.set('Could not load the changes: ' + message(e));
    }
  }

  async open(path: string): Promise<void> {
    this.selected.set(path);
    this.error.set('');
    try {
      const diff = await this.api.diff(path);
      this.diff.set(diff);
      await this.scheduleRender(diff);
    } catch (e) {
      this.diff.set(null);
      this.error.set('Could not load the diff: ' + message(e));
    }
  }

  toggleSideBySide(): void {
    this.sideBySide.update((v) => !v);
    this.renderDiff();
  }

  async accept(path: string): Promise<void> {
    if (!path) return;
    await this.post('accept', path);
  }

  async reset(path: string): Promise<void> {
    if (!path) return;
    await this.post('reset', path);
  }

  private async post(action: 'accept' | 'reset', path: string): Promise<void> {
    this.error.set('');
    try {
      if (action === 'accept') {
        await this.api.accept(path);
      } else {
        await this.api.reset(path);
      }
      await this.loadList();
      if (this.selected() === path) {
        this.selected.set('');
        this.diff.set(null);
      }
    } catch (e) {
      this.error.set('Could not ' + action + ' ' + path + ': ' + message(e));
    }
  }

  /**
   * Queues a render of the given diff. Both open() and the Monaco loader callback go
   * through here, so neither builds the editor while #diff is still display:none, and
   * two quick clicks render in the order clicked.
   */
  private scheduleRender(diff: FileDiff): Promise<void> {
    return queueRender(() => this.renderWhenReady(diff));
  }

  private async renderWhenReady(diff: FileDiff): Promise<void> {
    if (!diff || !this.monacoReady || !monaco()) return;
    await this.whenDiffVisible();
    if (!this.monacoReady || !monaco()) return;
    this.renderDiff(diff);
  }

  /**
   * Resolves once #diff is really on screen. The container is hidden until a diff is
   * open, and creating the editor before it is shown measures it as 0x0.
   */
  private whenDiffVisible(): Promise<void> {
    const el = this.diffHost()?.nativeElement;
    const shown = () => !!el && window.getComputedStyle(el).display !== 'none';
    if (shown()) return Promise.resolve();
    return new Promise((resolve) => {
      const deadline = Date.now() + 2000;
      let done = false;
      let timer: ReturnType<typeof setInterval> | null = null;
      const finish = () => {
        if (done) return;
        done = true;
        if (timer !== null) clearInterval(timer);
        resolve();
      };
      const check = () => {
        if (shown() || Date.now() > deadline) finish();
        return done;
      };
      // requestAnimationFrame is paused while the tab is hidden, so a timer polls as
      // well; whichever sees the element first wins.
      timer = setInterval(check, 50);
      const frame = () => {
        if (!check()) requestAnimationFrame(frame);
      };
      requestAnimationFrame(frame);
    });
  }

  private renderDiff(diff?: FileDiff): void {
    const d = diff ?? this.diff();
    const monacoApi = monaco();
    const el = this.diffHost()?.nativeElement;
    if (!d || !this.monacoReady || !monacoApi || !el) return;
    if (!monacoHandles.editor) {
      monacoHandles.editor = monacoApi.editor.createDiffEditor(el, {
        readOnly: true,
        renderSideBySide: this.sideBySide(),
        automaticLayout: true,
        originalEditable: false,
        renderOverviewRuler: false,
        ignoreTrimWhitespace: false,
      });
    } else {
      monacoHandles.editor.updateOptions({ renderSideBySide: this.sideBySide() });
    }
    monacoHandles.originalModel?.dispose();
    monacoHandles.modifiedModel?.dispose();
    const language = d.language || 'plaintext';
    monacoHandles.originalModel = monacoApi.editor.createModel(d.original, language);
    monacoHandles.modifiedModel = monacoApi.editor.createModel(d.modified, language);
    monacoHandles.editor.setModel({
      original: monacoHandles.originalModel,
      modified: monacoHandles.modifiedModel,
    });
  }

  statusLabel(status: string): string {
    switch (status) {
      case 'added':
        return 'added by the assistant';
      case 'modified':
        return 'modified';
      case 'deleted':
        return 'deleted';
      case 'unchanged':
        return 'unchanged';
      default:
        return status;
    }
  }

  statusClass(status: string): string {
    switch (status) {
      case 'added':
        return 'text-green-700';
      case 'modified':
        return 'text-amber-700';
      case 'deleted':
        return 'text-red-700';
      default:
        return 'text-gray-400';
    }
  }

  /** The captured timestamp without the ISO markers, e.g. `2026-01-02 03:04:05`. */
  capturedAt(file: ChangedFile): string {
    return (file.capturedAt || '').replace('T', ' ').slice(0, 19);
  }
}

function message(e: unknown): string {
  return e instanceof Error ? e.message : String(e);
}
