<script lang="ts">
	import { onDestroy } from 'svelte';
	import ArrowDown from '@lucide/svelte/icons/arrow-down';
	import ArrowUp from '@lucide/svelte/icons/arrow-up';
	import ArrowUpDown from '@lucide/svelte/icons/arrow-up-down';
	import Download from '@lucide/svelte/icons/download';
	import HardDrive from '@lucide/svelte/icons/hard-drive';
	import LayoutGrid from '@lucide/svelte/icons/layout-grid';
	import Sparkles from '@lucide/svelte/icons/sparkles';
	import Table2 from '@lucide/svelte/icons/table-2';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type {
		LibraryStatsResponse,
		RecentMediaItemResponse,
		SectionStorageRoiResponse,
		StaleMediaItemResponse,
		StaleMediaListResponse,
		StaleMediaSort,
		StorageRoiRange
	} from '$api/types';
	import Tag from '$components/ui/Tag.svelte';
	import Button from '$components/ui/Button.svelte';
	import Timestamp from '$components/ui/Timestamp.svelte';
	import EmptyState from '$components/ui/EmptyState.svelte';
	import SegmentedControl, { type SegmentOption } from '$components/ui/SegmentedControl.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import BarChart, { type BarPoint } from '$components/miru/BarChart.svelte';
	import KpiCard from '$components/miru/KpiCard.svelte';
	import ProxiedImage from '$components/miru/ProxiedImage.svelte';
	import SegmentedBar, { type ShareSegment } from '$components/miru/SegmentedBar.svelte';
	import ServerBadge from '$components/miru/ServerBadge.svelte';
	import StorageRoiQualityTiers from '$components/miru/StorageRoiQualityTiers.svelte';
	import { smoothResize } from '$lib/actions/smoothResize';
	import { createMiruQuery, queryKeys } from '$lib/query/createMiruQuery.svelte';
	import { groupRecentMediaItems } from '$lib/recentMedia';
	import {
		buildStorageActivitySlices,
		formatRoiActivePercent,
		formatRoiWatchTime,
		formatStorageActivitySubtitle,
		formatStorageRoiWindowLabel,
		formatWatchHoursPerTiB,
		STORAGE_ROI_RANGE_OPTIONS
	} from '$lib/storageRoi';
	import {
		buildStaleMediaCsv,
		formatStaleDisplayTitle,
		resolveStaleServerInfo,
		sortStaleMediaItems,
		staleMediaCsvFilename,
		type StaleServerFallback,
		type StaleSortDirection,
		type StaleTableSortField
	} from '$lib/staleMediaCsv';
	import { authStore } from '$stores/auth.svelte';
	import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
	import { preferencesStore } from '$stores/preferences.svelte';
	import { serversStore } from '$stores/servers.svelte';
	import {
		cn,
		formatBytes,
		formatCalendarDate,
		formatCatalogDuration,
		formatCount,
		formatStatPercent,
		getCalendarDateAxisParts,
		statBarWidth
	} from '$lib/utils';

	type SectionTab = 'overview' | 'hygiene';

	type Props = {
		stats: LibraryStatsResponse;
		recentItems: RecentMediaItemResponse[];
		loadingSection?: boolean;
		initialTab?: SectionTab;
	};

	let { stats, recentItems, loadingSection = false, initialTab = 'overview' }: Props = $props();

	type StaleViewMode = 'table' | 'cards';
	let activeTab = $state<SectionTab>('overview');
	let animateTabPanel = $state(false);
	let appliedInitialTab: SectionTab | null = null;
	$effect.pre(() => {
		if (initialTab !== appliedInitialTab) {
			appliedInitialTab = initialTab;
			activeTab = initialTab;
		}
	});
	// The hygiene report covers the whole server's playback and is only useful to someone who can delete media.
	const showHygiene = $derived(authStore.isAdmin && activeTab === 'hygiene');
	const isMusicSection = $derived(stats.section.sectionType.toLowerCase() === 'artist');
	const isVideoSection = $derived(
		!isMusicSection && stats.section.sectionType.toLowerCase() !== 'photo'
	);
	const STALE_PAGE_SIZE = 100;
	const STALE_EXPORT_BATCH_SIZE = 500;

	let roiRange = $state<StorageRoiRange>('90d');
	let unwatchedDays = $state<number>(180);
	let staleSort = $state<StaleMediaSort>('size_desc');
	let staleView = $state<StaleViewMode>('table');
	let tableSortField = $state<StaleTableSortField>('size');
	let tableSortDir = $state<StaleSortDirection>('desc');
	let loadingMoreStale = $state(false);
	let exportingCsv = $state(false);
	let staleLoadMoreError = $state<string | null>(null);
	let staleExportError = $state<string | null>(null);

	const VIEW_OPTIONS: ReadonlyArray<SegmentOption<SectionTab>> = [
		{ value: 'overview', label: 'Overview & Recent', icon: Sparkles },
		{ value: 'hygiene', label: 'Hygiene & ROI', icon: HardDrive }
	];

	const STALE_VIEW_OPTIONS: ReadonlyArray<SegmentOption<StaleViewMode>> = [
		{ value: 'table', label: 'Table', icon: Table2 },
		{ value: 'cards', label: 'Cards', icon: LayoutGrid }
	];

	const THRESHOLD_OPTIONS: ReadonlyArray<SegmentOption<number>> = [
		{ value: 90, label: '90d' },
		{ value: 180, label: '180d' },
		{ value: 365, label: '365d' },
		{ value: 0, label: 'Never played' }
	];

	const SORT_OPTIONS: ReadonlyArray<{ value: StaleMediaSort; label: string }> = [
		{ value: 'size_desc', label: 'Largest first' },
		{ value: 'age_desc', label: 'Oldest first' }
	];

	const STALE_COLUMNS: ReadonlyArray<{
		field: StaleTableSortField;
		label: string;
		alignRight?: boolean;
		hideOnMobile?: boolean;
	}> = [
		{ field: 'title', label: 'Title' },
		{ field: 'server', label: 'Server', hideOnMobile: true },
		{ field: 'size', label: 'Size', alignRight: true },
		{ field: 'added', label: 'Added', hideOnMobile: true },
		{ field: 'last_played', label: 'Last Played', hideOnMobile: true }
	];

	const INITIAL_STALE_SORT_DIR: Record<StaleTableSortField, StaleSortDirection> = {
		title: 'asc',
		server: 'asc',
		size: 'desc',
		added: 'asc',
		last_played: 'asc'
	};

	function getServerFallback(serverId?: string | null): StaleServerFallback {
		const targetId = serverId ?? stats.section.serverId;
		const storeServer = serversStore.byId(targetId);
		return {
			serverId: stats.section.serverId,
			serverName: stats.section.serverName ?? storeServer?.name ?? null,
			serverType: stats.section.serverType ?? storeServer?.serverType ?? null
		};
	}

	function selectStalePresetSort(next: StaleMediaSort) {
		staleSort = next;
		if (next === 'age_desc') {
			tableSortField = 'added';
			tableSortDir = 'asc';
		} else {
			tableSortField = 'size';
			tableSortDir = 'desc';
		}
	}

	function toggleStaleColumnSort(field: StaleTableSortField) {
		if (tableSortField === field) {
			tableSortDir = tableSortDir === 'desc' ? 'asc' : 'desc';
		} else {
			tableSortField = field;
			tableSortDir = INITIAL_STALE_SORT_DIR[field];
		}
		if (field === 'size') {
			staleSort = tableSortDir === 'desc' ? 'size_desc' : 'size_asc';
		} else if (field === 'added') {
			// Backend AGE_DESC orders oldest/earliest first; AGE_ASC orders newest first.
			staleSort = tableSortDir === 'asc' ? 'age_desc' : 'age_asc';
		}
	}

	function openStaleItemDetails(item: StaleMediaItemResponse) {
		const sid = item.serverId ?? stats.section.serverId;
		void mediaDetailsModal.open(item.ratingKey, sid ? { serverId: sid } : undefined);
	}

	const displayedStaleItems = $derived.by(() =>
		staleReport
			? sortStaleMediaItems(staleReport.items, tableSortField, tableSortDir, getServerFallback())
			: []
	);

	// A library section normally belongs to one server; only show the Server column when rows actually span servers.
	const hasMultipleStaleServers = $derived.by(() => {
		if (!staleReport || staleReport.items.length === 0) return false;
		const serverKeys = new Set<string>();
		for (const item of staleReport.items) {
			const resolved = resolveStaleServerInfo(item, getServerFallback(item.serverId));
			serverKeys.add(resolved.id || resolved.name);
			if (serverKeys.size > 1) return true;
		}
		return false;
	});

	const visibleStaleColumns = $derived(
		hasMultipleStaleServers ? STALE_COLUMNS : STALE_COLUMNS.filter((col) => col.field !== 'server')
	);

	const paletteColors = ['bg-chart-1', 'bg-chart-2', 'bg-chart-3', 'bg-chart-4', 'bg-fg-muted'];

	function mapToDist(map: Record<string, number> | undefined): ShareSegment[] {
		const entries = Object.entries(map ?? {})
			.filter(([, count]) => count > 0)
			.sort((a, b) => b[1] - a[1])
			.slice(0, 5);
		const total = entries.reduce((sum, [, c]) => sum + c, 0);
		return entries.map(([name, count], idx) => {
			const percent = total > 0 ? (count / total) * 100 : 0;
			return {
				name,
				percent,
				colorClass: paletteColors[idx % paletteColors.length],
				title: `${name}: ${count} (${formatStatPercent(percent)})`
			};
		});
	}

	const resDist = $derived(mapToDist(stats.byResolution));
	const videoDist = $derived(mapToDist(stats.byVideoCodec));
	const audioDist = $derived(mapToDist(stats.byAudioCodec));

	const GROWTH_UNITS: Record<string, { one: string; many: string }> = {
		movie: { one: 'movie', many: 'movies' },
		show: { one: 'episode', many: 'episodes' },
		artist: { one: 'track', many: 'tracks' }
	};
	const growthUnit = $derived(GROWTH_UNITS[stats.section.sectionType] ?? { one: 'item', many: 'items' });

	const growthBars = $derived.by<BarPoint[]>(() =>
		stats.growth.map((day, idx) => {
			const axis = getCalendarDateAxisParts(day.date, idx > 0 ? stats.growth[idx - 1].date : null);
			const changes = [
				day.added > 0 ? `${growthCount(day.added)} added` : null,
				day.removed > 0 ? `${growthCount(day.removed)} removed` : null
			];
			return {
				id: day.date,
				label: axis.dayLabel,
				subLabel: axis.monthLabel,
				value: day.added,
				segments: [{ label: 'Added', value: day.added, colorClass: 'bg-chart-1' }],
				negative: { label: 'Removed', value: day.removed, colorClass: 'bg-chart-2' },
				ariaLabel: `${formatCalendarDate(day.date, preferencesStore.prefs.dateFormat)}: ${changes.filter(Boolean).join(', ')}`
			};
		})
	);

	function growthCount(count: number): string {
		return `${count.toLocaleString()} ${count === 1 ? growthUnit.one : growthUnit.many}`;
	}

	function formatSizeDelta(bytes: number): string {
		if (bytes === 0) return 'No size change';
		return `${bytes > 0 ? '+' : '−'}${formatBytes(Math.abs(bytes))}`;
	}

	function sameStaleSection(prevKey: string, nextKey: string): boolean {
		// libraries:stale:<serverId>:<sectionKey>:<days>:<sort>
		const prevParts = prevKey.split(':');
		const nextParts = nextKey.split(':');
		return prevParts[2] === nextParts[2] && prevParts[3] === nextParts[3];
	}

	function sameRoiSection(prevKey: string, nextKey: string): boolean {
		// libraries:section-storage-roi:<serverId>:<sectionKey>:<range>
		const prevParts = prevKey.split(':');
		const nextParts = nextKey.split(':');
		return prevParts[2] === nextParts[2] && prevParts[3] === nextParts[3];
	}

	const sectionRoiQuery = createMiruQuery<SectionStorageRoiResponse>(() => {
		const sectionKey = stats.section.sectionKey;
		const normalizedServerId = stats.section.serverId?.trim() || null;
		const range = roiRange;
		return {
			key:
				showHygiene && sectionKey
					? queryKeys.librarySectionStorageRoi(sectionKey, normalizedServerId, range)
					: null,
			enabled: showHygiene && Boolean(sectionKey),
			keepPreviousData: sameRoiSection,
			fallbackError: 'Failed to load section storage ROI',
			fetcher: (signal) =>
				api
					.GET('/api/v1/libraries/{id}/storage-roi', {
						params: {
							path: { id: sectionKey },
							query: {
								range,
								...(normalizedServerId ? { serverId: normalizedServerId } : {})
							}
						},
						signal
					})
					.then(unwrap)
		};
	});

	const sectionRoi = $derived(sectionRoiQuery.data);
	const loadingSectionRoi = $derived(sectionRoiQuery.fetching);
	const sectionRoiError = $derived(sectionRoiQuery.error);
	const sectionActivitySlices = $derived(sectionRoi ? buildStorageActivitySlices(sectionRoi) : []);

	const staleQuery = createMiruQuery<StaleMediaListResponse>(() => {
		const sectionKey = stats.section.sectionKey;
		const normalizedServerId = stats.section.serverId?.trim() || null;
		const days = unwatchedDays;
		const sort = staleSort;
		return {
			key: showHygiene && sectionKey ? queryKeys.libraryStale(sectionKey, normalizedServerId, days, sort) : null,
			enabled: showHygiene && Boolean(sectionKey),
			cache: false,
			keepPreviousData: sameStaleSection,
			fallbackError: 'Failed to load stale media report',
			fetcher: (signal) =>
				api
					.GET('/api/v1/libraries/{id}/stale', {
						params: {
							path: { id: sectionKey },
							query: {
								...(normalizedServerId ? { serverId: normalizedServerId } : {}),
								unwatchedDays: days,
								sort,
								limit: STALE_PAGE_SIZE,
								offset: 0
							}
						},
						signal
					})
					.then(unwrap)
		};
	});

	const staleReport = $derived(staleQuery.data);
	const loadingStale = $derived(staleQuery.fetching);
	const staleError = $derived(staleQuery.error);

	let loadMoreAbort: AbortController | null = null;
	function abortLoadMore() {
		if (loadMoreAbort) {
			loadMoreAbort.abort();
			loadMoreAbort = null;
		}
	}

	onDestroy(abortLoadMore);

	$effect(() => {
		void stats.section.sectionKey;
		void stats.section.serverId;
		void unwatchedDays;
		void staleSort;
		void showHygiene;
		abortLoadMore();
		loadingMoreStale = false;
		staleLoadMoreError = null;
		staleExportError = null;
	});

	async function loadMoreStaleMedia() {
		if (loadingStale || loadingMoreStale || !staleReport) return;
		if (staleReport.items.length >= staleReport.totalStaleCount) return;

		const sectionKey = stats.section.sectionKey;
		const normalizedServerId = stats.section.serverId?.trim() || undefined;
		const expectedKey = queryKeys.libraryStale(sectionKey, normalizedServerId ?? null, unwatchedDays, staleSort);
		const offset = staleReport.items.length;

		abortLoadMore();
		const controller = new AbortController();
		loadMoreAbort = controller;
		loadingMoreStale = true;
		staleLoadMoreError = null;
		try {
			const page = unwrap(
				await api.GET('/api/v1/libraries/{id}/stale', {
					params: {
						path: { id: sectionKey },
						query: {
							...(normalizedServerId ? { serverId: normalizedServerId } : {}),
							unwatchedDays,
							sort: staleSort,
							limit: STALE_PAGE_SIZE,
							offset
						}
					},
					signal: controller.signal
				})
			);
			if (loadMoreAbort !== controller || controller.signal.aborted || staleQuery.dataKey !== expectedKey || !staleReport) {
				return;
			}
			const existingKeys = new Set(staleReport.items.map((item) => `${item.serverId ?? ''}:${item.ratingKey}`));
			const appended = page.items.filter((item) => !existingKeys.has(`${item.serverId ?? ''}:${item.ratingKey}`));
			staleQuery.setData({
				...page,
				items: [...staleReport.items, ...appended]
			});
		} catch (e) {
			if (loadMoreAbort !== controller || controller.signal.aborted) return;
			staleLoadMoreError = e instanceof MiruApiError ? e.detail : 'Failed to load more stale media';
		} finally {
			if (loadMoreAbort === controller) {
				loadMoreAbort = null;
				loadingMoreStale = false;
			}
		}
	}

	async function exportStaleCsv() {
		if (!staleReport || exportingCsv || loadingStale || staleReport.totalStaleCount === 0) return;

		const sectionKey = stats.section.sectionKey;
		const normalizedServerId = stats.section.serverId?.trim() || undefined;
		const days = unwatchedDays;
		const sort = staleSort;

		exportingCsv = true;
		staleExportError = null;
		try {
			let allItems: StaleMediaItemResponse[];
			if (staleReport.items.length >= staleReport.totalStaleCount) {
				allItems = [...staleReport.items];
			} else {
				allItems = [];
				const seenKeys = new Set<string>();
				let offset = 0;
				let expectedTotal = staleReport.totalStaleCount;
				while (allItems.length < expectedTotal && offset < 100_000) {
					const batch = unwrap(
						await api.GET('/api/v1/libraries/{id}/stale', {
							params: {
								path: { id: sectionKey },
								query: {
									...(normalizedServerId ? { serverId: normalizedServerId } : {}),
									unwatchedDays: days,
									sort,
									limit: STALE_EXPORT_BATCH_SIZE,
									offset
								}
							}
						})
					);
					expectedTotal = batch.totalStaleCount;
					if (batch.items.length === 0) break;
					for (const item of batch.items) {
						const scopedKey = `${item.serverId ?? ''}:${item.ratingKey}`;
						if (!seenKeys.has(scopedKey)) {
							seenKeys.add(scopedKey);
							allItems.push(item);
						}
					}
					offset += batch.items.length;
				}
			}

			const fallback = getServerFallback();
			const sorted = sortStaleMediaItems(allItems, tableSortField, tableSortDir, fallback);
			const csv = buildStaleMediaCsv(sorted, fallback);
			const filename = staleMediaCsvFilename(stats.section.title, days);
			const blob = new Blob([csv], { type: 'text/csv;charset=utf-8' });
			const url = URL.createObjectURL(blob);
			try {
				const link = document.createElement('a');
				link.href = url;
				link.download = filename;
				link.style.display = 'none';
				document.body.appendChild(link);
				link.click();
				link.remove();
			} finally {
				URL.revokeObjectURL(url);
			}
		} catch (e) {
			staleExportError = e instanceof MiruApiError ? e.detail : 'Failed to export stale media CSV';
		} finally {
			exportingCsv = false;
		}
	}

	const recentDisplayCards = $derived(
		groupRecentMediaItems(recentItems, {
			sectionType: stats.section.sectionType,
			fallbackServerId: stats.section.serverId
		})
	);
