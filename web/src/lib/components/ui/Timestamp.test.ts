import { cleanup, render } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { preferencesStore } from '$stores/preferences.svelte';
import Timestamp from './Timestamp.svelte';

describe('Timestamp', () => {
	const now = new Date(2026, 10, 29, 15, 0, 0).getTime();
	const earlierToday = now - 3 * 3_600_000;
	const lastWeek = new Date(2026, 10, 22, 21, 5, 0).getTime();
	let saved: typeof preferencesStore.prefs;

	beforeEach(() => {
		vi.useFakeTimers({ now });
		saved = preferencesStore.prefs;
		preferencesStore.prefs = { ...saved, dateFormat: 'iso', timeFormat: '24h', relativeTimestamps: true };
	});

	afterEach(() => {
		cleanup();
		preferencesStore.prefs = saved;
		vi.useRealTimers();
	});

	it('says how long ago within the last day, with the full date and time as a tooltip', () => {
		const { container } = render(Timestamp, { props: { at: earlierToday } });
		const time = container.querySelector('time')!;
		expect(time.textContent).toBe('3h ago');
		expect(time.getAttribute('title')).toBe('2026-11-29 12:00');
		expect(time.getAttribute('datetime')).toBe(new Date(earlierToday).toISOString());
	});

	it('shows the date and the time for anything older', () => {
		const { container } = render(Timestamp, { props: { at: lastWeek } });
		expect(container.querySelector('time')!.textContent).toBe('2026-11-22 21:05');
	});

	it('follows the user’s formats and their choice to turn relative times off', () => {
		preferencesStore.prefs = { ...preferencesStore.prefs, dateFormat: 'mdy', timeFormat: '12h', relativeTimestamps: false };
		const { container } = render(Timestamp, { props: { at: earlierToday } });
		expect(container.querySelector('time')!.textContent).toBe('Nov 29, 2026 12:00 PM');
	});

	it('can always show the exact moment, and shows a dash when there is none', () => {
		const { container } = render(Timestamp, { props: { at: earlierToday, absolute: true } });
		expect(container.querySelector('time')!.textContent).toBe('2026-11-29 12:00');
		cleanup();
		const empty = render(Timestamp, { props: { at: null } });
		expect(empty.container.querySelector('time')).toBeNull();
		expect(empty.container.textContent).toBe('—');
	});

	it('keeps a relative time true on a page left open', async () => {
		const { container } = render(Timestamp, { props: { at: now - 5 * 60_000 } });
		expect(container.querySelector('time')!.textContent).toBe('5m ago');
		await vi.advanceTimersByTimeAsync(10 * 60_000);
		expect(container.querySelector('time')!.textContent).toBe('15m ago');
	});

	it('handles non-finite timestamps safely without throwing', () => {
		const { container } = render(Timestamp, { props: { at: Number.POSITIVE_INFINITY } });
		expect(container.querySelector('time')).toBeNull();
		expect(container.textContent).toBe('—');
	});
});
