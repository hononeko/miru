import { toastsStore } from './toasts.svelte';

/** How long a stream may stay active after its termination was accepted before it counts as still playing. */
export const TERMINATION_OVERDUE_MS = 60_000;
/** How long a brief confirmation stays visible after a terminated stream finishes stopping. */
export const TERMINATION_COMPLETED_MS = 4_500;

export interface PendingTermination {
	key: string;
	label: string;
	reason: string;
	overdue: boolean;
	dismissed: boolean;
}

export interface CompletedTermination {
	key: string;
	label: string;
}

export interface TerminationTrackerOptions {
	onCompleted?: (key: string, label: string) => void;
	onOverdue?: (key: string, label: string) => void;
}

/**
 * Follows streams from the accepted termination until they stop. Plex only tells the viewer's app to stop when the app
 * next reports its progress, so an accepted termination is not yet a stopped stream.
 */
export class TerminationTracker {
	items = $state<PendingTermination[]>([]);
	completedNotices = $state<CompletedTermination[]>([]);
	private timers = new Map<string, ReturnType<typeof setTimeout>>();
	private completedTimers = new Map<string, ReturnType<typeof setTimeout>>();
	private readonly onCompleted?: (key: string, label: string) => void;
	private readonly onOverdue?: (key: string, label: string) => void;

	constructor(options: TerminationTrackerOptions = {}) {
		this.onCompleted = options.onCompleted;
		this.onOverdue = options.onOverdue;
	}

	get notices(): PendingTermination[] {
		return this.items.filter((item) => !item.dismissed);
	}

	getNotice(key: string): { overdue: boolean; reason: string } | null {
		const item = this.items.find((entry) => entry.key === key);
		return item ? { overdue: item.overdue, reason: item.reason } : null;
	}

	isTerminating(key: string): boolean {
		return this.items.some((item) => item.key === key && !item.overdue);
	}

	start(key: string, label: string, reason: string): void {
		this.dismissCompleted(key);
		this.remove(key);
		this.items = [...this.items, { key, label, reason, overdue: false, dismissed: false }];
		this.timers.set(
			key,
			setTimeout(() => {
				this.update(key, { overdue: true, dismissed: false });
				this.onOverdue?.(key, label);
			}, TERMINATION_OVERDUE_MS)
		);
	}

	/** Forgets the streams that are no longer active and records a brief stopped confirmation. */
	sync(activeKeys: Set<string>): void {
		for (const item of this.items.filter((entry) => !activeKeys.has(entry.key))) {
			this.remove(item.key);
			this.recordCompleted(item.key, item.label);
		}
	}

	dismiss(key: string): void {
		this.update(key, { dismissed: true });
	}

	dismissCompleted(key: string): void {
		clearTimeout(this.completedTimers.get(key));
		this.completedTimers.delete(key);
		if (this.completedNotices.some((item) => item.key === key)) {
			this.completedNotices = this.completedNotices.filter((item) => item.key !== key);
		}
	}

	dispose(): void {
		for (const { key } of [...this.items]) {
			this.remove(key);
		}
		for (const { key } of [...this.completedNotices]) {
			this.dismissCompleted(key);
		}
	}

	private recordCompleted(key: string, label: string): void {
		this.dismissCompleted(key);
		this.completedNotices = [...this.completedNotices, { key, label }];
		this.completedTimers.set(
			key,
			setTimeout(() => this.dismissCompleted(key), TERMINATION_COMPLETED_MS)
		);
		this.onCompleted?.(key, label);
	}

	private update(key: string, changes: Partial<PendingTermination>): void {
		this.items = this.items.map((item) => (item.key === key ? { ...item, ...changes } : item));
	}

	private remove(key: string): void {
		clearTimeout(this.timers.get(key));
		this.timers.delete(key);
		if (this.items.some((item) => item.key === key)) {
			this.items = this.items.filter((item) => item.key !== key);
		}
	}
}

/** Persistent session-scoped termination tracker cleared via `resetSessionStores()`. */
export const terminationsStore = new TerminationTracker({
	onCompleted: (key, label) => {
		toastsStore.push({
			tone: 'success',
			title: 'Stream stopped',
			detail: label,
			dedupeKey: `termination:${key}`,
			inlineScope: 'live:terminations',
			action: { label: 'View Live', href: '/' },
			notifyInBackground: false
		});
	},
	onOverdue: (key, label) => {
		toastsStore.push({
			tone: 'warning',
			title: 'Stream still playing',
			detail: `${label} did not stop within 60s.`,
			dedupeKey: `termination:${key}`,
			inlineScope: 'live:terminations',
			action: { label: 'View Live', href: '/' },
			notifyInBackground: true
		});
	}
});
