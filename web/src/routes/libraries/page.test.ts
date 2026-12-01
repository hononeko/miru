import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api } from '$api/client';
import type {
	LibraryHygieneSummaryResponse,
	LibrarySectionResponse,
	RecentMediaItemResponse
} from '$api/types';
import { clearRouteCache } from '$lib/routeCache';
import { authStore } from '$stores/auth.svelte';
import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
import { serversStore } from '$stores/servers.svelte';
import LibrariesPage from './+page.svelte';

function makeLibrary(
	serverId: string,
	sectionKey: string,
	title: string,
	overrides: Partial<LibrarySectionResponse> = {}
): LibrarySectionResponse {
	return {
		id: `${serverId}:${sectionKey}`,
		serverId,
		serverName: serverId === 'srv-plex' ? 'Home Plex' : 'Studio Jellyfin',
		serverType: serverId === 'srv-plex' ? 'plex' : 'jellyfin',
		sectionKey,
		title,
		sectionType: 'movie',
		itemCount: 42,
		childCount: 0,
		leafCount: 42,
		totalSizeBytes: 100_000_000_000,
		totalDurationMs: 300_000_000,
		lastSyncedAtMs: 1_700_000_000_000,
		updatedAtMs: 1_700_000_000_000,
		...overrides
	};
}

