import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api } from '$api/client';
import type {
	RequestFunnelRequestersResponse,
	RequestFunnelResponse
} from '$api/types';
import { clearRouteCache } from '$lib/routeCache';
import RequestFunnelPanel from './RequestFunnelPanel.svelte';

function makeFunnel(overrides: Partial<RequestFunnelResponse> = {}): RequestFunnelResponse {
	return {
		seerrConfigured: true,
		seerrEnabled: true,
		cachedRequestCount: 10,
		range: '90d',
		mediaType: null,
		stages: {
			requestedCount: 10,
			availableCount: 8,
			startedByAnyoneCount: 6,
			completedByAnyoneCount: 4,
			startedByRequesterCount: 5,
			completedByRequesterCount: 3,
			availableRatePercent: 80,
			watchedByAnyoneRatePercent: 75,
			completedByAnyoneRatePercent: 50,
			watchedByRequesterRatePercent: 62.5,
			completedByRequesterRatePercent: 37.5
		},
		totalRequestedBytes: 240 * 1024 ** 3,
		medianTimeToFirstPlaySec: 2 * 86_400,
		p90TimeToFirstPlaySec: 14 * 86_400,
		requesterMedianTimeToFirstPlaySec: 3 * 86_400,
		requesterP90TimeToFirstPlaySec: 20 * 86_400,
		timeToFirstPlayBuckets: [
			{ key: 'under_24h', label: '< 24h', count: 2, sharePercent: 25 },
			{ key: '1_to_7d', label: '1–7d', count: 2, sharePercent: 25 },
			{ key: '8_to_30d', label: '8–30d', count: 1, sharePercent: 12.5 },
			{ key: 'over_30d', label: '30d+', count: 1, sharePercent: 12.5 },
			{ key: 'never_watched', label: 'Never watched', count: 2, sharePercent: 25 }
		],
		requesterTimeToFirstPlayBuckets: [
			{ key: 'under_24h', label: '< 24h', count: 1, sharePercent: 12.5 },
			{ key: '1_to_7d', label: '1–7d', count: 2, sharePercent: 25 },
			{ key: '8_to_30d', label: '8–30d', count: 1, sharePercent: 12.5 },
			{ key: 'over_30d', label: '30d+', count: 1, sharePercent: 12.5 },
			{ key: 'never_watched', label: 'Never watched', count: 3, sharePercent: 37.5 }
		],
		...overrides
	};
}

function makeRequesters(
	overrides: Partial<RequestFunnelRequestersResponse> = {}
): RequestFunnelRequestersResponse {
	return {
		seerrConfigured: true,
		seerrEnabled: true,
		cachedRequestCount: 10,
		range: '90d',
		mediaType: null,
		sort: 'requests_desc',
		totalRequesters: 2,
		requesters: [
			{
				requesterKey: 'account:acc-alice',
				displayName: 'Alice',
				miruUserId: 'u-alice',
				miruAccountId: 'acc-alice',
				requesterMatched: true,
				totalRequests: 6,
				availableCount: 5,
				watchedByRequesterCount: 4,
				completedByRequesterCount: 3,
				watchedByRequesterPercent: 80,
				watchedByAnyoneCount: 4,
				completedByAnyoneCount: 3,
				watchedByAnyonePercent: 80,
				unwatchedCount: 1,
				medianTimeToFirstPlaySec: 4 * 3_600,
				requesterMedianTimeToFirstPlaySec: 4 * 3_600,
				totalRequestedBytes: 150 * 1024 ** 3
			},
			{
				requesterKey: 'seerr:99',
				displayName: 'External Guest',
				miruUserId: null,
				miruAccountId: null,
				requesterMatched: false,
				totalRequests: 4,
				availableCount: 3,
				watchedByRequesterCount: 0,
				completedByRequesterCount: 0,
				watchedByRequesterPercent: null,
				watchedByAnyoneCount: 2,
				completedByAnyoneCount: 1,
				watchedByAnyonePercent: 66.7,
				unwatchedCount: 1,
				medianTimeToFirstPlaySec: 5 * 86_400,
				requesterMedianTimeToFirstPlaySec: null,
				totalRequestedBytes: 90 * 1024 ** 3
			}
		],
		...overrides
	};
}

