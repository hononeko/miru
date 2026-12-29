import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api } from '$api/client';
import type {
	LibraryGrowthDayResponse,
	LibraryStatsResponse,
	RecentMediaItemResponse,
	SectionStorageRoiResponse
} from '$api/types';
import { queryKeys } from '$lib/query/queryKeys';
import { clearRouteCache, writeRouteCache } from '$lib/routeCache';
import { authStore } from '$stores/auth.svelte';
import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
import LibrarySectionDetail from './LibrarySectionDetail.svelte';

function makeStats(growth: LibraryGrowthDayResponse[], sectionType = 'movie'): LibraryStatsResponse {
	return {
		section: {
			id: '1',
			serverId: 'srv-1',
			sectionKey: '1',
			title: 'Movies',
			sectionType,
			itemCount: 10,
			childCount: 0,
			leafCount: 10,
			totalSizeBytes: 1_000,
			totalDurationMs: 1_000,
			updatedAtMs: 1_000
		},
		byResolution: {},
		byVideoCodec: {},
		byAudioCodec: {},
		// Several scans of the same day, as a real server produces
		snapshots: Array.from({ length: 10 }, (_, i) => ({
			id: `snap-${i}`,
			capturedAtMs: Date.UTC(2026, 10, 24, i),
			itemCount: 10,
			childCount: 0,
			leafCount: 10,
			totalSizeBytes: 1_000,
			totalDurationMs: 1_000
		})),
		growth
	};
}

function makeSectionRoi(
	overrides: Partial<SectionStorageRoiResponse> = {}
): SectionStorageRoiResponse {
	return {
		range: '90d',
		serverId: 'srv-1',
		sectionKey: '1',
		title: 'Movies',
		sectionType: 'movie',
		itemCount: 10,
		totalSizeBytes: 500 * 1024 ** 3,
		watchDurationSec: 36_000,
		playCount: 12,
		watchHoursPerTiB: 20.5,
		activeSizeBytes: 250 * 1024 ** 3,
		archiveSizeBytes: 100 * 1024 ** 3,
		neverPlayedSizeBytes: 150 * 1024 ** 3,
		dormantSizeBytes: 250 * 1024 ** 3,
		activePercent: 50,
		archivePercent: 20,
		neverPlayedPercent: 30,
		qualityTiers: [
			{
				tier: '4K',
				itemCount: 4,
				sizeBytes: 350 * 1024 ** 3,
				sizeSharePercent: 70,
				watchDurationSec: 9_000,
				watchSharePercent: 25,
				playCount: 3,
				watchHoursPerTiB: 7.3,
				activeSizeBytes: 100 * 1024 ** 3,
				archiveSizeBytes: 100 * 1024 ** 3,
				neverPlayedSizeBytes: 150 * 1024 ** 3,
				dormantSizeBytes: 250 * 1024 ** 3,
				activePercent: 28.6,
				archivePercent: 28.6,
				neverPlayedPercent: 42.9,
				directVideoPlayCount: 1,
				videoTranscodePlayCount: 2,
				downscaledPlayCount: 1,
				videoTranscodePercent: 66.7,
				downscaledPercent: 33.3
			},
			{
				tier: '1080p',
				itemCount: 6,
				sizeBytes: 150 * 1024 ** 3,
				sizeSharePercent: 30,
				watchDurationSec: 27_000,
				watchSharePercent: 75,
				playCount: 9,
				watchHoursPerTiB: 51.2,
				activeSizeBytes: 150 * 1024 ** 3,
				archiveSizeBytes: 0,
				neverPlayedSizeBytes: 0,
				dormantSizeBytes: 0,
				activePercent: 100,
				archivePercent: 0,
				neverPlayedPercent: 0,
				directVideoPlayCount: 9,
				videoTranscodePlayCount: 0,
				downscaledPlayCount: 0,
				videoTranscodePercent: 0,
				downscaledPercent: 0
			}
		],
		...overrides
	};
}

function signInAs(role: 'ADMIN' | 'USER') {
	authStore.principal = {
		accountId: 'acc-1',
		username: 'someone',
		email: null,
		role,
		linkedMediaUserIds: ['u-1'],
		authSource: 'SESSION_COOKIE',
		authProvider: 'LOCAL',
		avatarUrl: null
	};
}

