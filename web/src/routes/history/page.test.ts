import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { goto, replaceState } from '$app/navigation';
import { api } from '$api/client';
import type {
	ClientStatsResponse,
	HeatmapStatsResponse,
	HistoryItemDto,
	OverviewStatsResponse,
	TranscodeCausesStatsResponse
} from '$api/types';
import { clearRouteCache } from '$lib/routeCache';
import { authStore } from '$stores/auth.svelte';
import { capabilitiesStore } from '$stores/capabilities.svelte';
import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
import { DEFAULT_USER_PREFERENCES, preferencesStore } from '$stores/preferences.svelte';
import { serversStore } from '$stores/servers.svelte';
import { streamsStore } from '$stores/streams.svelte';
import HistoryPage from './+page.svelte';

beforeEach(() => {
	(window as unknown as { happyDOM?: { setInnerWidth?: (w: number) => void } }).happyDOM?.setInnerWidth?.(1440);
});

const EMPTY_OVERVIEW: OverviewStatsResponse = {
	range: '30d',
	fromMs: 1_700_000_000_000,
	timeZone: 'UTC',
	totalPlays: 0,
	totalWatchDurationSec: 0,
	activeUsers: 0,
	playsPerDay: [],
	topMovies: [],
	topShows: [],
	decisionBreakdown: {
		directPlay: 0,
		directStream: 0,
		transcode: 0,
		hwTranscode: 0,
		total: 0,
		directPlayPercent: 0,
		directStreamPercent: 0,
		transcodePercent: 0,
		hwTranscodePercent: 0
	}
};

const EMPTY_CLIENTS: ClientStatsResponse = {
	range: '30d',
	fromMs: 1_700_000_000_000,
	totalPlays: 0,
	totalWatchDurationSec: 0,
	transcodeOrRemuxPlays: 0,
	players: [],
	platforms: [],
	videoCodecs: [],
	audioCodecs: [],
	transcodeReasons: []
};

const EMPTY_HEATMAP: HeatmapStatsResponse = {
	range: '7d',
	fromMs: 1_700_000_000_000,
	timeZone: 'UTC',
	totalPlays: 0,
	totalWatchDurationSec: 0,
	maxCellPlays: 0,
	maxCellWatchDurationSec: 0,
	peakDayName: null,
	peakHour: null,
	cells: []
};

function analyticsMockResponse(url: string) {
	if (url === '/api/v1/stats/overview') {
		return { data: EMPTY_OVERVIEW, response: new Response(null, { status: 200 }) };
	}
	if (url === '/api/v1/stats/clients') {
		return { data: EMPTY_CLIENTS, response: new Response(null, { status: 200 }) };
	}
	if (url === '/api/v1/stats/heatmap') {
		return { data: EMPTY_HEATMAP, response: new Response(null, { status: 200 }) };
	}
	if (url === '/api/v1/history/filter-options') {
		return { data: { players: [], platforms: [] }, response: new Response(null, { status: 200 }) };
	}
	return null;
}

const pageState = vi.hoisted(() => ({ url: new URL('http://localhost/history') }));

vi.mock('$app/state', () => ({
	page: pageState
}));

vi.mock('$app/navigation', () => ({
	goto: vi.fn(),
	replaceState: vi.fn()
}));

const FROM = '2026-11-20T21:00:00.000Z';
const TO = '2026-11-20T21:59:59.999Z';

describe('History time window from the URL', () => {
	beforeEach(() => {
		authStore.loading = false;
		preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES, timeZone: 'UTC' };
		authStore.principal = {
			accountId: 'acc-1',
			username: 'admin',
			email: null,
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			authProvider: 'LOCAL',
			avatarUrl: null
		};
	});

	afterEach(() => {
		vi.restoreAllMocks();
		cleanup();
		authStore.principal = null;
		preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES };
		pageState.url = new URL('http://localhost/history');
	});

	function spyOnHistory() {
		return vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			const stats = analyticsMockResponse(url);
			if (stats) return stats;
			if (url === '/api/v1/users') {
				return { data: { users: [] }, response: new Response(null, { status: 200 }) };
			}
			return {
				data: { items: [], page: 1, pageSize: 25, totalCount: 0, totalPages: 0 },
				response: new Response(null, { status: 200 })
			};
		}) as never);
	}

	const historyQueries = (spy: ReturnType<typeof spyOnHistory>) =>
		(spy.mock.calls as unknown as Array<[string, { params: { query: Record<string, unknown> } }]>)
			.filter(([url]) => url === '/api/v1/history')
			.map(([, init]) => init.params.query);

	it('filters to the linked hour, names it in a chip, and lets the chip remove it', async () => {
		preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES, timeZone: 'UTC' };
		pageState.url = new URL(`http://localhost/history?${new URLSearchParams({ from: FROM, to: TO, serverId: 'srv-plex' })}`);
		const spy = spyOnHistory();
		render(HistoryPage);

		await waitFor(() =>
			expect(historyQueries(spy).at(-1)).toEqual(
				expect.objectContaining({ from: FROM, to: TO, serverId: 'srv-plex', page: 1 })
			)
		);
		const chip = await screen.findByTestId('history-time-window');
		expect(chip.textContent).toContain('21:00–21:59 UTC');

		await fireEvent.click(screen.getByRole('button', { name: 'Remove time filter' }));
		await waitFor(() => expect(screen.queryByTestId('history-time-window')).toBeNull());
		await waitFor(() =>
			expect(historyQueries(spy).at(-1)).toEqual(expect.objectContaining({ from: undefined, to: undefined }))
		);
		// The server filter from the same link stays
		expect(historyQueries(spy).at(-1)).toEqual(expect.objectContaining({ serverId: 'srv-plex' }));
		preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES };
	});

	it('adjusts the time window chip to the user’s profile timezone', async () => {
		preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES, timeZone: 'Europe/Berlin' };
		pageState.url = new URL(
			`http://localhost/history?${new URLSearchParams({
				from: '2026-11-20T23:00:00.000Z',
				to: '2026-11-20T23:59:59.999Z'
			})}`
		);
		spyOnHistory();
		render(HistoryPage);

		const chip = await screen.findByTestId('history-time-window');
		expect(chip.textContent).toContain('2026-11-21 · 00:00–00:59');
		preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES };
	});

	it('ignores a time bound that is not a date and shows a window that is not one hour by its ends', async () => {
		preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES, timeZone: 'UTC' };
		pageState.url = new URL(
			`http://localhost/history?${new URLSearchParams({ from: '2026-11-20T08:15:00.000Z', to: 'not-a-date' })}`
		);
		const spy = spyOnHistory();
		render(HistoryPage);

		await waitFor(() =>
			expect(historyQueries(spy).at(-1)).toEqual(
				expect.objectContaining({ from: '2026-11-20T08:15:00.000Z', to: undefined })
			)
		);
		expect((await screen.findByTestId('history-time-window')).textContent).toMatch(/since .*08:15 UTC/);

		// Clear filters clears the time window along with the other filters
		await fireEvent.click(screen.getByRole('button', { name: /Clear filters/ }));
		await waitFor(() => expect(screen.queryByTestId('history-time-window')).toBeNull());
		preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES };
	});
});

describe('History rows for users who lost access', () => {
	beforeEach(() => {
		authStore.loading = false;
		preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES, timeZone: 'UTC' };
		authStore.principal = {
			accountId: 'acc-1',
			username: 'admin',
			email: null,
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			authProvider: 'LOCAL',
			avatarUrl: null
		};
	});

	afterEach(() => {
		vi.restoreAllMocks();
		cleanup();
		authStore.principal = null;
	});

	function historyItem(id: string, user: { userId: string; displayName: string; userDeactivated: boolean }) {
		return {
			id,
			serverId: 'srv-plex',
			...user,
			username: user.displayName.toLowerCase(),
			ratingKey: `rk-${id}`,
			mediaType: 'movie',
			title: `Movie ${id}`,
			durationMs: 6_000_000,
			viewOffsetMs: 6_000_000,
			watchedDurationSec: 6_000,
			pausedDurationSec: 0,
			completionPercent: 100,
			isWatched: true,
			streamDecision: 'direct_play',
			hwTranscode: false,
			startedAtMs: 1_795_000_000_000,
			stoppedAtMs: 1_795_006_000_000
		};
	}

	it('keeps the history of a deactivated user and labels their name', async () => {
		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			const stats = analyticsMockResponse(url);
			if (stats) return stats;
			if (url === '/api/v1/users') {
				return { data: { users: [] }, response: new Response(null, { status: 200 }) };
			}
			return {
				data: {
					items: [
						historyItem('h-1', { userId: 'u-yuki', displayName: 'Yuki', userDeactivated: false }),
						historyItem('h-2', { userId: 'u-old', displayName: 'Old Roommate', userDeactivated: true })
					],
					page: 1,
					pageSize: 25,
					totalCount: 2,
					totalPages: 1
				},
				response: new Response(null, { status: 200 })
			};
		}) as never);

		render(HistoryPage);

		expect((await screen.findAllByText('Old Roommate (deactivated)')).length).toBeGreaterThan(0);
		expect(screen.getAllByText('Yuki').length).toBeGreaterThan(0);
		expect(screen.queryByText('Yuki (deactivated)')).toBeNull();
	});

	it('hides the User column, mobile user label, and single-server filter for USER principals', async () => {
		authStore.principal = {
			accountId: 'acc-viewer',
			username: 'alex',
			email: null,
			role: 'USER',
			linkedMediaUserIds: ['u-alex'],
			authSource: 'SESSION_COOKIE',
			authProvider: 'LOCAL',
			avatarUrl: null
		};
		serversStore.servers = [
			{
				id: 'srv-plex',
				name: 'Home Plex',
				serverType: 'plex',
				configured: true,
				reachable: true,
				websocketEnabled: true,
				websocketState: 'CONNECTED'
			}
		];
		serversStore.loaded = true;

		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			const stats = analyticsMockResponse(url);
			if (stats) return stats;
			return {
				data: {
					items: [historyItem('h-1', { userId: 'u-alex', displayName: 'Alex Viewer', userDeactivated: false })],
					page: 1,
					pageSize: 25,
					totalCount: 1,
					totalPages: 1
				},
				response: new Response(null, { status: 200 })
			};
		}) as never);

		render(HistoryPage);

		expect((await screen.findAllByText('Movie h-1')).length).toBeGreaterThan(0);
		expect(screen.queryByRole('columnheader', { name: 'User' })).toBeNull();
		expect(screen.queryByText(/Alex Viewer/)).toBeNull();
		expect(screen.queryByRole('group', { name: 'Filter by media server' })).toBeNull();

		// When a viewer can access two servers, the server filter bar appears
		serversStore.servers = [
			...serversStore.servers,
			{
				id: 'srv-jf',
				name: 'Studio Jellyfin',
				serverType: 'jellyfin',
				configured: true,
				reachable: true,
				websocketEnabled: true,
				websocketState: 'CONNECTED'
			}
		];
		await waitFor(() => {
			expect(screen.getByRole('group', { name: 'Filter by media server' })).toBeTruthy();
		});
		serversStore.reset();
	});

	it('labels the same play identically on desktop and phone History views without REMUX or raw decision enums', async () => {
		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			const stats = analyticsMockResponse(url);
			if (stats) return stats;
			if (url === '/api/v1/users') {
				return { data: { users: [] }, response: new Response(null, { status: 200 }) };
			}
			return {
				data: {
					items: [
						{
							...historyItem('h-ds', { userId: 'u-1', displayName: 'Alice', userDeactivated: false }),
							streamDecision: 'direct_stream',
							hwTranscode: false
						},
						{
							...historyItem('h-hw', { userId: 'u-1', displayName: 'Alice', userDeactivated: false }),
							streamDecision: 'transcode',
							hwTranscode: true
						}
					],
					page: 1,
					pageSize: 25,
					totalCount: 2,
					totalPages: 1
				},
				response: new Response(null, { status: 200 })
			};
		}) as never);

		const { container, unmount } = render(HistoryPage);

		// Desktop table renders "Direct Stream" and "HW Transcode" without mounting duplicate mobile cards
		await waitFor(() => {
			expect(screen.getAllByText('Direct Stream').length).toBe(1);
			expect(screen.getAllByText('HW Transcode').length).toBe(1);
		});

		const desktopBadges = Array.from(container.querySelectorAll('table [data-badge="status"]')).map((el) =>
			el.textContent?.trim()
		);
		expect(desktopBadges).toEqual(['Direct Stream', 'HW Transcode']);
		expect(container.querySelectorAll('[data-testid="play-row"]')).toHaveLength(0);
		expect(container.textContent).not.toContain('REMUX');
		expect(container.textContent).not.toMatch(/\b(direct_play|direct_stream|transcode)\b/);
		unmount();

		// Compact viewport (< xl) renders PlayRow cards with matching badges without mounting the desktop table
		const matchMediaSpy = vi.spyOn(window, 'matchMedia').mockImplementation(
			(query: string) =>
				({
					matches: query.includes('1279px'),
					media: query,
					onchange: null,
					addEventListener: vi.fn(),
					removeEventListener: vi.fn(),
					addListener: vi.fn(),
					removeListener: vi.fn(),
					dispatchEvent: vi.fn()
				}) as unknown as MediaQueryList
		);
		try {
			const mobileRender = render(HistoryPage);
			await waitFor(() => {
				expect(mobileRender.container.querySelectorAll('[data-testid="play-row"]')).toHaveLength(2);
			});
			const mobileBadges = Array.from(
				mobileRender.container.querySelectorAll('[data-testid="play-row"] [data-badge="status"]')
			).map((el) => el.textContent?.trim());
			expect(mobileBadges).toEqual(desktopBadges);
			expect(mobileRender.container.querySelector('table')).toBeNull();
		} finally {
			matchMediaSpy.mockRestore();
		}
	});
});

