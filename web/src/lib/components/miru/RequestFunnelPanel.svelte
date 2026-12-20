<script lang="ts">
	import { onDestroy } from 'svelte';
	import ArrowDown from '@lucide/svelte/icons/arrow-down';
	import ArrowUp from '@lucide/svelte/icons/arrow-up';
	import ArrowUpDown from '@lucide/svelte/icons/arrow-up-down';
	import CalendarClock from '@lucide/svelte/icons/calendar-clock';
	import CheckCircle2 from '@lucide/svelte/icons/check-circle-2';
	import ChevronRight from '@lucide/svelte/icons/chevron-right';
	import Clock from '@lucide/svelte/icons/clock';
	import HardDrive from '@lucide/svelte/icons/hard-drive';
	import Inbox from '@lucide/svelte/icons/inbox';
	import Link2 from '@lucide/svelte/icons/link-2';
	import PauseCircle from '@lucide/svelte/icons/pause-circle';
	import RotateCw from '@lucide/svelte/icons/rotate-cw';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type {
		RequestFunnelRange,
		RequestFunnelRequesterDto,
		RequestFunnelRequesterSort,
		RequestFunnelRequestersResponse,
		RequestFunnelResponse,
		ZombieRequestMediaType
	} from '$api/types';
	import Button from '$components/ui/Button.svelte';
	import EmptyState from '$components/ui/EmptyState.svelte';
	import SegmentedControl, { type SegmentOption } from '$components/ui/SegmentedControl.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import { createMiruQuery, queryKeys } from '$lib/query/createMiruQuery.svelte';
	import {
		bucketBarColorClass,
		buildFunnelSteps,
		formatFunnelDuration,
		formatFunnelPercent,
		formatFunnelRangeLabel,
		type FunnelAudienceScope
	} from '$lib/requestFunnel';
	import { cn, formatBytes, statBarScale } from '$lib/utils';

	type Props = {
		serverId?: string | null;
		/** Optional callback jumping to the Zombie Requests tab pre-filtered to a requesterKey. */
		onInspectZombieRequester?: (requesterKey: string, displayName?: string) => void;
	};

	let { serverId = null, onInspectZombieRequester }: Props = $props();

	type MediaFilterValue = 'all' | ZombieRequestMediaType;
	type SortColumn = 'requests' | 'requester_watch_rate' | 'overall_watch_rate' | 'median_time' | 'size';

	const PAGE_SIZE = 50;

	const RANGE_OPTIONS: ReadonlyArray<SegmentOption<RequestFunnelRange>> = [
		{ value: '30d', label: '30d' },
		{ value: '90d', label: '90d' },
		{ value: '365d', label: '365d' },
		{ value: 'all', label: 'All' }
	];

	const MEDIA_TYPE_OPTIONS: ReadonlyArray<SegmentOption<MediaFilterValue>> = [
		{ value: 'all', label: 'All' },
		{ value: 'movie', label: 'Movies' },
		{ value: 'tv', label: 'TV Shows' }
	];

	const AUDIENCE_OPTIONS: ReadonlyArray<SegmentOption<FunnelAudienceScope>> = [
		{
			value: 'anyone',
			label: 'Anyone',
			title: 'Count plays by any user after the request became available'
		},
		{
			value: 'requester',
			label: 'Requester',
			title: 'Count plays only by the person who requested the title'
		}
	];

	let range = $state<RequestFunnelRange>('90d');
	let mediaTypeFilter = $state<MediaFilterValue>('all');
	let audienceScope = $state<FunnelAudienceScope>('anyone');
	let sort = $state<RequestFunnelRequesterSort>('requests_desc');

	let loadingMore = $state(false);
	let loadMoreError = $state<string | null>(null);

	const activeMediaType = $derived<ZombieRequestMediaType | null>(
		mediaTypeFilter === 'all' ? null : mediaTypeFilter
	);

	const funnelQuery = createMiruQuery<RequestFunnelResponse>(() => {
		const sid = serverId?.trim() || null;
		const currentRange = range;
		const mType = activeMediaType;
		return {
			key: queryKeys.statsRequestFunnel(currentRange, sid, mType),
			enabled: true,
			cache: false,
			keepPreviousData: true,
			fallbackError: "Couldn't load request funnel analytics. Check your connection and try again.",
			fetcher: (signal) =>
				api
					.GET('/api/v1/stats/request-funnel', {
						params: {
							query: {
								range: currentRange,
								...(sid ? { serverId: sid } : {}),
								...(mType ? { mediaType: mType } : {})
							}
						},
						signal
					})
					.then(unwrap)
		};
	});

	const requestersQuery = createMiruQuery<RequestFunnelRequestersResponse>(() => {
		const sid = serverId?.trim() || null;
		const currentRange = range;
		const mType = activeMediaType;
		const currentSort = sort;
		return {
			key: queryKeys.statsRequestFunnelRequesters(currentRange, sid, mType, currentSort),
			enabled: true,
			cache: false,
			keepPreviousData: true,
			fallbackError: "Couldn't load requester breakdown. Check your connection and try again.",
			fetcher: (signal) =>
				api
					.GET('/api/v1/stats/request-funnel/requesters', {
						params: {
							query: {
								range: currentRange,
								...(sid ? { serverId: sid } : {}),
								...(mType ? { mediaType: mType } : {}),
								sort: currentSort,
								limit: PAGE_SIZE,
								offset: 0
							}
						},
						signal
					})
					.then(unwrap)
		};
	});

	const funnel = $derived(funnelQuery.data);
	const requestersReport = $derived(requestersQuery.data);
	const loadingFunnel = $derived(funnelQuery.fetching);
	const loadingRequesters = $derived(requestersQuery.fetching);
	const funnelError = $derived(funnelQuery.error);
	const requestersError = $derived(requestersQuery.error);

	const storageParts = $derived(splitFormattedUnit(formatBytes(funnel?.totalRequestedBytes ?? 0)));
	const activeSteps = $derived(funnel ? buildFunnelSteps(funnel.stages, audienceScope) : []);
	const activeBuckets = $derived(
		funnel
			? audienceScope === 'anyone'
				? funnel.timeToFirstPlayBuckets
				: funnel.requesterTimeToFirstPlayBuckets
			: []
	);
	const activeWatchRate = $derived(
		funnel
			? audienceScope === 'anyone'
				? funnel.stages.watchedByAnyoneRatePercent
				: funnel.stages.watchedByRequesterRatePercent
			: null
	);
	const activeStartedCount = $derived(
		funnel
			? audienceScope === 'anyone'
				? funnel.stages.startedByAnyoneCount
				: funnel.stages.startedByRequesterCount
			: 0
	);
	const activeCompletedCount = $derived(
		funnel
			? audienceScope === 'anyone'
				? funnel.stages.completedByAnyoneCount
				: funnel.stages.completedByRequesterCount
			: 0
	);
	const activeMedianSec = $derived(
		funnel
			? audienceScope === 'anyone'
				? funnel.medianTimeToFirstPlaySec
				: funnel.requesterMedianTimeToFirstPlaySec
			: null
	);
	const activeP90Sec = $derived(
		funnel
			? audienceScope === 'anyone'
				? funnel.p90TimeToFirstPlaySec
				: funnel.requesterP90TimeToFirstPlaySec
			: null
	);

	let loadMoreAbort: AbortController | null = null;
	function abortLoadMore() {
		if (loadMoreAbort) {
			loadMoreAbort.abort();
			loadMoreAbort = null;
		}
	}

	onDestroy(abortLoadMore);

	$effect(() => {
		void serverId;
		void range;
		void mediaTypeFilter;
		void sort;
		abortLoadMore();
		loadingMore = false;
		loadMoreError = null;
	});

	const hasResettableFilters = $derived(range !== 'all' || mediaTypeFilter !== 'all');
	const emptyWindowTitle = $derived.by(() => {
		const mediaLabel =
			mediaTypeFilter === 'movie'
				? 'movie'
				: mediaTypeFilter === 'tv'
					? 'TV show'
					: 'Seerr';
		return range === 'all'
			? `No ${mediaLabel} requests matched`
			: `No ${mediaLabel} requests in ${formatFunnelRangeLabel(range).toLowerCase()}`;
	});
	const emptyWindowDescription = $derived.by(() => {
		if (mediaTypeFilter !== 'all' && range !== 'all') {
			return 'Try widening the date range or switching back to all media types.';
		}
		if (mediaTypeFilter !== 'all') {
			return 'No synced requests match this media type yet. Switch back to all media types to see every request.';
		}
		if (range !== 'all') {
			return 'No synced requests fall inside this date range. Expand to all time to view earlier requests.';
		}
		return 'None of the synced Seerr requests match this media server yet.';
	});

	function resetEmptyFilters() {
		range = 'all';
		mediaTypeFilter = 'all';
	}

	function splitFormattedUnit(formatted: string): { value: string; unit: string } {
		const idx = formatted.indexOf(' ');
		if (idx === -1) return { value: formatted, unit: '' };
		return { value: formatted.slice(0, idx), unit: formatted.slice(idx + 1) };
	}

	function requesterProfileHref(
		item: Pick<RequestFunnelRequesterDto, 'miruAccountId' | 'miruUserId' | 'requesterMatched'>
	): string | null {
		if (!item.requesterMatched) return null;
		const target = item.miruAccountId ?? item.miruUserId;
		return target ? `/users/${encodeURIComponent(target)}` : null;
	}

	function toggleSort(column: SortColumn) {
		switch (column) {
			case 'requests':
				sort = sort === 'requests_desc' ? 'requests_asc' : 'requests_desc';
				break;
			case 'requester_watch_rate':
				sort =
					sort === 'requester_watch_rate_desc'
						? 'requester_watch_rate_asc'
						: 'requester_watch_rate_desc';
				break;
			case 'overall_watch_rate':
				sort =
					sort === 'overall_watch_rate_desc'
						? 'overall_watch_rate_asc'
						: 'overall_watch_rate_desc';
				break;
			case 'median_time':
				sort = sort === 'median_time_asc' ? 'median_time_desc' : 'median_time_asc';
				break;
			case 'size':
				sort = sort === 'size_desc' ? 'size_asc' : 'size_desc';
				break;
		}
	}

	function ariaSortFor(column: SortColumn): 'ascending' | 'descending' | 'none' {
		if (!sort.startsWith(`${column}_`)) return 'none';
		return sort.endsWith('_asc') ? 'ascending' : 'descending';
	}

	async function loadMoreRequesters() {
		if (loadingRequesters || loadingMore || !requestersReport) return;
		if (requestersReport.requesters.length >= requestersReport.totalRequesters) return;

		const sid = serverId?.trim() || null;
		const currentRange = range;
		const mType = activeMediaType;
		const currentSort = sort;
		const expectedKey = queryKeys.statsRequestFunnelRequesters(currentRange, sid, mType, currentSort);
		const offset = requestersReport.requesters.length;

		abortLoadMore();
		const controller = new AbortController();
		loadMoreAbort = controller;
		loadingMore = true;
		loadMoreError = null;
		try {
			const page = unwrap(
				await api.GET('/api/v1/stats/request-funnel/requesters', {
					params: {
						query: {
							range: currentRange,
							...(sid ? { serverId: sid } : {}),
							...(mType ? { mediaType: mType } : {}),
							sort: currentSort,
							limit: PAGE_SIZE,
							offset
						}
					},
					signal: controller.signal
				})
			);
			if (
				loadMoreAbort !== controller ||
				controller.signal.aborted ||
				requestersQuery.dataKey !== expectedKey ||
				!requestersReport
			) {
				return;
			}
			const existingKeys = new Set(requestersReport.requesters.map((r) => r.requesterKey));
			const appended = page.requesters.filter((r) => !existingKeys.has(r.requesterKey));
			requestersQuery.setData({
				...page,
				requesters: [...requestersReport.requesters, ...appended]
			});
		} catch (e) {
			if (loadMoreAbort !== controller || controller.signal.aborted) return;
			loadMoreError = e instanceof MiruApiError ? e.detail : "Couldn't load more requesters. Try again.";
		} finally {
			if (loadMoreAbort === controller) {
				loadMoreAbort = null;
				loadingMore = false;
			}
		}
	}
