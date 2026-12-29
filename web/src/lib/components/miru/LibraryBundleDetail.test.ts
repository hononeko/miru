import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api } from '$api/client';
import type {
	BundleStaleMediaListResponse,
	BundleStorageRoiResponse,
	LibraryBundleDetailResponse,
	RecentMediaItemResponse
} from '$api/types';
import { queryKeys } from '$lib/query/queryKeys';
import { clearRouteCache, writeRouteCache } from '$lib/routeCache';
import { authStore } from '$stores/auth.svelte';
import LibraryBundleDetail from './LibraryBundleDetail.svelte';

const sampleBundle: LibraryBundleDetailResponse = {
	id: 'b-movies',
	name: 'Movies',
	sectionType: 'movie',
	itemCount: 3,
	childCount: 0,
	leafCount: 3,
	totalSizeBytes: 32_000_000_000,
	totalDurationMs: 18_000_000,
	lastSyncedAtMs: 1_750_000_000_000,
	unsyncedMemberCount: 0,
	unmatchedItemCount: 1,
	members: [
		{ serverId: 'srv-plex', serverName: 'Home Plex', serverType: 'plex', sectionKey: '1', title: 'Movies' },
		{ serverId: 'srv-jf', serverName: 'Studio Jellyfin', serverType: 'jellyfin', sectionKey: 'jf-1', title: 'Movies' }
	],
	memberSections: []
};

const sampleRecent: RecentMediaItemResponse[] = [
	{
		ratingKey: 'p-dune',
		serverId: 'srv-plex',
		serverName: 'Home Plex',
		serverType: 'plex',
		sectionKey: '1',
		sectionTitle: 'Movies',
		mediaType: 'movie',
		title: 'Dune',
		year: 2021,
		videoResolution: '4k',
		addedAtMs: 1_750_000_000_000,
		bundleId: 'b-movies'
	}
];

const sampleRoi: BundleStorageRoiResponse = {
	range: '90d',
	bundleId: 'b-movies',
	name: 'Movies',
	sectionType: 'movie',
	members: sampleBundle.members,
	itemCount: 3,
	totalSizeBytes: 32_000_000_000,
	watchDurationSec: 5400,
	playCount: 2,
	watchHoursPerTiB: 51.5,
	activeSizeBytes: 20_000_000_000,
	archiveSizeBytes: 0,
	neverPlayedSizeBytes: 12_000_000_000,
	dormantSizeBytes: 12_000_000_000,
	activePercent: 62.5,
	archivePercent: 0,
	neverPlayedPercent: 37.5,
	qualityTiers: [],
	serverContributions: [
		{
			serverId: 'srv-plex',
			serverName: 'Home Plex',
			serverType: 'plex',
			sectionKey: '1',
			title: 'Movies',
			playCount: 1,
			watchDurationSec: 3600,
			watchSharePercent: 66.7,
			itemCount: 3,
			totalSizeBytes: 32_000_000_000
		},
		{
			serverId: 'srv-jf',
			serverName: 'Studio Jellyfin',
			serverType: 'jellyfin',
			sectionKey: 'jf-1',
			title: 'Movies',
			playCount: 1,
			watchDurationSec: 1800,
			watchSharePercent: 33.3,
			itemCount: 2,
			totalSizeBytes: 30_000_000_000
		}
	]
};

const sampleStale: BundleStaleMediaListResponse = {
	bundleId: 'b-movies',
	name: 'Movies',
	unwatchedDays: 180,
	sort: 'size_desc',
	totalStaleCount: 1,
	totalReclaimableBytes: 10_000_000_000,
	neverPlayedCount: 1,
	items: [
		{
			ratingKey: 'p-arrival',
			serverId: 'srv-plex',
			serverName: 'Home Plex',
			serverType: 'plex',
			serverIds: ['srv-plex', 'srv-jf'],
			serverNames: ['Home Plex', 'Studio Jellyfin'],
			sectionKey: '1',
			mediaType: 'movie',
			title: 'Arrival',
			year: 2016,
			fileSizeBytes: 10_000_000_000,
			videoResolution: '1080',
			addedAtMs: 1_700_000_000_000,
			lastPlayedAtMs: null,
			playCount: 0
		}
	]
};