describe('History search shortcut, direct pagination, and jump to date', () => {
	beforeEach(() => {
		authStore.loading = false;
		preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES };
		authStore.principal = {
			accountId: 'acc-1',
			username: 'admin',
			email: null,
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			authProvider: 'LOCAL',
			avatarUrl: null
		};
	});

	afterEach(() => {
		vi.restoreAllMocks();
		cleanup();
		authStore.principal = null;
		preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES };
		pageState.url = new URL('http://localhost/history');
	});

	it('focuses search on `/` and ignores `/` inside inputs and select filters', async () => {
		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			const stats = analyticsMockResponse(url);
			if (stats) return stats;
			if (url === '/api/v1/users') {
				return { data: { users: [] }, response: new Response(null, { status: 200 }) };
			}
			return {
				data: { items: [], page: 1, pageSize: 25, totalCount: 800, totalPages: 32 },
				response: new Response(null, { status: 200 })
			};
		}) as never);

		render(HistoryPage);
		await screen.findByText('Page 1 of 32 · 800 total');

		const searchInput = screen.getByRole('searchbox', { name: 'Search playback history' }) as HTMLInputElement;
		expect(searchInput.getAttribute('aria-keyshortcuts')).toBe('/');

		await fireEvent.keyDown(window, { key: '/' });
		expect(document.activeElement).toBe(searchInput);

		// Does not steal focus from the Go to page numeric input or filter selects
		const pageJumpInput = screen.getByLabelText('Go to page') as HTMLInputElement;
		pageJumpInput.focus();
		await fireEvent.keyDown(pageJumpInput, { key: '/' });
		expect(document.activeElement).toBe(pageJumpInput);

		const rangeSelect = screen.getByLabelText('Filter by time range');
		rangeSelect.focus();
		await fireEvent.keyDown(rangeSelect, { key: '/' });
		expect(document.activeElement).toBe(rangeSelect);
	});

	it('navigates directly via numbered page buttons and the Go to page input with clamping', async () => {
		const spy = vi.spyOn(api, 'GET').mockImplementation((async (
			url: string,
			init?: { params?: { query?: { page?: number } } }
		) => {
			const stats = analyticsMockResponse(url);
			if (stats) return stats;
			if (url === '/api/v1/users') {
				return { data: { users: [] }, response: new Response(null, { status: 200 }) };
			}
			const reqPage = init?.params?.query?.page ?? 1;
			return {
				data: { items: [], page: reqPage, pageSize: 25, totalCount: 800, totalPages: 32 },
				response: new Response(null, { status: 200 })
			};
		}) as never);

		render(HistoryPage);
		await screen.findByText('Page 1 of 32 · 800 total');

		const page32Btn = screen.getByRole('button', { name: 'Page 32' });
		await fireEvent.click(page32Btn);
		await screen.findByText('Page 32 of 32 · 800 total');
		expect(screen.getByRole('button', { name: 'Page 32' }).getAttribute('aria-current')).toBe('page');

		const pageJumpInput = screen.getByLabelText('Go to page') as HTMLInputElement;
		await fireEvent.input(pageJumpInput, { target: { value: '14' } });
		await fireEvent.click(screen.getByRole('button', { name: 'Go' }));
		await screen.findByText('Page 14 of 32 · 800 total');

		// Clamps out-of-range page numbers to totalPages
		await fireEvent.input(pageJumpInput, { target: { value: '999' } });
		await fireEvent.click(screen.getByRole('button', { name: 'Go' }));
		await screen.findByText('Page 32 of 32 · 800 total');

		const requestedPages = (
			spy.mock.calls as unknown as Array<[string, { params?: { query?: { page?: number } } }]>
		)
			.filter(([url]) => url === '/api/v1/history')
			.map(([, init]) => init?.params?.query?.page);
		expect(requestedPages).toContain(14);
		expect(requestedPages.at(-1)).toBe(32);
	});

	it('jumps directly to the containing page for a selected date in descending, ascending, and clamped modes', async () => {
		let probeCount = 77;
		const spy = vi.spyOn(api, 'GET').mockImplementation((async (
			url: string,
			init?: { params?: { query?: Record<string, unknown> } }
		) => {
			const stats = analyticsMockResponse(url);
			if (stats) return stats;
			if (url === '/api/v1/users') {
				return { data: { users: [] }, response: new Response(null, { status: 200 }) };
			}
			const query = init?.params?.query ?? {};
			if (query.pageSize === 1 && (query.from || query.to)) {
				return {
					data: { items: [], page: 1, pageSize: 1, totalCount: probeCount, totalPages: probeCount },
					response: new Response(null, { status: 200 })
				};
			}
			const reqPage = Number(query.page ?? 1);
			return {
				data: { items: [], page: reqPage, pageSize: 25, totalCount: 200, totalPages: 8 },
				response: new Response(null, { status: 200 })
			};
		}) as never);

		render(HistoryPage);
		await screen.findByText('Page 1 of 8 · 200 total');

		// Descending (newest first): 77 newer plays -> floor(77 / 25) + 1 = page 4
		const dateInput = screen.getByLabelText('Jump to date') as HTMLInputElement;
		await fireEvent.change(dateInput, { target: { value: '2026-10-15' } });
		await screen.findByText('Page 4 of 8 · 200 total');
		expect(screen.getByTestId('history-jump-status').textContent).toContain('Jumped to page 4');

		const expectedAfter = new Date(new Date(2026, 9, 15, 23, 59, 59, 999).getTime() + 1).toISOString();
		const descProbe = (
			spy.mock.calls as unknown as Array<[string, { params?: { query?: Record<string, unknown> } }]>
		).find(([url, init]) => url === '/api/v1/history' && init?.params?.query?.pageSize === 1);
		expect(descProbe?.[1]?.params?.query?.from).toBe(expectedAfter);

		// Date older than all 200 plays clamps to page 8 with explanatory status
		probeCount = 200;
		await fireEvent.change(dateInput, { target: { value: '2020-01-01' } });
		await screen.findByText('Page 8 of 8 · 200 total');
		expect(screen.getByTestId('history-jump-status').textContent).toContain('No plays on or before');

		// Switch When column to ascending and jump again -> probes with `to = startOfDay - 1ms`
		await fireEvent.click(screen.getByRole('columnheader', { name: 'When' }).querySelector('button')!);
		await screen.findByText('Page 1 of 8 · 200 total');
		probeCount = 50; // floor(50 / 25) + 1 = page 3
		await fireEvent.change(dateInput, { target: { value: '2026-06-01' } });
		await screen.findByText('Page 3 of 8 · 200 total');

		const expectedBefore = new Date(new Date(2026, 5, 1, 0, 0, 0, 0).getTime() - 1).toISOString();
		const ascProbe = (
			spy.mock.calls as unknown as Array<[string, { params?: { query?: Record<string, unknown> } }]>
		)
			.filter(([url, init]) => url === '/api/v1/history' && init?.params?.query?.pageSize === 1)
			.at(-1);
		expect(ascProbe?.[1]?.params?.query?.to).toBe(expectedBefore);
	});

	it('keeps #history-jump-date enabled and focused while jumping, and lets Clear filters reset jumpDate, jumpStatus, and page 1', async () => {
		let resolveProbe!: (value: unknown) => void;
		vi.spyOn(api, 'GET').mockImplementation(((
			url: string,
			init?: { params?: { query?: Record<string, unknown> } }
		) => {
			const stats = analyticsMockResponse(url);
			if (stats) return Promise.resolve(stats);
			if (url === '/api/v1/users') {
				return Promise.resolve({ data: { users: [] }, response: new Response(null, { status: 200 }) });
			}
			const query = init?.params?.query ?? {};
			if (query.pageSize === 1 && (query.from || query.to)) {
				return new Promise((resolve) => {
					resolveProbe = resolve;
				});
			}
			const reqPage = Number(query.page ?? 1);
			return Promise.resolve({
				data: { items: [], page: reqPage, pageSize: 25, totalCount: 200, totalPages: 8 },
				response: new Response(null, { status: 200 })
			});
		}) as never);

		render(HistoryPage);
		await screen.findByText('Page 1 of 8 · 200 total');
		expect(screen.queryByRole('button', { name: /Clear filters/ })).toBeNull();

		const dateInput = screen.getByLabelText('Jump to date') as HTMLInputElement;
		dateInput.focus();
		expect(document.activeElement).toBe(dateInput);

		// Start jumpToDate probe: input stays enabled + focused while request is in flight and Clear filters mounts
		await fireEvent.change(dateInput, { target: { value: '2026-10-15' } });
		expect(dateInput.disabled).toBe(false);
		expect(dateInput.getAttribute('aria-busy')).toBe('true');
		expect(document.activeElement).toBe(dateInput);
		expect(screen.getByRole('button', { name: /Clear filters/ })).toBeTruthy();

		// Resolve probe -> lands on Page 4 (floor(77 / 25) + 1 = 4) and clears aria-busy
		resolveProbe({
			data: { items: [], page: 1, pageSize: 1, totalCount: 77, totalPages: 77 },
			response: new Response(null, { status: 200 })
		});
		await screen.findByText('Page 4 of 8 · 200 total');
		expect(dateInput.disabled).toBe(false);
		expect(dateInput.getAttribute('aria-busy')).toBeNull();
		expect(document.activeElement).toBe(dateInput);
		expect(screen.getByTestId('history-jump-status').textContent).toContain('Jumped to page 4');

		// Clicking Clear filters clears jumpDate, dismisses jumpStatus, hides Clear filters, and returns to Page 1
		await fireEvent.click(screen.getByRole('button', { name: /Clear filters/ }));
		await screen.findByText('Page 1 of 8 · 200 total');
		expect(dateInput.value).toBe('');
		await waitFor(() => {
			expect(screen.queryByTestId('history-jump-status')).toBeNull();
			expect(screen.queryByRole('button', { name: /Clear filters/ })).toBeNull();
		});
	});

	it('caps #history-jump-date at local today, rejects future dates without probing, and allows jumping to today', async () => {
		const formatLocalIso = (d: Date) =>
			`${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`;
		const now = new Date();
		const todayIso = formatLocalIso(now);
		const tomorrow = new Date(now.getFullYear(), now.getMonth(), now.getDate() + 1);
		const tomorrowIso = formatLocalIso(tomorrow);

		const spy = vi.spyOn(api, 'GET').mockImplementation((async (
			url: string,
			init?: { params?: { query?: Record<string, unknown> } }
		) => {
			const stats = analyticsMockResponse(url);
			if (stats) return stats;
			if (url === '/api/v1/users') {
				return { data: { users: [] }, response: new Response(null, { status: 200 }) };
			}
			const query = init?.params?.query ?? {};
			if (query.pageSize === 1 && (query.from || query.to)) {
				return {
					data: { items: [], page: 1, pageSize: 1, totalCount: 0, totalPages: 0 },
					response: new Response(null, { status: 200 })
				};
			}
			const reqPage = Number(query.page ?? 1);
			return {
				data: { items: [], page: reqPage, pageSize: 25, totalCount: 50, totalPages: 2 },
				response: new Response(null, { status: 200 })
			};
		}) as never);

		render(HistoryPage);
		await screen.findByText('Page 1 of 2 · 50 total');

		const dateInput = screen.getByLabelText('Jump to date') as HTMLInputElement;
		expect(dateInput.max).toBe(todayIso);

		const probeCalls = () =>
			(spy.mock.calls as unknown as Array<[string, { params?: { query?: Record<string, unknown> } }]>).filter(
				([url, init]) => url === '/api/v1/history' && init?.params?.query?.pageSize === 1
			);

		// Attempting to enter tomorrow does not probe the API, preserves invalid input with aria-invalid, and keeps error on Enter (F8)
		await fireEvent.input(dateInput, { target: { value: tomorrowIso } });
		expect(probeCalls()).toHaveLength(0);
		expect(dateInput.value).toBe(tomorrowIso);
		expect(dateInput.getAttribute('aria-invalid')).toBe('true');
		expect(screen.getByTestId('history-jump-status').textContent).toBe('Select today or an earlier date');
		await fireEvent.keyDown(dateInput, { key: 'Enter' });
		expect(screen.getByTestId('history-jump-status').textContent).toBe('Select today or an earlier date');

		// Selecting today succeeds, clears aria-invalid, and triggers the jump probe
		await fireEvent.change(dateInput, { target: { value: todayIso } });
		await waitFor(() => expect(probeCalls()).toHaveLength(1));
		expect(dateInput.value).toBe(todayIso);
		expect(dateInput.getAttribute('aria-invalid')).toBeNull();
		expect(screen.getByTestId('history-jump-status').textContent).toContain('Jumped to page 1');
	});

	it('formats and parses Jump to date in the user preferred dateFormat (dmy and mdy)', async () => {
		preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES, dateFormat: 'dmy' };
		try {
			vi.spyOn(api, 'GET').mockImplementation((async (
				url: string,
				init?: { params?: { query?: Record<string, unknown> } }
			) => {
				const stats = analyticsMockResponse(url);
				if (stats) return stats;
				if (url === '/api/v1/users') {
					return { data: { users: [] }, response: new Response(null, { status: 200 }) };
				}
				const query = init?.params?.query ?? {};
				if (query.pageSize === 1 && (query.from || query.to)) {
					return {
						data: { items: [], page: 1, pageSize: 1, totalCount: 77, totalPages: 77 },
						response: new Response(null, { status: 200 })
					};
				}
				const reqPage = Number(query.page ?? 1);
				return {
					data: { items: [], page: reqPage, pageSize: 25, totalCount: 200, totalPages: 8 },
					response: new Response(null, { status: 200 })
				};
			}) as never);

			render(HistoryPage);
			await screen.findByText('Page 1 of 8 · 200 total');

			const dateInput = screen.getByLabelText('Jump to date') as HTMLInputElement;
			expect(dateInput.placeholder).toBe('DD/MM/YYYY');

			await fireEvent.change(dateInput, { target: { value: '15/10/2026' } });
			await screen.findByText('Page 4 of 8 · 200 total');
			expect(dateInput.value).toBe('15/10/2026');
			expect(screen.getByTestId('history-jump-status').textContent).toContain('15/10/2026');

			// Switching preference to mdy reformats the selected date and accepts US format input
			preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES, dateFormat: 'mdy' };
			await waitFor(() => {
				expect(dateInput.placeholder).toBe('MMM D, YYYY');
				expect(dateInput.value).toBe('Oct 15, 2026');
			});

			await fireEvent.change(dateInput, { target: { value: 'Oct 5, 2026' } });
			await waitFor(() => {
				expect(dateInput.value).toBe('Oct 5, 2026');
				expect(screen.getByTestId('history-jump-status').textContent).toContain('Oct 5, 2026');
			});
		} finally {
			preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES };
		}
	});
});

describe('History ?media= deep-link modal opening', () => {
	beforeEach(() => {
		vi.mocked(goto).mockClear();
		vi.mocked(replaceState).mockClear();
		serversStore.reset();
		authStore.loading = false;
		authStore.authMode = 'local';
		authStore.principal = {
			accountId: 'acc-1',
			username: 'admin',
			email: null,
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			authProvider: 'LOCAL',
			avatarUrl: null
		};
	});

	afterEach(() => {
		vi.restoreAllMocks();
		cleanup();
		mediaDetailsModal.close();
		mediaDetailsModal.data = null;
		serversStore.reset();
		authStore.principal = null;
		pageState.url = new URL('http://localhost/history');
	});

	function mockHistoryApi() {
		return vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			const stats = analyticsMockResponse(url);
			if (stats) return stats;
			if (url === '/api/v1/users') {
				return { data: { users: [] }, response: new Response(null, { status: 200 }) };
			}
			return {
				data: { items: [], page: 1, pageSize: 25, totalCount: 0, totalPages: 0 },
				response: new Response(null, { status: 200 })
			};
		}) as never);
	}

	it('opens mediaDetailsModal preferring the Plex server ID in multi-server setups and strips only media from the URL', async () => {
		mockHistoryApi();
		const openSpy = vi.spyOn(mediaDetailsModal, 'open').mockResolvedValue(undefined);
		serversStore.loading = true;
		serversStore.loaded = false;
		pageState.url = new URL('http://localhost/history?media=123&q=Dune');

		render(HistoryPage);

		// Waits while serversStore is actively fetching so Plex server metadata is available
		await Promise.resolve();
		expect(openSpy).not.toHaveBeenCalled();

		serversStore.servers = [
			{
				id: 'srv-jf',
				name: 'Studio Jellyfin',
				serverType: 'jellyfin',
				configured: true,
				reachable: true,
				websocketEnabled: true,
				websocketState: 'CONNECTED'
			},
			{
				id: 'srv-plex',
				name: 'Home Plex',
				serverType: 'plex',
				configured: true,
				reachable: true,
				websocketEnabled: true,
				websocketState: 'CONNECTED'
			}
		];
		serversStore.loading = false;
		serversStore.loaded = true;

		await waitFor(() => {
			expect(openSpy).toHaveBeenCalledTimes(1);
		});
		expect(openSpy).toHaveBeenCalledWith('123', { serverId: 'srv-plex' });
		expect(goto).toHaveBeenCalledWith('/history?q=Dune', {
			state: {},
			shallow: true,
			replace: true
		});
		expect(replaceState).not.toHaveBeenCalled();
	});

	it('omits serverId when only one server is configured and strips media cleanly', async () => {
		mockHistoryApi();
		const openSpy = vi.spyOn(mediaDetailsModal, 'open').mockResolvedValue(undefined);
		serversStore.servers = [
			{
				id: 'srv-plex',
				name: 'Home Plex',
				serverType: 'plex',
				configured: true,
				reachable: true,
				websocketEnabled: true,
				websocketState: 'CONNECTED'
			}
		];
		serversStore.loaded = true;
		pageState.url = new URL('http://localhost/history?media=456');

		render(HistoryPage);

		await waitFor(() => {
			expect(openSpy).toHaveBeenCalledTimes(1);
		});
		expect(openSpy).toHaveBeenCalledWith('456', undefined);
		expect(goto).toHaveBeenCalledWith('/history', {
			state: {},
			shallow: true,
			replace: true
		});
		expect(replaceState).not.toHaveBeenCalled();
	});

	it('does not open the modal for unlinked USER accounts', async () => {
		mockHistoryApi();
		const openSpy = vi.spyOn(mediaDetailsModal, 'open').mockResolvedValue(undefined);
		authStore.principal = {
			accountId: 'acc-unlinked',
			username: 'guest',
			email: null,
			role: 'USER',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			authProvider: 'LOCAL',
			avatarUrl: null
		};
		pageState.url = new URL('http://localhost/history?media=123');

		render(HistoryPage);
		await Promise.resolve();

		expect(openSpy).not.toHaveBeenCalled();
		expect(goto).not.toHaveBeenCalled();
		expect(replaceState).not.toHaveBeenCalled();
	});
});

function makeRichOverview(): OverviewStatsResponse {
	const days = Array.from({ length: 20 }, (_, i) => {
		const date = i === 0 ? '2026-10-30' : `2026-11-${String(i).padStart(2, '0')}`;
		const isPeak = i === 18;
		return {
			date,
			playCount: isPeak ? 5 : 1,
			watchDurationSec: isPeak ? 5_400 : 1_200,
			media: [
				{
					ratingKey: isPeak ? 'rk-archer' : `rk-${i}`,
					mediaType: isPeak ? 'show' : 'movie',
					title: isPeak ? 'Archer (2009)' : `Movie ${i}`,
					playCount: isPeak ? 4 : 1,
					watchDurationSec: isPeak ? 4_200 : 1_200,
					users: isPeak ? ['Vehkiya', 'Alice'] : ['Vehkiya']
				}
			],
			users: isPeak
				? [
						{ userId: 'u-1', username: 'vehkiya', displayName: 'Vehkiya', deactivated: false, playCount: 3, watchDurationSec: 3_600 },
						{ userId: 'u-2', username: 'alice', displayName: 'Alice', deactivated: false, playCount: 2, watchDurationSec: 1_800 }
					]
				: [{ userId: 'u-1', username: 'vehkiya', displayName: 'Vehkiya', deactivated: false, playCount: 1, watchDurationSec: 1_200 }]
		};
	});
	return {
		range: '30d',
		fromMs: 1_700_000_000_000,
		timeZone: 'UTC',
		totalPlays: 24,
		totalWatchDurationSec: 28_200,
		activeUsers: 2,
		playsPerDay: days,
		topMovies: [],
		topShows: [],
		decisionBreakdown: {
			directPlay: 24,
			directStream: 0,
			transcode: 0,
			hwTranscode: 0,
			total: 24,
			directPlayPercent: 100,
			directStreamPercent: 0,
			transcodePercent: 0,
			hwTranscodePercent: 0
		}
	};
}

