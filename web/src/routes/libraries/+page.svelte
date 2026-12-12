<script lang="ts">
	import { Switch } from 'bits-ui';
	import Archive from '@lucide/svelte/icons/archive';
	import ArrowDown from '@lucide/svelte/icons/arrow-down';
	import ArrowUp from '@lucide/svelte/icons/arrow-up';
	import ArrowUpDown from '@lucide/svelte/icons/arrow-up-down';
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
	import Tv from '@lucide/svelte/icons/tv';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type {
		LibraryHygieneSummaryResponse,
		LibrarySectionResponse,
		LibraryStorageRoiResponse,
		RecentMediaItemResponse,
		SectionHygieneSummaryResponse,
		StorageRoiRange
	} from '$api/types';
	import Button, { buttonVariants } from '$components/ui/Button.svelte';
	import EmptyState from '$components/ui/EmptyState.svelte';
	import PageHeader from '$components/ui/PageHeader.svelte';
	import SegmentedControl, { type SegmentOption } from '$components/ui/SegmentedControl.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import Timestamp from '$components/ui/Timestamp.svelte';
	import KpiCard from '$components/miru/KpiCard.svelte';
	import ProxiedImage from '$components/miru/ProxiedImage.svelte';
	import SegmentedBar, { type ShareSegment } from '$components/miru/SegmentedBar.svelte';
	import ServerBadge from '$components/miru/ServerBadge.svelte';
	import ServerFilterBar from '$components/miru/ServerFilterBar.svelte';
	import StorageRoiQualityTiers from '$components/miru/StorageRoiQualityTiers.svelte';
	import UnlinkedUserEmptyState from '$components/miru/UnlinkedUserEmptyState.svelte';
	import { smoothResize } from '$lib/actions/smoothResize';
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
		sortStorageRoiSections,
		STORAGE_ROI_RANGE_OPTIONS,
		type StorageRoiSortDirection,
		type StorageRoiSortField
	} from '$lib/storageRoi';
	import { authStore } from '$stores/auth.svelte';
	import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
	import { serversStore } from '$stores/servers.svelte';
	import {
		cn,
		formatBytes,
		formatCatalogDuration,
		formatCount,
		formatStatPercent,
		pluralize,
		statBarScale
	} from '$lib/utils';

	type LibrarySortMode = 'size' | 'items' | 'name';

	const SORT_OPTIONS: ReadonlyArray<SegmentOption<LibrarySortMode>> = [
		{ value: 'size', label: 'Largest' },
		{ value: 'items', label: 'Most items' },
		{ value: 'name', label: 'A–Z' }
	];

	const STORAGE_PALETTE = ['bg-chart-1', 'bg-chart-2', 'bg-chart-3', 'bg-chart-4', 'bg-fg-muted'] as const;
	const RECENT_LIMIT = 12;
	const RECENT_COLLAPSED_COUNT = 6;

	let selectedServerId = $state<string | null>(null);
	let hideZeroSize = $state(true);
	let sortBy = $state<LibrarySortMode>('size');
	let roiRange = $state<StorageRoiRange>('90d');
	let roiSortField = $state<StorageRoiSortField>('size');
	let roiSortDir = $state<StorageRoiSortDirection>('desc');
	let groupByServer = $state(false);
	let animateGrouping = $state(false);
	let showAllRecent = $state(false);
	let syncing = $state(false);
	let syncNotice = $state<string | null>(null);
	let syncError = $state<string | null>(null);

	const librariesQuery = createMiruQuery<LibrarySectionResponse[]>(() => {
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
					.then((res) => res.libraries)
		};
	});

	const recentQuery = createMiruQuery<RecentMediaItemResponse[]>(() => {
		const sid = selectedServerId;
		return {
			key: queryKeys.librariesRecent(sid),
			enabled: !authStore.isUnlinkedUser,
			keepPreviousData: true,
			fetcher: (signal) =>
				api
					.GET('/api/v1/libraries/recent', {
						params: {
							query: {
								limit: RECENT_LIMIT,
								...(sid ? { serverId: sid } : {})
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
		return {
			key: queryKeys.librariesHygiene(sid),
			enabled: authStore.isAdmin && !authStore.isUnlinkedUser,
			keepPreviousData: false,
			clearOnError: true,
			fetcher: (signal) =>
				api
					.GET('/api/v1/libraries/hygiene', {
						params: {
							query: {
								...(sid ? { serverId: sid } : {})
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
		return {
			key: queryKeys.librariesStorageRoi(range, sid),
			enabled: authStore.isAdmin && !authStore.isUnlinkedUser,
			keepPreviousData: true,
			fallbackError: 'Failed to load storage ROI report',
			fetcher: (signal) =>
				api
					.GET('/api/v1/libraries/storage-roi', {
						params: {
							query: {
								range,
								...(sid ? { serverId: sid } : {})
							}
						},
						signal
					})
					.then(unwrap)
		};
	});

	const libraries = $derived(librariesQuery.data ?? []);
	const zeroSizeLibraries = $derived(libraries.filter((l) => l.totalSizeBytes <= 0));
	const zeroSizeLibraryCount = $derived(zeroSizeLibraries.length);
	const hiddenZeroSizeKeys = $derived.by(() =>
		hideZeroSize ? new Set(zeroSizeLibraries.map(libraryKey)) : new Set<string>()
	);
	const visibleLibraries = $derived(
		hideZeroSize ? libraries.filter((l) => l.totalSizeBytes > 0) : libraries
	);
	const hiddenZeroSizeCount = $derived(hideZeroSize ? zeroSizeLibraryCount : 0);
	const recentItems = $derived(recentQuery.data ?? []);
	const rawHygiene = $derived(authStore.isAdmin ? hygieneQuery.data : null);
	const hygiene = $derived.by<LibraryHygieneSummaryResponse | null>(() => {
		if (!rawHygiene || !hideZeroSize) return rawHygiene;
		const sections = rawHygiene.sections.filter(
			(sec) => sec.totalSizeBytes > 0 && !hiddenZeroSizeKeys.has(libraryKey(sec))
		);
		if (sections.length === rawHygiene.sections.length) return rawHygiene;
		return {
			...rawHygiene,
			sections,
			totalStaleCount: sections.reduce((sum, sec) => sum + sec.staleCount, 0),
			totalReclaimableBytes: sections.reduce((sum, sec) => sum + sec.reclaimableBytes, 0),
			neverPlayedCount: sections.reduce((sum, sec) => sum + sec.neverPlayedCount, 0)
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
	const sortedRoiSections = $derived.by(() =>
		storageRoi ? sortStorageRoiSections(storageRoi.sections, roiSortField, roiSortDir) : []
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

	const totalBytes = $derived(visibleLibraries.reduce((sum, l) => sum + l.totalSizeBytes, 0));
	const totalDurationSec = $derived(
		Math.floor(visibleLibraries.reduce((sum, l) => sum + l.totalDurationMs, 0) / 1000)
	);
	const distinctServerCount = $derived(new Set(visibleLibraries.map((l) => l.serverId)).size);
	const canGroupByServer = $derived(!selectedServerId && distinctServerCount > 1);
	const effectiveGroupByServer = $derived(canGroupByServer && groupByServer);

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
		for (const lib of visibleLibraries) {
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

	const topHygieneSection = $derived(hygiene?.sections[0] ?? null);
	const hygieneParts = $derived(splitFormattedUnit(formatBytes(hygiene?.totalReclaimableBytes ?? 0)));

	function compareLibraries(a: LibrarySectionResponse, b: LibrarySectionResponse, mode: LibrarySortMode): number {
		if (mode === 'size') {
			if (b.totalSizeBytes !== a.totalSizeBytes) return b.totalSizeBytes - a.totalSizeBytes;
			if (b.itemCount !== a.itemCount) return b.itemCount - a.itemCount;
		} else if (mode === 'items') {
			if (b.itemCount !== a.itemCount) return b.itemCount - a.itemCount;
			if (b.leafCount !== a.leafCount) return b.leafCount - a.leafCount;
		}
		const titleCmp = a.title.localeCompare(b.title, undefined, { sensitivity: 'base' });
		if (titleCmp !== 0) return titleCmp;
		return (a.serverName ?? a.serverId).localeCompare(b.serverName ?? b.serverId, undefined, {
			sensitivity: 'base'
		});
	}

	const sortedLibraries = $derived.by(() =>
		[...visibleLibraries].sort((a, b) => compareLibraries(a, b, sortBy))
	);

	// Storage footprint bar segments and per-card bar color mapping (consistent color between bar & card)
	const storageFootprint = $derived.by(() => {
		const colorByKey = new Map<string, string>();
		const sized = [...visibleLibraries]
			.filter((l) => l.totalSizeBytes > 0)
			.sort((a, b) => b.totalSizeBytes - a.totalSizeBytes || a.title.localeCompare(b.title));
		if (sized.length === 0 || totalBytes <= 0) {
			return { segments: [] as ShareSegment[], colorByKey };
		}

		const titleCounts = new Map<string, number>();
		for (const lib of sized) {
			const norm = lib.title.trim().toLowerCase();
			titleCounts.set(norm, (titleCounts.get(norm) ?? 0) + 1);
		}
		const uniqueName = (lib: LibrarySectionResponse) => {
			const dup = (titleCounts.get(lib.title.trim().toLowerCase()) ?? 0) > 1;
			if (!dup) return lib.title;
			const serverLabel = lib.serverName ?? serversStore.byId(lib.serverId)?.name ?? lib.serverId;
			return `${lib.title} (${serverLabel})`;
		};

		const useOtherBucket = sized.length > 5;
		const head = useOtherBucket ? sized.slice(0, 4) : sized;
		const tail = useOtherBucket ? sized.slice(4) : [];

		const segments: ShareSegment[] = head.map((lib, idx) => {
			const colorClass = STORAGE_PALETTE[idx % STORAGE_PALETTE.length];
			colorByKey.set(libraryKey(lib), colorClass);
			const percent = (lib.totalSizeBytes / totalBytes) * 100;
			const name = uniqueName(lib);
			return {
				name,
				percent,
				colorClass,
				title: `${formatBytes(lib.totalSizeBytes)} · ${lib.itemCount.toLocaleString()} ${sectionUnit(lib.sectionType, lib.itemCount)}`
			};
		});

		if (tail.length > 0) {
			const otherBytes = tail.reduce((sum, l) => sum + l.totalSizeBytes, 0);
			const otherPercent = (otherBytes / totalBytes) * 100;
			const otherColor = STORAGE_PALETTE[4];
			for (const lib of tail) {
				colorByKey.set(libraryKey(lib), otherColor);
			}
			segments.push({
				name: 'Other',
				percent: otherPercent,
				colorClass: otherColor,
				title: `${formatBytes(otherBytes)} across ${formatCount(tail.length, 'section', 'sections')}`,
				items: tail.map((lib) => ({
					name: uniqueName(lib),
					summary: formatBytes(lib.totalSizeBytes)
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

{#snippet sectionCard(lib: LibrarySectionResponse, hideServerBadge: boolean)}
	{@const Icon = sectionIcon(lib.sectionType)}
	{@const sharePct = totalBytes > 0 && lib.totalSizeBytes > 0 ? (lib.totalSizeBytes / totalBytes) * 100 : 0}
	{@const barColor = storageFootprint.colorByKey.get(libraryKey(lib)) ?? 'bg-chart-1'}
	{@const secHygiene = authStore.isAdmin ? hygieneBySectionKey.get(libraryKey(lib)) : undefined}
	{@const showBadge = (!hideServerBadge && serversStore.hasMultipleServers) || serversStore.isDisconnected(lib.serverId)}
	<a
		href={libraryHref(lib)}
		class="group miru-card-hover flex flex-col gap-3 rounded-xl border border-border bg-surface p-4 text-left shadow-xs hover:border-cyan hover:shadow-sm dark:shadow-none dark:hover:shadow-none"
	>
		<div class="flex items-start gap-2.5">
			<div
				class="flex h-8 w-8 shrink-0 items-center justify-center rounded-lg bg-elevated text-fg-secondary transition-colors duration-150 motion-reduce:transition-none group-hover:bg-cyan-soft group-hover:text-cyan-hi"
				aria-hidden="true"
			>
				<Icon class="h-4 w-4" />
			</div>
			<div class="min-w-0 flex-1">
				<h3 class="truncate font-heading text-base font-semibold text-fg-primary group-hover:text-cyan-hi">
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
				class="mt-1 h-4 w-4 shrink-0 text-fg-muted transition-[color,transform] duration-150 ease-[var(--ease-out-quart)] motion-reduce:transition-none group-hover:translate-x-0.5 group-hover:text-cyan-hi motion-reduce:group-hover:translate-x-0"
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
	<PageHeader
		title="Libraries"
		subtitle={hasLoaded
			? visibleLibraries.length === 0 && hiddenZeroSizeCount > 0
				? `0 sections shown · ${formatCount(hiddenZeroSizeCount, '0 B section', '0 B sections')} hidden`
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
					Manage libraries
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

	{#if libraryCapableServers.length > 1 || (!authStore.isUnlinkedUser && hasLoaded && libraries.length > 0)}
		<div class="flex flex-wrap items-center justify-between gap-3">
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
			{#if !authStore.isUnlinkedUser && hasLoaded && libraries.length > 0}
				<div
					class={cn(
						'inline-flex min-h-9 items-center gap-2.5 rounded-lg border px-3 py-1.5 text-xs shadow-xs transition-colors motion-reduce:transition-none dark:shadow-none',
						hideZeroSize
							? 'border-cyan/60 bg-cyan-soft/75 text-fg-primary'
							: 'border-border bg-surface text-fg-secondary hover:border-border-strong'
					)}
				>
					<Switch.Root
						id="libraries-hide-zero-size-switch"
						bind:checked={hideZeroSize}
						class={cn(
							'relative inline-flex h-5 w-9 shrink-0 cursor-pointer items-center rounded-full border transition-colors motion-reduce:transition-none focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring [-webkit-tap-highlight-color:transparent]',
							hideZeroSize ? 'border-switch-on bg-switch-on' : 'border-border-strong bg-subtle'
						)}
					>
						<Switch.Thumb
							class={cn(
								'pointer-events-none block h-3.5 w-3.5 rounded-full shadow-xs transition-transform duration-200 ease-[var(--ease-out-quart)] motion-reduce:transition-none',
								hideZeroSize ? 'translate-x-4.5 bg-switch-knob-on' : 'translate-x-0.5 bg-white'
							)}
						/>
					</Switch.Root>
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
								hideZeroSize ? 'font-semibold text-cyan-hi' : 'text-fg-muted'
							)}
						>
							({zeroSizeLibraryCount})
						</span>
					{/if}
				</div>
			{/if}
		</div>
	{/if}

	{#if authStore.isAdmin && serversStore.loaded && serversStore.configuredServers.length === 0}
		<div class="flex flex-wrap items-center justify-between gap-3 rounded-xl border border-cyan/40 bg-cyan-soft/50 px-4 py-3 text-xs">
			<div class="flex items-center gap-2.5">
				<Server class="h-4 w-4 shrink-0 text-cyan-hi" />
				<div>
					<p class="font-heading font-semibold text-fg-primary">No media server connected</p>
					<p class="text-fg-secondary">Connect Plex, Jellyfin, or Silo in Admin before syncing library sections.</p>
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
	{:else if loadingList && !hasLoaded}
		<div role="status" class="flex flex-col gap-5">
			<span class="sr-only">Loading library sections…</span>
			<div class="overflow-hidden rounded-xl border border-border bg-surface">
				<div class="grid grid-cols-1 divide-y divide-border md:grid-cols-3 md:divide-x md:divide-y-0">
					{#each [0, 1, 2] as idx (idx)}
						<div class="flex flex-col gap-2.5 px-4 py-3.5">
							<div class="h-3.5 w-24 animate-pulse rounded bg-subtle"></div>
							<div class="h-7 w-32 animate-pulse rounded bg-subtle"></div>
							<div class="h-3.5 w-40 animate-pulse rounded bg-subtle"></div>
						</div>
					{/each}
				</div>
				<div class="flex flex-col gap-2 border-t border-border px-4 py-3">
					<div class="h-3.5 w-28 animate-pulse rounded bg-subtle"></div>
					<div class="h-2 w-full animate-pulse rounded-full bg-subtle"></div>
				</div>
			</div>
			<div class="grid grid-cols-1 gap-3 sm:grid-cols-2 lg:grid-cols-3 lg:gap-4">
				{#each [0, 1, 2] as idx (idx)}
					<div class="flex flex-col gap-3 rounded-xl border border-border bg-surface p-4">
						<div class="flex items-center gap-2.5">
							<div class="h-8 w-8 animate-pulse rounded-lg bg-subtle"></div>
							<div class="h-4 w-32 animate-pulse rounded bg-subtle"></div>
						</div>
						<div class="flex items-baseline justify-between">
							<div class="h-7 w-24 animate-pulse rounded bg-subtle"></div>
							<div class="h-4 w-16 animate-pulse rounded bg-subtle"></div>
						</div>
						<div class="h-1 w-full animate-pulse rounded-full bg-subtle"></div>
						<div class="h-3.5 w-40 animate-pulse rounded bg-subtle pt-1"></div>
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
	{:else if libraries.length > 0 && visibleLibraries.length === 0}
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
	{:else if visibleLibraries.length > 0}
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
						<p class="mt-auto pt-0.5 text-xs text-fg-muted">
							Across {formatCount(visibleLibraries.length, 'section', 'sections')}{#if distinctServerCount > 1}{' '}· {formatCount(distinctServerCount, 'server', 'servers')}{/if}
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
								<span class="font-mono text-xs text-fg-muted tabular-nums">≥ 180d</span>
							</div>

							{#if loadingHygiene && !hygiene}
								<div class="h-7 w-28 animate-pulse rounded bg-subtle"></div>
								<div class="mt-auto h-3.5 w-36 animate-pulse rounded bg-subtle pt-0.5"></div>
							{:else if hygiene && hygiene.totalStaleCount > 0}
								<p class="font-mono leading-none tabular-nums">
									<span class="text-2xl font-bold tracking-tight text-fg-primary sm:text-[1.625rem]">
										{hygieneParts.value}
									</span>{#if hygieneParts.unit}{' '}<span class="text-xs font-semibold text-fg-secondary sm:text-sm">
										{hygieneParts.unit}
									</span>{/if}
								</p>
								<div class="mt-auto flex flex-wrap items-center justify-between gap-2 pt-0.5 text-xs">
									<span class="text-fg-muted">
										{formatCount(hygiene.totalStaleCount, 'stale item', 'stale items')}
									</span>
									{#if topHygieneSection}
										<a
											href={libraryHref(topHygieneSection, 'hygiene')}
											title={`Inspect stale media in ${topHygieneSection.title}`}
											class="inline-flex min-h-6 shrink-0 items-center gap-0.5 font-heading text-xs font-semibold text-cyan-hi hover:underline"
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
					<div class="animate-panel-in flex flex-col gap-2 border-t border-border px-3.5 py-3 sm:px-4">
						<span class="font-heading text-xs font-semibold text-fg-secondary">
							Storage Footprint
						</span>
						<SegmentedBar segments={storageFootprint.segments} />
					</div>
				{/if}
			</section>

			<!-- Section Cards Header + Sort / Grouping Controls -->
			<div use:smoothResize class="flex flex-col gap-3">
				<div class={cn('flex flex-wrap items-center justify-between gap-2', visibleLibraries.length <= 1 && !canGroupByServer && 'sr-only')}>
					<h2 class="font-heading text-sm font-semibold text-fg-primary">
						Sections
					</h2>
					{#if visibleLibraries.length > 1 || canGroupByServer}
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
											? 'border-cyan/60 bg-cyan-soft font-semibold text-cyan-hi'
											: 'border-border bg-surface text-fg-secondary hover:border-border-strong hover:text-fg-primary'
									)}
								>
									<Server class="h-3.5 w-3.5 shrink-0" aria-hidden="true" />
									By server
								</button>
							{/if}
							{#if visibleLibraries.length > 1}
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
					class="flex flex-col gap-4 rounded-xl border border-border bg-surface p-4 shadow-xs dark:shadow-none"
				>
					<div class="flex flex-col gap-3 sm:flex-row sm:items-center sm:justify-between">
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
						<div role="alert" class="rounded-lg border border-danger/50 bg-danger-soft px-3.5 py-2.5 text-xs text-danger">
							{storageRoiError}
						</div>
					{:else if loadingStorageRoi && !storageRoi}
						<div class="grid grid-cols-1 gap-3 sm:grid-cols-3">
							{#each [0, 1, 2] as idx (idx)}
								<div class="flex flex-col gap-2 rounded-xl border border-border bg-elevated/40 p-3.5">
									<div class="h-3.5 w-24 animate-pulse rounded bg-subtle"></div>
									<div class="h-7 w-28 animate-pulse rounded bg-subtle"></div>
									<div class="h-3.5 w-36 animate-pulse rounded bg-subtle"></div>
								</div>
							{/each}
						</div>
					{:else if storageRoi}
						<div class={cn('flex flex-col gap-4 transition-opacity duration-150', loadingStorageRoi && 'opacity-65')}>
							<div class="grid grid-cols-1 gap-3 sm:grid-cols-3">
								<KpiCard
									label="Watch Efficiency"
									value={formatWatchHoursPerTiB(storageRoi.watchHoursPerTiB)}
									subtitle={storageRoi.totalSizeBytes > 0
										? `${formatBytes(storageRoi.totalSizeBytes)} cached across ${formatCount(storageRoi.itemCount, 'item', 'items')}`
										: 'Run a deep sync to populate file sizes'}
								/>
								<KpiCard
									label="Active Storage"
									value={formatRoiActivePercent(storageRoi.activePercent)}
									subtitle={formatStorageActivitySubtitle(storageRoi)}
								>
									{#snippet extra()}
										{#if overviewActivitySlices.length > 0}
											<div
												aria-hidden="true"
												class="flex h-1.5 w-full overflow-hidden rounded-full bg-subtle"
											>
												{#each overviewActivitySlices as slice (slice.key)}
													<div
														class={cn('h-full transition-[width] duration-300 motion-reduce:transition-none', slice.colorClass)}
														style:width={`${Math.max(slice.percent, 1)}%`}
														title={`${slice.label}: ${formatBytes(slice.bytes)} (${formatStatPercent(slice.percent, 1)})`}
													></div>
												{/each}
											</div>
										{/if}
									{/snippet}
								</KpiCard>
								<KpiCard
									label="Watch Time"
									value={formatRoiWatchTime(storageRoi.watchDurationSec)}
									subtitle={storageRoi.playCount > 0
										? `${formatCount(storageRoi.playCount, 'play', 'plays')} in ${formatStorageRoiWindowLabel(storageRoi.range).toLowerCase()}`
										: `No plays recorded in ${formatStorageRoiWindowLabel(storageRoi.range).toLowerCase()}`}
								/>
							</div>

							{#if sortedRoiSections.length > 0}
								<div class="overflow-hidden rounded-xl border border-border bg-surface">
									<div class="overflow-x-auto">
										<table class="w-full border-collapse text-left">
											<thead>
												<tr class="border-b border-border bg-elevated font-heading text-xs font-semibold text-fg-muted">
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
																	'group inline-flex w-full cursor-pointer items-center gap-1 px-3.5 py-2.5 transition-colors hover:text-fg-primary focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-focus-ring',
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
												{#each sortedRoiSections as sec (libraryKey(sec))}
													{@const Icon = sectionIcon(sec.sectionType)}
													{@const showRowBadge = serversStore.hasMultipleServers || serversStore.isDisconnected(sec.serverId)}
													<tr class="transition-colors hover:bg-elevated/60">
														<td class="px-3.5 py-2.5">
															<div class="flex min-w-0 flex-col gap-1">
																<div class="flex flex-wrap items-center gap-2">
																	<a
																		href={libraryHref(sec, 'hygiene')}
																		class="inline-flex min-h-6 items-center gap-1.5 font-heading text-xs font-semibold text-fg-primary hover:text-cyan-hi hover:underline"
																	>
																		<Icon class="h-3.5 w-3.5 shrink-0 text-fg-muted" aria-hidden="true" />
																		<span class="truncate">{sec.title}</span>
																	</a>
																	{#if showRowBadge}
																		<ServerBadge
																			serverId={sec.serverId}
																			serverType={sec.serverType}
																			serverName={sec.serverName}
																		/>
																	{/if}
																</div>
																<div class="flex flex-wrap items-center gap-x-2 gap-y-0.5 font-mono text-xs text-fg-muted tabular-nums md:hidden">
																	<span>{formatRoiWatchTime(sec.watchDurationSec)} watched</span>
																	<span>·</span>
																	<span>{formatRoiActivePercent(sec.activePercent)} active</span>
																	<span>·</span>
																	<span>{formatRoiActivePercent(sec.neverPlayedPercent)} never played</span>
																</div>
															</div>
														</td>
														<td class="whitespace-nowrap px-3.5 py-2.5 text-right font-mono text-xs text-fg-secondary tabular-nums">
															{sec.totalSizeBytes > 0 ? formatBytes(sec.totalSizeBytes) : '—'}
														</td>
														<td class="hidden whitespace-nowrap px-3.5 py-2.5 text-right font-mono text-xs text-fg-secondary tabular-nums md:table-cell">
															{formatRoiWatchTime(sec.watchDurationSec)}
														</td>
														<td class="whitespace-nowrap px-3.5 py-2.5 text-right font-mono text-xs font-semibold text-fg-primary tabular-nums">
															{formatWatchHoursPerTiB(sec.watchHoursPerTiB)}
														</td>
														<td class="hidden whitespace-nowrap px-3.5 py-2.5 text-right font-mono text-xs text-fg-secondary tabular-nums md:table-cell">
															{formatRoiActivePercent(sec.activePercent)}
														</td>
														<td
															class="hidden whitespace-nowrap px-3.5 py-2.5 text-right font-mono text-xs text-fg-secondary tabular-nums md:table-cell"
															title={sec.totalSizeBytes > 0 ? `${formatBytes(sec.neverPlayedSizeBytes)} never played · ${formatBytes(sec.archiveSizeBytes)} archive` : undefined}
														>
															{formatRoiActivePercent(sec.neverPlayedPercent)}
														</td>
													</tr>
												{/each}
											</tbody>
										</table>
									</div>
								</div>
							{:else}
								<EmptyState
									compact
									title="No storage ROI data yet"
									description="Run a deep library sync so Miru can compare file sizes against watch history."
									class="py-6"
								/>
							{/if}

							{#if storageRoi.qualityTiers.length > 0}
								<StorageRoiQualityTiers tiers={storageRoi.qualityTiers} />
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
									: `Across ${formatCount(visibleLibraries.length, 'library', 'libraries')}`}
							</span>
						</div>
						{#if recentDisplayCards.length > RECENT_COLLAPSED_COUNT}
							<button
								type="button"
								onclick={() => (showAllRecent = !showAllRecent)}
								class="inline-flex min-h-6 cursor-pointer items-center font-heading text-xs font-semibold text-cyan-hi hover:underline"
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
									<p class="truncate font-heading text-xs font-semibold text-fg-primary group-hover:text-cyan-hi group-hover:underline">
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
