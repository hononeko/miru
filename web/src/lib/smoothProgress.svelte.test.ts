import { flushSync } from 'svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import {
	createSmoothProgress,
	getSmoothProgressSubscriberCount
} from './smoothProgress.svelte';

describe('createSmoothProgress shared rAF + visibility loop', () => {
	let nowMs = 1_000;
	let nextRafId = 1;
	let scheduledFrames = new Map<number, FrameRequestCallback>();
	let visibilityState: DocumentVisibilityState = 'visible';

	let origRaf: typeof globalThis.requestAnimationFrame;
	let origCaf: typeof globalThis.cancelAnimationFrame;
	let origPerfNow: typeof performance.now;
	let origVisibilityDescriptor: PropertyDescriptor | undefined;

	function runNextFrame(deltaMs: number) {
		nowMs += deltaMs;
		const batch = Array.from(scheduledFrames.entries());
		scheduledFrames.clear();
		for (const [, cb] of batch) {
			cb(nowMs);
		}
	}

	function setVisibility(state: DocumentVisibilityState) {
		visibilityState = state;
		document.dispatchEvent(new Event('visibilitychange'));
	}

	beforeEach(() => {
		nowMs = 1_000;
		nextRafId = 1;
		scheduledFrames = new Map();
		visibilityState = 'visible';

		origRaf = globalThis.requestAnimationFrame;
		origCaf = globalThis.cancelAnimationFrame;
		origPerfNow = performance.now.bind(performance);
		origVisibilityDescriptor = Object.getOwnPropertyDescriptor(document, 'visibilityState');

		globalThis.requestAnimationFrame = vi.fn((cb: FrameRequestCallback) => {
			const id = nextRafId++;
			scheduledFrames.set(id, cb);
			return id;
		});
		globalThis.cancelAnimationFrame = vi.fn((id: number) => {
			scheduledFrames.delete(id);
		});
		vi.spyOn(performance, 'now').mockImplementation(() => nowMs);
		Object.defineProperty(document, 'visibilityState', {
			configurable: true,
			get: () => visibilityState
		});
	});

	afterEach(() => {
		globalThis.requestAnimationFrame = origRaf;
		globalThis.cancelAnimationFrame = origCaf;
		performance.now = origPerfNow;
		if (origVisibilityDescriptor) {
			Object.defineProperty(document, 'visibilityState', origVisibilityDescriptor);
		} else {
			delete (document as unknown as Record<string, unknown>).visibilityState;
		}
		vi.restoreAllMocks();
	});

	it('shares a single rAF loop across multiple subscribers and tears down at zero', () => {
		const elA = document.createElement('div');
		const elB = document.createElement('div');

		let activeA = $state(true);
		let activeB = $state(true);
		let ctrlA!: ReturnType<typeof createSmoothProgress>;
		let ctrlB!: ReturnType<typeof createSmoothProgress>;

		const unmount = $effect.root(() => {
			ctrlA = createSmoothProgress({
				getActive: () => activeA,
				getServerOffsetMs: () => 10_000,
				getDurationMs: () => 100_000,
				getProgressPct: () => 10,
				getElement: () => elA
			});
			ctrlB = createSmoothProgress({
				getActive: () => activeB,
				getServerOffsetMs: () => 50_000,
				getDurationMs: () => 100_000,
				getProgressPct: () => 50,
				getElement: () => elB
			});
		});

		flushSync();
		expect(getSmoothProgressSubscriberCount()).toBe(2);
		expect(globalThis.requestAnimationFrame).toHaveBeenCalledTimes(1);
		expect(scheduledFrames.size).toBe(1);

		runNextFrame(1_500);
		expect(ctrlA.offsetMs).toBe(11_500);
		expect(ctrlB.offsetMs).toBe(51_500);
		expect(elA.style.transform).toBe('scaleX(0.11500)');
		expect(elB.style.transform).toBe('scaleX(0.51500)');
		expect(globalThis.requestAnimationFrame).toHaveBeenCalledTimes(2);

		// Disabling one subscriber keeps the shared loop alive for the remaining subscriber
		activeA = false;
		flushSync();
		expect(getSmoothProgressSubscriberCount()).toBe(1);
		expect(globalThis.cancelAnimationFrame).not.toHaveBeenCalled();

		// Disabling the last subscriber cancels the pending rAF and stops the loop
		activeB = false;
		flushSync();
		expect(getSmoothProgressSubscriberCount()).toBe(0);
		expect(globalThis.cancelAnimationFrame).toHaveBeenCalledTimes(1);
		expect(scheduledFrames.size).toBe(0);

		unmount();
		expect(getSmoothProgressSubscriberCount()).toBe(0);
	});

	it('pauses when document becomes hidden and catches up immediately when visible again', () => {
		const el = document.createElement('div');
		let ctrl!: ReturnType<typeof createSmoothProgress>;

		const unmount = $effect.root(() => {
			ctrl = createSmoothProgress({
				getActive: () => true,
				getServerOffsetMs: () => 20_000,
				getDurationMs: () => 100_000,
				getProgressPct: () => 20,
				getElement: () => el
			});
		});

		flushSync();
		expect(scheduledFrames.size).toBe(1);

		setVisibility('hidden');
		expect(globalThis.cancelAnimationFrame).toHaveBeenCalledTimes(1);
		expect(scheduledFrames.size).toBe(0);

		// Time advances while hidden; on return to visible, progress catches up and resumes rAF
		nowMs += 4_000;
		setVisibility('visible');
		expect(ctrl.offsetMs).toBe(24_000);
		expect(el.style.transform).toBe('scaleX(0.24000)');
		expect(scheduledFrames.size).toBe(1);

		unmount();
		expect(getSmoothProgressSubscriberCount()).toBe(0);
	});

	it('stops scheduling frames after the 15s extrapolation cap and wakes on a fresh server offset', () => {
		const el = document.createElement('div');
		let serverOffsetMs = $state(10_000);
		let ctrl!: ReturnType<typeof createSmoothProgress>;

		const unmount = $effect.root(() => {
			ctrl = createSmoothProgress({
				getActive: () => true,
				getServerOffsetMs: () => serverOffsetMs,
				getDurationMs: () => 200_000,
				getProgressPct: () => 5,
				getElement: () => el
			});
		});

		flushSync();
		expect(scheduledFrames.size).toBe(1);

		// Jumping past the 15s cap clamps offset and stops scheduling further frames
		runNextFrame(16_000);
		expect(ctrl.offsetMs).toBe(25_000);
		expect(scheduledFrames.size).toBe(0);

		// A fresh SSE progress tick re-anchors and wakes the shared loop
		serverOffsetMs = 30_000;
		flushSync();
		expect(ctrl.offsetMs).toBe(30_000);
		expect(scheduledFrames.size).toBe(1);

		runNextFrame(2_000);
		expect(ctrl.offsetMs).toBe(32_000);

		unmount();
		expect(getSmoothProgressSubscriberCount()).toBe(0);
	});

	it('syncs sibling fx and head overlays with GPU translate3d transforms without mutating CSS variables or left', () => {
		const track = document.createElement('div');
		track.setAttribute('role', 'progressbar');
		const clip = document.createElement('div');
		const fill = document.createElement('div');
		const fx = document.createElement('div');
		fx.setAttribute('data-progress-fx', '');
		const head = document.createElement('div');
		head.setAttribute('data-progress-head', '');
		clip.append(fill, fx);
		track.append(clip, head);

		const unmount = $effect.root(() => {
			createSmoothProgress({
				getActive: () => true,
				getServerOffsetMs: () => 25_000,
				getDurationMs: () => 100_000,
				getProgressPct: () => 25,
				getElement: () => fill
			});
		});

		flushSync();
		expect(fill.style.transform).toBe('scaleX(0.25000)');
		expect(fx.style.transform).toBe('translate3d(-75.0000%, 0, 0)');
		expect(head.style.transform).toBe('translate3d(-75.0000%, 0, 0)');
		expect(track.style.getPropertyValue('--miru-progress')).toBe('');
		expect(head.style.left).toBe('');

		runNextFrame(5_000);
		expect(fill.style.transform).toBe('scaleX(0.30000)');
		expect(fx.style.transform).toBe('translate3d(-70.0000%, 0, 0)');
		expect(head.style.transform).toBe('translate3d(-70.0000%, 0, 0)');

		unmount();
		expect(getSmoothProgressSubscriberCount()).toBe(0);
	});
});