describe('History Activity Overview & Playback Log layout', () => {
	beforeEach(() => {
		authStore.loading = false;
		preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES, timeZone: 'UTC' };
		authStore.principal = {
			accountId: 'acc-1',
			username: 'admin',
			email: null,
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			authProvider: 'LOCAL',
			avatarUrl: null
		};
	});

	afterEach(() => {
		vi.restoreAllMocks();
		cleanup();
		authStore.principal = null;
		preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES };
		pageState.url = new URL('http://localhost/history');
	});

	it('renders Playback Log and Analytics as peer tabs and switches to Playback Log on heatmap drill-down', async () => {
		const openSpy = vi.spyOn(mediaDetailsModal, 'open').mockResolvedValue(undefined);
		const dayCells = Array.from({ length: 24 }, (_, hour) => ({
			date: '2026-11-20',
			dayOfWeek: 4,
			dayName: 'Fri',
			hour,
			playCount: hour === 21 ? 3 : 0,
			watchDurationSec: hour === 21 ? 5_400 : 0
		}));
		const sampleHeatmap: HeatmapStatsResponse = {
			range: '7d',
			fromMs: 1_700_000_000_000,
			timeZone: 'UTC',
			totalPlays: 3,
			totalWatchDurationSec: 5_400,
			maxCellPlays: 3,
			maxCellWatchDurationSec: 5_400,
			peakDate: '2026-11-20',
			peakDayName: 'Fri',
			peakHour: 21,
			cells: dayCells
		};
		const clientsWithPlayer: ClientStatsResponse = {
			...EMPTY_CLIENTS,
			totalPlays: 24,
			totalWatchDurationSec: 28_200,
			players: [{ name: 'Plezy', playCount: 24, watchDurationSec: 28_200, percent: 100 }]
		};

		const historyPlay: HistoryItemDto = {
			id: 'h-heat',
			serverId: 'srv-1',
			userId: 'u-1',
			username: 'vehkiya',
			displayName: 'Vehkiya',
			userDeactivated: false,
			ratingKey: 'rk-archer',
			mediaType: 'movie',
			title: 'Heat Hour Film',
			durationMs: 3_600_000,
			viewOffsetMs: 3_600_000,
			watchedDurationSec: 1_800,
			pausedDurationSec: 0,
			completionPercent: 100,
			isWatched: true,
			streamDecision: 'direct_play',
			hwTranscode: false,
			startedAtMs: Date.UTC(2026, 10, 20, 21, 0),
			stoppedAtMs: Date.UTC(2026, 10, 20, 21, 30)
		};

		const getSpy = vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/stats/overview') {
				return { data: makeRichOverview(), response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/history/filter-options') {
				return {
					data: {
						players: ['Plex Web', 'Plezy'],
						platforms: ['Chrome', 'Android']
					},
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/stats/clients') {
				return { data: clientsWithPlayer, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/stats/heatmap') {
				return { data: sampleHeatmap, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/users') {
				return { data: { users: [] }, response: new Response(null, { status: 200 }) };
			}
			return {
				data: { items: [historyPlay], page: 1, pageSize: 25, totalCount: 1, totalPages: 1 },
				response: new Response(null, { status: 200 })
			};
		}) as never);

		render(HistoryPage);

		// Defaults to Playback Log tab above the fold (F4)
		expect(screen.getByRole('tab', { name: 'Playback Log' }).getAttribute('aria-selected')).toBe('true');
		expect(screen.getByRole('heading', { name: 'Playback Log' })).toBeTruthy();

		// Switch to Analytics tab
		await fireEvent.click(screen.getByRole('tab', { name: 'Analytics' }));
		await screen.findByRole('heading', { name: 'Activity Overview' });
		expect(screen.queryByRole('heading', { name: 'Playback Log' })).toBeNull();

		await waitFor(() => {
			expect(screen.getByRole('button', { name: /2026-10-30: 1 play/ })).toBeTruthy();
		});

		const peakBar = screen.getByRole('button', { name: /2026-11-18: 5 plays/ });
		await fireEvent.click(peakBar);
		await waitFor(() => {
			expect(screen.getByText('Viewers')).toBeTruthy();
			expect(screen.getByText('Played Media')).toBeTruthy();
		});
		expect(screen.getByTestId('daily-played-media-list').className).toContain('miru-overlay-scroll');
		await fireEvent.click(screen.getByRole('button', { name: /Archer \(2009\)/ }));
		expect(openSpy).toHaveBeenCalledWith('rk-archer', expect.objectContaining({ preferSeries: true }));

		// Viewing Heatmap sits below Top Players & Apps inside Analytics (synced to 30d default overview)
		const playersHeading = screen.getByRole('heading', { name: 'Top Players & Apps' });
		const heatmapHeading = screen.getByRole('heading', { name: 'Viewing Heatmap (30d)' });
		expect(
			Boolean(playersHeading.compareDocumentPosition(heatmapHeading) & Node.DOCUMENT_POSITION_FOLLOWING)
		).toBe(true);

		// Clicking a heatmap cell and using Filter in Playback Log switches to Playback Log tab and filters in-page
		await fireEvent.click(screen.getByRole('button', { name: /21:00–21:59 UTC: 3 plays/ }));
		const filterLink = await screen.findByRole('link', { name: 'Filter in Playback Log' });
		await fireEvent.click(filterLink);

		expect(screen.getByRole('tab', { name: 'Playback Log' }).getAttribute('aria-selected')).toBe('true');
		const chip = await screen.findByTestId('history-time-window');
		expect(chip.textContent).toContain('21:00–21:59 UTC');
		await waitFor(() => {
			expect(getSpy).toHaveBeenCalledWith('/api/v1/history', {
				params: {
					query: expect.objectContaining({
						from: '2026-11-20T21:00:00.000Z',
						to: '2026-11-20T21:59:59.999Z',
						page: 1
					})
				},
				signal: expect.any(AbortSignal)
			});
		});
	});

	it('renders unified linked viewer in Plays Per Day legend and bar popover across servers', async () => {
		const unifiedOverview: OverviewStatsResponse = {
			range: '30d',
			fromMs: 1_700_000_000_000,
			timeZone: 'UTC',
			totalPlays: 5,
			totalWatchDurationSec: 5_400,
			activeUsers: 2,
			playsPerDay: [
				{
					date: '2026-11-18',
					playCount: 5,
					watchDurationSec: 5_400,
					media: [
						{
							ratingKey: 'rk-dune',
							mediaType: 'movie',
							title: 'Dune',
							playCount: 5,
							watchDurationSec: 5_400,
							users: ['Elena']
						}
					],
					users: [
						{ userId: 'acc-elena', username: 'elena', displayName: 'Elena', deactivated: false, playCount: 4, watchDurationSec: 4_200 },
						{ userId: 'u-bob', username: 'bob', displayName: 'Bob', deactivated: false, playCount: 1, watchDurationSec: 1_200 }
					]
				}
			],
			topMovies: [],
			topShows: [],
			decisionBreakdown: {
				directPlay: 5,
				directStream: 0,
				transcode: 0,
				hwTranscode: 0,
				total: 5,
				directPlayPercent: 100,
				directStreamPercent: 0,
				transcodePercent: 0,
				hwTranscodePercent: 0
			}
		};
		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/stats/overview') {
				return { data: unifiedOverview, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/history/filter-options') {
				return {
					data: {
						players: ['Plex Web', 'Plezy'],
						platforms: ['Chrome', 'Android']
					},
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/stats/clients') {
				return { data: EMPTY_CLIENTS, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/stats/heatmap') {
				return { data: EMPTY_HEATMAP, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/users') {
				return { data: { users: [] }, response: new Response(null, { status: 200 }) };
			}
			return {
				data: { items: [], page: 1, pageSize: 25, totalCount: 0, totalPages: 0 },
				response: new Response(null, { status: 200 })
			};
		}) as never);

		pageState.url = new URL('http://localhost/history?tab=analytics');
		render(HistoryPage);

		const rangeGroup = screen.getByRole('radiogroup', { name: 'Time range' });
		expect(Array.from(rangeGroup.querySelectorAll('[role="radio"]'), (el) => el.textContent?.trim())).toEqual([
			'7d',
			'30d',
			'90d'
		]);

		await waitFor(() => {
			expect(screen.getByText('5 plays · 2 active users')).toBeTruthy();
		});

		expect(screen.queryByRole('group', { name: 'Highlight viewer' })).toBeNull();
		await fireEvent.click(screen.getByRole('button', { name: 'By viewer' }));
		await waitFor(() => {
			expect(screen.getAllByText('Elena').length).toBeGreaterThanOrEqual(1);
			expect(screen.getAllByText('Bob').length).toBeGreaterThanOrEqual(1);
		});

		const bar = screen.getByRole('button', { name: /2026-11-18: 5 plays/ });
		await fireEvent.click(bar);

		await waitFor(() => {
			expect(screen.getByText('Viewers')).toBeTruthy();
			expect(screen.getByText('Played Media')).toBeTruthy();
			expect(screen.getAllByText('5 plays · 1h 30m').length).toBeGreaterThanOrEqual(1);
			expect(screen.getAllByText('Elena').length).toBeGreaterThanOrEqual(2);
			expect(screen.getAllByText('4').length).toBeGreaterThanOrEqual(1);
		});
	});

	it('labels a viewer who lost access to the server as deactivated in the legend and the day popover', async () => {
		const overview: OverviewStatsResponse = {
			range: '30d',
			fromMs: 1_700_000_000_000,
			timeZone: 'UTC',
			totalPlays: 3,
			totalWatchDurationSec: 3_600,
			activeUsers: 2,
			playsPerDay: [
				{
					date: '2026-11-18',
					playCount: 3,
					watchDurationSec: 3_600,
					media: [],
					users: [
						{ userId: 'u-yuki', username: 'yuki', displayName: 'Yuki', deactivated: false, playCount: 2, watchDurationSec: 2_400 },
						{ userId: 'u-old', username: 'old_roommate', displayName: 'Old Roommate', deactivated: true, playCount: 1, watchDurationSec: 1_200 }
					]
				}
			],
			topMovies: [],
			topShows: [],
			decisionBreakdown: {
				directPlay: 3,
				directStream: 0,
				transcode: 0,
				hwTranscode: 0,
				total: 3,
				directPlayPercent: 100,
				directStreamPercent: 0,
				transcodePercent: 0,
				hwTranscodePercent: 0
			}
		};
		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/stats/overview') {
				return { data: overview, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/history/filter-options') {
				return {
					data: {
						players: ['Plex Web', 'Plezy'],
						platforms: ['Chrome', 'Android']
					},
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/stats/clients') {
				return { data: EMPTY_CLIENTS, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/stats/heatmap') {
				return { data: EMPTY_HEATMAP, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/users') {
				return { data: { users: [] }, response: new Response(null, { status: 200 }) };
			}
			return {
				data: { items: [], page: 1, pageSize: 25, totalCount: 0, totalPages: 0 },
				response: new Response(null, { status: 200 })
			};
		}) as never);

		pageState.url = new URL('http://localhost/history?tab=analytics');
		render(HistoryPage);

		await waitFor(() => expect(screen.getByRole('button', { name: 'By viewer' })).toBeTruthy());
		await fireEvent.click(screen.getByRole('button', { name: 'By viewer' }));
		await waitFor(() => expect(screen.getAllByText('Old Roommate (deactivated)').length).toBeGreaterThanOrEqual(1));
		await fireEvent.click(screen.getByRole('button', { name: /2026-11-18: 3 plays/ }));
		await waitFor(() => {
			expect(screen.getByText('Viewers')).toBeTruthy();
			expect(screen.getAllByText('Old Roommate (deactivated)').length).toBeGreaterThanOrEqual(2);
			expect(screen.queryByText('Yuki (deactivated)')).toBeNull();
		});
	});

	it('shows dashes and "No plays in this range" on empty Direct Play and Watch Time KPIs without 0.0% or Remux jargon', async () => {
		const emptyOverview: OverviewStatsResponse = {
			...EMPTY_OVERVIEW,
			fromMs: Date.parse('2024-05-17T00:00:00Z')
		};
		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/stats/overview') {
				return { data: emptyOverview, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/history/filter-options') {
				return {
					data: {
						players: ['Plex Web', 'Plezy'],
						platforms: ['Chrome', 'Android']
					},
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/stats/clients') {
				return { data: EMPTY_CLIENTS, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/stats/heatmap') {
				return { data: EMPTY_HEATMAP, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/users') {
				return { data: { users: [] }, response: new Response(null, { status: 200 }) };
			}
			return {
				data: { items: [], page: 1, pageSize: 25, totalCount: 0, totalPages: 0 },
				response: new Response(null, { status: 200 })
			};
		}) as never);

		pageState.url = new URL('http://localhost/history?tab=analytics');
		const { container } = render(HistoryPage);

		await waitFor(() => expect(screen.getAllByText('No plays in this range').length).toBeGreaterThanOrEqual(2));
		expect(container.textContent).not.toMatch(/(?<!\d)0\.0%/);
		expect(container.textContent).not.toMatch(/\bRemux\b/i);
	});

	it('fills sparse 30d Plays Per Day with zero-play days and uses singular pluralisation with Direct Stream copy', async () => {
		const sparseOverview: OverviewStatsResponse = {
			range: '30d',
			fromMs: Date.parse('2024-05-17T00:00:00Z'),
			timeZone: 'UTC',
			totalPlays: 1,
			totalWatchDurationSec: 1_800,
			activeUsers: 1,
			playsPerDay: [
				{
					date: '2024-06-15',
					playCount: 1,
					watchDurationSec: 1_800,
					media: [
						{
							ratingKey: 'rk-1',
							mediaType: 'movie',
							title: 'Spirited Away',
							playCount: 1,
							watchDurationSec: 1_800,
							users: ['Vehkiya']
						}
					],
					users: [
						{
							userId: 'u-1',
							username: 'vehkiya',
							displayName: 'Vehkiya',
							deactivated: false,
							playCount: 1,
							watchDurationSec: 1_800
						}
					]
				}
			],
			topMovies: [],
			topShows: [],
			decisionBreakdown: {
				directPlay: 0,
				directStream: 1,
				transcode: 0,
				hwTranscode: 0,
				total: 1,
				directPlayPercent: 0,
				directStreamPercent: 100,
				transcodePercent: 0,
				hwTranscodePercent: 0
			}
		};
		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/stats/overview') {
				return { data: sparseOverview, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/history/filter-options') {
				return {
					data: {
						players: ['Plex Web', 'Plezy'],
						platforms: ['Chrome', 'Android']
					},
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/stats/clients') {
				return { data: EMPTY_CLIENTS, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/stats/heatmap') {
				return { data: EMPTY_HEATMAP, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/users') {
				return { data: { users: [] }, response: new Response(null, { status: 200 }) };
			}
			return {
				data: { items: [], page: 1, pageSize: 25, totalCount: 0, totalPages: 0 },
				response: new Response(null, { status: 200 })
			};
		}) as never);

		pageState.url = new URL('http://localhost/history?tab=analytics');
		const { container } = render(HistoryPage);

		await waitFor(() => expect(screen.getByText('1 play · 1 active user')).toBeTruthy());
		expect(container.textContent).toContain('1 Direct Stream');
		expect(container.textContent).not.toContain('Remux');

		const zeroDayButton = screen.getByRole('button', { name: /2024-05-17: 0 plays/ });
		await fireEvent.click(zeroDayButton);
		await waitFor(() => expect(screen.getByText('No plays recorded')).toBeTruthy());
	});

	it('renders Top Watched with Shows and Movies tabs (up to 5 per tab, without posters) and opens MediaDetailsModal on click', async () => {
		const openSpy = vi.spyOn(mediaDetailsModal, 'open').mockResolvedValue(undefined);
		const overviewWithTop: OverviewStatsResponse = {
			...makeRichOverview(),
			topShows: [
				{
					ratingKey: 'rk-sev',
					title: 'Severance',
					playCount: 6,
					watchDurationSec: 21_600,
					thumbUrl: '/api/v1/media/rk-sev/thumb'
				},
				{
					ratingKey: 'rk-andor',
					title: 'Andor',
					playCount: 5,
					watchDurationSec: 18_000,
					thumbUrl: null
				},
				{
					ratingKey: 'rk-shogun',
					title: 'Shogun',
					playCount: 4,
					watchDurationSec: 14_400,
					thumbUrl: null
				}
			],
			topMovies: [
				{
					ratingKey: 'rk-dune',
					title: 'Dune',
					playCount: 3,
					watchDurationSec: 9_000,
					thumbUrl: null
				},
				{
					ratingKey: 'rk-akira',
					title: 'Akira',
					playCount: 2,
					watchDurationSec: 7_200,
					thumbUrl: null
				},
				{
					ratingKey: 'rk-m3',
					title: 'Arrival',
					playCount: 2,
					watchDurationSec: 6_900,
					thumbUrl: null
				},
				{
					ratingKey: 'rk-m4',
					title: 'Blade Runner',
					playCount: 1,
					watchDurationSec: 6_800,
					thumbUrl: null
				},
				{
					ratingKey: 'rk-m5',
					title: 'Interstellar',
					playCount: 1,
					watchDurationSec: 6_500,
					thumbUrl: null
				},
				{
					ratingKey: 'rk-sixth',
					title: 'Overflow Sixth',
					playCount: 1,
					watchDurationSec: 1_800,
					thumbUrl: null
				}
			]
		};
		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/stats/overview') {
				return { data: overviewWithTop, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/history/filter-options') {
				return {
					data: {
						players: ['Plex Web', 'Plezy'],
						platforms: ['Chrome', 'Android']
					},
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/stats/clients') {
				return { data: EMPTY_CLIENTS, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/stats/heatmap') {
				return { data: EMPTY_HEATMAP, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/users') {
				return { data: { users: [] }, response: new Response(null, { status: 200 }) };
			}
			return {
				data: { items: [], page: 1, pageSize: 25, totalCount: 0, totalPages: 0 },
				response: new Response(null, { status: 200 })
			};
		}) as never);

		pageState.url = new URL('http://localhost/history?tab=analytics');
		const { container } = render(HistoryPage);

		const showBtn = await screen.findByRole('button', { name: /Severance/ });
		expect(showBtn.getAttribute('title')).toBe('View details for Severance');
		expect(container.querySelector('img[src="/api/v1/media/rk-sev/thumb"]')).toBeNull();
		expect(screen.getByRole('tab', { name: 'Shows' }).getAttribute('aria-selected')).toBe('true');
		expect(screen.queryByRole('button', { name: /Dune/ })).toBeNull();

		await fireEvent.click(showBtn);
		expect(openSpy).toHaveBeenCalledWith('rk-sev', expect.objectContaining({ preferSeries: true }));

		await fireEvent.click(screen.getByRole('tab', { name: 'Movies' }));
		const moviesPanel = screen.getByRole('tabpanel', { name: 'Movies' });
		expect(within(moviesPanel).getByText('05')).toBeTruthy();
		expect(within(moviesPanel).getByRole('button', { name: /Akira/ })).toBeTruthy();
		expect(within(moviesPanel).queryByText('Overflow Sixth')).toBeNull();

		const movieBtn = screen.getByRole('button', { name: /Dune/ });
		await fireEvent.click(movieBtn);
		expect(openSpy).toHaveBeenCalledWith('rk-dune', expect.objectContaining({ preferSeries: false }));
	});

	it('renders only non-zero segments in the Direct Play bar so 100% Direct Play fills the track without phantom gaps', async () => {
		let currentOverview: OverviewStatsResponse = makeRichOverview();
		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/stats/overview') {
				return { data: currentOverview, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/history/filter-options') {
				return {
					data: {
						players: ['Plex Web', 'Plezy'],
						platforms: ['Chrome', 'Android']
					},
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/stats/clients') {
				return { data: EMPTY_CLIENTS, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/stats/heatmap') {
				return { data: EMPTY_HEATMAP, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/users') {
				return { data: { users: [] }, response: new Response(null, { status: 200 }) };
			}
			return {
				data: { items: [], page: 1, pageSize: 25, totalCount: 0, totalPages: 0 },
				response: new Response(null, { status: 200 })
			};
		}) as never);

		pageState.url = new URL('http://localhost/history?tab=analytics');
		const { unmount } = render(HistoryPage);

		const fullBar = await screen.findByTestId('decision-breakdown-bar');
		const fullSegments = Array.from(fullBar.querySelectorAll<HTMLElement>('[data-decision-segment]'));
		expect(fullSegments.map((el) => el.dataset.decisionSegment)).toEqual(['direct-play']);
		expect(fullSegments[0].style.width).toBe('100%');
		unmount();
		clearRouteCache();

		// 99.4% Direct Play + 0.6% Transcode (0% Direct Stream) renders only the 2 active segments
		currentOverview = {
			...makeRichOverview(),
			totalPlays: 500,
			decisionBreakdown: {
				directPlay: 497,
				directStream: 0,
				transcode: 3,
				hwTranscode: 3,
				total: 500,
				directPlayPercent: 99.4,
				directStreamPercent: 0,
				transcodePercent: 0.6,
				hwTranscodePercent: 0.6
			}
		};
		render(HistoryPage);

		await waitFor(() => {
			const mixedBar = screen.getByTestId('decision-breakdown-bar');
			const mixedSegments = Array.from(mixedBar.querySelectorAll<HTMLElement>('[data-decision-segment]'));
			expect(mixedSegments.map((el) => el.dataset.decisionSegment)).toEqual(['direct-play', 'hw-transcode']);
			expect(mixedSegments.map((el) => el.style.width)).toEqual(['99.4%', '0.6%']);
		});
	});

	it('updates jump-to-date max reactively when profile timezone changes and formats 90-minute DST overlap windows', async () => {
		vi.useFakeTimers({ toFake: ['Date'] });
		try {
			// 2026-11-20T23:30:00Z is 2026-11-20 in America/Los_Angeles and 2026-11-21 in Asia/Tokyo
			vi.setSystemTime(new Date('2026-11-20T23:30:00.000Z'));
			preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES, timeZone: 'America/Los_Angeles' };
			// 90-minute Australia/Lord_Howe DST fall-back overlap for 2026-04-05 01:00..01:59
			pageState.url = new URL(
				'http://localhost/history?from=2026-04-04T14:00:00.000Z&to=2026-04-04T15:29:59.999Z'
			);
			vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
				if (url === '/api/v1/stats/overview') {
					return { data: EMPTY_OVERVIEW, response: new Response(null, { status: 200 }) };
				}
				if (url === '/api/v1/history/filter-options') {
				return {
					data: {
						players: ['Plex Web', 'Plezy'],
						platforms: ['Chrome', 'Android']
					},
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/stats/clients') {
					return { data: EMPTY_CLIENTS, response: new Response(null, { status: 200 }) };
				}
				if (url === '/api/v1/stats/heatmap') {
					return { data: EMPTY_HEATMAP, response: new Response(null, { status: 200 }) };
				}
				if (url === '/api/v1/users') {
					return { data: { users: [] }, response: new Response(null, { status: 200 }) };
				}
				return {
					data: { items: [], page: 1, pageSize: 25, totalCount: 0, totalPages: 0 },
					response: new Response(null, { status: 200 })
				};
			}) as never);

			render(HistoryPage);

			const dateInput = (await screen.findByLabelText('Jump to date')) as HTMLInputElement;
			expect(dateInput.max).toBe('2026-11-20');

			// Switching profile timezone to Asia/Tokyo updates maxJumpDate reactively without requiring focus
			preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES, timeZone: 'Asia/Tokyo' };
			await waitFor(() => {
				expect(dateInput.max).toBe('2026-11-21');
			});

			// Switching to Australia/Lord_Howe formats the 90-minute DST overlap as a single local hour slot
			preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES, timeZone: 'Australia/Lord_Howe' };
			await waitFor(() => {
				const chip = screen.getByTestId('history-time-window');
				expect(chip.textContent).toContain('2026-04-05 · 01:00–01:59');
			});
		} finally {
			vi.useRealTimers();
			preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES };
		}
	});

	it('filters, renders, and opens play details for music tracks without watched or empty video fields', async () => {
		capabilitiesStore.features = { ...capabilitiesStore.features, music: true };
		const openSpy = vi.spyOn(mediaDetailsModal, 'open').mockResolvedValue(undefined);
		const trackItems: HistoryItemDto[] = [
			{
				id: 'h-trk-1',
				serverId: 'srv-1',
				userId: 'u-1',
				username: 'alice',
				displayName: 'Alice',
				userDeactivated: false,
				ratingKey: 'trk-301',
				mediaType: 'track',
				title: 'Feather',
				parentTitle: 'Modal Soul',
				grandparentTitle: 'Nujabes',
				year: 2005,
				thumbUrl: '/api/v1/media/trk-301/thumb',
				durationMs: 175_000,
				viewOffsetMs: 175_000,
				watchedDurationSec: 175,
				pausedDurationSec: 0,
				completionPercent: 100,
				isWatched: true,
				streamDecision: 'transcode',
				videoDecision: null,
				audioDecision: 'transcode',
				hwTranscode: false,
				playerName: 'iPhone',
				playerProduct: 'Plexamp',
				playerPlatform: 'iOS',
				startedAtMs: 1_700_000_000_000,
				stoppedAtMs: 1_700_000_175_000
			}
		];
		const movieItem: HistoryItemDto = {
			id: 'h-mov-1',
			serverId: 'srv-1',
			userId: 'u-1',
			username: 'alice',
			displayName: 'Alice',
			userDeactivated: false,
			ratingKey: 'mov-101',
			mediaType: 'movie',
			title: 'Spirited Away',
			year: 2001,
			thumbUrl: '/api/v1/media/mov-101/thumb',
			durationMs: 7_500_000,
			viewOffsetMs: 7_500_000,
			watchedDurationSec: 7_500,
			pausedDurationSec: 0,
			completionPercent: 100,
			isWatched: true,
			streamDecision: 'direct_play',
			videoDecision: 'direct_play',
			audioDecision: 'direct_play',
			hwTranscode: false,
			playerName: 'Apple TV',
			playerProduct: 'Plex for Apple TV',
			playerPlatform: 'tvOS',
			startedAtMs: 1_700_001_000_000,
			stoppedAtMs: 1_700_008_500_000
		};

		const getSpy = vi.spyOn(api, 'GET').mockImplementation((async (
			url: string,
			init?: { params?: { query?: Record<string, unknown>; path?: { id?: string } } }
		) => {
			if (url === '/api/v1/stats/overview') {
				return { data: EMPTY_OVERVIEW, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/history/filter-options') {
				return {
					data: {
						players: ['Plex Web', 'Plezy'],
						platforms: ['Chrome', 'Android']
					},
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/stats/clients') {
				return {
					data: {
						...EMPTY_CLIENTS,
						totalPlays: 2,
						totalWatchDurationSec: 7_675,
						transcodeOrRemuxPlays: 1,
						players: [
							{ name: 'Plex for Apple TV', playCount: 1, watchDurationSec: 7_500, percent: 50 },
							{ name: 'Plexamp', playCount: 1, watchDurationSec: 175, percent: 50 }
						],
						videoCodecs: [{ name: 'HEVC', playCount: 1, watchDurationSec: 7_500, percent: 100 }],
						audioCodecs: [
							{ name: 'EAC3', playCount: 1, watchDurationSec: 7_500, percent: 50 },
							{ name: 'FLAC', playCount: 1, watchDurationSec: 175, percent: 50 }
						],
						transcodeReasons: [{ name: 'Audio FLAC → OPUS', playCount: 1, watchDurationSec: 175, percent: 100 }]
					},
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/stats/heatmap') {
				return { data: EMPTY_HEATMAP, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/users') {
				return { data: { users: [] }, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/history/{id}') {
				return {
					data: {
						id: 'h-trk-1',
						serverId: 'srv-1',
						userId: 'u-1',
						username: 'alice',
						displayName: 'Alice',
						userDeactivated: false,
						media: {
							ratingKey: 'trk-301',
							mediaType: 'track',
							title: 'Feather',
							parentTitle: 'Modal Soul',
							grandparentTitle: 'Nujabes',
							durationMs: 175_000
						},
						viewOffsetMs: 175_000,
						watchedDurationSec: 175,
						pausedDurationSec: 0,
						completionPercent: 100,
						isWatched: true,
						streamTech: {
							streamDecision: 'transcode',
							videoDecision: null,
							audioDecision: 'transcode',
							hwTranscode: false,
							videoCodec: null,
							audioCodec: 'flac',
							transcodeAudioCodec: 'opus',
							videoResolution: null,
							bandwidthKbps: 320,
							container: 'flac',
							transcodeContainer: 'ogg'
						},
						player: {
							playerName: 'iPhone',
							playerPlatform: 'iOS',
							playerProduct: 'Plexamp',
							location: 'wan'
						},
						startedAtMs: 1_700_000_000_000,
						stoppedAtMs: 1_700_000_175_000
					},
					response: new Response(null, { status: 200 })
				};
			}
			const mediaType = init?.params?.query?.mediaType;
			const items = mediaType === 'track' ? trackItems : [movieItem, ...trackItems];
			return {
				data: { items, page: 1, pageSize: 25, totalCount: items.length, totalPages: 1 },
				response: new Response(null, { status: 200 })
			};
		}) as never);

		render(HistoryPage);

		// Mixed initial list shows both Spirited Away and Feather (with Audio Transcode, never SW Transcode)
		await waitFor(() => expect(screen.getAllByText('Feather').length).toBeGreaterThan(0));
		expect(screen.getAllByText('Nujabes · Modal Soul').length).toBeGreaterThan(0);
		expect(screen.getAllByText('Audio Transcode').length).toBeGreaterThan(0);
		expect(within(document.querySelector('table') as HTMLElement).queryByText('SW Transcode')).toBeNull();

		// Filter to Music (mediaType = 'track') via the + Filter menu
		await fireEvent.click(screen.getByLabelText('Add filter'));
		await fireEvent.click(await screen.findByRole('menuitem', { name: 'Media Type' }));
		await fireEvent.pointerUp(await screen.findByRole('option', { name: 'Music' }));
		await waitFor(() => {
			expect(getSpy).toHaveBeenCalledWith(
				'/api/v1/history',
				expect.objectContaining({
					params: expect.objectContaining({
						query: expect.objectContaining({ mediaType: 'track' })
					})
				})
			);
		});
		expect(screen.queryByText('Spirited Away')).toBeNull();

		// Clicking title opens MediaDetailsModal
		const desktopRow = document.querySelector('table tbody tr') as HTMLElement;
		await fireEvent.click(desktopRow.querySelector('button')!);
		expect(openSpy).toHaveBeenCalledWith('trk-301', expect.objectContaining({ serverId: 'srv-1' }));

		// Clicking row opens Play Details drawer with music-appropriate copy
		await fireEvent.click(desktopRow.querySelector('td')!);
		const dialog = await screen.findByRole('dialog');
		await waitFor(() => {
			expect(dialog.textContent).toContain('Played · 100%');
		});
		expect(dialog.textContent).toContain('Played / Paused');
		expect(dialog.textContent).toContain('FLAC → OPUS · Transcode');
		expect(dialog.textContent).not.toContain('Watched ·');
		expect(dialog.textContent).not.toContain('Hardware Accel');
	});
});

describe('Transcode Root Causes drill-down and Playback Log filter coordination', () => {
	const TRANSCODE_FROM_MS = 1_793_732_137_693;
	const TRANSCODE_FROM_ISO = new Date(TRANSCODE_FROM_MS).toISOString();

	function makeTranscodeCauses(scope: 'video_transcode' | 'all_conversions'): TranscodeCausesStatsResponse {
		return {
			range: '30d',
			fromMs: TRANSCODE_FROM_MS,
			scope,
			totalPlays: 20,
			analyzedPlays: scope === 'video_transcode' ? 3 : 6,
			analyzedWatchDurationSec: 1_200,
			videoTranscodePlays: 3,
			hwTranscodePlays: 3,
			swTranscodePlays: 0,
			lightweightConversionPlays: 3,
			takeaways: [
				{
					text: '67% of video transcodes were Incompatible Video Codec (MPEG4 → H.264) on Plex Web.',
					cause: 'video_codec',
					player: 'Plex Web',
					platform: 'Chrome'
				}
			],
			causes: [
				{
					cause: 'video_codec',
					label: 'Incompatible Video Codec',
					playCount: 2,
					watchDurationSec: 800,
					percent: 66.7,
					hwCount: 2,
					swCount: 0,
					topDetails: [{ label: 'MPEG4 → H.264', playCount: 2, watchDurationSec: 800 }],
					topPlayers: ['Plex Web']
				},
				{
					cause: 'audio_codec',
					label: 'Audio Codec Transcode',
					playCount: 1,
					watchDurationSec: 400,
					percent: 33.3,
					hwCount: 1,
					swCount: 0,
					topDetails: [{ label: 'AC3', playCount: 1, watchDurationSec: 400 }],
					topPlayers: ['Plex Web']
				}
			],
			clientCauses: [
				{
					player: 'Plex Web',
					platform: 'Chrome',
					cause: 'video_codec',
					causeLabel: 'Incompatible Video Codec',
					playCount: 2,
					watchDurationSec: 800,
					percent: 66.7,
					topDetail: 'MPEG4 → H.264'
				},
				{
					player: 'Jellyfin Web',
					platform: 'Jellyfin Web',
					cause: 'audio_codec',
					causeLabel: 'Audio Codec Transcode',
					playCount: 1,
					watchDurationSec: 400,
					percent: 33.3,
					topDetail: 'EAC3 → AAC'
				}
			],
			affectedFormats: []
		};
	}

	beforeEach(() => {
		authStore.loading = false;
		preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES, timeZone: 'UTC' };
		authStore.principal = {
			accountId: 'acc-1',
			username: 'admin',
			email: null,
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			authProvider: 'LOCAL',
			avatarUrl: null
		};
	});

	afterEach(() => {
		vi.restoreAllMocks();
		cleanup();
		authStore.principal = null;
		preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES };
		pageState.url = new URL('http://localhost/history');
	});

	function mockHistoryAndStats() {
		return vi.spyOn(api, 'GET').mockImplementation((async (
			url: string,
			init?: { params?: { query?: Record<string, unknown> } }
		) => {
			if (url === '/api/v1/stats/transcode-causes') {
				const scope =
					init?.params?.query?.scope === 'all_conversions' ? 'all_conversions' : 'video_transcode';
				return {
					data: makeTranscodeCauses(scope),
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/history/filter-options') {
				return {
					data: {
						players: ['Plex Web', 'Plezy'],
						platforms: ['Chrome', 'Android']
					},
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/stats/clients') {
				return {
					data: {
						...EMPTY_CLIENTS,
						range: init?.params?.query?.range === 'all' ? 'all' : '30d',
						players: [
							{ name: 'Plex Web', playCount: 6, watchDurationSec: 2000, percent: 60 },
							{ name: 'Plezy', playCount: 4, watchDurationSec: 1500, percent: 40 }
						],
						platforms: [
							{ name: 'Chrome', playCount: 6, watchDurationSec: 2000, percent: 60 },
							{ name: 'Android', playCount: 4, watchDurationSec: 1500, percent: 40 }
						]
					},
					response: new Response(null, { status: 200 })
				};
			}
			const stats = analyticsMockResponse(url);
			if (stats) return stats;
			if (url === '/api/v1/users') {
				return {
					data: {
						users: [
							{
								id: 'u-1',
								serverId: 'srv-1',
								username: 'alice',
								displayName: 'Alice',
								totalPlays: 5,
								totalWatchDurationSec: 3600
							}
						]
					},
					response: new Response(null, { status: 200 })
				};
			}
			return {
				data: { items: [], page: 1, pageSize: 25, totalCount: 0, totalPages: 0 },
				response: new Response(null, { status: 200 })
			};
		}) as never);
	}

	function lastHistoryQuery(spy: ReturnType<typeof mockHistoryAndStats>) {
		const calls = (spy.mock.calls as unknown as Array<[string, { params: { query: Record<string, unknown> } }]>)
			.filter(([url]) => url === '/api/v1/history')
			.map(([, init]) => init.params.query);
		return calls.at(-1);
	}

	async function addFacetOption(menuLabel: string, optionLabel: string) {
		await fireEvent.click(screen.getByLabelText('Add filter'));
		await fireEvent.click(await screen.findByRole('menuitem', { name: menuLabel }));
		const option = await screen.findByRole('option', { name: optionLabel });
		if (option.tagName === 'BUTTON') {
			await fireEvent.click(option);
		} else {
			await fireEvent.pointerUp(option);
		}
	}

	it('syncs range select, editable facet pills, and clears stale filters on video_transcode drill-down', async () => {
		const spy = mockHistoryAndStats();
		render(HistoryPage);

		// Start with conflicting Playback Log filters (Direct Play + Movies + Search)
		await fireEvent.input(screen.getByLabelText('Search playback history'), { target: { value: 'Dune' } });
		await addFacetOption('Media Type', 'Movies');
		await addFacetOption('Stream Decision', 'Direct Play');
		expect(screen.queryByTestId('history-transcode-cause-facet')).toBeNull();

		// Switch to Analytics tab and click takeaway in Transcode Root Causes (video_transcode scope, 30d)
		await fireEvent.click(screen.getByRole('tab', { name: 'Analytics' }));
		const takeawayBtn = within(await screen.findByTestId('transcode-takeaways')).getByRole('button');
		await fireEvent.click(takeawayBtn);

		await waitFor(() =>
			expect(lastHistoryQuery(spy)).toEqual(
				expect.objectContaining({
					q: undefined,
					mediaType: undefined,
					decision: 'transcode',
					transcodeCause: 'video_codec',
					player: 'Plex Web',
					platform: 'Chrome',
					from: TRANSCODE_FROM_ISO,
					to: undefined
				})
			)
		);

		// Drill-down switched back to Playback Log tab cleanly
		expect(screen.getByRole('tab', { name: 'Playback Log' }).getAttribute('aria-selected')).toBe('true');

		// Range select shows Last 30d; interactive facet bar shows Decision, Cause, Player, Platform pills
		expect(screen.getByLabelText('Filter by time range').textContent).toContain('Last 30d');
		expect(screen.getByLabelText('Filter by stream decision').textContent).toContain('Transcode');
		expect(screen.getByLabelText('Filter by transcode cause').textContent).toContain('Incompatible Video Codec');
		expect(screen.getByLabelText('Filter by player').textContent).toContain('Plex Web');
		expect(screen.getByLabelText('Filter by platform').textContent).toContain('Chrome');

		// Toggle additional Cause and Player values in place via their multi-select facet pills (F1: click works on searchable facets)
		await fireEvent.click(screen.getByLabelText('Filter by transcode cause'));
		await fireEvent.click(await screen.findByRole('option', { name: 'Audio Codec Transcode' }));
		await fireEvent.click(await screen.findByRole('option', { name: 'Incompatible Video Codec' }));
		await fireEvent.keyDown(document.activeElement ?? document.body, { key: 'Escape' });
		await waitFor(() =>
			expect(lastHistoryQuery(spy)).toEqual(
				expect.objectContaining({
					decision: 'transcode',
					transcodeCause: 'audio_codec'
				})
			)
		);

		await fireEvent.click(screen.getByLabelText('Filter by player'));
		await fireEvent.pointerUp(await screen.findByRole('option', { name: 'Plezy' }));
		await fireEvent.pointerUp(await screen.findByRole('option', { name: 'Plex Web' }));
		await fireEvent.keyDown(document.activeElement ?? document.body, { key: 'Escape' });
		await waitFor(() =>
			expect(lastHistoryQuery(spy)).toEqual(
				expect.objectContaining({
					player: 'Plezy'
				})
			)
		);

		// Switching Decision from Transcode to Direct Stream keeps compatible cause (audio_codec)
		await fireEvent.click(screen.getByLabelText('Filter by stream decision'));
		await fireEvent.pointerUp(await screen.findByRole('option', { name: 'Direct Stream' }));
		await fireEvent.pointerUp(await screen.findByRole('option', { name: 'Transcode' }));
		await waitFor(() =>
			expect(lastHistoryQuery(spy)).toEqual(
				expect.objectContaining({
					decision: 'direct_stream',
					transcodeCause: 'audio_codec'
				})
			)
		);

		// Switching Decision to Direct Play only automatically clears transcodeCause and removes the Cause pill
		await fireEvent.pointerUp(await screen.findByRole('option', { name: 'Direct Play' }));
		await fireEvent.pointerUp(await screen.findByRole('option', { name: 'Direct Stream' }));
		await fireEvent.keyDown(document.activeElement ?? document.body, { key: 'Escape' });
		await waitFor(() =>
			expect(lastHistoryQuery(spy)).toEqual(
				expect.objectContaining({
					decision: 'direct_play',
					transcodeCause: undefined
				})
			)
		);
		expect(screen.queryByTestId('history-transcode-cause-facet')).toBeNull();
	});

	it('lets users add multi-select facets, keeps causes compatible with any selected decision, and clears incompatible causes', async () => {
		const spy = mockHistoryAndStats();
		render(HistoryPage);

		// Select Last 7d range directly from Range dropdown
		await fireEvent.click(screen.getByLabelText('Filter by time range'));
		await fireEvent.pointerUp(await screen.findByRole('option', { name: 'Last 7d' }));
		await waitFor(() => expect(lastHistoryQuery(spy)?.from).toBeTruthy());

		// Add Decision = Transcode, Cause = Incompatible Video Codec, Player = Plezy, Platform = Android
		await addFacetOption('Stream Decision', 'Transcode');
		await addFacetOption('Transcode Cause', 'Incompatible Video Codec');
		await addFacetOption('Player', 'Plezy');
		await addFacetOption('Platform', 'Android');

		await waitFor(() =>
			expect(lastHistoryQuery(spy)).toEqual(
				expect.objectContaining({
					decision: 'transcode',
					transcodeCause: 'video_codec',
					player: 'Plezy',
					platform: 'Android'
				})
			)
		);

		// Adding Direct Stream alongside Transcode keeps video_codec (compatible with Transcode) and sends both decisions
		await fireEvent.click(screen.getByLabelText('Filter by stream decision'));
		await fireEvent.pointerUp(await screen.findByRole('option', { name: 'Direct Stream' }));
		await waitFor(() =>
			expect(lastHistoryQuery(spy)).toEqual(
				expect.objectContaining({
					decision: ['transcode', 'direct_stream'],
					transcodeCause: 'video_codec'
				})
			)
		);
		const decisionTrigger = screen.getByLabelText('Filter by stream decision');
		expect(decisionTrigger.textContent).toContain('Transcode');
		expect(decisionTrigger.textContent).toContain('+1');
		expect(decisionTrigger.getAttribute('title')).toBe('Transcode, Direct Stream');

		// Unselecting Transcode leaves only Direct Stream -> video_codec is incompatible and clears automatically
		await fireEvent.pointerUp(await screen.findByRole('option', { name: 'Transcode' }));
		await fireEvent.keyDown(document.activeElement ?? document.body, { key: 'Escape' });
		await waitFor(() =>
			expect(lastHistoryQuery(spy)).toEqual(
				expect.objectContaining({ decision: 'direct_stream', transcodeCause: undefined })
			)
		);
		expect(screen.queryByTestId('history-transcode-cause-facet')).toBeNull();

		// Removing Platform pill clears only platform
		await fireEvent.click(screen.getByRole('button', { name: 'Remove platform filter' }));
		await waitFor(() =>
			expect(lastHistoryQuery(spy)).toEqual(
				expect.objectContaining({ player: 'Plezy', platform: undefined })
			)
		);
	});

	it('promotes recognized key:value search shorthand into multi-select facet pills while leaving movie titles with colons untouched', async () => {
		const spy = mockHistoryAndStats();
		render(HistoryPage);

		const searchBox = screen.getByLabelText('Search playback history') as HTMLInputElement;

		// Typing a whitespace-terminated multi-value token promotes straight into Decision pill
		await fireEvent.input(searchBox, { target: { value: 'decision:direct_stream,transcode ' } });
		await waitFor(() =>
			expect(lastHistoryQuery(spy)).toEqual(
				expect.objectContaining({
					decision: ['direct_stream', 'transcode'],
					q: undefined
				})
			)
		);
		expect(searchBox.value).toBe('');
		expect(screen.getByLabelText('Filter by stream decision').textContent).toContain('Direct Stream');
		expect(screen.getByLabelText('Filter by stream decision').textContent).toContain('+1');

		// Pressing Enter on combined shorthand + literal title promotes tokens and keeps the literal title
		await fireEvent.input(searchBox, { target: { value: 'type:movie,episode Star Wars: Episode IV' } });
		await fireEvent.keyDown(searchBox, { key: 'Enter' });
		await waitFor(() =>
			expect(lastHistoryQuery(spy)).toEqual(
				expect.objectContaining({
					decision: ['direct_stream', 'transcode'],
					mediaType: ['movie', 'episode'],
					q: 'Star Wars: Episode IV'
				})
			)
		);
		expect(searchBox.value).toBe('Star Wars: Episode IV');
		const quickBar = screen.getByTestId('history-quick-filters');
		expect(within(quickBar).getByRole('button', { name: 'Movies' }).getAttribute('aria-pressed')).toBe('true');
		expect(within(quickBar).getByRole('button', { name: 'Episodes' }).getAttribute('aria-pressed')).toBe('true');
		expect(screen.queryByTestId('history-media-type-facet')).toBeNull();
	});

	it('filters live after the typing cooldown on >=2-char partial shorthand without mutating the search input', async () => {
		const spy = mockHistoryAndStats();
		render(HistoryPage);

		const searchBox = screen.getByLabelText('Search playback history') as HTMLInputElement;

		// Typing `decision:tr` without space/Enter filters after cooldown while leaving input intact
		await fireEvent.input(searchBox, { target: { value: 'decision:tr' } });
		expect(searchBox.value).toBe('decision:tr');
		await waitFor(
			() =>
				expect(lastHistoryQuery(spy)).toEqual(
					expect.objectContaining({
						decision: 'transcode',
						q: undefined
					})
				),
			{ timeout: 1500 }
		);
		expect(searchBox.value).toBe('decision:tr');

		// Pressing Enter promotes the live filter cleanly onto the Transcodes quick-filter chip
		await fireEvent.keyDown(searchBox, { key: 'Enter' });
		expect(searchBox.value).toBe('');
		const quickBar = screen.getByTestId('history-quick-filters');
		expect(
			within(quickBar).getByRole('button', { name: 'Transcodes' }).getAttribute('aria-pressed')
		).toBe('true');
		expect(screen.queryByTestId('history-decision-facet')).toBeNull();

		// Typing an impossible closed-set value (e.g. user:blablabla) yields 0 plays in Playback Log and inline diagnostic hint
		await fireEvent.input(searchBox, { target: { value: 'user:blablabla' } });
		await fireEvent.keyDown(searchBox, { key: 'Enter' });
		await waitFor(() =>
			expect(screen.getByTestId('playback-log-count').textContent).toContain('0 plays')
		);
		expect(screen.getByTestId('page-header').textContent).not.toContain('0 plays');
		expect(screen.getByTestId('history-search-token-hint').textContent).toContain('user:blablabla');
	});

	it('hydrates multi-value URL filters from repeated query parameters', async () => {
		const spy = mockHistoryAndStats();
		pageState.url = new URL(
			'http://localhost/history?decision=direct_stream&decision=transcode&mediaType=movie&mediaType=episode'
		);
		render(HistoryPage);

		await waitFor(() =>
			expect(lastHistoryQuery(spy)).toEqual(
				expect.objectContaining({
					decision: ['direct_stream', 'transcode'],
					mediaType: ['movie', 'episode']
				})
			)
		);
		expect(screen.getByLabelText('Filter by stream decision').textContent).toContain('+1');
		const quickBar = screen.getByTestId('history-quick-filters');
		expect(within(quickBar).getByRole('button', { name: 'Movies' }).getAttribute('aria-pressed')).toBe('true');
		expect(within(quickBar).getByRole('button', { name: 'Episodes' }).getAttribute('aria-pressed')).toBe('true');
		expect(within(quickBar).getByRole('button', { name: 'Transcodes' }).getAttribute('aria-pressed')).toBe('true');
		expect(screen.queryByTestId('history-media-type-facet')).toBeNull();
	});

	it('stacks composable quick filters without duplicating active facet pills, swaps transcode modes, and opens + Filter cleanly', async () => {
		capabilitiesStore.features = { ...capabilitiesStore.features, music: true, liveTv: true };
		const spy = mockHistoryAndStats();
		render(HistoryPage);

		const quickBar = screen.getByTestId('history-quick-filters');
		const moviesBtn = within(quickBar).getByRole('button', { name: 'Movies' });
		const episodesBtn = within(quickBar).getByRole('button', { name: 'Episodes' });
		const musicBtn = within(quickBar).getByRole('button', { name: 'Music' });
		const liveTvBtn = within(quickBar).getByRole('button', { name: 'Live TV' });
		const transcodesBtn = within(quickBar).getByRole('button', { name: 'Transcodes' });
		const swBtn = within(quickBar).getByRole('button', { name: 'SW Transcode' });
		const last7dBtn = within(quickBar).getByRole('button', { name: 'Last 7d' });
		const last30dBtn = within(quickBar).getByRole('button', { name: 'Last 30d' });

		expect(musicBtn.getAttribute('aria-pressed')).toBe('false');
		expect(liveTvBtn.getAttribute('aria-pressed')).toBe('false');
		expect(screen.queryByTestId('history-active-filters')).toBeNull();

		// Stack Movies + Episodes + Transcodes + Last 7d while keeping the active-filters bar collapsed
		await fireEvent.click(moviesBtn);
		await fireEvent.click(episodesBtn);
		await fireEvent.click(transcodesBtn);
		await fireEvent.click(last7dBtn);

		await waitFor(() =>
			expect(lastHistoryQuery(spy)).toEqual(
				expect.objectContaining({
					mediaType: ['movie', 'episode'],
					decision: 'transcode',
					from: expect.any(String)
				})
			)
		);
		expect(moviesBtn.getAttribute('aria-pressed')).toBe('true');
		expect(episodesBtn.getAttribute('aria-pressed')).toBe('true');
		expect(transcodesBtn.getAttribute('aria-pressed')).toBe('true');
		expect(last7dBtn.getAttribute('aria-pressed')).toBe('true');
		expect(screen.getByLabelText('Filter by time range').textContent).toContain('Last 7d');
		expect(screen.queryByTestId('history-active-filters')).toBeNull();

		// Switching from Transcodes to SW Transcode swaps cleanly instead of stacking both
		await fireEvent.click(swBtn);
		await waitFor(() =>
			expect(lastHistoryQuery(spy)).toEqual(
				expect.objectContaining({
					mediaType: ['movie', 'episode'],
					decision: 'sw_transcode'
				})
			)
		);
		expect(transcodesBtn.getAttribute('aria-pressed')).toBe('false');
		expect(swBtn.getAttribute('aria-pressed')).toBe('true');

		// Switching Last 7d -> Last 30d -> off toggles cleanly back to All time
		await fireEvent.click(last30dBtn);
		expect(last7dBtn.getAttribute('aria-pressed')).toBe('false');
		expect(last30dBtn.getAttribute('aria-pressed')).toBe('true');
		await fireEvent.click(last30dBtn);
		expect(last30dBtn.getAttribute('aria-pressed')).toBe('false');
		expect(screen.getByLabelText('Filter by time range').textContent).toContain('All time');

		// Opening + Filter -> Media Type while quick chips are active mounts and opens the facet popover
		await fireEvent.click(screen.getByTestId('history-add-filter'));
		await fireEvent.click(await screen.findByRole('menuitem', { name: /Media Type/ }));
		await fireEvent.pointerUp(await screen.findByRole('option', { name: 'Music' }));
		await waitFor(() =>
			expect(lastHistoryQuery(spy)).toEqual(
				expect.objectContaining({
					mediaType: ['movie', 'episode', 'track']
				})
			)
		);
		expect(musicBtn.getAttribute('aria-pressed')).toBe('true');

		// Closing the popover collapses the redundant Type pill back onto the quick-filter chips
		await fireEvent.keyDown(document.activeElement ?? document.body, { key: 'Escape' });
		await waitFor(() => expect(screen.queryByTestId('history-active-filters')).toBeNull());

		// Inline Clear filters resets all active quick chips cleanly
		await fireEvent.click(within(quickBar).getByRole('button', { name: 'Clear filters' }));
		await waitFor(() =>
			expect(lastHistoryQuery(spy)).toEqual(
				expect.objectContaining({
					mediaType: undefined,
					decision: undefined,
					from: undefined
				})
			)
		);
		expect(moviesBtn.getAttribute('aria-pressed')).toBe('false');
		expect(swBtn.getAttribute('aria-pressed')).toBe('false');
		capabilitiesStore.reset();
	});

	it('keeps the Type facet pill visible when mediaTypes includes clip (e.g. Live Video link)', async () => {
		const spy = mockHistoryAndStats();
		pageState.url = new URL(
			'http://localhost/history?mediaType=movie&mediaType=episode&mediaType=clip'
		);
		render(HistoryPage);

		await waitFor(() =>
			expect(lastHistoryQuery(spy)).toEqual(
				expect.objectContaining({
					mediaType: ['movie', 'episode', 'clip']
				})
			)
		);
		const quickBar = screen.getByTestId('history-quick-filters');
		expect(within(quickBar).getByRole('button', { name: 'Movies' }).getAttribute('aria-pressed')).toBe('true');
		expect(within(quickBar).getByRole('button', { name: 'Episodes' }).getAttribute('aria-pressed')).toBe('true');
		expect(screen.getByTestId('history-media-type-facet')).toBeTruthy();
		expect(screen.getByLabelText('Filter by media type').textContent).toContain('+2');
	});

	it('uses Miru overlay scrollbar and preventScroll focus when opening searchable Transcode Cause filter', async () => {
		mockHistoryAndStats();
		const focusSpy = vi.spyOn(HTMLElement.prototype, 'focus');
		render(HistoryPage);

		await fireEvent.click(screen.getByTestId('history-add-filter'));
		await fireEvent.click(await screen.findByRole('menuitem', { name: /Transcode Cause/ }));

		const listbox = await screen.findByRole('listbox', { name: 'Filter by transcode cause' });
		expect(listbox.className).toContain('miru-overlay-scroll');
		expect(listbox.className).toContain('overscroll-contain');

		const searchInput = screen.getByTestId('history-transcode-cause-facet-search');
		const inputFocusCalls = focusSpy.mock.calls.filter((_, idx) => focusSpy.mock.instances[idx] === searchInput);
		expect(inputFocusCalls.length).toBeGreaterThan(0);
		for (const args of inputFocusCalls) {
			expect(args[0]).toEqual({ preventScroll: true });
		}
	});

	it('omits Decision pill on all_conversions drill-down and avoids duplicate player/platform pills', async () => {
		const spy = mockHistoryAndStats();
		pageState.url = new URL('http://localhost/history?tab=analytics');
		render(HistoryPage);

		// Switch Transcode Root Causes to All Conversions scope
		const allConvRadio = await screen.findByRole('radio', { name: /All Conversions/ });
		await fireEvent.click(allConvRadio);

		// Click Jellyfin Web (player === platform === "Jellyfin Web")
		const jellyfinBtn = await waitFor(() => {
			const buttons = within(screen.getByTestId('transcode-client-causes')).getAllByRole('button');
			const match = buttons.find((btn) => btn.textContent?.includes('Jellyfin Web'));
			expect(match).toBeTruthy();
			return match!;
		});
		await fireEvent.click(jellyfinBtn);

		await waitFor(() =>
			expect(lastHistoryQuery(spy)).toEqual(
				expect.objectContaining({
					decision: undefined,
					transcodeCause: 'audio_codec',
					player: 'Jellyfin Web',
					platform: undefined,
					from: TRANSCODE_FROM_ISO
				})
			)
		);
		expect(screen.queryByTestId('history-decision-facet')).toBeNull();
		expect(screen.getByLabelText('Filter by transcode cause').textContent).toContain('Audio Codec Transcode');
		expect(screen.getByLabelText('Filter by player').textContent).toContain('Jellyfin Web');
		expect(screen.queryByTestId('history-platform-facet')).toBeNull();
	});

	it('loads filter options from /api/v1/history/filter-options and /api/v1/users?includeStats=false without calling stats/clients?range=all', async () => {
		const spy = mockHistoryAndStats();
		render(HistoryPage);

		await waitFor(() => {
			expect(spy).toHaveBeenCalledWith('/api/v1/history/filter-options', {
				signal: expect.any(AbortSignal)
			});
			expect(spy).toHaveBeenCalledWith('/api/v1/users', {
				params: { query: { includeStats: false } },
				signal: expect.any(AbortSignal)
			});
		});

		const clientAllCalls = (
			spy.mock.calls as unknown as Array<[string, { params?: { query?: Record<string, unknown> } }]>
		).filter(([url, init]) => url === '/api/v1/stats/clients' && init?.params?.query?.range === 'all');
		expect(clientAllCalls).toHaveLength(0);
	});
});

describe('History keyset cursor pagination', () => {
	beforeEach(() => {
		authStore.loading = false;
		preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES, timeZone: 'UTC' };
		authStore.principal = {
			accountId: 'acc-1',
			username: 'admin',
			email: null,
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			authProvider: 'LOCAL',
			avatarUrl: null
		};
	});

	afterEach(() => {
		vi.restoreAllMocks();
		cleanup();
		authStore.principal = null;
		preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES };
		pageState.url = new URL('http://localhost/history');
	});

	function makeHistoryRow(id: string, stoppedAtMs: number): HistoryItemDto {
		return {
			id,
			serverId: 'srv-plex',
			userId: 'u-1',
			username: 'alice',
			displayName: 'Alice',
			userDeactivated: false,
			ratingKey: `rk-${id}`,
			mediaType: 'movie',
			title: `Movie ${id}`,
			durationMs: 6_000_000,
			viewOffsetMs: 6_000_000,
			watchedDurationSec: 6_000,
			pausedDurationSec: 0,
			completionPercent: 100,
			isWatched: true,
			streamDecision: 'direct_play',
			hwTranscode: false,
			startedAtMs: stoppedAtMs - 6_000_000,
			stoppedAtMs
		};
	}

	it('uses nextCursor on sequential Next/Prev navigation and falls back to page on direct page jumps or sort changes', async () => {
		const spy = vi.spyOn(api, 'GET').mockImplementation((async (
			url: string,
			init?: { params?: { query?: Record<string, unknown> } }
		) => {
			const stats = analyticsMockResponse(url);
			if (stats) return stats;
			if (url === '/api/v1/users') {
				return { data: { users: [] }, response: new Response(null, { status: 200 }) };
			}
			const q = init?.params?.query ?? {};
			if (q.cursor === 'cur-p2') {
				return {
					data: {
						items: [makeHistoryRow('h-p2', 1_700_000_020_000)],
						page: 1,
						pageSize: 25,
						totalCount: 250,
						totalPages: 10,
						nextCursor: 'cur-p3'
					},
					response: new Response(null, { status: 200 })
				};
			}
			if (q.cursor === 'cur-p3') {
				return {
					data: {
						items: [makeHistoryRow('h-p3', 1_700_000_010_000)],
						page: 1,
						pageSize: 25,
						totalCount: 250,
						totalPages: 10,
						nextCursor: 'cur-p4'
					},
					response: new Response(null, { status: 200 })
				};
			}
			if (q.page === 8) {
				return {
					data: {
						items: [makeHistoryRow('h-p8', 1_700_000_005_000)],
						page: 8,
						pageSize: 25,
						totalCount: 250,
						totalPages: 10,
						nextCursor: 'cur-p9'
					},
					response: new Response(null, { status: 200 })
				};
			}
			if (q.cursor === 'cur-p9') {
				return {
					data: {
						items: [makeHistoryRow('h-p9', 1_700_000_004_000)],
						page: 1,
						pageSize: 25,
						totalCount: 250,
						totalPages: 10,
						nextCursor: 'cur-p10'
					},
					response: new Response(null, { status: 200 })
				};
			}
			return {
				data: {
					items: [makeHistoryRow('h-p1', 1_700_000_030_000)],
					page: 1,
					pageSize: 25,
					totalCount: 250,
					totalPages: 10,
					nextCursor: q.sortBy === 'title' ? null : 'cur-p2'
				},
				response: new Response(null, { status: 200 })
			};
		}) as never);

		const historyQueries = () =>
			(spy.mock.calls as unknown as Array<[string, { params: { query: Record<string, unknown> } }]>)
				.filter(([url]) => url === '/api/v1/history')
				.map(([, init]) => init.params.query);

		render(HistoryPage);

		// Page 1 uses offset page=1 and caches nextCursor=cur-p2
		await screen.findByText('Movie h-p1');
		expect(historyQueries().at(-1)).toMatchObject({ page: 1, sortBy: 'stopped_at', sortDir: 'desc' });
		expect(historyQueries().at(-1)?.cursor).toBeUndefined();

		// Clicking Next sends cursor='cur-p2' without page
		await fireEvent.click(screen.getByRole('button', { name: 'Next' }));
		await screen.findByText('Movie h-p2');
		expect(historyQueries().at(-1)?.cursor).toBe('cur-p2');
		expect(historyQueries().at(-1)?.page).toBeUndefined();

		// Clicking Next again sends cursor='cur-p3' without page
		await fireEvent.click(screen.getByRole('button', { name: 'Next' }));
		await screen.findByText('Movie h-p3');
		expect(historyQueries().at(-1)?.cursor).toBe('cur-p3');
		expect(historyQueries().at(-1)?.page).toBeUndefined();

		// Clicking Prev back to page 2 reuses cached cursor='cur-p2'
		await fireEvent.click(screen.getByRole('button', { name: 'Prev' }));
		await screen.findByText('Movie h-p2');
		expect(historyQueries().at(-1)?.cursor).toBe('cur-p2');
		expect(historyQueries().at(-1)?.page).toBeUndefined();

		// Direct jump to unvisited page 8 falls back to page=8
		const jumpInput = screen.getByLabelText('Go to page');
		await fireEvent.input(jumpInput, { target: { value: '8' } });
		await fireEvent.submit(jumpInput.closest('form')!);
		await screen.findByText('Movie h-p8');
		expect(historyQueries().at(-1)?.page).toBe(8);
		expect(historyQueries().at(-1)?.cursor).toBeUndefined();

		// Clicking Next from page 8 immediately resumes cursor pagination with 'cur-p9'
		await fireEvent.click(screen.getByRole('button', { name: 'Next' }));
		await screen.findByText('Movie h-p9');
		expect(historyQueries().at(-1)?.cursor).toBe('cur-p9');
		expect(historyQueries().at(-1)?.page).toBeUndefined();

		// Switching sort to title clears cached cursors and resets to page=1
		await fireEvent.click(screen.getByRole('button', { name: 'Media' }));
		await waitFor(() =>
			expect(historyQueries().at(-1)).toMatchObject({ sortBy: 'title', sortDir: 'asc', page: 1 })
		);
		expect(historyQueries().at(-1)?.cursor).toBeUndefined();
	});
});

describe('History P1 critique fixes (F1–F9)', () => {
	beforeEach(() => {
		vi.mocked(replaceState).mockClear();
		serversStore.reset();
		authStore.loading = false;
		preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES, timeZone: 'UTC' };
		authStore.principal = {
			accountId: 'acc-1',
			username: 'admin',
			email: null,
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			authProvider: 'LOCAL',
			avatarUrl: null
		};
	});

	afterEach(() => {
		vi.restoreAllMocks();
		cleanup();
		serversStore.reset();
		authStore.principal = null;
		preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES };
		pageState.url = new URL('http://localhost/history');
	});

	it('isolates clientsQuery and heatmapQuery errors without hiding healthy analytics panels (F1, F6)', async () => {
		let heatmapAttempts = 0;
		let clientsAttempts = 0;
		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/stats/overview') {
				return {
					data: {
						...EMPTY_OVERVIEW,
						totalPlays: 42,
						totalWatchDurationSec: 72_000,
						activeUsers: 3,
						decisionBreakdown: {
							directPlay: 30,
							directStream: 7,
							transcode: 5,
							hwTranscode: 4,
							total: 42,
							directPlayPercent: 71.4,
							directStreamPercent: 16.7,
							transcodePercent: 11.9,
							hwTranscodePercent: 80
						}
					},
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/stats/clients') {
				clientsAttempts++;
				return {
					error: { title: 'Internal Error', status: 500, detail: 'Clients endpoint failed' },
					response: new Response(null, { status: 500 })
				};
			}
			if (url === '/api/v1/stats/transcode-causes') {
				return {
					data: {
						range: '30d',
						fromMs: 1_700_000_000_000,
						scope: 'video_transcode',
						totalPlays: 42,
						analyzedPlays: 5,
						analyzedWatchDurationSec: 9_000,
						videoTranscodePlays: 5,
						hwTranscodePlays: 4,
						swTranscodePlays: 1,
						lightweightConversionPlays: 7,
						takeaways: [],
						causes: [],
						clientCauses: [],
						affectedFormats: []
					} satisfies TranscodeCausesStatsResponse,
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/stats/heatmap') {
				heatmapAttempts++;
				return {
					error: { title: 'Internal Error', status: 500, detail: 'Heatmap endpoint failed' },
					response: new Response(null, { status: 500 })
				};
			}
			if (url === '/api/v1/users') {
				return { data: { users: [] }, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/history/filter-options') {
				return { data: { players: [], platforms: [] }, response: new Response(null, { status: 200 }) };
			}
			return {
				data: { items: [], page: 1, pageSize: 25, totalCount: 0, totalPages: 0 },
				response: new Response(null, { status: 200 })
			};
		}) as never);

		pageState.url = new URL('http://localhost/history?tab=analytics');
		render(HistoryPage);

		// Healthy overview KPIs & Transcode Root Causes stay visible
		expect(await screen.findByText('71.4%')).toBeTruthy();
		expect(screen.getByText('Transcode Root Causes')).toBeTruthy();

		// Clients & Codecs error is isolated inside ClientsCodecsPanel with Retry
		const clientsErr = await screen.findByTestId('clients-codecs-error');
		expect(clientsErr.textContent).toContain('Clients endpoint failed');
		await fireEvent.click(within(clientsErr).getByRole('button', { name: 'Retry' }));
		await waitFor(() => expect(clientsAttempts).toBe(2));

		// ViewingHeatmap error renders inline alert + Retry instead of fake "No plays in this range"
		const heatmapErr = await screen.findByTestId('heatmap-error');
		expect(heatmapErr.textContent).toContain('Heatmap endpoint failed');
		await fireEvent.click(within(heatmapErr).getByRole('button', { name: 'Retry' }));
		await waitFor(() => expect(heatmapAttempts).toBe(2));
	});

	it('syncs Playback Log filters, sort, page, server, and analytics ranges to URL and strips cleared params (F2)', async () => {
		const spy = vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			const stats = analyticsMockResponse(url);
			if (stats) return stats;
			if (url === '/api/v1/users') {
				return { data: { users: [] }, response: new Response(null, { status: 200 }) };
			}
			return {
				data: { items: [], page: 1, pageSize: 25, totalCount: 50, totalPages: 2 },
				response: new Response(null, { status: 200 })
			};
		}) as never);

		render(HistoryPage);
		await screen.findByTestId('playback-log-count');
		vi.mocked(goto).mockClear();
		vi.mocked(replaceState).mockClear();

		const shallowOpts = { state: {}, shallow: true, replace: true };

		// Search shorthand promotes decision:sw -> syncs decision=sw_transcode to URL via shallow goto (F29)
		const searchBox = screen.getByLabelText('Search playback history');
		await fireEvent.input(searchBox, { target: { value: 'decision:sw ' } });
		await waitFor(() =>
			expect(vi.mocked(goto)).toHaveBeenCalledWith('/history?decision=sw_transcode', shallowOpts)
		);
		expect(replaceState).not.toHaveBeenCalled();

		// Switch to Analytics tab -> syncs tab=analytics, then changing Overview range to 90d & Heatmap to 7d syncs cleanly
		await fireEvent.click(screen.getByRole('tab', { name: 'Analytics' }));
		await fireEvent.click(
			within(screen.getByRole('radiogroup', { name: 'Time range' })).getByRole('radio', { name: '90d' })
		);
		await waitFor(() =>
			expect(vi.mocked(goto)).toHaveBeenLastCalledWith(
				'/history?tab=analytics&decision=sw_transcode&overviewRange=90d',
				shallowOpts
			)
		);
		await fireEvent.click(
			within(screen.getByRole('radiogroup', { name: 'Heatmap time range' })).getByRole('radio', { name: '7d' })
		);
		await waitFor(() =>
			expect(vi.mocked(goto)).toHaveBeenLastCalledWith(
				'/history?tab=analytics&decision=sw_transcode&overviewRange=90d&heatmapRange=7d',
				shallowOpts
			)
		);

		// Switch back to Playback Log tab -> omits default tab param, then sort by title & clear filters
		await fireEvent.click(screen.getByRole('tab', { name: 'Playback Log' }));
		await fireEvent.click(screen.getByRole('button', { name: 'Media' }));
		await waitFor(() =>
			expect(vi.mocked(goto)).toHaveBeenLastCalledWith(
				'/history?decision=sw_transcode&sortBy=title&sortDir=asc&overviewRange=90d&heatmapRange=7d',
				shallowOpts
			)
		);

		// Clear filters removes decision cleanly while preserving analytics ranges
		await fireEvent.click(screen.getAllByRole('button', { name: /Clear filters/ })[0]);
		await waitFor(() =>
			expect(vi.mocked(goto)).toHaveBeenLastCalledWith(
				'/history?sortBy=title&sortDir=asc&overviewRange=90d&heatmapRange=7d',
				shallowOpts
			)
		);

		// Switching overview back to default (30d) re-syncs heatmap to 30d and strips both params cleanly
		await fireEvent.click(screen.getByRole('tab', { name: 'Analytics' }));
		const overviewGroup = screen.getByRole('radiogroup', { name: 'Time range' });
		await fireEvent.click(within(overviewGroup).getByRole('radio', { name: '30d' }));
		await waitFor(() =>
			expect(vi.mocked(goto)).toHaveBeenLastCalledWith(
				'/history?tab=analytics&sortBy=title&sortDir=asc',
				shallowOpts
			)
		);

		// Verify hydrating range, sort, page, overviewRange, and heatmapRange from URL on initial render
		cleanup();
		clearRouteCache();
		spy.mockClear();
		pageState.url = new URL(
			'http://localhost/history?decision=sw_transcode&range=7d&sortBy=watched_duration&sortDir=asc&page=2&overviewRange=90d&heatmapRange=30d'
		);
		render(HistoryPage);

		await waitFor(() => {
			const calls = (
				spy.mock.calls as unknown as Array<[string, { params?: { query?: Record<string, unknown> } }]>
			);
			const lastHist = calls.filter(([u]) => u === '/api/v1/history').at(-1)?.[1]?.params?.query;
			expect(lastHist).toMatchObject({
				decision: 'sw_transcode',
				sortBy: 'watched_duration',
				sortDir: 'asc',
				page: 2
			});
			expect(typeof lastHist?.from).toBe('string');
		});

		// Switching to Analytics tab reflects hydrated overviewRange=90d & heatmapRange=30d
		await fireEvent.click(screen.getByRole('tab', { name: 'Analytics' }));
		await waitFor(() => {
			const calls = (
				spy.mock.calls as unknown as Array<[string, { params?: { query?: Record<string, unknown> } }]>
			);
			expect(calls.some(([u, i]) => u === '/api/v1/stats/overview' && i?.params?.query?.range === '90d')).toBe(true);
			expect(calls.some(([u, i]) => u === '/api/v1/stats/heatmap' && i?.params?.query?.range === '30d')).toBe(true);
		});
	});

	it('keeps active server scope visible in Playback Log and decouples Clear filters from resetting serverId (F3)', async () => {
		serversStore.servers = [
			{
				id: 'srv-plex',
				name: 'Home Plex',
				serverType: 'plex',
				configured: true,
				reachable: true,
				websocketEnabled: true,
				websocketState: 'CONNECTED'
			},
			{
				id: 'srv-jf',
				name: 'Studio Jellyfin',
				serverType: 'jellyfin',
				configured: true,
				reachable: true,
				websocketEnabled: true,
				websocketState: 'CONNECTED'
			}
		];
		serversStore.loaded = true;

		const spy = vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			const stats = analyticsMockResponse(url);
			if (stats) return stats;
			if (url === '/api/v1/users') {
				return { data: { users: [] }, response: new Response(null, { status: 200 }) };
			}
			return {
				data: { items: [], page: 1, pageSize: 25, totalCount: 0, totalPages: 0 },
				response: new Response(null, { status: 200 })
			};
		}) as never);

		pageState.url = new URL('http://localhost/history?serverId=srv-plex&q=Dune');
		render(HistoryPage);

		const serverChip = await screen.findByTestId('playback-log-server-scope');
		expect(serverChip.textContent).toContain('Home Plex');

		// Clicking Clear filters clears search q but KEEPS selectedServerId = srv-plex
		await fireEvent.click(screen.getAllByRole('button', { name: /Clear filters/ })[0]);
		await waitFor(() => {
			const lastHist = (
				spy.mock.calls as unknown as Array<[string, { params?: { query?: Record<string, unknown> } }]>
			)
				.filter(([u]) => u === '/api/v1/history')
				.at(-1)?.[1]?.params?.query;
			expect(lastHist).toMatchObject({ serverId: 'srv-plex', q: undefined });
		});
		expect(screen.getByTestId('playback-log-server-scope').textContent).toContain('Home Plex');

		// Clearing the server chip explicitly resets serverId to All Servers
		await fireEvent.click(screen.getByRole('button', { name: 'Clear server filter (Home Plex)' }));
		await waitFor(() => expect(screen.queryByTestId('playback-log-server-scope')).toBeNull());
		await waitFor(() => {
			const lastHist = (
				spy.mock.calls as unknown as Array<[string, { params?: { query?: Record<string, unknown> } }]>
			)
				.filter(([u]) => u === '/api/v1/history')
				.at(-1)?.[1]?.params?.query;
			expect(lastHist?.serverId).toBeUndefined();
		});
	});

	it('drills down into SW Transcode from TranscodeCausesPanel, opens search syntax help, and keeps PageHeader immutable (F5, F8, F9)', async () => {
		const spy = vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			const stats = analyticsMockResponse(url);
			if (stats) return stats;
			if (url === '/api/v1/stats/transcode-causes') {
				return {
					data: {
						range: '30d',
						fromMs: 1_700_000_000_000,
						scope: 'video_transcode',
						totalPlays: 20,
						analyzedPlays: 10,
						analyzedWatchDurationSec: 18_000,
						videoTranscodePlays: 10,
						hwTranscodePlays: 7,
						swTranscodePlays: 3,
						lightweightConversionPlays: 0,
						takeaways: [],
						causes: [
							{
								cause: 'video_codec',
								label: 'Incompatible Video Codec',
								playCount: 10,
								watchDurationSec: 18_000,
								percent: 100,
								hwCount: 7,
								swCount: 3,
								topDetails: [],
								topPlayers: ['Plex Web']
							}
						],
						clientCauses: [],
						affectedFormats: []
					} satisfies TranscodeCausesStatsResponse,
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/users') {
				return { data: { users: [] }, response: new Response(null, { status: 200 }) };
			}
			return {
				data: { items: [], page: 1, pageSize: 25, totalCount: 3, totalPages: 1 },
				response: new Response(null, { status: 200 })
			};
		}) as never);

		render(HistoryPage);

		// F8 & F24: PageHeader does not display filtered log totalCount; Playback Log header displays count with scope suffix
		await waitFor(() =>
			expect(screen.getByTestId('playback-log-count').textContent?.trim()).toBe('3 plays · All time')
		);
		expect(screen.getByTestId('page-header').textContent).not.toContain('3 plays');

		// F5: Clicking SW 3 in TranscodeCausesPanel (inside Analytics tab) switches back to Playback Log with decision=sw_transcode
		await fireEvent.click(screen.getByRole('tab', { name: 'Analytics' }));
		const swBtn = await screen.findByTestId('filter-sw-transcode');
		await fireEvent.click(swBtn);
		await waitFor(() => {
			const lastHist = (
				spy.mock.calls as unknown as Array<[string, { params?: { query?: Record<string, unknown> } }]>
			)
				.filter(([u]) => u === '/api/v1/history')
				.at(-1)?.[1]?.params?.query;
			expect(lastHist?.decision).toBe('sw_transcode');
		});
		const quickBar = screen.getByTestId('history-quick-filters');
		expect(
			within(quickBar).getByRole('button', { name: 'SW Transcode' }).getAttribute('aria-pressed')
		).toBe('true');
		expect(screen.queryByTestId('history-decision-facet')).toBeNull();

		// F9 & F21: Search syntax help popover opens with all 9 cause aliases + clip + clickable examples, and returns focus on Escape
		const helpTrigger = screen.getByTestId('history-search-help-trigger');
		helpTrigger.focus();
		await fireEvent.click(helpTrigger);
		const helpPopover = await screen.findByTestId('history-search-help-popover');
		expect(helpPopover.textContent).toContain('decision: / is:');
		expect(helpPopover.textContent).toContain('hw, sw');
		expect(helpPopover.textContent).toContain('clip');
		expect(helpPopover.textContent).toContain('channels');
		await fireEvent.keyDown(document.activeElement ?? document.body, { key: 'Escape' });
		await waitFor(() => expect(screen.queryByTestId('history-search-help-popover')).toBeNull());
		expect(document.activeElement).toBe(helpTrigger);

		// F14: Unrecognized closed-set token shows ONE deduplicated diagnostic hint inside EmptyState with suggestion chips
		const searchBox = screen.getByLabelText('Search playback history');
		await fireEvent.input(searchBox, { target: { value: 'decision:bogus' } });
		await fireEvent.keyDown(searchBox, { key: 'Enter' });
		const hints = await screen.findAllByTestId('history-search-token-hint');
		expect(hints).toHaveLength(1);
		expect(hints[0].textContent).toContain('decision:bogus');
		expect(hints[0].textContent).toContain('hw_transcode');
		expect(screen.getByText('Unrecognized search filter')).toBeTruthy();
	});
});

