import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { createLogArrivalsTracker, DEFAULT_LOG_ARRIVAL_CLEAR_MS } from './logArrivals.svelte';

interface MockLogRow {
	id: string;
	status?: string;
	attemptCount?: number;
}

const getId = (row: MockLogRow) => row.id;
const getFingerprint = (row: MockLogRow) => `${row.status ?? ''}:${row.attemptCount ?? 0}`;

describe('LogArrivalsTracker', () => {
	beforeEach(() => {
		vi.useFakeTimers();
	});

	afterEach(() => {
		vi.useRealTimers();
	});

	it('establishes baseline silently on initial load and routeCache hydration with zero false positives', () => {
		const tracker = createLogArrivalsTracker();

		// Even if animate: true were passed before any baseline exists, never animate initial render
		const initial = tracker.commit([{ id: 'e-1' }, { id: 'e-2' }], {
			scopeKey: 'ALL',
			offset: 0,
			getId,
			animate: true
		});
		expect(initial.arrivedIds.size).toBe(0);
		expect(tracker.arrivedIds.size).toBe(0);
		expect(tracker.hasArrivals).toBe(false);

		// SWR routeCache hydration -> passive initial fetch never animates even when fresh rows differ
		const cachedTracker = createLogArrivalsTracker();
		cachedTracker.commit([{ id: 'e-1' }], {
			scopeKey: 'ALL',
			offset: 0,
			getId,
			animate: false
		});
		cachedTracker.commit([{ id: 'e-2' }, { id: 'e-1' }], {
			scopeKey: 'ALL',
			offset: 0,
			getId,
			animate: false
		});
		expect(cachedTracker.hasArrivals).toBe(false);
		expect(cachedTracker.arrivedIds.size).toBe(0);

		tracker.dispose();
		cachedTracker.dispose();
	});

	it('animates 0 -> N first arrivals after an empty baseline is loaded', () => {
		const tracker = createLogArrivalsTracker();

		tracker.commit([], { scopeKey: 'ALL', offset: 0, getId, animate: false });
		expect(tracker.hasArrivals).toBe(false);

		const res = tracker.commit([{ id: 'e-2' }, { id: 'e-1' }], {
			scopeKey: 'ALL',
			offset: 0,
			getId,
			animate: true
		});
		expect([...res.arrivedIds]).toEqual(['e-2', 'e-1']);
		expect(tracker.hasArrivals).toBe(true);
		expect(tracker.arrivalIndex('e-2')).toBe(0);
		expect(tracker.arrivalIndex('e-1')).toBe(1);

		tracker.dispose();
	});

	it('diffs page-1 refreshes cleanly and tracks dense display-order arrivalIndex for staggered batches', () => {
		const tracker = createLogArrivalsTracker();
		tracker.commit([{ id: 'e-2' }, { id: 'e-1' }], {
			scopeKey: 'ALL',
			offset: 0,
			getId,
			animate: false
		});

		const res = tracker.commit(
			[{ id: 'e-5' }, { id: 'e-4' }, { id: 'e-3' }, { id: 'e-2' }, { id: 'e-1' }],
			{
				scopeKey: 'ALL',
				offset: 0,
				getId,
				animate: true
			}
		);

		expect([...res.arrivedIds]).toEqual(['e-5', 'e-4', 'e-3']);
		expect(tracker.arrivedIds.has('e-5')).toBe(true);
		expect(tracker.arrivedIds.has('e-4')).toBe(true);
		expect(tracker.arrivedIds.has('e-3')).toBe(true);
		expect(tracker.arrivedIds.has('e-2')).toBe(false);
		expect(tracker.arrivedIds.has('e-1')).toBe(false);
		expect(tracker.arrivalIndex('e-5')).toBe(0);
		expect(tracker.arrivalIndex('e-4')).toBe(1);
		expect(tracker.arrivalIndex('e-3')).toBe(2);
		expect(tracker.arrivalIndex('e-2')).toBe(-1);

		tracker.dispose();
	});

	it('suppresses arrival animations on offset > 0 refreshes, scope changes, and pagination', () => {
		const tracker = createLogArrivalsTracker();
		tracker.commit([{ id: 'e-1' }, { id: 'e-2' }], {
			scopeKey: 'ALL',
			offset: 0,
			getId,
			animate: false
		});

		// Paginate to page 2 (offset = 20)
		tracker.commit([{ id: 'e-21' }, { id: 'e-22' }], {
			scopeKey: 'ALL',
			offset: 20,
			getId,
			animate: false
		});
		expect(tracker.hasArrivals).toBe(false);

		// Refresh on page 2 where a page-1 insertion pushed e-20 onto page 2 -> must NOT animate
		tracker.commit([{ id: 'e-20' }, { id: 'e-21' }], {
			scopeKey: 'ALL',
			offset: 20,
			getId,
			animate: true
		});
		expect(tracker.hasArrivals).toBe(false);

		// Filter / scope change -> never animates even if animate: true
		tracker.commit([{ id: 'e-1' }], {
			scopeKey: 'MANUAL',
			offset: 0,
			getId,
			animate: true
		});
		expect(tracker.hasArrivals).toBe(false);

		tracker.dispose();
	});

	it('marks only explicitArrivedIds when jumping from page 2+ back to page 1 (Send Test)', () => {
		const tracker = createLogArrivalsTracker();
		tracker.commit([{ id: 'del-21' }, { id: 'del-22' }], {
			scopeKey: 'ALL:ALL',
			offset: 20,
			getId,
			getFingerprint,
			animate: false
		});

		// Send Test returns del-test and reloads page 1 (offset 0) containing existing page-1 rows
		tracker.commit(
			[
				{ id: 'del-test', status: 'DELIVERED', attemptCount: 1 },
				{ id: 'del-1', status: 'DELIVERED', attemptCount: 1 },
				{ id: 'del-2', status: 'FAILED', attemptCount: 3 }
			],
			{
				scopeKey: 'ALL:ALL',
				offset: 0,
				getId,
				getFingerprint,
				animate: true,
				explicitArrivedIds: ['del-test']
			}
		);

		expect([...tracker.arrivedIds]).toEqual(['del-test']);
		expect(tracker.arrivedIds.has('del-1')).toBe(false);
		expect(tracker.arrivedIds.has('del-2')).toBe(false);
		expect(tracker.updatedIds.size).toBe(0);
		expect(tracker.arrivalIndex('del-test')).toBe(0);

		// If the explicit test delivery is filtered out of the page-1 response, mark nothing
		tracker.commit([{ id: 'del-21' }], {
			scopeKey: 'FAILED:ALL',
			offset: 20,
			getId,
			getFingerprint,
			animate: false
		});
		tracker.commit([{ id: 'del-2', status: 'FAILED', attemptCount: 3 }], {
			scopeKey: 'FAILED:ALL',
			offset: 0,
			getId,
			getFingerprint,
			animate: true,
			explicitArrivedIds: ['del-test-delivered']
		});
		expect(tracker.hasArrivals).toBe(false);

		tracker.dispose();
	});

	it('detects in-place fingerprint updates on both page 1 and page 2+ without marking them arrived', () => {
		const tracker = createLogArrivalsTracker();

		// Page 1 baseline with a RETRYING delivery
		tracker.commit(
			[
				{ id: 'del-1', status: 'RETRYING', attemptCount: 1 },
				{ id: 'del-2', status: 'DELIVERED', attemptCount: 1 }
			],
			{
				scopeKey: 'ALL:ALL',
				offset: 0,
				getId,
				getFingerprint,
				animate: false
			}
		);

		// Refresh on page 1: del-3 arrives, del-1 finishes DELIVERED (attempt 2), del-2 unchanged
		tracker.commit(
			[
				{ id: 'del-3', status: 'DELIVERED', attemptCount: 1 },
				{ id: 'del-1', status: 'DELIVERED', attemptCount: 2 },
				{ id: 'del-2', status: 'DELIVERED', attemptCount: 1 }
			],
			{
				scopeKey: 'ALL:ALL',
				offset: 0,
				getId,
				getFingerprint,
				animate: true
			}
		);
		expect([...tracker.arrivedIds]).toEqual(['del-3']);
		expect([...tracker.updatedIds]).toEqual(['del-1']);
		expect(tracker.arrivedIds.has('del-1')).toBe(false);
		expect(tracker.updatedIds.has('del-3')).toBe(false);

		// Page 2 baseline
		tracker.commit(
			[
				{ id: 'del-21', status: 'RETRYING', attemptCount: 1 },
				{ id: 'del-22', status: 'RETRYING', attemptCount: 2 }
			],
			{
				scopeKey: 'ALL:ALL',
				offset: 20,
				getId,
				getFingerprint,
				animate: false
			}
		);

		// Refresh on page 2: del-20 shifted onto page 2 (ignored as arrival), del-21 incremented attempt, del-22 failed
		tracker.commit(
			[
				{ id: 'del-20', status: 'DELIVERED', attemptCount: 1 },
				{ id: 'del-21', status: 'RETRYING', attemptCount: 2 },
				{ id: 'del-22', status: 'FAILED', attemptCount: 3 }
			],
			{
				scopeKey: 'ALL:ALL',
				offset: 20,
				getId,
				getFingerprint,
				animate: true
			}
		);
		expect(tracker.hasArrivals).toBe(false);
		expect([...tracker.updatedIds]).toEqual(['del-21', 'del-22']);
		expect(tracker.hasUpdates).toBe(true);

		tracker.dispose();
	});

	it('auto-clears after clearAfterMs, resets timer on mid-animation commits, and cleans up on dispose', () => {
		const tracker = createLogArrivalsTracker();
		tracker.commit([{ id: 'e-1' }], { scopeKey: 'ALL', offset: 0, getId, animate: false });

		// First arrival batch
		tracker.commit([{ id: 'e-2' }, { id: 'e-1' }], { scopeKey: 'ALL', offset: 0, getId, animate: true });
		expect([...tracker.arrivedIds]).toEqual(['e-2']);

		// Advance partway, then receive a second batch -> pending timer resets cleanly
		vi.advanceTimersByTime(500);
		expect(tracker.arrivedIds.has('e-2')).toBe(true);

		tracker.commit([{ id: 'e-3' }, { id: 'e-2' }, { id: 'e-1' }], {
			scopeKey: 'ALL',
			offset: 0,
			getId,
			animate: true
		});
		expect([...tracker.arrivedIds]).toEqual(['e-3']);

		// Original timer window (500 + 500 = 1000 > 950) must NOT have cleared e-3 prematurely
		vi.advanceTimersByTime(500);
		expect(tracker.arrivedIds.has('e-3')).toBe(true);

		// Remaining 450ms completes the full 950ms window for e-3
		vi.advanceTimersByTime(DEFAULT_LOG_ARRIVAL_CLEAR_MS - 500);
		expect(tracker.hasArrivals).toBe(false);
		expect(tracker.arrivedIds.size).toBe(0);
		expect(tracker.arrivalIndex('e-3')).toBe(-1);

		// Dispose clears active highlights, cancels timer, and resets baseline
		tracker.commit([{ id: 'e-4' }, { id: 'e-3' }], { scopeKey: 'ALL', offset: 0, getId, animate: true });
		expect(tracker.hasArrivals).toBe(true);
		tracker.dispose();
		expect(tracker.hasArrivals).toBe(false);
		vi.advanceTimersByTime(2000);

		// After dispose, baseline is gone so next commit will not falsely animate
		tracker.commit([{ id: 'e-5' }], { scopeKey: 'ALL', offset: 0, getId, animate: true });
		expect(tracker.hasArrivals).toBe(false);
	});
});
