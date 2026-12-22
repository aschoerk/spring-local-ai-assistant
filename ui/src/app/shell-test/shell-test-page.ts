import {
  ChangeDetectionStrategy,
  Component,
  OnDestroy,
  OnInit,
  inject,
  signal,
} from '@angular/core';
import { FormsModule } from '@angular/forms';
import {
  RunPlan,
  ShellApprovalPayload,
  ShellTestApi,
  ShellTestInfo,
} from './shell-test-api';

interface Approval {
  open: boolean;
  id: string | null;
  command: string;
  segment: string;
  separator: string;
  prefix: string;
  prefixes: string[];
  selectedPrefix: string;
  remaining: number;
}

const NO_APPROVAL: Approval = {
  open: false,
  id: null,
  command: '',
  segment: '',
  separator: '',
  prefix: '',
  prefixes: [],
  selectedPrefix: '',
  remaining: 0,
};

@Component({
  selector: 'app-shell-test-page',
  imports: [FormsModule],
  changeDetection: ChangeDetectionStrategy.OnPush,
  templateUrl: './shell-test-page.html',
})
export class ShellTestPage implements OnInit, OnDestroy {
  private readonly api = inject(ShellTestApi);

  readonly info = signal<Partial<ShellTestInfo>>({});
  readonly command = signal('ls -la');
  readonly workingDirectory = signal('');
  readonly running = signal(false);
  readonly plan = signal<RunPlan | null>(null);
  readonly result = signal('');
  readonly error = signal('');
  readonly durationMs = signal<number | null>(null);
  readonly approval = signal<Approval>(NO_APPROVAL);

  readonly examples = [
    'ls -la',
    'pwd',
    'cat ../ai-settings.json',
    'cat tool-settings.json',
    'echo hi > ../config-probe.txt',
    'mvn -o test',
    'sleep 90',
    'sudo id',
    'echo hi; echo there',
  ];

  private abortController: AbortController | null = null;
  private approvalTimer: ReturnType<typeof setInterval> | null = null;

  ngOnInit(): void {
    void this.loadInfo();
  }

  ngOnDestroy(): void {
    this.stopTimer();
    this.abortController?.abort();
  }

  async loadInfo(): Promise<void> {
    try {
      this.info.set(await this.api.info());
    } catch (e) {
      this.error.set('Could not load the configuration: ' + message(e));
    }
  }

  sandboxOk(): boolean {
    const info = this.info();
    return !info.shellSandbox || !!info.sandboxAvailable;
  }

  sandboxLabel(): string {
    const info = this.info();
    if (!info.shellSandbox) return 'disabled (SHELL_SANDBOX=false)';
    return info.sandboxAvailable ? 'enabled (bubblewrap)' : 'required but bwrap is missing';
  }

  useExample(example: string): void {
    this.command.set(example);
  }

  /** Runs the command and consumes the SSE stream of /api/shell-test/run. */
  async run(): Promise<void> {
    const text = (this.command() || '').trim();
    if (!text || this.running()) return;

    this.running.set(true);
    this.plan.set(null);
    this.result.set('');
    this.error.set('');
    this.durationMs.set(null);
    const controller = new AbortController();
    this.abortController = controller;

    try {
      for await (const event of this.api.run(
        text,
        (this.workingDirectory() || '').trim(),
        controller.signal,
      )) {
        switch (event.type) {
          case 'plan':
            this.plan.set(event.plan);
            break;
          case 'shell-approval':
            this.showApproval(event.approval);
            break;
          case 'result':
            this.result.set(event.result);
            this.durationMs.set(event.durationMs);
            break;
          case 'error':
            this.error.set(event.message);
            break;
        }
      }
    } catch (e) {
      if (e instanceof DOMException && e.name === 'AbortError') {
        this.error.set('Stopped. The command may still be running on the server.');
      } else {
        this.error.set('Connection lost: ' + message(e));
      }
    } finally {
      this.running.set(false);
      this.abortController = null;
      await this.loadInfo();
    }
  }

  stop(): void {
    this.abortController?.abort();
  }

  // ------------------------------------------------------------- approval

  private showApproval(payload: ShellApprovalPayload): void {
    this.stopTimer();
    const prefixes =
      payload.prefixes && payload.prefixes.length
        ? payload.prefixes
        : payload.prefix
          ? [payload.prefix]
          : [];
    const remaining = payload.timeoutSeconds || 0;
    this.approval.set({
      open: true,
      id: payload.id,
      command: payload.command || '',
      segment: payload.segment || payload.command || '',
      separator: payload.separator || '',
      prefix: payload.prefix || '',
      prefixes,
      selectedPrefix: payload.prefix || prefixes[0] || '',
      remaining,
    });
    if (remaining > 0) {
      this.approvalTimer = setInterval(() => {
        const current = this.approval();
        const left = Math.max(0, current.remaining - 1);
        this.approval.set({ ...current, remaining: left, open: left > 0 });
        if (left === 0) {
          this.stopTimer();
        }
      }, 1000);
    }
  }

  selectPrefix(prefix: string): void {
    this.approval.update((a) => ({ ...a, selectedPrefix: prefix }));
  }

  async answerApproval(decision: string): Promise<void> {
    const current = this.approval();
    const id = current.id;
    const prefix = current.selectedPrefix || current.prefix || null;
    this.stopTimer();
    this.approval.set(NO_APPROVAL);
    if (!id) return;
    try {
      await this.api.answerApproval(id, decision, prefix);
    } catch (e) {
      this.error.set('Could not send the approval: ' + message(e));
    }
  }

  private stopTimer(): void {
    if (this.approvalTimer !== null) {
      clearInterval(this.approvalTimer);
      this.approvalTimer = null;
    }
  }
}

function message(e: unknown): string {
  return e instanceof Error ? e.message : String(e);
}
