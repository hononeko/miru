import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api } from '$api/client';
import type { PrincipalResponse, ZombieRequestItemResponse, ZombieRequestsResponse } from '$api/types';
import { queryKeys } from '$lib/query/queryKeys';
import { clearRouteCache, writeRouteCache } from '$lib/routeCache';
import { authStore } from '$stores/auth.svelte';
import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
import { serversStore } from '$stores/servers.svelte';
import ZombieRequestsPanel from './ZombieRequestsPanel.svelte';

function makeAdminPrincipal(): PrincipalResponse {
	return {
		accountId: 'acc-admin',
		username: 'admin',
		email: null,
		role: 'ADMIN',
		linkedMediaUserIds: [],
		authSource: 'SESSION_COOKIE',
		authProvider: 'LOCAL',
		avatarUrl: null
	};
}

function makeItem(overrides: Partial<ZombieRequestItemResponse> = {}): ZombieRequestItemResponse {
	return {
		requestId: 101,
		mediaType: 'movie',
		is4k: true,
		title: 'Dune: Part Two',
		year: 2024,
		ratingKey: 'rk-dune',
		serverId: 'srv-plex',
		serverName: 'Home Plex',
		serverType: 'plex',
		thumbUrl: '/api/v1/media/rk-dune/thumb?serverId=srv-plex',
		fileSizeBytes: 45 * 1024 ** 3,
		videoResolution: '4k',
		episodeCount: null,
		requesterKey: 'account:acc-alice',
		requesterDisplayName: 'Alice',
		miruUserId: 'u-alice',
		miruAccountId: 'acc-alice',
		requesterMatched: true,
		requestedAtMs: Date.now() - 95 * 86_400_000,
		availableAtMs: Date.now() - 90 * 86_400_000,
		daysSinceAvailable: 90,
		totalPlayCount: 0,
		requesterPlayCount: 0,
		...overrides
	};
}

function makeReport(overrides: Partial<ZombieRequestsResponse> = {}): ZombieRequestsResponse {
	return {
		seerrConfigured: true,
		seerrEnabled: true,
		cachedRequestCount: 12,
		unwatchedDays: 60,
		scope: 'anyone',
		sort: 'size_desc',
		totalZombieCount: 2,
		totalReclaimableBytes: 60 * 1024 ** 3,
		requesterBreakdown: [
			{
				requesterKey: 'account:acc-alice',
				displayName: 'Alice',
				miruUserId: 'u-alice',
				miruAccountId: 'acc-alice',
				requesterMatched: true,
				zombieCount: 1,
				totalReclaimableBytes: 45 * 1024 ** 3
			},
			{
				requesterKey: 'user:u-bob',
				displayName: 'Bob',
				miruUserId: 'u-bob',
				miruAccountId: null,
				requesterMatched: true,
				zombieCount: 1,
				totalReclaimableBytes: 15 * 1024 ** 3
			}
		],
		items: [
			makeItem(),
			makeItem({
				requestId: 102,
				mediaType: 'tv',
				is4k: false,
				title: 'Andor',
				year: 2022,
				ratingKey: 'rk-andor',
				fileSizeBytes: 15 * 1024 ** 3,
				videoResolution: '1080',
				episodeCount: 12,
				requesterKey: 'user:u-bob',
				requesterDisplayName: 'Bob',
				miruUserId: 'u-bob',
				miruAccountId: null,
				daysSinceAvailable: 75,
				totalPlayCount: 2,
				requesterPlayCount: 0
			})
		],
		...overrides
	};
}

