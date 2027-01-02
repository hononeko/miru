<script lang="ts" module>
	const loadRequestFunnelPanel = () => import('$components/miru/RequestFunnelPanel.svelte');
	const loadZombieRequestsPanel = () => import('$components/miru/ZombieRequestsPanel.svelte');
</script>

<script lang="ts">
	import { replaceState } from '$app/navigation';
	import { page } from '$app/state';
	import CalendarClock from '@lucide/svelte/icons/calendar-clock';
	import Layers from '@lucide/svelte/icons/layers';
	import Link2 from '@lucide/svelte/icons/link-2';
	import RefreshCw from '@lucide/svelte/icons/refresh-cw';
	import Server from '@lucide/svelte/icons/server';
	import SlidersHorizontal from '@lucide/svelte/icons/sliders-horizontal';
	import Sparkles from '@lucide/svelte/icons/sparkles';
	import TrendingUp from '@lucide/svelte/icons/trending-up';
	import X from '@lucide/svelte/icons/x';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type {
		LibraryBundleSuggestionDto,
		LibraryBundleSummaryResponse,
		LibraryHygieneSummaryResponse,
		LibraryListResponse,
		LibrarySectionResponse,
		LibraryStorageRoiResponse,
		MediaRequestSummaryResponse,
		RecentMediaItemResponse,
		StorageRoiRange
	} from '$api/types';
	import Button, { buttonVariants } from '$components/ui/Button.svelte';
	import EmptyState from '$components/ui/EmptyState.svelte';
	import LazyLoadFallback from '$components/ui/LazyLoadFallback.svelte';
	import PageHeader from '$components/ui/PageHeader.svelte';
	import SegmentedControl, { type SegmentOption } from '$components/ui/SegmentedControl.svelte';
	import Sheet from '$components/ui/Sheet.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import Switch from '$components/ui/Switch.svelte';
	import Timestamp from '$components/ui/Timestamp.svelte';
	import LibrariesOverviewSection, {
		type LibrarySortMode
	} from '$components/miru/LibrariesOverviewSection.svelte';
	import LibrariesRecentGrid from '$components/miru/LibrariesRecentGrid.svelte';
	import LibrariesStorageRoiCard from '$components/miru/LibrariesStorageRoiCard.svelte';
	import ServerFilterBar from '$components/miru/ServerFilterBar.svelte';
	import UnlinkedUserEmptyState from '$components/miru/UnlinkedUserEmptyState.svelte';
	import { formatBytes, formatCount } from '$lib/format/numbers';
	import { createLazyComponent } from '$lib/lazyComponent.svelte';
	import {
		createMiruQuery,
		invalidateMiruQueries,
		queryKeys
	} from '$lib/query/createMiruQuery.svelte';
	import { ROUTE_CACHE_TTL_MS } from '$lib/routeCache';
	import { filterLibraryStorageRoi } from '$lib/storageRoi';
	import { cn } from '$lib/utils';
	import { MOBILE_VIEWPORT_QUERY, useMediaQuery } from '$lib/viewport';
	import { authStore } from '$stores/auth.svelte';
	import { capabilitiesStore } from '$stores/capabilities.svelte';
	import { serversStore } from '$stores/servers.svelte';
	import { toastsStore } from '$stores/toasts.svelte';

	type LibraryViewMode = 'unified' | 'by-server';
	type LibrariesTab = 'overview' | 'request-funnel' | 'zombie-requests';

	const LIBRARIES_TAB_OPTIONS: ReadonlyArray<SegmentOption<LibrariesTab>> = [
		{ value: 'overview', label: 'Overview', icon: Layers },
		{ value: 'request-funnel', label: 'Request Funnel', icon: TrendingUp },
		{ value: 'zombie-requests', label: 'Zombie Requests', icon: CalendarClock }
	];

	const VIEW_MODE_OPTIONS: ReadonlyArray<SegmentOption<LibraryViewMode>> = [
		{ value: 'unified', label: 'Unified' },
		{ value: 'by-server', label: 'By server' }
	];

	const RECENT_LIMIT = 12;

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

	const isMobile = useMediaQuery(MOBILE_VIEWPORT_QUERY);
	let mobileOptionsOpen = $state(false);
	let activeTab = $state<LibrariesTab>(readLibrariesTabFromUrl());
	let zombieRequesterKey = $state<string | null>(readZombieRequesterFromUrl());
	let zombieRequesterName = $state<string | null>(null);
	let animateTabPanel = $state(false);
	const requestsSummaryQuery = createMiruQuery<MediaRequestSummaryResponse | null>(() => ({
		key:
			authStore.isAdmin && capabilitiesStore.mediaRequestsEnabled
				? queryKeys.adminRequestsSummary()
				: null,
		enabled: authStore.isAdmin && capabilitiesStore.mediaRequestsEnabled,
		staleTimeMs: ROUTE_CACHE_TTL_MS,
		fetcher: (signal) =>
			api
				.GET('/api/v1/admin/requests/summary', { signal })
				.then((res) => res.data ?? null)
				.catch(() => null)
	}));
	const requestsFeatureEnabled = $derived(
		capabilitiesStore.mediaRequestsEnabled &&
			(requestsSummaryQuery.data != null
				? requestsSummaryQuery.data.hasSources
				: capabilitiesStore.seerrIntegrationEnabled || serversStore.hasMediaRequestServer)
	);
	const showZombieRequestsTab = $derived(authStore.isAdmin && requestsFeatureEnabled);
	// Avoid transiently falling back to 'overview' (and firing Overview API queries) on cold load
	// of ?tab=request-funnel / ?tab=zombie-requests while capabilities or Silo source discovery resolve.
	const requestTabPendingResolution = $derived(
		activeTab !== 'overview' &&
			authStore.isAdmin &&
			(!capabilitiesStore.loaded ||
				(capabilitiesStore.mediaRequestsEnabled &&
					!capabilitiesStore.seerrIntegrationEnabled &&
					(!serversStore.loaded ||
						(!serversStore.hasMediaRequestServer &&
							requestsSummaryQuery.data === null &&
							requestsSummaryQuery.fetching))))
	);
	const effectiveTab = $derived<LibrariesTab>(
		showZombieRequestsTab || requestTabPendingResolution ? activeTab : 'overview'
	);
	const requestFunnelPanel = createLazyComponent(loadRequestFunnelPanel);
	const zombieRequestsPanel = createLazyComponent(loadZombieRequestsPanel);

	$effect(() => {
		return toastsStore.registerInlineScope('libraries:sync');
	});

	$effect(() => {
		if (requestsFeatureEnabled && effectiveTab === 'request-funnel') {
			void requestFunnelPanel.load();
		}
	});

	$effect(() => {
		if (requestsFeatureEnabled && effectiveTab === 'zombie-requests') {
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
			const targetUrl = `${url.pathname}${url.search}${url.hash}`;
			let state: App.PageState = {};
			try {
				state = page.state ?? {};
			} catch {
				// Router may be inactive in isolated unit tests
			}
			void Promise.resolve(replaceState(targetUrl, state)).catch(() => {});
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

	let selectedServerId = $state<string | null>(null);
	let hideZeroSize = $state(true);
	let sortBy = $state<LibrarySortMode>('size');
	let viewMode = $state<LibraryViewMode>('unified');
	let viewAnnouncement = $state('');
	let dismissOverlapPrompt = $state(false);
	let roiRange = $state<StorageRoiRange>('90d');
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
			effectiveTab === 'overview' &&
			authStore.isAdmin &&
			!authStore.isUnlinkedUser &&
			selectedServerId === null &&
			serversStore.libraryServers.length >= 2 &&
			librariesQuery.hasLoaded &&
			!librariesQuery.isPlaceholderData &&
			rawBundles.length === 0 &&
			!dismissOverlapPrompt,
		staleTimeMs: ROUTE_CACHE_TTL_MS,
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
			enabled: effectiveTab === 'overview' && !authStore.isUnlinkedUser,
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
			enabled: effectiveTab === 'overview' && authStore.isAdmin && !authStore.isUnlinkedUser,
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
			enabled: effectiveTab === 'overview' && authStore.isAdmin && !authStore.isUnlinkedUser,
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

	function libraryKey(lib: Pick<LibrarySectionResponse, 'serverId' | 'sectionKey'>): string {
		return `${lib.serverId}:${lib.sectionKey}`;
	}

	function bundleHref(bundleId: string, tab?: 'hygiene'): string {
		const base = `/libraries/bundles/${encodeURIComponent(bundleId)}`;
		return tab === 'hygiene' ? `${base}?tab=hygiene` : base;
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
	const loadingStorageRoi = $derived(authStore.isAdmin && storageRoiQuery.loading);
	const refreshingStorageRoi = $derived(
		authStore.isAdmin && storageRoiQuery.isPlaceholderData && storageRoiQuery.refreshing
	);
	const storageRoiError = $derived(authStore.isAdmin ? storageRoiQuery.error : null);
	const hasLoaded = $derived(librariesQuery.hasLoaded);
	const refreshing = $derived(librariesQuery.isPlaceholderData && librariesQuery.refreshing);
	const error = $derived(syncError ?? librariesQuery.error);
	const loadedServerId = $derived.by(() => {
		const dk = librariesQuery.dataKey;
		if (!dk || !dk.startsWith('libraries:')) return null;
		const seg = dk.slice('libraries:'.length);
		return seg === 'all' ? null : seg;
	});

	function handleViewModeChange(next: LibraryViewMode) {
		if (next === viewMode) return;
		animateGrouping = true;
		viewMode = next;
		viewAnnouncement =
			next === 'unified'
				? `Switched to Unified view, deduplicated across ${formatCount(rawBundles.length, 'bundle', 'bundles')}.`
				: 'Switched to By server view showing raw per-server totals.';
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
	const selectedServerName = $derived(
		selectedServerId ? (serversStore.byId(selectedServerId)?.name ?? null) : null
	);
	const headerSubtitle = $derived(
		hasLoaded
			? visibleCatalogUnitCount === 0 && hiddenZeroSizeCount > 0
				? `0 sections shown · ${formatCount(hiddenZeroSizeCount, '0 B section', '0 B sections')} hidden`
				: isUnifiedBundled
					? `${formatCount(visibleBundles.length, 'bundle', 'bundles')}${visibleLibraries.length > 0 ? ` · ${formatCount(visibleLibraries.length, 'standalone section', 'standalone sections')}` : ''}${totalBytes > 0 ? ` · ${formatBytes(totalBytes)} deduplicated` : ''}`
					: distinctServerCount > 1
						? `${formatCount(visibleLibraries.length, 'section', 'sections')} across ${formatCount(distinctServerCount, 'server', 'servers')}`
						: `${formatCount(visibleLibraries.length, 'section', 'sections')} · ${formatBytes(totalBytes)} total storage`
			: 'Synced library sections & storage overview'
	);
</script>

<svelte:head>
	<title>Libraries · Miru</title>
</svelte:head>

<div class="flex flex-col gap-5">
	<span class="sr-only" aria-live="polite">{viewAnnouncement}</span>
	<PageHeader title="Libraries" actionsClass="w-full md:ml-auto md:w-auto md:justify-end">
		{#snippet meta()}
			<p class="text-xs text-fg-secondary text-pretty sm:text-sm">
				{headerSubtitle}{#if latestSync}<span class="hidden text-fg-muted sm:inline"><span class="mx-1" aria-hidden="true">·</span>Last synced <Timestamp at={latestSync} /></span>{/if}
			</p>
		{/snippet}
		{#snippet actions()}
			{#if !isMobile.current && !authStore.isUnlinkedUser}
				<ServerFilterBar
					{selectedServerId}
					servers={libraryCapableServers}
					align="end"
					class="md:self-center"
					onchange={(serverId) => {
						if (serverId === selectedServerId) return;
						selectedServerId = serverId;
						showAllRecent = false;
						syncError = null;
					}}
				/>
			{/if}
			{#if authStore.isAdmin}
				<a
					href="/admin#servers"
					class={cn(buttonVariants({ variant: 'outline', size: 'sm' }), 'min-h-11 sm:min-h-8')}
				>
					<SlidersHorizontal aria-hidden="true" class="h-3.5 w-3.5" />
					Manage Libraries
				</a>
				<Button
					variant="primary"
					size="sm"
					disabled={syncing || !canSyncLibraries}
					title={!canSyncLibraries
						? 'Connected media servers do not support library syncing'
						: undefined}
					onclick={triggerSync}
					class="min-h-11 sm:min-h-8"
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

	{#if isMobile.current && !authStore.isUnlinkedUser}
		{@const hasOverviewOptions =
			effectiveTab === 'overview' &&
			(hasActiveBundles || (hasLoaded && libraries.length > 0))}
		{#if showZombieRequestsTab}
			<div class="flex items-center gap-2">
				<SegmentedControl
					options={LIBRARIES_TAB_OPTIONS}
					value={effectiveTab}
					onchange={selectLibrariesTab}
					label="Libraries section view"
					role="tablist"
					idPrefix="libraries-view"
					class="min-w-0 flex-1"
				/>
				{#if libraryCapableServers.length <= 1 && hasOverviewOptions}
					<button
						type="button"
						data-testid="libraries-mobile-options-trigger"
						onclick={() => (mobileOptionsOpen = true)}
						class="inline-flex h-11 shrink-0 cursor-pointer items-center gap-1.5 rounded-lg border border-input-border bg-surface px-3 font-heading text-xs font-semibold text-fg-primary shadow-xs transition-colors hover:border-border-strong focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring dark:shadow-none"
					>
						<SlidersHorizontal aria-hidden="true" class="h-3.5 w-3.5 text-fg-secondary" />
						<span>Options</span>
					</button>
				{/if}
			</div>
		{/if}

		{#if libraryCapableServers.length > 1 || (!showZombieRequestsTab && hasOverviewOptions)}
			<div class="flex items-center gap-2">
				{#if libraryCapableServers.length > 1}
					<ServerFilterBar
						{selectedServerId}
						servers={libraryCapableServers}
						class="min-w-0 flex-1"
						onchange={(serverId) => {
							if (serverId === selectedServerId) return;
							selectedServerId = serverId;
							showAllRecent = false;
							syncError = null;
						}}
					/>
				{/if}
				{#if hasOverviewOptions}
					<button
						type="button"
						data-testid="libraries-mobile-options-trigger"
						onclick={() => (mobileOptionsOpen = true)}
						class="inline-flex h-11 shrink-0 cursor-pointer items-center gap-1.5 rounded-lg border border-input-border bg-surface px-3 font-heading text-xs font-semibold text-fg-primary shadow-xs transition-colors hover:border-border-strong focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring dark:shadow-none"
					>
						<SlidersHorizontal aria-hidden="true" class="h-3.5 w-3.5 text-fg-secondary" />
						<span>Options</span>
					</button>
				{/if}
			</div>
		{/if}

		<Sheet
			open={mobileOptionsOpen}
			onOpenChange={(next) => (mobileOptionsOpen = next)}
			title="Library View Options"
			description="Adjust catalog grouping and empty-library visibility"
		>
			<div class="flex flex-col gap-4">
				{#if hasActiveBundles}
					<div class="flex flex-col gap-1.5">
						<span class="font-heading text-xs font-semibold text-fg-secondary">Catalog view</span>
						<SegmentedControl
							options={VIEW_MODE_OPTIONS}
							value={viewMode}
							onchange={handleViewModeChange}
							label="Library totals view mode"
							fullWidth
							mobileTouchTarget
						/>
					</div>
				{/if}
				{#if hasLoaded && libraries.length > 0}
					{@render hideZeroSizeToggle()}
				{/if}
			</div>
		</Sheet>
	{:else if !authStore.isUnlinkedUser}
		{@const hasDesktopLeftControls =
			showZombieRequestsTab || (effectiveTab === 'overview' && hasActiveBundles)}
		{@const showHideZeroToggle =
			effectiveTab === 'overview' && hasLoaded && libraries.length > 0}
		{#if hasDesktopLeftControls || showHideZeroToggle}
			<div class="flex flex-wrap items-center justify-between gap-3">
				{#if hasDesktopLeftControls}
					<div class="flex flex-wrap items-center gap-2.5">
						{#if showZombieRequestsTab}
							<SegmentedControl
								options={LIBRARIES_TAB_OPTIONS}
								value={effectiveTab}
								onchange={selectLibrariesTab}
								label="Libraries section view"
								role="tablist"
								idPrefix="libraries-view"
							/>
						{/if}
						{#if effectiveTab === 'overview' && hasActiveBundles}
							<SegmentedControl
								options={VIEW_MODE_OPTIONS}
								value={viewMode}
								onchange={handleViewModeChange}
								label="Library totals view mode"
							/>
						{/if}
					</div>
				{/if}
				{#if showHideZeroToggle}
					<div class="ml-auto">
						{@render hideZeroSizeToggle()}
					</div>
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
				<div class={cn('transition-opacity duration-150 motion-reduce:transition-none', refreshing && 'opacity-65')}>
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
				<div class={cn('transition-opacity duration-150 motion-reduce:transition-none', refreshing && 'opacity-65')}>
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
				<div class={cn('flex flex-col gap-5 transition-opacity duration-150 motion-reduce:transition-none', refreshing && 'opacity-65')}>
					<LibrariesOverviewSection
						{visibleBundles}
						{visibleLibraries}
						{hasActiveBundles}
						{isUnifiedBundled}
						{viewMode}
						{totalBytes}
						{totalDurationSec}
						{distinctServerCount}
						{canGroupByServer}
						{effectiveGroupByServer}
						{groupByServer}
						{animateGrouping}
						{sortBy}
						{hygiene}
						{loadingHygiene}
						onToggleGroupByServer={() => {
							animateGrouping = true;
							groupByServer = !groupByServer;
						}}
						onSortChange={(next) => (sortBy = next)}
						{bundleHref}
						{libraryHref}
					/>

					{#if authStore.isAdmin}
						<LibrariesStorageRoiCard
							{storageRoi}
							loading={loadingStorageRoi}
							refreshing={refreshingStorageRoi && !refreshing}
							error={storageRoiError}
							{roiRange}
							onRangeChange={(next) => (roiRange = next)}
							{bundleHref}
							{libraryHref}
						/>
					{/if}

					<LibrariesRecentGrid
						items={visibleRecentItems}
						{selectedServerName}
						{isUnifiedBundled}
						visibleBundleCount={visibleBundles.length}
						visibleLibraryCount={visibleLibraries.length}
						{distinctServerCount}
						bind:showAllRecent
					/>
				</div>
			{/if}
		</div>
	{/if}
</div>