describe('LibraryBundleDetail', () => {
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
	});

	afterEach(() => {
		vi.restoreAllMocks();
		cleanup();
		clearRouteCache();
		authStore.principal = null;
	});

	it('renders Watch Contribution by Server and Hygiene & ROI with multi-server stale attribution for ADMIN, and hides admin sections for USER', async () => {
		vi.spyOn(api, 'GET').mockImplementation(((url: string) => {
			if (url === '/api/v1/libraries/bundles/{id}/storage-roi') {
				return Promise.resolve({ data: sampleRoi, response: new Response(null, { status: 200 }) });
			}
			if (url === '/api/v1/libraries/bundles/{id}/stale') {
				return Promise.resolve({ data: sampleStale, response: new Response(null, { status: 200 }) });
			}
			return Promise.resolve({ data: {}, response: new Response(null, { status: 200 }) });
		}) as never);

		render(LibraryBundleDetail, {
			bundle: sampleBundle,
			recentItems: sampleRecent
		});

		await screen.findByText('Watch Contribution by Server');
		expect(await screen.findByText('66.7%')).toBeTruthy();
		expect(screen.getByText('33.3%')).toBeTruthy();
		expect(screen.getAllByText('Dune').length).toBeGreaterThanOrEqual(1);

		// Switch to Hygiene & ROI tab
		await fireEvent.click(screen.getByRole('tab', { name: 'Hygiene & ROI' }));
		await screen.findByText('Arrival');
		expect(screen.getAllByText('Home Plex').length).toBeGreaterThanOrEqual(1);
		expect(screen.getAllByText('Studio Jellyfin').length).toBeGreaterThanOrEqual(1);
		expect(screen.getByRole('button', { name: 'Export CSV' })).toBeTruthy();

		// Non-admin USER must NOT see Watch Contribution by Server or Hygiene & ROI tab
		cleanup();
		clearRouteCache();
		authStore.principal = {
			...authStore.principal!,
			role: 'USER',
			linkedMediaUserIds: ['u-1', 'u-2']
		};

		render(LibraryBundleDetail, {
			bundle: sampleBundle,
			recentItems: sampleRecent,
			initialTab: 'hygiene'
		});

		await waitFor(() => expect(screen.getAllByText('Dune').length).toBeGreaterThanOrEqual(1));
		expect(screen.queryByText('Watch Contribution by Server')).toBeNull();
		expect(screen.queryByRole('tab', { name: 'Hygiene & ROI' })).toBeNull();
	});

	it('keeps cached Bundle Storage ROI crisp during SWR revalidation and dims after 150ms on slow range switches', async () => {
		vi.useFakeTimers();
		try {
			writeRouteCache(queryKeys.libraryBundleStorageRoi(sampleBundle.id, '90d'), sampleRoi);
			let resolveInitialRoi!: (value: unknown) => void;
			let resolveRangeRoi!: (value: unknown) => void;

			vi.spyOn(api, 'GET').mockImplementation(((
				url: string,
				opts?: { params?: { query?: { range?: string } } }
			) => {
				if (url === '/api/v1/libraries/bundles/{id}/storage-roi') {
					const range = opts?.params?.query?.range;
					return new Promise((resolve) => {
						if (range === '30d') resolveRangeRoi = resolve;
						else resolveInitialRoi = resolve;
					});
				}
				return Promise.resolve({ data: sampleStale, response: new Response(null, { status: 200 }) });
			}) as never);

			render(LibraryBundleDetail, {
				bundle: sampleBundle,
				recentItems: sampleRecent,
				initialTab: 'hygiene'
			});
			await vi.advanceTimersByTimeAsync(0);

			const roiSection = screen.getByRole('region', { name: 'Bundle Storage ROI' });
			const roiContent = roiSection.querySelector<HTMLElement>(':scope > div.flex.flex-col.transition-opacity')!;

			await vi.advanceTimersByTimeAsync(500);
			expect(roiContent.className).not.toContain('opacity-65');

			resolveInitialRoi({ data: sampleRoi, response: new Response(null, { status: 200 }) });
			await vi.advanceTimersByTimeAsync(0);

			const rangeGroup = screen.getByRole('radiogroup', { name: 'Bundle Storage ROI watch window' });
			await fireEvent.click(within(rangeGroup).getByRole('radio', { name: '30d' }));
			await vi.advanceTimersByTimeAsync(149);
			expect(roiContent.className).not.toContain('opacity-65');

			await vi.advanceTimersByTimeAsync(1);
			expect(roiContent.className).toContain('opacity-65');

			resolveRangeRoi({ data: { ...sampleRoi, range: '30d' }, response: new Response(null, { status: 200 }) });
			await vi.advanceTimersByTimeAsync(0);
			expect(roiContent.className).not.toContain('opacity-65');
		} finally {
			vi.useRealTimers();
		}
	});
});