describe('ZombieRequestsPanel', () => {
	beforeEach(() => {
		clearRouteCache();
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
	});

	afterEach(() => {
		vi.useRealTimers();
		vi.restoreAllMocks();
		cleanup();
		clearRouteCache();
		serversStore.reset();
		authStore.principal = null;
	});

	it('renders setup prompt linking to Admin Integrations when Seerr is not configured', async () => {
		vi.spyOn(api, 'GET').mockResolvedValue({
			data: makeReport({
				seerrConfigured: false,
				seerrEnabled: false,
				cachedRequestCount: 0,
				totalZombieCount: 0,
				totalReclaimableBytes: 0,
				requesterBreakdown: [],
				items: []
			}),
			response: new Response(null, { status: 200 })
		} as never);

		render(ZombieRequestsPanel);

		expect(await screen.findByText('Connect Seerr to detect zombie requests')).toBeTruthy();
		const link = screen.getByRole('link', { name: 'Configure Seerr' });
		expect(link.getAttribute('href')).toBe('/admin#integrations');
	});

	it('renders paused and unsynced empty states cleanly', async () => {
		vi.spyOn(api, 'GET').mockResolvedValueOnce({
			data: makeReport({
				seerrConfigured: true,
				seerrEnabled: false,
				cachedRequestCount: 0,
				totalZombieCount: 0,
				totalReclaimableBytes: 0,
				requesterBreakdown: [],
				items: []
			}),
			response: new Response(null, { status: 200 })
		} as never);

		render(ZombieRequestsPanel);
		expect(await screen.findByText('Seerr request sync is paused')).toBeTruthy();
		expect(screen.getByRole('link', { name: 'Open Integrations' }).getAttribute('href')).toBe(
			'/admin#integrations'
		);
	});

	it('supports threshold, scope, media type, requester pills, sort, cards toggle, modal open, and CSV export', async () => {
		const getSpy = vi.spyOn(api, 'GET').mockImplementation(((
			_url: string,
			opts?: { params?: { query?: Record<string, unknown> } }
		) => {
			const q = opts?.params?.query ?? {};
			const scope = (q.scope as ZombieRequestsResponse['scope']) ?? 'anyone';
			const unwatchedDays = Number(q.unwatchedDays ?? 60);
			const sort = (q.sort as ZombieRequestsResponse['sort']) ?? 'size_desc';
			const report = makeReport({ scope, unwatchedDays, sort });
			return Promise.resolve({
				data: report,
				response: new Response(null, { status: 200 })
			});
		}) as never);

		const openModalSpy = vi.spyOn(mediaDetailsModal, 'open').mockResolvedValue();
		const createUrlSpy = vi.spyOn(URL, 'createObjectURL').mockReturnValue('blob:test');
		const revokeUrlSpy = vi.spyOn(URL, 'revokeObjectURL').mockImplementation(() => {});
		const clickSpy = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => {});

		render(ZombieRequestsPanel);

		await screen.findByText('Dune: Part Two');
		const summary = screen.getByRole('region', { name: 'Zombie requests summary' });
		expect(summary.textContent).toContain('60.0 GB');
		expect(summary.textContent).toContain('Flagged Requests');
		expect(screen.getByText('Andor')).toBeTruthy();
		expect(screen.getByText('1080P')).toBeTruthy();
		expect(screen.getByRole('table').textContent).toContain('2 plays by others');

		// Switch scope to Requester
		const scopeGroup = screen.getByRole('radiogroup', { name: 'Unwatched by' });
		await fireEvent.click(within(scopeGroup).getByRole('radio', { name: 'Requester' }));
		await waitFor(() => {
			expect(getSpy).toHaveBeenCalledWith(
				'/api/v1/libraries/zombie-requests',
				expect.objectContaining({
					params: expect.objectContaining({
						query: expect.objectContaining({ scope: 'requester' })
					})
				})
			);
		});

		// Change threshold to 90d
		const thresholdGroup = screen.getByRole('radiogroup', { name: 'Unwatched threshold' });
		await fireEvent.click(within(thresholdGroup).getByRole('radio', { name: '90d' }));
		await waitFor(() => {
			expect(getSpy).toHaveBeenCalledWith(
				'/api/v1/libraries/zombie-requests',
				expect.objectContaining({
					params: expect.objectContaining({
						query: expect.objectContaining({ unwatchedDays: 90 })
					})
				})
			);
		});

		// Filter by requester breakdown pill
		const breakdown = screen.getByRole('region', { name: 'Breakdown by requester' });
		await fireEvent.click(within(breakdown).getByRole('button', { name: /Alice/ }));
		await waitFor(() => {
			expect(getSpy).toHaveBeenCalledWith(
				'/api/v1/libraries/zombie-requests',
				expect.objectContaining({
					params: expect.objectContaining({
						query: expect.objectContaining({ requesterId: 'account:acc-alice' })
					})
				})
			);
		});

		// Toggle media type to Movies
		const mediaGroup = screen.getByRole('radiogroup', { name: 'Media type filter' });
		await fireEvent.click(within(mediaGroup).getByRole('radio', { name: 'Movies' }));
		await waitFor(() => {
			expect(getSpy).toHaveBeenCalledWith(
				'/api/v1/libraries/zombie-requests',
				expect.objectContaining({
					params: expect.objectContaining({
						query: expect.objectContaining({ mediaType: 'movie' })
					})
				})
			);
		});

		// Sort by Available column -> age_desc
		await fireEvent.click(screen.getByRole('button', { name: 'Available' }));
		await waitFor(() => {
			expect(getSpy).toHaveBeenCalledWith(
				'/api/v1/libraries/zombie-requests',
				expect.objectContaining({
					params: expect.objectContaining({
						query: expect.objectContaining({ sort: 'age_desc' })
					})
				})
			);
		});

		// Open media details modal on title click
		await fireEvent.click(screen.getByRole('button', { name: 'Dune: Part Two' }));
		expect(openModalSpy).toHaveBeenCalledWith('rk-dune', { serverId: 'srv-plex' });

		// Switch to Cards view
		const viewGroup = screen.getByRole('radiogroup', { name: 'Zombie requests view' });
		await fireEvent.click(within(viewGroup).getByRole('radio', { name: 'Cards' }));
		expect(screen.getByTestId('zombie-requests-panel').textContent).toContain('Available 90 days ago');

		// Export CSV
		await fireEvent.click(screen.getByRole('button', { name: /Export CSV/ }));
		await waitFor(() => {
			expect(createUrlSpy).toHaveBeenCalledTimes(1);
			expect(clickSpy).toHaveBeenCalledTimes(1);
			expect(revokeUrlSpy).toHaveBeenCalledWith('blob:test');
		});
	});

	it('offers a retry action when loading fails and recovers on click', async () => {
		const getSpy = vi
			.spyOn(api, 'GET')
			.mockRejectedValueOnce(new Error('Network offline'))
			.mockResolvedValueOnce({
				data: makeReport(),
				response: new Response(null, { status: 200 })
			} as never);

		render(ZombieRequestsPanel);

		const alert = await screen.findByRole('alert');
		expect(alert.textContent).toContain("Couldn't load zombie requests");

		await fireEvent.click(within(alert).getByRole('button', { name: 'Try again' }));

		expect(await screen.findByText('Dune: Part Two')).toBeTruthy();
		expect(getSpy).toHaveBeenCalledTimes(2);
	});

	it('renders safe Open in Seerr deep-links in table and cards views and omits unsafe or missing URLs', async () => {
		const openModalSpy = vi.spyOn(mediaDetailsModal, 'open').mockResolvedValue();
		vi.spyOn(api, 'GET').mockResolvedValue({
			data: makeReport({
				items: [
					makeItem({
						requestId: 101,
						title: 'Dune: Part Two',
						tmdbId: 693134,
						seerrUrl: 'https://requests.example.com/movie/693134'
					}),
					makeItem({
						requestId: 102,
						mediaType: 'tv',
						title: 'Andor',
						ratingKey: 'rk-andor',
						tmdbId: 83867,
						seerrUrl: 'javascript:alert(1)'
					})
				]
			}),
			response: new Response(null, { status: 200 })
		} as never);

		render(ZombieRequestsPanel);

		await screen.findByText('Dune: Part Two');

		// Table view: renders safe link for Dune, rejects javascript: URL for Andor
		const tableSeerrLink = screen.getByRole('link', { name: 'Open in Seerr — Dune: Part Two' });
		expect(tableSeerrLink.getAttribute('href')).toBe('https://requests.example.com/movie/693134');
		expect(tableSeerrLink.getAttribute('target')).toBe('_blank');
		expect(tableSeerrLink.getAttribute('rel')).toBe('noopener noreferrer');
		expect(screen.queryByRole('link', { name: /Open in Seerr — Andor/i })).toBeNull();

		// Switch to Cards view: renders safe link without nesting inside button, and title button still opens modal
		const viewGroup = screen.getByRole('radiogroup', { name: 'Zombie requests view' });
		await fireEvent.click(within(viewGroup).getByRole('radio', { name: 'Cards' }));

		const cardSeerrLink = screen.getByRole('link', { name: 'Open in Seerr — Dune: Part Two' });
		expect(cardSeerrLink.getAttribute('href')).toBe('https://requests.example.com/movie/693134');
		expect(cardSeerrLink.closest('button')).toBeNull();
		expect(screen.queryByRole('link', { name: /Open in Seerr — Andor/i })).toBeNull();

		await fireEvent.click(screen.getByRole('button', { name: 'Dune: Part Two' }));
		expect(openModalSpy).toHaveBeenCalledWith('rk-dune', { serverId: 'srv-plex' });
	});

	it('avoids dimming or disabling controls on fast filter switches and only dims after the 150ms refresh delay', async () => {
		vi.useFakeTimers();
		authStore.loading = false;
		authStore.principal = makeAdminPrincipal();

		let resolveMovies!: (value: unknown) => void;
		let resolveTv!: (value: unknown) => void;

		vi.spyOn(api, 'GET').mockImplementation(((
			_url: string,
			opts?: { params?: { query?: Record<string, unknown> } }
		) => {
			const mediaType = opts?.params?.query?.mediaType as string | undefined;
			if (mediaType === 'movie') {
				return new Promise((resolve) => {
					resolveMovies = resolve;
				});
			}
			if (mediaType === 'tv') {
				return new Promise((resolve) => {
					resolveTv = resolve;
				});
			}
			return Promise.resolve({
				data: makeReport(),
				response: new Response(null, { status: 200 })
			});
		}) as never);

		render(ZombieRequestsPanel);
		await vi.waitFor(() => {
			expect(screen.getByText('Dune: Part Two')).toBeTruthy();
		});

		const summary = screen.getByRole('region', { name: 'Zombie requests summary' });
		const results = screen.getByTestId('zombie-results');
		const exportBtn = screen.getByRole('button', { name: /Export CSV/ }) as HTMLButtonElement;
		const mediaGroup = screen.getByRole('radiogroup', { name: 'Media type filter' });

		// Fast (<150ms) filter switch to Movies: never dims summary/table, disables Export CSV while placeholder data is shown
		await fireEvent.click(within(mediaGroup).getByRole('radio', { name: 'Movies' }));
		await vi.advanceTimersByTimeAsync(80);
		expect(summary.className).not.toContain('opacity-65');
		expect(results.className).not.toContain('opacity-65');
		expect(exportBtn.disabled).toBe(true);

		resolveMovies({
			data: makeReport({
				totalZombieCount: 1,
				totalReclaimableBytes: 45 * 1024 ** 3,
				items: [makeItem()]
			}),
			response: new Response(null, { status: 200 })
		});
		await vi.advanceTimersByTimeAsync(0);
		expect(screen.queryByText('Andor')).toBeNull();
		expect(summary.className).not.toContain('opacity-65');
		expect(results.className).not.toContain('opacity-65');
		expect(exportBtn.disabled).toBe(false);

		// Slow (>=150ms) filter switch to TV Shows: stays crisp until 150ms, then dims until resolved
		await fireEvent.click(within(mediaGroup).getByRole('radio', { name: 'TV Shows' }));
		await vi.advanceTimersByTimeAsync(149);
		expect(summary.className).not.toContain('opacity-65');
		expect(results.className).not.toContain('opacity-65');

		await vi.advanceTimersByTimeAsync(1);
		expect(summary.className).toContain('opacity-65');
		expect(results.className).toContain('opacity-65');
		expect(exportBtn.disabled).toBe(true);

		resolveTv({
			data: makeReport({
				totalZombieCount: 1,
				totalReclaimableBytes: 15 * 1024 ** 3,
				items: [
					makeItem({
						requestId: 102,
						mediaType: 'tv',
						is4k: false,
						title: 'Andor',
						ratingKey: 'rk-andor',
						fileSizeBytes: 15 * 1024 ** 3
					})
				]
			}),
			response: new Response(null, { status: 200 })
		});
		await vi.advanceTimersByTimeAsync(0);
		expect(screen.getByText('Andor')).toBeTruthy();
		expect(summary.className).not.toContain('opacity-65');
		expect(results.className).not.toContain('opacity-65');
		expect(exportBtn.disabled).toBe(false);
	});

	it('hydrates previously viewed filters from routeCache immediately and keeps Load more separate from page-1 cache', async () => {
		authStore.loading = false;
		authStore.principal = makeAdminPrincipal();

		let resolveRevalidateAll!: (value: unknown) => void;
		let allPage1Calls = 0;

		vi.spyOn(api, 'GET').mockImplementation(((
			_url: string,
			opts?: { params?: { query?: Record<string, unknown> } }
		) => {
			const q = opts?.params?.query ?? {};
			const mediaType = q.mediaType as string | undefined;
			const offset = Number(q.offset ?? 0);
			if (mediaType === 'movie') {
				return Promise.resolve({
					data: makeReport({
						totalZombieCount: 1,
						items: [makeItem()]
					}),
					response: new Response(null, { status: 200 })
				});
			}
			if (offset > 0) {
				return Promise.resolve({
					data: makeReport({
						totalZombieCount: 3,
						items: [
							makeItem({
								requestId: 103,
								title: 'Arrival',
								ratingKey: 'rk-arrival'
							})
						]
					}),
					response: new Response(null, { status: 200 })
				});
			}
			allPage1Calls += 1;
			if (allPage1Calls === 1) {
				return Promise.resolve({
					data: makeReport({ totalZombieCount: 3 }),
					response: new Response(null, { status: 200 })
				});
			}
			return new Promise((resolve) => {
				resolveRevalidateAll = resolve;
			});
		}) as never);

		render(ZombieRequestsPanel);
		await screen.findByText('Dune: Part Two');

		// Load page 2 -> appends Arrival without polluting page-1 cache
		await fireEvent.click(screen.getByRole('button', { name: 'Load more' }));
		expect(await screen.findByText('Arrival')).toBeTruthy();

		// Switch to Movies
		const mediaGroup = screen.getByRole('radiogroup', { name: 'Media type filter' });
		await fireEvent.click(within(mediaGroup).getByRole('radio', { name: 'Movies' }));
		await waitFor(() => {
			expect(screen.queryByText('Andor')).toBeNull();
			expect(screen.queryByText('Arrival')).toBeNull();
		});

		// Switch back to All -> synchronously hydrates cached page 1 (Dune + Andor, not page-2 Arrival) before network settles
		await fireEvent.click(within(mediaGroup).getByRole('radio', { name: 'All' }));
		expect(screen.getByText('Andor')).toBeTruthy();
		expect(screen.queryByText('Arrival')).toBeNull();

		resolveRevalidateAll({
			data: makeReport({ totalZombieCount: 3 }),
			response: new Response(null, { status: 200 })
		});
		await waitFor(() => {
			expect(screen.getByText('Dune: Part Two')).toBeTruthy();
			expect(screen.getByText('Andor')).toBeTruthy();
		});
	});

	it('drops stale extraItems and extraTotalCount when the same query key refetches', async () => {
		let page1Calls = 0;
		vi.spyOn(api, 'GET').mockImplementation(((_path: string, opts?: { params?: { query?: Record<string, unknown> } }) => {
			const offset = Number(opts?.params?.query?.offset ?? 0);
			if (offset > 0) {
				return Promise.resolve({
					data: makeReport({
						totalZombieCount: 3,
						items: [makeItem({ requestId: 103, title: 'Arrival', ratingKey: 'rk-arrival' })]
					}),
					response: new Response(null, { status: 200 })
				});
			}
			page1Calls += 1;
			if (page1Calls === 1) {
				return Promise.resolve({
					data: makeReport({ totalZombieCount: 3 }),
					response: new Response(null, { status: 200 })
				});
			}
			return Promise.resolve({
				data: makeReport({
					totalZombieCount: 1,
					items: [makeItem({ requestId: 200, title: 'Blade Runner', ratingKey: 'rk-br' })]
				}),
				response: new Response(null, { status: 200 })
			});
		}) as never);

		render(ZombieRequestsPanel);
		await screen.findByText('Dune: Part Two');

		await fireEvent.click(screen.getByRole('button', { name: 'Load more' }));
		expect(await screen.findByText('Arrival')).toBeTruthy();

		// Same-key invalidation refetches page 1 with a fresh report -> stale extraItems & total must clear
		const { invalidateMiruQueries } = await import('$lib/query/createMiruQuery.svelte');
		await invalidateMiruQueries('libraries:zombie-requests:');

		await waitFor(() => {
			expect(screen.getByText('Blade Runner')).toBeTruthy();
			expect(screen.queryByText('Arrival')).toBeNull();
		});
	});

	it('keeps cached SWR mount crisp with Export CSV enabled during same-key revalidation', async () => {
		vi.useFakeTimers();
		try {
			authStore.loading = false;
			authStore.principal = makeAdminPrincipal();
			const cached = makeReport();
			writeRouteCache(queryKeys.librariesZombieRequests(null, 60, 'anyone', null, null, 'size_desc'), cached);

			let resolveInitial!: (value: unknown) => void;
			let resolveThreshold!: (value: unknown) => void;

			vi.spyOn(api, 'GET').mockImplementation(((
				_url: string,
				opts?: { params?: { query?: Record<string, unknown> } }
			) => {
				const days = Number(opts?.params?.query?.unwatchedDays ?? 60);
				return new Promise((resolve) => {
					if (days === 90) resolveThreshold = resolve;
					else resolveInitial = resolve;
				});
			}) as never);

			render(ZombieRequestsPanel);
			await vi.advanceTimersByTimeAsync(0);

			const summary = screen.getByRole('region', { name: 'Zombie requests summary' });
			const results = screen.getByTestId('zombie-results');
			const exportBtn = screen.getByRole('button', { name: /Export CSV/ }) as HTMLButtonElement;

			// Silent same-key SWR revalidation (>150ms) must not dim or disable Export CSV
			expect(summary.className).not.toContain('opacity-65');
			expect(results.className).not.toContain('opacity-65');
			expect(exportBtn.disabled).toBe(false);
			await vi.advanceTimersByTimeAsync(500);
			expect(summary.className).not.toContain('opacity-65');
			expect(results.className).not.toContain('opacity-65');
			expect(exportBtn.disabled).toBe(false);

			resolveInitial({ data: cached, response: new Response(null, { status: 200 }) });
			await vi.advanceTimersByTimeAsync(0);

			// Switching threshold disables Export CSV at 0ms, stays crisp until 150ms, then dims
			const thresholdGroup = screen.getByRole('radiogroup', { name: 'Unwatched threshold' });
			await fireEvent.click(within(thresholdGroup).getByRole('radio', { name: '90d' }));
			await vi.advanceTimersByTimeAsync(0);
			expect(exportBtn.disabled).toBe(true);
			expect(summary.className).not.toContain('opacity-65');
			expect(results.className).not.toContain('opacity-65');

			await vi.advanceTimersByTimeAsync(150);
			expect(summary.className).toContain('opacity-65');
			expect(results.className).toContain('opacity-65');

			resolveThreshold({ data: makeReport({ unwatchedDays: 90 }), response: new Response(null, { status: 200 }) });
			await vi.advanceTimersByTimeAsync(0);
			expect(summary.className).not.toContain('opacity-65');
			expect(results.className).not.toContain('opacity-65');
			expect(exportBtn.disabled).toBe(false);
		} finally {
			vi.useRealTimers();
		}
	});
});
