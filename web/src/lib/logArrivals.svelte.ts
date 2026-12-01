export const DEFAULT_LOG_ARRIVAL_CLEAR_MS = 950;

export interface LogArrivalsTrackerOptions {
	/** Duration in milliseconds before arrival and update highlights auto-clear (default 950). */
	clearAfterMs?: number;
}

export interface CommitLogArrivalsOptions<T> {
	/** Scope identifier (e.g. active filter combination); changing scope resets baseline silently. */
	scopeKey: string;
	/** Zero-based page offset; arrivals only animate on page 1 (`offset === 0`). */
	offset: number;
	/** Extracts a stable unique identifier for each log row. */
	getId: (item: T) => string;
	/** Optional state fingerprint (e.g. `${status}:${attemptCount}`) for in-place update detection on any page. */
	getFingerprint?: (item: T) => string;
	/** Must be true to animate arrivals/updates (e.g. explicit Refresh, Send Test, or realtime push). */
	animate?: boolean;
	/**
	 * Optional explicit arrival allowlist when jumping back to `offset === 0` (e.g. Send Test from page 2+),
	 * ensuring only the explicitly created entry animates instead of flashing existing page-1 rows.
	 */
	explicitArrivedIds?: ReadonlyArray<string>;
}

export interface LogArrivalsCommitResult {
	arrivedIds: ReadonlySet<string>;
	updatedIds: ReadonlySet<string>;
}

interface Baseline {
	scopeKey: string;
	offset: number;
	seenIds: ReadonlySet<string>;
	fingerprints: ReadonlyMap<string, string>;
}

/**
 * Reusable Svelte 5 runes tracker for newly arrived and in-place updated event log rows.
 *
 * Designed for both explicit user refreshes / actions and future realtime/SSE event pushes
 * while guaranteeing zero false-positive animations on initial load, route-cache hydration,
 * filter/scope changes, pagination, or target deletions.
 */
export class LogArrivalsTracker {
	private readonly clearAfterMs: number;
	private baseline: Baseline | null = null;
	private clearTimer: ReturnType<typeof setTimeout> | null = null;

	private _arrivedIds = $state<ReadonlySet<string>>(new Set());
	private _arrivedOrder = $state<ReadonlyMap<string, number>>(new Map());
	private _updatedIds = $state<ReadonlySet<string>>(new Set());

	constructor(options: LogArrivalsTrackerOptions = {}) {
		this.clearAfterMs = options.clearAfterMs ?? DEFAULT_LOG_ARRIVAL_CLEAR_MS;
	}

	get arrivedIds(): ReadonlySet<string> {
		return this._arrivedIds;
	}

	get updatedIds(): ReadonlySet<string> {
		return this._updatedIds;
	}

	get hasArrivals(): boolean {
		return this._arrivedIds.size > 0;
	}

	get hasUpdates(): boolean {
		return this._updatedIds.size > 0;
	}

	/** Returns the 0-based order of a newly arrived row for capped batch staggering, or -1 if not arrived. */
	arrivalIndex(id: string): number {
		return this._arrivedOrder.get(id) ?? -1;
	}

	commit<T>(items: ReadonlyArray<T>, options: CommitLogArrivalsOptions<T>): LogArrivalsCommitResult {
		const { scopeKey, offset, getId, getFingerprint, animate = false, explicitArrivedIds } = options;

		const nextIds = items.map(getId);
		const nextIdSet = new Set(nextIds);
		const nextFingerprints = new Map<string, string>();
		if (getFingerprint) {
			for (let i = 0; i < items.length; i++) {
				nextFingerprints.set(nextIds[i], getFingerprint(items[i]));
			}
		}

		const prev = this.baseline;
		const sameScope = prev !== null && prev.scopeKey === scopeKey;
		const samePage = sameScope && prev.offset === offset;

		const arrived: string[] = [];
		const arrivedSet = new Set<string>();
		const updated: string[] = [];
		const updatedSet = new Set<string>();

		if (animate && sameScope) {
			if (offset === 0) {
				if (explicitArrivedIds !== undefined) {
					const explicitSet = new Set(explicitArrivedIds);
					for (const id of nextIds) {
						if (explicitSet.has(id) && !arrivedSet.has(id)) {
							arrivedSet.add(id);
							arrived.push(id);
						}
					}
				} else if (prev.offset === 0) {
					for (const id of nextIds) {
						if (!prev.seenIds.has(id) && !arrivedSet.has(id)) {
							arrivedSet.add(id);
							arrived.push(id);
						}
					}
				}
			}

			if (samePage && getFingerprint) {
				for (const id of nextIds) {
					if (arrivedSet.has(id) || updatedSet.has(id) || !prev.seenIds.has(id)) continue;
					const prevFp = prev.fingerprints.get(id);
					const nextFp = nextFingerprints.get(id);
					if (prevFp !== undefined && nextFp !== undefined && prevFp !== nextFp) {
						updatedSet.add(id);
						updated.push(id);
					}
				}
			}
		}

		this.baseline = {
			scopeKey,
			offset,
			seenIds: nextIdSet,
			fingerprints: nextFingerprints
		};

		if (!animate || !sameScope || (!samePage && arrived.length === 0)) {
			this.clear();
		} else if (arrived.length > 0 || updated.length > 0) {
			this.clearPendingTimer();
			const order = new Map<string, number>();
			for (let i = 0; i < arrived.length; i++) {
				order.set(arrived[i], i);
			}
			this._arrivedIds = arrivedSet;
			this._arrivedOrder = order;
			this._updatedIds = updatedSet;
			this.clearTimer = setTimeout(() => {
				this.clear();
			}, this.clearAfterMs);
		}

		return {
			arrivedIds: arrivedSet,
			updatedIds: updatedSet
		};
	}

	/** Clears active arrival/update highlights and any pending auto-clear timer while preserving baseline. */
	clear(): void {
		this.clearPendingTimer();
		if (this._arrivedIds.size > 0) this._arrivedIds = new Set();
		if (this._arrivedOrder.size > 0) this._arrivedOrder = new Map();
		if (this._updatedIds.size > 0) this._updatedIds = new Set();
	}

	/** Releases timers and resets all state; call from `onDestroy`. */
	dispose(): void {
		this.clear();
		this.baseline = null;
	}

	private clearPendingTimer(): void {
		if (this.clearTimer !== null) {
			clearTimeout(this.clearTimer);
			this.clearTimer = null;
		}
	}
}

export function createLogArrivalsTracker(options?: LogArrivalsTrackerOptions): LogArrivalsTracker {
	return new LogArrivalsTracker(options);
}