describe('History Wave 2 critique fixes (F10–F25)', () => {
	beforeEach(() => {
		vi.mocked(goto).mockClear();
		vi.mocked(replaceState).mockClear();
		serversStore.reset();
		authStore.loading = false;
		preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES, timeZone: 'UTC' };
		authStore.principal = {
			accountId: 'acc-1',
			username: 'admin',
			email: null,
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			authProvider: 'LOCAL',
			avatarUrl: null
		};
	});

	afterEach(() => {
		vi.restoreAllMocks();
		cleanup();
		serversStore.reset();
		authStore.principal = null;
		preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES };
		pageState.url = new URL('http://localhost/history');
	});

	it('supports Custom range… date picker, reports cleared range/sort in jumpStatus, and highlights matching jumpDate rows (F10, F24)', async () => {
		const targetStopMs = Date.UTC(2026, 9, 15, 18, 30, 0);
		const otherStopMs = Date.UTC(2026, 9, 14, 18, 30, 0);
		const sampleItems = [
			{
				id: 'h-match',
				serverId: 'srv-1',
				userId: 'u-1',
				ratingKey: 'rk-1',
				mediaType: 'movie',
				title: 'Match Movie',
				durationMs: 3_600_000,
				viewOffsetMs: 3_600_000,
				watchedDurationSec: 3_600,
				pausedDurationSec: 0,
				completionPercent: 100,
				isWatched: true,
				streamDecision: 'direct_play',
				hwTranscode: false,
				startedAtMs: targetStopMs - 3_600_000,
				stoppedAtMs: targetStopMs
			},
			{
				id: 'h-other',
				serverId: 'srv-1',
				userId: 'u-1',
				ratingKey: 'rk-2',
				mediaType: 'movie',
				title: 'Other Movie',
				durationMs: 3_600_000,
				viewOffsetMs: 3_600_000,
				watchedDurationSec: 3_600,
				pausedDurationSec: 0,
				completionPercent: 100,
				isWatched: true,
				streamDecision: 'direct_play',
				hwTranscode: false,
				startedAtMs: otherStopMs - 3_600_000,
				stoppedAtMs: otherStopMs
			}
		];

		const spy = vi.spyOn(api, 'GET').mockImplementation((async (url: string, init?: { params?: { query?: Record<string, unknown> } }) => {
			const stats = analyticsMockResponse(url);
			if (stats) return stats;
			if (url === '/api/v1/users') {
				return { data: { users: [] }, response: new Response(null, { status: 200 }) };
			}
			const query = init?.params?.query;
			if (query?.pageSize === 1 && query?.from) {
				return {
					data: { items: [], page: 1, pageSize: 1, totalCount: 0, totalPages: 0 },
					response: new Response(null, { status: 200 })
				};
			}
			return {
				data: { items: sampleItems, page: 1, pageSize: 25, totalCount: 2, totalPages: 1 },
				response: new Response(null, { status: 200 })
			};
		}) as never);

		render(HistoryPage);
		await screen.findByText('Match Movie');

		// 1. Custom range… inside Time range opens start/end date picker and applies from/to params
		await fireEvent.click(screen.getByLabelText('Filter by time range'));
		await fireEvent.pointerUp(await screen.findByRole('option', { name: 'Custom range…' }));
		const panel = await screen.findByTestId('history-custom-range-panel');
		await fireEvent.change(within(panel).getByLabelText('Start date'), { target: { value: '2026-10-10' } });
		await fireEvent.change(within(panel).getByLabelText('End date'), { target: { value: '2026-10-15' } });
		await fireEvent.click(within(panel).getByRole('button', { name: 'Apply range' }));

		await waitFor(() => {
			const lastHist = (
				spy.mock.calls as unknown as Array<[string, { params?: { query?: Record<string, unknown> } }]>
			)
				.filter(([u]) => u === '/api/v1/history')
				.at(-1)?.[1]?.params?.query;
			expect(lastHist?.from).toBe('2026-10-10T00:00:00.000Z');
			expect(lastHist?.to).toBe('2026-10-15T23:59:59.999Z');
		});

		// 2. Sort by Media, then Jump to date -> status clarifies cleared range & sort, and matching row highlights
		await fireEvent.click(screen.getByRole('button', { name: 'Media' }));
		const jumpInput = screen.getByLabelText('Jump to date') as HTMLInputElement;
		await fireEvent.change(jumpInput, { target: { value: '2026-10-15' } });

		const status = await screen.findByTestId('history-jump-status');
		expect(status.textContent).toContain('time range reset to All time');
		expect(status.textContent).toContain('sort reset to When');

		const matchRow = screen.getByText('Match Movie').closest('tr');
		const otherRow = screen.getByText('Other Movie').closest('tr');
		expect(matchRow?.getAttribute('data-jump-match')).toBe('true');
		expect(otherRow?.getAttribute('data-jump-match')).toBeNull();
	});

	it('maps Overview Direct Play segments accurately with swatch dots, splits HW/SW transcodes, and maps Audio Transcode to bg-direct-stream (F14)', async () => {
		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/stats/overview') {
				return {
					data: {
						...EMPTY_OVERVIEW,
						totalPlays: 100,
						totalWatchDurationSec: 36_000,
						activeUsers: 4,
						decisionBreakdown: {
							directPlay: 50,
							directStream: 10,
							audioTranscode: 10,
							transcode: 40,
							hwTranscode: 20,
							total: 100,
							directPlayPercent: 50,
							directStreamPercent: 10,
							audioTranscodePercent: 10,
							transcodePercent: 40,
							hwTranscodePercent: 50
						}
					},
					response: new Response(null, { status: 200 })
				};
			}
			const stats = analyticsMockResponse(url);
			if (stats) return stats;
			if (url === '/api/v1/users') {
				return { data: { users: [] }, response: new Response(null, { status: 200 }) };
			}
			return {
				data: { items: [], page: 1, pageSize: 25, totalCount: 0, totalPages: 0 },
				response: new Response(null, { status: 200 })
			};
		}) as never);

		pageState.url = new URL('http://localhost/history?tab=analytics');
		render(HistoryPage);
		const bar = await screen.findByTestId('decision-breakdown-bar');
		const segments = Array.from(bar.querySelectorAll<HTMLElement>('[data-decision-segment]'));
		expect(segments.map((el) => el.dataset.decisionSegment)).toEqual([
			'direct-play',
			'direct-stream',
			'audio-transcode',
			'hw-transcode',
			'sw-transcode'
		]);
		// F9: Audio Transcode uses hollow ring swatch distinct from solid Direct Stream
		expect(segments[1].className).toContain('bg-direct-stream');
		expect(segments[1].className).not.toContain('ring-direct-stream');
		expect(segments[2].className).toContain('bg-direct-stream-soft');
		expect(segments[2].className).toContain('ring-direct-stream');
		expect(segments[2].className).not.toContain('bg-accent');
		expect(segments[3].className).toContain('bg-hw-transcode');
		expect(segments[4].className).toContain('bg-sw-transcode');

		const summary = screen.getByTestId('decision-breakdown-summary');
		expect(summary.textContent).toContain('50 Direct Play');
		expect(summary.textContent).toContain('10 Direct Stream');
		expect(summary.textContent).toContain('10 Audio Transcode');
		expect(summary.textContent).toContain('20 HW Transcode');
		expect(summary.textContent).toContain('10 SW Transcode');
		expect(summary.querySelectorAll('[data-decision-summary] .rounded-full')).toHaveLength(5);
	});

	it('toggles active cause/decision drill-downs off and shows an undoable banner when replacing prior filters (F13)', async () => {
		const spy = vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/stats/transcode-causes') {
				return {
					data: {
						range: '30d',
						fromMs: 1_700_000_000_000,
						scope: 'video_transcode',
						totalPlays: 20,
						analyzedPlays: 5,
						analyzedWatchDurationSec: 9_000,
						videoTranscodePlays: 5,
						hwTranscodePlays: 2,
						swTranscodePlays: 3,
						lightweightConversionPlays: 0,
						takeaways: [],
						causes: [
							{
								cause: 'subtitle_burn_in',
								label: 'Subtitle Burn-in',
								playCount: 5,
								watchDurationSec: 9_000,
								percent: 100,
								hwCount: 2,
								swCount: 3,
								topDetails: [],
								topPlayers: ['Plex Web']
							}
						],
						clientCauses: [],
						affectedFormats: []
					} satisfies TranscodeCausesStatsResponse,
					response: new Response(null, { status: 200 })
				};
			}
			const stats = analyticsMockResponse(url);
			if (stats) return stats;
			if (url === '/api/v1/users') {
				return { data: { users: [] }, response: new Response(null, { status: 200 }) };
			}
			return {
				data: { items: [], page: 1, pageSize: 25, totalCount: 0, totalPages: 0 },
				response: new Response(null, { status: 200 })
			};
		}) as never);

		render(HistoryPage);

		// Start with an active filter (decision:direct_play) on Playback Log tab
		const searchBox = screen.getByLabelText('Search playback history');
		await fireEvent.input(searchBox, { target: { value: 'decision:dp ' } });
		await waitFor(() =>
			expect(screen.getByLabelText('Filter by stream decision').textContent).toContain('Direct Play')
		);

		// Switch to Analytics tab and drill down into Subtitle Burn-in -> switches back to Playback Log and renders undo banner
		await fireEvent.click(screen.getByRole('tab', { name: 'Analytics' }));
		await screen.findByTestId('transcode-causes-list');
		const causeRow = screen
			.getByTestId('transcode-causes-list')
			.querySelector<HTMLButtonElement>('[data-cause-row="subtitle_burn_in"]')!;
		await fireEvent.click(causeRow);
		const banner = await screen.findByTestId('history-drilldown-banner');
		expect(banner.textContent).toContain('Subtitle Burn-in');

		// Undo restores Direct Play and dismisses the banner
		await fireEvent.click(within(banner).getByRole('button', { name: 'Undo' }));
		await waitFor(() => expect(screen.queryByTestId('history-drilldown-banner')).toBeNull());
		expect(screen.getByLabelText('Filter by stream decision').textContent).toContain('Direct Play');

		// Switch back to Analytics, drill down again, return to Analytics, and click active cause row to toggle it off
		await fireEvent.click(screen.getByRole('tab', { name: 'Analytics' }));
		const causeRow2 = (await screen.findByTestId('transcode-causes-list')).querySelector<HTMLButtonElement>(
			'[data-cause-row="subtitle_burn_in"]'
		)!;
		await fireEvent.click(causeRow2);
		await screen.findByTestId('history-drilldown-banner');
		await fireEvent.click(screen.getByRole('tab', { name: 'Analytics' }));
		const activeCauseRow = (await screen.findByTestId('transcode-causes-list')).querySelector<HTMLButtonElement>(
			'[data-cause-row="subtitle_burn_in"]'
		)!;
		expect(activeCauseRow.getAttribute('aria-current')).toBe('true');
		await fireEvent.click(activeCauseRow);
		await waitFor(() => expect(activeCauseRow.getAttribute('aria-current')).toBeNull());
		// Staying on Analytics does not trigger a background Playback Log fetch; returning to Playback Log applies the cleared filter
		const histCallsBeforeLogTab = (
			spy.mock.calls as unknown as Array<[string, { params?: { query?: Record<string, unknown> } }]>
		).filter(([u]) => u === '/api/v1/history').length;
		await fireEvent.click(screen.getByRole('tab', { name: 'Playback Log' }));
		await waitFor(() => {
			const histCalls = (
				spy.mock.calls as unknown as Array<[string, { params?: { query?: Record<string, unknown> } }]>
			).filter(([u]) => u === '/api/v1/history');
			expect(histCalls.length).toBeGreaterThan(histCallsBeforeLogTab);
			expect(histCalls.at(-1)?.[1]?.params?.query?.transcodeCause).toBeUndefined();
		});
	});

	it('supports 25/50/100 page size synced to URL, hides page-jump when totalPages <= 7, steps Prev/Next in Play Details, and uses 3 borderless skeleton blocks (F16, F17, F23)', async () => {
		let resolveDetail: (v: unknown) => void = () => {};
		let p1FetchCount = 0;
		const sampleItems = [
			{
				id: 'p-1',
				serverId: 'srv-1',
				userId: 'u-1',
				ratingKey: 'rk-1',
				mediaType: 'movie',
				title: 'First Movie',
				durationMs: 3_600_000,
				viewOffsetMs: 3_600_000,
				watchedDurationSec: 3_600,
				pausedDurationSec: 0,
				completionPercent: 100,
				isWatched: true,
				streamDecision: 'direct_play',
				hwTranscode: false,
				startedAtMs: 1_700_000_000_000,
				stoppedAtMs: 1_700_003_600_000
			},
			{
				id: 'p-2',
				serverId: 'srv-1',
				userId: 'u-1',
				ratingKey: 'rk-2',
				mediaType: 'movie',
				title: 'Second Movie',
				durationMs: 3_600_000,
				viewOffsetMs: 3_600_000,
				watchedDurationSec: 3_600,
				pausedDurationSec: 0,
				completionPercent: 100,
				isWatched: true,
				streamDecision: 'direct_play',
				hwTranscode: false,
				startedAtMs: 1_700_004_000_000,
				stoppedAtMs: 1_700_007_600_000
			}
		];

		const spy = vi.spyOn(api, 'GET').mockImplementation((async (url: string, init?: { params?: { path?: { id?: string }; query?: Record<string, unknown> } }) => {
			if (url === '/api/v1/history/filter-options') {
				return {
					data: {
						players: ['Player 1', 'Player 2', 'Player 3', 'Player 4', 'Player 5', 'Player 6', 'Player 7', 'Player 8', 'Infuse Pro'],
						platforms: ['tvOS']
					},
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/history/{id}') {
				const id = init?.params?.path?.id;
				if (id === 'p-1') {
					p1FetchCount += 1;
					if (p1FetchCount === 1) {
						return new Promise((resolve) => {
							resolveDetail = resolve;
						});
					}
					return {
						data: {
							id: 'p-1',
							serverId: 'srv-1',
							userId: 'u-1',
							username: 'admin',
							displayName: 'Admin',
							userDeactivated: false,
							media: { ratingKey: 'rk-1', mediaType: 'movie', title: 'First Movie', durationMs: 3_600_000 },
							viewOffsetMs: 3_600_000,
							watchedDurationSec: 3_600,
							pausedDurationSec: 0,
							completionPercent: 100,
							isWatched: true,
							streamTech: {
								streamDecision: 'direct_play',
								videoDecision: 'direct_play',
								audioDecision: 'direct_play',
								hwTranscode: false
							},
							player: { playerName: 'Infuse Pro' },
							startedAtMs: 1_700_000_000_000,
							stoppedAtMs: 1_700_003_600_000
						},
						response: new Response(null, { status: 200 })
					};
				}
				return {
					data: {
						id: 'p-2',
						serverId: 'srv-1',
						userId: 'u-1',
						username: 'admin',
						displayName: 'Admin',
						userDeactivated: false,
						media: { ratingKey: 'rk-2', mediaType: 'movie', title: 'Second Movie', durationMs: 3_600_000 },
						viewOffsetMs: 3_600_000,
						watchedDurationSec: 3_600,
						pausedDurationSec: 0,
						completionPercent: 100,
						isWatched: true,
						streamTech: {
							streamDecision: 'direct_play',
							videoDecision: 'direct_play',
							audioDecision: 'direct_play',
							hwTranscode: false
						},
						player: { playerName: 'Infuse Pro' },
						startedAtMs: 1_700_004_000_000,
						stoppedAtMs: 1_700_007_600_000
					},
					response: new Response(null, { status: 200 })
				};
			}
			const stats = analyticsMockResponse(url);
			if (stats) return stats;
			if (url === '/api/v1/users') {
				return { data: { users: [] }, response: new Response(null, { status: 200 }) };
			}
			const pageSize = Number(init?.params?.query?.pageSize ?? 25);
			return {
				data: {
					items: sampleItems,
					page: 1,
					pageSize,
					totalCount: 100,
					totalPages: Math.ceil(100 / pageSize)
				},
				response: new Response(null, { status: 200 })
			};
		}) as never);

		render(HistoryPage);
		await screen.findByText('First Movie');

		// totalPages is 4 (<= 7), so page-jump input is hidden
		expect(screen.queryByLabelText('Go to page')).toBeNull();

		// Switch page size to 50 -> syncs pageSize=50 to URL via shallow goto and refetches
		await fireEvent.click(screen.getByLabelText('Plays per page'));
		await fireEvent.pointerUp(await screen.findByRole('option', { name: '50 / page' }));
		await waitFor(() =>
			expect(vi.mocked(goto)).toHaveBeenLastCalledWith('/history?pageSize=50', {
				state: {},
				shallow: true,
				replace: true
			})
		);
		expect(
			(spy.mock.calls as unknown as Array<[string, { params?: { query?: Record<string, unknown> } }]>)
				.filter(([u]) => u === '/api/v1/history')
				.at(-1)?.[1]?.params?.query?.pageSize
		).toBe(50);

		// F23: FilterFacetPill renders an inline search box when options.length > 8
		await fireEvent.click(screen.getByTestId('history-add-filter'));
		await fireEvent.click(await screen.findByRole('menuitem', { name: 'Player' }));
		const facetSearch = await screen.findByTestId('history-player-facet-search');
		await fireEvent.input(facetSearch, { target: { value: 'Infuse' } });
		expect(screen.getByRole('option', { name: 'Infuse Pro' })).toBeTruthy();
		expect(screen.queryByRole('option', { name: 'Player 1' })).toBeNull();
		await fireEvent.keyDown(facetSearch, { key: 'Escape' });

		// F17: Opening Play Details shows 3 borderless bg-elevated skeleton blocks and Prev/Next stepper
		await fireEvent.click(screen.getByRole('button', { name: 'Play details for First Movie' }));
		const skeletonBlocks = await screen.findAllByTestId('play-detail-skeleton-block');
		expect(skeletonBlocks).toHaveLength(3);
		for (const block of skeletonBlocks) {
			expect(block.className).toContain('bg-elevated');
			expect(block.className).not.toContain('border-border');
		}
		const stepper = screen.getByTestId('play-detail-stepper');
		expect(stepper.textContent).toContain('1/2');
		expect((within(stepper).getByRole('button', { name: 'Previous play' }) as HTMLButtonElement).disabled).toBe(true);

		resolveDetail({
			data: {
				id: 'p-1',
				serverId: 'srv-1',
				userId: 'u-1',
				username: 'admin',
				displayName: 'Admin',
				userDeactivated: false,
				media: { ratingKey: 'rk-1', mediaType: 'movie', title: 'First Movie', durationMs: 3_600_000 },
				viewOffsetMs: 3_600_000,
				watchedDurationSec: 3_600,
				pausedDurationSec: 0,
				completionPercent: 100,
				isWatched: true,
				streamTech: {
					streamDecision: 'direct_play',
					videoDecision: 'direct_play',
					audioDecision: 'direct_play',
					hwTranscode: false
				},
				player: { playerName: 'Infuse Pro' },
				startedAtMs: 1_700_000_000_000,
				stoppedAtMs: 1_700_003_600_000
			},
			response: new Response(null, { status: 200 })
		});
		await screen.findByRole('heading', { level: 3, name: 'First Movie' });

		// F16: Step Next/Prev via button and ArrowRight/ArrowLeft keyboard shortcuts, with page scope shown
		expect(stepper.textContent).toContain('1/2 · p.1');
		await fireEvent.click(within(stepper).getByRole('button', { name: 'Next play' }));
		await screen.findByRole('heading', { level: 3, name: 'Second Movie' });
		expect(stepper.textContent).toContain('2/2 · p.1');

		const dialog = screen.getByRole('dialog', { name: 'Play Details' });
		await fireEvent.keyDown(dialog, { key: 'ArrowLeft' });
		await screen.findByRole('heading', { level: 3, name: 'First Movie' });
		expect(stepper.textContent).toContain('1/2 · p.1');
		await fireEvent.keyDown(dialog, { key: 'j' });
		await screen.findByRole('heading', { level: 3, name: 'Second Movie' });
		expect(stepper.textContent).toContain('2/2 · p.1');
	});

	it('tailors History for non-admin USER accounts: hides active user count and collapses Transcode Root Causes inside Analytics (F20, F22)', async () => {
		authStore.principal = {
			accountId: 'acc-viewer',
			username: 'maya',
			email: null,
			role: 'USER',
			linkedMediaUserIds: ['u-maya'],
			authSource: 'SESSION_COOKIE',
			authProvider: 'LOCAL',
			avatarUrl: null
		};

		let transcodeCausesFetches = 0;
		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/stats/overview') {
				return {
					data: {
						...EMPTY_OVERVIEW,
						totalPlays: 12,
						totalWatchDurationSec: 18_000,
						activeUsers: 1,
						decisionBreakdown: {
							directPlay: 12,
							directStream: 0,
							transcode: 0,
							hwTranscode: 0,
							total: 12,
							directPlayPercent: 100,
							directStreamPercent: 0,
							transcodePercent: 0,
							hwTranscodePercent: 0
						}
					},
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/stats/transcode-causes') {
				transcodeCausesFetches++;
				return {
					data: {
						range: '30d',
						fromMs: 1_700_000_000_000,
						scope: 'video_transcode',
						totalPlays: 12,
						analyzedPlays: 0,
						analyzedWatchDurationSec: 0,
						videoTranscodePlays: 0,
						hwTranscodePlays: 0,
						swTranscodePlays: 0,
						lightweightConversionPlays: 0,
						takeaways: [],
						causes: [],
						clientCauses: [],
						affectedFormats: []
					} satisfies TranscodeCausesStatsResponse,
					response: new Response(null, { status: 200 })
				};
			}
			const stats = analyticsMockResponse(url);
			if (stats) return stats;
			return {
				data: { items: [], page: 1, pageSize: 25, totalCount: 0, totalPages: 0 },
				response: new Response(null, { status: 200 })
			};
		}) as never);

		pageState.url = new URL('http://localhost/history?tab=analytics');
		render(HistoryPage);
		const watchSummary = await screen.findByTestId('watch-time-summary');
		expect(watchSummary.textContent?.trim()).toBe('12 plays');
		expect(watchSummary.textContent).not.toContain('active user');

		// F22: Transcode Root Causes is collapsed inside Analytics (between Clients & Codecs and Viewing Heatmap) and does not fetch until expanded
		const disclosure = screen.getByTestId('viewer-transcode-causes-disclosure');
		const analyticsSection = document.getElementById('activity-analytics')!;
		expect(analyticsSection.contains(disclosure)).toBe(true);
		expect(screen.queryByTestId('transcode-causes-panel')).toBeNull();
		expect(transcodeCausesFetches).toBe(0);

		// Expanding fetches and renders TranscodeCausesPanel
		await fireEvent.click(within(disclosure).getByRole('button', { name: /Transcode Root Causes/ }));
		await screen.findByTestId('transcode-causes-panel');
		expect(transcodeCausesFetches).toBe(1);
	});

	it('scrolls to keep the pagination footer and page size selector in view when increasing page size', async () => {
		const makeItem = (idx: number): HistoryItemDto => ({
			id: `p-${idx}`,
			serverId: 'srv-1',
			serverName: 'Home Plex',
			serverType: 'plex',
			userId: 'u-1',
			username: 'admin',
			displayName: 'Admin',
			userDeactivated: false,
			ratingKey: `rk-${idx}`,
			mediaType: 'movie',
			title: `Movie ${idx}`,
			durationMs: 3_600_000,
			viewOffsetMs: 3_600_000,
			watchedDurationSec: 3_600,
			pausedDurationSec: 0,
			completionPercent: 100,
			isWatched: true,
			streamDecision: 'direct_play',
			videoDecision: 'direct_play',
			audioDecision: 'direct_play',
			hwTranscode: false,
			playerName: 'Infuse Pro',
			playerPlatform: 'tvOS',
			startedAtMs: 1_700_000_000_000 + idx * 1_000,
			stoppedAtMs: 1_700_003_600_000 + idx * 1_000
		});

		let resolveNextPage: ((value: unknown) => void) | null = null;
		vi.spyOn(api, 'GET').mockImplementation((async (url: string, init?: { params?: { query?: Record<string, unknown> } }) => {
			const stats = analyticsMockResponse(url);
			if (stats) return stats;
			if (url === '/api/v1/users') {
				return { data: { users: [] }, response: new Response(null, { status: 200 }) };
			}
			const reqPageSize = Number(init?.params?.query?.pageSize ?? 25);
			if (reqPageSize === 50) {
				return new Promise((resolve) => {
					resolveNextPage = resolve;
				});
			}
			return {
				data: {
					items: Array.from({ length: 25 }, (_, i) => makeItem(i + 1)),
					page: 1,
					pageSize: reqPageSize,
					totalCount: 100,
					totalPages: Math.ceil(100 / reqPageSize)
				},
				response: new Response(null, { status: 200 })
			};
		}) as never);

		Object.defineProperty(document.documentElement, 'scrollHeight', { configurable: true, value: 4000 });
		Object.defineProperty(window, 'innerHeight', { configurable: true, value: 900 });
		Object.defineProperty(window, 'scrollY', { configurable: true, value: 1200 });
		vi.spyOn(window, 'matchMedia').mockReturnValue({
			matches: true,
			media: '(prefers-reduced-motion: reduce)',
			onchange: null,
			addEventListener: vi.fn(),
			removeEventListener: vi.fn(),
			addListener: vi.fn(),
			removeListener: vi.fn(),
			dispatchEvent: vi.fn()
		} as unknown as MediaQueryList);
		const scrollToSpy = vi.spyOn(window, 'scrollTo').mockImplementation(() => {});

		render(HistoryPage);
		await screen.findByText('Movie 1');

		const footer = screen.getByTestId('history-pagination-footer');
		let footerTop = 820;
		vi.spyOn(footer, 'getBoundingClientRect').mockImplementation(
			() => ({ top: footerTop, height: 32, bottom: footerTop + 32 } as DOMRect)
		);

		// Increase page size from 25 -> 50; should not scroll before new rows arrive
		await fireEvent.click(screen.getByLabelText('Plays per page'));
		await fireEvent.pointerUp(await screen.findByRole('option', { name: '50 / page' }));
		await waitFor(() => expect(resolveNextPage).not.toBeNull());
		expect(scrollToSpy).not.toHaveBeenCalled();

		// Simulate 25 additional rows pushing the pagination footer off-screen below the viewport
		footerTop = 2220;
		resolveNextPage!({
			data: {
				items: Array.from({ length: 50 }, (_, i) => makeItem(i + 1)),
				page: 1,
				pageSize: 50,
				totalCount: 100,
				totalPages: 2
			},
			response: new Response(null, { status: 200 })
		});

		// Scrolls by +1400px (from 1200 to 2600) so the pagination footer stays anchored at top=820
		await waitFor(() => expect(scrollToSpy).toHaveBeenCalledWith(0, 2600));
	});

	it('cancels the pending page-size scroll if the user manually scrolls while new rows are loading', async () => {
		const sampleItem: HistoryItemDto = {
			id: 'p-1',
			serverId: 'srv-1',
			serverName: 'Home Plex',
			serverType: 'plex',
			userId: 'u-1',
			username: 'admin',
			displayName: 'Admin',
			userDeactivated: false,
			ratingKey: 'rk-1',
			mediaType: 'movie',
			title: 'Movie 1',
			durationMs: 3_600_000,
			viewOffsetMs: 3_600_000,
			watchedDurationSec: 3_600,
			pausedDurationSec: 0,
			completionPercent: 100,
			isWatched: true,
			streamDecision: 'direct_play',
			videoDecision: 'direct_play',
			audioDecision: 'direct_play',
			hwTranscode: false,
			playerName: 'Infuse Pro',
			playerPlatform: 'tvOS',
			startedAtMs: 1_700_000_000_000,
			stoppedAtMs: 1_700_003_600_000
		};

		let resolveNextPage: ((value: unknown) => void) | null = null;
		vi.spyOn(api, 'GET').mockImplementation((async (url: string, init?: { params?: { query?: Record<string, unknown> } }) => {
			const stats = analyticsMockResponse(url);
			if (stats) return stats;
			if (url === '/api/v1/users') {
				return { data: { users: [] }, response: new Response(null, { status: 200 }) };
			}
			const reqPageSize = Number(init?.params?.query?.pageSize ?? 25);
			if (reqPageSize === 100) {
				return new Promise((resolve) => {
					resolveNextPage = resolve;
				});
			}
			return {
				data: { items: [sampleItem], page: 1, pageSize: reqPageSize, totalCount: 100, totalPages: 4 },
				response: new Response(null, { status: 200 })
			};
		}) as never);

		Object.defineProperty(document.documentElement, 'scrollHeight', { configurable: true, value: 4000 });
		Object.defineProperty(window, 'innerHeight', { configurable: true, value: 900 });
		Object.defineProperty(window, 'scrollY', { configurable: true, value: 1200 });
		vi.spyOn(window, 'matchMedia').mockReturnValue({
			matches: true,
			media: '(prefers-reduced-motion: reduce)',
			onchange: null,
			addEventListener: vi.fn(),
			removeEventListener: vi.fn(),
			addListener: vi.fn(),
			removeListener: vi.fn(),
			dispatchEvent: vi.fn()
		} as unknown as MediaQueryList);
		const scrollToSpy = vi.spyOn(window, 'scrollTo').mockImplementation(() => {});

		render(HistoryPage);
		await screen.findByText('Movie 1');

		const footer = screen.getByTestId('history-pagination-footer');
		let footerTop = 820;
		vi.spyOn(footer, 'getBoundingClientRect').mockImplementation(
			() => ({ top: footerTop, height: 32, bottom: footerTop + 32 } as DOMRect)
		);

		await fireEvent.click(screen.getByLabelText('Plays per page'));
		await fireEvent.pointerUp(await screen.findByRole('option', { name: '100 / page' }));
		await waitFor(() => expect(resolveNextPage).not.toBeNull());

		// User manually scrolls before the 100-item page resolves
		window.dispatchEvent(new Event('wheel'));

		footerTop = 3400;
		resolveNextPage!({
			data: {
				items: [sampleItem, { ...sampleItem, id: 'p-2', title: 'Movie 2' }],
				page: 1,
				pageSize: 100,
				totalCount: 100,
				totalPages: 1
			},
			response: new Response(null, { status: 200 })
		});

		await screen.findByText('Movie 2');
		expect(scrollToSpy).not.toHaveBeenCalled();
	});

	it('shows Import Past History CTA on 0-play empty state for admins with an export-capable server, and hides it for USER role', async () => {
		serversStore.servers = [
			{
				id: 'srv-plex-1',
				slug: 'plex-home',
				name: 'Home Plex',
				serverType: 'plex',
				configured: true,
				reachable: true,
				websocketEnabled: true,
				websocketState: 'CONNECTED',
				capabilities: {
					supportsLibraries: true,
					supportsLibraryAccess: true,
					supportsUserRoster: true,
					supportsTermination: true,
					supportsRealtime: true,
					supportsDeepLinks: true,
					supportsMediaChildren: true,
					supportsMediaDetails: true,
					supportsPlaybackProgress: true,
					supportsUserIdentity: true,
					supportsMediaRequests: false,
					supportsReportedIssues: false,
					historyExportMode: 'PER_PLAY_LOG',
					supportedMediaTypes: ['movie', 'episode']
				}
			}
		];
		serversStore.loaded = true;

		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			const stats = analyticsMockResponse(url);
			if (stats) return stats;
			if (url === '/api/v1/users') {
				return { data: { users: [] }, response: new Response(null, { status: 200 }) };
			}
			return {
				data: { items: [], page: 1, pageSize: 25, totalCount: 0, totalPages: 0 },
				response: new Response(null, { status: 200 })
			};
		}) as never);

		render(HistoryPage);
		const importCta = await screen.findByRole('link', { name: 'Import Past History' });
		expect(importCta.getAttribute('href')).toBe('/admin?section=import&source=server');

		// Strictly hidden for USER role
		cleanup();
		authStore.principal = {
			accountId: 'acc-user',
			username: 'viewer',
			email: null,
			role: 'USER',
			linkedMediaUserIds: ['u-1'],
			authSource: 'SESSION_COOKIE',
			authProvider: 'LOCAL',
			avatarUrl: null
		};
		render(HistoryPage);
		await screen.findByText('No playback history yet');
		expect(screen.queryByRole('link', { name: 'Import Past History' })).toBeNull();
	});

	it('hides Music media type option when music feature is disabled unless present in URL query params', async () => {
		capabilitiesStore.features = { ...capabilitiesStore.features, music: false };
		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			const stats = analyticsMockResponse(url);
			if (stats) return stats;
			if (url === '/api/v1/users') {
				return { data: { users: [] }, response: new Response(null, { status: 200 }) };
			}
			return {
				data: { items: [], page: 1, pageSize: 25, totalCount: 0, totalPages: 0 },
				response: new Response(null, { status: 200 })
			};
		}) as never);

		render(HistoryPage);
		await screen.findByText('No playback history yet');

		await fireEvent.click(screen.getByTestId('history-add-filter'));
		await fireEvent.click(await screen.findByRole('menuitem', { name: /Media Type/ }));
		expect(await screen.findByRole('option', { name: 'Movies' })).toBeTruthy();
		expect(screen.queryByRole('option', { name: 'Music' })).toBeNull();

		// Preserves Music option when already present in URL query params (?mediaType=track)
		cleanup();
		pageState.url = new URL('http://localhost/history?mediaType=track');
		render(HistoryPage);
		const mediaFacetTrigger = await screen.findByLabelText('Filter by media type');
		expect(mediaFacetTrigger.textContent).toContain('Music');
		await fireEvent.click(mediaFacetTrigger);
		expect(await screen.findByRole('option', { name: 'Music' })).toBeTruthy();
		capabilitiesStore.reset();
		pageState.url = new URL('http://localhost/history');
	});

	it('omits disabled track and live_tv options from inline type: diagnostic hints on Playback History', async () => {
		capabilitiesStore.features = {
			...capabilitiesStore.features,
			music: false,
			liveTv: false
		};
		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			const stats = analyticsMockResponse(url);
			if (stats) return stats;
			if (url === '/api/v1/users') {
				return { data: { users: [] }, response: new Response(null, { status: 200 }) };
			}
			return {
				data: { items: [], page: 1, pageSize: 25, totalCount: 0, totalPages: 0 },
				response: new Response(null, { status: 200 })
			};
		}) as never);

		render(HistoryPage);
		await screen.findByText('No playback history yet');

		const searchBox = screen.getByRole('searchbox');
		await fireEvent.input(searchBox, { target: { value: 'type:bogus' } });
		await fireEvent.keyDown(searchBox, { key: 'Enter' });

		await waitFor(() => {
			const hintEl = screen.getByTestId('history-search-token-hint');
			expect(hintEl.textContent).toContain('Try movie, episode, or clip');
			expect(hintEl.textContent).not.toContain('track');
			expect(hintEl.textContent).not.toContain('live_tv');
		});
		capabilitiesStore.reset();
	});

	it('fixes critique sweep regressions: custom-range Cancel label (F5), Filter badge quick-chip accounting (F6), deferred Transcode Cause reconciliation (F20), anonymous Dispatcharr User cell (F19), and calendar open without crash (F2)', async () => {
		serversStore.servers = [
			{
				id: 'srv-disp',
				name: 'Mock Dispatcharr',
				serverType: 'dispatcharr',
				configured: true,
				reachable: true,
				websocketEnabled: false,
				websocketState: 'DISABLED'
			}
		];
		serversStore.loaded = true;

		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			const stats = analyticsMockResponse(url);
			if (stats) return stats;
			if (url === '/api/v1/users') {
				return { data: { users: [] }, response: new Response(null, { status: 200 }) };
			}
			return {
				data: {
					items: [
						{
							id: 'disp-1',
							serverId: 'srv-disp',
							serverName: 'Mock Dispatcharr',
							serverType: 'dispatcharr',
							userId: 'u-infuse',
							username: 'Infuse',
							displayName: 'Infuse',
							userDeactivated: false,
							userAnonymous: true,
							ratingKey: 'channel:espn',
							mediaType: 'live_tv',
							title: 'SportsCenter',
							grandparentTitle: 'ESPN HD',
							durationMs: 0,
							viewOffsetMs: 0,
							watchedDurationSec: 600,
							pausedDurationSec: 0,
							completionPercent: 0,
							isWatched: true,
							streamDecision: 'direct_stream',
							hwTranscode: false,
							playerName: 'Infuse (192.168.1.88)',
							startedAtMs: 1_700_000_000_000,
							stoppedAtMs: 1_700_000_600_000
						}
					],
					page: 1,
					pageSize: 25,
					totalCount: 1,
					totalPages: 1
				},
				response: new Response(null, { status: 200 })
			};
		}) as never);

		render(HistoryPage);
		await screen.findByText('ESPN HD');

		// F19: Dispatcharr desktop User cell shows muted em-dash instead of echoing player name "Infuse"
		const firstRowCells = screen.getByText('ESPN HD').closest('tr')!.querySelectorAll('td');
		expect(firstRowCells[1].textContent?.trim()).toBe('—');

		// F2: Opening Jump to date calendar opens cleanly without effect_update_depth_exceeded crash
		await fireEvent.click(screen.getByRole('button', { name: 'Open calendar' }));
		expect(screen.getByRole('grid', { name: 'Calendar dates' })).toBeTruthy();
		await fireEvent.keyDown(document.activeElement ?? document.body, { key: 'Escape' });

		// F5: Opening Custom range… and pressing Cancel resets the Time Range select label back to "All time"
		const rangeTrigger = screen.getByLabelText('Filter by time range');
		await fireEvent.click(rangeTrigger);
		await fireEvent.pointerUp(await screen.findByRole('option', { name: 'Custom range…' }));
		expect(screen.getByTestId('history-custom-range-panel')).toBeTruthy();
		expect(rangeTrigger.textContent).toContain('Custom range');
		await fireEvent.click(screen.getByRole('button', { name: 'Cancel' }));
		await waitFor(() => expect(screen.queryByTestId('history-custom-range-panel')).toBeNull());
		expect(rangeTrigger.textContent).toContain('All time');

		// F6: Toggling quick chips does NOT badge the "+ Filter" trigger, and Clear filters stays anchored in quick filters
		const quickBar = screen.getByTestId('history-quick-filters');
		await fireEvent.click(within(quickBar).getByRole('button', { name: 'Movies' }));
		await fireEvent.click(within(quickBar).getByRole('button', { name: 'Transcodes' }));
		const addFilterBtn = screen.getByTestId('history-add-filter');
		expect(addFilterBtn.textContent?.trim()).toBe('Filter');
		expect(within(quickBar).getByRole('button', { name: 'Clear filters' })).toBeTruthy();
		await fireEvent.click(within(quickBar).getByRole('button', { name: 'Clear filters' }));

		// F20: Opening + Filter -> Transcode Cause while Direct Play is active does NOT clear Direct Play on Escape;
		// only selecting a cause reconciles decisions with a status notice + Undo
		await fireEvent.input(screen.getByLabelText('Search playback history'), {
			target: { value: 'decision:dp ' }
		});
		await waitFor(() =>
			expect(screen.getByLabelText('Filter by stream decision').textContent).toContain('Direct Play')
		);
		expect(screen.getByTestId('history-add-filter').textContent).toContain('1');

		await fireEvent.click(screen.getByTestId('history-add-filter'));
		await fireEvent.click(await screen.findByRole('menuitem', { name: 'Transcode Cause' }));
		await screen.findByRole('listbox', { name: 'Filter by transcode cause' });
		expect(screen.getByLabelText('Filter by stream decision').textContent).toContain('Direct Play');
		await fireEvent.keyDown(document.activeElement ?? document.body, { key: 'Escape' });
		await waitFor(() =>
			expect(screen.getByLabelText('Filter by stream decision').textContent).toContain('Direct Play')
		);

		// Now actually select Subtitle Burn-in -> reconciles Direct Play and shows Undo banner
		await fireEvent.click(screen.getByTestId('history-add-filter'));
		await fireEvent.click(await screen.findByRole('menuitem', { name: 'Transcode Cause' }));
		await fireEvent.click(await screen.findByRole('option', { name: 'Subtitle Burn-in' }));
		const banner = await screen.findByTestId('history-drilldown-banner');
		expect(banner.textContent).toContain('Cleared incompatible Direct Play');
		await fireEvent.click(within(banner).getByRole('button', { name: 'Undo' }));
		await waitFor(() =>
			expect(screen.getByLabelText('Filter by stream decision').textContent).toContain('Direct Play')
		);
	});

	it('gates Playback Log endpoints off on ?tab=analytics, caches analytics across tab switches, and triggers freshness banner only on stopped streams (DF-M10)', async () => {
		clearRouteCache();
		streamsStore.lastUpdatedAtMs = null;
		streamsStore.lastStoppedAtMs = null;

		const spy = vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/stats/overview') {
				return { data: makeRichOverview(), response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/stats/clients') {
				return { data: EMPTY_CLIENTS, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/stats/transcode-causes') {
				const emptyCauses: TranscodeCausesStatsResponse = {
					range: '30d',
					fromMs: 1_700_000_000_000,
					scope: 'video_transcode',
					totalPlays: 0,
					analyzedPlays: 0,
					analyzedWatchDurationSec: 0,
					videoTranscodePlays: 0,
					hwTranscodePlays: 0,
					swTranscodePlays: 0,
					lightweightConversionPlays: 0,
					takeaways: [],
					causes: [],
					clientCauses: [],
					affectedFormats: []
				};
				return {
					data: emptyCauses,
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/stats/heatmap') {
				return { data: EMPTY_HEATMAP, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/history/filter-options') {
				return { data: { players: [], platforms: [] }, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/users') {
				return { data: { users: [] }, response: new Response(null, { status: 200 }) };
			}
			return {
				data: { items: [], page: 1, pageSize: 25, totalCount: 0, totalPages: 0 },
				response: new Response(null, { status: 200 })
			};
		}) as never);

		pageState.url = new URL('http://localhost/history?tab=analytics');
		render(HistoryPage);

		await screen.findByTestId('decision-breakdown-bar');

		const calledUrls = () =>
			(spy.mock.calls as unknown as Array<[string]>).map(([u]) => u);
		// None of the three Playback Log endpoints fire while on Analytics
		expect(calledUrls()).not.toContain('/api/v1/history');
		expect(calledUrls()).not.toContain('/api/v1/users');
		expect(calledUrls()).not.toContain('/api/v1/history/filter-options');

		// Active-progress updates (lastUpdatedAtMs) do NOT trigger "New plays arrived"
		streamsStore.lastUpdatedAtMs = Date.now() + 30_000;
		await new Promise((r) => setTimeout(r, 10));
		expect(screen.queryByTestId('analytics-refresh-btn')).toBeNull();

		// Completed stream stop (lastStoppedAtMs) DOES trigger "New plays arrived"
		streamsStore.lastStoppedAtMs = Date.now() + 30_000;
		expect(await screen.findByTestId('analytics-refresh-btn')).toBeTruthy();

		// Switching Analytics -> Playback Log -> Analytics reuses cached analytics within TTL
		// AND still surfaces "New plays arrived" when a stream stops after the cached remount
		const overviewCallsBeforeSwitch = calledUrls().filter((u) => u === '/api/v1/stats/overview').length;
		streamsStore.lastStoppedAtMs = null;
		await fireEvent.click(screen.getByRole('tab', { name: 'Playback Log' }));
		await waitFor(() => expect(calledUrls()).toContain('/api/v1/history'));
		expect(calledUrls().filter((u) => u === '/api/v1/users')).toHaveLength(1);

		await fireEvent.click(screen.getByRole('tab', { name: 'Analytics' }));
		await screen.findByTestId('decision-breakdown-bar');
		expect(calledUrls().filter((u) => u === '/api/v1/stats/overview').length).toBe(overviewCallsBeforeSwitch);
		expect(screen.queryByTestId('analytics-refresh-btn')).toBeNull();

		streamsStore.lastStoppedAtMs = Date.now() + 30_000;
		expect(await screen.findByTestId('analytics-refresh-btn')).toBeTruthy();

		// Switching back to Playback Log reuses cached /api/v1/users within ROUTE_CACHE_TTL_MS
		await fireEvent.click(screen.getByRole('tab', { name: 'Playback Log' }));
		await waitFor(() => expect(screen.getByRole('tab', { name: 'Playback Log' }).getAttribute('aria-selected')).toBe('true'));
		expect(calledUrls().filter((u) => u === '/api/v1/users')).toHaveLength(1);

		streamsStore.lastUpdatedAtMs = null;
		streamsStore.lastStoppedAtMs = null;
	});
});
