const MAX_EXTRAPOLATE_MS = 15_000;

interface SmoothProgressSubscriber {
	/**
	 * Applies the current frame at `now` (from `performance.now()` or rAF timestamp).
	 * Returns `true` if this subscriber still needs subsequent frames, or `false` once it
	 * has reached the extrapolation cap and can go idle until a new server tick arrives.
	 */
	onFrame(now: number): boolean;
	active: boolean;
}

const subscribers = new Set<SmoothProgressSubscriber>();
let rafId: number | null = null;
let visibilityAttached = false;

function stopLoop(): void {
	if (rafId !== null && typeof cancelAnimationFrame === 'function') {
		cancelAnimationFrame(rafId);
		rafId = null;
	}
}

function detachVisibility(): void {
	if (visibilityAttached && typeof document !== 'undefined') {
		document.removeEventListener('visibilitychange', onVisibilityChange);
		visibilityAttached = false;
	}
}

function tick(now: number): void {
	rafId = null;
	if (typeof document !== 'undefined' && document.visibilityState === 'hidden') return;
	let anyActive = false;
	for (const sub of subscribers) {
		if (!sub.active) continue;
		const wantsMore = sub.onFrame(now);
		sub.active = wantsMore;
		if (wantsMore) anyActive = true;
	}
	if (anyActive && subscribers.size > 0 && typeof requestAnimationFrame === 'function') {
		rafId = requestAnimationFrame(tick);
	}
}

function schedule(): void {
	if (rafId !== null || subscribers.size === 0) return;
	if (typeof requestAnimationFrame !== 'function') return;
	if (typeof document !== 'undefined' && document.visibilityState === 'hidden') return;
	rafId = requestAnimationFrame(tick);
}

function onVisibilityChange(): void {
	if (typeof document !== 'undefined' && document.visibilityState === 'hidden') {
		stopLoop();
		return;
	}
	if (subscribers.size === 0 || typeof performance === 'undefined') return;
	const now = performance.now();
	let anyActive = false;
	for (const sub of subscribers) {
		const wantsMore = sub.onFrame(now);
		sub.active = wantsMore;
		if (wantsMore) anyActive = true;
	}
	if (anyActive) {
		schedule();
	}
}

function attachVisibility(): void {
	if (!visibilityAttached && typeof document !== 'undefined') {
		document.addEventListener('visibilitychange', onVisibilityChange);
		visibilityAttached = true;
	}
}

function subscribe(sub: SmoothProgressSubscriber): () => void {
	const wasEmpty = subscribers.size === 0;
	subscribers.add(sub);
	if (wasEmpty) {
		attachVisibility();
	}
	if (sub.active) {
		schedule();
	}
	let removed = false;
	return () => {
		if (removed) return;
		removed = true;
		subscribers.delete(sub);
		if (subscribers.size === 0) {
			stopLoop();
			detachVisibility();
		}
	};
}

function wake(sub: SmoothProgressSubscriber): void {
	if (!subscribers.has(sub)) return;
	sub.active = true;
	schedule();
}

/** Exposes active shared-loop subscriber count for diagnostics and unit tests. */
export function getSmoothProgressSubscriberCount(): number {
	return subscribers.size;
}

export interface SmoothProgressOptions {
	getActive: () => boolean;
	getServerOffsetMs: () => number;
	getDurationMs: () => number;
	getProgressPct: () => number;
	getElement: () => HTMLDivElement | undefined;
}

export interface SmoothProgressController {
	readonly offsetMs: number;
	readonly progressPct: number;
}

/**
 * Smoothly extrapolates a playing stream's progress bar (`transform: scaleX(...)`) and whole-second
 * elapsed clock between SSE progress updates using a single shared, ref-counted `requestAnimationFrame`
 * + `visibilitychange` loop across all mounted stream cards.
 *
 * Pauses automatically when the document is hidden, stops scheduling frames after 15s without a fresh
 * server tick (restarting when the next server offset arrives), and tears down the shared loop as soon
 * as the last subscriber unmounts or disables smooth progress.
 */