</script>

<!-- Section View Mode Switcher (Overview vs Hygiene & ROI) -->
{#if authStore.isAdmin}
	<div class="flex flex-wrap items-center justify-between gap-3">
		<SegmentedControl
			options={VIEW_OPTIONS}
			value={activeTab}
			onchange={(next) => {
				animateTabPanel = true;
				activeTab = next;
			}}
			label="Library view"
			role="tablist"
			idPrefix="library-section"
		/>
	</div>
{/if}

{#if !showHygiene}
	<!-- Breakdown + Growth Row -->
	<div
		role={authStore.isAdmin ? 'tabpanel' : undefined}
		id={authStore.isAdmin ? 'library-section-panel-overview' : undefined}
		aria-labelledby={authStore.isAdmin ? 'library-section-tab-overview' : undefined}
		class={cn('flex flex-col gap-5', animateTabPanel && 'animate-panel-in')}
	>
	<section class="grid grid-cols-1 gap-4 lg:grid-cols-12">
		<div use:smoothResize class="flex flex-col gap-4 rounded-xl border border-border bg-surface p-4 shadow-xs lg:col-span-7 dark:shadow-none">
			<div class="flex items-center justify-between gap-2">
				<h2 class="font-heading text-sm font-semibold text-fg-primary">
					{stats.section.title} · Technical Breakdown
				</h2>
			</div>

			{#each isMusicSection
				? [{ title: 'Audio Codec', rows: audioDist }]
				: [
					{ title: 'Video Resolution', rows: resDist },
					{ title: 'Video Codec', rows: videoDist },
					{ title: 'Audio Codec', rows: audioDist }
				] as group (group.title)}
				<div class="flex flex-col gap-1.5">
					<span class="font-heading text-xs font-semibold text-fg-secondary">
						{group.title}
					</span>
					{#if group.rows.length === 0}
						<p class="text-xs text-fg-muted">Run a deep scan to populate codec breakdown.</p>
					{:else}
						<SegmentedBar segments={group.rows} />
					{/if}
				</div>
			{/each}
		</div>

		<div use:smoothResize class="flex flex-col justify-between gap-4 rounded-xl border border-border bg-surface p-4 shadow-xs lg:col-span-5 dark:shadow-none">
			<div class="flex items-start justify-between gap-2">
				<div>
					<h2 class="font-heading text-sm font-semibold text-fg-primary">Growth History</h2>
					<p class="text-xs text-fg-muted text-pretty first-letter:uppercase">
						{growthUnit.many} added and removed per day&nbsp;(UTC)
					</p>
				</div>
				{#if growthBars.length > 0}
					<div class="flex shrink-0 items-center gap-3 text-xs text-fg-secondary">
						<span class="inline-flex items-center gap-1.5">
							<span class="h-2 w-2 rounded-full bg-chart-1"></span>Added
						</span>
						<span class="inline-flex items-center gap-1.5">
							<span class="h-2 w-2 rounded-full bg-chart-2"></span>Removed
						</span>
					</div>
				{/if}
			</div>

			<BarChart
				points={growthBars}
				heightClass="h-32"
				barClass="max-w-12"
				highlightPeak={false}
				loading={loadingSection}
				loadingMessage="Loading growth history…"
				emptyMessage="No additions or removals recorded yet"
			>
				{#snippet detail(_point, idx)}
					{@const day = stats.growth[idx]}
					{#if day}
						<div class="flex flex-col gap-1.5 text-xs">
							<span class="font-mono text-xs font-semibold text-fg-primary">
								{formatCalendarDate(day.date, preferencesStore.prefs.dateFormat)}
							</span>
							{#if day.added > 0}
								<span class="inline-flex items-center gap-1.5 text-fg-secondary">
									<span class="h-2 w-2 rounded-full bg-chart-1"></span>
									+{growthCount(day.added)} added
								</span>
							{/if}
							{#if day.removed > 0}
								<span class="inline-flex items-center gap-1.5 text-fg-secondary">
									<span class="h-2 w-2 rounded-full bg-chart-2"></span>
									−{growthCount(day.removed)} removed
								</span>
							{/if}
							<span class="font-mono text-xs text-fg-muted tabular-nums">
								{formatSizeDelta(day.sizeDeltaBytes)}
							</span>
						</div>
					{/if}
				{/snippet}
			</BarChart>

			<div class="flex items-center justify-between rounded-lg bg-elevated px-3 py-2 text-xs">
				<span class="text-fg-secondary">
					Runtime: <span class="font-mono tabular-nums">{formatCatalogDuration(Math.floor(stats.section.totalDurationMs / 1000))}</span>
				</span>
				<span class="font-mono font-semibold text-accent-hi tabular-nums">{formatBytes(stats.section.totalSizeBytes)}</span>
			</div>
		</div>
	</section>

	<!-- Recently Added Poster Grid -->
	<section class="flex flex-col gap-3 rounded-xl border border-border bg-surface p-4 shadow-xs dark:shadow-none">
		<div class="flex items-center justify-between gap-2">
			<h2 class="font-heading text-sm font-semibold text-fg-primary">
				Recently Added · {stats.section.title}
			</h2>
		</div>

		{#if recentDisplayCards.length === 0}
			<EmptyState compact title="Nothing added to this section yet" class="py-8" />
		{:else}
			<div class="grid grid-cols-2 gap-3 sm:grid-cols-3 md:grid-cols-4 lg:grid-cols-6">
				{#each recentDisplayCards as card (card.key)}
					{@const item = card.item}
					{@const isMultiEpisodeGroup = Boolean(card.seriesTitle) && card.episodeCount > 1}
					{@const displayTitle = isMultiEpisodeGroup ? card.seriesTitle! : item.title}
					{@const normalizedType = item.mediaType.toLowerCase()}
					{@const isMusicItem = normalizedType === 'track' || normalizedType === 'album' || normalizedType === 'artist'}
					<button
						type="button"
						onclick={() => {
							const sid = item.serverId ?? stats.section.serverId;
							void mediaDetailsModal.open(item.ratingKey, sid ? { serverId: sid } : undefined);
						}}
						class="group flex cursor-pointer flex-col gap-1.5 text-left"
					>
						<ProxiedImage
							src={item.thumbUrl}
							serverId={item.serverId ?? stats.section.serverId}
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
								{#if item.fileSizeBytes}<span class="font-mono tabular-nums">{formatBytes(item.fileSizeBytes)}</span> · {/if}<Timestamp at={item.addedAtMs} />
							</p>
						{/if}
					</button>
				{/each}
			</div>
		{/if}
	</section>
	</div>
{:else}
	<!-- Stale / Unwatched Media Hygiene Tab -->
	<div
		role="tabpanel"
		id="library-section-panel-hygiene"
		aria-labelledby="library-section-tab-hygiene"
		class={cn('flex flex-col gap-5', animateTabPanel && 'animate-panel-in')}
	>
		<!-- Section Storage ROI Card -->
		<section
			use:smoothResize
			aria-label="Section storage ROI"
			class="overflow-hidden rounded-xl border border-border bg-surface shadow-xs dark:shadow-none"
		>
			<div class="flex flex-col gap-3 border-b border-border px-4 py-3.5 sm:flex-row sm:items-center sm:justify-between">
				<div class="min-w-0">
					<h2 class="font-heading text-sm font-semibold text-fg-primary">
						Storage ROI · {stats.section.title}
					</h2>
					<p class="text-xs text-fg-muted text-pretty">
						Watch hours vs. disk footprint · {formatStorageRoiWindowLabel(roiRange)}
					</p>
				</div>
				<SegmentedControl
					options={STORAGE_ROI_RANGE_OPTIONS}
					value={roiRange}
					onchange={(next) => (roiRange = next)}
					label="Section storage ROI watch window"
					mono
				/>
			</div>

			{#if sectionRoiError}
				<div class="p-4">
					<div role="alert" class="rounded-lg border border-danger/50 bg-danger-soft px-3.5 py-2.5 text-xs text-danger">
						{sectionRoiError}
					</div>
				</div>
			{:else if loadingSectionRoi && !sectionRoi}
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
			{:else if sectionRoi}
				<div class={cn('flex flex-col transition-opacity duration-150', loadingSectionRoi && 'opacity-65')}>
					<div class="grid grid-cols-1 divide-y divide-border md:grid-cols-3 md:divide-x md:divide-y-0">
						<div class="flex flex-col gap-1.5 px-4 py-3.5">
							<span class="font-heading text-xs font-semibold text-fg-secondary">
								Watch Efficiency
							</span>
							<p class="font-mono text-2xl font-bold leading-none tracking-tight text-fg-primary tabular-nums">
								{formatWatchHoursPerTiB(sectionRoi.watchHoursPerTiB)}
							</p>
							<p class="mt-auto pt-0.5 text-xs text-fg-muted">
								{sectionRoi.totalSizeBytes > 0
									? `${formatBytes(sectionRoi.totalSizeBytes)} across ${formatCount(sectionRoi.itemCount, 'item', 'items')}`
									: 'Run a deep sync to populate file sizes'}
							</p>
						</div>
						<div class="flex flex-col gap-1.5 px-4 py-3.5">
							<span class="font-heading text-xs font-semibold text-fg-secondary">
								Active Storage
							</span>
							<p class="font-mono text-2xl font-bold leading-none tracking-tight text-fg-primary tabular-nums">
								{formatRoiActivePercent(sectionRoi.activePercent)}
							</p>
							{#if sectionActivitySlices.length > 0}
								<div
									aria-hidden="true"
									class="flex h-1.5 w-full gap-0.5 overflow-hidden rounded-full bg-subtle"
								>
									{#each sectionActivitySlices as slice (slice.key)}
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
								{formatStorageActivitySubtitle(sectionRoi)}
							</p>
						</div>
						<div class="flex flex-col gap-1.5 px-4 py-3.5">
							<span class="font-heading text-xs font-semibold text-fg-secondary">
								Watch Time
							</span>
							<p class="font-mono text-2xl font-bold leading-none tracking-tight text-fg-primary tabular-nums">
								{formatRoiWatchTime(sectionRoi.watchDurationSec)}
							</p>
							<p class="mt-auto pt-0.5 text-xs text-fg-muted">
								{sectionRoi.playCount > 0
									? `${formatCount(sectionRoi.playCount, 'play', 'plays')} in ${formatStorageRoiWindowLabel(sectionRoi.range).toLowerCase()}`
									: `No plays recorded in ${formatStorageRoiWindowLabel(sectionRoi.range).toLowerCase()}`}
							</p>
						</div>
					</div>

					{#if isVideoSection && sectionRoi.qualityTiers.length > 0}
						<div class="border-t border-border px-4 py-3.5">
							<StorageRoiQualityTiers tiers={sectionRoi.qualityTiers} compact />
						</div>
					{/if}
				</div>
			{/if}
		</section>

		<!-- Reclaimable Storage KPI Strip -->
		<div class={cn('grid grid-cols-1 gap-3 transition-opacity duration-150 sm:grid-cols-3', loadingStale && staleReport && 'opacity-65')}>
			<KpiCard
				label="Reclaimable Storage"
				value={staleReport ? formatBytes(staleReport.totalReclaimableBytes) : '—'}
				subtitle={`Across ${formatCount(staleReport?.totalStaleCount ?? 0, 'matching item', 'matching items')} in ${stats.section.title}`}
			/>
			<KpiCard
				label={isMusicSection ? 'Unplayed Items' : 'Stale Items'}
				value={staleReport ? staleReport.totalStaleCount.toLocaleString() : '—'}
				subtitle={unwatchedDays === 0
					? 'Threshold: Never played'
					: `Threshold: ${isMusicSection ? 'Unplayed' : 'Unwatched'} ≥ ${unwatchedDays} days`}
			/>
			<KpiCard
				label="Never Played"
				value={staleReport ? staleReport.neverPlayedCount.toLocaleString() : '—'}
				subtitle="No plays recorded in Miru"
			/>
		</div>

		<section class="flex flex-col gap-3.5">
			<!-- Heading + Export row -->
			<div class="flex flex-col gap-3 sm:flex-row sm:items-start sm:justify-between">
				<div class="min-w-0">
					<h2 class="font-heading text-sm font-semibold text-fg-primary">
						{isMusicSection ? 'Stale & Unplayed Media' : 'Stale & Unwatched Media'} · {stats.section.title}
					</h2>
					<p class="text-xs text-fg-muted text-pretty">
						Items {isMusicSection ? 'unplayed' : 'unwatched'} past the threshold below, ranked by reclaimable disk space.
					</p>
				</div>

				<Button
					variant="outline"
					size="sm"
					class="shrink-0 self-start"
					disabled={exportingCsv || loadingStale || !staleReport || staleReport.totalStaleCount === 0}
					onclick={() => void exportStaleCsv()}
				>
					<Download class="h-3.5 w-3.5" />
					{exportingCsv ? 'Exporting…' : 'Export CSV'}
				</Button>
			</div>

			<!-- Threshold, Sort & View Controls -->
			<div class="flex flex-wrap items-center justify-between gap-2">
				<div class="flex flex-wrap items-center gap-2">
					<SegmentedControl
						options={THRESHOLD_OPTIONS}
						value={unwatchedDays}
						onchange={(days) => (unwatchedDays = days)}
						label="Unwatched threshold"
						mono
					/>

					<SegmentedControl
						options={SORT_OPTIONS}
						value={staleSort.startsWith('age_') ? 'age_desc' : 'size_desc'}
						onchange={selectStalePresetSort}
						label="Stale media sort"
					/>
				</div>

				<SegmentedControl
					options={STALE_VIEW_OPTIONS}
					value={staleView}
					onchange={(next) => (staleView = next)}
					label="Stale media view"
				/>
			</div>

			{#if staleExportError}
				<div role="alert" class="rounded-lg border border-danger/50 bg-danger-soft px-4 py-2.5 text-xs text-danger">
					{staleExportError}
				</div>
			{/if}

			{#if staleError}
				<div role="alert" class="rounded-xl border border-danger/50 bg-danger-soft px-4 py-3 text-xs text-danger">
					{staleError}
				</div>
			{:else if loadingStale && !staleReport}
				<div role="status" aria-busy="true" class="overflow-hidden rounded-xl border border-border bg-surface shadow-xs dark:shadow-none">
					<span class="sr-only">Analyzing library hygiene…</span>
					{#if staleView === 'cards'}
						<div class="grid grid-cols-1 gap-3 p-4 sm:grid-cols-2 lg:grid-cols-3">
							{#each [0, 1, 2, 3, 4, 5] as idx (idx)}
								<div class="flex items-start gap-3 rounded-lg bg-elevated/50 p-3">
									<Skeleton rounded="lg" class={cn('shrink-0', isMusicSection ? 'h-16 w-16' : 'h-20 w-14')} />
									<div class="flex min-w-0 flex-1 flex-col gap-1.5 pt-0.5">
										<Skeleton class="h-4 w-3/4" />
										<Skeleton tone="muted" class="h-3 w-1/2" />
										<Skeleton tone="muted" class="h-3 w-20" />
									</div>
								</div>
							{/each}
						</div>
					{:else}
						<div class="divide-y divide-border">
							{#each [0, 1, 2, 3, 4] as idx (idx)}
								<div class="flex items-center gap-4 px-4 py-3">
									<Skeleton class="h-4 flex-1 max-w-64" />
									<Skeleton tone="muted" class="h-3.5 w-20 shrink-0" />
									<Skeleton tone="muted" class="h-3.5 w-24 shrink-0" />
									<Skeleton class="h-3.5 w-16 shrink-0" />
								</div>
							{/each}
						</div>
					{/if}
				</div>
			{:else if !staleReport || staleReport.items.length === 0}
				<div class={cn('rounded-xl border border-border bg-surface shadow-xs transition-opacity duration-150 dark:shadow-none', loadingStale && 'opacity-65')}>
					<EmptyState
						compact
						title={isMusicSection
							? 'Nothing here has gone unplayed that long'
							: 'Nothing here has gone unwatched that long'}
						description="If this section was added recently, a deep library sync fills in its items."
						class="py-10"
					/>
				</div>
			{:else}
				<div class={cn('flex flex-col gap-3.5 transition-opacity duration-150', loadingStale && 'opacity-65')}>
				<div class="flex items-center justify-between gap-2 text-xs text-fg-muted">
					<span data-testid="stale-showing-count" class="font-mono text-xs tabular-nums">
						Showing {staleReport.items.length.toLocaleString()} of {formatCount(staleReport.totalStaleCount, 'item', 'items')}
					</span>
				</div>

				{#if staleView === 'table'}
					<div class="overflow-hidden rounded-xl border border-border bg-surface shadow-xs dark:shadow-none">
						<div class="overflow-x-auto">
							<table class="w-full border-collapse text-left">
								<thead>
									<tr class="border-b border-border bg-elevated font-heading text-xs font-semibold text-fg-muted">
										{#each visibleStaleColumns as column (column.field)}
											{@const active = tableSortField === column.field}
											<th
												aria-sort={active ? (tableSortDir === 'desc' ? 'descending' : 'ascending') : 'none'}
												class={cn(
													'p-0',
													column.alignRight && 'text-right',
													column.hideOnMobile && 'hidden md:table-cell'
												)}
											>
												<button
													type="button"
													onclick={() => toggleStaleColumnSort(column.field)}
													class={cn(
														'group inline-flex w-full cursor-pointer items-center gap-1 px-4 py-2.5 transition-colors hover:text-fg-primary focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-focus-ring',
														column.alignRight && 'justify-end',
														active && 'text-fg-primary'
													)}
												>
													{column.label}
													{#if !active}
														<ArrowUpDown class="h-3 w-3 opacity-50 transition-opacity group-hover:opacity-100" />
													{:else if tableSortDir === 'desc'}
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
									{#each displayedStaleItems as item (`${item.serverId ?? ''}:${item.ratingKey}`)}
										{@const displayTitle = formatStaleDisplayTitle(item)}
										{@const server = resolveStaleServerInfo(item, getServerFallback(item.serverId))}
										{@const isMusicItem = item.mediaType.toLowerCase() === 'track' || isMusicSection}
										{@const specs = isMusicItem
											? [item.parentTitle, item.year, item.audioCodec?.toUpperCase()].filter(Boolean)
											: [item.year, item.videoResolution?.toUpperCase(), item.videoCodec?.toUpperCase()].filter(Boolean)}
										<tr class="transition-colors hover:bg-elevated/70">
											<td class="px-4 py-3 align-top">
												<div class="flex min-w-0 flex-col gap-1">
													<button
														type="button"
														onclick={() => openStaleItemDetails(item)}
														class="inline-flex min-h-6 cursor-pointer items-center text-left font-heading text-xs font-semibold text-fg-primary hover:text-accent-hi hover:underline"
													>
														{displayTitle}
													</button>
													{#if specs.length > 0}
														<p class="font-mono text-xs text-fg-muted">
															{specs.join(' · ')}
														</p>
													{/if}
													<div class="flex flex-wrap items-center gap-x-1.5 gap-y-0.5 text-xs text-fg-muted md:hidden">
														{#if hasMultipleStaleServers}
															<span class="font-medium text-fg-secondary">{server.name}</span>
															<span aria-hidden="true">·</span>
														{/if}
														<span>Added <Timestamp at={item.addedAtMs} /></span>
														<span aria-hidden="true">·</span>
														<span>
															{#if item.lastPlayedAtMs}
																Last played <Timestamp at={item.lastPlayedAtMs} />
															{:else}
																Never played
															{/if}
														</span>
													</div>
												</div>
											</td>
											{#if hasMultipleStaleServers}
												<td class="hidden whitespace-nowrap px-4 py-3 align-top md:table-cell">
													{#if server.type}
														<ServerBadge
															serverId={server.id}
															serverType={server.type}
															serverName={server.name}
														/>
													{:else}
														<span class="text-xs text-fg-secondary">{server.name}</span>
													{/if}
												</td>
											{/if}
											<td class="whitespace-nowrap px-4 py-3 align-top text-right font-mono text-xs font-semibold text-fg-primary tabular-nums">
												{formatBytes(item.fileSizeBytes)}
											</td>
											<td class="hidden whitespace-nowrap px-4 py-3 align-top font-mono text-xs text-fg-secondary tabular-nums md:table-cell">
												<Timestamp at={item.addedAtMs} />
											</td>
											<td class="hidden whitespace-nowrap px-4 py-3 align-top text-xs text-fg-secondary md:table-cell">
												{#if item.lastPlayedAtMs}
													<span class="font-mono tabular-nums"><Timestamp at={item.lastPlayedAtMs} /></span>
													{#if item.playCount > 0}
														<span class="ml-1.5 text-fg-muted">
															({formatCount(item.playCount, 'play', 'plays')})
														</span>
													{/if}
												{:else}
													<span class="text-fg-muted">Never played</span>
												{/if}
											</td>
										</tr>
									{/each}
								</tbody>
							</table>
						</div>
					</div>
				{:else}
					<div class="grid grid-cols-1 gap-3 md:grid-cols-2">
						{#each displayedStaleItems as item (`${item.serverId ?? ''}:${item.ratingKey}`)}
							{@const server = resolveStaleServerInfo(item, getServerFallback(item.serverId))}
							{@const isMusicItem = item.mediaType.toLowerCase() === 'track' || isMusicSection}
							<button
								type="button"
								onclick={() => openStaleItemDetails(item)}
								class="group flex w-full cursor-pointer items-center gap-3 rounded-2xl border border-border bg-surface p-3 text-left shadow-xs transition-colors hover:border-accent/60 hover:bg-elevated/60 dark:shadow-none"
							>
								<ProxiedImage
									src={item.thumbUrl}
									serverId={item.serverId ?? stats.section.serverId}
									alt={item.title}
									fallbackLabel={item.title}
									variant="poster"
									width={isMusicItem ? 64 : 56}
									height={isMusicItem ? 64 : 80}
									aspect={isMusicItem ? 'square' : 'poster'}
									sizes={isMusicItem ? '64px' : '56px'}
									class={cn('shrink-0 rounded-sm', isMusicItem ? 'h-16 w-16' : 'h-20 w-14')}
								/>
								<div class="flex min-w-0 flex-1 flex-col gap-1">
									<div class="flex items-start justify-between gap-2">
										<p class="truncate font-heading text-xs font-semibold text-fg-primary group-hover:text-accent-hi">
											{formatStaleDisplayTitle(item)}
										</p>
										<span class="shrink-0 font-mono text-xs font-bold text-fg-primary tabular-nums">
											{formatBytes(item.fileSizeBytes)}
										</span>
									</div>

									<div class="flex flex-wrap items-center gap-1.5">
										{#if hasMultipleStaleServers}
											{#if server.type}
												<ServerBadge
													serverId={server.id}
													serverType={server.type}
													serverName={server.name}
												/>
											{:else}
												<Tag tone="neutral">{server.name}</Tag>
											{/if}
										{/if}
										{#if item.year}
											<Tag tone="neutral" mono>{item.year}</Tag>
										{/if}
										{#if item.videoResolution}
											<Tag tone="neutral" mono>{item.videoResolution.toUpperCase()}</Tag>
										{/if}
										{#if item.videoCodec}
											<Tag tone="neutral" mono>{item.videoCodec.toUpperCase()}</Tag>
										{:else if isMusicItem && item.audioCodec}
											<Tag tone="neutral" mono>{item.audioCodec.toUpperCase()}</Tag>
										{/if}
										{#if item.playCount === 0 || !item.lastPlayedAtMs}
											<Tag tone="warning">Never played</Tag>
										{:else}
											<Tag tone="neutral" mono>
												{formatCount(item.playCount, 'play', 'plays')}
											</Tag>
										{/if}
									</div>

									<div class="flex flex-wrap items-center justify-between gap-2 text-xs text-fg-muted">
										<span>Added <Timestamp at={item.addedAtMs} /></span>
										{#if item.lastPlayedAtMs}
											<span>
												Last played <Timestamp at={item.lastPlayedAtMs} />
											</span>
										{/if}
									</div>
								</div>
							</button>
						{/each}
					</div>
				{/if}

				{#if staleLoadMoreError}
					<div role="alert" class="rounded-lg border border-danger/50 bg-danger-soft px-4 py-2.5 text-xs text-danger">
						{staleLoadMoreError}
					</div>
				{/if}

				{#if staleReport.items.length < staleReport.totalStaleCount}
					<div class="flex flex-wrap items-center justify-between gap-3 pt-1">
						<span class="font-mono text-xs text-fg-muted tabular-nums">
							Showing {staleReport.items.length.toLocaleString()} of {formatCount(staleReport.totalStaleCount, 'item', 'items')}
						</span>
						<Button
							variant="outline"
							size="sm"
							disabled={loadingMoreStale}
							onclick={() => void loadMoreStaleMedia()}
						>
							{loadingMoreStale ? 'Loading more…' : 'Load more'}
						</Button>
					</div>
				{/if}
				</div>
			{/if}
		</section>
	</div>
{/if}
