import { flushSync } from 'svelte';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { StatsRange } from '$api/types';
import {
	HistoryFilterState,
	type HistorySearchContext
} from './HistoryFilterState.svelte';

const EMPTY_SEARCH_CTX: HistorySearchContext = {
	users: [{ id: 'u-1', username: 'alice', displayName: 'Alice' }],
	availablePlayers: ['Plex Web', 'Plezy'],
	availablePlatforms: ['Chrome', 'tvOS'],
	musicEnabled: true,
	liveTvEnabled: true
};

describe('HistoryFilterState', () => {
	afterEach(() => {
		vi.useRealTimers();
	});

	it('hydrates repeated URL filters, sorts, pagination, and analytics ranges cleanly while ignoring invalid values', () => {
		const fixedNow = Date.UTC(2026, 10, 20, 12, 0, 0);
		let defaultStatsRange = $state<StatsRange>('30d');
		const replaceUrl = vi.fn();

		let state!: HistoryFilterState;
		const unmount = $effect.root(() => {
			state = new HistoryFilterState({
				getDefaultStatsRange: () => defaultStatsRange,
				getIsAdmin: () => true,
				getDateTimePrefs: () => ({ timeZone: 'UTC', dateFormat: 'iso', timeFormat: '24h' }),
				getUrl: () => new URL('http://localhost/history'),
				replaceUrl,
				now: () => fixedNow
			});
		});

		const params = new URLSearchParams(
			'q=Dune&serverId=srv-plex&userId=u-1&mediaType=movie&mediaType=episode&mediaType=bogus' +
				'&decision=direct_stream&decision=transcode&sortBy=watched_duration&sortDir=asc' +
				'&page=3&pageSize=50&overviewRange=90d&heatmapRange=30d&from=2026-11-20T21:00:00.000Z&to=not-a-date'
		);
		const { jumpToLog } = state.hydrateFromUrl(params, true);

		expect(jumpToLog).toBe(true);
		expect(state.q).toBe('Dune');
		expect(state.selectedServerId).toBe('srv-plex');
		expect(state.userIds).toEqual(['u-1']);
		expect(state.mediaTypes).toEqual(['movie', 'episode']);
		expect(state.decisions).toEqual(['direct_stream', 'transcode']);
		expect(state.rangePreset).toBe('custom');
		expect(state.fromIso).toBe('2026-11-20T21:00:00.000Z');
		expect(state.toIso).toBeNull();
		expect(state.sortBy).toBe('watched_duration');
		expect(state.sortDir).toBe('asc');
		expect(state.pageNum).toBe(3);
		expect(state.pageSize).toBe(50);
		expect(state.overviewRange).toBe('90d');
		expect(state.heatmapRange).toBe('30d');
		// Hydration itself never writes back to history.replaceState
		expect(replaceUrl).not.toHaveBeenCalled();

		state.dispose();
		unmount();
	});

	it('syncs explicit mutations to URL unidirectionally and strips default params', () => {
		let currentUrl = new URL('http://localhost/history');
		const replaceUrl = vi.fn((path: string) => {
			currentUrl = new URL(path, 'http://localhost');
		});

		let state!: HistoryFilterState;
		const unmount = $effect.root(() => {
			state = new HistoryFilterState({
				getDefaultStatsRange: () => '30d',
				getIsAdmin: () => true,
				getDateTimePrefs: () => ({ timeZone: 'UTC', dateFormat: 'iso', timeFormat: '24h' }),
				getUrl: () => currentUrl,
				replaceUrl
			});
		});

		state.hydrateFromUrl(currentUrl.searchParams, true);

		state.onSearchInput('decision:sw ', EMPTY_SEARCH_CTX);
		expect(replaceUrl).toHaveBeenLastCalledWith('/history?decision=sw_transcode');

		// Re-hydrating the URL we just wrote is a no-op
		expect(state.hydrateFromUrl(currentUrl.searchParams, true)).toEqual({ jumpToLog: false });

		state.setOverviewRange('90d');
		expect(replaceUrl).toHaveBeenLastCalledWith(
			'/history?decision=sw_transcode&overviewRange=90d'
		);

		state.sortByField('title');
		expect(replaceUrl).toHaveBeenLastCalledWith(
			'/history?decision=sw_transcode&sortBy=title&sortDir=asc&overviewRange=90d'
		);

		state.setPageSize(50);
		expect(replaceUrl).toHaveBeenLastCalledWith(
			'/history?decision=sw_transcode&sortBy=title&sortDir=asc&pageSize=50&overviewRange=90d'
		);

		// Clearing filters removes decision while preserving sort, pageSize, and analytics ranges
		state.clearFilters();
		expect(replaceUrl).toHaveBeenLastCalledWith(
			'/history?sortBy=title&sortDir=asc&pageSize=50&overviewRange=90d'
		);

		// Resetting overviewRange back to default omits overviewRange from URL
		state.setOverviewRange('30d');
		expect(replaceUrl).toHaveBeenLastCalledWith(
			'/history?sortBy=title&sortDir=asc&pageSize=50'
		);

		state.dispose();
		unmount();
	});

	it('derives overviewRange from defaultStatsRange without an $effect mirror and resets when preference changes', () => {
		let defaultStatsRange = $state<StatsRange>('30d');

		let state!: HistoryFilterState;
		const unmount = $effect.root(() => {
			state = new HistoryFilterState({
				getDefaultStatsRange: () => defaultStatsRange,
				getIsAdmin: () => true,
				getDateTimePrefs: () => ({ timeZone: 'UTC', dateFormat: 'iso', timeFormat: '24h' })
			});
		});

		expect(state.overviewRange).toBe('30d');

		// Explicit user override persists while default stays '30d'
		state.setOverviewRange('90d');
		expect(state.overviewRange).toBe('90d');

		// Changing profile default preference invalidates the old-default override cleanly
		defaultStatsRange = '7d';
		flushSync();
		expect(state.overviewRange).toBe('7d');

		// 'all' preference normalizes to '30d'
		defaultStatsRange = 'all';
		flushSync();
		expect(state.overviewRange).toBe('30d');

		state.dispose();
		unmount();
	});

	it('records undo snapshots on drill-down, toggles active cause drill-downs off, and reconciles incompatible causes', () => {
		const onDrilldownApplied = vi.fn();

		let state!: HistoryFilterState;
		const unmount = $effect.root(() => {
			state = new HistoryFilterState({
				getDefaultStatsRange: () => '30d',
				getIsAdmin: () => true,
				getDateTimePrefs: () => ({ timeZone: 'UTC', dateFormat: 'iso', timeFormat: '24h' }),
				onDrilldownApplied
			});
		});

		state.setDecisions(['direct_play']);
		state.applyTranscodeCauseDrilldown({
			transcodeCause: 'subtitle_burn_in',
			scope: 'video_transcode',
			player: 'Plex Web',
			platform: 'Chrome'
		});

		expect(onDrilldownApplied).toHaveBeenCalledTimes(1);
		expect(state.decisions).toEqual(['transcode']);
		expect(state.transcodeCauses).toEqual(['subtitle_burn_in']);
		expect(state.playerFilters).toEqual(['Plex Web']);
		expect(state.platformFilters).toEqual(['Chrome']);
		expect(state.drilldownUndo?.label).toBe('Subtitle Burn-in · Plex Web');

		// Undo restores prior Direct Play filter
		state.undoDrilldown();
		expect(state.decisions).toEqual(['direct_play']);
		expect(state.transcodeCauses).toEqual([]);
		expect(state.drilldownUndo).toBeNull();

		// Applying and re-clicking the same cause toggles it off cleanly
		state.applyTranscodeCauseDrilldown({
			transcodeCause: 'subtitle_burn_in',
			scope: 'video_transcode'
		});
		expect(state.activeTranscodeFilter?.transcodeCause).toBe('subtitle_burn_in');
		state.applyTranscodeCauseDrilldown({
			transcodeCause: 'subtitle_burn_in',
			scope: 'video_transcode'
		});
		expect(state.transcodeCauses).toEqual([]);
		expect(state.decisions).toEqual([]);

		// Switching decision to Direct Play drops incompatible transcode causes automatically
		state.setDecisions(['transcode']);
		state.setTranscodeCauses(['video_codec']);
		state.setDecisions(['direct_play']);
		expect(state.transcodeCauses).toEqual([]);

		state.dispose();
		unmount();
	});

	it('preserves cold deep-link ?overviewRange= (including 30d) and early user picks when async preferences resolve', () => {
		let defaultStatsRange = $state<StatsRange>('30d');
		let preferencesLoaded = $state(false);

		let state!: HistoryFilterState;
		const unmount = $effect.root(() => {
			state = new HistoryFilterState({
				getDefaultStatsRange: () => defaultStatsRange,
				getPreferencesLoaded: () => preferencesLoaded,
				getIsAdmin: () => true,
				getDateTimePrefs: () => ({ timeZone: 'UTC', dateFormat: 'iso', timeFormat: '24h' })
			});
		});

		// 1. Cold deep-link ?overviewRange=90d survives initial preferences resolving to '7d'
		state.hydrateFromUrl(new URLSearchParams('overviewRange=90d'), true);
		expect(state.overviewRange).toBe('90d');

		defaultStatsRange = '7d';
		preferencesLoaded = true;
		flushSync();
		expect(state.overviewRange).toBe('90d');

		// 2. Cold deep-link ?overviewRange=30d (matching unloaded default) ALSO survives preferences resolving to '7d'
		defaultStatsRange = '30d';
		preferencesLoaded = false;
		flushSync();
		state.hydrateFromUrl(new URLSearchParams('overviewRange=30d'), true);
		expect(state.overviewRange).toBe('30d');

		defaultStatsRange = '7d';
		preferencesLoaded = true;
		flushSync();
		expect(state.overviewRange).toBe('30d');

		// 3. Navigating to plain /history without ?overviewRange= returns to loaded default ('7d')
		state.hydrateFromUrl(new URLSearchParams(''), true);
		expect(state.overviewRange).toBe('7d');

		// 4. Cold user click before preferences finish loading is also preserved on initial load
		defaultStatsRange = '30d';
		preferencesLoaded = false;
		flushSync();
		state.setOverviewRange('90d');
		expect(state.overviewRange).toBe('90d');

		defaultStatsRange = '7d';
		preferencesLoaded = true;
		flushSync();
		expect(state.overviewRange).toBe('90d');

		state.dispose();
		unmount();
	});

	it('normalizes defaultStatsRange so switching between 30d and all never spuriously drops an active override', () => {
		let defaultStatsRange = $state<StatsRange>('30d');

		let state!: HistoryFilterState;
		const unmount = $effect.root(() => {
			state = new HistoryFilterState({
				getDefaultStatsRange: () => defaultStatsRange,
				getPreferencesLoaded: () => true,
				getIsAdmin: () => true,
				getDateTimePrefs: () => ({ timeZone: 'UTC', dateFormat: 'iso', timeFormat: '24h' })
			});
		});

		state.setOverviewRange('90d');
		expect(state.overviewRange).toBe('90d');

		// '30d' and 'all' both normalize to '30d', so the override stays active
		defaultStatsRange = 'all';
		flushSync();
		expect(state.overviewRange).toBe('90d');

		defaultStatsRange = '30d';
		flushSync();
		expect(state.overviewRange).toBe('90d');

		// Changing to a genuinely different normalized default ('7d') resets cleanly and never resurrects '90d'
		defaultStatsRange = '7d';
		flushSync();
		expect(state.overviewRange).toBe('7d');

		defaultStatsRange = 'all';
		flushSync();
		expect(state.overviewRange).toBe('30d');

		state.dispose();
		unmount();
	});

	it('re-hydrates admin-only URL params like ?userId= when isAdmin flips false -> true without short-circuiting', () => {
		let isAdmin = $state(false);
		let currentUrl = new URL('http://localhost/history?userId=u-1');
		const replaceUrl = vi.fn((path: string) => {
			currentUrl = new URL(path, 'http://localhost');
		});

		let state!: HistoryFilterState;
		const unmount = $effect.root(() => {
			state = new HistoryFilterState({
				getDefaultStatsRange: () => '30d',
				getIsAdmin: () => isAdmin,
				getDateTimePrefs: () => ({ timeZone: 'UTC', dateFormat: 'iso', timeFormat: '24h' }),
				getUrl: () => currentUrl,
				replaceUrl
			});
		});

		// Initial hydration while auth is not admin skips userId
		expect(state.hydrateFromUrl(currentUrl.searchParams, false)).toEqual({ jumpToLog: false });
		expect(state.userIds).toEqual([]);

		// Auth resolves as admin -> same URL must re-hydrate userId=u-1 instead of short-circuiting
		isAdmin = true;
		expect(state.hydrateFromUrl(currentUrl.searchParams, true)).toEqual({ jumpToLog: true });
		expect(state.userIds).toEqual(['u-1']);

		// Re-hydrating again with unchanged URL and isAdmin=true IS a no-op
		expect(state.hydrateFromUrl(currentUrl.searchParams, true)).toEqual({ jumpToLog: false });

		// Downgrading isAdmin true -> false clears admin-only userIds
		isAdmin = false;
		expect(state.hydrateFromUrl(currentUrl.searchParams, false)).toEqual({ jumpToLog: false });
		expect(state.userIds).toEqual([]);

		state.dispose();
		unmount();
	});

	it('cancels pending search debounce timers when hydrateFromUrl processes external navigation', () => {
		vi.useFakeTimers();
		let currentUrl = new URL('http://localhost/history');
		const replaceUrl = vi.fn((path: string) => {
			currentUrl = new URL(path, 'http://localhost');
		});

		let state!: HistoryFilterState;
		const unmount = $effect.root(() => {
			state = new HistoryFilterState({
				getDefaultStatsRange: () => '30d',
				getIsAdmin: () => true,
				getDateTimePrefs: () => ({ timeZone: 'UTC', dateFormat: 'iso', timeFormat: '24h' }),
				getUrl: () => currentUrl,
				replaceUrl
			});
		});

		state.hydrateFromUrl(currentUrl.searchParams, true);

		// User starts typing a search (debounce timer armed for 500ms)
		state.onSearchInput('Dune', EMPTY_SEARCH_CTX);
		expect(state.searchInput).toBe('Dune');
		expect(state.q).toBe('');

		// Before debounce elapses, user navigates to /history?mediaType=movie
		currentUrl = new URL('http://localhost/history?mediaType=movie');
		state.hydrateFromUrl(currentUrl.searchParams, true);
		expect(state.searchInput).toBe('');
		expect(state.q).toBe('');
		expect(state.mediaTypes).toEqual(['movie']);

		// Advancing timers past debounce window must NOT re-apply the stale 'Dune' search
		vi.advanceTimersByTime(1_000);
		expect(state.q).toBe('');
		expect(state.searchInput).toBe('');
		expect(replaceUrl).not.toHaveBeenCalled();

		state.dispose();
		unmount();
	});
});