describe('LibrarySectionDetail', () => {
	beforeEach(() => {
		signInAs('ADMIN');
	});

	afterEach(() => {
		vi.restoreAllMocks();
		cleanup();
		authStore.principal = null;
	});

	it('draws one growth column per day with changes and spells out additions, removals and size on click', async () => {
		render(LibrarySectionDetail, {
			props: {
				stats: makeStats([
					{ date: '2026-11-20', added: 3, removed: 1, sizeDeltaBytes: 2_147_483_648 },
					{ date: '2026-11-24', added: 0, removed: 1, sizeDeltaBytes: -1_048_576 }
				]),
				recentItems: []
			}
		});

		expect(screen.getByText('movies added and removed per day (UTC)')).toBeTruthy();
		const columns = screen.getAllByRole('button', { name: /2026-11-/ });
		// The first column shows the month under its day, so its name starts with both (WCAG 2.5.3)
		expect(columns.map((c) => c.getAttribute('aria-label'))).toEqual([
			'20 Nov, 2026-11-20: 3 movies added, 1 movie removed',
			'2026-11-24: 1 movie removed'
		]);
		expect(columns[0].querySelectorAll('.bg-chart-1, .bg-chart-2')).toHaveLength(2);
		expect(columns[1].querySelectorAll('.bg-chart-1')).toHaveLength(0);
		expect(columns[1].querySelectorAll('.bg-chart-2')).toHaveLength(1);

		await fireEvent.click(columns[0]);
		expect(screen.getByText('+3 movies added')).toBeTruthy();
		expect(screen.getByText('−1 movie removed')).toBeTruthy();
		expect(screen.getByText('+2.0 GB')).toBeTruthy();

		await fireEvent.click(columns[1]);
		expect(screen.getByText('−1.0 MB')).toBeTruthy();
	});

	it('counts episodes for shows and says when nothing has changed yet', () => {
		render(LibrarySectionDetail, {
			props: {
				stats: makeStats([{ date: '2026-11-24', added: 1, removed: 0, sizeDeltaBytes: 0 }], 'show'),
				recentItems: []
			}
		});
		expect(screen.getByRole('button', { name: '24 Nov, 2026-11-24: 1 episode added' })).toBeTruthy();
		cleanup();

		render(LibrarySectionDetail, { props: { stats: makeStats([]), recentItems: [] } });
		expect(screen.getByText('No additions or removals recorded yet')).toBeTruthy();
	});

	it('offers the hygiene report and section storage ROI to admins only', async () => {
		const getSpy = vi.spyOn(api, 'GET').mockImplementation((async (path: string) => {
			if (path === '/api/v1/libraries/{id}/storage-roi') {
				return { data: makeSectionRoi(), response: new Response(null, { status: 200 }) };
			}
			return {
				data: {
					sectionKey: '1',
					unwatchedDays: 180,
					sort: 'size_desc',
					totalStaleCount: 0,
					totalReclaimableBytes: 0,
					neverPlayedCount: 0,
					items: []
				},
				response: new Response(null, { status: 200 })
			};
		}) as never);

		render(LibrarySectionDetail, { props: { stats: makeStats([]), recentItems: [] } });
		await fireEvent.click(screen.getByRole('tab', { name: 'Hygiene & ROI' }));
		expect(screen.getByText('Reclaimable Storage')).toBeTruthy();
		const roiCard = await screen.findByRole('region', { name: 'Section storage ROI' });
		expect(roiCard.textContent).toContain('20.5 hrs/TB');
		expect(roiCard.textContent).toContain('50%');
		expect(roiCard.textContent).toContain('100 GB archive');
		expect(roiCard.textContent).toContain('150 GB never played');
		expect(roiCard.textContent).toContain('Video Quality Tiers');
		expect(roiCard.textContent).toContain('4K');
		expect(roiCard.textContent).toContain('33% downscaled');
		expect(roiCard.textContent).toContain('1080p');
		expect(roiCard.textContent).toContain('100% native video');

		// Switching watch window re-queries section storage-roi
		const roiWindowGroup = within(roiCard).getByRole('radiogroup', { name: 'Section storage ROI watch window' });
		await fireEvent.click(within(roiWindowGroup).getByRole('radio', { name: 'All' }));
		await waitFor(() => {
			expect(getSpy).toHaveBeenCalledWith(
				'/api/v1/libraries/{id}/storage-roi',
				expect.objectContaining({
					params: expect.objectContaining({
						query: expect.objectContaining({ range: 'all' })
					})
				})
			);
		});
		cleanup();
		getSpy.mockClear();

		signInAs('USER');
		render(LibrarySectionDetail, { props: { stats: makeStats([]), recentItems: [] } });
		expect(screen.queryByRole('group', { name: 'Library view mode' })).toBeNull();
		expect(screen.queryByText(/Hygiene/)).toBeNull();
		expect(screen.queryByText(/Proxied via/)).toBeNull();
		expect(screen.queryByText(/SECTION #/i)).toBeNull();
		expect(screen.getByText('Growth History')).toBeTruthy();
		expect(getSpy).not.toHaveBeenCalled();
	});

	it('shows displayed vs total stale count and loads remaining pages with offset until complete', async () => {
		const page1 = [
			{ ratingKey: 'rk-1', sectionKey: '1', mediaType: 'movie', title: 'Movie 1', addedAtMs: 1, playCount: 0, fileSizeBytes: 5_000 },
			{ ratingKey: 'rk-2', sectionKey: '1', mediaType: 'movie', title: 'Movie 2', addedAtMs: 2, playCount: 0, fileSizeBytes: 4_000 }
		];
		const page2 = [
			{ ratingKey: 'rk-3', sectionKey: '1', mediaType: 'movie', title: 'Movie 3', addedAtMs: 3, playCount: 0, fileSizeBytes: 3_000 }
		];
		const getSpy = vi.spyOn(api, 'GET').mockImplementation((async (path: string, init: { params?: { query?: { offset?: number } } }) => {
			if (path === '/api/v1/libraries/{id}/storage-roi') {
				return { data: makeSectionRoi(), response: new Response(null, { status: 200 }) };
			}
			const offset = init?.params?.query?.offset ?? 0;
			return {
				data: {
					sectionKey: '1',
					unwatchedDays: 180,
					sort: 'size_desc',
					totalStaleCount: 3,
					totalReclaimableBytes: 12_000,
					neverPlayedCount: 3,
					items: offset === 0 ? page1 : page2
				},
				response: new Response(null, { status: 200 })
			};
		}) as never);

		render(LibrarySectionDetail, { props: { stats: makeStats([]), recentItems: [] } });
		await fireEvent.click(screen.getByRole('tab', { name: 'Hygiene & ROI' }));

		expect((await screen.findByTestId('stale-showing-count')).textContent).toContain('Showing 2 of 3 items');
		const loadMoreBtn = screen.getByRole('button', { name: 'Load more' });
		await fireEvent.click(loadMoreBtn);

		expect(await screen.findByRole('button', { name: /Movie 3/ })).toBeTruthy();
		expect(screen.getByTestId('stale-showing-count').textContent).toContain('Showing 3 of 3 items');
		expect(screen.queryByRole('button', { name: 'Load more' })).toBeNull();
		expect(getSpy).toHaveBeenCalledWith(
			'/api/v1/libraries/{id}/stale',
			expect.objectContaining({
				params: expect.objectContaining({
					query: expect.objectContaining({ offset: 2, limit: 100 })
				})
			})
		);
	});

	it("drops the previous section's stale report when another section is selected, even if it answers last", async () => {
		const answer = new Map<string, (report: unknown) => void>();
		vi.spyOn(api, 'GET').mockImplementation(((path: string, init: { params: { path: { id: string } } }) => {
			if (path === '/api/v1/libraries/{id}/storage-roi') {
				return Promise.resolve({
					data: makeSectionRoi({ sectionKey: init.params.path.id }),
					response: new Response(null, { status: 200 })
				});
			}
			return new Promise((resolve) => {
				answer.set(init.params.path.id, (items) =>
					resolve({
						data: {
							sectionKey: init.params.path.id,
							unwatchedDays: 180,
							sort: 'size_desc',
							totalStaleCount: 1,
							totalReclaimableBytes: 1_000,
							neverPlayedCount: 1,
							items
						},
						response: new Response(null, { status: 200 })
					})
				);
			});
		}) as never);
		const staleItem = (title: string) => [
			{ ratingKey: title, sectionKey: '1', mediaType: 'movie', title, addedAtMs: 1, playCount: 0, fileSizeBytes: 1_000 }
		];
		const section = (key: string) => {
			const stats = makeStats([]);
			return { ...stats, section: { ...stats.section, id: key, sectionKey: key, title: `Section ${key}` } };
		};

		const { rerender } = render(LibrarySectionDetail, { props: { stats: section('1'), recentItems: [] } });
		await fireEvent.click(screen.getByRole('tab', { name: 'Hygiene & ROI' }));
		answer.get('1')!(staleItem('Old Movie'));
		expect(await screen.findByRole('button', { name: /Old Movie/ })).toBeTruthy();

		await rerender({ stats: section('2'), recentItems: [] });
		expect(screen.queryByRole('button', { name: /Old Movie/ })).toBeNull();
		expect(screen.getByText('Analyzing library hygiene…')).toBeTruthy();

		// Section 3 is selected before section 2 has answered
		await rerender({ stats: section('3'), recentItems: [] });
		answer.get('3')!(staleItem('Third Movie'));
		expect(await screen.findByRole('button', { name: /Third Movie/ })).toBeTruthy();
		answer.get('2')!(staleItem('Second Movie'));
		await new Promise((resolve) => setTimeout(resolve));
		expect(screen.getByRole('button', { name: /Third Movie/ })).toBeTruthy();
		expect(screen.queryByRole('button', { name: /Second Movie/ })).toBeNull();
	});

	it('groups multiple recently added TV episodes by series while keeping single-episode titles visible', async () => {
		const openSpy = vi.spyOn(mediaDetailsModal, 'open').mockResolvedValue();
		const recentEpisodes: RecentMediaItemResponse[] = [
			{
				ratingKey: 'ep-2',
				serverId: 'srv-1',
				sectionKey: '2',
				mediaType: 'episode',
				title: 'Half Loop',
				grandparentTitle: 'Severance',
				addedAtMs: 2_000,
				videoResolution: '4k'
			},
			{
				ratingKey: 'ep-1',
				serverId: 'srv-1',
				sectionKey: '2',
				mediaType: 'episode',
				title: 'Good News About Hell',
				grandparentTitle: 'Severance',
				addedAtMs: 1_000,
				videoResolution: '4k'
			},
			{
				ratingKey: 'ep-solo',
				serverId: 'srv-1',
				sectionKey: '2',
				mediaType: 'episode',
				title: 'Dulcinea',
				grandparentTitle: 'The Expanse',
				addedAtMs: 1_500,
				videoResolution: '1080p'
			}
		];

		render(LibrarySectionDetail, {
			props: {
				stats: { ...makeStats([], 'show'), section: { ...makeStats([], 'show').section, title: 'TV Shows', sectionKey: '2' } },
				recentItems: recentEpisodes
			}
		});

		const severanceCard = screen.getByRole('button', { name: /Severance.*2 new episodes/i });
		expect(severanceCard).toBeTruthy();
		expect(screen.queryByRole('button', { name: /Good News About Hell/i })).toBeNull();

		// Single-episode series keeps episode title visible
		expect(screen.getByRole('button', { name: /Dulcinea.*The Expanse/i })).toBeTruthy();

		// Clicking the grouped series card opens the newest episode
		await fireEvent.click(severanceCard);
		expect(openSpy).toHaveBeenCalledWith('ep-2', { serverId: 'srv-1' });
	});

	it('renders stale media as a sortable table naming the server per row and toggles to cards', async () => {
		const staleItems = [
			{
				ratingKey: 'rk-z',
				serverId: 'srv-2',
				serverName: 'Studio Jellyfin',
				serverType: 'jellyfin',
				sectionKey: '1',
				mediaType: 'movie',
				title: 'Zodiac',
				addedAtMs: Date.UTC(2025, 0, 5),
				lastPlayedAtMs: Date.UTC(2025, 3, 10),
				playCount: 1,
				fileSizeBytes: 10_000
			},
			{
				ratingKey: 'rk-a',
				serverId: 'srv-1',
				serverName: 'Home Plex',
				serverType: 'plex',
				sectionKey: '1',
				mediaType: 'movie',
				title: 'Akira',
				addedAtMs: Date.UTC(2025, 2, 1),
				lastPlayedAtMs: null,
				playCount: 0,
				fileSizeBytes: 5_000
			}
		];

		const getSpy = vi.spyOn(api, 'GET').mockImplementation((async (
			path: string,
			init?: { params?: { query?: { sort?: string } } }
		) => {
			if (path === '/api/v1/libraries/{id}/storage-roi') {
				return { data: makeSectionRoi(), response: new Response(null, { status: 200 }) };
			}
			return {
				data: {
					sectionKey: '1',
					unwatchedDays: 180,
					sort: init?.params?.query?.sort ?? 'size_desc',
					totalStaleCount: 2,
					totalReclaimableBytes: 15_000,
					neverPlayedCount: 1,
					items: staleItems
				},
				response: new Response(null, { status: 200 })
			};
		}) as never);

		const { container } = render(LibrarySectionDetail, { props: { stats: makeStats([]), recentItems: [] } });
		await fireEvent.click(screen.getByRole('tab', { name: 'Hygiene & ROI' }));

		await screen.findByRole('button', { name: 'Zodiac' });
		const rowTitles = () =>
			Array.from(container.querySelectorAll('table tbody tr td:first-child button'), (el) =>
				el.textContent?.trim()
			);

		// Default sort is Size descending (Zodiac 10 KB before Akira 5 KB) and every row names its server
		expect(rowTitles()).toEqual(['Zodiac', 'Akira']);
		expect(screen.getByRole('columnheader', { name: 'Size' }).getAttribute('aria-sort')).toBe('descending');
		const rows = Array.from(container.querySelectorAll('table tbody tr'));
		expect(rows[0].textContent).toContain('Studio Jellyfin');
		expect(rows[1].textContent).toContain('Home Plex');

		// Sort by Title ascending -> Akira then Zodiac
		await fireEvent.click(screen.getByRole('columnheader', { name: 'Title' }).querySelector('button')!);
		expect(screen.getByRole('columnheader', { name: 'Title' }).getAttribute('aria-sort')).toBe('ascending');
		expect(rowTitles()).toEqual(['Akira', 'Zodiac']);

		// Sort by Server descending -> Studio Jellyfin then Home Plex
		await fireEvent.click(screen.getByRole('columnheader', { name: 'Server' }).querySelector('button')!);
		expect(rowTitles()).toEqual(['Akira', 'Zodiac']);
		await fireEvent.click(screen.getByRole('columnheader', { name: 'Server' }).querySelector('button')!);
		expect(screen.getByRole('columnheader', { name: 'Server' }).getAttribute('aria-sort')).toBe('descending');
		expect(rowTitles()).toEqual(['Zodiac', 'Akira']);

		// Sort by Last Played ascending -> Never played (Akira) before played (Zodiac)
		await fireEvent.click(screen.getByRole('columnheader', { name: 'Last Played' }).querySelector('button')!);
		expect(rowTitles()).toEqual(['Akira', 'Zodiac']);

		// Clicking Added sends backend sort `age_desc` (oldest first), flipping sends `age_asc`
		await fireEvent.click(screen.getByRole('columnheader', { name: 'Added' }).querySelector('button')!);
		await waitFor(() => {
			expect(getSpy).toHaveBeenLastCalledWith(
				'/api/v1/libraries/{id}/stale',
				expect.objectContaining({
					params: expect.objectContaining({
						query: expect.objectContaining({ sort: 'age_desc' })
					})
				})
			);
		});
		await fireEvent.click(screen.getByRole('columnheader', { name: 'Added' }).querySelector('button')!);
		await waitFor(() => {
			expect(getSpy).toHaveBeenLastCalledWith(
				'/api/v1/libraries/{id}/stale',
				expect.objectContaining({
					params: expect.objectContaining({
						query: expect.objectContaining({ sort: 'age_asc' })
					})
				})
			);
		});

		// Toggle to Cards view and back to Table view
		const viewGroup = screen.getByRole('radiogroup', { name: 'Stale media view' });
		await fireEvent.click(viewGroup.querySelector('[role="radio"]:nth-child(2)')!);
		expect(container.querySelector('table')).toBeNull();
		expect(screen.getByRole('button', { name: /Akira/ })).toBeTruthy();

		await fireEvent.click(viewGroup.querySelector('[role="radio"]:nth-child(1)')!);
		expect(container.querySelector('table')).toBeTruthy();
	});

	it('exports all matching stale media as CSV using limit=500 pagination when more items exist', async () => {
		const page1 = [
			{
				ratingKey: 'rk-1',
				serverId: 'srv-1',
				serverName: 'Home Plex',
				serverType: 'plex',
				sectionKey: '1',
				mediaType: 'movie',
				title: 'Movie 1',
				addedAtMs: Date.UTC(2025, 0, 1),
				lastPlayedAtMs: null,
				playCount: 0,
				fileSizeBytes: 5_000
			}
		];
		const fullBatch = [
			...page1,
			{
				ratingKey: 'rk-2',
				serverId: 'srv-1',
				serverName: 'Home Plex',
				serverType: 'plex',
				sectionKey: '1',
				mediaType: 'movie',
				title: 'Movie 2',
				addedAtMs: Date.UTC(2025, 0, 2),
				lastPlayedAtMs: null,
				playCount: 0,
				fileSizeBytes: 4_000
			}
		];

		const getSpy = vi.spyOn(api, 'GET').mockImplementation((async (
			path: string,
			init?: { params?: { query?: { limit?: number; offset?: number } } }
		) => {
			if (path === '/api/v1/libraries/{id}/storage-roi') {
				return { data: makeSectionRoi(), response: new Response(null, { status: 200 }) };
			}
			const limit = init?.params?.query?.limit ?? 100;
			return {
				data: {
					sectionKey: '1',
					unwatchedDays: 180,
					sort: 'size_desc',
					totalStaleCount: 2,
					totalReclaimableBytes: 9_000,
					neverPlayedCount: 2,
					items: limit === 500 ? fullBatch : page1
				},
				response: new Response(null, { status: 200 })
			};
		}) as never);

		let capturedBlob: Blob | null = null;
		const createUrlSpy = vi.spyOn(URL, 'createObjectURL').mockImplementation((obj) => {
			capturedBlob = obj as Blob;
			return 'blob:miru-test';
		});
		const revokeUrlSpy = vi.spyOn(URL, 'revokeObjectURL').mockImplementation(() => {});
		let downloadedFilename = '';
		const clickSpy = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(function (this: HTMLAnchorElement) {
			downloadedFilename = this.download;
		});

		render(LibrarySectionDetail, { props: { stats: makeStats([]), recentItems: [] } });
		await fireEvent.click(screen.getByRole('tab', { name: 'Hygiene & ROI' }));
		await screen.findByRole('button', { name: 'Movie 1' });

		await fireEvent.click(screen.getByRole('button', { name: 'Export CSV' }));

		await waitFor(() => expect(createUrlSpy).toHaveBeenCalledTimes(1));
		expect(getSpy).toHaveBeenCalledWith(
			'/api/v1/libraries/{id}/stale',
			expect.objectContaining({
				params: expect.objectContaining({
					query: expect.objectContaining({ limit: 500, offset: 0 })
				})
			})
		);
		expect(clickSpy).toHaveBeenCalledTimes(1);
		expect(revokeUrlSpy).toHaveBeenCalledWith('blob:miru-test');
		expect(downloadedFilename).toBe('miru-stale-movies-180d.csv');
		expect(capturedBlob).not.toBeNull();
		const csvText = await capturedBlob!.text();
		expect(csvText).toContain('Title,Series / Artist,Album,Year,Type,Server,Server Type');
		expect(csvText).toContain('Movie 1,,,,movie,Home Plex,plex,5000');
		expect(csvText).toContain('Movie 2,,,,movie,Home Plex,plex,4000');
	});

	it('opens directly on Hygiene tab when initialTab="hygiene" and hides redundant Server column on single-server reports', async () => {
		vi.spyOn(api, 'GET').mockImplementation((async (path: string) => {
			if (path === '/api/v1/libraries/{id}/storage-roi') {
				return { data: makeSectionRoi(), response: new Response(null, { status: 200 }) };
			}
			return {
				data: {
					sectionKey: '1',
					unwatchedDays: 180,
					sort: 'size_desc',
					totalStaleCount: 1,
					totalReclaimableBytes: 8_000,
					neverPlayedCount: 1,
					items: [
						{
							ratingKey: 'rk-solo',
							serverId: 'srv-1',
							serverName: 'Home Plex',
							serverType: 'plex',
							sectionKey: '1',
							mediaType: 'movie',
							title: 'Untouched Film',
							addedAtMs: Date.UTC(2025, 0, 1),
							lastPlayedAtMs: null,
							playCount: 0,
							fileSizeBytes: 8_000
						}
					]
				},
				response: new Response(null, { status: 200 })
			};
		}) as never);

		render(LibrarySectionDetail, {
			props: { stats: makeStats([]), recentItems: [], initialTab: 'hygiene' }
		});

		await screen.findByRole('button', { name: 'Untouched Film' });
		expect(screen.getByRole('tab', { name: 'Hygiene & ROI' }).getAttribute('aria-selected')).toBe('true');
		expect(screen.getByRole('columnheader', { name: 'Title' })).toBeTruthy();
		expect(screen.getByRole('columnheader', { name: 'Size' })).toBeTruthy();
		expect(screen.queryByRole('columnheader', { name: 'Server' })).toBeNull();
	});

	it('adapts technical breakdown, square art, audio codec tags, and unplayed wording for music sections', async () => {
		const musicStats: LibraryStatsResponse = {
			...makeStats([]),
			section: {
				...makeStats([]).section,
				sectionKey: '3',
				title: 'Music',
				sectionType: 'artist',
				itemCount: 12,
				childCount: 40,
				leafCount: 420
			},
			byResolution: {},
			byVideoCodec: {},
			byAudioCodec: { flac: 300 }
		};
		const recentTracks = [
			{
				serverId: 'srv-1',
				ratingKey: 'trk-1',
				sectionKey: '3',
				mediaType: 'track',
				title: 'Feather',
				grandparentTitle: 'Nujabes',
				audioCodec: 'flac',
				addedAtMs: Date.UTC(2026, 2, 1)
			}
		];

		vi.spyOn(api, 'GET').mockImplementation((async (path: string) => {
			if (path === '/api/v1/libraries/{id}/storage-roi') {
				return {
					data: makeSectionRoi({
						sectionKey: '3',
						title: 'Music',
						sectionType: 'artist',
						watchHoursPerTiB: 14.2,
						activePercent: 60,
						qualityTiers: []
					}),
					response: new Response(null, { status: 200 })
				};
			}
			return {
				data: {
					sectionKey: '3',
					unwatchedDays: 180,
					sort: 'size_desc',
					totalStaleCount: 1,
					totalReclaimableBytes: 25_000_000,
					neverPlayedCount: 1,
					items: [
						{
							ratingKey: 'trk-stale',
							serverId: 'srv-1',
							serverName: 'Home Plex',
							serverType: 'plex',
							sectionKey: '3',
							mediaType: 'track',
							title: 'Aruarian Dance',
							parentTitle: 'Samurai Champloo',
							grandparentTitle: 'Nujabes',
							year: 2004,
							audioCodec: 'flac',
							addedAtMs: Date.UTC(2025, 0, 1),
							lastPlayedAtMs: null,
							playCount: 0,
							fileSizeBytes: 25_000_000
						}
					]
				},
				response: new Response(null, { status: 200 })
			};
		}) as never);

		const { container } = render(LibrarySectionDetail, {
			props: { stats: musicStats, recentItems: recentTracks }
		});

		// Technical breakdown omits video groups for music libraries
		expect(screen.queryByText('Video Resolution')).toBeNull();
		expect(screen.queryByText('Video Codec')).toBeNull();
		expect(screen.getByText('Audio Codec')).toBeTruthy();
		// Recently added track shows square art, FLAC tag, and artist subtitle
		expect(screen.getAllByText('Feather').length).toBeGreaterThanOrEqual(1);
		expect(screen.getByText('FLAC')).toBeTruthy();
		expect(screen.getByText(/Nujabes/)).toBeTruthy();
		expect(container.querySelector('.aspect-square')).toBeTruthy();

		// Hygiene tab uses unplayed wording, shows section ROI KPIs, and omits video quality tiers for music
		await fireEvent.click(screen.getByRole('tab', { name: 'Hygiene & ROI' }));
		await screen.findByRole('button', { name: 'Nujabes · Aruarian Dance' });
		const musicRoiCard = screen.getByRole('region', { name: 'Section storage ROI' });
		expect(musicRoiCard.textContent).toContain('14.2 hrs/TB');
		expect(musicRoiCard.textContent).not.toContain('Video Quality Tiers');
		expect(screen.getByText('Unplayed Items')).toBeTruthy();
		expect(screen.getByText('Threshold: Unplayed ≥ 180 days')).toBeTruthy();
		expect(screen.getByText('Samurai Champloo · 2004 · FLAC')).toBeTruthy();
	});

	it('keeps cached section Storage ROI crisp during SWR revalidation and dims after 150ms on slow range switches', async () => {
		clearRouteCache();
		vi.useFakeTimers();
		try {
			const cachedRoi = makeSectionRoi({ sectionKey: '1', serverId: 'srv-1' });
			writeRouteCache(queryKeys.librarySectionStorageRoi('1', 'srv-1', '90d'), cachedRoi);
			let resolveInitialRoi!: (value: unknown) => void;
			let resolveRangeRoi!: (value: unknown) => void;

			vi.spyOn(api, 'GET').mockImplementation(((
				path: string,
				opts?: { params?: { query?: { range?: string } } }
			) => {
				if (path === '/api/v1/libraries/{id}/storage-roi') {
					const range = opts?.params?.query?.range;
					return new Promise((resolve) => {
						if (range === '30d') resolveRangeRoi = resolve;
						else resolveInitialRoi = resolve;
					});
				}
				return Promise.resolve({
					data: {
						sectionKey: '1',
						unwatchedDays: 180,
						sort: 'size_desc',
						totalStaleCount: 0,
						totalReclaimableBytes: 0,
						neverPlayedCount: 0,
						items: []
					},
					response: new Response(null, { status: 200 })
				});
			}) as never);

			render(LibrarySectionDetail, {
				props: { stats: makeStats([]), recentItems: [], initialTab: 'hygiene' }
			});
			await vi.advanceTimersByTimeAsync(0);

			const roiSection = screen.getByRole('region', { name: 'Section storage ROI' });
			const roiContent = roiSection.querySelector<HTMLElement>(':scope > div.flex.flex-col.transition-opacity')!;

			await vi.advanceTimersByTimeAsync(500);
			expect(roiContent.className).not.toContain('opacity-65');

			resolveInitialRoi({ data: cachedRoi, response: new Response(null, { status: 200 }) });
			await vi.advanceTimersByTimeAsync(0);

			const rangeGroup = screen.getByRole('radiogroup', { name: 'Section storage ROI watch window' });
			await fireEvent.click(within(rangeGroup).getByRole('radio', { name: '30d' }));
			await vi.advanceTimersByTimeAsync(149);
			expect(roiContent.className).not.toContain('opacity-65');

			await vi.advanceTimersByTimeAsync(1);
			expect(roiContent.className).toContain('opacity-65');

			resolveRangeRoi({
				data: { ...cachedRoi, range: '30d' },
				response: new Response(null, { status: 200 })
			});
			await vi.advanceTimersByTimeAsync(0);
			expect(roiContent.className).not.toContain('opacity-65');
		} finally {
			clearRouteCache();
			vi.useRealTimers();
		}
	});

	it('disables Export CSV immediately on stale threshold switch and only dims after 150ms', async () => {
		clearRouteCache();
		vi.useFakeTimers();
		try {
			const initialStale = {
				sectionKey: '1',
				unwatchedDays: 180,
				sort: 'size_desc' as const,
				totalStaleCount: 1,
				totalReclaimableBytes: 5_000_000_000,
				neverPlayedCount: 1,
				items: [
					{
						ratingKey: 'rk-stale-1',
						serverId: 'srv-1',
						serverName: 'Home Plex',
						serverType: 'plex',
						sectionKey: '1',
						mediaType: 'movie',
						title: 'Old Movie',
						year: 2015,
						videoResolution: '1080',
						videoCodec: 'h264',
						addedAtMs: Date.UTC(2024, 0, 1),
						lastPlayedAtMs: null,
						playCount: 0,
						fileSizeBytes: 5_000_000_000
					}
				]
			};
			let resolve90d!: (value: unknown) => void;

			vi.spyOn(api, 'GET').mockImplementation(((
				path: string,
				opts?: { params?: { query?: { unwatchedDays?: number } } }
			) => {
				if (path === '/api/v1/libraries/{id}/storage-roi') {
					return Promise.resolve({
						data: makeSectionRoi({ sectionKey: '1', serverId: 'srv-1' }),
						response: new Response(null, { status: 200 })
					});
				}
				const days = opts?.params?.query?.unwatchedDays;
				if (days === 90) {
					return new Promise((resolve) => {
						resolve90d = resolve;
					});
				}
				return Promise.resolve({ data: initialStale, response: new Response(null, { status: 200 }) });
			}) as never);

			render(LibrarySectionDetail, {
				props: { stats: makeStats([]), recentItems: [], initialTab: 'hygiene' }
			});
			await vi.advanceTimersByTimeAsync(0);

			const exportBtn = screen.getByRole('button', { name: 'Export CSV' }) as HTMLButtonElement;
			const kpiStrip = screen.getByText('Reclaimable Storage').closest('div.grid') as HTMLElement;
			const resultsContainer = screen.getByTestId('stale-showing-count').closest('div.flex.flex-col.transition-opacity') as HTMLElement;

			expect(exportBtn.disabled).toBe(false);
			expect(kpiStrip.className).not.toContain('opacity-65');
			expect(resultsContainer.className).not.toContain('opacity-65');

			const thresholdGroup = screen.getByRole('radiogroup', { name: 'Unwatched threshold' });
			await fireEvent.click(within(thresholdGroup).getByRole('radio', { name: '90d' }));
			await vi.advanceTimersByTimeAsync(0);
			expect(exportBtn.disabled).toBe(true);
			expect(kpiStrip.className).not.toContain('opacity-65');
			expect(resultsContainer.className).not.toContain('opacity-65');

			await vi.advanceTimersByTimeAsync(149);
			expect(kpiStrip.className).not.toContain('opacity-65');
			expect(resultsContainer.className).not.toContain('opacity-65');

			await vi.advanceTimersByTimeAsync(1);
			expect(kpiStrip.className).toContain('opacity-65');
			expect(resultsContainer.className).toContain('opacity-65');

			resolve90d({
				data: { ...initialStale, unwatchedDays: 90 },
				response: new Response(null, { status: 200 })
			});
			await vi.advanceTimersByTimeAsync(0);
			expect(kpiStrip.className).not.toContain('opacity-65');
			expect(resultsContainer.className).not.toContain('opacity-65');
			expect(exportBtn.disabled).toBe(false);
		} finally {
			clearRouteCache();
			vi.useRealTimers();
		}
	});
});
