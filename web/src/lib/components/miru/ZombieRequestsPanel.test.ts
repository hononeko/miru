import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api } from '$api/client';
import type { ZombieRequestItemResponse, ZombieRequestsResponse } from '$api/types';
import { clearRouteCache } from '$lib/routeCache';
import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
import { serversStore } from '$stores/servers.svelte';
import ZombieRequestsPanel from './ZombieRequestsPanel.svelte';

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
		vi.restoreAllMocks();
		cleanup();
		clearRouteCache();
		serversStore.reset();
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
});
