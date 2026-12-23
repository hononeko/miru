<script lang="ts">
	import Archive from '@lucide/svelte/icons/archive';
	import Clock from '@lucide/svelte/icons/clock';
	import Download from '@lucide/svelte/icons/download';
	import HardDrive from '@lucide/svelte/icons/hard-drive';
	import Layers from '@lucide/svelte/icons/layers';
	import LayoutGrid from '@lucide/svelte/icons/layout-grid';
	import Sparkles from '@lucide/svelte/icons/sparkles';
	import Table2 from '@lucide/svelte/icons/table-2';
	import { api, unwrap } from '$api/client';
	import type {
		BundledStaleMediaItemResponse,
		BundleStaleMediaListResponse,
		BundleStorageRoiResponse,
		LibraryBundleDetailResponse,
		RecentMediaItemResponse,
		StaleMediaSort,
		StorageRoiRange
	} from '$api/types';
	import ProxiedImage from '$components/miru/ProxiedImage.svelte';
	import SegmentedBar, { type ShareSegment } from '$components/miru/SegmentedBar.svelte';
	import ServerBadge from '$components/miru/ServerBadge.svelte';
	import StorageRoiQualityTiers from '$components/miru/StorageRoiQualityTiers.svelte';
	import Button from '$components/ui/Button.svelte';
	import EmptyState from '$components/ui/EmptyState.svelte';
	import SegmentedControl, { type SegmentOption } from '$components/ui/SegmentedControl.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import Timestamp from '$components/ui/Timestamp.svelte';
	import { smoothResize } from '$lib/actions/smoothResize';
	import { createMiruQuery, queryKeys } from '$lib/query/createMiruQuery.svelte';
	import { groupRecentMediaItems } from '$lib/recentMedia';
	import { escapeCsvCell } from '$lib/staleMediaCsv';
	import {
		buildStorageActivitySlices,
		formatRoiActivePercent,
		formatRoiWatchTime,
		formatStorageActivitySubtitle,
		formatStorageRoiWindowLabel,
		formatWatchHoursPerTiB,
		STORAGE_ROI_RANGE_OPTIONS
	} from '$lib/storageRoi';
	import { authStore } from '$stores/auth.svelte';
	import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
	import {
		cn,
		formatBytes,
		formatCatalogDuration,
		formatCount,
		formatDurationSec,
		formatStatPercent,
		pluralize,
		statBarWidth
	} from '$lib/utils';

	type DetailTab = 'overview' | 'hygiene';
	type StaleViewMode = 'table' | 'cards';

	type Props = {
		bundle: LibraryBundleDetailResponse;
		recentItems: RecentMediaItemResponse[];
		initialTab?: DetailTab;
	};

	let { bundle, recentItems, initialTab = 'overview' }: Props = $props();

	const SERVER_CHART_COLORS = ['bg-chart-1', 'bg-chart-2', 'bg-chart-3', 'bg-chart-4'] as const;

	const TAB_OPTIONS: ReadonlyArray<SegmentOption<DetailTab>> = [
		{ value: 'overview', label: 'Overview & Recent', icon: Sparkles },
		{ value: 'hygiene', label: 'Hygiene & ROI', icon: HardDrive }
	];

	const UNWATCHED_DAYS_OPTIONS: ReadonlyArray<SegmentOption<number>> = [
		{ value: 90, label: '90d' },
		{ value: 180, label: '180d' },
		{ value: 365, label: '365d' },
		{ value: 0, label: 'Never played' }
	];

	const STALE_SORT_OPTIONS: ReadonlyArray<SegmentOption<StaleMediaSort>> = [
		{ value: 'size_desc', label: 'Largest' },
		{ value: 'age_desc', label: 'Oldest' },
		{ value: 'age_asc', label: 'Newest' },
		{ value: 'size_asc', label: 'Smallest' }
	];

	const VIEW_OPTIONS: ReadonlyArray<SegmentOption<StaleViewMode>> = [
		{ value: 'table', label: 'Table', icon: Table2 },
		{ value: 'cards', label: 'Cards', icon: LayoutGrid }
	];

	const STALE_PAGE_SIZE = 100;

	let activeTab = $state<DetailTab>('overview');
	let animateTabPanel = $state(false);
	let roiRange = $state<StorageRoiRange>('90d');
	let unwatchedDays = $state<number>(180);
	let staleSort = $state<StaleMediaSort>('size_desc');
	let staleView = $state<StaleViewMode>('table');
	let extraStaleItems = $state.raw<BundledStaleMediaItemResponse[]>([]);
	let loadingMoreStale = $state(false);
	let exportingCsv = $state(false);
	let lastInitializedTab: DetailTab | null = null;

	$effect(() => {
		const target = authStore.isAdmin ? initialTab : 'overview';
		if (lastInitializedTab !== target) {
			activeTab = target;
			lastInitializedTab = target;
		}
	});

	const roiQuery = createMiruQuery<BundleStorageRoiResponse>(() => {
		const id = bundle.id;
		const range = roiRange;
		return {
			key: queryKeys.libraryBundleStorageRoi(id, range),
			enabled: authStore.isAdmin && Boolean(id),
			keepPreviousData: true,
			fallbackError: 'Failed to load bundle Storage ROI',
			fetcher: (signal) =>
				api
					.GET('/api/v1/libraries/bundles/{id}/storage-roi', {
						params: {
							path: { id },
							query: { range }
						},
						signal
					})
					.then(unwrap)
		};
	});

	const staleQuery = createMiruQuery<BundleStaleMediaListResponse>(() => {
		const id = bundle.id;
		const days = unwatchedDays;
		const sort = staleSort;
		return {
			key: queryKeys.libraryBundleStale(id, days, sort),
			enabled: authStore.isAdmin && activeTab === 'hygiene' && Boolean(id),
			keepPreviousData: true,
			fallbackError: 'Failed to load stale media report',
			fetcher: (signal) =>
				api
					.GET('/api/v1/libraries/bundles/{id}/stale', {
						params: {
							path: { id },
							query: {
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

	$effect(() => {
		void bundle.id;
		void unwatchedDays;
		void staleSort;
		extraStaleItems = [];
	});

	const roi = $derived(authStore.isAdmin ? roiQuery.data : null);
	const activitySlices = $derived(roi ? buildStorageActivitySlices(roi) : []);
	const watchContributionSegments = $derived.by<ShareSegment[]>(() => {
		if (!roi || roi.serverContributions.length === 0) return [];
		const active = roi.serverContributions.filter((c) => c.watchDurationSec > 0);
		if (active.length === 0) return [];
		return active.map((c, idx) => ({
			name: c.serverName ?? c.serverId,
			percent: c.watchSharePercent,
			colorClass: SERVER_CHART_COLORS[idx % SERVER_CHART_COLORS.length],
			title: `${formatDurationSec(c.watchDurationSec)} · ${formatCount(c.playCount, 'play', 'plays')} (${formatStatPercent(c.watchSharePercent, 1)})`
		}));
	});

	const staleReport = $derived(authStore.isAdmin ? staleQuery.data : null);
	const allStaleItems = $derived(
		staleReport ? [...staleReport.items, ...extraStaleItems] : []
	);
	const hasMoreStale = $derived(
		staleReport != null && allStaleItems.length < staleReport.totalStaleCount
	);

	const recentDisplayCards = $derived(groupRecentMediaItems(recentItems));
	const totalDurationSec = $derived(Math.floor(bundle.totalDurationMs / 1000));

	function catalogPrimaryText(): string {
		switch (bundle.sectionType.toLowerCase()) {
			case 'movie':
				return formatCount(bundle.itemCount, 'movie', 'movies');
			case 'show':
				return formatCount(bundle.itemCount, 'show', 'shows');
			case 'artist':
				return formatCount(bundle.itemCount, 'artist', 'artists');
			case 'photo':
				return formatCount(bundle.itemCount, 'photo', 'photos');
			default:
				return formatCount(bundle.itemCount, 'item', 'items');
		}
	}

	function catalogSecondaryText(): string {
		switch (bundle.sectionType.toLowerCase()) {
			case 'show':
				return `${formatCount(bundle.childCount, 'season', 'seasons')} · ${formatCount(bundle.leafCount, 'episode', 'episodes')}`;
			case 'artist':
				return `${formatCount(bundle.childCount, 'album', 'albums')} · ${formatCount(bundle.leafCount, 'track', 'tracks')}`;
			default:
				return `Deduplicated across ${formatCount(bundle.members.length, 'server', 'servers')}`;
		}
	}

	async function loadMoreStale() {
		if (loadingMoreStale || !staleReport || !hasMoreStale) return;
		loadingMoreStale = true;
		try {
			const page = unwrap(
				await api.GET('/api/v1/libraries/bundles/{id}/stale', {
					params: {
						path: { id: bundle.id },
						query: {
							unwatchedDays,
							sort: staleSort,
							limit: STALE_PAGE_SIZE,
							offset: allStaleItems.length
						}
					}
				})
			);
			extraStaleItems = [...extraStaleItems, ...page.items];
		} finally {
			loadingMoreStale = false;
		}
	}

	function exportStaleCsv() {
		if (exportingCsv || allStaleItems.length === 0) return;
		exportingCsv = true;
		try {
			const header = [
				'Title',
				'Show / Artist',
				'Year',
				'Servers',
				'Resolution',
				'Size (Bytes)',
				'Plays',
				'Last Played (ISO)',
				'Added (ISO)'
			];
			const rows = allStaleItems.map((item) => [
				item.title,
				item.grandparentTitle ?? item.parentTitle ?? '',
				item.year != null ? String(item.year) : '',
				item.serverNames.join('; '),
				item.videoResolution ?? '',
				item.fileSizeBytes != null ? String(item.fileSizeBytes) : '',
				String(item.playCount),
				item.lastPlayedAtMs != null ? new Date(item.lastPlayedAtMs).toISOString() : 'Never',
				new Date(item.addedAtMs).toISOString()
			]);
			const csv = [header, ...rows].map((cols) => cols.map(escapeCsvCell).join(',')).join('\n');
			const blob = new Blob([csv], { type: 'text/csv;charset=utf-8' });
			const url = URL.createObjectURL(blob);
			const link = document.createElement('a');
			link.href = url;
			link.download = `miru-stale-${bundle.name.toLowerCase().replace(/[^a-z0-9]+/g, '-')}.csv`;
			document.body.appendChild(link);
			link.click();
			document.body.removeChild(link);
			URL.revokeObjectURL(url);
		} finally {
			exportingCsv = false;
		}
	}
</script>

<div class="flex flex-col gap-5">
	{#if authStore.isAdmin}
		<div class="flex items-center justify-between gap-3">
			<SegmentedControl
				options={TAB_OPTIONS}
				value={activeTab}
				onchange={(next) => {
					animateTabPanel = true;
					activeTab = next;
				}}
				label="Library bundle detail view"
				role="tablist"
				idPrefix="library-bundle"
			/>
		</div>
	{/if}

	{#if activeTab === 'overview' || !authStore.isAdmin}
		<div
			role={authStore.isAdmin ? 'tabpanel' : undefined}
			id={authStore.isAdmin ? 'library-bundle-panel-overview' : undefined}
			aria-labelledby={authStore.isAdmin ? 'library-bundle-tab-overview' : undefined}
			class={cn('flex flex-col gap-5', animateTabPanel && 'animate-panel-in')}
		>
		<!-- Single Hero KPI Strip -->
		<section
			aria-label="Bundle overview metrics"
			class="overflow-hidden rounded-xl border border-border bg-surface shadow-xs dark:shadow-none"
		>
			<div class="grid grid-cols-1 divide-y divide-border md:grid-cols-3 md:divide-x md:divide-y-0">
				<div class="flex flex-col gap-1.5 px-4 py-3.5">
					<span class="inline-flex items-center gap-1.5 font-heading text-xs font-semibold text-fg-secondary">
						<HardDrive class="h-3.5 w-3.5 text-fg-muted" aria-hidden="true" />
						Deduplicated Storage
					</span>
					<p class="font-mono text-2xl font-bold tracking-tight text-fg-primary tabular-nums">
						{formatBytes(bundle.totalSizeBytes)}
					</p>
					<p class="text-xs text-fg-muted">
						Across {formatCount(bundle.members.length, 'server', 'servers')}
						{#if bundle.unsyncedMemberCount > 0}
							· {formatCount(bundle.unsyncedMemberCount, 'server unsynced', 'servers unsynced')}
						{/if}
						{#if bundle.unmatchedItemCount > 0}
							· {bundle.unmatchedItemCount.toLocaleString()} unmatched
						{/if}
					</p>
				</div>

				<div class="flex flex-col gap-1.5 px-4 py-3.5">
					<span class="inline-flex items-center gap-1.5 font-heading text-xs font-semibold text-fg-secondary">
						<Layers class="h-3.5 w-3.5 text-fg-muted" aria-hidden="true" />
						Catalog
					</span>
					<p class="font-mono text-2xl font-bold tracking-tight text-fg-primary tabular-nums">
						{catalogPrimaryText()}
					</p>
					<p class="text-xs text-fg-muted">{catalogSecondaryText()}</p>
				</div>

				<div class="flex flex-col gap-1.5 px-4 py-3.5">
					<span class="inline-flex items-center gap-1.5 font-heading text-xs font-semibold text-fg-secondary">
						<Clock class="h-3.5 w-3.5 text-fg-muted" aria-hidden="true" />
						Total Runtime
					</span>
					<p class="font-mono text-2xl font-bold tracking-tight text-fg-primary tabular-nums">
						{totalDurationSec > 0 ? formatCatalogDuration(totalDurationSec) : '—'}
					</p>
					<p class="text-xs text-fg-muted">
						{#if bundle.lastSyncedAtMs}
							Last synced <Timestamp at={bundle.lastSyncedAtMs} />
						{:else}
							Not synced yet
						{/if}
					</p>
				</div>
			</div>
		</section>

		<!-- Admin-only Watch Contribution by Server -->
		{#if authStore.isAdmin}
			<section
				use:smoothResize
				aria-label="Watch contribution by server"
				data-testid="bundle-watch-contribution"
				class="flex flex-col gap-4 rounded-xl border border-border bg-surface p-4 shadow-xs dark:shadow-none"
			>
				<div class="flex flex-col gap-3 sm:flex-row sm:items-center sm:justify-between">
					<div class="min-w-0">
						<h2 class="font-heading text-sm font-semibold text-fg-primary">
							Watch Contribution by Server
						</h2>
						<p class="text-xs text-fg-muted text-pretty">
							How playback on this shared catalog splits across servers · {formatStorageRoiWindowLabel(roiRange)}
						</p>
					</div>
					<SegmentedControl
						options={STORAGE_ROI_RANGE_OPTIONS}
						value={roiRange}
						onchange={(next) => (roiRange = next)}
						label="Watch contribution window"
						mono
					/>
				</div>

				{#if roiQuery.error}
					<div role="alert" class="rounded-lg border border-danger/40 bg-danger-soft px-3.5 py-2.5 text-xs text-danger">
						{roiQuery.error}
					</div>
				{:else if roiQuery.loading && !roi}
					<div role="status" aria-busy="true">
						<span class="sr-only">Loading watch contribution…</span>
						<Skeleton rounded="lg" class="h-14 w-full" />
					</div>
				{:else if roi}
					{#if watchContributionSegments.length > 0}
						<SegmentedBar segments={watchContributionSegments} />
					{/if}

					<div class="overflow-x-auto">
						<table class="w-full border-collapse text-left">
							<thead>
								<tr class="border-b border-border text-xs font-semibold text-fg-muted">
									<th class="py-2 pr-3 font-heading">Server</th>
									<th class="px-3 py-2 text-right font-heading">Watch Time</th>
									<th class="px-3 py-2 text-right font-heading">Plays</th>
									<th class="px-3 py-2 text-right font-heading">Share</th>
									<th class="hidden px-3 py-2 text-right font-heading sm:table-cell">Synced Footprint</th>
								</tr>
							</thead>
							<tbody class="divide-y divide-border text-xs">
								{#each roi.serverContributions as contrib, idx (`${contrib.serverId}:${contrib.sectionKey}`)}
									<tr>
										<td class="py-2.5 pr-3">
											<div class="flex items-center gap-2">
												<span
													aria-hidden="true"
													class={cn('h-2.5 w-2.5 shrink-0 rounded-full', SERVER_CHART_COLORS[idx % SERVER_CHART_COLORS.length])}
												></span>
												<ServerBadge
													serverId={contrib.serverId}
													serverName={contrib.serverName}
													serverType={contrib.serverType}
												/>
											</div>
										</td>
										<td class="whitespace-nowrap px-3 py-2.5 text-right font-mono text-fg-primary tabular-nums">
											{formatRoiWatchTime(contrib.watchDurationSec)}
										</td>
										<td class="whitespace-nowrap px-3 py-2.5 text-right font-mono text-fg-secondary tabular-nums">
											{contrib.playCount.toLocaleString()}
										</td>
										<td class="whitespace-nowrap px-3 py-2.5 text-right font-mono font-semibold text-fg-primary tabular-nums">
											{formatStatPercent(contrib.watchSharePercent, 1)}
										</td>
										<td class="hidden whitespace-nowrap px-3 py-2.5 text-right font-mono text-fg-muted tabular-nums sm:table-cell">
											{contrib.itemCount.toLocaleString()} {pluralize(contrib.itemCount, 'item', 'items')} · {formatBytes(contrib.totalSizeBytes)}
										</td>
									</tr>
								{/each}
							</tbody>
						</table>
					</div>
				{/if}
			</section>
		{/if}

		<!-- Deduplicated Recently Added -->
		<section
			aria-label="Recently added in bundle"
			class="flex flex-col gap-3 rounded-xl border border-border bg-surface p-4 shadow-xs dark:shadow-none"
		>
			<div class="flex items-baseline justify-between gap-2">
				<h2 class="font-heading text-sm font-semibold text-fg-primary">Recently Added</h2>
				<span class="text-xs text-fg-muted">Deduplicated across {formatCount(bundle.members.length, 'server', 'servers')}</span>
			</div>

			{#if recentDisplayCards.length === 0}
				<EmptyState
					compact
					title="No recently added items"
					description="Items synced across the bundled libraries will appear here."
				/>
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
								{/if}
							</div>
							<p class="truncate text-xs text-fg-muted">
								{#if isMultiEpisodeGroup}
									{formatCount(card.episodeCount, 'new episode', 'new episodes')} · <Timestamp at={card.latestAddedAtMs} />
								{:else if card.seriesTitle}
									{card.seriesTitle} · <Timestamp at={card.latestAddedAtMs} />
								{:else}
									<Timestamp at={item.addedAtMs} />
								{/if}
							</p>
						</button>
					{/each}
				</div>
			{/if}
		</section>
		</div>
	{:else if authStore.isAdmin}
		<div
			role="tabpanel"
			id="library-bundle-panel-hygiene"
			aria-labelledby="library-bundle-tab-hygiene"
			class={cn('flex flex-col gap-5', animateTabPanel && 'animate-panel-in')}
		>
		<!-- Hygiene & ROI Tab (Admin-only) -->
		<section
			use:smoothResize
			aria-label="Bundle Storage ROI"
			class="overflow-hidden rounded-xl border border-border bg-surface shadow-xs dark:shadow-none"
		>
			<div class="flex flex-col gap-3 border-b border-border px-4 py-3.5 sm:flex-row sm:items-center sm:justify-between">
				<div class="min-w-0">
					<h2 class="font-heading text-sm font-semibold text-fg-primary">Storage ROI</h2>
					<p class="text-xs text-fg-muted text-pretty">
						Deduplicated disk footprint vs. combined watch hours · {formatStorageRoiWindowLabel(roiRange)}
					</p>
				</div>
				<SegmentedControl
					options={STORAGE_ROI_RANGE_OPTIONS}
					value={roiRange}
					onchange={(next) => (roiRange = next)}
					label="Bundle Storage ROI watch window"
					mono
				/>
			</div>

			{#if roiQuery.error}
				<div class="p-4">
					<div role="alert" class="rounded-lg border border-danger/40 bg-danger-soft px-3.5 py-2.5 text-xs text-danger">
						{roiQuery.error}
					</div>
				</div>
			{:else if roiQuery.loading && !roi}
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
			{:else if roi}
				<div class={cn('flex flex-col transition-opacity duration-150', roiQuery.fetching && 'opacity-65')}>
					<div class="grid grid-cols-1 divide-y divide-border md:grid-cols-3 md:divide-x md:divide-y-0">
						<div class="flex flex-col gap-1.5 px-4 py-3.5">
							<span class="font-heading text-xs font-semibold text-fg-secondary">
								Watch Efficiency
							</span>
							<p class="font-mono text-2xl font-bold leading-none tracking-tight text-fg-primary tabular-nums">
								{formatWatchHoursPerTiB(roi.watchHoursPerTiB)}
							</p>
							<p class="mt-auto pt-0.5 text-xs text-fg-muted">
								{roi.totalSizeBytes > 0
									? `${formatBytes(roi.totalSizeBytes)} deduplicated across ${formatCount(roi.itemCount, 'item', 'items')}`
									: 'Run a deep sync to populate file sizes'}
							</p>
						</div>
						<div class="flex flex-col gap-1.5 px-4 py-3.5">
							<span class="font-heading text-xs font-semibold text-fg-secondary">
								Active Storage
							</span>
							<p class="font-mono text-2xl font-bold leading-none tracking-tight text-fg-primary tabular-nums">
								{formatRoiActivePercent(roi.activePercent)}
							</p>
							{#if activitySlices.length > 0}
								<div aria-hidden="true" class="flex h-1.5 w-full gap-0.5 overflow-hidden rounded-full bg-subtle">
									{#each activitySlices as slice (slice.key)}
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
								{formatStorageActivitySubtitle(roi)}
							</p>
						</div>
						<div class="flex flex-col gap-1.5 px-4 py-3.5">
							<span class="font-heading text-xs font-semibold text-fg-secondary">
								Watch Time
							</span>
							<p class="font-mono text-2xl font-bold leading-none tracking-tight text-fg-primary tabular-nums">
								{formatRoiWatchTime(roi.watchDurationSec)}
							</p>
							<p class="mt-auto pt-0.5 text-xs text-fg-muted">
								{roi.playCount > 0
									? `${formatCount(roi.playCount, 'combined play', 'combined plays')} across ${formatCount(bundle.members.length, 'server', 'servers')}`
									: `No plays recorded in ${formatStorageRoiWindowLabel(roi.range).toLowerCase()}`}
							</p>
						</div>
					</div>

					{#if roi.qualityTiers.length > 0}
						<div class="border-t border-border px-4 py-3.5">
							<StorageRoiQualityTiers tiers={roi.qualityTiers} />
						</div>
					{/if}
				</div>
			{/if}
		</section>

		<!-- Deduplicated Stale Media Cleanup Report -->
		<section
			use:smoothResize
			aria-label="Bundle Stale Media"
			class="flex flex-col gap-4 rounded-xl border border-border bg-surface p-4 shadow-xs dark:shadow-none"
		>
			<div class="flex flex-col gap-3 sm:flex-row sm:items-center sm:justify-between">
				<div class="min-w-0">
					<div class="flex items-center gap-2">
						<Archive class="h-4 w-4 text-fg-muted" aria-hidden="true" />
						<h2 class="font-heading text-sm font-semibold text-fg-primary">Stale Media</h2>
					</div>
					<p class="mt-0.5 text-xs text-fg-muted text-pretty">
						Items unwatched across all {bundle.members.length} bundled servers. Reclaimable disk is counted once.
					</p>
				</div>
				<div class="flex flex-wrap items-center gap-2">
					<SegmentedControl
						options={UNWATCHED_DAYS_OPTIONS}
						value={unwatchedDays}
						onchange={(next) => (unwatchedDays = next)}
						label="Unwatched threshold"
					/>
					{#if allStaleItems.length > 0}
						<Button variant="outline" size="sm" disabled={exportingCsv} onclick={exportStaleCsv}>
							<Download class="h-3.5 w-3.5" aria-hidden="true" />
							Export CSV
						</Button>
					{/if}
				</div>
			</div>

			{#if staleQuery.error}
				<div role="alert" class="rounded-lg border border-danger/40 bg-danger-soft px-3.5 py-2.5 text-xs text-danger">
					{staleQuery.error}
				</div>
			{:else if staleQuery.loading && !staleReport}
				<div role="status" aria-busy="true" class="flex flex-col gap-2.5">
					<span class="sr-only">Analyzing bundle hygiene…</span>
					{#each [0, 1, 2] as idx (idx)}
						<Skeleton rounded="lg" class="h-12 w-full" />
					{/each}
				</div>
			{:else if staleReport}
				<div class="flex flex-wrap items-center justify-between gap-3 border-y border-border py-2.5 text-xs">
					<div class="flex flex-wrap items-center gap-3 font-mono tabular-nums">
						<span class="font-semibold text-fg-primary">
							{formatBytes(staleReport.totalReclaimableBytes)} reclaimable
						</span>
						<span class="text-fg-muted">
							{formatCount(staleReport.totalStaleCount, 'stale item', 'stale items')}
						</span>
						<span class="text-fg-muted">
							{staleReport.neverPlayedCount.toLocaleString()} never played
						</span>
					</div>
					<div class="flex flex-wrap items-center gap-2">
						<SegmentedControl
							options={STALE_SORT_OPTIONS}
							value={staleSort}
							onchange={(next) => (staleSort = next)}
							label="Sort stale media"
						/>
						<SegmentedControl
							options={VIEW_OPTIONS}
							value={staleView}
							onchange={(next) => (staleView = next)}
							label="Stale media layout"
						/>
					</div>
				</div>

				{#if allStaleItems.length === 0}
					<EmptyState
						compact
						title="No stale media found"
						description="Every item in this bundle has been watched within the selected window on at least one server."
					/>
				{:else if staleView === 'table'}
					<div class="overflow-x-auto">
						<table class="w-full border-collapse text-left">
							<thead>
								<tr class="border-b border-border text-xs font-semibold text-fg-muted">
									<th class="py-2 pr-3 font-heading">Title</th>
									<th class="hidden px-3 py-2 font-heading sm:table-cell">Present On</th>
									<th class="px-3 py-2 text-right font-heading">Size</th>
									<th class="hidden px-3 py-2 text-right font-heading sm:table-cell">Last Played</th>
								</tr>
							</thead>
							<tbody class="divide-y divide-border text-xs">
								{#each allStaleItems as item (`${item.serverId ?? ''}:${item.ratingKey}`)}
									<tr class="hover:bg-elevated/50">
										<td class="py-2.5 pr-3 align-top">
											<button
												type="button"
												onclick={() => {
													const sid = item.serverId ?? undefined;
													void mediaDetailsModal.open(item.ratingKey, sid ? { serverId: sid } : undefined);
												}}
												class="cursor-pointer text-left font-heading font-semibold text-fg-primary hover:text-accent-hi hover:underline"
											>
												{item.grandparentTitle ? `${item.grandparentTitle} · ${item.title}` : item.title}
											</button>
											{#if item.year || item.videoResolution || item.audioCodec}
												<p class="mt-0.5 font-mono text-xs text-fg-muted tabular-nums">
													{[item.year, item.videoResolution?.toUpperCase() || item.audioCodec?.toUpperCase()].filter(Boolean).join(' · ')}
												</p>
											{/if}
											<div class="mt-1 flex flex-wrap items-center gap-1.5 text-xs text-fg-muted sm:hidden">
												<span>
													{item.serverIds
														.map((sid, sIdx) => item.serverNames[sIdx] ?? sid)
														.join(' · ')}
												</span>
												<span aria-hidden="true">·</span>
												<span>
													{#if item.lastPlayedAtMs != null}
														Last played <Timestamp at={item.lastPlayedAtMs} />
													{:else}
														Never played
													{/if}
												</span>
											</div>
										</td>
										<td class="hidden px-3 py-2.5 align-top sm:table-cell">
											<div class="flex flex-wrap items-center gap-1">
												{#each item.serverIds as sid, sIdx (sid)}
													<Tag tone="neutral">{item.serverNames[sIdx] ?? sid}</Tag>
												{/each}
											</div>
										</td>
										<td class="whitespace-nowrap px-3 py-2.5 align-top text-right font-mono text-fg-secondary tabular-nums">
											{item.fileSizeBytes != null && item.fileSizeBytes > 0 ? formatBytes(item.fileSizeBytes) : '—'}
										</td>
										<td class="hidden whitespace-nowrap px-3 py-2.5 align-top text-right text-fg-muted sm:table-cell">
											{#if item.lastPlayedAtMs != null}
												<Timestamp at={item.lastPlayedAtMs} />
											{:else}
												Never
											{/if}
										</td>
									</tr>
								{/each}
							</tbody>
						</table>
					</div>
				{:else}
					<div class="grid grid-cols-1 gap-3 sm:grid-cols-2 lg:grid-cols-3">
						{#each allStaleItems as item (`${item.serverId ?? ''}:${item.ratingKey}`)}
							{@const isMusicItem =
								bundle.sectionType.toLowerCase() === 'artist' ||
								['track', 'album', 'artist'].includes(item.mediaType.toLowerCase())}
							<button
								type="button"
								onclick={() => {
									const sid = item.serverId ?? undefined;
									void mediaDetailsModal.open(item.ratingKey, sid ? { serverId: sid } : undefined);
								}}
								class="flex cursor-pointer items-start gap-3 rounded-xl bg-elevated/55 p-2 text-left transition-colors hover:bg-elevated"
							>
								<ProxiedImage
									src={item.thumbUrl}
									serverId={item.serverId}
									alt={item.title}
									fallbackLabel={item.title}
									variant="poster"
									aspect={isMusicItem ? 'square' : 'poster'}
									width={96}
									class={isMusicItem ? 'h-16 w-16 shrink-0 rounded-sm' : 'h-16 w-11 shrink-0 rounded-sm'}
								/>
								<div class="min-w-0 flex-1">
									<p class="truncate font-heading text-xs font-semibold text-fg-primary">
										{item.title}
									</p>
									<p class="mt-0.5 font-mono text-xs text-fg-muted tabular-nums">
										{item.fileSizeBytes != null ? formatBytes(item.fileSizeBytes) : '—'} ·
										{item.lastPlayedAtMs != null ? `${item.playCount} plays` : 'Never played'}
									</p>
									<div class="mt-1.5 flex flex-wrap gap-1">
										{#each item.serverIds as sid, sIdx (sid)}
											<Tag tone="neutral">{item.serverNames[sIdx] ?? sid}</Tag>
										{/each}
									</div>
								</div>
							</button>
						{/each}
					</div>
				{/if}

				{#if hasMoreStale}
					<div class="flex justify-center pt-1">
						<Button variant="outline" size="sm" disabled={loadingMoreStale} onclick={loadMoreStale}>
							{loadingMoreStale ? 'Loading…' : `Load more (${staleReport.totalStaleCount - allStaleItems.length} remaining)`}
						</Button>
					</div>
				{/if}
			{/if}
		</section>
		</div>
	{/if}
</div>