</script>

<div class="flex flex-col gap-5" data-testid="request-funnel-panel">
	{#if funnelError}
		<div
			role="alert"
			class="flex flex-wrap items-center justify-between gap-3 rounded-xl border border-danger/50 bg-danger-soft px-4 py-3 text-xs text-danger"
		>
			<span>{funnelError}</span>
			<Button
				variant="outline"
				size="sm"
				class="shrink-0"
				onclick={() => {
					void funnelQuery.refetch();
					void requestersQuery.refetch();
				}}
			>
				<RotateCw class="h-3.5 w-3.5" aria-hidden="true" />
				Try again
			</Button>
		</div>
	{:else if loadingFunnel && !funnel}
		<div role="status" aria-busy="true" class="flex flex-col gap-5">
			<span class="sr-only">Analyzing Seerr request funnel…</span>
			<div class="overflow-hidden rounded-xl border border-border bg-surface">
				<div class="grid grid-cols-2 lg:grid-cols-4">
					{#each [0, 1, 2, 3] as idx (idx)}
						<div class="flex flex-col gap-2 border-b border-border px-3.5 py-3 lg:border-r lg:border-b-0 sm:px-4 sm:py-3.5">
							<Skeleton class="h-3.5 w-24" />
							<Skeleton class="h-7 w-20" />
							<Skeleton tone="muted" class="h-3.5 w-32" />
						</div>
					{/each}
				</div>
			</div>
			<div class="grid grid-cols-1 gap-5 lg:grid-cols-2">
				{#each [0, 1] as idx (idx)}
					<div class="flex flex-col gap-3 rounded-xl border border-border bg-surface p-4">
						<Skeleton class="h-4 w-36" />
						{#each [0, 1, 2, 3] as row (row)}
							<div class="flex flex-col gap-1.5">
								<Skeleton tone="muted" class="h-3.5 w-44" />
								<Skeleton rounded="full" class="h-2 w-full" />
							</div>
						{/each}
					</div>
				{/each}
			</div>
		</div>
	{:else if funnel && !funnel.seerrConfigured}
		<EmptyState
			icon={Link2}
			title="Connect Seerr to track the request funnel"
			description="Add your Seerr URL and API key in Admin to measure how quickly requested titles get watched and each requester's follow-through rate."
			action={{ label: 'Configure Seerr', href: '/admin#integrations' }}
		/>
	{:else if funnel && !funnel.seerrEnabled && funnel.cachedRequestCount === 0}
		<EmptyState
			icon={PauseCircle}
			title="Seerr request sync is paused"
			description="Enable the Seerr integration in Admin so Miru can sync media requests and calculate watch conversion."
			action={{ label: 'Open Integrations', href: '/admin#integrations' }}
		/>
	{:else if funnel && funnel.cachedRequestCount === 0}
		<EmptyState
			icon={CalendarClock}
			title="No Seerr requests synced yet"
			description="Run the Seerr request sync in Admin, or wait for the next scheduled run."
			action={{ label: 'Open Scheduled Tasks', href: '/admin#tasks' }}
		/>
	{:else if funnel}
		{#if !funnel.seerrEnabled}
			<div
				role="status"
				class="flex flex-wrap items-center justify-between gap-3 rounded-xl border border-warning/40 bg-warning-soft/50 px-4 py-2.5 text-xs"
			>
				<div class="flex min-w-0 items-center gap-2 text-fg-secondary">
					<PauseCircle class="h-4 w-4 shrink-0 text-warning" aria-hidden="true" />
					<span>
						Seerr request sync is paused. Showing results from <span class="font-mono tabular-nums">{funnel.cachedRequestCount.toLocaleString()}</span> {funnel.cachedRequestCount === 1 ? 'cached request' : 'cached requests'}.
					</span>
				</div>
				<a
					href="/admin#integrations"
					class="shrink-0 rounded-sm font-heading text-xs font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
				>
					Manage in Admin
				</a>
			</div>
		{/if}

		<!-- Filter Toolbar -->
		<div class="flex flex-wrap items-center justify-between gap-2">
			<div class="flex flex-wrap items-center gap-2">
				<SegmentedControl
					options={RANGE_OPTIONS}
					value={range}
					onchange={(next) => (range = next)}
					label="Funnel date range"
					mono
				/>

				<SegmentedControl
					options={MEDIA_TYPE_OPTIONS}
					value={mediaTypeFilter}
					onchange={(next) => (mediaTypeFilter = next)}
					label="Media type filter"
				/>
			</div>

			<div class="inline-flex max-w-full items-center gap-1.5">
				<span aria-hidden="true" class="shrink-0 font-heading text-xs font-medium text-fg-muted">
					Watched by
				</span>
				<SegmentedControl
					options={AUDIENCE_OPTIONS}
					value={audienceScope}
					onchange={(next) => (audienceScope = next)}
					label="Watched by"
				/>
			</div>
		</div>

		<!-- Unified KPI Hero Card -->
		<section
			aria-label="Request funnel summary"
			class={cn(
				'overflow-hidden rounded-xl border border-border bg-surface shadow-xs transition-opacity duration-150 dark:shadow-none',
				loadingFunnel && 'opacity-65'
			)}
		>
			<div class="grid grid-cols-2 lg:grid-cols-4">
				<div class="flex flex-col gap-2 border-b border-border px-3.5 py-3 lg:border-r lg:border-b-0 sm:px-4 sm:py-3.5">
					<span class="inline-flex items-center gap-1.5 font-heading text-xs font-semibold text-fg-secondary">
						<Inbox class="h-3.5 w-3.5 shrink-0 text-fg-muted" aria-hidden="true" />
						Requested
					</span>
					<p class="font-mono text-2xl font-bold leading-none tracking-tight text-fg-primary tabular-nums sm:text-[1.625rem]">
						{funnel.stages.requestedCount.toLocaleString()}
					</p>
					<p class="mt-auto pt-0.5 text-xs text-fg-muted">
						{#if funnel.stages.requestedCount > 0}
							<span class="font-mono tabular-nums">{funnel.stages.availableCount.toLocaleString()}</span> available (<span class="font-mono tabular-nums">{formatFunnelPercent(funnel.stages.availableRatePercent)}</span>)
						{:else}
							No requests in {formatFunnelRangeLabel(range).toLowerCase()}
						{/if}
					</p>
				</div>

				<div class="flex flex-col gap-2 border-b border-l border-border px-3.5 py-3 lg:border-r lg:border-b-0 lg:border-l-0 sm:px-4 sm:py-3.5">
					<span class="inline-flex items-center gap-1.5 font-heading text-xs font-semibold text-fg-secondary">
						<CheckCircle2 class="h-3.5 w-3.5 shrink-0 text-fg-muted" aria-hidden="true" />
						Watch-Through
					</span>
					<p
						class={cn(
							'font-mono text-2xl font-bold leading-none tracking-tight tabular-nums sm:text-[1.625rem]',
							activeWatchRate != null ? 'text-fg-primary' : 'text-fg-muted'
						)}
					>
						{formatFunnelPercent(activeWatchRate)}
					</p>
					<p class="mt-auto pt-0.5 text-xs text-fg-muted">
						{#if funnel.stages.availableCount > 0}
							<span class="font-mono tabular-nums">{activeStartedCount.toLocaleString()}</span> of <span class="font-mono tabular-nums">{funnel.stages.availableCount.toLocaleString()}</span> started{#if audienceScope === 'requester'}{' '}by requester{/if}{' · '}<span class="font-mono tabular-nums">{activeCompletedCount.toLocaleString()}</span> completed
						{:else}
							No available titles yet
						{/if}
					</p>
				</div>

				<div class="flex flex-col gap-2 border-r border-border px-3.5 py-3 lg:border-r sm:px-4 sm:py-3.5">
					<span class="inline-flex items-center gap-1.5 font-heading text-xs font-semibold text-fg-secondary">
						<Clock class="h-3.5 w-3.5 shrink-0 text-fg-muted" aria-hidden="true" />
						Median Time to Play
					</span>
					<p
						class={cn(
							'font-mono text-2xl font-bold leading-none tracking-tight tabular-nums sm:text-[1.625rem]',
							activeMedianSec != null ? 'text-fg-primary' : 'text-fg-muted'
						)}
					>
						{formatFunnelDuration(activeMedianSec)}
					</p>
					<p
						class="mt-auto pt-0.5 text-xs text-fg-muted"
						title={activeP90Sec != null
							? '90th percentile elapsed time from availability to first play'
							: undefined}
					>
						{#if activeP90Sec != null}
							p90 <span class="font-mono tabular-nums">{formatFunnelDuration(activeP90Sec)}</span>{' · '}{audienceScope === 'requester' ? 'by requester' : 'by any viewer'}
						{:else if audienceScope === 'requester' && funnel.stages.startedByAnyoneCount > 0}
							No requester plays yet
						{:else}
							No plays recorded yet
						{/if}
					</p>
				</div>

				<div class="flex flex-col gap-2 px-3.5 py-3 sm:px-4 sm:py-3.5">
					<span class="inline-flex items-center gap-1.5 font-heading text-xs font-semibold text-fg-secondary">
						<HardDrive class="h-3.5 w-3.5 shrink-0 text-fg-muted" aria-hidden="true" />
						Requested Storage
					</span>
					<p class="font-mono leading-none tabular-nums">
						<span class="text-2xl font-bold tracking-tight text-fg-primary sm:text-[1.625rem]">
							{storageParts.value}
						</span>{#if storageParts.unit}{' '}<span class="text-xs font-semibold text-fg-secondary sm:text-sm">
							{storageParts.unit}
						</span>{/if}
					</p>
					<p class="mt-auto pt-0.5 text-xs text-fg-muted">
						{#if funnel.totalRequestedBytes === 0 && funnel.stages.availableCount === 0}
							No live files matched yet
						{:else}
							Live disk footprint · {formatFunnelRangeLabel(range)}
						{/if}
					</p>
				</div>
			</div>
		</section>

		{#if funnel.stages.requestedCount === 0}
			<div
				class={cn(
					'rounded-xl border border-border bg-surface shadow-xs transition-opacity duration-150 dark:shadow-none',
					loadingFunnel && 'opacity-65'
				)}
			>
				<EmptyState
					compact
					icon={CalendarClock}
					title={emptyWindowTitle}
					description={emptyWindowDescription}
					action={hasResettableFilters
						? {
								label: mediaTypeFilter !== 'all' ? 'Reset filters' : 'Show all time',
								onclick: resetEmptyFilters
							}
						: undefined}
					class="py-12"
				/>
			</div>
		{:else}
		<!-- Funnel Stages + Time-to-First-Play Distribution -->
		<div
			class={cn(
				'grid grid-cols-1 gap-5 transition-opacity duration-150 lg:grid-cols-2',
				loadingFunnel && 'opacity-65'
			)}
		>
			<!-- Conversion Funnel Card -->
			<section
				aria-label="Request conversion funnel"
				class="flex flex-col gap-4 rounded-xl border border-border bg-surface p-4 shadow-xs dark:shadow-none"
			>
				<div class="flex flex-wrap items-baseline justify-between gap-2">
					<div>
						<h2 class="font-heading text-sm font-semibold text-fg-primary">
							Conversion Funnel
						</h2>
						<p class="text-xs text-fg-muted">
							{audienceScope === 'anyone'
								? 'Titles played by any viewer after becoming available'
								: 'Titles played by the person who requested them'}
						</p>
					</div>
					<span class="font-heading text-xs font-medium text-fg-secondary">
						{audienceScope === 'anyone' ? 'Any viewer' : 'Requester only'}
					</span>
				</div>

				<div class="flex flex-col gap-3">
					{#each activeSteps as step (step.key)}
						<div class="flex flex-col gap-1.5">
							<div class="flex items-baseline justify-between gap-2 text-xs">
								<span class="font-heading font-medium text-fg-primary">
									{step.label}
								</span>
								<span class="flex items-baseline gap-2">
									{#if step.rateText}
										<span class="text-xs text-fg-muted">{step.rateText}</span>
									{/if}
									<span class="font-mono font-semibold text-fg-primary tabular-nums">
										{step.count.toLocaleString()}
									</span>
								</span>
							</div>
							<div
								aria-hidden="true"
								class="h-2 w-full overflow-hidden rounded-full bg-subtle"
							>
								<div
									class={cn(
										'h-full w-full origin-left rounded-full transition-transform duration-300 ease-[var(--ease-out-quart)] motion-reduce:transition-none',
										step.colorClass
									)}
									style:transform={statBarScale(step.barPercent)}
								></div>
							</div>
						</div>
					{/each}
				</div>
				<p class="mt-auto border-t border-border pt-3 text-xs text-fg-muted">
					Pre-request plays (for example, before a 4K upgrade) are excluded from conversion counts.
				</p>
			</section>

			<!-- Time-to-First-Play Distribution Card -->
			<section
				aria-label="Time to first play distribution"
				class="flex flex-col gap-4 rounded-xl border border-border bg-surface p-4 shadow-xs dark:shadow-none"
			>
				<div class="flex flex-wrap items-baseline justify-between gap-2">
					<div>
						<h2 class="font-heading text-sm font-semibold text-fg-primary">
							Time to First Play
						</h2>
						<p class="text-xs text-fg-muted">
							Elapsed time from availability to first {audienceScope === 'anyone' ? 'play' : 'requester play'}
						</p>
					</div>
					{#if activeMedianSec != null}
						<span class="text-xs text-fg-muted">
							Median <span class="font-mono font-semibold text-fg-primary tabular-nums">{formatFunnelDuration(activeMedianSec)}</span>{#if activeP90Sec != null}{' · '}p90 <span class="font-mono tabular-nums">{formatFunnelDuration(activeP90Sec)}</span>{/if}
						</span>
					{/if}
				</div>

				{#if funnel.stages.availableCount === 0}
					<EmptyState
						compact
						title="Waiting for titles to become available"
						description="Time-to-first-play buckets populate once requested titles finish downloading and sync into your libraries."
						class="py-8"
					/>
				{:else}
					<div class="flex flex-col gap-3">
						{#each activeBuckets as bucket (bucket.key)}
							{@const pct = bucket.sharePercent ?? 0}
							<div class="flex flex-col gap-1.5">
								<div class="flex items-baseline justify-between gap-2 text-xs">
									<span
										class={cn(
											'font-medium',
											bucket.key === 'never_watched'
												? 'font-heading text-fg-secondary'
												: 'font-mono text-fg-primary tabular-nums'
										)}
									>
										{bucket.label}
									</span>
									<span class="flex items-baseline gap-2">
										<span class="font-mono text-fg-muted tabular-nums">
											{formatFunnelPercent(bucket.sharePercent)}
										</span>
										<span class="min-w-8 text-right font-mono font-semibold text-fg-primary tabular-nums">
											{bucket.count.toLocaleString()}
										</span>
									</span>
								</div>
								<div
									aria-hidden="true"
									class="h-2 w-full overflow-hidden rounded-full bg-subtle"
								>
									<div
										class={cn(
											'h-full w-full origin-left rounded-full transition-transform duration-300 ease-[var(--ease-out-quart)] motion-reduce:transition-none',
											bucketBarColorClass(bucket.key)
										)}
										style:transform={statBarScale(pct)}
									></div>
								</div>
							</div>
						{/each}
					</div>
					<p class="mt-auto border-t border-border pt-3 text-xs text-fg-muted">
						Across <span class="font-mono tabular-nums">{funnel.stages.availableCount.toLocaleString()}</span> {funnel.stages.availableCount === 1 ? 'available request' : 'available requests'} in {formatFunnelRangeLabel(range).toLowerCase()}.
					</p>
				{/if}
			</section>
		</div>

		<!-- Requester Leaderboard -->
		<section class="flex flex-col gap-3.5" aria-label="Requester breakdown">
			<div class="flex flex-wrap items-baseline justify-between gap-2">
				<div class="min-w-0">
					<h2 class="font-heading text-sm font-semibold text-fg-primary">
						Requester Follow-Through
					</h2>
					<p class="text-xs text-fg-muted text-pretty">
						Watch rates, median time to first play, and requested disk footprint per Seerr requester.
					</p>
				</div>
				{#if requestersReport && requestersReport.totalRequesters > 0}
					<span data-testid="funnel-requesters-count" class="shrink-0 text-xs text-fg-muted">
						{#if requestersReport.requesters.length < requestersReport.totalRequesters}
							Showing <span class="font-mono tabular-nums">{requestersReport.requesters.length.toLocaleString()}</span> of <span class="font-mono tabular-nums">{requestersReport.totalRequesters.toLocaleString()}</span> requesters
						{:else}
							<span class="font-mono tabular-nums">{requestersReport.totalRequesters.toLocaleString()}</span> {requestersReport.totalRequesters === 1 ? 'requester' : 'requesters'}
						{/if}
					</span>
				{/if}
			</div>

			{#if requestersError}
				<div
					role="alert"
					class="flex flex-wrap items-center justify-between gap-3 rounded-xl border border-danger/50 bg-danger-soft px-4 py-3 text-xs text-danger"
				>
					<span>{requestersError}</span>
					<Button
						variant="outline"
						size="sm"
						class="shrink-0"
						onclick={() => void requestersQuery.refetch()}
					>
						<RotateCw class="h-3.5 w-3.5" aria-hidden="true" />
						Try again
					</Button>
				</div>
			{:else if loadingRequesters && !requestersReport}
				<div role="status" aria-busy="true" class="overflow-hidden rounded-xl border border-border bg-surface">
					<span class="sr-only">Loading requester breakdown…</span>
					<div class="divide-y divide-border">
						{#each [0, 1, 2, 3] as idx (idx)}
							<div class="flex items-center justify-between gap-4 px-4 py-3">
								<Skeleton class="h-4 w-32" />
								<Skeleton tone="muted" class="h-3.5 w-20" />
								<Skeleton tone="muted" class="hidden h-3.5 w-20 md:block" />
								<Skeleton class="h-4 w-16" />
							</div>
						{/each}
					</div>
				</div>
			{:else if !requestersReport || requestersReport.requesters.length === 0}
				<div class="rounded-xl border border-border bg-surface shadow-xs dark:shadow-none">
					<EmptyState
						compact
						title="No requesters in this window"
						description="Try selecting a wider date range or clearing the media type filter."
						class="py-10"
					/>
				</div>
			{:else}
				<div class={cn('flex flex-col gap-3.5 transition-opacity duration-150', loadingRequesters && 'opacity-65')}>
					<div class="overflow-hidden rounded-xl border border-border bg-surface shadow-xs dark:shadow-none">
						<div class="overflow-x-auto">
							<table class="w-full border-collapse text-left">
								<thead>
									<tr class="border-b border-border bg-elevated font-heading text-xs font-semibold text-fg-muted">
										<th scope="col" class="px-4 py-2.5">Requester</th>
										<th
											scope="col"
											aria-sort={ariaSortFor('requests')}
											class="p-0 text-right"
										>
											<button
												type="button"
												onclick={() => toggleSort('requests')}
												class={cn(
													'group inline-flex w-full cursor-pointer items-center justify-end gap-1 px-4 py-2.5 transition-colors hover:text-fg-primary focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-focus-ring',
													sort.startsWith('requests_') && 'text-fg-primary'
												)}
											>
												Requests
												{#if !sort.startsWith('requests_')}
													<ArrowUpDown class="h-3 w-3 opacity-50 transition-opacity group-hover:opacity-100" aria-hidden="true" />
												{:else if sort === 'requests_desc'}
													<ArrowDown class="h-3 w-3 text-fg-primary" aria-hidden="true" />
												{:else}
													<ArrowUp class="h-3 w-3 text-fg-primary" aria-hidden="true" />
												{/if}
											</button>
										</th>
										<th
											scope="col"
											aria-sort={ariaSortFor('requester_watch_rate')}
											class="hidden p-0 text-right md:table-cell"
										>
											<button
												type="button"
												onclick={() => toggleSort('requester_watch_rate')}
												class={cn(
													'group inline-flex w-full cursor-pointer items-center justify-end gap-1 px-4 py-2.5 transition-colors hover:text-fg-primary focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-focus-ring',
													sort.startsWith('requester_watch_rate_') && 'text-fg-primary'
												)}
											>
												Requester Watch
												{#if !sort.startsWith('requester_watch_rate_')}
													<ArrowUpDown class="h-3 w-3 opacity-50 transition-opacity group-hover:opacity-100" aria-hidden="true" />
												{:else if sort === 'requester_watch_rate_desc'}
													<ArrowDown class="h-3 w-3 text-fg-primary" aria-hidden="true" />
												{:else}
													<ArrowUp class="h-3 w-3 text-fg-primary" aria-hidden="true" />
												{/if}
											</button>
										</th>
										<th
											scope="col"
											aria-sort={ariaSortFor('overall_watch_rate')}
											class="hidden p-0 text-right md:table-cell"
										>
											<button
												type="button"
												onclick={() => toggleSort('overall_watch_rate')}
												class={cn(
													'group inline-flex w-full cursor-pointer items-center justify-end gap-1 px-4 py-2.5 transition-colors hover:text-fg-primary focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-focus-ring',
													sort.startsWith('overall_watch_rate_') && 'text-fg-primary'
												)}
											>
												Overall Watch
												{#if !sort.startsWith('overall_watch_rate_')}
													<ArrowUpDown class="h-3 w-3 opacity-50 transition-opacity group-hover:opacity-100" aria-hidden="true" />
												{:else if sort === 'overall_watch_rate_desc'}
													<ArrowDown class="h-3 w-3 text-fg-primary" aria-hidden="true" />
												{:else}
													<ArrowUp class="h-3 w-3 text-fg-primary" aria-hidden="true" />
												{/if}
											</button>
										</th>
										<th
											scope="col"
											aria-sort={ariaSortFor('median_time')}
											class="hidden p-0 text-right lg:table-cell"
										>
											<button
												type="button"
												onclick={() => toggleSort('median_time')}
												title="Median elapsed time from availability to first play by any viewer"
												class={cn(
													'group inline-flex w-full cursor-pointer items-center justify-end gap-1 px-4 py-2.5 transition-colors hover:text-fg-primary focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-focus-ring',
													sort.startsWith('median_time_') && 'text-fg-primary'
												)}
											>
												Median Wait
												{#if !sort.startsWith('median_time_')}
													<ArrowUpDown class="h-3 w-3 opacity-50 transition-opacity group-hover:opacity-100" aria-hidden="true" />
												{:else if sort === 'median_time_desc'}
													<ArrowDown class="h-3 w-3 text-fg-primary" aria-hidden="true" />
												{:else}
													<ArrowUp class="h-3 w-3 text-fg-primary" aria-hidden="true" />
												{/if}
											</button>
										</th>
										<th
											scope="col"
											aria-sort={ariaSortFor('size')}
											class="hidden p-0 text-right sm:table-cell"
										>
											<button
												type="button"
												onclick={() => toggleSort('size')}
												class={cn(
													'group inline-flex w-full cursor-pointer items-center justify-end gap-1 px-4 py-2.5 transition-colors hover:text-fg-primary focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-focus-ring',
													sort.startsWith('size_') && 'text-fg-primary'
												)}
											>
												Storage
												{#if !sort.startsWith('size_')}
													<ArrowUpDown class="h-3 w-3 opacity-50 transition-opacity group-hover:opacity-100" aria-hidden="true" />
												{:else if sort === 'size_desc'}
													<ArrowDown class="h-3 w-3 text-fg-primary" aria-hidden="true" />
												{:else}
													<ArrowUp class="h-3 w-3 text-fg-primary" aria-hidden="true" />
												{/if}
											</button>
										</th>
										{#if onInspectZombieRequester}
											<th scope="col" class="hidden px-4 py-2.5 text-right lg:table-cell">
												Unwatched
											</th>
										{/if}
									</tr>
								</thead>
								<tbody class="divide-y divide-border text-xs">
									{#each requestersReport.requesters as entry (entry.requesterKey)}
										{@const profileHref = requesterProfileHref(entry)}
										<tr class="transition-colors hover:bg-elevated/70">
											<td class="px-4 py-3 align-top">
												<div class="flex min-w-0 flex-col gap-0.5">
													{#if profileHref}
														<a
															href={profileHref}
															title={`View ${entry.displayName}'s watch history`}
															class="inline-flex min-h-6 w-fit items-center rounded-sm font-heading text-xs font-semibold text-fg-primary hover:text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
														>
															{entry.displayName}
														</a>
													{:else}
														<span class="inline-flex min-h-6 items-center font-heading text-xs font-semibold text-fg-primary">
															{entry.displayName}
														</span>
														<span
															class="text-xs text-fg-muted"
															title="No matching Miru user was found for this Seerr requester"
														>
															Unlinked Seerr user
														</span>
													{/if}
													<div class="flex flex-wrap items-center gap-x-3 gap-y-0.5 text-xs text-fg-muted md:hidden">
														<span>
															Req <span class="font-mono tabular-nums text-fg-secondary">{formatFunnelPercent(entry.watchedByRequesterPercent)}</span>
														</span>
														<span>
															Any <span class="font-mono tabular-nums text-fg-secondary">{formatFunnelPercent(entry.watchedByAnyonePercent)}</span>
														</span>
														{#if entry.medianTimeToFirstPlaySec != null}
															<span>
																<span class="font-mono tabular-nums">{formatFunnelDuration(entry.medianTimeToFirstPlaySec)}</span> median
															</span>
														{/if}
													</div>
													{#if onInspectZombieRequester && entry.unwatchedCount > 0}
														<button
															type="button"
															aria-label={`Inspect ${entry.displayName}'s ${entry.unwatchedCount.toLocaleString()} unwatched ${entry.unwatchedCount === 1 ? 'request' : 'requests'} in Zombie Requests`}
															title="Open Zombie Requests filtered to this requester"
															onclick={() => onInspectZombieRequester(entry.requesterKey, entry.displayName)}
															class="mt-0.5 inline-flex min-h-8 w-fit cursor-pointer items-center gap-0.5 rounded-sm py-1 font-heading text-xs font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring lg:hidden"
														>
															<span class="font-mono tabular-nums">{entry.unwatchedCount.toLocaleString()}</span> unwatched<ChevronRight class="h-3 w-3" aria-hidden="true" />
														</button>
													{/if}
												</div>
											</td>
											<td class="whitespace-nowrap px-4 py-3 align-top text-right">
												<div class="flex flex-col items-end gap-0.5">
													<span class="inline-flex min-h-6 items-center font-mono text-xs font-semibold text-fg-primary tabular-nums">
														{entry.totalRequests.toLocaleString()}
													</span>
													<span class="text-xs text-fg-muted">
														<span class="font-mono tabular-nums">{entry.availableCount.toLocaleString()}</span> available
													</span>
												</div>
											</td>
											<td class="hidden whitespace-nowrap px-4 py-3 align-top text-right md:table-cell">
												<div class="flex flex-col items-end gap-0.5">
													<span
														class={cn(
															'inline-flex min-h-6 items-center font-mono text-xs font-semibold tabular-nums',
															entry.watchedByRequesterPercent != null ? 'text-fg-primary' : 'text-fg-muted'
														)}
														title={!entry.requesterMatched
															? 'Requester is not linked to a Miru user'
															: undefined}
													>
														{formatFunnelPercent(entry.watchedByRequesterPercent)}
													</span>
													{#if entry.requesterMatched && entry.availableCount > 0}
														<span class="font-mono text-xs text-fg-muted tabular-nums">
															{entry.watchedByRequesterCount.toLocaleString()}/{entry.availableCount.toLocaleString()}
														</span>
													{/if}
												</div>
											</td>
											<td class="hidden whitespace-nowrap px-4 py-3 align-top text-right md:table-cell">
												<div class="flex flex-col items-end gap-0.5">
													<span
														class={cn(
															'inline-flex min-h-6 items-center font-mono text-xs font-semibold tabular-nums',
															entry.watchedByAnyonePercent != null ? 'text-fg-primary' : 'text-fg-muted'
														)}
													>
														{formatFunnelPercent(entry.watchedByAnyonePercent)}
													</span>
													{#if entry.availableCount > 0}
														<span class="font-mono text-xs text-fg-muted tabular-nums">
															{entry.watchedByAnyoneCount.toLocaleString()}/{entry.availableCount.toLocaleString()}
														</span>
													{/if}
												</div>
											</td>
											<td class="hidden whitespace-nowrap px-4 py-3 align-top text-right lg:table-cell">
												<div class="flex flex-col items-end gap-0.5">
													<span
														class={cn(
															'inline-flex min-h-6 items-center font-mono text-xs tabular-nums',
															entry.medianTimeToFirstPlaySec != null
																? 'font-medium text-fg-primary'
																: 'text-fg-muted'
														)}
													>
														{formatFunnelDuration(entry.medianTimeToFirstPlaySec)}
													</span>
													{#if entry.requesterMatched && entry.requesterMedianTimeToFirstPlaySec != null && entry.requesterMedianTimeToFirstPlaySec !== entry.medianTimeToFirstPlaySec}
														<span
															class="text-xs text-fg-muted"
															title="Median elapsed time from availability to first play by the requester"
														>
															Req <span class="font-mono tabular-nums">{formatFunnelDuration(entry.requesterMedianTimeToFirstPlaySec)}</span>
														</span>
													{/if}
												</div>
											</td>
											<td class="hidden whitespace-nowrap px-4 py-3 align-top text-right font-mono text-xs font-semibold text-fg-primary tabular-nums sm:table-cell">
												<span class="inline-flex min-h-6 items-center justify-end">
													{formatBytes(entry.totalRequestedBytes)}
												</span>
											</td>
											{#if onInspectZombieRequester}
												<td class="hidden whitespace-nowrap px-4 py-3 align-top text-right lg:table-cell">
													{#if entry.unwatchedCount > 0}
														<button
															type="button"
															aria-label={`Inspect ${entry.displayName}'s ${entry.unwatchedCount.toLocaleString()} unwatched ${entry.unwatchedCount === 1 ? 'request' : 'requests'} in Zombie Requests`}
															title="Open Zombie Requests filtered to this requester"
															onclick={() => onInspectZombieRequester(entry.requesterKey, entry.displayName)}
															class="inline-flex min-h-6 cursor-pointer items-center justify-end gap-0.5 rounded-sm font-heading text-xs font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
														>
															<span class="font-mono tabular-nums">{entry.unwatchedCount.toLocaleString()}</span> unwatched<ChevronRight class="h-3.5 w-3.5" aria-hidden="true" />
														</button>
													{:else if entry.availableCount > 0}
														<span class="inline-flex min-h-6 items-center text-xs text-fg-muted">
															All watched
														</span>
													{:else}
														<span class="inline-flex min-h-6 items-center font-mono text-xs text-fg-muted">
															—
														</span>
													{/if}
												</td>
											{/if}
										</tr>
									{/each}
								</tbody>
							</table>
						</div>
					</div>

					{#if loadMoreError}
						<div
							role="alert"
							class="flex flex-wrap items-center justify-between gap-3 rounded-lg border border-danger/50 bg-danger-soft px-4 py-2.5 text-xs text-danger"
						>
							<span>{loadMoreError}</span>
							<button
								type="button"
								onclick={() => void loadMoreRequesters()}
								class="shrink-0 cursor-pointer rounded-sm font-heading text-xs font-semibold text-danger hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
							>
								Try again
							</button>
						</div>
					{/if}

					{#if requestersReport.requesters.length < requestersReport.totalRequesters}
						<div class="flex flex-wrap items-center justify-between gap-3 pt-1">
							<span class="text-xs text-fg-muted">
								Showing <span class="font-mono tabular-nums">{requestersReport.requesters.length.toLocaleString()}</span> of <span class="font-mono tabular-nums">{requestersReport.totalRequesters.toLocaleString()}</span> {requestersReport.totalRequesters === 1 ? 'requester' : 'requesters'}
							</span>
							<Button
								variant="outline"
								size="sm"
								disabled={loadingMore}
								onclick={() => void loadMoreRequesters()}
							>
								{loadingMore ? 'Loading more…' : 'Load more'}
							</Button>
						</div>
					{/if}
				</div>
			{/if}
		</section>
		{/if}
	{/if}
</div>