export function createSmoothProgress(options: SmoothProgressOptions): SmoothProgressController {
	let smoothOffsetMs = $state<number | null>(null);

	// Non-reactive anchor fields so SSE progress ticks update interpolation without re-subscribing.
	let anchorBaseOffsetMs = 0;
	let anchorNowMs = 0;
	let anchorLastWholeSec = -1;
	let anchorDurationMs = 0;
	let cachedTrackEl: HTMLElement | null = null;
	let cachedFillEl: HTMLDivElement | undefined;
	let cachedFxEl: HTMLElement | null = null;
	let cachedHeadEl: HTMLElement | null = null;
	let currentSub: SmoothProgressSubscriber | null = null;

	const syncGpuOverlays = (el: HTMLDivElement, scale: number) => {
		if (cachedFillEl !== el) {
			cachedFillEl = el;
			cachedTrackEl = el.closest<HTMLElement>('[role="progressbar"]') ?? el.parentElement;
			cachedFxEl = cachedTrackEl?.querySelector<HTMLElement>('[data-progress-fx]') ?? null;
			cachedHeadEl = cachedTrackEl?.querySelector<HTMLElement>('[data-progress-head]') ?? null;
		}
		const shiftTransform = `translate3d(${((scale - 1) * 100).toFixed(4)}%, 0, 0)`;
		if (cachedFxEl) cachedFxEl.style.transform = shiftTransform;
		if (cachedHeadEl) cachedHeadEl.style.transform = shiftTransform;
	};

	const applyFrame = (now: number): boolean => {
		const elapsed = Math.min(Math.max(0, now - anchorNowMs), MAX_EXTRAPOLATE_MS);
		const nextOffset = Math.min(anchorDurationMs, anchorBaseOffsetMs + elapsed);
		const scale =
			anchorDurationMs > 0 ? Math.min(1, Math.max(0, nextOffset / anchorDurationMs)) : 0;
		const el = options.getElement();
		if (el) {
			el.style.transform = `scaleX(${scale.toFixed(5)})`;
			syncGpuOverlays(el, scale);
		}
		const wholeSec = Math.floor(nextOffset / 1000);
		if (wholeSec !== anchorLastWholeSec) {
			anchorLastWholeSec = wholeSec;
			smoothOffsetMs = nextOffset;
		}
		return now - anchorNowMs < MAX_EXTRAPOLATE_MS;
	};

	$effect(() => {
		const nextOffset = options.getServerOffsetMs();
		const totalDuration = options.getDurationMs();
		const active = options.getActive();
		const el = options.getElement();
		anchorBaseOffsetMs = nextOffset;
		anchorDurationMs = totalDuration;
		anchorNowMs = typeof performance !== 'undefined' ? performance.now() : 0;
		anchorLastWholeSec = Math.floor(nextOffset / 1000);
		if (active && el && totalDuration > 0) {
			const scale = Math.min(1, Math.max(0, nextOffset / totalDuration));
			el.style.transform = `scaleX(${scale.toFixed(5)})`;
			syncGpuOverlays(el, scale);
		}
		if (active) {
			smoothOffsetMs = nextOffset;
			if (currentSub) {
				wake(currentSub);
			}
		}
	});

	$effect(() => {
		const active = options.getActive();
		if (!active) {
			smoothOffsetMs = null;
			return;
		}
		if (typeof requestAnimationFrame !== 'function' || typeof performance === 'undefined') {
			smoothOffsetMs = null;
			return;
		}

		applyFrame(anchorNowMs);

		const sub: SmoothProgressSubscriber = {
			active: true,
			onFrame: applyFrame
		};
		currentSub = sub;
		const unsubscribe = subscribe(sub);

		return () => {
			if (currentSub === sub) {
				currentSub = null;
			}
			unsubscribe();
		};
	});

	const displayedOffsetMs = $derived(smoothOffsetMs ?? options.getServerOffsetMs());
	const displayedProgressPct = $derived.by(() => {
		const durationMs = options.getDurationMs();
		if (smoothOffsetMs !== null && durationMs > 0) {
			return Math.min(100, Math.max(0, (smoothOffsetMs / durationMs) * 100));
		}
		return options.getProgressPct();
	});

	return {
		get offsetMs() {
			return displayedOffsetMs;
		},
		get progressPct() {
			return displayedProgressPct;
		}
	};
}