describe('Libraries page', () => {
	beforeEach(() => {
		clearRouteCache();
		authStore.loading = false;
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
	});

	afterEach(() => {
		vi.restoreAllMocks();
		cleanup();
		clearRouteCache();
		serversStore.reset();
		authStore.principal = null;
	});

	it('keeps existing library cards visible without flashing the loading placeholder when switching servers, and ignores stale responses', async () => {
		const plexLib = makeLibrary('srv-plex', '1', 'Plex Movies');
		const jfLib = makeLibrary('srv-jf', '2', 'Jellyfin Anime');

		let resolvePlex!: (value: unknown) => void;
		let resolveJf!: (value: unknown) => void;

		const getSpy = vi.spyOn(api, 'GET').mockImplementation(((
			url: string,
			opts?: { params?: { query?: { serverId?: string } } }
		) => {
			if (url === '/api/v1/admin/plex/status') {
				return Promise.resolve({
					data: { configured: true, connected: true, credentialSource: 'OAUTH' },
					response: new Response(null, { status: 200 })
				});
			}
			if (url === '/api/v1/libraries/recent') {
				return Promise.resolve({
					data: { items: [] },
					response: new Response(null, { status: 200 })
				});
			}
			if (url === '/api/v1/libraries/hygiene') {
				return Promise.resolve({
					data: {
						unwatchedDays: 180,
						totalStaleCount: 0,
						totalReclaimableBytes: 0,
						neverPlayedCount: 0,
						sections: []
					},
					response: new Response(null, { status: 200 })
				});
			}
			const sid = opts?.params?.query?.serverId;
			if (sid === 'srv-plex') {
				return new Promise((resolve) => {
					resolvePlex = resolve;
				});
			}
			if (sid === 'srv-jf') {
				return new Promise((resolve) => {
					resolveJf = resolve;
				});
			}
			return Promise.resolve({
				data: { libraries: [plexLib, jfLib] },
				response: new Response(null, { status: 200 })
			});
		}) as never);

		render(LibrariesPage);
		await screen.findByRole('heading', { name: 'Plex Movies' });
		expect(screen.getByRole('heading', { name: 'Jellyfin Anime' })).toBeTruthy();

		const countLibCalls = () =>
			getSpy.mock.calls.filter((call) => (call as unknown[])[0] === '/api/v1/libraries').length;

		const initialLibCalls = countLibCalls();
		await fireEvent.click(screen.getByRole('button', { name: 'All Servers' }));
		expect(countLibCalls()).toBe(initialLibCalls);

		// Switching to Plex keeps cards visible while pending (no loading flash)
		await fireEvent.click(screen.getByRole('button', { name: /Home Plex/ }));
		expect(screen.queryByText('Loading library sections…')).toBeNull();
		expect(screen.getByRole('heading', { name: 'Plex Movies' })).toBeTruthy();

		// Rapid switch to Jellyfin drops the stale Plex response
		await fireEvent.click(screen.getByRole('button', { name: /Studio Jellyfin/ }));
		expect(screen.queryByText('Loading library sections…')).toBeNull();

		resolveJf({ data: { libraries: [jfLib] }, response: new Response(null, { status: 200 }) });
		await waitFor(() => {
			expect(screen.queryByRole('heading', { name: 'Plex Movies' })).toBeNull();
			expect(screen.getByRole('heading', { name: 'Jellyfin Anime' })).toBeTruthy();
		});

		resolvePlex({ data: { libraries: [plexLib] }, response: new Response(null, { status: 200 }) });
		await Promise.resolve();
		expect(screen.queryByRole('heading', { name: 'Plex Movies' })).toBeNull();
		expect(screen.getByRole('heading', { name: 'Jellyfin Anime' })).toBeTruthy();
	});

	it('renders overview hero card, sorting, server grouping, hygiene deep link, and cross-library recent additions', async () => {
		const moviesLib = makeLibrary('srv-plex', '1', 'Movies', {
			sectionType: 'movie',
			itemCount: 120,
			leafCount: 120,
			totalSizeBytes: 600 * 1024 ** 3,
			totalDurationMs: 900_000_000_000
		});
		const showsLib = makeLibrary('srv-jf', '2', 'Anime', {
			sectionType: 'show',
			itemCount: 250,
			childCount: 400,
			leafCount: 4_800,
			totalSizeBytes: 200 * 1024 ** 3,
			totalDurationMs: 1_200_000_000_000
		});
		const recentItems: RecentMediaItemResponse[] = [
			{
				ratingKey: 'rk-1',
				serverId: 'srv-plex',
				serverName: 'Home Plex',
				serverType: 'plex',
				sectionKey: '1',
				sectionTitle: 'Movies',
				mediaType: 'movie',
				title: 'Spirited Away',
				videoResolution: '4k',
				addedAtMs: Date.now() - 3_600_000
			}
		];
		const hygieneSummary: LibraryHygieneSummaryResponse = {
			unwatchedDays: 180,
			totalStaleCount: 5,
			totalReclaimableBytes: 42 * 1024 ** 3,
			neverPlayedCount: 3,
			sections: [
				{
					serverId: 'srv-plex',
					serverName: 'Home Plex',
					serverType: 'plex',
					sectionKey: '1',
					title: 'Movies',
					sectionType: 'movie',
					staleCount: 5,
					reclaimableBytes: 42 * 1024 ** 3,
					neverPlayedCount: 3,
					totalSizeBytes: moviesLib.totalSizeBytes
				}
			]
		};

		vi.spyOn(api, 'GET').mockImplementation(((url: string) => {
			if (url === '/api/v1/admin/plex/status') {
				return Promise.resolve({
					data: { configured: true, connected: true, credentialSource: 'OAUTH' },
					response: new Response(null, { status: 200 })
				});
			}
			if (url === '/api/v1/libraries/recent') {
				return Promise.resolve({ data: { items: recentItems }, response: new Response(null, { status: 200 }) });
			}
			if (url === '/api/v1/libraries/hygiene') {
				return Promise.resolve({ data: hygieneSummary, response: new Response(null, { status: 200 }) });
			}
			return Promise.resolve({
				data: { libraries: [showsLib, moviesLib] },
				response: new Response(null, { status: 200 })
			});
		}) as never);

		const openModalSpy = vi.spyOn(mediaDetailsModal, 'open').mockResolvedValue();

		const { container } = render(LibrariesPage);
		await screen.findByRole('heading', { name: 'Movies' });

		// Overview hero card shows Total Storage, typed Catalog counts, Storage Hygiene deep link, and Storage Footprint
		const overview = screen.getByRole('region', { name: 'Library overview' });
		expect(overview.textContent).toContain('800 GB');
		expect(overview.textContent).toContain('120 movies');
		expect(overview.textContent).toContain('250 shows');
		expect(overview.textContent).toContain('42.0 GB');
		expect(overview.textContent).toContain('5 stale items');
		expect(overview.textContent).toContain('Storage Footprint');
		expect(overview.textContent).not.toContain('Click a segment to inspect');
		expect(container.textContent).not.toMatch(/\bavg\b/);
		const inspectLink = within(overview).getByRole('link', { name: /Inspect/i });
		expect(inspectLink.getAttribute('href')).toBe('/libraries/1?serverId=srv-plex&tab=hygiene');

		// TV section without stale bytes displays total runtime in the footer right slot (never "~X avg")
		const animeCard = screen.getByRole('link', { name: /Anime/ });
		expect(animeCard.textContent).toContain('400 seasons · 4,800 episodes');
		expect(animeCard.textContent).toContain('13,888d 21h runtime');
		expect(animeCard.textContent).not.toContain('avg');

		// Movies section with stale bytes displays runtime on the left and stale bytes on the right
		const moviesCard = screen.getByRole('link', { name: /Movies/ });
		expect(moviesCard.textContent).toContain('10,416d 16h runtime');
		expect(moviesCard.textContent).toContain('42.0 GB stale');
		expect(moviesCard.textContent).not.toContain('avg');

		// Default sort is Largest first: Movies (600 GB) before Anime (200 GB)
		const cardTitles = () =>
			Array.from(container.querySelectorAll('section[aria-label="Library sections"] h3'), (el) =>
				el.textContent?.trim()
			);
		expect(cardTitles()).toEqual(['Movies', 'Anime']);

		// Sort by Most items -> Anime (250 shows) before Movies (120 movies)
		const sortGroup = screen.getByRole('radiogroup', { name: 'Sort library sections' });
		await fireEvent.click(within(sortGroup).getByRole('radio', { name: 'Most items' }));
		expect(cardTitles()).toEqual(['Anime', 'Movies']);

		// Toggle By server grouping
		const groupToggle = screen.getByRole('button', { name: 'By server' });
		await fireEvent.click(groupToggle);
		expect(groupToggle.getAttribute('aria-pressed')).toBe('true');
		expect(screen.getByRole('region', { name: 'Home Plex' })).toBeTruthy();
		expect(screen.getByRole('region', { name: 'Studio Jellyfin' })).toBeTruthy();

		// Cross-library Recently Added opens MediaDetailsModal
		const recentSection = screen.getByRole('region', { name: 'Recently added across libraries' });
		const recentBtn = within(recentSection).getByRole('button', { name: /Spirited Away/i });
		await fireEvent.click(recentBtn);
		expect(openModalSpy).toHaveBeenCalledWith('rk-1', { serverId: 'srv-plex' });
	});

	it('hides admin hygiene summary and shows Total Runtime for non-admin viewers', async () => {
		authStore.principal = {
			accountId: 'acc-2',
			username: 'viewer',
			email: null,
			role: 'USER',
			linkedMediaUserIds: ['mu-1'],
			authSource: 'SESSION_COOKIE',
			authProvider: 'LOCAL',
			avatarUrl: null
		};
		const moviesLib = makeLibrary('srv-plex', '1', 'Movies', {
			totalDurationMs: 259_200_000 // 72h -> 3d
		});

		const getSpy = vi.spyOn(api, 'GET').mockImplementation(((url: string) => {
			if (url === '/api/v1/libraries/recent') {
				return Promise.resolve({ data: { items: [] }, response: new Response(null, { status: 200 }) });
			}
			return Promise.resolve({
				data: { libraries: [moviesLib] },
				response: new Response(null, { status: 200 })
			});
		}) as never);

		render(LibrariesPage);
		await screen.findByRole('heading', { name: 'Movies' });

		const overview = screen.getByRole('region', { name: 'Library overview' });
		expect(overview.textContent).toContain('Total Runtime');
		expect(overview.textContent).toContain('3d');
		expect(overview.textContent).not.toContain('Storage Hygiene');
		expect(overview.textContent).not.toContain('Click a segment to inspect');
		expect(getSpy.mock.calls.some((call) => (call as unknown[])[0] === '/api/v1/libraries/hygiene')).toBe(false);
	});

	it('omits avg file sizes across section types and shows runtime in TV and Music footers when no stale bytes exist', async () => {
		const musicLib = makeLibrary('srv-plex', '3', 'Music', {
			sectionType: 'artist',
			itemCount: 80,
			childCount: 210,
			leafCount: 2_400,
			totalSizeBytes: 90 * 1024 ** 3,
			totalDurationMs: 540_000_000 // 150h -> 6d 6h
		});
		const cleanMovieLib = makeLibrary('srv-plex', '4', '4K Movies', {
			sectionType: 'movie',
			itemCount: 30,
			leafCount: 30,
			totalSizeBytes: 900 * 1024 ** 3,
			totalDurationMs: 216_000_000 // 60h -> 2d 12h
		});
		const photosLib = makeLibrary('srv-jf', '5', 'Photos', {
			sectionType: 'photo',
			itemCount: 500,
			leafCount: 500,
			totalSizeBytes: 25 * 1024 ** 3,
			totalDurationMs: 0
		});

		vi.spyOn(api, 'GET').mockImplementation(((url: string) => {
			if (url === '/api/v1/admin/plex/status') {
				return Promise.resolve({
					data: { configured: true, connected: true, credentialSource: 'OAUTH' },
					response: new Response(null, { status: 200 })
				});
			}
			if (url === '/api/v1/libraries/recent') {
				return Promise.resolve({ data: { items: [] }, response: new Response(null, { status: 200 }) });
			}
			if (url === '/api/v1/libraries/hygiene') {
				return Promise.resolve({
					data: {
						unwatchedDays: 180,
						totalStaleCount: 0,
						totalReclaimableBytes: 0,
						neverPlayedCount: 0,
						sections: []
					},
					response: new Response(null, { status: 200 })
				});
			}
			return Promise.resolve({
				data: { libraries: [musicLib, cleanMovieLib, photosLib] },
				response: new Response(null, { status: 200 })
			});
		}) as never);

		const { container } = render(LibrariesPage);
		await screen.findByRole('heading', { name: 'Music' });

		expect(container.textContent).not.toContain('Click a segment to inspect');
		expect(container.textContent).not.toMatch(/\bavg\b/);

		const musicCard = screen.getByRole('link', { name: /Music/ });
		expect(musicCard.textContent).toContain('210 albums · 2,400 tracks');
		expect(musicCard.textContent).toContain('6d 6h runtime');

		const movieCard = screen.getByRole('link', { name: /4K Movies/ });
		expect(movieCard.textContent).toContain('2d 12h runtime');
		expect(movieCard.textContent).not.toContain('stale');

		const photosCard = screen.getByRole('link', { name: /Photos/ });
		expect(photosCard.textContent).toContain('Synced section');
	});
});
