import { cleanup, fireEvent, render, screen, within } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api } from '$api/client';
import type { DailyMediaResponse, DailyPlayStatDto } from '$api/types';
import { clearRouteCache } from '$lib/routeCache';
import { authStore } from '$stores/auth.svelte';
import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
import { serversStore } from '$stores/servers.svelte';
import DailyActivityPanel from './DailyActivityPanel.svelte';

function makeDays(count: number): DailyPlayStatDto[] {
	const endMs = Date.UTC(2026, 10, 30);
	return Array.from({ length: count }, (_, idx) => {
		const date = new Date(endMs - (count - 1 - idx) * 86_400_000).toISOString().slice(0, 10);
		const isPeak = idx === 5;
		const playCount = isPeak ? 11 : idx === count - 1 ? 4 : idx % 3 === 0 ? 2 : 0;
		return {
			date,
			playCount,
			watchDurationSec: playCount * 1_800,
			media:
				playCount > 0
					? [
							{
								ratingKey: isPeak ? 'rk-peak' : `rk-${idx}`,
								mediaType: isPeak ? 'show' : 'movie',
								title: isPeak ? 'Severance' : `Film ${idx}`,
								playCount,
								watchDurationSec: playCount * 1_800,
								users: isPeak ? ['Sergiu', 'Elena'] : ['Sergiu']
							}
						]
					: [],
			users:
				playCount > 0
					? [
							{
								userId: 'u-sergiu',
								username: 'sergiu',
								displayName: 'Sergiu',
								deactivated: false,
								playCount: Math.ceil(playCount / 2),
								watchDurationSec: Math.ceil(playCount / 2) * 1_800
							},
							{
								userId: 'u-elena',
								username: 'elena',
								displayName: 'Elena',
								deactivated: false,
								playCount: Math.floor(playCount / 2),
								watchDurationSec: Math.floor(playCount / 2) * 1_800
							}
						].filter((u) => u.playCount > 0)
					: []
		};
	});
}

function mockMobileViewport(matches: boolean) {
	vi.spyOn(window, 'matchMedia').mockImplementation((query: string) => ({
		matches: matches && query.includes('767px'),
		media: query,
		onchange: null,
		addEventListener: vi.fn(),
		removeEventListener: vi.fn(),
		addListener: vi.fn(),
		removeListener: vi.fn(),
		dispatchEvent: vi.fn()
	}) as unknown as MediaQueryList);
}

