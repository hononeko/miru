<script lang="ts" module>
	const loadRequestFunnelPanel = () => import('$components/miru/RequestFunnelPanel.svelte');
	const loadZombieRequestsPanel = () => import('$components/miru/ZombieRequestsPanel.svelte');
</script>

<script lang="ts">
	import Archive from '@lucide/svelte/icons/archive';
	import ArrowDown from '@lucide/svelte/icons/arrow-down';
	import ArrowUp from '@lucide/svelte/icons/arrow-up';
	import ArrowUpDown from '@lucide/svelte/icons/arrow-up-down';
	import CalendarClock from '@lucide/svelte/icons/calendar-clock';
	import ChevronRight from '@lucide/svelte/icons/chevron-right';
	import Clock from '@lucide/svelte/icons/clock';
	import Disc3 from '@lucide/svelte/icons/disc-3';
	import Film from '@lucide/svelte/icons/film';
	import Folder from '@lucide/svelte/icons/folder';
	import HardDrive from '@lucide/svelte/icons/hard-drive';
	import Image from '@lucide/svelte/icons/image';
	import Layers from '@lucide/svelte/icons/layers';
	import Link2 from '@lucide/svelte/icons/link-2';
	import RefreshCw from '@lucide/svelte/icons/refresh-cw';
	import Server from '@lucide/svelte/icons/server';
	import SlidersHorizontal from '@lucide/svelte/icons/sliders-horizontal';
	import Sparkles from '@lucide/svelte/icons/sparkles';
	import TrendingUp from '@lucide/svelte/icons/trending-up';
	import Tv from '@lucide/svelte/icons/tv';
	import X from '@lucide/svelte/icons/x';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type {
		BundleHygieneSummaryResponse,
		LibraryBundleSuggestionDto,
		LibraryBundleSummaryResponse,
		LibraryHygieneSummaryResponse,
		LibraryListResponse,
		LibrarySectionResponse,
		LibraryStorageRoiResponse,
		RecentMediaItemResponse,
		SectionHygieneSummaryResponse,
		StorageRoiRange
	} from '$api/types';
	import Button, { buttonVariants } from '$components/ui/Button.svelte';
	import EmptyState from '$components/ui/EmptyState.svelte';
	import LazyLoadFallback from '$components/ui/LazyLoadFallback.svelte';
	import PageHeader from '$components/ui/PageHeader.svelte';
	import SegmentedControl, { type SegmentOption } from '$components/ui/SegmentedControl.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import Switch from '$components/ui/Switch.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import Timestamp from '$components/ui/Timestamp.svelte';
	import ProxiedImage from '$components/miru/ProxiedImage.svelte';
	import SegmentedBar, { type ShareSegment } from '$components/miru/SegmentedBar.svelte';
	import ServerBadge from '$components/miru/ServerBadge.svelte';
	import ServerFilterBar from '$components/miru/ServerFilterBar.svelte';
	import StorageRoiQualityTiers from '$components/miru/StorageRoiQualityTiers.svelte';
	import UnlinkedUserEmptyState from '$components/miru/UnlinkedUserEmptyState.svelte';
	import { smoothResize } from '$lib/actions/smoothResize';
	import { createLazyComponent } from '$lib/lazyComponent.svelte';
	import {
		createMiruQuery,
		invalidateMiruQueries,
		queryKeys
	} from '$lib/query/createMiruQuery.svelte';
	import { groupRecentMediaItems } from '$lib/recentMedia';
	import {
		buildStorageActivitySlices,
		filterLibraryStorageRoi,
		formatRoiActivePercent,
		formatRoiWatchTime,
		formatStorageActivitySubtitle,
		formatStorageRoiWindowLabel,
		formatWatchHoursPerTiB,
		INITIAL_STORAGE_ROI_SORT_DIR,
		sortStorageRoiRows,
		STORAGE_ROI_RANGE_OPTIONS,
		type StorageRoiRowItem,
		type StorageRoiSortDirection,
		type StorageRoiSortField
	} from '$lib/storageRoi';
	import { authStore } from '$stores/auth.svelte';
	import { capabilitiesStore } from '$stores/capabilities.svelte';
	import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
	import { serversStore } from '$stores/servers.svelte';
	import {
		cn,
		formatBytes,
		formatCatalogDuration,
		formatCount,
		formatStatPercent,
		pluralize,
		statBarScale,
		statBarWidth
	} from '$lib/utils';

	type LibrarySortMode = 'size' | 'items' | 'name';
	type LibraryViewMode = 'unified' | 'by-server';
	type LibrariesTab = 'overview' | 'request-funnel' | 'zombie-requests';

	const LIBRARIES_TAB_OPTIONS: ReadonlyArray<SegmentOption<LibrariesTab>> = [
		{ value: 'overview', label: 'Overview', icon: Layers },
		{ value: 'request-funnel', label: 'Request Funnel', icon: TrendingUp },
		{ value: 'zombie-requests', label: 'Zombie Requests', icon: CalendarClock }
	];

	function readLibrariesTabFromUrl(): LibrariesTab {
		if (typeof window === 'undefined') return 'overview';
		const params = new URLSearchParams(window.location.search);
		const raw = (params.get('tab') ?? window.location.hash.replace(/^#/, '')).trim().toLowerCase();
		if (raw === 'zombie-requests' || raw === 'hygiene') return 'zombie-requests';
		if (raw === 'request-funnel' || raw === 'funnel') return 'request-funnel';
		return 'overview';
	}

	function readZombieRequesterFromUrl(): string | null {
		if (typeof window === 'undefined') return null;
		const params = new URLSearchParams(window.location.search);
		return params.get('requester')?.trim() || null;
	}

	let activeTab = $state<LibrariesTab>(readLibrariesTabFromUrl());
	let zombieRequesterKey = $state<string | null>(readZombieRequesterFromUrl());
	let zombieRequesterName = $state<string | null>(null);
	let animateTabPanel = $state(false);
	const showZombieRequestsTab = $derived(authStore.isAdmin && capabilitiesStore.seerrIntegrationEnabled);
	const effectiveTab = $derived<LibrariesTab>(showZombieRequestsTab ? activeTab : 'overview');
	const requestFunnelPanel = createLazyComponent(loadRequestFunnelPanel);
	const zombieRequestsPanel = createLazyComponent(loadZombieRequestsPanel);

	$effect(() => {
		if (capabilitiesStore.seerrIntegrationEnabled && effectiveTab === 'request-funnel') {
			void requestFunnelPanel.load();
		}
	});

	$effect(() => {
		if (capabilitiesStore.seerrIntegrationEnabled && effectiveTab === 'zombie-requests') {
			void zombieRequestsPanel.load();
		}
	});

	function syncLibrariesTabUrl(tab: LibrariesTab, requester: string | null) {
		if (typeof window === 'undefined') return;
		try {
			const url = new URL(window.location.href);
			if (tab === 'zombie-requests') {
				url.searchParams.set('tab', 'zombie-requests');
				if (requester) {
					url.searchParams.set('requester', requester);
				} else {
					url.searchParams.delete('requester');
				}
				url.hash = '';
			} else if (tab === 'request-funnel') {
				url.searchParams.set('tab', 'request-funnel');
				url.searchParams.delete('requester');
				url.hash = '';
			} else {
				url.searchParams.delete('tab');
				url.searchParams.delete('requester');
				if (
					url.hash === '#zombie-requests' ||
					url.hash === '#hygiene' ||
					url.hash === '#request-funnel' ||
					url.hash === '#funnel'
				) {
					url.hash = '';
				}
			}
			window.history.replaceState(window.history.state, '', `${url.pathname}${url.search}${url.hash}`);
		} catch {
			// Best-effort URL sync
		}
	}

	function selectLibrariesTab(next: LibrariesTab) {
		if (next === activeTab) return;
		animateTabPanel = true;
		activeTab = next;
		syncLibrariesTabUrl(next, next === 'zombie-requests' ? zombieRequesterKey : null);
	}

	function inspectZombieRequesterFromFunnel(requesterKey: string, displayName?: string) {
		zombieRequesterKey = requesterKey;
		zombieRequesterName = displayName?.trim() || null;
		animateTabPanel = true;
		activeTab = 'zombie-requests';
		syncLibrariesTabUrl('zombie-requests', requesterKey);
	}

	function handleZombieRequesterChange(next: string | null) {
		const changed = next !== zombieRequesterKey;
		zombieRequesterKey = next;
		if (!next || changed) {
			zombieRequesterName = null;
		}
		if (effectiveTab === 'zombie-requests') {
			syncLibrariesTabUrl('zombie-requests', next);
		}
	}

	const SORT_OPTIONS: ReadonlyArray<SegmentOption<LibrarySortMode>> = [
		{ value: 'size', label: 'Largest' },
		{ value: 'items', label: 'Most items' },
		{ value: 'name', label: 'A–Z' }
	];

	const VIEW_MODE_OPTIONS: ReadonlyArray<SegmentOption<LibraryViewMode>> = [
		{ value: 'unified', label: 'Unified' },
		{ value: 'by-server', label: 'By server' }
	];

	const STORAGE_PALETTE = ['bg-chart-1', 'bg-chart-2', 'bg-chart-3', 'bg-chart-4', 'bg-fg-muted'] as const;
	const RECENT_LIMIT = 12;
	const RECENT_COLLAPSED_COUNT = 6;

	let selectedServerId = $state<string | null>(null);
	let hideZeroSize = $state(true);
	let sortBy = $state<LibrarySortMode>('size');
	let viewMode = $state<LibraryViewMode>('unified');
	let viewAnnouncement = $state('');
	let dismissOverlapPrompt = $state(false);
	let roiRange = $state<StorageRoiRange>('90d');
	let roiSortField = $state<StorageRoiSortField>('size');
	let roiSortDir = $state<StorageRoiSortDirection>('desc');
	let groupByServer = $state(false);
	let animateGrouping = $state(false);
	let showAllRecent = $state(false);
	let syncing = $state(false);
	let syncNotice = $state<string | null>(null);
	let syncError = $state<string | null>(null);

	const librariesQuery = createMiruQuery<LibraryListResponse>(() => {
		const sid = selectedServerId;
		return {
			key: queryKeys.libraries(sid),
			enabled: !authStore.isUnlinkedUser,
			keepPreviousData: true,
			fallbackError: 'Failed to load library sections',
			fetcher: (signal) =>
				api
					.GET('/api/v1/libraries', {
						...(sid ? { params: { query: { serverId: sid } } } : {}),
						signal
					})
					.then(unwrap)
		};
	});

	const rawBundles = $derived(librariesQuery.data?.bundles ?? []);
	const hasActiveBundles = $derived(selectedServerId === null && rawBundles.length > 0);
	const isUnifiedBundled = $derived(hasActiveBundles && viewMode === 'unified');
	const requestBundledParam = $derived(hasActiveBundles && viewMode === 'by-server' ? false : undefined);

	const suggestionsQuery = createMiruQuery<LibraryBundleSuggestionDto[]>(() => ({
		key: queryKeys.adminLibraryBundleSuggestions(),
		enabled:
			authStore.isAdmin &&
			!authStore.isUnlinkedUser &&
			selectedServerId === null &&
			serversStore.libraryServers.length >= 2 &&
			rawBundles.length === 0 &&
			!dismissOverlapPrompt,
		keepPreviousData: false,
		fetcher: (signal) =>
			api
				.GET('/api/v1/admin/library-bundles/suggestions', { signal })
				.then(unwrap)
				.then((res) => res?.suggestions ?? [])
				.catch(() => [])
	}));

	const overlapSuggestions = $derived(suggestionsQuery.data ?? []);

	const recentQuery = createMiruQuery<RecentMediaItemResponse[]>(() => {
		const sid = selectedServerId;
		const bundled = requestBundledParam;
		return {
			key: queryKeys.librariesRecent(sid, bundled !== false),
			enabled: !authStore.isUnlinkedUser,
			keepPreviousData: true,
			fetcher: (signal) =>
				api
					.GET('/api/v1/libraries/recent', {
						params: {
							query: {
								limit: RECENT_LIMIT,
								...(sid ? { serverId: sid } : {}),
								...(bundled === false ? { bundled: false } : {})
							}
						},
						signal
					})
					.then(unwrap)
					.then((res) => res.items)
		};
	});

	const hygieneQuery = createMiruQuery<LibraryHygieneSummaryResponse>(() => {
		const sid = selectedServerId;
		const bundled = requestBundledParam;
		return {
			key: queryKeys.librariesHygiene(sid, bundled !== false),
			enabled: authStore.isAdmin && !authStore.isUnlinkedUser,
			keepPreviousData: false,
			clearOnError: true,
			fetcher: (signal) =>
				api
					.GET('/api/v1/libraries/hygiene', {
						params: {
							query: {
								...(sid ? { serverId: sid } : {}),
								...(bundled === false ? { bundled: false } : {})
							}
						},
						signal
					})
					.then(unwrap)
		};
	});

	const storageRoiQuery = createMiruQuery<LibraryStorageRoiResponse>(() => {
		const sid = selectedServerId;
		const range = roiRange;
		const bundled = requestBundledParam;
		return {
			key: queryKeys.librariesStorageRoi(range, sid, bundled !== false),
			enabled: authStore.isAdmin && !authStore.isUnlinkedUser,
			keepPreviousData: true,
			fallbackError: 'Failed to load storage ROI report',
			fetcher: (signal) =>
				api
					.GET('/api/v1/libraries/storage-roi', {
						params: {
							query: {
								range,
								...(sid ? { serverId: sid } : {}),
								...(bundled === false ? { bundled: false } : {})
							}
						},
						signal
					})
					.then(unwrap)
		};
	});

	const libraries = $derived(librariesQuery.data?.libraries ?? []);
	const bundledMemberKeys = $derived.by(() => {
		const keys = new Set<string>();
		if (!isUnifiedBundled) return keys;
		for (const bundle of rawBundles) {
			for (const member of bundle.members) {
				keys.add(`${member.serverId}:${member.sectionKey}`);
			}
		}
		return keys;
	});
	const visibleBundles = $derived.by(() => {
		if (!isUnifiedBundled) return [] as LibraryBundleSummaryResponse[];
		return hideZeroSize ? rawBundles.filter((b) => b.totalSizeBytes > 0) : rawBundles;
	});
	const zeroSizeBundlesCount = $derived(
		isUnifiedBundled ? rawBundles.filter((b) => b.totalSizeBytes <= 0).length : 0
	);
	const standaloneLibraries = $derived(
		isUnifiedBundled ? libraries.filter((l) => !bundledMemberKeys.has(libraryKey(l))) : libraries
	);
	const zeroSizeLibraries = $derived(standaloneLibraries.filter((l) => l.totalSizeBytes <= 0));
	const zeroSizeLibraryCount = $derived(zeroSizeLibraries.length + zeroSizeBundlesCount);
	const hiddenZeroSizeKeys = $derived.by(() =>
		hideZeroSize ? new Set(zeroSizeLibraries.map(libraryKey)) : new Set<string>()
	);
	const visibleLibraries = $derived(
		hideZeroSize ? standaloneLibraries.filter((l) => l.totalSizeBytes > 0) : standaloneLibraries
	);
	const visibleCatalogUnitCount = $derived(visibleBundles.length + visibleLibraries.length);
	const hiddenZeroSizeCount = $derived(hideZeroSize ? zeroSizeLibraryCount : 0);
	const recentItems = $derived(recentQuery.data ?? []);
	const rawHygiene = $derived(authStore.isAdmin ? hygieneQuery.data : null);
	const hygiene = $derived.by<LibraryHygieneSummaryResponse | null>(() => {
		if (!rawHygiene || !hideZeroSize) return rawHygiene;
		const sections = rawHygiene.sections.filter(
			(sec) => sec.totalSizeBytes > 0 && !hiddenZeroSizeKeys.has(libraryKey(sec))
		);
		const bundles = (rawHygiene.bundles ?? []).filter((b) => b.totalSizeBytes > 0);
		if (sections.length === rawHygiene.sections.length && bundles.length === (rawHygiene.bundles ?? []).length) {
			return rawHygiene;
		}
		return {
			...rawHygiene,
			sections,
			bundles,
			totalStaleCount:
				sections.reduce((sum, sec) => sum + sec.staleCount, 0) +
				bundles.reduce((sum, b) => sum + b.staleCount, 0),
			totalReclaimableBytes:
				sections.reduce((sum, sec) => sum + sec.reclaimableBytes, 0) +
				bundles.reduce((sum, b) => sum + b.reclaimableBytes, 0),
			neverPlayedCount:
				sections.reduce((sum, sec) => sum + sec.neverPlayedCount, 0) +
				bundles.reduce((sum, b) => sum + b.neverPlayedCount, 0)
		};
	});
	const rawStorageRoi = $derived(authStore.isAdmin ? storageRoiQuery.data : null);
	const storageRoi = $derived(
		rawStorageRoi ? filterLibraryStorageRoi(rawStorageRoi, hideZeroSize, hiddenZeroSizeKeys) : null
	);
	const loadingList = $derived(librariesQuery.loading);
	const loadingHygiene = $derived(authStore.isAdmin && hygieneQuery.loading);
	const loadingStorageRoi = $derived(authStore.isAdmin && storageRoiQuery.fetching);
	const storageRoiError = $derived(authStore.isAdmin ? storageRoiQuery.error : null);
	const sortedRoiRows = $derived.by<StorageRoiRowItem[]>(() =>
		storageRoi
			? sortStorageRoiRows(storageRoi.sections, storageRoi.bundles ?? [], roiSortField, roiSortDir)
			: []
	);
	const overviewActivitySlices = $derived(storageRoi ? buildStorageActivitySlices(storageRoi) : []);
	const ROI_COLUMNS: ReadonlyArray<{
		field: StorageRoiSortField;
		label: string;
		alignRight?: boolean;
		hideOnMobile?: boolean;
	}> = [
		{ field: 'title', label: 'Library' },
		{ field: 'size', label: 'Disk', alignRight: true },
		{ field: 'watch', label: 'Watch Time', alignRight: true, hideOnMobile: true },
		{ field: 'roi', label: 'ROI', alignRight: true },
		{ field: 'active', label: 'Active', alignRight: true, hideOnMobile: true },
		{ field: 'neverPlayed', label: 'Never Played', alignRight: true, hideOnMobile: true }
	];

	function toggleRoiColumnSort(field: StorageRoiSortField) {
		if (roiSortField === field) {
			roiSortDir = roiSortDir === 'desc' ? 'asc' : 'desc';
		} else {
			roiSortField = field;
			roiSortDir = INITIAL_STORAGE_ROI_SORT_DIR[field];
		}
	}
	const hasLoaded = $derived(librariesQuery.hasLoaded);
	const refreshing = $derived(librariesQuery.refreshing);
	const error = $derived(syncError ?? librariesQuery.error);
	const loadedServerId = $derived.by(() => {
		const dk = librariesQuery.dataKey;
		if (!dk || !dk.startsWith('libraries:')) return null;
		const seg = dk.slice('libraries:'.length);
		return seg === 'all' ? null : seg;
	});

	function bundleHref(bundleId: string, tab?: 'hygiene'): string {
		const base = `/libraries/bundles/${encodeURIComponent(bundleId)}`;
		return tab === 'hygiene' ? `${base}?tab=hygiene` : base;
	}

	function handleViewModeChange(next: LibraryViewMode) {
		if (next === viewMode) return;
		animateGrouping = true;
		viewMode = next;
		viewAnnouncement =
			next === 'unified'
				? `Switched to Unified view, deduplicated across ${formatCount(rawBundles.length, 'bundle', 'bundles')}.`
				: 'Switched to By server view showing raw per-server totals.';
	}

	function libraryKey(lib: Pick<LibrarySectionResponse, 'serverId' | 'sectionKey'>): string {
		return `${lib.serverId}:${lib.sectionKey}`;
	}

	function libraryHref(
		lib: Pick<LibrarySectionResponse, 'serverId' | 'sectionKey'>,
		tab?: 'hygiene'
	): string {
		const base = `/libraries/${encodeURIComponent(lib.sectionKey)}`;
		const params = new URLSearchParams();
		const sid = lib.serverId?.trim();
		if (sid) params.set('serverId', sid);
		if (tab === 'hygiene') params.set('tab', 'hygiene');
		const qs = params.toString();
		return qs ? `${base}?${qs}` : base;
	}

	function splitFormattedUnit(formatted: string): { value: string; unit: string } {
		const idx = formatted.indexOf(' ');
		if (idx === -1) return { value: formatted, unit: '' };
		return { value: formatted.slice(0, idx), unit: formatted.slice(idx + 1) };
	}

	function sectionUnit(sectionType: string, count: number): string {
		switch (sectionType.toLowerCase()) {
			case 'movie':
				return pluralize(count, 'movie', 'movies');
			case 'show':
				return pluralize(count, 'show', 'shows');
			case 'artist':
				return pluralize(count, 'artist', 'artists');
			case 'photo':
				return pluralize(count, 'photo', 'photos');
			default:
				return pluralize(count, 'item', 'items');
		}
	}

	function sectionIcon(sectionType: string) {
		switch (sectionType.toLowerCase()) {
			case 'movie':
				return Film;
			case 'show':
				return Tv;
			case 'artist':
				return Disc3;
			case 'photo':
				return Image;
			default:
				return Folder;
		}
	}

	async function triggerSync() {
		if (syncing) return;
		syncing = true;
		syncNotice = null;
		syncError = null;
		try {
			const summary = unwrap(
				await api.POST('/api/v1/libraries/sync', {
					params: {
						query: {
							deep: true,
							...(selectedServerId ? { serverId: selectedServerId } : {})
						}
					}
				})
			);
			syncNotice = `Synced ${formatCount(summary.syncedSections, 'section', 'sections')} (${formatCount(summary.totalItemsSynced, 'item', 'items')})`;
			await invalidateMiruQueries('libraries:');
		} catch (e) {
			syncError = e instanceof MiruApiError ? e.detail : 'Library sync failed';
		} finally {
			syncing = false;
		}
	}

	const libraryCapableServers = $derived(serversStore.libraryServers);
	const configuredLibraryServers = $derived(serversStore.configuredLibraryServers);
	const hasOnlyNonLibraryServers = $derived(
		serversStore.loaded &&
			serversStore.configuredServers.length > 0 &&
			configuredLibraryServers.length === 0
	);
	const selectedServerSupportsLibraries = $derived(
		!selectedServerId || serversStore.supportsLibraries(selectedServerId)
	);
	const canSyncLibraries = $derived(
		(!serversStore.loaded || configuredLibraryServers.length > 0) && selectedServerSupportsLibraries
	);

	$effect(() => {
		if (
			selectedServerId &&
			serversStore.loaded &&
			(!serversStore.byId(selectedServerId) || !serversStore.supportsLibraries(selectedServerId))
		) {
			selectedServerId = null;
		}
	});

	const totalBytes = $derived(
		visibleBundles.reduce((sum, b) => sum + b.totalSizeBytes, 0) +
			visibleLibraries.reduce((sum, l) => sum + l.totalSizeBytes, 0)
	);
	const totalDurationSec = $derived(
		Math.floor(
			(visibleBundles.reduce((sum, b) => sum + b.totalDurationMs, 0) +
				visibleLibraries.reduce((sum, l) => sum + l.totalDurationMs, 0)) /
				1000
		)
	);
	const unsyncedBundleMembersTotal = $derived(
		visibleBundles.reduce((sum, b) => sum + (b.unsyncedMemberCount ?? 0), 0)
	);
	const unmatchedBundleItemsTotal = $derived(
		visibleBundles.reduce((sum, b) => sum + (b.unmatchedItemCount ?? 0), 0)
	);
	const distinctServerCount = $derived.by(() => {
		const ids = new Set<string>();
		for (const lib of visibleLibraries) ids.add(lib.serverId);
		for (const bundle of visibleBundles) {
			for (const member of bundle.members) ids.add(member.serverId);
		}
		return ids.size;
	});
	const canGroupByServer = $derived(!selectedServerId && !hasActiveBundles && distinctServerCount > 1);
	const effectiveGroupByServer = $derived(
		hasActiveBundles ? viewMode === 'by-server' : canGroupByServer && groupByServer
	);

	const latestSync = $derived.by(() => {
		const times = libraries.map((l) => l.lastSyncedAtMs ?? 0).filter((t) => t > 0);
		return times.length > 0 ? Math.max(...times) : null;
	});

	const storageParts = $derived(splitFormattedUnit(formatBytes(totalBytes)));

	const catalogSummary = $derived.by(() => {
		let movies = 0;
		let shows = 0;
		let episodes = 0;
		let artists = 0;
		let albums = 0;
		let tracks = 0;
		let photos = 0;
		let other = 0;
		const itemsForCatalog: Array<{
			sectionType: string;
			itemCount: number;
			childCount: number;
			leafCount: number;
		}> = [...visibleBundles, ...visibleLibraries];
		for (const lib of itemsForCatalog) {
			switch (lib.sectionType.toLowerCase()) {
				case 'movie':
					movies += lib.itemCount;
					break;
				case 'show':
					shows += lib.itemCount;
					episodes += lib.leafCount;
					break;
				case 'artist':
					artists += lib.itemCount;
					albums += lib.childCount;
					tracks += lib.leafCount;
					break;
				case 'photo':
					photos += lib.itemCount;
					break;
				default:
					other += lib.itemCount;
					break;
			}
		}
		const primary: Array<{ count: number; unit: string }> = [];
		if (movies > 0) primary.push({ count: movies, unit: pluralize(movies, 'movie', 'movies') });
		if (shows > 0) primary.push({ count: shows, unit: pluralize(shows, 'show', 'shows') });
		if (artists > 0) primary.push({ count: artists, unit: pluralize(artists, 'artist', 'artists') });
		if (photos > 0) primary.push({ count: photos, unit: pluralize(photos, 'photo', 'photos') });
		if (other > 0) primary.push({ count: other, unit: pluralize(other, 'item', 'items') });

		const secondary: string[] = [];
		if (episodes > 0) secondary.push(formatCount(episodes, 'episode', 'episodes'));
		if (albums > 0) secondary.push(formatCount(albums, 'album', 'albums'));
		if (tracks > 0 && albums === 0) secondary.push(formatCount(tracks, 'track', 'tracks'));
		return { primary, secondary };
	});

	const hygieneBySectionKey = $derived.by(() => {
		const map = new Map<string, SectionHygieneSummaryResponse>();
		if (!hygiene) return map;
		for (const sec of hygiene.sections) {
			map.set(`${sec.serverId}:${sec.sectionKey}`, sec);
		}
		return map;
	});

	const hygieneByBundleId = $derived.by(() => {
		const map = new Map<string, BundleHygieneSummaryResponse>();
		if (!hygiene) return map;
		for (const bundle of hygiene.bundles ?? []) {
			map.set(bundle.bundleId, bundle);
		}
		return map;
	});

	const topHygieneTarget = $derived.by<{ href: string; title: string } | null>(() => {
		if (!hygiene) return null;
		const candidates: Array<{ href: string; title: string; bytes: number }> = [
			...hygiene.sections.map((s) => ({
				href: libraryHref(s, 'hygiene'),
				title: s.title,
				bytes: s.reclaimableBytes
			})),
			...(hygiene.bundles ?? []).map((b) => ({
				href: bundleHref(b.bundleId, 'hygiene'),
				title: b.name,
				bytes: b.reclaimableBytes
			}))
		].sort((a, b) => b.bytes - a.bytes);
		return candidates[0] ?? null;
	});
	const hygieneParts = $derived(splitFormattedUnit(formatBytes(hygiene?.totalReclaimableBytes ?? 0)));

	type LibraryGridCardItem =
		| { kind: 'bundle'; key: string; bundle: LibraryBundleSummaryResponse }
		| { kind: 'section'; key: string; section: LibrarySectionResponse };

	function compareCatalogItems(
		a: { title: string; totalSizeBytes: number; itemCount: number; leafCount: number; tieKey: string },
		b: { title: string; totalSizeBytes: number; itemCount: number; leafCount: number; tieKey: string },
		mode: LibrarySortMode
	): number {
		if (mode === 'size') {
			if (b.totalSizeBytes !== a.totalSizeBytes) return b.totalSizeBytes - a.totalSizeBytes;
			if (b.itemCount !== a.itemCount) return b.itemCount - a.itemCount;
		} else if (mode === 'items') {
			if (b.itemCount !== a.itemCount) return b.itemCount - a.itemCount;
			if (b.leafCount !== a.leafCount) return b.leafCount - a.leafCount;
		}
		const titleCmp = a.title.localeCompare(b.title, undefined, { sensitivity: 'base' });
		if (titleCmp !== 0) return titleCmp;
		return a.tieKey.localeCompare(b.tieKey, undefined, { sensitivity: 'base' });
	}

	const sortedLibraries = $derived.by(() =>
		[...visibleLibraries].sort((a, b) =>
			compareCatalogItems(
				{
					title: a.title,
					totalSizeBytes: a.totalSizeBytes,
					itemCount: a.itemCount,
					leafCount: a.leafCount,
					tieKey: a.serverName ?? a.serverId
				},
				{
					title: b.title,
					totalSizeBytes: b.totalSizeBytes,
					itemCount: b.itemCount,
					leafCount: b.leafCount,
					tieKey: b.serverName ?? b.serverId
				},
				sortBy
			)
		)
	);

	const sortedUnifiedCards = $derived.by<LibraryGridCardItem[]>(() => {
		const cards: LibraryGridCardItem[] = [
			...visibleBundles.map((bundle): LibraryGridCardItem => ({
				kind: 'bundle',
				key: `bundle:${bundle.id}`,
				bundle
			})),
			...visibleLibraries.map((section): LibraryGridCardItem => ({
				kind: 'section',
				key: libraryKey(section),
				section
			}))
		];
		return cards.sort((a, b) => {
			const metaA =
				a.kind === 'bundle'
					? {
							title: a.bundle.name,
							totalSizeBytes: a.bundle.totalSizeBytes,
							itemCount: a.bundle.itemCount,
							leafCount: a.bundle.leafCount,
							tieKey: a.bundle.id
						}
					: {
							title: a.section.title,
							totalSizeBytes: a.section.totalSizeBytes,
							itemCount: a.section.itemCount,
							leafCount: a.section.leafCount,
							tieKey: a.section.serverName ?? a.section.serverId
						};
			const metaB =
				b.kind === 'bundle'
					? {
							title: b.bundle.name,
							totalSizeBytes: b.bundle.totalSizeBytes,
							itemCount: b.bundle.itemCount,
							leafCount: b.bundle.leafCount,
							tieKey: b.bundle.id
						}
					: {
							title: b.section.title,
							totalSizeBytes: b.section.totalSizeBytes,
							itemCount: b.section.itemCount,
							leafCount: b.section.leafCount,
							tieKey: b.section.serverName ?? b.section.serverId
						};
			return compareCatalogItems(metaA, metaB, sortBy);
		});
	});

	// Storage footprint bar segments and per-card bar color mapping (consistent color between bar & card)
	const storageFootprint = $derived.by(() => {
		const colorByKey = new Map<string, string>();
		const sized: Array<{
			key: string;
			title: string;
			serverLabel: string | null;
			sectionType: string;
			itemCount: number;
			totalSizeBytes: number;
		}> = [
			...visibleBundles
				.filter((b) => b.totalSizeBytes > 0)
				.map((b) => ({
					key: `bundle:${b.id}`,
					title: b.name,
					serverLabel: `${b.members.length} servers`,
					sectionType: b.sectionType,
					itemCount: b.itemCount,
					totalSizeBytes: b.totalSizeBytes
				})),
			...visibleLibraries
				.filter((l) => l.totalSizeBytes > 0)
				.map((l) => ({
					key: libraryKey(l),
					title: l.title,
					serverLabel: l.serverName ?? serversStore.byId(l.serverId)?.name ?? l.serverId,
					sectionType: l.sectionType,
					itemCount: l.itemCount,
					totalSizeBytes: l.totalSizeBytes
				}))
		].sort((a, b) => b.totalSizeBytes - a.totalSizeBytes || a.title.localeCompare(b.title));

		if (sized.length === 0 || totalBytes <= 0) {
			return { segments: [] as ShareSegment[], colorByKey };
		}

		const titleCounts = new Map<string, number>();
		for (const item of sized) {
			const norm = item.title.trim().toLowerCase();
			titleCounts.set(norm, (titleCounts.get(norm) ?? 0) + 1);
		}
		const uniqueName = (item: (typeof sized)[number]) => {
			const dup = (titleCounts.get(item.title.trim().toLowerCase()) ?? 0) > 1;
			if (!dup || !item.serverLabel) return item.title;
			return `${item.title} (${item.serverLabel})`;
		};

		const useOtherBucket = sized.length > 5;
		const head = useOtherBucket ? sized.slice(0, 4) : sized;
		const tail = useOtherBucket ? sized.slice(4) : [];

		const segments: ShareSegment[] = head.map((item, idx) => {
			const colorClass = STORAGE_PALETTE[idx % STORAGE_PALETTE.length];
			colorByKey.set(item.key, colorClass);
			const percent = (item.totalSizeBytes / totalBytes) * 100;
			const name = uniqueName(item);
			return {
				name,
				percent,
				colorClass,
				title: `${formatBytes(item.totalSizeBytes)} · ${item.itemCount.toLocaleString()} ${sectionUnit(item.sectionType, item.itemCount)}`
			};
		});

		if (tail.length > 0) {
			const otherBytes = tail.reduce((sum, l) => sum + l.totalSizeBytes, 0);
			const otherPercent = (otherBytes / totalBytes) * 100;
			const otherColor = STORAGE_PALETTE[4];
			for (const item of tail) {
				colorByKey.set(item.key, otherColor);
			}
			segments.push({
				name: 'Other',
				percent: otherPercent,
				colorClass: otherColor,
				title: `${formatBytes(otherBytes)} across ${formatCount(tail.length, 'library', 'libraries')}`,
				items: tail.map((item) => ({
					name: uniqueName(item),
					summary: formatBytes(item.totalSizeBytes)
				}))
			});
		}

		return { segments, colorByKey };
	});

	const groupedByServer = $derived.by(() => {
		const groups = new Map<
			string,
			{
				serverId: string;
				serverName: string | null;
				serverType: string | null;
				totalBytes: number;
				libraries: LibrarySectionResponse[];
			}
		>();
		for (const lib of sortedLibraries) {
			const existing = groups.get(lib.serverId);
			if (existing) {
				existing.libraries.push(lib);
				existing.totalBytes += lib.totalSizeBytes;
			} else {
				const storeServer = serversStore.byId(lib.serverId);
				groups.set(lib.serverId, {
					serverId: lib.serverId,
					serverName: lib.serverName ?? storeServer?.name ?? null,
					serverType: lib.serverType ?? storeServer?.serverType ?? null,
					totalBytes: lib.totalSizeBytes,
					libraries: [lib]
				});
			}
		}
		return [...groups.values()].sort((a, b) => {
			if (sortBy === 'size' && b.totalBytes !== a.totalBytes) return b.totalBytes - a.totalBytes;
			return (a.serverName ?? a.serverId).localeCompare(b.serverName ?? b.serverId, undefined, {
				sensitivity: 'base'
			});
		});
	});

	const visibleRecentItems = $derived.by(() => {
		if (!hideZeroSize || hiddenZeroSizeKeys.size === 0) return recentItems;
		const hiddenSectionKeys = new Set(zeroSizeLibraries.map((l) => l.sectionKey));
		const visibleSectionKeys = new Set(visibleLibraries.map((l) => l.sectionKey));
		return recentItems.filter((item) => {
			const sid = item.serverId?.trim();
			if (sid) {
				return !hiddenZeroSizeKeys.has(`${sid}:${item.sectionKey}`);
			}
			return !(hiddenSectionKeys.has(item.sectionKey) && !visibleSectionKeys.has(item.sectionKey));
		});
	});
	const recentDisplayCards = $derived(groupRecentMediaItems(visibleRecentItems));
	const visibleRecentCards = $derived(
		showAllRecent ? recentDisplayCards : recentDisplayCards.slice(0, RECENT_COLLAPSED_COUNT)
	);
	const selectedServerName = $derived(
		selectedServerId ? (serversStore.byId(selectedServerId)?.name ?? null) : null
	);
</script>

<svelte:head>
	<title>Libraries · Miru</title>
</svelte:head>

{#snippet bundleCard(bundle: LibraryBundleSummaryResponse)}
	{@const Icon = sectionIcon(bundle.sectionType)}
	{@const sharePct = totalBytes > 0 && bundle.totalSizeBytes > 0 ? (bundle.totalSizeBytes / totalBytes) * 100 : 0}
	{@const barColor = storageFootprint.colorByKey.get(`bundle:${bundle.id}`) ?? 'bg-chart-1'}
	{@const bundleHygiene = authStore.isAdmin ? hygieneByBundleId.get(bundle.id) : undefined}
	<a
		href={bundleHref(bundle.id)}
		data-testid="library-bundle-card"
		class="group miru-card-hover flex flex-col gap-3 rounded-xl border border-border bg-surface p-4 text-left shadow-xs hover:border-accent hover:shadow-sm dark:shadow-none dark:hover:shadow-none"
	>
		<div class="flex items-start gap-2.5">
			<div
				class="flex h-8 w-8 shrink-0 items-center justify-center rounded-lg bg-elevated text-fg-secondary transition-colors duration-150 motion-reduce:transition-none group-hover:bg-accent-soft group-hover:text-accent-hi"
				aria-hidden="true"
			>
				<Icon class="h-4 w-4" />
			</div>
			<div class="min-w-0 flex-1">
				<h3 class="flex items-center gap-1.5 truncate font-heading text-base font-semibold text-fg-primary group-hover:text-accent-hi">
					<Layers class="h-3.5 w-3.5 shrink-0 text-accent" aria-hidden="true" />
					<span class="truncate">{bundle.name}</span>
				</h3>
				<div class="mt-1 hidden flex-nowrap items-center gap-1 overflow-hidden sm:flex">
					{#each bundle.members as member (`${member.serverId}:${member.sectionKey}`)}
						<ServerBadge
							serverId={member.serverId}
							serverType={member.serverType}
							serverName={member.serverName}
							compact
						/>
					{/each}
				</div>
				<p class="mt-0.5 font-mono text-xs text-fg-muted tabular-nums sm:hidden">
					{formatCount(bundle.members.length, 'server', 'servers')}
				</p>
			</div>
			<ChevronRight
				aria-hidden="true"
				class="mt-1 h-4 w-4 shrink-0 text-fg-muted transition-[color,transform,translate,scale] duration-150 ease-[var(--ease-out-quart)] motion-reduce:transition-none group-hover:translate-x-0.5 group-hover:text-accent-hi motion-reduce:group-hover:translate-x-0"
			/>
		</div>

		<div class="flex flex-col gap-2">
			<div class="flex items-baseline justify-between gap-2">
				<div class="flex items-baseline gap-1.5 font-mono tabular-nums">
					<span class="text-2xl font-bold tracking-tight text-fg-primary">
						{bundle.itemCount.toLocaleString()}
					</span>
					<span class="text-xs font-medium text-fg-muted">
						{sectionUnit(bundle.sectionType, bundle.itemCount)}
					</span>
				</div>
				<div class="flex items-baseline gap-1.5 text-right font-mono tabular-nums">
					<span class="text-sm font-semibold text-fg-primary">
						{formatBytes(bundle.totalSizeBytes)}
					</span>
					{#if sharePct > 0}
						<span class="text-xs text-fg-muted">
							{formatStatPercent(sharePct, 0)}
						</span>
					{/if}
				</div>
			</div>

			<div aria-hidden="true" class="h-1 w-full overflow-hidden rounded-full bg-subtle">
				<div
					class={cn('h-full w-full origin-left rounded-full transition-transform duration-300 ease-[var(--ease-out-quart)] motion-reduce:transition-none', barColor)}
					style:transform={statBarScale(sharePct)}
				></div>
			</div>
		</div>

		<div class="mt-auto flex flex-wrap items-center justify-between gap-x-2 gap-y-1 border-t border-border pt-2.5 text-xs">
			<p class="min-w-0 truncate text-fg-muted">
				{#if bundle.sectionType === 'show'}
					{formatCount(bundle.childCount, 'season', 'seasons')} · {formatCount(bundle.leafCount, 'episode', 'episodes')}
				{:else if bundle.sectionType === 'artist'}
					{formatCount(bundle.childCount, 'album', 'albums')} · {formatCount(bundle.leafCount, 'track', 'tracks')}
				{:else if bundle.totalDurationMs > 0}
					{formatCatalogDuration(Math.floor(bundle.totalDurationMs / 1000))} runtime
				{:else}
					Deduplicated bundle
				{/if}
			</p>
			{#if bundleHygiene && bundleHygiene.reclaimableBytes > 0}
				<span class="shrink-0 font-mono text-xs text-warning tabular-nums">
					{formatBytes(bundleHygiene.reclaimableBytes)} stale
				</span>
			{:else if (bundle.sectionType === 'show' || bundle.sectionType === 'artist') && bundle.totalDurationMs > 0}
				<span class="shrink-0 font-mono text-xs text-fg-muted tabular-nums">
					{formatCatalogDuration(Math.floor(bundle.totalDurationMs / 1000))} runtime
				</span>
			{/if}
		</div>
	</a>
{/snippet}

{#snippet sectionCard(lib: LibrarySectionResponse, hideServerBadge: boolean)}
	{@const Icon = sectionIcon(lib.sectionType)}
	{@const sharePct = totalBytes > 0 && lib.totalSizeBytes > 0 ? (lib.totalSizeBytes / totalBytes) * 100 : 0}
	{@const barColor = storageFootprint.colorByKey.get(libraryKey(lib)) ?? 'bg-chart-1'}
	{@const secHygiene = authStore.isAdmin ? hygieneBySectionKey.get(libraryKey(lib)) : undefined}
	{@const showBadge = (!hideServerBadge && serversStore.hasMultipleServers) || serversStore.isDisconnected(lib.serverId)}
	<a
		href={libraryHref(lib)}
		class="group miru-card-hover flex flex-col gap-3 rounded-xl border border-border bg-surface p-4 text-left shadow-xs hover:border-accent hover:shadow-sm dark:shadow-none dark:hover:shadow-none"
	>
		<div class="flex items-start gap-2.5">
			<div
				class="flex h-8 w-8 shrink-0 items-center justify-center rounded-lg bg-elevated text-fg-secondary transition-colors duration-150 motion-reduce:transition-none group-hover:bg-accent-soft group-hover:text-accent-hi"
				aria-hidden="true"
			>
				<Icon class="h-4 w-4" />
			</div>
			<div class="min-w-0 flex-1">
				<h3 class="truncate font-heading text-base font-semibold text-fg-primary group-hover:text-accent-hi">
					{lib.title}
				</h3>
				{#if showBadge}
					<div class="mt-1 flex flex-wrap items-center gap-1.5">
						<ServerBadge
							serverId={lib.serverId}
							serverType={lib.serverType}
							serverName={lib.serverName}
						/>
					</div>
				{/if}
			</div>
			<ChevronRight
				aria-hidden="true"
				class="mt-1 h-4 w-4 shrink-0 text-fg-muted transition-[color,transform,translate,scale] duration-150 ease-[var(--ease-out-quart)] motion-reduce:transition-none group-hover:translate-x-0.5 group-hover:text-accent-hi motion-reduce:group-hover:translate-x-0"
			/>
		</div>

		<div class="flex flex-col gap-2">
			<div class="flex items-baseline justify-between gap-2">
				<div class="flex items-baseline gap-1.5 font-mono tabular-nums">
					<span class="text-2xl font-bold tracking-tight text-fg-primary">
						{lib.itemCount.toLocaleString()}
					</span>
					<span class="text-xs font-medium text-fg-muted">
						{sectionUnit(lib.sectionType, lib.itemCount)}
					</span>
				</div>
				<div class="flex items-baseline gap-1.5 text-right font-mono tabular-nums">
					<span class="text-sm font-semibold text-fg-primary">
						{formatBytes(lib.totalSizeBytes)}
					</span>
					{#if sharePct > 0}
						<span class="text-xs text-fg-muted">
							{formatStatPercent(sharePct, 0)}
						</span>
					{/if}
				</div>
			</div>

			<div aria-hidden="true" class="h-1 w-full overflow-hidden rounded-full bg-subtle">
				<div
					class={cn('h-full w-full origin-left rounded-full transition-transform duration-300 ease-[var(--ease-out-quart)] motion-reduce:transition-none', barColor)}
					style:transform={statBarScale(sharePct)}
				></div>
			</div>
		</div>

		<div class="mt-auto flex flex-wrap items-center justify-between gap-x-2 gap-y-1 border-t border-border pt-2.5 text-xs">
			<p class="min-w-0 truncate text-fg-muted">
				{#if lib.sectionType === 'show'}
					{formatCount(lib.childCount, 'season', 'seasons')} · {formatCount(lib.leafCount, 'episode', 'episodes')}
				{:else if lib.sectionType === 'artist'}
					{formatCount(lib.childCount, 'album', 'albums')} · {formatCount(lib.leafCount, 'track', 'tracks')}
				{:else if lib.totalDurationMs > 0}
					{formatCatalogDuration(Math.floor(lib.totalDurationMs / 1000))} runtime
				{:else}
					Synced section
				{/if}
			</p>
			{#if secHygiene && secHygiene.reclaimableBytes > 0}
				<span class="shrink-0 font-mono text-xs text-warning tabular-nums">
					{formatBytes(secHygiene.reclaimableBytes)} stale
				</span>
			{:else if (lib.sectionType === 'show' || lib.sectionType === 'artist') && lib.totalDurationMs > 0}
				<span class="shrink-0 font-mono text-xs text-fg-muted tabular-nums">
					{formatCatalogDuration(Math.floor(lib.totalDurationMs / 1000))} runtime
				</span>
			{/if}
		</div>
	</a>
{/snippet}

<div class="flex flex-col gap-5">
	<span class="sr-only" aria-live="polite">{viewAnnouncement}</span>
	<PageHeader
		title="Libraries"
		subtitle={hasLoaded
			? visibleCatalogUnitCount === 0 && hiddenZeroSizeCount > 0
				? `0 sections shown · ${formatCount(hiddenZeroSizeCount, '0 B section', '0 B sections')} hidden`
				: isUnifiedBundled
					? `${formatCount(visibleBundles.length, 'bundle', 'bundles')}${visibleLibraries.length > 0 ? ` · ${formatCount(visibleLibraries.length, 'standalone section', 'standalone sections')}` : ''}${totalBytes > 0 ? ` · ${formatBytes(totalBytes)} deduplicated` : ''}`
					: distinctServerCount > 1
						? `${formatCount(visibleLibraries.length, 'section', 'sections')} across ${formatCount(distinctServerCount, 'server', 'servers')}`
						: `${formatCount(visibleLibraries.length, 'section', 'sections')} · ${formatBytes(totalBytes)} total storage`
			: 'Synced library sections & storage overview'}
	>
		{#snippet actions()}
			{#if latestSync}
				<span class="hidden text-xs text-fg-muted sm:inline">
					Last synced <Timestamp at={latestSync} />
				</span>
			{/if}
			{#if authStore.isAdmin}
				<a
					href="/admin#servers"
					class={buttonVariants({ variant: 'outline', size: 'md' })}
				>
					<SlidersHorizontal aria-hidden="true" class="h-3.5 w-3.5" />
					Manage Libraries
				</a>
				<Button
					variant="primary"
					size="md"
					disabled={syncing || !canSyncLibraries}
					title={!canSyncLibraries
						? 'Connected media servers do not support library syncing'
						: undefined}
					onclick={triggerSync}
				>
					<RefreshCw aria-hidden="true" class={cn('h-3.5 w-3.5', syncing && 'animate-spin motion-reduce:animate-none')} />
					{syncing ? 'Syncing…' : 'Sync Libraries'}
				</Button>
			{/if}
		{/snippet}
	</PageHeader>

	{#snippet hideZeroSizeToggle()}
		<div
			class="inline-flex min-h-9 items-center gap-2.5 rounded-lg border border-border bg-surface px-3 py-1.5 text-xs text-fg-secondary shadow-xs transition-colors hover:border-border-strong motion-reduce:transition-none dark:shadow-none"
		>
			<Switch id="libraries-hide-zero-size-switch" bind:checked={hideZeroSize} />
			<label
				for="libraries-hide-zero-size-switch"
				class="cursor-pointer select-none font-heading font-medium text-fg-primary"
			>
				Hide 0 B libraries
			</label>
			{#if zeroSizeLibraryCount > 0}
				<span
					aria-hidden="true"
					class={cn(
						'font-mono text-xs tabular-nums',
						hideZeroSize ? 'font-semibold text-accent-hi' : 'text-fg-muted'
					)}
				>
					({zeroSizeLibraryCount})
				</span>
			{/if}
		</div>
	{/snippet}

	{#if showZombieRequestsTab && !authStore.isUnlinkedUser && libraryCapableServers.length <= 1}
		<div class="flex flex-wrap items-center justify-between gap-3">
			<SegmentedControl
				options={LIBRARIES_TAB_OPTIONS}
				value={effectiveTab}
				onchange={selectLibrariesTab}
				label="Libraries section view"
				role="tablist"
				idPrefix="libraries-view"
			/>
			{#if effectiveTab === 'overview' && hasLoaded && libraries.length > 0}
				{@render hideZeroSizeToggle()}
			{/if}
		</div>
	{:else}
		{#if showZombieRequestsTab && !authStore.isUnlinkedUser}
			<div class="flex flex-wrap items-center justify-between gap-3">
				<SegmentedControl
					options={LIBRARIES_TAB_OPTIONS}
					value={effectiveTab}
					onchange={selectLibrariesTab}
					label="Libraries section view"
					role="tablist"
					idPrefix="libraries-view"
				/>
			</div>
		{/if}

		{#if libraryCapableServers.length > 1 || (effectiveTab === 'overview' && !authStore.isUnlinkedUser && hasLoaded && libraries.length > 0)}
			<div class="flex flex-wrap items-center justify-between gap-3">
				<div class="flex flex-wrap items-center gap-2.5">
					<ServerFilterBar
						{selectedServerId}
						servers={libraryCapableServers}
						onchange={(serverId) => {
							if (serverId === selectedServerId) return;
							selectedServerId = serverId;
							showAllRecent = false;
							syncError = null;
						}}
					/>
					{#if effectiveTab === 'overview' && hasActiveBundles}
						<SegmentedControl
							options={VIEW_MODE_OPTIONS}
							value={viewMode}
							onchange={handleViewModeChange}
							label="Library totals view mode"
						/>
					{/if}
				</div>
				{#if effectiveTab === 'overview' && !authStore.isUnlinkedUser && hasLoaded && libraries.length > 0}
					{@render hideZeroSizeToggle()}
				{/if}
			</div>
		{/if}
	{/if}

	{#if authStore.isAdmin && serversStore.loaded && serversStore.configuredServers.length === 0}
		<div class="flex flex-wrap items-center justify-between gap-3 rounded-xl border border-accent/40 bg-accent-soft/50 px-4 py-3 text-xs">
			<div class="flex items-center gap-2.5">
				<Server class="h-4 w-4 shrink-0 text-accent-hi" />
				<div>
					<p class="font-heading font-semibold text-fg-primary">No media server connected</p>
					<p class="text-fg-secondary">Connect a media server in Admin before syncing library sections.</p>
				</div>
			</div>
			<a
				href="/admin"
				class={buttonVariants({ variant: 'primary', size: 'sm' })}
			>
				<Link2 class="h-3.5 w-3.5" />
				Connect in Admin
			</a>
		</div>
	{/if}

	{#if effectiveTab === 'overview' && authStore.isAdmin && !dismissOverlapPrompt && overlapSuggestions.length > 0 && selectedServerId === null && rawBundles.length === 0}
		<div
			data-testid="bundle-overlap-prompt"
			class="flex flex-wrap items-center justify-between gap-3 rounded-xl border border-border bg-surface px-4 py-2.5 text-xs"
		>
			<div class="flex min-w-0 flex-1 items-center gap-2 text-fg-secondary">
				<Sparkles class="h-3.5 w-3.5 shrink-0 text-accent" aria-hidden="true" />
				<span class="text-pretty">
					Detected {formatCount(overlapSuggestions.length, 'overlapping library group', 'overlapping library groups')} across your servers. Bundle them to deduplicate Storage ROI and totals.
				</span>
			</div>
			<div class="flex shrink-0 items-center gap-2">
				<a
					href="/admin?manage=bundles#servers"
					class="font-heading text-xs font-semibold text-accent-hi hover:underline"
				>
					Review in Admin
				</a>
				<button
					type="button"
					aria-label="Dismiss overlap suggestion"
					onclick={() => (dismissOverlapPrompt = true)}
					class="inline-flex h-7 w-7 cursor-pointer items-center justify-center rounded-md text-fg-muted transition-colors hover:bg-elevated hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
				>
					<X class="h-3.5 w-3.5" aria-hidden="true" />
				</button>
			</div>
		</div>
	{/if}

	{#if syncNotice}
		<div role="status" class="animate-fade-up rounded-xl border border-success/50 bg-success-soft px-4 py-2.5 text-xs text-success">
			{syncNotice}
		</div>
	{/if}

	{#if error}
		<div role="alert" class="rounded-xl border border-danger/50 bg-danger-soft px-4 py-3 text-xs text-danger">
			{error}
		</div>
	{/if}

	{#if authStore.isUnlinkedUser}
		<UnlinkedUserEmptyState context="shared libraries" />
	{:else if effectiveTab === 'request-funnel'}
		<div
			role="tabpanel"
			id="libraries-view-panel-request-funnel"
			aria-labelledby="libraries-view-tab-request-funnel"
			class={cn(animateTabPanel && 'animate-panel-in')}
		>
			{#if requestFunnelPanel.Component}
				{@const RequestFunnelPanel = requestFunnelPanel.Component}
				<RequestFunnelPanel
					serverId={selectedServerId}
					onInspectZombieRequester={inspectZombieRequesterFromFunnel}
				/>
			{:else if requestFunnelPanel.error}
				<LazyLoadFallback
					variant="panel"
					label="Request Funnel"
					error={requestFunnelPanel.error}
					onretry={() => void requestFunnelPanel.retry()}
				/>
			{:else}
				<div
					role="status"
					aria-busy="true"
					class="flex flex-col gap-3 rounded-xl border border-border bg-surface p-4 sm:p-5"
				>
					<span class="sr-only">Loading Request Funnel…</span>
					<Skeleton class="h-4 w-40" />
					<Skeleton tone="muted" class="h-3.5 w-full max-w-md" />
					<div class="grid grid-cols-2 gap-3 pt-1 lg:grid-cols-4">
						<Skeleton class="h-20 w-full rounded-lg" />
						<Skeleton class="h-20 w-full rounded-lg" />
						<Skeleton class="h-20 w-full rounded-lg" />
						<Skeleton class="h-20 w-full rounded-lg" />
					</div>
				</div>
			{/if}
		</div>
	{:else if effectiveTab === 'zombie-requests'}
		<div
			role="tabpanel"
			id="libraries-view-panel-zombie-requests"
			aria-labelledby="libraries-view-tab-zombie-requests"
			class={cn(animateTabPanel && 'animate-panel-in')}
		>
			{#if zombieRequestsPanel.Component}
				{@const ZombieRequestsPanel = zombieRequestsPanel.Component}
				<ZombieRequestsPanel
					serverId={selectedServerId}
					initialRequesterKey={zombieRequesterKey}
					initialRequesterName={zombieRequesterName}
					onRequesterChange={handleZombieRequesterChange}
				/>
			{:else if zombieRequestsPanel.error}
				<LazyLoadFallback
					variant="panel"
					label="Zombie Requests"
					error={zombieRequestsPanel.error}
					onretry={() => void zombieRequestsPanel.retry()}
				/>
			{:else}
				<div
					role="status"
					aria-busy="true"
					class="flex flex-col gap-3 rounded-xl border border-border bg-surface p-4 sm:p-5"
				>
					<span class="sr-only">Loading Zombie Requests…</span>
					<Skeleton class="h-4 w-40" />
					<Skeleton tone="muted" class="h-3.5 w-full max-w-md" />
					<Skeleton class="h-24 w-full rounded-lg" />
				</div>
			{/if}
		</div>
	{:else}
		<div
			role={showZombieRequestsTab ? 'tabpanel' : undefined}
			id={showZombieRequestsTab ? 'libraries-view-panel-overview' : undefined}
			aria-labelledby={showZombieRequestsTab ? 'libraries-view-tab-overview' : undefined}
			class={cn('flex flex-col gap-5', animateTabPanel && 'animate-panel-in')}
		>
	{#if loadingList && !hasLoaded}
		<div role="status" aria-busy="true" class="flex flex-col gap-5">
			<span class="sr-only">Loading library sections…</span>
			<div class="overflow-hidden rounded-xl border border-border bg-surface">
				<div class="grid grid-cols-1 divide-y divide-border md:grid-cols-3 md:divide-x md:divide-y-0">
					{#each [0, 1, 2] as idx (idx)}
						<div class="flex flex-col gap-2.5 px-4 py-3.5">
							<Skeleton class="h-3.5 w-24" />
							<Skeleton class="h-7 w-32" />
							<Skeleton tone="muted" class="h-3.5 w-40" />
						</div>
					{/each}
				</div>
				<div class="flex flex-col gap-2 border-t border-border px-4 py-3">
					<Skeleton class="h-3.5 w-28" />
					<Skeleton rounded="full" class="h-2 w-full" />
				</div>
			</div>
			<div class="grid grid-cols-1 gap-3 sm:grid-cols-2 lg:grid-cols-3 lg:gap-4">
				{#each [0, 1, 2] as idx (idx)}
					<div class="flex flex-col gap-3 rounded-xl border border-border bg-surface p-4">
						<div class="flex items-center gap-2.5">
							<Skeleton rounded="lg" class="h-8 w-8" />
							<Skeleton class="h-4 w-32" />
						</div>
						<div class="flex items-baseline justify-between">
							<Skeleton class="h-7 w-24" />
							<Skeleton tone="muted" class="h-4 w-16" />
						</div>
						<Skeleton rounded="full" class="h-1 w-full" />
						<Skeleton tone="muted" class="mt-1 h-3.5 w-40" />
					</div>
				{/each}
			</div>
		</div>
	{:else if !error && libraries.length === 0}
		<div class={cn('transition-opacity duration-150', refreshing && 'opacity-65')}>
			{#if loadedServerId}
				<EmptyState
					title="No library sections on this server"
					description="No synced libraries belong to the selected server."
					action={{
						label: 'Show all servers',
						onclick: () => {
							selectedServerId = null;
							syncError = null;
						}
					}}
				/>
			{:else if authStore.isAdmin && hasOnlyNonLibraryServers}
				<EmptyState
					title="Libraries not supported by connected servers"
					description="Your connected media servers do not expose browseable libraries to sync."
				/>
			{:else if authStore.isAdmin}
				<EmptyState
					title="No library sections yet"
					description="Miru lists a server's libraries after it syncs them."
					action={{
						label: syncing ? 'Syncing…' : 'Sync Libraries',
						onclick: triggerSync,
						disabled: syncing || !canSyncLibraries
					}}
				/>
			{:else}
				<EmptyState
					title="No libraries shared with your account"
					description="Ask the server's admin to share a library with you. It appears here after Miru's next sync."
				/>
			{/if}
		</div>
	{:else if libraries.length > 0 && visibleCatalogUnitCount === 0}
		<div class={cn('transition-opacity duration-150', refreshing && 'opacity-65')}>
			<EmptyState
				title="All libraries have 0 B size"
				description={`${formatCount(libraries.length, 'library section is', 'library sections are')} hidden because their synced size is 0 B. Turn off the filter or run a deep sync to populate file sizes.`}
				action={{
					label: 'Show 0 B libraries',
					onclick: () => (hideZeroSize = false)
				}}
			/>
		</div>
	{:else if visibleCatalogUnitCount > 0}
		<div class={cn('flex flex-col gap-5 transition-opacity duration-150', refreshing && 'opacity-65')}>
			<!-- Library Overview Hero Card -->
			<section
				use:smoothResize
				aria-label="Library overview"
				class="overflow-hidden rounded-xl border border-border bg-surface shadow-xs dark:shadow-none"
			>
				<div class="grid grid-cols-1 divide-y divide-border md:grid-cols-3 md:divide-x md:divide-y-0">
					<!-- Total Storage -->
					<div class="flex flex-col gap-2 px-3.5 py-3 sm:px-4 sm:py-3.5">
						<span class="inline-flex items-center gap-1.5 font-heading text-xs font-semibold text-fg-secondary">
							<HardDrive class="h-3.5 w-3.5 shrink-0 text-fg-muted" aria-hidden="true" />
							Total Storage
						</span>
						<p class="font-mono leading-none tabular-nums">
							<span class="text-2xl font-bold tracking-tight text-fg-primary sm:text-[1.625rem]">
								{storageParts.value}
							</span>{#if storageParts.unit}{' '}<span class="text-xs font-semibold text-fg-secondary sm:text-sm">
								{storageParts.unit}
							</span>{/if}
						</p>
						<p class="mt-auto pt-0.5 text-xs text-fg-muted" data-testid="storage-provenance">
							{#if isUnifiedBundled}
								Deduplicated across {formatCount(visibleBundles.length, 'bundle', 'bundles')}{#if unsyncedBundleMembersTotal > 0}{' '}· {formatCount(unsyncedBundleMembersTotal, 'server unsynced', 'servers unsynced')}{/if}{#if unmatchedBundleItemsTotal > 0}{' '}· {unmatchedBundleItemsTotal.toLocaleString()} unmatched{/if}
							{:else if hasActiveBundles && viewMode === 'by-server'}
								Raw per-server totals · shared files counted per server
							{:else}
								Across {formatCount(visibleLibraries.length, 'section', 'sections')}{#if distinctServerCount > 1}{' '}· {formatCount(distinctServerCount, 'server', 'servers')}{/if}
							{/if}
						</p>
					</div>

					<!-- Catalog (typed counts, never mixing incompatible units) -->
					<div class="flex flex-col gap-2 px-3.5 py-3 sm:px-4 sm:py-3.5">
						<span class="inline-flex items-center gap-1.5 font-heading text-xs font-semibold text-fg-secondary">
							<Layers class="h-3.5 w-3.5 shrink-0 text-fg-muted" aria-hidden="true" />
							Catalog
						</span>
						<div class="flex flex-wrap items-baseline gap-x-3.5 gap-y-1 font-mono leading-none tabular-nums">
							{#if catalogSummary.primary.length > 0}
								{#each catalogSummary.primary as entry (entry.unit)}
									<span class="whitespace-nowrap">
										<span class="text-xl font-bold tracking-tight text-fg-primary sm:text-2xl">
											{entry.count.toLocaleString()}
										</span>{' '}<span class="text-xs font-medium text-fg-muted">{entry.unit}</span>
									</span>
								{/each}
							{:else}
								<span class="text-2xl font-bold tracking-tight text-fg-primary">0</span>
							{/if}
						</div>
						<p class="mt-auto pt-0.5 text-xs text-fg-muted">
							{#if authStore.isAdmin}
								{#if catalogSummary.secondary.length > 0 && totalDurationSec > 0}
									{catalogSummary.secondary.join(' · ')} · {formatCatalogDuration(totalDurationSec)} runtime
								{:else if catalogSummary.secondary.length > 0}
									{catalogSummary.secondary.join(' · ')}
								{:else if totalDurationSec > 0}
									{formatCatalogDuration(totalDurationSec)} total runtime
								{:else}
									Run a deep sync for duration totals
								{/if}
							{:else if catalogSummary.secondary.length > 0}
								{catalogSummary.secondary.join(' · ')}
							{:else}
								Synced across shared libraries
							{/if}
						</p>
					</div>

					<!-- Storage Hygiene (Admin) or Total Runtime (Viewer) -->
					{#if authStore.isAdmin}
						<div class="flex flex-col gap-2 px-3.5 py-3 sm:px-4 sm:py-3.5">
							<div class="flex items-center justify-between gap-2">
								<span class="inline-flex items-center gap-1.5 font-heading text-xs font-semibold text-fg-secondary">
									<Archive class="h-3.5 w-3.5 shrink-0 text-fg-muted" aria-hidden="true" />
									Storage Hygiene
								</span>
								<span class="font-mono text-xs text-fg-muted tabular-nums">Unwatched ≥ 180d</span>
							</div>

							{#if loadingHygiene && !hygiene}
								<Skeleton class="h-7 w-28" />
								<Skeleton tone="muted" class="mt-auto h-3.5 w-36" />
							{:else if hygiene && hygiene.totalStaleCount > 0}
								<p class="font-mono leading-none tabular-nums">
									<span class="text-2xl font-bold tracking-tight text-fg-primary sm:text-[1.625rem]">
										{hygieneParts.value}
									</span>{#if hygieneParts.unit}{' '}<span class="text-xs font-semibold text-fg-secondary sm:text-sm">
										{hygieneParts.unit}
									</span>{/if}
								</p>
								<div class="mt-auto flex items-center justify-between gap-2 pt-0.5 text-xs">
									<span class="text-fg-muted">
										{formatCount(hygiene.totalStaleCount, 'stale item', 'stale items')}
									</span>
									{#if topHygieneTarget}
										<a
											href={topHygieneTarget.href}
											title={`Inspect stale media in ${topHygieneTarget.title}`}
											class="inline-flex min-h-6 shrink-0 items-center gap-0.5 rounded-sm font-heading text-xs font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
										>
											Inspect<ChevronRight class="h-3.5 w-3.5" aria-hidden="true" />
										</a>
									{/if}
								</div>
							{:else}
								<p class="font-heading text-lg font-semibold leading-tight text-success">
									All clear
								</p>
								<p class="mt-auto pt-0.5 text-xs text-fg-muted">
									{totalBytes > 0
										? 'No unwatched media past 180 days'
										: 'Run a deep sync to analyze stale media'}
								</p>
							{/if}
						</div>
					{:else}
						<div class="flex flex-col gap-2 px-3.5 py-3 sm:px-4 sm:py-3.5">
							<span class="inline-flex items-center gap-1.5 font-heading text-xs font-semibold text-fg-secondary">
								<Clock class="h-3.5 w-3.5 shrink-0 text-fg-muted" aria-hidden="true" />
								Total Runtime
							</span>
							<p class="font-mono text-2xl font-bold leading-none tracking-tight text-fg-primary tabular-nums sm:text-[1.625rem]">
								{formatCatalogDuration(totalDurationSec)}
							</p>
							<p class="mt-auto pt-0.5 text-xs text-fg-muted">
								Across {formatCount(visibleLibraries.length, 'shared section', 'shared sections')}
							</p>
						</div>
					{/if}
				</div>

				{#if storageFootprint.segments.length > 0}
					<div class="flex flex-col gap-2 border-t border-border px-3.5 py-3 sm:px-4">
						<span class="font-heading text-xs font-semibold text-fg-secondary">
							Storage Footprint
						</span>
						<SegmentedBar segments={storageFootprint.segments} />
					</div>
				{/if}
			</section>

			<!-- Section Cards Header + Sort / Grouping Controls -->
			<div use:smoothResize class="flex flex-col gap-3">
				<div class={cn('flex flex-wrap items-center justify-between gap-2', visibleCatalogUnitCount <= 1 && !canGroupByServer && 'sr-only')}>
					<h2 class="font-heading text-sm font-semibold text-fg-primary">
						{isUnifiedBundled ? 'Libraries & Bundles' : 'Sections'}
					</h2>
					{#if visibleCatalogUnitCount > 1 || canGroupByServer}
						<div class="flex flex-wrap items-center gap-2">
							{#if canGroupByServer}
								<button
									type="button"
									aria-pressed={groupByServer}
									onclick={() => {
										animateGrouping = true;
										groupByServer = !groupByServer;
									}}
									class={cn(
										'inline-flex min-h-[38px] sm:min-h-[34px] cursor-pointer items-center gap-1.5 rounded-lg border px-2.5 font-heading text-xs font-medium transition-colors',
										groupByServer
											? 'border-accent/60 bg-accent-soft font-semibold text-accent-hi'
											: 'border-border bg-surface text-fg-secondary hover:border-border-strong hover:text-fg-primary'
									)}
								>
									<Server class="h-3.5 w-3.5 shrink-0" aria-hidden="true" />
									By server
								</button>
							{/if}
							{#if visibleCatalogUnitCount > 1}
								<SegmentedControl
									options={SORT_OPTIONS}
									value={sortBy}
									onchange={(next) => (sortBy = next)}
									label="Sort library sections"
								/>
							{/if}
						</div>
					{/if}
				</div>

				{#if effectiveGroupByServer}
					<div class={cn('flex flex-col gap-5', animateGrouping && 'animate-panel-in')}>
						{#each groupedByServer as group (group.serverId)}
							<section aria-label={group.serverName ?? group.serverId} class="flex flex-col gap-2.5">
								<div class="flex flex-wrap items-center justify-between gap-2">
									<div class="flex items-center gap-2">
										<ServerBadge
											serverId={group.serverId}
											serverType={group.serverType}
											serverName={group.serverName}
										/>
									</div>
									<span class="font-mono text-xs text-fg-muted tabular-nums">
										{formatCount(group.libraries.length, 'section', 'sections')} · {formatBytes(group.totalBytes)}
									</span>
								</div>
								<div class="grid grid-cols-1 gap-3 sm:grid-cols-2 lg:grid-cols-3 lg:gap-4">
									{#each group.libraries as lib (libraryKey(lib))}
										{@render sectionCard(lib, true)}
									{/each}
								</div>
							</section>
						{/each}
					</div>
				{:else if isUnifiedBundled}
					<section
						aria-label="Library bundles and sections"
						class={cn('grid grid-cols-1 gap-3 sm:grid-cols-2 lg:grid-cols-3 lg:gap-4', animateGrouping && 'animate-panel-in')}
					>
						{#each sortedUnifiedCards as card (card.key)}
							{#if card.kind === 'bundle'}
								{@render bundleCard(card.bundle)}
							{:else}
								{@render sectionCard(card.section, false)}
							{/if}
						{/each}
					</section>
				{:else}
					<section
						aria-label="Library sections"
						class={cn('grid grid-cols-1 gap-3 sm:grid-cols-2 lg:grid-cols-3 lg:gap-4', animateGrouping && 'animate-panel-in')}
					>
						{#each sortedLibraries as lib (libraryKey(lib))}
							{@render sectionCard(lib, false)}
						{/each}
					</section>
				{/if}
			</div>

			<!-- Admin-Only Storage ROI Overview -->
			{#if authStore.isAdmin}
				<section
					use:smoothResize
					aria-label="Storage ROI"
					class="overflow-hidden rounded-xl border border-border bg-surface shadow-xs dark:shadow-none"
				>
					<div class="flex flex-col gap-3 border-b border-border px-4 py-3.5 sm:flex-row sm:items-center sm:justify-between">
						<div class="min-w-0">
							<h2 class="font-heading text-sm font-semibold text-fg-primary">
								Storage ROI
							</h2>
							<p class="text-xs text-fg-muted text-pretty">
								Disk footprint vs. watch hours across libraries · {formatStorageRoiWindowLabel(roiRange)}
							</p>
						</div>
						<SegmentedControl
							options={STORAGE_ROI_RANGE_OPTIONS}
							value={roiRange}
							onchange={(next) => (roiRange = next)}
							label="Storage ROI watch window"
							mono
						/>
					</div>

					{#if storageRoiError}
						<div class="p-4">
							<div role="alert" class="rounded-lg border border-danger/50 bg-danger-soft px-3.5 py-2.5 text-xs text-danger">
								{storageRoiError}
							</div>
						</div>
					{:else if loadingStorageRoi && !storageRoi}
						<div role="status" aria-busy="true" class="grid grid-cols-1 divide-y divide-border md:grid-cols-3 md:divide-x md:divide-y-0">
							<span class="sr-only">Loading storage ROI…</span>
							{#each [0, 1, 2] as idx (idx)}
								<div class="flex flex-col gap-2 px-4 py-3.5">
									<Skeleton class="h-3.5 w-24" />
									<Skeleton class="h-7 w-28" />
									<Skeleton class="h-3.5 w-36" />
								</div>
							{/each}
						</div>
					{:else if storageRoi}
						<div class={cn('flex flex-col transition-opacity duration-150', loadingStorageRoi && 'opacity-65')}>
							<div class="grid grid-cols-1 divide-y divide-border md:grid-cols-3 md:divide-x md:divide-y-0">
								<div class="flex flex-col gap-1.5 px-4 py-3.5">
									<span class="font-heading text-xs font-semibold text-fg-secondary">
										Watch Efficiency
									</span>
									<p class="font-mono text-2xl font-bold leading-none tracking-tight text-fg-primary tabular-nums">
										{formatWatchHoursPerTiB(storageRoi.watchHoursPerTiB)}
									</p>
									<p class="mt-auto pt-0.5 text-xs text-fg-muted">
										{storageRoi.totalSizeBytes > 0
											? `${formatBytes(storageRoi.totalSizeBytes)} across ${formatCount(storageRoi.itemCount, 'item', 'items')}`
											: 'Run a deep sync to populate file sizes'}
									</p>
								</div>
								<div class="flex flex-col gap-1.5 px-4 py-3.5">
									<span class="font-heading text-xs font-semibold text-fg-secondary">
										Active Storage
									</span>
									<p class="font-mono text-2xl font-bold leading-none tracking-tight text-fg-primary tabular-nums">
										{formatRoiActivePercent(storageRoi.activePercent)}
									</p>
									{#if overviewActivitySlices.length > 0}
										<div
											aria-hidden="true"
											class="flex h-1.5 w-full gap-0.5 overflow-hidden rounded-full bg-subtle"
										>
											{#each overviewActivitySlices as slice (slice.key)}
												<div
													class={cn(
														'h-full rounded-full transition-[width] duration-300 ease-[var(--ease-out-quart)] motion-reduce:transition-none',
														slice.colorClass,
														slice.percent > 0 && 'min-w-0.5'
													)}
													style:width={statBarWidth(slice.percent)}
													title={`${slice.label}: ${formatBytes(slice.bytes)} (${formatStatPercent(slice.percent, 1)})`}
												></div>
											{/each}
										</div>
									{/if}
									<p class="mt-auto pt-0.5 text-xs text-fg-muted">
										{formatStorageActivitySubtitle(storageRoi)}
									</p>
								</div>
								<div class="flex flex-col gap-1.5 px-4 py-3.5">
									<span class="font-heading text-xs font-semibold text-fg-secondary">
										Watch Time
									</span>
									<p class="font-mono text-2xl font-bold leading-none tracking-tight text-fg-primary tabular-nums">
										{formatRoiWatchTime(storageRoi.watchDurationSec)}
									</p>
									<p class="mt-auto pt-0.5 text-xs text-fg-muted">
										{storageRoi.playCount > 0
											? `${formatCount(storageRoi.playCount, 'play', 'plays')} in ${formatStorageRoiWindowLabel(storageRoi.range).toLowerCase()}`
											: `No plays recorded in ${formatStorageRoiWindowLabel(storageRoi.range).toLowerCase()}`}
									</p>
								</div>
							</div>

							{#if sortedRoiRows.length > 0}
								<div class="overflow-x-auto border-t border-border">
									<table class="w-full border-collapse text-left">
										<thead>
											<tr class="border-b border-border bg-elevated/70 font-heading text-xs font-semibold text-fg-muted">
												{#each ROI_COLUMNS as column (column.field)}
													{@const active = roiSortField === column.field}
													<th
														aria-sort={active ? (roiSortDir === 'desc' ? 'descending' : 'ascending') : 'none'}
														class={cn(
															'p-0',
															column.alignRight && 'text-right',
															column.hideOnMobile && 'hidden md:table-cell'
														)}
													>
														<button
															type="button"
															onclick={() => toggleRoiColumnSort(column.field)}
															class={cn(
																'group inline-flex w-full cursor-pointer items-center gap-1 px-3 py-2.5 transition-colors hover:text-fg-primary focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-focus-ring sm:px-4',
																column.alignRight && 'justify-end',
																active && 'text-fg-primary'
															)}
														>
															{column.label}
															{#if !active}
																<ArrowUpDown class="h-3 w-3 opacity-50 transition-opacity group-hover:opacity-100" />
															{:else if roiSortDir === 'desc'}
																<ArrowDown class="h-3 w-3 text-fg-primary" />
															{:else}
																<ArrowUp class="h-3 w-3 text-fg-primary" />
															{/if}
														</button>
													</th>
												{/each}
											</tr>
										</thead>
										<tbody class="divide-y divide-border text-xs">
											{#each sortedRoiRows as row (row.key)}
												{@const Icon = sectionIcon(row.sectionType)}
												{@const rowHref =
													row.kind === 'bundle'
														? bundleHref(row.bundleId, 'hygiene')
														: libraryHref(row, 'hygiene')}
												{@const showSectionBadge =
													row.kind === 'section' &&
													(serversStore.hasMultipleServers || serversStore.isDisconnected(row.serverId))}
												<tr class="transition-colors hover:bg-elevated/60">
													<td class="px-3 py-2.5 align-top sm:px-4">
														<div class="flex min-w-0 flex-col gap-1">
															<div class="flex flex-wrap items-center gap-2">
																<a
																	href={rowHref}
																	class="inline-flex min-h-6 items-center gap-1.5 font-heading text-xs font-semibold text-fg-primary hover:text-accent-hi hover:underline"
																>
																	{#if row.kind === 'bundle'}
																		<Layers class="h-3.5 w-3.5 shrink-0 text-accent" aria-hidden="true" />
																	{:else}
																		<Icon class="h-3.5 w-3.5 shrink-0 text-fg-muted" aria-hidden="true" />
																	{/if}
																	<span class="truncate">{row.title}</span>
																</a>
																{#if row.kind === 'bundle'}
																	<div class="hidden flex-nowrap items-center gap-1 sm:flex">
																		{#each row.members as member (`${member.serverId}:${member.sectionKey}`)}
																			<ServerBadge
																				serverId={member.serverId}
																				serverType={member.serverType}
																				serverName={member.serverName}
																				compact
																			/>
																		{/each}
																	</div>
																	<span class="font-mono text-xs text-fg-muted tabular-nums sm:hidden">
																		{formatCount(row.members.length, 'server', 'servers')}
																	</span>
																{:else if showSectionBadge}
																	<ServerBadge
																		serverId={row.serverId}
																		serverType={row.serverType}
																		serverName={row.serverName}
																	/>
																{/if}
															</div>
															<div class="flex flex-wrap items-center gap-x-2.5 gap-y-0.5 font-mono text-xs text-fg-muted tabular-nums md:hidden">
																<span class="whitespace-nowrap">
																	{row.watchDurationSec > 0
																		? `${formatRoiWatchTime(row.watchDurationSec)} watched`
																		: 'No watch time'}
																</span>
																<span class="whitespace-nowrap">
																	{formatRoiActivePercent(row.activePercent)} active
																</span>
																<span class="whitespace-nowrap">
																	{formatRoiActivePercent(row.neverPlayedPercent)} never played
																</span>
															</div>
														</div>
													</td>
													<td class="whitespace-nowrap px-3 py-2.5 align-top text-right font-mono text-xs text-fg-secondary tabular-nums sm:px-4">
														{row.totalSizeBytes > 0 ? formatBytes(row.totalSizeBytes) : '—'}
													</td>
													<td class="hidden whitespace-nowrap px-3 py-2.5 align-top text-right font-mono text-xs text-fg-secondary tabular-nums sm:px-4 md:table-cell">
														{formatRoiWatchTime(row.watchDurationSec)}
													</td>
													<td class="whitespace-nowrap px-3 py-2.5 align-top text-right font-mono text-xs font-semibold text-fg-primary tabular-nums sm:px-4">
														{formatWatchHoursPerTiB(row.watchHoursPerTiB)}
													</td>
													<td class="hidden whitespace-nowrap px-3 py-2.5 align-top text-right font-mono text-xs text-fg-secondary tabular-nums sm:px-4 md:table-cell">
														{formatRoiActivePercent(row.activePercent)}
													</td>
													<td class="hidden whitespace-nowrap px-3 py-2.5 align-top text-right font-mono text-xs text-fg-secondary tabular-nums sm:px-4 md:table-cell">
														{formatRoiActivePercent(row.neverPlayedPercent)}
													</td>
												</tr>
											{/each}
										</tbody>
									</table>
								</div>
							{:else}
								<div class="border-t border-border px-4">
									<EmptyState
										compact
										title="No storage ROI data yet"
										description="Run a deep library sync so Miru can compare file sizes against watch history."
										class="py-6"
									/>
								</div>
							{/if}

							{#if storageRoi.qualityTiers.length > 0}
								<div class="border-t border-border px-4 py-3.5">
									<StorageRoiQualityTiers tiers={storageRoi.qualityTiers} />
								</div>
							{/if}
						</div>
					{/if}
				</section>
			{/if}

			<!-- Cross-Library Recently Added Poster Strip -->
			{#if recentDisplayCards.length > 0}
				<section
					use:smoothResize
					aria-label="Recently added across libraries"
					class="flex flex-col gap-3 rounded-xl border border-border bg-surface p-4 shadow-xs dark:shadow-none"
				>
					<div class="flex flex-wrap items-center justify-between gap-2">
						<div class="flex items-baseline gap-2">
							<h2 class="font-heading text-sm font-semibold text-fg-primary">
								Recently Added
							</h2>
							<span class="text-xs text-fg-muted">
								{selectedServerName
									? selectedServerName
									: isUnifiedBundled
										? `Across ${formatCount(visibleBundles.length, 'bundle', 'bundles')}${visibleLibraries.length > 0 ? ` & ${formatCount(visibleLibraries.length, 'library', 'libraries')}` : ''}`
										: `Across ${formatCount(visibleLibraries.length, 'library', 'libraries')}`}
							</span>
						</div>
						{#if recentDisplayCards.length > RECENT_COLLAPSED_COUNT}
							<button
								type="button"
								onclick={() => (showAllRecent = !showAllRecent)}
								class="inline-flex min-h-6 cursor-pointer items-center font-heading text-xs font-semibold text-accent-hi hover:underline"
							>
								{showAllRecent ? 'Show less' : `Show all (${recentDisplayCards.length})`}
							</button>
						{/if}
					</div>

					<div class="grid grid-cols-2 gap-3 sm:grid-cols-3 md:grid-cols-4 lg:grid-cols-6">
						{#each visibleRecentCards as card (card.key)}
							{@const item = card.item}
							{@const isMultiEpisodeGroup = Boolean(card.seriesTitle) && card.episodeCount > 1}
							{@const displayTitle = isMultiEpisodeGroup ? card.seriesTitle! : item.title}
							{@const normalizedType = item.mediaType.toLowerCase()}
							{@const isMusicItem = normalizedType === 'track' || normalizedType === 'album' || normalizedType === 'artist'}
							<button
								type="button"
								onclick={() => {
									const sid = item.serverId ?? undefined;
									void mediaDetailsModal.open(item.ratingKey, sid ? { serverId: sid } : undefined);
								}}
								class="group flex cursor-pointer flex-col gap-1.5 text-left"
							>
								<ProxiedImage
									src={item.thumbUrl}
									serverId={item.serverId}
									alt={displayTitle}
									fallbackLabel={displayTitle}
									variant="poster"
									width={320}
									aspect={isMusicItem ? 'square' : 'poster'}
									sizes="(min-width: 1024px) 180px, (min-width: 768px) 24vw, (min-width: 640px) 32vw, 48vw"
									class={cn(
										'w-full transition-transform group-hover:scale-[1.02] motion-reduce:transition-none motion-reduce:group-hover:scale-100',
										isMusicItem ? 'aspect-square' : 'aspect-[2/3]'
									)}
								/>
								<div class="flex w-full items-center justify-between gap-1">
									<p class="truncate font-heading text-xs font-semibold text-fg-primary group-hover:text-accent-hi group-hover:underline">
										{displayTitle}
									</p>
									{#if item.videoResolution}
										<Tag tone="neutral" mono class="px-1.5 py-0.5">
											{item.videoResolution.toUpperCase()}
										</Tag>
									{:else if isMusicItem && item.audioCodec}
										<Tag tone="neutral" mono class="px-1.5 py-0.5">
											{item.audioCodec.toUpperCase()}
										</Tag>
									{/if}
								</div>
								{#if isMultiEpisodeGroup}
									<p class="truncate text-xs text-fg-muted">
										{formatCount(card.episodeCount, 'new episode', 'new episodes')} · <Timestamp at={card.latestAddedAtMs} />
									</p>
								{:else if card.seriesTitle}
									<p class="truncate text-xs text-fg-muted">
										{card.seriesTitle} · <Timestamp at={card.latestAddedAtMs} />
									</p>
								{:else if isMusicItem && item.grandparentTitle}
									<p class="truncate text-xs text-fg-muted">
										{item.grandparentTitle} · <Timestamp at={item.addedAtMs} />
									</p>
								{:else}
									<p class="truncate text-xs text-fg-muted">
										{#if item.sectionTitle}{item.sectionTitle}{' · '}{/if}<Timestamp at={item.addedAtMs} />
									</p>
								{/if}
								{#if (isMultiEpisodeGroup || card.seriesTitle || (isMusicItem && item.grandparentTitle)) && item.sectionTitle}
									<p class="truncate text-xs text-fg-muted">
										{item.sectionTitle}{#if distinctServerCount > 1 && item.serverName}{' '}· {item.serverName}{/if}
									</p>
								{:else if distinctServerCount > 1 && item.serverName}
									<p class="truncate text-xs text-fg-muted">
										{item.serverName}
									</p>
								{/if}
							</button>
						{/each}
					</div>
				</section>
			{/if}
		</div>
	{/if}
		</div>
	{/if}
</div>