describe('RequestFunnelPanel', () => {
	beforeEach(() => {
		clearRouteCache();
	});

	afterEach(() => {
		vi.restoreAllMocks();
		cleanup();
		clearRouteCache();
	});

	it('renders setup prompt when Seerr is not configured', async () => {
		vi.spyOn(api, 'GET').mockImplementation(((url: string) => {
			if (url === '/api/v1/stats/request-funnel') {
				return Promise.resolve({
					data: makeFunnel({ seerrConfigured: false, seerrEnabled: false, cachedRequestCount: 0 }),
					response: new Response(null, { status: 200 })
				});
			}
			return Promise.resolve({
				data: makeRequesters({
					seerrConfigured: false,
					seerrEnabled: false,
					cachedRequestCount: 0,
					totalRequesters: 0,
					requesters: []
				}),
				response: new Response(null, { status: 200 })
			});
		}) as never);

		render(RequestFunnelPanel);
		expect(await screen.findByText('Connect Seerr to track the request funnel')).toBeTruthy();
		expect(screen.getByRole('link', { name: 'Configure Seerr' }).getAttribute('href')).toBe(
			'/admin#integrations'
		);
	});

	it('renders KPIs, funnel steps, distribution buckets, audience toggle, sorting, user links, and zombie drill-down', async () => {
		const getSpy = vi.spyOn(api, 'GET').mockImplementation(((
			url: string,
			opts?: { params?: { query?: Record<string, unknown> } }
		) => {
			const q = opts?.params?.query ?? {};
			if (url === '/api/v1/stats/request-funnel') {
				return Promise.resolve({
					data: makeFunnel({
						range: (q.range as RequestFunnelResponse['range']) ?? '90d'
					}),
					response: new Response(null, { status: 200 })
				});
			}
			return Promise.resolve({
				data: makeRequesters({
					range: (q.range as RequestFunnelRequestersResponse['range']) ?? '90d',
					sort: (q.sort as RequestFunnelRequestersResponse['sort']) ?? 'requests_desc'
				}),
				response: new Response(null, { status: 200 })
			});
		}) as never);

		const onInspect = vi.fn();
		render(RequestFunnelPanel, { props: { onInspectZombieRequester: onInspect } });

		const summary = await screen.findByRole('region', { name: 'Request funnel summary' });
		expect(summary.textContent).toContain('75%');
		expect(summary.textContent).toContain('2d');
		expect(summary.textContent).toContain('240 GB');

		// Switch Watched by -> Requester (updates KPI & funnel without refetching)
		const audienceGroup = screen.getByRole('radiogroup', { name: 'Watched by' });
		await fireEvent.click(within(audienceGroup).getByRole('radio', { name: 'Requester' }));
		expect(summary.textContent).toContain('62.5%');
		expect(summary.textContent).toContain('by requester');
		expect(summary.textContent).toContain('3d');

		// Change date range -> 365d
		const rangeGroup = screen.getByRole('radiogroup', { name: 'Funnel date range' });
		await fireEvent.click(within(rangeGroup).getByRole('radio', { name: '365d' }));
		await waitFor(() => {
			expect(getSpy).toHaveBeenCalledWith(
				'/api/v1/stats/request-funnel',
				expect.objectContaining({
					params: expect.objectContaining({ query: expect.objectContaining({ range: '365d' }) })
				})
			);
		});

		// Sort requester table by Median Wait -> median_time_asc
		await fireEvent.click(screen.getByRole('button', { name: 'Median Wait' }));
		await waitFor(() => {
			expect(getSpy).toHaveBeenCalledWith(
				'/api/v1/stats/request-funnel/requesters',
				expect.objectContaining({
					params: expect.objectContaining({
						query: expect.objectContaining({ sort: 'median_time_asc' })
					})
				})
			);
		});

		// Matched requester links to /users/[id]; unlinked requester shows label
		const aliceLink = screen.getByRole('link', { name: 'Alice' });
		expect(aliceLink.getAttribute('href')).toBe('/users/acc-alice');
		expect(screen.getByText('Unlinked requester')).toBeTruthy();

		// Admin drill-down links to /requests pre-filtered by raw requesterId (prefix stripped for seerr:)
		const aliceRequestsLink = screen.getByRole('link', { name: "View Alice's requests" });
		expect(aliceRequestsLink.getAttribute('href')).toBe(
			'/requests?view=all&requesterId=acc-alice&requesterName=Alice'
		);
		const guestRequestsLink = screen.getByRole('link', { name: "View External Guest's requests" });
		expect(guestRequestsLink.getAttribute('href')).toBe(
			'/requests?view=all&requesterId=99&requesterName=External%20Guest'
		);

		// Clicking unwatched drill-down invokes callback with canonical requesterKey and displayName
		const table = screen.getByRole('table');
		const unwatchedButtons = within(table).getAllByRole('button', {
			name: /Inspect Alice's 1 unwatched request in Zombie Requests/i
		});
		await fireEvent.click(unwatchedButtons[0]);
		expect(onInspect).toHaveBeenCalledWith('account:acc-alice', 'Alice');
	});

	it('collapses empty filtered windows into a single actionable empty state with Reset filters recovery', async () => {
		const getSpy = vi.spyOn(api, 'GET').mockImplementation(((
			url: string,
			opts?: { params?: { query?: Record<string, unknown> } }
		) => {
			const q = opts?.params?.query ?? {};
			const empty = q.range !== 'all';
			if (url === '/api/v1/stats/request-funnel') {
				return Promise.resolve({
					data: empty
						? makeFunnel({
								range: (q.range as RequestFunnelResponse['range']) ?? '90d',
								stages: {
									requestedCount: 0,
									availableCount: 0,
									startedByAnyoneCount: 0,
									completedByAnyoneCount: 0,
									startedByRequesterCount: 0,
									completedByRequesterCount: 0,
									availableRatePercent: null,
									watchedByAnyoneRatePercent: null,
									completedByAnyoneRatePercent: null,
									watchedByRequesterRatePercent: null,
									completedByRequesterRatePercent: null
								},
								totalRequestedBytes: 0,
								medianTimeToFirstPlaySec: null,
								p90TimeToFirstPlaySec: null,
								requesterMedianTimeToFirstPlaySec: null,
								requesterP90TimeToFirstPlaySec: null
							})
						: makeFunnel({ range: 'all' }),
					response: new Response(null, { status: 200 })
				});
			}
			return Promise.resolve({
				data: makeRequesters({
					range: (q.range as RequestFunnelRequestersResponse['range']) ?? '90d',
					totalRequesters: empty ? 0 : 2,
					requesters: empty ? [] : makeRequesters().requesters
				}),
				response: new Response(null, { status: 200 })
			});
		}) as never);

		render(RequestFunnelPanel);
		expect(await screen.findByText('No media requests in last 90 days')).toBeTruthy();
		expect(screen.queryByRole('region', { name: 'Request conversion funnel' })).toBeNull();
		expect(screen.queryByRole('region', { name: 'Requester breakdown' })).toBeNull();

		await fireEvent.click(screen.getByRole('button', { name: 'Show all time' }));
		await waitFor(() => {
			expect(getSpy).toHaveBeenCalledWith(
				'/api/v1/stats/request-funnel',
				expect.objectContaining({
					params: expect.objectContaining({ query: expect.objectContaining({ range: 'all' }) })
				})
			);
		});
		expect(await screen.findByRole('region', { name: 'Request conversion funnel' })).toBeTruthy();
	});

	it('offers a retry button when loading fails and recovers cleanly', async () => {
		vi.spyOn(api, 'GET')
			.mockRejectedValueOnce(new Error('Offline'))
			.mockRejectedValueOnce(new Error('Offline'))
			.mockResolvedValueOnce({ data: makeFunnel(), response: new Response(null, { status: 200 }) } as never)
			.mockResolvedValueOnce({
				data: makeRequesters(),
				response: new Response(null, { status: 200 })
			} as never);

		render(RequestFunnelPanel);
		const alert = await screen.findByRole('alert');
		expect(alert.textContent).toContain("Couldn't load request funnel analytics");

		await fireEvent.click(within(alert).getByRole('button', { name: 'Try again' }));
		expect(await screen.findByRole('region', { name: 'Request funnel summary' })).toBeTruthy();
	});

	it('avoids dimming at 0-149ms on range switch and only dims after the 150ms refresh delay', async () => {
		vi.useFakeTimers();
		try {
			let resolve30dFunnel!: (value: unknown) => void;
			let resolve30dRequesters!: (value: unknown) => void;

			vi.spyOn(api, 'GET').mockImplementation(((
				path: string,
				opts?: { params?: { query?: { range?: string } } }
			) => {
				const range = opts?.params?.query?.range;
				if (path === '/api/v1/stats/request-funnel') {
					if (range === '30d') {
						return new Promise((resolve) => {
							resolve30dFunnel = resolve;
						});
					}
					return Promise.resolve({ data: makeFunnel(), response: new Response(null, { status: 200 }) });
				}
				if (range === '30d') {
					return new Promise((resolve) => {
						resolve30dRequesters = resolve;
					});
				}
				return Promise.resolve({ data: makeRequesters(), response: new Response(null, { status: 200 }) });
			}) as never);

			render(RequestFunnelPanel);
			await vi.advanceTimersByTimeAsync(0);

			const summary = screen.getByRole('region', { name: 'Request funnel summary' });
			const requestersTableWrap = screen
				.getByTestId('funnel-requesters-count')
				.closest('section')!
				.querySelector('div.flex.flex-col.gap-3\\.5.transition-opacity') as HTMLElement;

			expect(summary.className).not.toContain('opacity-65');
			expect(requestersTableWrap.className).not.toContain('opacity-65');

			const rangeGroup = screen.getByRole('radiogroup', { name: 'Funnel date range' });
			await fireEvent.click(within(rangeGroup).getByRole('radio', { name: '30d' }));
			await vi.advanceTimersByTimeAsync(149);
			expect(summary.className).not.toContain('opacity-65');
			expect(requestersTableWrap.className).not.toContain('opacity-65');

			await vi.advanceTimersByTimeAsync(1);
			expect(summary.className).toContain('opacity-65');
			expect(requestersTableWrap.className).toContain('opacity-65');

			resolve30dFunnel({
				data: makeFunnel({ range: '30d' }),
				response: new Response(null, { status: 200 })
			});
			resolve30dRequesters({
				data: makeRequesters(),
				response: new Response(null, { status: 200 })
			});
			await vi.advanceTimersByTimeAsync(0);
			expect(summary.className).not.toContain('opacity-65');
			expect(requestersTableWrap.className).not.toContain('opacity-65');
		} finally {
			vi.useRealTimers();
		}
	});

	it('omits the View requests link when requesterKey is unknown', async () => {
		vi.spyOn(api, 'GET').mockImplementation(((url: string) => {
			if (url === '/api/v1/stats/request-funnel') {
				return Promise.resolve({
					data: makeFunnel(),
					response: new Response(null, { status: 200 })
				});
			}
			return Promise.resolve({
				data: makeRequesters({
					totalRequesters: 1,
					requesters: [
						{
							...makeRequesters().requesters[1],
							requesterKey: 'unknown',
							displayName: 'Unknown'
						}
					]
				}),
				response: new Response(null, { status: 200 })
			});
		}) as never);

		render(RequestFunnelPanel);
		expect(await screen.findByText('Unknown')).toBeTruthy();
		expect(screen.queryByRole('link', { name: /View Unknown's requests/i })).toBeNull();
	});
});