describe('DailyActivityPanel', () => {
	beforeEach(() => {
		vi.useFakeTimers();
		vi.setSystemTime(Date.UTC(2026, 10, 30, 12, 0, 0));
	});

	afterEach(() => {
		vi.useRealTimers();
		vi.restoreAllMocks();
		clearRouteCache();
		authStore.principal = null;
		serversStore.reset();
		cleanup();
	});

	it('defaults to clean single-tone bars with Y-axis ticks on desktop and toggles By viewer with legend isolation', async () => {
		const { container } = render(DailyActivityPanel, {
			props: {
				playsPerDay: makeDays(14),
				range: '30d',
				metric: 'plays'
			}
		});

		expect(screen.getByRole('heading', { name: 'Plays Per Day (30d)' })).toBeTruthy();
		expect(screen.getByTestId('bar-chart-y-axis').textContent).toContain('11');
		expect(screen.queryByRole('group', { name: 'Highlight viewer' })).toBeNull();

		const toggleBtn = screen.getByRole('button', { name: 'By viewer' });
		expect(toggleBtn.getAttribute('aria-pressed')).toBe('false');
		await fireEvent.click(toggleBtn);
		expect(toggleBtn.getAttribute('aria-pressed')).toBe('true');

		const legendGroup = screen.getByRole('group', { name: 'Highlight viewer' });
		const elenaBtn = within(legendGroup).getByRole('button', { name: 'Elena' });
		await fireEvent.click(elenaBtn);
		expect(elenaBtn.getAttribute('aria-pressed')).toBe('true');
		expect(container.querySelector('.opacity-20')).toBeTruthy();

		// Clicking again clears the highlight
		await fireEvent.click(elenaBtn);
		expect(elenaBtn.getAttribute('aria-pressed')).toBe('false');
		expect(container.querySelector('.opacity-20')).toBeNull();

		// Clicking Peak on desktop opens the peak bar's detail popover directly
		await fireEvent.click(screen.getByRole('button', { name: /Peak.*11 plays/ }));
		expect(await screen.findByText('Severance')).toBeTruthy();
	});

	it('renders a paged 7-day window starting on the latest days with inline details and peak jump on mobile', async () => {
		vi.useFakeTimers();
		vi.setSystemTime(Date.UTC(2026, 10, 30, 12, 0, 0));
		mockMobileViewport(true);
		const openSpy = vi.spyOn(mediaDetailsModal, 'open').mockResolvedValue(undefined);

		render(DailyActivityPanel, {
			props: {
				playsPerDay: makeDays(20),
				range: '30d',
				metric: 'plays',
				selectedServerId: 'srv-plex'
			}
		});

		expect(screen.getByTestId('daily-activity-mobile')).toBeTruthy();
		expect(screen.getByTestId('daily-window-label').textContent?.trim()).toBe('11-24 – 11-30');
		expect(screen.getByTestId('daily-mobile-y-axis').textContent).toContain('11');

		const nextBtn = screen.getByRole('button', { name: 'Next 7 days' }) as HTMLButtonElement;
		const prevBtn = screen.getByRole('button', { name: 'Previous 7 days' }) as HTMLButtonElement;
		expect(nextBtn.disabled).toBe(true);
		expect(prevBtn.disabled).toBe(false);

		// Inline detail shows the latest active day without opening a floating popover
		const detail = screen.getByTestId('daily-mobile-detail');
		expect(detail.textContent).toContain('2026-11-30');
		expect(detail.textContent).toContain('4 plays');

		// Peak day (2026-11-16, idx 5 of 20) is outside the latest 7-day window, so Peak acts as a jump button
		const peakJumpBtn = screen.getByRole('button', { name: /Peak.*11 plays/ });
		await fireEvent.click(peakJumpBtn);

		const updatedDetail = screen.getByTestId('daily-mobile-detail');
		expect(updatedDetail.textContent).toContain('11 plays');
		expect(updatedDetail.textContent).toContain('Severance');

		// Tapping played media opens media details modal with server context
		await fireEvent.click(within(updatedDetail).getByRole('button', { name: /Severance/ }));
		expect(openSpy).toHaveBeenCalledWith(
			'rk-peak',
			expect.objectContaining({ preferSeries: true, serverId: 'srv-plex' })
		);

		// Paging back works smoothly
		await fireEvent.click(prevBtn);
		expect(nextBtn.disabled).toBe(false);
	});

	it('shows a "View plays in log" link when a day has plays but empty media breakdown (365d/all)', async () => {
		render(DailyActivityPanel, {
			props: {
				playsPerDay: [
					{
						date: '2026-11-28',
						playCount: 3,
						watchDurationSec: 5_400,
						media: [],
						users: []
					}
				],
				range: 'all',
				metric: 'plays',
				selectedServerId: 'srv-plex',
				userId: 'u-1'
			}
		});

		await fireEvent.click(screen.getByRole('button', { name: /Peak.*3 plays/ }));
		const link = await screen.findByRole('link', { name: 'View plays in log' });
		expect(link.getAttribute('href')).toBe(
			'/history?from=2026-11-28T00%3A00%3A00.000Z&to=2026-11-28T23%3A59%3A59.999Z&serverId=srv-plex&userId=u-1'
		);
	});

	it('uses timezone-adjusted UTC day bounds in "View plays in log" on desktop and mobile', async () => {
		const playsPerDay: DailyPlayStatDto[] = [
			{
				date: '2026-11-28',
				playCount: 3,
				watchDurationSec: 5_400,
				media: [],
				users: []
			}
		];
		const expectedHref =
			'/history?from=2026-11-27T23%3A00%3A00.000Z&to=2026-11-28T22%3A59%3A59.999Z&serverId=srv-plex&userId=u-1';

		// Desktop
		render(DailyActivityPanel, {
			props: {
				playsPerDay,
				range: 'all',
				metric: 'plays',
				selectedServerId: 'srv-plex',
				userId: 'u-1',
				timeZone: 'Europe/Berlin'
			}
		});
		await fireEvent.click(screen.getByRole('button', { name: /Peak.*3 plays/ }));
		const desktopLink = await screen.findByRole('link', { name: 'View plays in log' });
		expect(desktopLink.getAttribute('href')).toBe(expectedHref);

		// Mobile
		cleanup();
		mockMobileViewport(true);
		render(DailyActivityPanel, {
			props: {
				playsPerDay,
				range: 'all',
				metric: 'plays',
				selectedServerId: 'srv-plex',
				userId: 'u-1',
				timeZone: 'Europe/Berlin'
			}
		});
		const mobileDetail = screen.getByTestId('daily-mobile-detail');
		const mobileLink = within(mobileDetail).getByRole('link', { name: 'View plays in log' });
		expect(mobileLink.getAttribute('href')).toBe(expectedHref);
	});

	it('displays Artist · Track for daily music items and passes historyQuery on click', async () => {
		const openSpy = vi.spyOn(mediaDetailsModal, 'open').mockResolvedValue(undefined);
		const playsPerDay: DailyPlayStatDto[] = [
			{
				date: '2026-11-28',
				playCount: 2,
				watchDurationSec: 360,
				media: [
					{
						serverId: 'srv-plex',
						ratingKey: 'trk-1',
						mediaType: 'track',
						title: 'Feather',
						grandparentTitle: 'Nujabes',
						playCount: 2,
						watchDurationSec: 360,
						users: ['Alice'],
						mediaAvailable: true
					}
				],
				users: [
					{
						userId: 'u-1',
						username: 'alice',
						displayName: 'Alice',
						deactivated: false,
						playCount: 2,
						watchDurationSec: 360
					}
				]
			}
		];

		render(DailyActivityPanel, {
			props: {
				playsPerDay,
				range: '7d',
				metric: 'plays',
				selectedServerId: 'srv-plex'
			}
		});

		await fireEvent.click(screen.getByRole('button', { name: /Peak.*2 plays/ }));
		const trackButton = await screen.findByRole('button', { name: /Nujabes · Feather/ });
		await fireEvent.click(trackButton);
		expect(openSpy).toHaveBeenCalledWith(
			'trk-1',
			expect.objectContaining({
				serverId: 'srv-plex',
				title: 'Nujabes · Feather',
				historyQuery: 'Feather',
				mediaAvailable: true
			})
		);
	});

	it('renders monthly coarse buckets on desktop and mobile with full-month log drill-down links', async () => {
		const monthlyBuckets: DailyPlayStatDto[] = [
			{
				date: '2026-01-01',
				endDate: '2026-01-31',
				playCount: 42,
				watchDurationSec: 36_000,
				media: [],
				users: []
			},
			{
				date: '2026-03-01',
				endDate: '2026-03-31',
				playCount: 15,
				watchDurationSec: 12_000,
				media: [],
				users: []
			}
		];

		render(DailyActivityPanel, {
			props: {
				playsPerDay: monthlyBuckets,
				range: 'all',
				metric: 'plays',
				granularity: 'month',
				selectedServerId: 'srv-plex',
				userId: 'u-1',
				timeZone: 'UTC'
			}
		});

		expect(screen.getByRole('heading', { name: 'Plays Per Month (all)' })).toBeTruthy();
		// Coarse buckets omit per-bucket users so By viewer is hidden
		expect(screen.queryByRole('button', { name: 'By viewer' })).toBeNull();
		// Peak badge formats the month and opens its detail popover with a full-month history link
		await fireEvent.click(screen.getByRole('button', { name: /Peak.*42 plays \(Jan 2026\)/ }));
		const desktopLink = await screen.findByRole('link', { name: 'View plays in log' });
		const expectedHref =
			`/history?from=${encodeURIComponent('2026-01-01T00:00:00.000Z')}&to=${encodeURIComponent('2026-01-31T23:59:59.999Z')}&serverId=srv-plex&userId=u-1`;
		expect(desktopLink.getAttribute('href')).toBe(expectedHref);

		cleanup();
		mockMobileViewport(true);
		render(DailyActivityPanel, {
			props: {
				playsPerDay: monthlyBuckets,
				range: 'all',
				metric: 'plays',
				granularity: 'month',
				selectedServerId: 'srv-plex',
				userId: 'u-1',
				timeZone: 'UTC'
			}
		});
		expect(screen.getByRole('heading', { name: 'Plays Per Month (all)' })).toBeTruthy();
		const mobileDetail = screen.getByTestId('daily-mobile-detail');
		const mobileLink = within(mobileDetail).getByRole('link', { name: 'View plays in log' });
		expect(mobileLink.getAttribute('href')).toBe(
			`/history?from=${encodeURIComponent('2026-03-01T00:00:00.000Z')}&to=${encodeURIComponent('2026-03-31T23:59:59.999Z')}&serverId=srv-plex&userId=u-1`
		);
	});

	it('renders Filter in Playback Log on active days with media items and hides Viewers for non-admin accounts (F13, F20, F22)', async () => {
		const onInspectDay = vi.fn();
		authStore.principal = {
			accountId: 'acc-user',
			username: 'maya',
			email: null,
			role: 'USER',
			linkedMediaUserIds: ['u-sergiu'],
			authSource: 'SESSION_COOKIE',
			avatarUrl: null
		};

		render(DailyActivityPanel, {
			props: {
				playsPerDay: makeDays(7),
				range: '7d',
				metric: 'plays',
				timeZone: 'UTC',
				onInspectDay
			}
		});

		const peakBtn = screen.getByRole('button', { name: /Peak.*11 plays/ });
		expect(peakBtn.className).toContain('rounded-full');
		expect(peakBtn.className).toContain('border-accent/35');
		await fireEvent.click(peakBtn);

		expect(await screen.findByText('Severance')).toBeTruthy();
		expect(screen.queryByText('Viewers')).toBeNull();
		const filterLink = screen.getByRole('link', { name: 'Filter in Playback Log' });
		await fireEvent.click(filterLink);
		expect(onInspectDay).toHaveBeenCalledWith({
			from: '2026-11-29T00:00:00.000Z',
			to: '2026-11-29T23:59:59.999Z'
		});
	});

	it('renders non-clickable viewer pills for deactivated users and non-user-identity servers on desktop and mobile', async () => {
		authStore.principal = {
			accountId: 'acc-admin',
			username: 'sergiu',
			email: null,
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			avatarUrl: null
		};
		serversStore.applyServers([
			{
				id: 'srv-plex',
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
					supportedMediaTypes: ['movie', 'episode'],
					historyExportMode: 'PER_PLAY_LOG'
				}
			},
			{
				id: 'srv-disp',
				name: 'Dispatcharr',
				serverType: 'dispatcharr',
				configured: true,
				reachable: true,
				websocketEnabled: false,
				websocketState: 'DISCONNECTED',
				capabilities: {
					supportsLibraries: false,
					supportsLibraryAccess: false,
					supportsUserRoster: false,
					supportsTermination: false,
					supportsRealtime: false,
					supportsDeepLinks: false,
					supportsMediaChildren: false,
					supportsMediaDetails: false,
					supportsPlaybackProgress: false,
					supportsUserIdentity: false,
					supportsMediaRequests: false,
					supportsReportedIssues: false,
					supportedMediaTypes: ['live_tv'],
					historyExportMode: 'NONE'
				}
			}
		]);

		const playsWithDeactivated: DailyPlayStatDto[] = [
			{
				date: '2026-11-30',
				playCount: 3,
				watchDurationSec: 5_400,
				media: [],
				users: [
					{
						userId: 'u-active',
						username: 'elena',
						displayName: 'Elena',
						deactivated: false,
						playCount: 2,
						watchDurationSec: 3_600
					},
					{
						userId: 'u-gone',
						username: 'former',
						displayName: 'Former Viewer',
						deactivated: true,
						playCount: 1,
						watchDurationSec: 1_800
					}
				]
			}
		];

		// Desktop: active viewer links to /users/u-active; deactivated viewer is a non-link pill
		render(DailyActivityPanel, {
			props: {
				playsPerDay: playsWithDeactivated,
				range: '7d',
				metric: 'plays',
				selectedServerId: 'srv-plex'
			}
		});
		await fireEvent.click(screen.getByRole('button', { name: /Peak.*3 plays/ }));
		expect((await screen.findByRole('link', { name: /Elena/ })).getAttribute('href')).toBe('/users/u-active');
		expect(screen.getByText('Former Viewer (deactivated)')).toBeTruthy();
		expect(screen.queryByRole('link', { name: /Former Viewer/ })).toBeNull();

		// Desktop on Dispatcharr (supportsUserIdentity=false): even non-deactivated viewer has no /users/ link
		cleanup();
		render(DailyActivityPanel, {
			props: {
				playsPerDay: playsWithDeactivated,
				range: '7d',
				metric: 'plays',
				selectedServerId: 'srv-disp'
			}
		});
		await fireEvent.click(screen.getByRole('button', { name: /Peak.*3 plays/ }));
		await screen.findByText('Elena');
		expect(screen.queryByRole('link', { name: /Elena/ })).toBeNull();
		expect(screen.queryByRole('link', { name: /Former Viewer/ })).toBeNull();

		// Mobile: same rules apply in DailyActivityMobile
		cleanup();
		mockMobileViewport(true);
		render(DailyActivityPanel, {
			props: {
				playsPerDay: playsWithDeactivated,
				range: '7d',
				metric: 'plays',
				selectedServerId: 'srv-plex'
			}
		});
		const mobilePlexDetail = screen.getByTestId('daily-mobile-detail');
		expect(within(mobilePlexDetail).getByRole('link', { name: /Elena/ }).getAttribute('href')).toBe('/users/u-active');
		expect(within(mobilePlexDetail).getByText('Former Viewer (deactivated)')).toBeTruthy();
		expect(within(mobilePlexDetail).queryByRole('link', { name: /Former Viewer/ })).toBeNull();

		cleanup();
		render(DailyActivityPanel, {
			props: {
				playsPerDay: playsWithDeactivated,
				range: '7d',
				metric: 'plays',
				selectedServerId: 'srv-disp'
			}
		});
		const mobileDispDetail = screen.getByTestId('daily-mobile-detail');
		expect(within(mobileDispDetail).getByText('Elena')).toBeTruthy();
		expect(within(mobileDispDetail).queryByRole('link', { name: /Elena/ })).toBeNull();
	});

	it('lazy-fetches, shows loading state, memoizes, and handles retry/empty states for overview daily media on desktop', async () => {
		vi.useRealTimers();
		authStore.principal = {
			accountId: 'acc-admin',
			username: 'sergiu',
			email: null,
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			avatarUrl: null
		};

		let resolveFirst!: (val: { data: DailyMediaResponse; response: Response }) => void;
		let callCount = 0;
		const getSpy = vi.spyOn(api, 'GET').mockImplementation((url, init) => {
			if (url === '/api/v1/stats/overview/daily-media') {
				callCount += 1;
				const query = (init as { params?: { query?: Record<string, unknown> } } | undefined)?.params?.query;
				if (query?.date === '2026-11-28') {
					return new Promise((resolve) => {
						resolveFirst = resolve;
					}) as ReturnType<typeof api.GET>;
				}
				if (query?.date === '2026-11-29') {
					if (callCount === 2) {
						return Promise.resolve({
							error: { type: 'about:blank', title: 'Internal Error', status: 500, detail: 'Daily media lookup failed' },
							response: new Response(null, { status: 500 })
						}) as ReturnType<typeof api.GET>;
					}
					return Promise.resolve({
						data: {
							date: '2026-11-29',
							timeZone: 'Europe/Berlin',
							metric: 'plays',
							media: []
						},
						response: new Response(null, { status: 200 })
					}) as ReturnType<typeof api.GET>;
				}
			}
			return Promise.resolve({ data: undefined, response: new Response(null, { status: 404 }) }) as ReturnType<typeof api.GET>;
		});

		const daysWithoutMedia: DailyPlayStatDto[] = [
			{ date: '2026-11-28', playCount: 4, watchDurationSec: 7_200, media: [], users: [] },
			{ date: '2026-11-29', playCount: 2, watchDurationSec: 3_600, media: [], users: [] }
		];

		render(DailyActivityPanel, {
			props: {
				playsPerDay: daysWithoutMedia,
				range: '7d',
				metric: 'plays',
				selectedServerId: 'srv-plex',
				timeZone: 'Europe/Berlin'
			}
		});

		// No daily-media calls on initial desktop render
		expect(getSpy).not.toHaveBeenCalled();

		// Opening peak day shows loading state and calls /api/v1/stats/overview/daily-media
		await fireEvent.click(screen.getByRole('button', { name: /Peak.*4 plays/ }));
		expect(await screen.findByTestId('daily-media-loading')).toBeTruthy();
		expect(getSpy).toHaveBeenCalledWith(
			'/api/v1/stats/overview/daily-media',
			expect.objectContaining({
				params: {
					query: {
						date: '2026-11-28',
						metric: 'plays',
						serverId: 'srv-plex',
						tz: 'Europe/Berlin'
					}
				},
				signal: expect.any(AbortSignal)
			})
		);

		resolveFirst({
			data: {
				date: '2026-11-28',
				timeZone: 'Europe/Berlin',
				metric: 'plays',
				media: [
					{
						ratingKey: 'rk-arrival',
						mediaType: 'movie',
						title: 'Arrival',
						playCount: 4,
						watchDurationSec: 7_200,
						users: ['Sergiu'],
						mediaAvailable: true,
						serverId: 'srv-plex'
					}
				]
			},
			response: new Response(null, { status: 200 })
		});
		expect(await screen.findByText('Arrival')).toBeTruthy();

		// Closing and re-opening the same day reuses memoized routeCache entry without refetching
		await fireEvent.keyDown(document, { key: 'Escape' });
		await fireEvent.click(screen.getByRole('button', { name: /Peak.*4 plays/ }));
		expect(await screen.findByText('Arrival')).toBeTruthy();
		expect(callCount).toBe(1);

		// Opening another day that errors shows Retry and recovers into empty state
		const secondBar = screen.getByRole('button', { name: /2026-11-29.*2 plays/ });
		await fireEvent.click(secondBar);
		const errorBanner = await screen.findByTestId('daily-media-error');
		expect(errorBanner.textContent).toContain('Daily media lookup failed');

		await fireEvent.click(within(errorBanner).getByRole('button', { name: 'Retry' }));
		expect(await screen.findByTestId('daily-media-empty')).toBeTruthy();
		expect(callCount).toBe(3);
	});

	it('lazy-fetches user daily media on mobile selection, memoizes across day switches, and skips coarse week/month buckets', async () => {
		vi.useRealTimers();
		mockMobileViewport(true);
		authStore.principal = {
			accountId: 'acc-admin',
			username: 'sergiu',
			email: null,
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			avatarUrl: null
		};

		const getSpy = vi.spyOn(api, 'GET').mockImplementation((url, init) => {
			if (url === '/api/v1/stats/users/{userId}/daily-media') {
				const date = (init as { params?: { query?: { date?: string } } } | undefined)?.params?.query?.date ?? '';
				return Promise.resolve({
					data: {
						date,
						timeZone: 'UTC',
						metric: 'duration',
						media: [
							{
								ratingKey: `rk-${date}`,
								mediaType: 'movie',
								title: date === '2026-11-30' ? 'Dune' : 'Blade Runner',
								playCount: 2,
								watchDurationSec: 5_400,
								users: ['Alice'],
								mediaAvailable: true,
								serverId: 'srv-plex'
							}
						]
					},
					response: new Response(null, { status: 200 })
				}) as ReturnType<typeof api.GET>;
			}
			return Promise.resolve({ data: undefined, response: new Response(null, { status: 404 }) }) as ReturnType<typeof api.GET>;
		});

		const daysWithoutMedia: DailyPlayStatDto[] = [
			{ date: '2026-11-29', playCount: 2, watchDurationSec: 5_400, media: [], users: [] },
			{ date: '2026-11-30', playCount: 3, watchDurationSec: 9_000, media: [], users: [] }
		];

		const view = render(DailyActivityPanel, {
			props: {
				playsPerDay: daysWithoutMedia,
				range: '7d',
				metric: 'duration',
				selectedServerId: 'srv-plex',
				userId: 'u-alice',
				timeZone: 'UTC'
			}
		});

		// Mobile auto-selects latest active day (2026-11-30) and fetches user daily media
		expect(await screen.findByText('Dune')).toBeTruthy();
		expect(getSpy).toHaveBeenCalledTimes(1);
		expect(getSpy).toHaveBeenCalledWith(
			'/api/v1/stats/users/{userId}/daily-media',
			expect.objectContaining({
				params: {
					path: { userId: 'u-alice' },
					query: {
						date: '2026-11-30',
						metric: 'duration',
						serverId: 'srv-plex',
						tz: 'UTC'
					}
				}
			})
		);

		// Tapping 2026-11-29 fetches Blade Runner; tapping back to 2026-11-30 uses cache without refetch
		await fireEvent.click(screen.getByRole('button', { name: /2026-11-29/ }));
		expect(await screen.findByText('Blade Runner')).toBeTruthy();
		expect(getSpy).toHaveBeenCalledTimes(2);

		await fireEvent.click(screen.getByRole('button', { name: /2026-11-30/ }));
		expect(await screen.findByText('Dune')).toBeTruthy();
		expect(getSpy).toHaveBeenCalledTimes(2);

		// Switching to coarse month granularity (all-time) does NOT call /daily-media
		await view.rerender({
			playsPerDay: [
				{ date: '2026-11-01', endDate: '2026-11-30', playCount: 5, watchDurationSec: 14_400, media: [], users: [] }
			],
			range: 'all',
			metric: 'duration',
			granularity: 'month',
			selectedServerId: 'srv-plex',
			userId: 'u-alice',
			timeZone: 'UTC'
		});
		expect(getSpy).toHaveBeenCalledTimes(2);
	});
});
