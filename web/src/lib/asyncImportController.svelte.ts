import { onDestroy } from 'svelte';

/**
 * Shared state and abort-lifecycle helper for async import / reconciliation panels.
 * Manages `submitting`, `activeJobId`, `activeRunDryRun`, `error`, `cancelledNotice`, and
 * `AbortController` teardown on component destroy.
 */
export class AsyncImportController {
	submitting = $state(false);
	activeJobId = $state<string | null>(null);
	activeRunDryRun = $state<boolean | null>(null);
	error = $state<string | null>(null);
	cancelledNotice = $state<string | null>(null);

	private abortController: AbortController | null = null;
	private isDestroyed = false;

	constructor() {
		onDestroy(() => {
			this.isDestroyed = true;
			this.abortController?.abort();
			this.abortController = null;
		});
	}

	get destroyed(): boolean {
		return this.isDestroyed;
	}

	get signal(): AbortSignal | undefined {
		return this.abortController?.signal;
	}

	beginRun(dryRun: boolean | null = null): AbortController {
		this.abortController?.abort();
		const controller = new AbortController();
		this.abortController = controller;
		this.submitting = true;
		this.activeJobId = null;
		this.activeRunDryRun = dryRun;
		this.error = null;
		this.cancelledNotice = null;
		return controller;
	}

	abort(): void {
		this.abortController?.abort();
	}

	finishRun(controller?: AbortController): void {
		if (controller && this.abortController !== controller) return;
		this.abortController = null;
		this.activeJobId = null;
		this.submitting = false;
		this.activeRunDryRun = null;
	}
}
