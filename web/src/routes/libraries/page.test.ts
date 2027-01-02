import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api } from '$api/client';
import type {
	LibraryHygieneSummaryResponse,
	LibrarySectionResponse,
	LibraryStorageRoiResponse,
	RecentMediaItemResponse
} from '$api/types';
import { queryKeys } from '$lib/query/queryKeys';
import { clearRouteCache, writeRouteCache } from '$lib/routeCache';
import { authStore } from '$stores/auth.svelte';
import { capabilitiesStore } from '$stores/capabilities.svelte';
import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
import { serversStore } from '$stores/servers.svelte';
import LibrariesPage from './+page.svelte';

vi.mock('$app/navigation', () => ({
	replaceState: vi.fn((url: string | URL) => {
		window.history.replaceState(null, '', url);
	})
}));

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
		capabilitiesStore.reset();
		authStore.principal = null;
		window.history.replaceState(null, '', '/libraries');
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
			if (url === '/api/v1/admin/servers') {
				return Promise.resolve({
					data: { servers: [], maxServers: 10, activeCount: 1, encryptionKeyConfigured: true },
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
			if (url === '/api/v1/libraries/storage-roi') {
				return Promise.resolve({
					data: {
						range: '90d',
						totalSizeBytes: 0,
						itemCount: 0,
						watchDurationSec: 0,
						playCount: 0,
						watchHoursPerTiB: null,
						activeSizeBytes: 0,
						archiveSizeBytes: 0,
						neverPlayedSizeBytes: 0,
						dormantSizeBytes: 0,
						activePercent: null,
						archivePercent: null,
						neverPlayedPercent: null,
						sections: [],
						qualityTiers: []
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

		const storageRoiSummary: LibraryStorageRoiResponse = {
			range: '90d',
			totalSizeBytes: 800 * 1024 ** 3,
			itemCount: 4_920,
			watchDurationSec: 54_000,
			playCount: 30,
			watchHoursPerTiB: 19.2,
			activeSizeBytes: 320 * 1024 ** 3,
			archiveSizeBytes: 160 * 1024 ** 3,
			neverPlayedSizeBytes: 320 * 1024 ** 3,
			dormantSizeBytes: 480 * 1024 ** 3,
			activePercent: 40,
			archivePercent: 20,
			neverPlayedPercent: 40,
			sections: [
				{
					serverId: 'srv-plex',
					serverName: 'Home Plex',
					serverType: 'plex',
					sectionKey: '1',
					title: 'Movies',
					sectionType: 'movie',
					itemCount: 120,
					totalSizeBytes: moviesLib.totalSizeBytes,
					watchDurationSec: 18_000,
					playCount: 10,
					watchHoursPerTiB: 8.5,
					activeSizeBytes: 180 * 1024 ** 3,
					archiveSizeBytes: 120 * 1024 ** 3,
					neverPlayedSizeBytes: 300 * 1024 ** 3,
					dormantSizeBytes: 420 * 1024 ** 3,
					activePercent: 30,
					archivePercent: 20,
					neverPlayedPercent: 50
				},
				{
					serverId: 'srv-jf',
					serverName: 'Studio Jellyfin',
					serverType: 'jellyfin',
					sectionKey: '2',
					title: 'Anime',
					sectionType: 'show',
					itemCount: 4_800,
					totalSizeBytes: showsLib.totalSizeBytes,
					watchDurationSec: 36_000,
					playCount: 20,
					watchHoursPerTiB: 51.2,
					activeSizeBytes: 140 * 1024 ** 3,
					archiveSizeBytes: 40 * 1024 ** 3,
					neverPlayedSizeBytes: 20 * 1024 ** 3,
					dormantSizeBytes: 60 * 1024 ** 3,
					activePercent: 70,
					archivePercent: 20,
					neverPlayedPercent: 10
				}
			],
			qualityTiers: [
				{
					tier: '4K',
					itemCount: 40,
					sizeBytes: 500 * 1024 ** 3,
					sizeSharePercent: 62.5,
					watchDurationSec: 10_800,
					watchSharePercent: 20,
					playCount: 5,
					watchHoursPerTiB: 6.1,
					activeSizeBytes: 100 * 1024 ** 3,
					archiveSizeBytes: 100 * 1024 ** 3,
					neverPlayedSizeBytes: 300 * 1024 ** 3,
					dormantSizeBytes: 400 * 1024 ** 3,
					activePercent: 20,
					archivePercent: 20,
					neverPlayedPercent: 60,
					directVideoPlayCount: 2,
					videoTranscodePlayCount: 3,
					downscaledPlayCount: 2,
					videoTranscodePercent: 60,
					downscaledPercent: 40
				},
				{
					tier: '1080p',
					itemCount: 4_880,
					sizeBytes: 300 * 1024 ** 3,
					sizeSharePercent: 37.5,
					watchDurationSec: 43_200,
					watchSharePercent: 80,
					playCount: 25,
					watchHoursPerTiB: 41.0,
					activeSizeBytes: 220 * 1024 ** 3,
					archiveSizeBytes: 60 * 1024 ** 3,
					neverPlayedSizeBytes: 20 * 1024 ** 3,
					dormantSizeBytes: 80 * 1024 ** 3,
					activePercent: 73.3,
					archivePercent: 20,
					neverPlayedPercent: 6.7,
					directVideoPlayCount: 25,
					videoTranscodePlayCount: 0,
					downscaledPlayCount: 0,
					videoTranscodePercent: 0,
					downscaledPercent: 0
				}
			]
		};

		const getSpy = vi.spyOn(api, 'GET').mockImplementation(((
			url: string,
			opts?: { params?: { query?: { range?: '30d' | '90d' | '365d' | 'all' } } }
		) => {
			if (url === '/api/v1/admin/servers') {
				return Promise.resolve({
					data: { servers: [], maxServers: 10, activeCount: 1, encryptionKeyConfigured: true },
					response: new Response(null, { status: 200 })
				});
			}
			if (url === '/api/v1/libraries/recent') {
				return Promise.resolve({ data: { items: recentItems }, response: new Response(null, { status: 200 }) });
			}
			if (url === '/api/v1/libraries/hygiene') {
				return Promise.resolve({ data: hygieneSummary, response: new Response(null, { status: 200 }) });
			}
			if (url === '/api/v1/libraries/storage-roi') {
				const range = opts?.params?.query?.range ?? '90d';
				return Promise.resolve({
					data: { ...storageRoiSummary, range },
					response: new Response(null, { status: 200 })
				});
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
		const sectionsRegion = screen.getByRole('region', { name: 'Library sections' });
		const animeCard = within(sectionsRegion).getByRole('link', { name: /Anime/ });
		expect(animeCard.textContent).toContain('400 seasons · 4,800 episodes');
		expect(animeCard.textContent).toContain('13,888d 21h runtime');
		expect(animeCard.textContent).not.toContain('avg');

		// Movies section with stale bytes displays runtime on the left and stale bytes on the right
		const moviesCard = within(sectionsRegion).getByRole('link', { name: /Movies/ });
		expect(moviesCard.textContent).toContain('10,416d 16h runtime');
		expect(moviesCard.textContent).toContain('42.0 GB stale');
		expect(moviesCard.textContent).not.toContain('avg');

		// Admin Storage ROI overview section shows KPIs, sortable library table linking to Hygiene tab, and video tiers
		const roiSection = screen.getByRole('region', { name: 'Storage ROI' });
		expect(roiSection.textContent).toContain('19.2 hrs/TB');
		expect(roiSection.textContent).toContain('40%');
		expect(roiSection.textContent).toContain('160 GB archive');
		expect(roiSection.textContent).toContain('320 GB never played');
		expect(roiSection.textContent).toContain('15h 0m');
		expect(roiSection.textContent).toContain('Video Quality Tiers');
		expect(roiSection.textContent).toContain('4K');
		expect(roiSection.textContent).toContain('40% downscaled');
		expect(roiSection.textContent).toContain('1080p');
		expect(roiSection.textContent).toContain('100% native video');
		const roiMoviesLink = within(roiSection).getByRole('link', { name: 'Movies' });
		expect(roiMoviesLink.getAttribute('href')).toBe('/libraries/1?serverId=srv-plex&tab=hygiene');

		// Sort Storage ROI table by ROI descending -> Anime (51.2) before Movies (8.5)
		await fireEvent.click(within(roiSection).getByRole('columnheader', { name: 'ROI' }).querySelector('button')!);
		const roiRowNames = Array.from(roiSection.querySelectorAll('tbody tr a'), (el) => el.textContent?.trim());
		expect(roiRowNames).toEqual(['Anime', 'Movies']);

		// Switch Storage ROI watch window to All -> re-queries API with range=all
		const roiWindowGroup = within(roiSection).getByRole('radiogroup', { name: 'Storage ROI watch window' });
		await fireEvent.click(within(roiWindowGroup).getByRole('radio', { name: 'All' }));
		await waitFor(() => {
			expect(getSpy).toHaveBeenCalledWith(
				'/api/v1/libraries/storage-roi',
				expect.objectContaining({
					params: expect.objectContaining({
						query: expect.objectContaining({ range: 'all' })
					})
				})
			);
		});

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
		expect(screen.queryByRole('region', { name: 'Storage ROI' })).toBeNull();
		expect(getSpy.mock.calls.some((call) => (call as unknown[])[0] === '/api/v1/libraries/hygiene')).toBe(false);
		expect(getSpy.mock.calls.some((call) => (call as unknown[])[0] === '/api/v1/libraries/storage-roi')).toBe(false);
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
			if (url === '/api/v1/admin/servers') {
				return Promise.resolve({
					data: { servers: [], maxServers: 10, activeCount: 1, encryptionKeyConfigured: true },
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
			if (url === '/api/v1/libraries/storage-roi') {
				return Promise.resolve({
					data: {
						range: '90d',
						totalSizeBytes: 0,
						itemCount: 0,
						watchDurationSec: 0,
						playCount: 0,
						watchHoursPerTiB: null,
						activeSizeBytes: 0,
						archiveSizeBytes: 0,
						neverPlayedSizeBytes: 0,
						dormantSizeBytes: 0,
						activePercent: null,
						archivePercent: null,
						neverPlayedPercent: null,
						sections: [],
						qualityTiers: []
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

	it('enables Hide 0 B libraries switch by default and filters sections, overview totals, ROI, hygiene, and recent items', async () => {
		const moviesLib = makeLibrary('srv-plex', '1', 'Movies', {
			sectionType: 'movie',
			itemCount: 120,
			leafCount: 120,
			totalSizeBytes: 600 * 1024 ** 3,
			totalDurationMs: 360_000_000
		});
		const emptyLib = makeLibrary('srv-jf', '2', 'Empty Photos', {
			sectionType: 'photo',
			itemCount: 50,
			leafCount: 50,
			totalSizeBytes: 0,
			totalDurationMs: 0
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
				addedAtMs: Date.now() - 3_600_000
			},
			{
				ratingKey: 'rk-2',
				serverId: 'srv-jf',
				serverName: 'Studio Jellyfin',
				serverType: 'jellyfin',
				sectionKey: '2',
				sectionTitle: 'Empty Photos',
				mediaType: 'photo',
				title: 'Vacation Snapshot',
				addedAtMs: Date.now() - 1_800_000
			}
		];
		const hygieneSummary: LibraryHygieneSummaryResponse = {
			unwatchedDays: 180,
			totalStaleCount: 7,
			totalReclaimableBytes: 42 * 1024 ** 3,
			neverPlayedCount: 4,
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
				},
				{
					serverId: 'srv-jf',
					serverName: 'Studio Jellyfin',
					serverType: 'jellyfin',
					sectionKey: '2',
					title: 'Empty Photos',
					sectionType: 'photo',
					staleCount: 2,
					reclaimableBytes: 0,
					neverPlayedCount: 1,
					totalSizeBytes: 0
				}
			]
		};
		const storageRoiSummary: LibraryStorageRoiResponse = {
			range: '90d',
			totalSizeBytes: moviesLib.totalSizeBytes,
			itemCount: 170,
			watchDurationSec: 21_600,
			playCount: 15,
			watchHoursPerTiB: 11,
			activeSizeBytes: 300 * 1024 ** 3,
			archiveSizeBytes: 0,
			neverPlayedSizeBytes: 300 * 1024 ** 3,
			dormantSizeBytes: 300 * 1024 ** 3,
			activePercent: 50,
			archivePercent: 0,
			neverPlayedPercent: 50,
			sections: [
				{
					serverId: 'srv-plex',
					serverName: 'Home Plex',
					serverType: 'plex',
					sectionKey: '1',
					title: 'Movies',
					sectionType: 'movie',
					itemCount: 120,
					totalSizeBytes: moviesLib.totalSizeBytes,
					watchDurationSec: 18_000,
					playCount: 10,
					watchHoursPerTiB: 9.16,
					activeSizeBytes: 300 * 1024 ** 3,
					archiveSizeBytes: 0,
					neverPlayedSizeBytes: 300 * 1024 ** 3,
					dormantSizeBytes: 300 * 1024 ** 3,
					activePercent: 50,
					archivePercent: 0,
					neverPlayedPercent: 50
				},
				{
					serverId: 'srv-jf',
					serverName: 'Studio Jellyfin',
					serverType: 'jellyfin',
					sectionKey: '2',
					title: 'Empty Photos',
					sectionType: 'photo',
					itemCount: 50,
					totalSizeBytes: 0,
					watchDurationSec: 3_600,
					playCount: 5,
					watchHoursPerTiB: null,
					activeSizeBytes: 0,
					archiveSizeBytes: 0,
					neverPlayedSizeBytes: 0,
					dormantSizeBytes: 0,
					activePercent: null,
					archivePercent: null,
					neverPlayedPercent: null
				}
			],
			qualityTiers: []
		};

		vi.spyOn(api, 'GET').mockImplementation(((url: string) => {
			if (url === '/api/v1/admin/servers') {
				return Promise.resolve({
					data: { servers: [], maxServers: 10, activeCount: 2, encryptionKeyConfigured: true },
					response: new Response(null, { status: 200 })
				});
			}
			if (url === '/api/v1/libraries/recent') {
				return Promise.resolve({ data: { items: recentItems }, response: new Response(null, { status: 200 }) });
			}
			if (url === '/api/v1/libraries/hygiene') {
				return Promise.resolve({ data: hygieneSummary, response: new Response(null, { status: 200 }) });
			}
			if (url === '/api/v1/libraries/storage-roi') {
				return Promise.resolve({ data: storageRoiSummary, response: new Response(null, { status: 200 }) });
			}
			return Promise.resolve({
				data: { libraries: [moviesLib, emptyLib] },
				response: new Response(null, { status: 200 })
			});
		}) as never);

		render(LibrariesPage);
		await screen.findByRole('heading', { name: 'Movies' });

		// Switch is enabled by default and hides 0 B libraries across every section on /libraries
		const hideZeroSwitch = screen.getByRole('switch', { name: 'Hide 0 B libraries' });
		expect(hideZeroSwitch.getAttribute('aria-checked')).toBe('true');
		expect(screen.queryByRole('heading', { name: 'Empty Photos' })).toBeNull();
		expect(screen.getByRole('heading', { name: 'Movies' })).toBeTruthy();

		const overview = screen.getByRole('region', { name: 'Library overview' });
		expect(overview.textContent).toContain('Across 1 section');
		expect(overview.textContent).not.toContain('50 photos');
		expect(overview.textContent).toContain('5 stale items');

		const roiSection = screen.getByRole('region', { name: 'Storage ROI' });
		expect(roiSection.textContent).not.toContain('Empty Photos');
		expect(roiSection.textContent).toContain('10 plays');

		const recentSection = screen.getByRole('region', { name: 'Recently added across libraries' });
		expect(recentSection.textContent).toContain('Spirited Away');
		expect(recentSection.textContent).not.toContain('Vacation Snapshot');

		// Turning the switch OFF restores 0 B libraries everywhere
		await fireEvent.click(hideZeroSwitch);
		expect(hideZeroSwitch.getAttribute('aria-checked')).toBe('false');
		expect(screen.getByRole('heading', { name: 'Empty Photos' })).toBeTruthy();
		expect(screen.getByRole('region', { name: 'Library overview' }).textContent).toContain('50 photos');
		expect(screen.getByRole('region', { name: 'Library overview' }).textContent).toContain('7 stale items');
		expect(screen.getByRole('region', { name: 'Storage ROI' }).textContent).toContain('Empty Photos');
		expect(screen.getByRole('region', { name: 'Storage ROI' }).textContent).toContain('15 plays');
		expect(screen.getByRole('region', { name: 'Recently added across libraries' }).textContent).toContain(
			'Vacation Snapshot'
		);

		// Turning the switch back ON hides 0 B libraries again
		await fireEvent.click(hideZeroSwitch);
		expect(hideZeroSwitch.getAttribute('aria-checked')).toBe('true');
		expect(screen.queryByRole('heading', { name: 'Empty Photos' })).toBeNull();
		expect(screen.getByRole('region', { name: 'Recently added across libraries' }).textContent).not.toContain(
			'Vacation Snapshot'
		);
	});

	it('shows a clear recovery empty state when all libraries have size 0 and Hide 0 B libraries is enabled', async () => {
		const emptyMovies = makeLibrary('srv-plex', '1', 'Empty Movies', {
			itemCount: 0,
			leafCount: 0,
			totalSizeBytes: 0,
			totalDurationMs: 0
		});

		vi.spyOn(api, 'GET').mockImplementation(((url: string) => {
			if (url === '/api/v1/admin/servers') {
				return Promise.resolve({
					data: { servers: [], maxServers: 10, activeCount: 1, encryptionKeyConfigured: true },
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
			if (url === '/api/v1/libraries/storage-roi') {
				return Promise.resolve({
					data: {
						range: '90d',
						totalSizeBytes: 0,
						itemCount: 0,
						watchDurationSec: 0,
						playCount: 0,
						watchHoursPerTiB: null,
						activeSizeBytes: 0,
						archiveSizeBytes: 0,
						neverPlayedSizeBytes: 0,
						dormantSizeBytes: 0,
						activePercent: null,
						archivePercent: null,
						neverPlayedPercent: null,
						sections: [],
						qualityTiers: []
					},
					response: new Response(null, { status: 200 })
				});
			}
			return Promise.resolve({
				data: { libraries: [emptyMovies] },
				response: new Response(null, { status: 200 })
			});
		}) as never);

		render(LibrariesPage);
		await screen.findByText('All libraries have 0 B size');

		const hideZeroSwitch = screen.getByRole('switch', { name: 'Hide 0 B libraries' });
		expect(hideZeroSwitch.getAttribute('aria-checked')).toBe('true');
		expect(screen.queryByRole('heading', { name: 'Empty Movies' })).toBeNull();

		await fireEvent.click(screen.getByRole('button', { name: 'Show 0 B libraries' }));
		expect(hideZeroSwitch.getAttribute('aria-checked')).toBe('false');
		expect(screen.getByRole('heading', { name: 'Empty Movies' })).toBeTruthy();

		await fireEvent.click(hideZeroSwitch);
		expect(hideZeroSwitch.getAttribute('aria-checked')).toBe('true');
		expect(screen.getByText('All libraries have 0 B size')).toBeTruthy();
		expect(screen.queryByRole('heading', { name: 'Empty Movies' })).toBeNull();
	});

	it('excludes non-library servers from ServerFilterBar and disables Sync Libraries when no connected server supports libraries', async () => {
		serversStore.servers = [
			{
				id: 'srv-ltv',
				name: 'Dispatcharr TV',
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
		];
		serversStore.loaded = true;

		vi.spyOn(api, 'GET').mockImplementation(((url: string) => {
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
			if (url === '/api/v1/libraries/storage-roi') {
				return Promise.resolve({
					data: {
						range: '90d',
						totalSizeBytes: 0,
						itemCount: 0,
						watchDurationSec: 0,
						playCount: 0,
						watchHoursPerTiB: null,
						activeSizeBytes: 0,
						archiveSizeBytes: 0,
						neverPlayedSizeBytes: 0,
						dormantSizeBytes: 0,
						activePercent: null,
						archivePercent: null,
						neverPlayedPercent: null,
						sections: [],
						qualityTiers: []
					},
					response: new Response(null, { status: 200 })
				});
			}
			return Promise.resolve({ data: { libraries: [] }, response: new Response(null, { status: 200 }) });
		}) as never);

		render(LibrariesPage);
		await screen.findByText('Libraries not supported by connected servers');
		const syncBtn = screen.getByRole('button', { name: 'Sync Libraries' }) as HTMLButtonElement;
		expect(syncBtn.disabled).toBe(true);
		expect(screen.queryByRole('group', { name: 'Filter by media server' })).toBeNull();
	});

	it('shows Manage Libraries link to /admin#servers for admins and hides it for non-admin viewers', async () => {
		vi.spyOn(api, 'GET').mockImplementation(((url: string) => {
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
			if (url === '/api/v1/libraries/storage-roi') {
				return Promise.resolve({
					data: {
						range: '90d',
						totalSizeBytes: 0,
						itemCount: 0,
						watchDurationSec: 0,
						playCount: 0,
						watchHoursPerTiB: null,
						activeSizeBytes: 0,
						archiveSizeBytes: 0,
						neverPlayedSizeBytes: 0,
						dormantSizeBytes: 0,
						activePercent: null,
						archivePercent: null,
						neverPlayedPercent: null,
						sections: [],
						qualityTiers: []
					},
					response: new Response(null, { status: 200 })
				});
			}
			return Promise.resolve({
				data: { libraries: [makeLibrary('srv-plex', '1', 'Movies')] },
				response: new Response(null, { status: 200 })
			});
		}) as never);

		render(LibrariesPage);
		const manageLink = (await screen.findByRole('link', { name: 'Manage Libraries' })) as HTMLAnchorElement;
		expect(manageLink.getAttribute('href')).toBe('/admin#servers');

		cleanup();
		clearRouteCache();
		authStore.principal = {
			...authStore.principal!,
			role: 'USER',
			linkedMediaUserIds: ['u-1']
		};
		render(LibrariesPage);
		await waitFor(() => expect(screen.getAllByText('Movies').length).toBeGreaterThanOrEqual(1));
		expect(screen.queryByRole('link', { name: 'Manage Libraries' })).toBeNull();
	});

	it('renders unified bundles, hoisted Unified | By server toggle, provenance subtitle, and bundle ROI rows', async () => {
		const plexMovies = makeLibrary('srv-plex', '1', 'Plex Movies', {
			totalSizeBytes: 500 * 1024 ** 3,
			itemCount: 100
		});
		const jfMovies = makeLibrary('srv-jf', '1', 'JF Movies', {
			totalSizeBytes: 500 * 1024 ** 3,
			itemCount: 100
		});
		const standaloneAnime = makeLibrary('srv-jf', '2', 'Anime', {
			sectionType: 'show',
			totalSizeBytes: 200 * 1024 ** 3,
			itemCount: 50,
			childCount: 80,
			leafCount: 900
		});
		const bundleSummary = {
			id: 'b-movies',
			name: 'Shared Movies',
			sectionType: 'movie',
			members: [
				{
					serverId: 'srv-plex',
					serverName: 'Home Plex',
					serverType: 'plex',
					sectionKey: '1',
					title: 'Plex Movies'
				},
				{
					serverId: 'srv-jf',
					serverName: 'Studio Jellyfin',
					serverType: 'jellyfin',
					sectionKey: '1',
					title: 'JF Movies'
				}
			],
			itemCount: 100,
			childCount: 0,
			leafCount: 100,
			totalSizeBytes: 500 * 1024 ** 3,
			totalDurationMs: 400_000_000,
			unmatchedItemCount: 0,
			unsyncedMemberCount: 0
		};

		const getSpy = vi.spyOn(api, 'GET').mockImplementation(((
			url: string,
			opts?: { params?: { query?: { bundled?: boolean } } }
		) => {
			const unbundled = opts?.params?.query?.bundled === false;
			if (url === '/api/v1/admin/library-bundles/suggestions') {
				return Promise.resolve({ data: { suggestions: [] }, response: new Response(null, { status: 200 }) });
			}
			if (url === '/api/v1/libraries/recent') {
				return Promise.resolve({
					data: {
						items: [
							{
								serverId: 'srv-plex',
								sectionKey: '1',
								ratingKey: 'm-1',
								title: 'Dune',
								mediaType: 'movie',
								addedAtMs: Date.now() - 3600_000,
								year: 2021,
								videoResolution: '4k'
							}
						]
					},
					response: new Response(null, { status: 200 })
				});
			}
			if (url === '/api/v1/libraries/hygiene') {
				return Promise.resolve({
					data: {
						unwatchedDays: 180,
						totalStaleCount: 2,
						totalReclaimableBytes: 10 * 1024 ** 3,
						neverPlayedCount: 2,
						sections: [],
						bundles: unbundled
							? []
							: [
									{
										bundleId: 'b-movies',
										name: 'Shared Movies',
										sectionType: 'movie',
										members: bundleSummary.members,
										staleCount: 2,
										reclaimableBytes: 10 * 1024 ** 3,
										neverPlayedCount: 2,
										totalSizeBytes: 500 * 1024 ** 3
									}
								]
					},
					response: new Response(null, { status: 200 })
				});
			}
			if (url === '/api/v1/libraries/storage-roi') {
				return Promise.resolve({
					data: {
						range: '90d',
						totalSizeBytes: unbundled ? 1_200 * 1024 ** 3 : 700 * 1024 ** 3,
						itemCount: unbundled ? 250 : 150,
						watchDurationSec: 36_000,
						playCount: 12,
						watchHoursPerTiB: 14.5,
						activeSizeBytes: 350 * 1024 ** 3,
						archiveSizeBytes: 0,
						neverPlayedSizeBytes: 350 * 1024 ** 3,
						dormantSizeBytes: 350 * 1024 ** 3,
						activePercent: 50,
						archivePercent: 0,
						neverPlayedPercent: 50,
						sections: unbundled
							? []
							: [
									{
										serverId: 'srv-jf',
										serverName: 'Studio Jellyfin',
										serverType: 'jellyfin',
										sectionKey: '2',
										title: 'Anime',
										sectionType: 'show',
										itemCount: 50,
										totalSizeBytes: 200 * 1024 ** 3,
										watchDurationSec: 7_200,
										playCount: 4,
										watchHoursPerTiB: 10.2,
										activeSizeBytes: 100 * 1024 ** 3,
										archiveSizeBytes: 0,
										neverPlayedSizeBytes: 100 * 1024 ** 3,
										dormantSizeBytes: 100 * 1024 ** 3,
										activePercent: 50,
										archivePercent: 0,
										neverPlayedPercent: 50
									}
								],
						bundles: unbundled
							? []
							: [
									{
										bundleId: 'b-movies',
										name: 'Shared Movies',
										sectionType: 'movie',
										members: bundleSummary.members,
										itemCount: 100,
										totalSizeBytes: 500 * 1024 ** 3,
										watchDurationSec: 28_800,
										playCount: 8,
										watchHoursPerTiB: 16.4,
										activeSizeBytes: 250 * 1024 ** 3,
										archiveSizeBytes: 0,
										neverPlayedSizeBytes: 250 * 1024 ** 3,
										dormantSizeBytes: 250 * 1024 ** 3,
										activePercent: 50,
										archivePercent: 0,
										neverPlayedPercent: 50
									}
								],
						qualityTiers: []
					},
					response: new Response(null, { status: 200 })
				});
			}
			return Promise.resolve({
				data: {
					libraries: [plexMovies, jfMovies, standaloneAnime],
					bundles: [bundleSummary]
				},
				response: new Response(null, { status: 200 })
			});
		}) as never);

		render(LibrariesPage);
		const bundleCard = await screen.findByTestId('library-bundle-card');
		expect(bundleCard.getAttribute('href')).toBe('/libraries/bundles/b-movies');
		expect(bundleCard.textContent).toContain('Shared Movies');

		// Hero shows deduplicated totals (500 + 200 = 700 GB) and provenance subtitle
		const overview = screen.getByRole('region', { name: 'Library overview' });
		expect(overview.textContent).toContain('700 GB');
		expect(overview.textContent).toContain('Deduplicated across 1 bundle');

		// Recently Added reflects bundles + standalone libraries instead of saying "Across 0 libraries"
		const recentRegion = screen.getByRole('region', { name: 'Recently added across libraries' });
		expect(recentRegion.textContent).toContain('Across 1 bundle & 1 library');

		// Storage ROI table links bundle row to /libraries/bundles/b-movies?tab=hygiene
		const roiSection = screen.getByRole('region', { name: 'Storage ROI' });
		const bundleRoiLink = within(roiSection).getByRole('link', { name: 'Shared Movies' });
		expect(bundleRoiLink.getAttribute('href')).toBe('/libraries/bundles/b-movies?tab=hygiene');

		// Switch hoisted top-bar SegmentedControl to By server -> passes bundled=false and updates provenance
		const modeGroup = screen.getByRole('radiogroup', { name: 'Library totals view mode' });
		await fireEvent.click(within(modeGroup).getByRole('radio', { name: 'By server' }));
		await waitFor(() => {
			expect(screen.getByRole('region', { name: 'Library overview' }).textContent).toContain(
				'Raw per-server totals'
			);
			expect(getSpy).toHaveBeenCalledWith(
				'/api/v1/libraries/storage-roi',
				expect.objectContaining({
					params: expect.objectContaining({
						query: expect.objectContaining({ bundled: false })
					})
				})
			);
		});
		expect(screen.queryByTestId('library-bundle-card')).toBeNull();
		expect(screen.getByRole('heading', { name: 'Plex Movies' })).toBeTruthy();
		expect(screen.getByRole('heading', { name: 'JF Movies' })).toBeTruthy();
	});

	it('shows a dismissible overlap suggestion prompt for admins when no bundles exist yet', async () => {
		const plexMovies = makeLibrary('srv-plex', '1', 'Plex Movies');
		const jfMovies = makeLibrary('srv-jf', '1', 'JF Movies');

		vi.spyOn(api, 'GET').mockImplementation(((url: string) => {
			if (url === '/api/v1/admin/library-bundles/suggestions') {
				return Promise.resolve({
					data: {
						suggestions: [
							{
								suggestedName: 'Movies',
								sectionType: 'movie',
								overlapPercent: 95,
								sharedItemCount: 95,
								members: [
									{
										serverId: 'srv-plex',
										serverName: 'Home Plex',
										serverType: 'plex',
										sectionKey: '1',
										sectionTitle: 'Plex Movies'
									},
									{
										serverId: 'srv-jf',
										serverName: 'Studio Jellyfin',
										serverType: 'jellyfin',
										sectionKey: '1',
										sectionTitle: 'JF Movies'
									}
								]
							}
						]
					},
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
			if (url === '/api/v1/libraries/storage-roi') {
				return Promise.resolve({
					data: {
						range: '90d',
						totalSizeBytes: 200_000_000_000,
						itemCount: 84,
						watchDurationSec: 0,
						playCount: 0,
						watchHoursPerTiB: 0,
						activeSizeBytes: 0,
						archiveSizeBytes: 0,
						neverPlayedSizeBytes: 200_000_000_000,
						dormantSizeBytes: 200_000_000_000,
						activePercent: 0,
						archivePercent: 0,
						neverPlayedPercent: 100,
						sections: [],
						qualityTiers: []
					},
					response: new Response(null, { status: 200 })
				});
			}
			return Promise.resolve({
				data: { libraries: [plexMovies, jfMovies], bundles: [] },
				response: new Response(null, { status: 200 })
			});
		}) as never);

		render(LibrariesPage);
		const prompt = await screen.findByTestId('bundle-overlap-prompt');
		expect(prompt.textContent).toContain('Detected 1 overlapping library group');
		const reviewLink = within(prompt).getByRole('link', { name: 'Review in Admin' });
		expect(reviewLink.getAttribute('href')).toBe('/admin?manage=bundles#servers');

		await fireEvent.click(screen.getByRole('button', { name: 'Dismiss overlap suggestion' }));
		expect(screen.queryByTestId('bundle-overlap-prompt')).toBeNull();
	});

	it('hides Seerr tabs when capability is disabled, shows Request Funnel & Zombie Requests for admins, and drills unwatched requesters into Zombie Requests', async () => {
		const plexMovies = makeLibrary('srv-plex', '1', 'Plex Movies');
		const getSpy = vi.spyOn(api, 'GET').mockImplementation(((
			url: string,
			opts?: { params?: { query?: Record<string, unknown> } }
		) => {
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
			if (url === '/api/v1/libraries/storage-roi') {
				return Promise.resolve({
					data: {
						range: '90d',
						totalSizeBytes: 100_000_000_000,
						itemCount: 42,
						watchDurationSec: 0,
						playCount: 0,
						watchHoursPerTiB: 0,
						activeSizeBytes: 0,
						archiveSizeBytes: 0,
						neverPlayedSizeBytes: 100_000_000_000,
						dormantSizeBytes: 100_000_000_000,
						activePercent: 0,
						archivePercent: 0,
						neverPlayedPercent: 100,
						sections: [],
						qualityTiers: []
					},
					response: new Response(null, { status: 200 })
				});
			}
			if (url === '/api/v1/stats/request-funnel') {
				return Promise.resolve({
					data: {
						seerrConfigured: true,
						seerrEnabled: true,
						cachedRequestCount: 5,
						range: '90d',
						mediaType: null,
						stages: {
							requestedCount: 5,
							availableCount: 4,
							startedByAnyoneCount: 3,
							completedByAnyoneCount: 2,
							startedByRequesterCount: 3,
							completedByRequesterCount: 2,
							availableRatePercent: 80,
							watchedByAnyoneRatePercent: 75,
							completedByAnyoneRatePercent: 50,
							watchedByRequesterRatePercent: 75,
							completedByRequesterRatePercent: 50
						},
						totalRequestedBytes: 120 * 1024 ** 3,
						medianTimeToFirstPlaySec: 86_400,
						p90TimeToFirstPlaySec: 5 * 86_400,
						requesterMedianTimeToFirstPlaySec: 86_400,
						requesterP90TimeToFirstPlaySec: 5 * 86_400,
						timeToFirstPlayBuckets: [
							{ key: 'under_24h', label: '< 24h', count: 1, sharePercent: 25 },
							{ key: '1_to_7d', label: '1–7d', count: 2, sharePercent: 50 },
							{ key: '8_to_30d', label: '8–30d', count: 0, sharePercent: 0 },
							{ key: 'over_30d', label: '30d+', count: 0, sharePercent: 0 },
							{ key: 'never_watched', label: 'Never watched', count: 1, sharePercent: 25 }
						],
						requesterTimeToFirstPlayBuckets: [
							{ key: 'under_24h', label: '< 24h', count: 1, sharePercent: 25 },
							{ key: '1_to_7d', label: '1–7d', count: 2, sharePercent: 50 },
							{ key: '8_to_30d', label: '8–30d', count: 0, sharePercent: 0 },
							{ key: 'over_30d', label: '30d+', count: 0, sharePercent: 0 },
							{ key: 'never_watched', label: 'Never watched', count: 1, sharePercent: 25 }
						]
					},
					response: new Response(null, { status: 200 })
				});
			}
			if (url === '/api/v1/stats/request-funnel/requesters') {
				return Promise.resolve({
					data: {
						seerrConfigured: true,
						seerrEnabled: true,
						cachedRequestCount: 5,
						range: '90d',
						mediaType: null,
						sort: 'requests_desc',
						totalRequesters: 1,
						requesters: [
							{
								requesterKey: 'account:acc-alice',
								displayName: 'Alice',
								miruUserId: 'u-alice',
								miruAccountId: 'acc-alice',
								requesterMatched: true,
								totalRequests: 5,
								availableCount: 4,
								watchedByRequesterCount: 3,
								completedByRequesterCount: 2,
								watchedByRequesterPercent: 75,
								watchedByAnyoneCount: 3,
								completedByAnyoneCount: 2,
								watchedByAnyonePercent: 75,
								unwatchedCount: 1,
								medianTimeToFirstPlaySec: 86_400,
								requesterMedianTimeToFirstPlaySec: 86_400,
								totalRequestedBytes: 120 * 1024 ** 3
							}
						]
					},
					response: new Response(null, { status: 200 })
				});
			}
			if (url === '/api/v1/admin/requests/summary') {
				return Promise.resolve({
					data: {
						hasSources: true,
						configuredSourceCount: 1,
						enabledSourceCount: 1,
						needsApproval: 0,
						inProgress: 0,
						failed: 0,
						done: 5,
						total: 5
					},
					response: new Response(null, { status: 200 })
				});
			}
			if (url === '/api/v1/libraries/zombie-requests') {
				return Promise.resolve({
					data: {
						seerrConfigured: true,
						seerrEnabled: true,
						cachedRequestCount: 5,
						unwatchedDays: 60,
						scope: 'anyone',
						sort: 'size_desc',
						totalZombieCount: 0,
						totalReclaimableBytes: 0,
						requesterBreakdown: [
							{
								requesterKey: 'account:acc-alice',
								displayName: 'Alice',
								miruUserId: 'u-alice',
								miruAccountId: 'acc-alice',
								zombieCount: 1,
								reclaimableBytes: 30 * 1024 ** 3
							}
						],
						items: [],
						selectedRequesterId: opts?.params?.query?.requesterId ?? null
					},
					response: new Response(null, { status: 200 })
				});
			}
			return Promise.resolve({
				data: { libraries: [plexMovies], bundles: [] },
				response: new Response(null, { status: 200 })
			});
		}) as never);

		// Default: seerrIntegration=false -> both Seerr tabs are hidden and endpoints are never called
		render(LibrariesPage);
		await screen.findByRole('heading', { name: 'Plex Movies' });
		expect(screen.queryByRole('tab', { name: 'Request Funnel' })).toBeNull();
		expect(screen.queryByRole('tab', { name: 'Zombie Requests' })).toBeNull();
		expect(
			getSpy.mock.calls.some((call) => {
				const url = (call as unknown[])[0];
				return (
					url === '/api/v1/libraries/zombie-requests' ||
					url === '/api/v1/stats/request-funnel' ||
					url === '/api/v1/stats/request-funnel/requesters'
				);
			})
		).toBe(false);

		// Enable Seerr capability -> admin sees both Request Funnel and Zombie Requests tabs
		capabilitiesStore.features = {
			seerrIntegration: true,
			tautulliCompatApi: false,
			music: false,
			liveTv: false,
			notifications: true,
			mediaRequests: true,
			reportedIssues: true,
			mediaRequestTriage: true
		};
		capabilitiesStore.loaded = true;

		const funnelTab = await screen.findByRole('tab', { name: 'Request Funnel' });
		expect(screen.getByRole('tab', { name: 'Zombie Requests' })).toBeTruthy();

		// Switch to Request Funnel and drill down on an unwatched requester count -> opens Zombie Requests filtered to that requester
		await fireEvent.click(funnelTab);
		expect(await screen.findByRole('region', { name: 'Request funnel summary' })).toBeTruthy();
		expect(window.location.search).toContain('tab=request-funnel');

		const table = screen.getByRole('table');
		await fireEvent.click(
			within(table).getAllByRole('button', {
				name: /Inspect Alice's 1 unwatched request in Zombie Requests/i
			})[0]
		);

		await waitFor(() => {
			expect(getSpy).toHaveBeenCalledWith(
				'/api/v1/libraries/zombie-requests',
				expect.objectContaining({
					params: expect.objectContaining({
						query: expect.objectContaining({ requesterId: 'account:acc-alice' })
					})
				})
			);
			expect(window.location.search).toContain('tab=zombie-requests');
			expect(window.location.search).toContain('requester=account%3Aacc-alice');
		});

		// Non-admin user never sees either Seerr tab even when capability is enabled
		authStore.principal = {
			...authStore.principal!,
			role: 'USER',
			linkedMediaUserIds: ['u-1']
		};
		await waitFor(() => {
			expect(screen.queryByRole('tab', { name: 'Request Funnel' })).toBeNull();
			expect(screen.queryByRole('tab', { name: 'Zombie Requests' })).toBeNull();
		});
	});

	it('shows Request Funnel & Zombie Requests tabs for admins when Silo supportsMediaRequests even if Seerr feature flag is off', async () => {
		capabilitiesStore.features = {
			seerrIntegration: false,
			tautulliCompatApi: false,
			music: false,
			liveTv: false,
			notifications: true,
			mediaRequests: true,
			reportedIssues: true,
			mediaRequestTriage: true
		};
		capabilitiesStore.loaded = true;
		serversStore.servers = [
			{
				id: 'srv-silo',
				slug: 'home-silo',
				name: 'Home Silo',
				serverType: 'silo',
				configured: true,
				reachable: true,
				websocketEnabled: false,
				websocketState: 'DISCONNECTED',
				capabilities: {
					supportsLibraries: false,
					supportsLibraryAccess: false,
					supportsUserRoster: true,
					supportsTermination: false,
					supportsRealtime: false,
					supportsDeepLinks: true,
					supportsMediaChildren: false,
					supportsMediaDetails: false,
					supportsPlaybackProgress: false,
					supportsUserIdentity: true,
					supportsMediaRequests: true,
					supportsReportedIssues: false,
					supportedMediaTypes: ['movie', 'show'],
					historyExportMode: 'NONE'
				}
			}
		];
		serversStore.loaded = true;

		vi.spyOn(api, 'GET').mockImplementation(((url: string) => {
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
			if (url === '/api/v1/libraries/storage-roi') {
				return Promise.resolve({
					data: {
						range: '90d',
						totalSizeBytes: 0,
						itemCount: 0,
						watchDurationSec: 0,
						playCount: 0,
						watchHoursPerTiB: null,
						activeSizeBytes: 0,
						archiveSizeBytes: 0,
						neverPlayedSizeBytes: 0,
						dormantSizeBytes: 0,
						activePercent: null,
						archivePercent: null,
						neverPlayedPercent: null,
						sections: [],
						qualityTiers: []
					},
					response: new Response(null, { status: 200 })
				});
			}
			return Promise.resolve({ data: { libraries: [] }, response: new Response(null, { status: 200 }) });
		}) as never);

		render(LibrariesPage);
		expect(await screen.findByRole('tab', { name: 'Request Funnel' })).toBeTruthy();
		expect(screen.getByRole('tab', { name: 'Zombie Requests' })).toBeTruthy();
	});

	it('does not dim the page or Storage ROI card during cached SWR revalidation, and dims after 150ms on slow server or range switches', async () => {
		vi.useFakeTimers();
		try {
			const plexLib = makeLibrary('srv-plex', '1', 'Plex Movies');
			const jfLib = makeLibrary('srv-jf', '2', 'Jellyfin Anime');
			const initialRoi: LibraryStorageRoiResponse = {
				range: '90d',
				totalSizeBytes: 100_000_000_000,
				itemCount: 42,
				watchDurationSec: 3600,
				playCount: 3,
				watchHoursPerTiB: 10.9,
				activeSizeBytes: 60_000_000_000,
				archiveSizeBytes: 0,
				neverPlayedSizeBytes: 40_000_000_000,
				dormantSizeBytes: 40_000_000_000,
				activePercent: 60,
				archivePercent: 0,
				neverPlayedPercent: 40,
				sections: [],
				qualityTiers: []
			};

			// Pre-populate routeCache to simulate a cached SWR mount on /libraries
			writeRouteCache(queryKeys.libraries(null), { libraries: [plexLib, jfLib] });
			writeRouteCache(queryKeys.librariesRecent(null, true), []);
			writeRouteCache(queryKeys.librariesHygiene(null, true), {
				unwatchedDays: 180,
				totalStaleCount: 0,
				totalReclaimableBytes: 0,
				neverPlayedCount: 0,
				sections: []
			});
			writeRouteCache(queryKeys.librariesStorageRoi('90d', null, true), initialRoi);

			let resolveInitialLibs!: (value: unknown) => void;
			let resolveInitialRoi!: (value: unknown) => void;
			let resolveRangeRoi!: (value: unknown) => void;
			let resolveServerLibs!: (value: unknown) => void;
			let resolveServerRoi!: (value: unknown) => void;

			vi.spyOn(api, 'GET').mockImplementation(((
				url: string,
				opts?: { params?: { query?: { serverId?: string; range?: string } } }
			) => {
				if (url === '/api/v1/libraries') {
					const sid = opts?.params?.query?.serverId;
					return new Promise((resolve) => {
						if (sid === 'srv-plex') resolveServerLibs = resolve;
						else resolveInitialLibs = resolve;
					});
				}
				if (url === '/api/v1/libraries/storage-roi') {
					const sid = opts?.params?.query?.serverId;
					const range = opts?.params?.query?.range;
					return new Promise((resolve) => {
						if (sid === 'srv-plex') resolveServerRoi = resolve;
						else if (range === '30d') resolveRangeRoi = resolve;
						else resolveInitialRoi = resolve;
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
				return Promise.resolve({ data: { suggestions: [] }, response: new Response(null, { status: 200 }) });
			}) as never);

			render(LibrariesPage);
			await vi.advanceTimersByTimeAsync(0);

			const roiSection = screen.getByRole('region', { name: 'Storage ROI' });
			const roiContent = roiSection.querySelector<HTMLElement>(':scope > div.flex.flex-col.transition-opacity')!;
			const pageContent = roiSection.parentElement!;

			// During silent same-key SWR revalidation (0ms and past 150ms), neither page nor Storage ROI card dims
			expect(pageContent.className).not.toContain('opacity-65');
			expect(roiContent.className).not.toContain('opacity-65');
			await vi.advanceTimersByTimeAsync(500);
			expect(pageContent.className).not.toContain('opacity-65');
			expect(roiContent.className).not.toContain('opacity-65');

			resolveInitialLibs({ data: { libraries: [plexLib, jfLib] }, response: new Response(null, { status: 200 }) });
			resolveInitialRoi({ data: initialRoi, response: new Response(null, { status: 200 }) });
			await vi.advanceTimersByTimeAsync(0);

			// Switching roiRange to an uncached window keeps previous data crisp until 150ms, then dims Storage ROI card only
			const rangeGroup = screen.getByRole('radiogroup', { name: 'Storage ROI watch window' });
			await fireEvent.click(within(rangeGroup).getByRole('radio', { name: '30d' }));
			await vi.advanceTimersByTimeAsync(149);
			expect(roiContent.className).not.toContain('opacity-65');
			expect(pageContent.className).not.toContain('opacity-65');

			await vi.advanceTimersByTimeAsync(1);
			expect(roiContent.className).toContain('opacity-65');
			expect(pageContent.className).not.toContain('opacity-65');

			resolveRangeRoi({ data: { ...initialRoi, range: '30d' }, response: new Response(null, { status: 200 }) });
			await vi.advanceTimersByTimeAsync(0);
			expect(roiContent.className).not.toContain('opacity-65');

			// Switching selectedServerId to an uncached server stays crisp until 150ms, then dims only page (no double-dimming on Storage ROI card)
			await fireEvent.click(screen.getByRole('button', { name: 'All Servers' }));
			await fireEvent.click(screen.getByRole('button', { name: /Home Plex/ }));
			await vi.advanceTimersByTimeAsync(149);
			expect(pageContent.className).not.toContain('opacity-65');
			expect(roiContent.className).not.toContain('opacity-65');

			await vi.advanceTimersByTimeAsync(1);
			expect(pageContent.className).toContain('opacity-65');
			expect(roiContent.className).not.toContain('opacity-65');

			// When libraries finishes before Storage ROI, Storage ROI card picks up opacity-65 cleanly
			resolveServerLibs({ data: { libraries: [plexLib] }, response: new Response(null, { status: 200 }) });
			await vi.advanceTimersByTimeAsync(0);
			expect(pageContent.className).not.toContain('opacity-65');
			expect(roiContent.className).toContain('opacity-65');

			resolveServerRoi({ data: { ...initialRoi, range: '30d' }, response: new Response(null, { status: 200 }) });
			await vi.advanceTimersByTimeAsync(0);
			expect(pageContent.className).not.toContain('opacity-65');
			expect(roiContent.className).not.toContain('opacity-65');
		} finally {
			vi.useRealTimers();
		}
	});

	it('skips overview recent, hygiene, storage-roi, and bundle suggestion queries when landing directly on ?tab=request-funnel', async () => {
		window.history.replaceState({}, '', '/libraries?tab=request-funnel');
		capabilitiesStore.features = {
			...capabilitiesStore.features,
			seerrIntegration: true,
			mediaRequests: true
		};
		capabilitiesStore.loaded = true;

		const requestedUrls: string[] = [];
		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			requestedUrls.push(url);
			if (url === '/api/v1/stats/request-funnel') {
				return {
					data: {
						seerrConfigured: true,
						seerrEnabled: true,
						cachedRequestCount: 0,
						range: '90d',
						mediaType: null,
						stages: {
							requestedCount: 0,
							availableCount: 0,
							startedByAnyoneCount: 0,
							completedByAnyoneCount: 0,
							startedByRequesterCount: 0,
							completedByRequesterCount: 0,
							availableRatePercent: 0,
							watchedByAnyoneRatePercent: 0,
							completedByAnyoneRatePercent: 0,
							watchedByRequesterRatePercent: 0,
							completedByRequesterRatePercent: 0
						},
						medianHoursToAvailable: null,
						medianHoursToFirstWatch: null,
						medianHoursToRequesterWatch: null,
						monthlySeries: []
					},
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/stats/request-funnel/requesters') {
				return {
					data: { totalCount: 0, limit: 25, offset: 0, items: [] },
					response: new Response(null, { status: 200 })
				};
			}
			return {
				data: { libraries: [], bundles: [] },
				response: new Response(null, { status: 200 })
			};
		}) as never);

		render(LibrariesPage);
		await waitFor(() => {
			expect(requestedUrls).toContain('/api/v1/stats/request-funnel');
		});

		expect(requestedUrls).not.toContain('/api/v1/libraries/recent');
		expect(requestedUrls).not.toContain('/api/v1/libraries/hygiene');
		expect(requestedUrls).not.toContain('/api/v1/libraries/storage-roi');
		expect(requestedUrls).not.toContain('/api/v1/admin/library-bundles/suggestions');
	});

	it('holds overview queries on cold load of ?tab=request-funnel until capabilities resolve', async () => {
		window.history.replaceState({}, '', '/libraries?tab=request-funnel');
		capabilitiesStore.reset();
		serversStore.servers = [];
		serversStore.loaded = false;

		const requestedUrls: string[] = [];
		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			requestedUrls.push(url);
			if (url === '/api/v1/stats/request-funnel') {
				return {
					data: {
						seerrConfigured: true,
						seerrEnabled: true,
						cachedRequestCount: 0,
						range: '90d',
						mediaType: null,
						stages: {
							requestedCount: 0,
							availableCount: 0,
							startedByAnyoneCount: 0,
							completedByAnyoneCount: 0,
							startedByRequesterCount: 0,
							completedByRequesterCount: 0,
							availableRatePercent: 0,
							watchedByAnyoneRatePercent: 0,
							completedByAnyoneRatePercent: 0,
							watchedByRequesterRatePercent: 0,
							completedByRequesterRatePercent: 0
						},
						medianHoursToAvailable: null,
						medianHoursToFirstWatch: null,
						medianHoursToRequesterWatch: null,
						monthlySeries: []
					},
					response: new Response(null, { status: 200 })
				};
			}
			return {
				data: { libraries: [], bundles: [] },
				response: new Response(null, { status: 200 })
			};
		}) as never);

		render(LibrariesPage);
		await Promise.resolve();
		// Before capabilities load, overview queries must NOT have fired
		expect(requestedUrls).not.toContain('/api/v1/libraries/recent');
		expect(requestedUrls).not.toContain('/api/v1/libraries/hygiene');
		expect(requestedUrls).not.toContain('/api/v1/libraries/storage-roi');

		// Once capabilities resolve with Seerr/requests enabled, request-funnel loads without ever firing overview
		capabilitiesStore.features = {
			...capabilitiesStore.features,
			seerrIntegration: true,
			mediaRequests: true
		};
		capabilitiesStore.loaded = true;
		await waitFor(() => {
			expect(requestedUrls).toContain('/api/v1/stats/request-funnel');
		});
		expect(requestedUrls).not.toContain('/api/v1/libraries/recent');
		expect(requestedUrls).not.toContain('/api/v1/libraries/hygiene');
		expect(requestedUrls).not.toContain('/api/v1/libraries/storage-roi');
	});
});
