<script lang="ts">
	import { onDestroy, untrack } from 'svelte';
	import ArrowDown from '@lucide/svelte/icons/arrow-down';
	import ArrowUp from '@lucide/svelte/icons/arrow-up';
	import ArrowUpDown from '@lucide/svelte/icons/arrow-up-down';
	import CalendarClock from '@lucide/svelte/icons/calendar-clock';
	import Download from '@lucide/svelte/icons/download';
	import ExternalLink from '@lucide/svelte/icons/external-link';
	import HardDrive from '@lucide/svelte/icons/hard-drive';
	import LayoutGrid from '@lucide/svelte/icons/layout-grid';
	import Link2 from '@lucide/svelte/icons/link-2';
	import PauseCircle from '@lucide/svelte/icons/pause-circle';
	import RotateCw from '@lucide/svelte/icons/rotate-cw';
	import Table2 from '@lucide/svelte/icons/table-2';
	import User from '@lucide/svelte/icons/user';
	import X from '@lucide/svelte/icons/x';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type {
		ZombieRequestItemResponse,
		ZombieRequestMediaType,
		ZombieRequestScope,
		ZombieRequestSort,
		ZombieRequestsResponse
	} from '$api/types';
	import Button from '$components/ui/Button.svelte';
	import EmptyState from '$components/ui/EmptyState.svelte';
	import SegmentedControl, { type SegmentOption } from '$components/ui/SegmentedControl.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import ProxiedImage from '$components/miru/ProxiedImage.svelte';
	import ServerBadge from '$components/miru/ServerBadge.svelte';
	import { createMiruQuery, queryKeys } from '$lib/query/createMiruQuery.svelte';
	import {
		buildZombieRequestsCsv,
		zombieRequestsCsvFilename
	} from '$lib/zombieRequestsCsv';
	import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
	import { preferencesStore } from '$stores/preferences.svelte';
	import { serversStore } from '$stores/servers.svelte';
	import {
		cn,
		formatBytes,
		formatCalendarDate,
		formatCount,
		formatDateTime,
		formatIsoDateInTimeZone,
		formatResolutionLabel,
		safeHttpUrl
	} from '$lib/utils';

	type Props = {
		serverId?: string | null;
		initialRequesterKey?: string | null;
		initialRequesterName?: string | null;
		onRequesterChange?: (requesterKey: string | null) => void;
	};

	let {
		serverId = null,
		initialRequesterKey = null,
		initialRequesterName = null,
		onRequesterChange
	}: Props = $props();

	type ZombieViewMode = 'table' | 'cards';
	type MediaFilterValue = 'all' | ZombieRequestMediaType;

	const PAGE_SIZE = 50;
	const EXPORT_BATCH_SIZE = 500;

	const THRESHOLD_OPTIONS: ReadonlyArray<SegmentOption<number>> = [
		{ value: 30, label: '30d' },
		{ value: 60, label: '60d' },
		{ value: 90, label: '90d' },
		{ value: 180, label: '180d' }
	];

	const SCOPE_OPTIONS: ReadonlyArray<SegmentOption<ZombieRequestScope>> = [
		{
			value: 'anyone',
			label: 'Anyone',
			title: 'Flag titles with zero plays across all users since the request'
		},
		{
			value: 'requester',
			label: 'Requester',
			title: 'Flag titles with zero plays by the person who requested them'
		}
	];

	const MEDIA_TYPE_OPTIONS: ReadonlyArray<SegmentOption<MediaFilterValue>> = [
		{ value: 'all', label: 'All' },
		{ value: 'movie', label: 'Movies' },
		{ value: 'tv', label: 'TV Shows' }
	];

	const VIEW_OPTIONS: ReadonlyArray<SegmentOption<ZombieViewMode>> = [
		{ value: 'table', label: 'Table', icon: Table2 },
		{ value: 'cards', label: 'Cards', icon: LayoutGrid }
	];

	let unwatchedDays = $state<number>(60);
	let scope = $state<ZombieRequestScope>('anyone');
	let mediaTypeFilter = $state<MediaFilterValue>('all');
	const initialRequesterValue = untrack(() => initialRequesterKey?.trim() || null);
	let selectedRequesterKey = $state<string | null>(initialRequesterValue);
	let lastSyncedInitialRequester: string | null = initialRequesterValue;
	let sort = $state<ZombieRequestSort>('size_desc');
	let viewMode = $state<ZombieViewMode>('table');

	$effect(() => {
		const incoming = initialRequesterKey?.trim() || null;
		if (incoming !== lastSyncedInitialRequester) {
			lastSyncedInitialRequester = incoming;
			selectedRequesterKey = incoming;
		}
	});

	let loadingMore = $state(false);
	let loadMoreError = $state<string | null>(null);
	let extraItems = $state.raw<ZombieRequestItemResponse[]>([]);
	let extraItemsKey = $state<string | null>(null);
	let extraItemsBaseReport = $state.raw<ZombieRequestsResponse | null>(null);
	let extraTotalCount = $state<number | null>(null);
	let exportingCsv = $state(false);
	let exportError = $state<string | null>(null);

	const activeMediaType = $derived<ZombieRequestMediaType | null>(
		mediaTypeFilter === 'all' ? null : mediaTypeFilter
	);

	const zombieQuery = createMiruQuery<ZombieRequestsResponse>(() => {
		const sid = serverId?.trim() || null;
		const days = unwatchedDays;
		const currentScope = scope;
		const reqKey = selectedRequesterKey;
		const mType = activeMediaType;
		const currentSort = sort;
		return {
			key: queryKeys.librariesZombieRequests(sid, days, currentScope, reqKey, mType, currentSort),
			enabled: true,
			keepPreviousData: true,
			fallbackError: "Couldn't load zombie requests. Check your connection and try again.",
			fetcher: (signal) =>
				api
					.GET('/api/v1/libraries/zombie-requests', {
						params: {
							query: {
								...(sid ? { serverId: sid } : {}),
								unwatchedDays: days,
								scope: currentScope,
								...(reqKey ? { requesterId: reqKey } : {}),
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

	const report = $derived(zombieQuery.data);
	const loading = $derived(zombieQuery.loading);
	const refreshing = $derived(zombieQuery.refreshing);
	const fetching = $derived(zombieQuery.fetching);
	const error = $derived(zombieQuery.error);

	const activeExtraItems = $derived(
		extraItemsKey !== null &&
			extraItemsKey === zombieQuery.dataKey &&
			extraItemsBaseReport !== null &&
			extraItemsBaseReport === report
			? extraItems
			: []
	);
	const displayedItems = $derived.by(() => {
		const base = report?.items ?? [];
		if (activeExtraItems.length === 0) return base;
		const seen = new Set(base.map((item) => item.requestId));
		return [...base, ...activeExtraItems.filter((item) => !seen.has(item.requestId))];
	});
	const totalZombieCount = $derived(
		extraItemsKey !== null &&
			extraItemsKey === zombieQuery.dataKey &&
			extraItemsBaseReport !== null &&
			extraItemsBaseReport === report &&
			extraTotalCount !== null
			? extraTotalCount
			: (report?.totalZombieCount ?? 0)
	);

	const selectedRequesterBreakdown = $derived(
		selectedRequesterKey
			? (report?.requesterBreakdown.find((r) => r.requesterKey === selectedRequesterKey) ?? null)
			: null
	);
	const selectedRequesterLabel = $derived(
		selectedRequesterBreakdown?.displayName ??
			(selectedRequesterKey && selectedRequesterKey === (initialRequesterKey?.trim() || null)
				? initialRequesterName?.trim() || null
				: null)
	);

	const topRequester = $derived(report?.requesterBreakdown[0] ?? null);
	const reclaimableParts = $derived(splitFormattedUnit(formatBytes(report?.totalReclaimableBytes ?? 0)));

	function safeDays(daysSinceAvailable: number): number {
		return Math.max(0, Math.floor(daysSinceAvailable));
	}

	function splitFormattedUnit(formatted: string): { value: string; unit: string } {
		const idx = formatted.indexOf(' ');
		if (idx === -1) return { value: formatted, unit: '' };
		return { value: formatted.slice(0, idx), unit: formatted.slice(idx + 1) };
	}

	function formatRequestDate(atMs: number | null | undefined): {
		iso: string;
		label: string;
		full: string;
	} | null {
		if (typeof atMs !== 'number' || !Number.isFinite(atMs) || atMs <= 0) return null;
		const prefs = preferencesStore.prefs;
		const isoDay = formatIsoDateInTimeZone(atMs, prefs.timeZone);
		return {
			iso: new Date(atMs).toISOString(),
			label: formatCalendarDate(isoDay, prefs.dateFormat),
			full: formatDateTime(atMs, { ...prefs, relativeTimestamps: false })
		};
	}

	function resolveQualityLabel(item: Pick<ZombieRequestItemResponse, 'is4k' | 'videoResolution'>): {
		label: string;
		tone: 'accent' | 'neutral';
	} | null {
		if (item.is4k) return { label: '4K', tone: 'accent' };
		const formatted = formatResolutionLabel(item.videoResolution);
		if (!formatted) return null;
		return { label: formatted, tone: formatted === '4K' ? 'accent' : 'neutral' };
	}

	const showServerColumn = $derived.by(() => {
		if (serversStore.hasMultipleServers) return true;
		const items = displayedItems;
		if (items.length <= 1) return false;
		const ids = new Set<string>();
		for (const item of items) {
			ids.add(item.serverId);
			if (ids.size > 1) return true;
		}
		return false;
	});

	const hasActiveFilters = $derived(selectedRequesterKey !== null || mediaTypeFilter !== 'all');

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
		void unwatchedDays;
		void scope;
		void mediaTypeFilter;
		void selectedRequesterKey;
		void sort;
		abortLoadMore();
		loadingMore = false;
		loadMoreError = null;
		exportError = null;
	});

	$effect(() => {
		if (
			extraItemsKey !== null &&
			(zombieQuery.dataKey !== extraItemsKey || report !== extraItemsBaseReport)
		) {
			extraItems = [];
			extraItemsKey = null;
			extraItemsBaseReport = null;
			extraTotalCount = null;
		}
	});

	function toggleSort(column: 'size' | 'age') {
		if (column === 'size') {
			sort = sort === 'size_desc' ? 'size_asc' : 'size_desc';
		} else {
			sort = sort === 'age_desc' ? 'age_asc' : 'age_desc';
		}
	}

	function setRequesterFilter(next: string | null) {
		selectedRequesterKey = next;
		lastSyncedInitialRequester = next;
		onRequesterChange?.(next);
	}

	function toggleRequesterFilter(requesterKey: string) {
		setRequesterFilter(selectedRequesterKey === requesterKey ? null : requesterKey);
	}

	function clearFilters() {
		setRequesterFilter(null);
		mediaTypeFilter = 'all';
	}

	function openMediaDetails(item: ZombieRequestItemResponse) {
		void mediaDetailsModal.open(item.ratingKey, { serverId: item.serverId });
	}

	function requesterProfileHref(
		item: Pick<ZombieRequestItemResponse, 'miruAccountId' | 'miruUserId' | 'requesterMatched'>
	): string | null {
		if (!item.requesterMatched) return null;
		const target = item.miruAccountId ?? item.miruUserId;
		return target ? `/users/${encodeURIComponent(target)}` : null;
	}

	function resolveServerDisplay(item: ZombieRequestItemResponse): {
		id: string;
		name: string;
		type: string | null;
	} {
		const storeServer = serversStore.byId(item.serverId);
		return {
			id: item.serverId,
			name: item.serverName?.trim() || storeServer?.name || item.serverId,
			type: item.serverType?.trim() || storeServer?.serverType || null
		};
	}

	async function loadMore() {
		if (fetching || loadingMore || !report) return;
		if (displayedItems.length >= totalZombieCount) return;

		const sid = serverId?.trim() || null;
		const days = unwatchedDays;
		const currentScope = scope;
		const reqKey = selectedRequesterKey;
		const mType = activeMediaType;
		const currentSort = sort;
		const expectedKey = queryKeys.librariesZombieRequests(
			sid,
			days,
			currentScope,
			reqKey,
			mType,
			currentSort
		);
		const offset = displayedItems.length;

		abortLoadMore();
		const controller = new AbortController();
		loadMoreAbort = controller;
		loadingMore = true;
		loadMoreError = null;
		try {
			const page = unwrap(
				await api.GET('/api/v1/libraries/zombie-requests', {
					params: {
						query: {
							...(sid ? { serverId: sid } : {}),
							unwatchedDays: days,
							scope: currentScope,
							...(reqKey ? { requesterId: reqKey } : {}),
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
				zombieQuery.dataKey !== expectedKey ||
				!report
			) {
				return;
			}
			const existingIds = new Set(displayedItems.map((item) => item.requestId));
			const appended = page.items.filter((item) => !existingIds.has(item.requestId));
			extraItemsKey = expectedKey;
			extraItemsBaseReport = report;
			if (appended.length > 0) {
				extraItems = [...activeExtraItems, ...appended];
			}
			extraTotalCount = page.totalZombieCount;
		} catch (e) {
			if (loadMoreAbort !== controller || controller.signal.aborted) return;
			loadMoreError = e instanceof MiruApiError ? e.detail : "Couldn't load more requests. Try again.";
		} finally {
			if (loadMoreAbort === controller) {
				loadMoreAbort = null;
				loadingMore = false;
			}
		}
	}

	async function exportCsv() {
		if (!report || exportingCsv || fetching || totalZombieCount === 0) return;

		const sid = serverId?.trim() || undefined;
		const days = unwatchedDays;
		const currentScope = scope;
		const reqKey = selectedRequesterKey ?? undefined;
		const mType = activeMediaType ?? undefined;
		const currentSort = sort;
		const reqLabel = selectedRequesterBreakdown?.displayName ?? null;

		exportingCsv = true;
		exportError = null;
		try {
			let allItems: ZombieRequestItemResponse[];
			if (displayedItems.length >= totalZombieCount) {
				allItems = [...displayedItems];
			} else {
				allItems = [];
				const seenIds = new Set<number>();
				let offset = 0;
				let expectedTotal = totalZombieCount;
				while (allItems.length < expectedTotal && offset < 100_000) {
					const batch = unwrap(
						await api.GET('/api/v1/libraries/zombie-requests', {
							params: {
								query: {
									...(sid ? { serverId: sid } : {}),
									unwatchedDays: days,
									scope: currentScope,
									...(reqKey ? { requesterId: reqKey } : {}),
									...(mType ? { mediaType: mType } : {}),
									sort: currentSort,
									limit: EXPORT_BATCH_SIZE,
									offset
								}
							}
						})
					);
					expectedTotal = batch.totalZombieCount;
					if (batch.items.length === 0) break;
					for (const item of batch.items) {
						if (!seenIds.has(item.requestId)) {
							seenIds.add(item.requestId);
							allItems.push(item);
						}
					}
					offset += batch.items.length;
				}
			}

			const csv = buildZombieRequestsCsv(allItems);
			const filename = zombieRequestsCsvFilename(days, currentScope, reqLabel);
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
			exportError = e instanceof MiruApiError ? e.detail : "Couldn't export CSV. Try again.";
		} finally {
			exportingCsv = false;
		}
	}
</script>

<div class="flex flex-col gap-5" data-testid="zombie-requests-panel">
	{#if error}
		<div
			role="alert"
			class="flex flex-wrap items-center justify-between gap-3 rounded-xl border border-danger/50 bg-danger-soft px-4 py-3 text-xs text-danger"
		>
			<span>{error}</span>
			<Button
				variant="outline"
				size="sm"
				class="shrink-0"
				onclick={() => void zombieQuery.refetch()}
			>
				<RotateCw class="h-3.5 w-3.5" aria-hidden="true" />
				Try again
			</Button>
		</div>
	{:else if loading && !report}
		<div role="status" aria-busy="true" class="flex flex-col gap-5">
			<span class="sr-only">Analyzing Seerr requests…</span>
			<div class="overflow-hidden rounded-xl border border-border bg-surface">
				<div class="grid grid-cols-2 sm:grid-cols-3">
					<div class="flex flex-col gap-2 border-b border-border px-3.5 py-3 sm:border-r sm:border-b-0 sm:px-4 sm:py-3.5">
						<Skeleton class="h-3.5 w-24" />
						<Skeleton class="h-7 w-24" />
						<Skeleton tone="muted" class="h-3.5 w-32" />
					</div>
					<div class="flex flex-col gap-2 border-b border-l border-border px-3.5 py-3 sm:border-r sm:border-b-0 sm:border-l-0 sm:px-4 sm:py-3.5">
						<Skeleton class="h-3.5 w-24" />
						<Skeleton class="h-7 w-16" />
						<Skeleton tone="muted" class="h-3.5 w-32" />
					</div>
					<div class="col-span-2 flex flex-col gap-2 px-3.5 py-3 sm:col-span-1 sm:px-4 sm:py-3.5">
						<Skeleton class="h-3.5 w-24" />
						<Skeleton class="h-7 w-28" />
						<Skeleton tone="muted" class="h-3.5 w-36" />
					</div>
				</div>
			</div>
			<div class="overflow-hidden rounded-xl border border-border bg-surface">
				<div class="divide-y divide-border">
					{#each [0, 1, 2, 3, 4] as idx (idx)}
						<div class="flex items-center gap-4 px-4 py-3">
							<div class="flex flex-1 flex-col gap-1.5">
								<Skeleton class="h-4 w-48 max-w-full" />
								<Skeleton tone="muted" class="h-3.5 w-32" />
							</div>
							<Skeleton tone="muted" class="hidden h-3.5 w-24 md:block" />
							<Skeleton class="h-4 w-16 shrink-0" />
						</div>
					{/each}
				</div>
			</div>
		</div>
	{:else if report && !report.seerrConfigured}
		<EmptyState
			icon={Link2}
			title="Connect Seerr to detect zombie requests"
			description="Add your Seerr URL and API key in Admin to cross-reference media requests against playback history and spot unwatched downloads."
			action={{ label: 'Configure Seerr', href: '/admin#integrations' }}
		/>
	{:else if report && !report.seerrEnabled && report.cachedRequestCount === 0}
		<EmptyState
			icon={PauseCircle}
			title="Seerr request sync is paused"
			description="Enable the Seerr integration in Admin so Miru can sync media requests and flag unwatched titles."
			action={{ label: 'Open Integrations', href: '/admin#integrations' }}
		/>
	{:else if report && report.cachedRequestCount === 0}
		<EmptyState
			icon={CalendarClock}
			title="No Seerr requests synced yet"
			description="Run the Seerr request sync in Admin, or wait for the next scheduled run."
			action={{ label: 'Open Scheduled Tasks', href: '/admin#tasks' }}
		/>
	{:else if report}
		{#if !report.seerrEnabled}
			<div
				role="status"
				class="flex flex-wrap items-center justify-between gap-3 rounded-xl border border-warning/40 bg-warning-soft/50 px-4 py-2.5 text-xs"
			>
				<div class="flex min-w-0 items-center gap-2 text-fg-secondary">
					<PauseCircle class="h-4 w-4 shrink-0 text-warning" aria-hidden="true" />
					<span>
						Seerr request sync is paused. Showing results from <span class="font-mono tabular-nums">{report.cachedRequestCount.toLocaleString()}</span> {report.cachedRequestCount === 1 ? 'cached request' : 'cached requests'}.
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

		<!-- Unified Summary + Requester Breakdown Card (mirrors Libraries Overview & Storage ROI rhythm) -->
		<section
			aria-label="Zombie requests summary"
			class={cn(
				'overflow-hidden rounded-xl border border-border bg-surface shadow-xs transition-opacity duration-150 motion-reduce:transition-none dark:shadow-none',
				refreshing && 'opacity-65'
			)}
		>
			<div class="grid grid-cols-2 sm:grid-cols-3">
				<div class="flex flex-col gap-2 border-b border-border px-3.5 py-3 sm:border-r sm:border-b-0 sm:px-4 sm:py-3.5">
					<span class="inline-flex items-center gap-1.5 font-heading text-xs font-semibold text-fg-secondary">
						<HardDrive class="h-3.5 w-3.5 shrink-0 text-fg-muted" aria-hidden="true" />
						Reclaimable Storage
					</span>
					<p class="font-mono leading-none tabular-nums">
						<span class="text-2xl font-bold tracking-tight text-fg-primary sm:text-[1.625rem]">
							{reclaimableParts.value}
						</span>{#if reclaimableParts.unit}{' '}<span class="text-xs font-semibold text-fg-secondary sm:text-sm">
							{reclaimableParts.unit}
						</span>{/if}
					</p>
					<p class="mt-auto pt-0.5 text-xs text-fg-muted">
						{#if selectedRequesterLabel}
							Requested by {selectedRequesterLabel}
						{:else if selectedRequesterKey}
							Filtered to selected requester
						{:else}
							Across <span class="font-mono tabular-nums">{totalZombieCount.toLocaleString()}</span> {totalZombieCount === 1 ? 'matching request' : 'matching requests'}
						{/if}
					</p>
				</div>
				<div class="flex flex-col gap-2 border-b border-l border-border px-3.5 py-3 sm:border-r sm:border-b-0 sm:border-l-0 sm:px-4 sm:py-3.5">
					<span class="inline-flex items-center gap-1.5 font-heading text-xs font-semibold text-fg-secondary">
						<CalendarClock class="h-3.5 w-3.5 shrink-0 text-fg-muted" aria-hidden="true" />
						Flagged Requests
					</span>
					<p class="font-mono text-2xl font-bold leading-none tracking-tight text-fg-primary tabular-nums sm:text-[1.625rem]">
						{totalZombieCount.toLocaleString()}
					</p>
					<p class="mt-auto pt-0.5 text-xs text-fg-muted">
						{report.scope === 'anyone' ? '0 plays by anyone' : '0 plays by requester'}
						<span aria-hidden="true"> · </span>
						available ≥ <span class="font-mono tabular-nums">{report.unwatchedDays}d</span>
					</p>
				</div>
				<div class="col-span-2 flex flex-col gap-2 px-3.5 py-3 sm:col-span-1 sm:px-4 sm:py-3.5">
					<span class="inline-flex items-center gap-1.5 font-heading text-xs font-semibold text-fg-secondary">
						<User class="h-3.5 w-3.5 shrink-0 text-fg-muted" aria-hidden="true" />
						Top Requester
					</span>
					<p
						class={cn(
							'truncate font-heading text-2xl font-bold leading-none tracking-tight sm:text-[1.625rem]',
							topRequester ? 'text-fg-primary' : 'text-fg-muted'
						)}
					>
						{topRequester ? topRequester.displayName : 'None'}
					</p>
					<p class="mt-auto pt-0.5 text-xs text-fg-muted">
						{#if topRequester}
							<span class="font-mono tabular-nums">{topRequester.zombieCount.toLocaleString()}</span> {topRequester.zombieCount === 1 ? 'request' : 'requests'}
							<span aria-hidden="true"> · </span>
							<span class="font-mono tabular-nums">{formatBytes(topRequester.totalReclaimableBytes)}</span>
						{:else}
							No flagged requests in window
						{/if}
					</p>
				</div>
			</div>

			{#if report.requesterBreakdown.length > 0 || selectedRequesterKey}
				<div
					role="region"
					aria-label="Breakdown by requester"
					class="flex flex-col gap-2 border-t border-border px-3.5 py-3 sm:px-4"
				>
					<div class="flex flex-wrap items-center justify-between gap-2">
						<span class="font-heading text-xs font-semibold text-fg-secondary">
							Filter by requester
						</span>
						{#if selectedRequesterKey}
							<button
								type="button"
								onclick={() => setRequesterFilter(null)}
								class="inline-flex min-h-6 cursor-pointer items-center gap-1 rounded-sm font-heading text-xs font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
							>
								<X class="h-3 w-3" aria-hidden="true" />
								Show all requesters
							</button>
						{/if}
					</div>
					{#if report.requesterBreakdown.length > 0}
						<div class="flex flex-wrap items-center gap-2">
							{#each report.requesterBreakdown as entry (entry.requesterKey)}
								{@const active = selectedRequesterKey === entry.requesterKey}
								<button
									type="button"
									aria-pressed={active}
									onclick={() => toggleRequesterFilter(entry.requesterKey)}
									class={cn(
										'inline-flex min-h-8 cursor-pointer items-center gap-2 rounded-lg border px-2.5 py-1 text-xs transition-colors focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring',
										active
											? 'border-accent/60 bg-accent-soft text-accent-hi'
											: 'border-border bg-elevated/60 text-fg-primary hover:border-border-strong hover:bg-elevated'
									)}
								>
									<span class={cn('max-w-44 truncate font-heading', active ? 'font-semibold' : 'font-medium')}>
										{entry.displayName}
									</span>
									<span
										aria-hidden="true"
										class={cn('h-3.5 w-px shrink-0', active ? 'bg-accent/40' : 'bg-border-strong/70')}
									></span>
									<span class={cn('font-mono text-xs tabular-nums', active ? 'text-accent-hi' : 'text-fg-muted')}>
										{entry.zombieCount.toLocaleString()} · {formatBytes(entry.totalReclaimableBytes)}
									</span>
								</button>
							{/each}
						</div>
					{:else if selectedRequesterKey}
						<p class="text-xs text-fg-muted">
							Filtered to <span class="font-heading font-semibold text-fg-primary">{selectedRequesterLabel ?? 'selected requester'}</span> — none of their requests have gone unwatched for at least <span class="font-mono tabular-nums">{report.unwatchedDays}</span> days.
						</p>
					{/if}
				</div>
			{/if}
		</section>

		<!-- Controls + Results -->
		<section class="flex flex-col gap-3.5" aria-label="Zombie requests list">
			<div class="flex flex-col gap-2.5 sm:flex-row sm:items-start sm:justify-between">
				<div class="min-w-0">
					<h2 class="font-heading text-sm font-semibold text-fg-primary">
						Unwatched Seerr Requests
					</h2>
					<p class="text-xs text-fg-muted text-pretty">
						Available for at least <span class="font-mono tabular-nums">{unwatchedDays}</span> days with {scope === 'anyone'
							? 'no plays by anyone'
							: 'no plays by the requester'}.
					</p>
				</div>

				<Button
					variant="outline"
					size="sm"
					class="shrink-0 self-start"
					disabled={exportingCsv || refreshing || totalZombieCount === 0}
					onclick={() => void exportCsv()}
				>
					<Download class="h-3.5 w-3.5" aria-hidden="true" />
					{exportingCsv ? 'Exporting…' : 'Export CSV'}
				</Button>
			</div>

			<div class="flex flex-wrap items-center justify-between gap-2">
				<div class="flex flex-wrap items-center gap-2">
					<SegmentedControl
						options={THRESHOLD_OPTIONS}
						value={unwatchedDays}
						onchange={(days) => (unwatchedDays = days)}
						label="Unwatched threshold"
						mono
					/>

					<div class="inline-flex max-w-full items-center gap-1.5">
						<span aria-hidden="true" class="shrink-0 font-heading text-xs font-medium text-fg-muted">
							Unwatched by
						</span>
						<SegmentedControl
							options={SCOPE_OPTIONS}
							value={scope}
							onchange={(next) => (scope = next)}
							label="Unwatched by"
						/>
					</div>

					<SegmentedControl
						options={MEDIA_TYPE_OPTIONS}
						value={mediaTypeFilter}
						onchange={(next) => (mediaTypeFilter = next)}
						label="Media type filter"
					/>
				</div>

				<SegmentedControl
					options={VIEW_OPTIONS}
					value={viewMode}
					onchange={(next) => (viewMode = next)}
					label="Zombie requests view"
				/>
			</div>

			{#if exportError}
				<div
					role="alert"
					class="flex flex-wrap items-center justify-between gap-3 rounded-lg border border-danger/50 bg-danger-soft px-4 py-2.5 text-xs text-danger"
				>
					<span>{exportError}</span>
					<div class="flex shrink-0 items-center gap-2">
						<button
							type="button"
							onclick={() => void exportCsv()}
							class="cursor-pointer rounded-sm font-heading text-xs font-semibold text-danger hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
						>
							Try again
						</button>
						<button
							type="button"
							aria-label="Dismiss export error"
							onclick={() => (exportError = null)}
							class="inline-flex h-6 w-6 cursor-pointer items-center justify-center rounded-md text-danger/80 hover:text-danger focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
						>
							<X class="h-3.5 w-3.5" aria-hidden="true" />
						</button>
					</div>
				</div>
			{/if}

			{#if displayedItems.length === 0}
				<div class={cn('rounded-xl border border-border bg-surface shadow-xs transition-opacity duration-150 motion-reduce:transition-none dark:shadow-none', refreshing && 'opacity-65')}>
					<EmptyState
						compact
						title={selectedRequesterLabel
							? `No unwatched requests for ${selectedRequesterLabel} past ${report.unwatchedDays} days`
							: hasActiveFilters
								? 'No matching requests'
								: `No unwatched requests past ${report.unwatchedDays} days`}
						description={hasActiveFilters
							? 'Try clearing the requester or media type filter, or lowering the age threshold.'
							: report.scope === 'anyone'
								? `Every Seerr request available for at least ${report.unwatchedDays} days has been watched at least once.`
								: `Every matched requester has watched their requests available for at least ${report.unwatchedDays} days.`}
						action={hasActiveFilters ? { label: 'Clear filters', onclick: clearFilters } : undefined}
						class="py-10"
					/>
				</div>
			{:else}
				<div
					data-testid="zombie-results"
					class={cn('flex flex-col gap-3.5 transition-opacity duration-150 motion-reduce:transition-none', refreshing && 'opacity-65')}
				>
					<div class="flex flex-wrap items-center justify-between gap-2 text-xs text-fg-muted">
						<span data-testid="zombie-showing-count">
							Showing <span class="font-mono tabular-nums">{displayedItems.length.toLocaleString()}</span> of <span class="font-mono tabular-nums">{totalZombieCount.toLocaleString()}</span> {totalZombieCount === 1 ? 'request' : 'requests'}
						</span>
						{#if selectedRequesterBreakdown}
							<span class="text-xs text-fg-secondary">
								Filtered to <span class="font-heading font-semibold text-fg-primary">{selectedRequesterBreakdown.displayName}</span>
							</span>
						{/if}
					</div>

					{#if viewMode === 'table'}
						<div class="overflow-hidden rounded-xl border border-border bg-surface shadow-xs dark:shadow-none">
							<div class="overflow-x-auto">
								<table class="w-full border-collapse text-left">
									<thead>
										<tr class="border-b border-border bg-elevated font-heading text-xs font-semibold text-fg-muted">
											<th scope="col" class="px-4 py-2.5">Title</th>
											<th scope="col" class="hidden px-4 py-2.5 md:table-cell">Requester</th>
											<th
												scope="col"
												aria-sort={sort === 'age_desc'
													? 'descending'
													: sort === 'age_asc'
														? 'ascending'
														: 'none'}
												class="hidden p-0 lg:table-cell"
											>
												<button
													type="button"
													onclick={() => toggleSort('age')}
													class={cn(
														'group inline-flex w-full cursor-pointer items-center gap-1 px-4 py-2.5 transition-colors hover:text-fg-primary focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-focus-ring',
														sort.startsWith('age_') && 'text-fg-primary'
													)}
												>
													Available
													{#if !sort.startsWith('age_')}
														<ArrowUpDown class="h-3 w-3 opacity-50 transition-opacity group-hover:opacity-100" aria-hidden="true" />
													{:else if sort === 'age_desc'}
														<ArrowDown class="h-3 w-3 text-fg-primary" aria-hidden="true" />
													{:else}
														<ArrowUp class="h-3 w-3 text-fg-primary" aria-hidden="true" />
													{/if}
												</button>
											</th>
											<th scope="col" class="hidden px-4 py-2.5 md:table-cell">Watch Status</th>
											{#if showServerColumn}
												<th scope="col" class="hidden px-4 py-2.5 xl:table-cell">Server</th>
											{/if}
											<th
												scope="col"
												aria-sort={sort === 'size_desc'
													? 'descending'
													: sort === 'size_asc'
														? 'ascending'
														: 'none'}
												class="p-0 text-right"
											>
												<button
													type="button"
													onclick={() => toggleSort('size')}
													class={cn(
														'group inline-flex w-full cursor-pointer items-center justify-end gap-1 px-4 py-2.5 transition-colors hover:text-fg-primary focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-focus-ring',
														sort.startsWith('size_') && 'text-fg-primary'
													)}
												>
													Size
													{#if !sort.startsWith('size_')}
														<ArrowUpDown class="h-3 w-3 opacity-50 transition-opacity group-hover:opacity-100" aria-hidden="true" />
													{:else if sort === 'size_desc'}
														<ArrowDown class="h-3 w-3 text-fg-primary" aria-hidden="true" />
													{:else}
														<ArrowUp class="h-3 w-3 text-fg-primary" aria-hidden="true" />
													{/if}
												</button>
											</th>
										</tr>
									</thead>
									<tbody class="divide-y divide-border text-xs">
										{#each displayedItems as item (item.requestId)}
											{@const server = resolveServerDisplay(item)}
											{@const profileHref = requesterProfileHref(item)}
											{@const quality = resolveQualityLabel(item)}
											{@const requestDate = formatRequestDate(item.requestedAtMs)}
											{@const ageDays = safeDays(item.daysSinceAvailable)}
											{@const seerrUrl = safeHttpUrl(item.seerrUrl)}
											<tr class="transition-colors hover:bg-elevated/70">
												<td class="px-4 py-3 align-top">
													<div class="flex min-w-0 flex-col gap-1">
														<div class="flex flex-wrap items-center gap-1.5">
															<button
																type="button"
																onclick={() => openMediaDetails(item)}
																class="inline-flex min-h-6 cursor-pointer items-center rounded-sm text-left font-heading text-xs font-semibold text-fg-primary hover:text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
															>
																{item.title}
															</button>
															{#if quality}
																<Tag tone={quality.tone} mono>{quality.label}</Tag>
															{/if}
														</div>
														<p class="flex flex-wrap items-center gap-x-1.5 gap-y-0.5 text-xs text-fg-muted">
															{#if item.year}
																<span class="font-mono tabular-nums">{item.year}</span>
																<span aria-hidden="true">·</span>
															{/if}
															<span>{item.mediaType === 'tv' ? 'TV' : 'Movie'}</span>
															{#if item.episodeCount != null}
																<span aria-hidden="true">·</span>
																<span><span class="font-mono tabular-nums">{item.episodeCount.toLocaleString()}</span> {item.episodeCount === 1 ? 'episode' : 'episodes'}</span>
															{/if}
															{#if seerrUrl}
																<span aria-hidden="true">·</span>
																<a
																	href={seerrUrl}
																	target="_blank"
																	rel="noopener noreferrer"
																	class="inline-flex min-h-6 items-center gap-1 rounded-sm font-heading font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
																>
																	<span>Open in Seerr<span class="sr-only"> — {item.title}</span></span>
																	<ExternalLink class="h-3 w-3 shrink-0" aria-hidden="true" />
																</a>
															{/if}
														</p>
														<div class="flex flex-wrap items-center gap-x-1.5 gap-y-0.5 text-xs text-fg-muted md:hidden">
															<span class="font-medium text-fg-secondary">{item.requesterDisplayName}</span>
															<span aria-hidden="true">·</span>
															<span><span class="font-mono tabular-nums">{ageDays.toLocaleString()}</span> {ageDays === 1 ? 'day' : 'days'} ago</span>
															<span aria-hidden="true">·</span>
															<span>
																{#if item.totalPlayCount === 0}
																	Never watched
																{:else}
																	<span class="font-mono tabular-nums">{item.totalPlayCount.toLocaleString()}</span> {item.totalPlayCount === 1 ? 'play' : 'plays'} by others
																{/if}
															</span>
														</div>
													</div>
												</td>
												<td class="hidden whitespace-nowrap px-4 py-3 align-top md:table-cell">
													<div class="flex flex-col gap-0.5">
														{#if profileHref}
															<a
																href={profileHref}
																class="inline-flex min-h-6 items-center rounded-sm font-heading text-xs font-medium text-fg-primary hover:text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
															>
																{item.requesterDisplayName}
															</a>
														{:else}
															<span class="inline-flex min-h-6 items-center font-heading text-xs font-medium text-fg-primary">
																{item.requesterDisplayName}
															</span>
															<span
																class="text-xs text-fg-muted"
																title="No matching Miru user was found for this Seerr requester"
															>
																Unlinked Seerr user
															</span>
														{/if}
													</div>
												</td>
												<td class="hidden whitespace-nowrap px-4 py-3 align-top lg:table-cell">
													<div class="flex flex-col gap-0.5">
														<span class="inline-flex min-h-6 items-center text-xs font-medium text-fg-primary">
															<span class="font-mono tabular-nums">{ageDays.toLocaleString()}</span>&nbsp;{ageDays === 1 ? 'day' : 'days'} ago
														</span>
														{#if requestDate}
															<span class="text-xs text-fg-muted">
																Requested <time datetime={requestDate.iso} title={requestDate.full} class="font-mono tabular-nums">{requestDate.label}</time>
															</span>
														{/if}
													</div>
												</td>
												<td class="hidden whitespace-nowrap px-4 py-3 align-top md:table-cell">
													{#if item.totalPlayCount === 0}
														<Tag tone="warning">Never watched</Tag>
													{:else}
														<div class="flex flex-col items-start gap-1">
															<Tag tone="neutral">Unwatched by requester</Tag>
															<span class="text-xs text-fg-muted">
																<span class="font-mono tabular-nums">{item.totalPlayCount.toLocaleString()}</span> {item.totalPlayCount === 1 ? 'play' : 'plays'} by others
															</span>
														</div>
													{/if}
												</td>
												{#if showServerColumn}
													<td class="hidden whitespace-nowrap px-4 py-3 align-top xl:table-cell">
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
													<span class="inline-flex min-h-6 items-center justify-end">{formatBytes(item.fileSizeBytes)}</span>
												</td>
											</tr>
										{/each}
									</tbody>
								</table>
							</div>
						</div>
					{:else}
						<div class="grid grid-cols-1 gap-3 md:grid-cols-2">
							{#each displayedItems as item (item.requestId)}
								{@const server = resolveServerDisplay(item)}
								{@const quality = resolveQualityLabel(item)}
								{@const ageDays = safeDays(item.daysSinceAvailable)}
								{@const seerrUrl = safeHttpUrl(item.seerrUrl)}
								<div
									class="group relative flex w-full items-center gap-3 rounded-2xl border border-border bg-surface p-3 text-left shadow-xs transition-[colors,transform,translate,scale] duration-150 hover:-translate-y-px hover:border-border-strong hover:bg-elevated/60 focus-within:border-border-strong motion-reduce:transition-none motion-reduce:hover:translate-y-0 dark:shadow-none"
								>
									<ProxiedImage
										src={item.thumbUrl}
										serverId={item.serverId}
										alt={item.title}
										fallbackLabel={item.title}
										variant="poster"
										width={56}
										height={80}
										aspect="poster"
										sizes="56px"
										class="h-20 w-14 shrink-0 rounded-sm"
									/>
									<div class="flex min-w-0 flex-1 flex-col gap-1.5">
										<div class="flex items-start justify-between gap-2">
											<button
												type="button"
												onclick={() => openMediaDetails(item)}
												class="min-w-0 cursor-pointer truncate rounded-sm text-left font-heading text-xs font-semibold text-fg-primary group-hover:text-accent-hi focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring after:absolute after:inset-0 after:rounded-2xl"
											>
												{item.title}
											</button>
											<span class="shrink-0 font-mono text-xs font-bold text-fg-primary tabular-nums">
												{formatBytes(item.fileSizeBytes)}
											</span>
										</div>

										<div class="flex flex-wrap items-center gap-1.5">
											{#if quality}
												<Tag tone={quality.tone} mono>{quality.label}</Tag>
											{/if}
											{#if item.year}
												<Tag tone="neutral" mono>{item.year}</Tag>
											{/if}
											<Tag tone="neutral">{item.mediaType === 'tv' ? 'TV' : 'Movie'}</Tag>
											{#if item.totalPlayCount === 0}
												<Tag tone="warning">Never watched</Tag>
											{:else}
												<Tag tone="neutral">
													{formatCount(item.totalPlayCount, 'play', 'plays')} by others
												</Tag>
											{/if}
											{#if showServerColumn && server.type}
												<ServerBadge
													serverId={server.id}
													serverType={server.type}
													serverName={server.name}
													compact
												/>
											{/if}
										</div>

										<div class="flex flex-wrap items-center justify-between gap-x-2 gap-y-0.5 text-xs text-fg-muted">
											<span class="truncate">
												Requested by <span class="font-medium text-fg-secondary">{item.requesterDisplayName}</span>
											</span>
											<div class="flex flex-wrap items-center gap-x-2 gap-y-0.5">
												<span>
													Available <span class="font-mono tabular-nums">{ageDays.toLocaleString()}</span> {ageDays === 1 ? 'day' : 'days'} ago
												</span>
												{#if seerrUrl}
													<a
														href={seerrUrl}
														target="_blank"
														rel="noopener noreferrer"
														class="relative z-10 inline-flex min-h-6 items-center gap-1 rounded-sm font-heading font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
													>
														<span>Open in Seerr<span class="sr-only"> — {item.title}</span></span>
														<ExternalLink class="h-3 w-3 shrink-0" aria-hidden="true" />
													</a>
												{/if}
											</div>
										</div>
									</div>
								</div>
							{/each}
						</div>
					{/if}

					{#if loadMoreError}
						<div
							role="alert"
							class="flex flex-wrap items-center justify-between gap-3 rounded-lg border border-danger/50 bg-danger-soft px-4 py-2.5 text-xs text-danger"
						>
							<span>{loadMoreError}</span>
							<button
								type="button"
								onclick={() => void loadMore()}
								class="shrink-0 cursor-pointer rounded-sm font-heading text-xs font-semibold text-danger hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
							>
								Try again
							</button>
						</div>
					{/if}

					{#if displayedItems.length < totalZombieCount}
						<div class="flex flex-wrap items-center justify-between gap-3 pt-1">
							<span class="text-xs text-fg-muted">
								Showing <span class="font-mono tabular-nums">{displayedItems.length.toLocaleString()}</span> of <span class="font-mono tabular-nums">{totalZombieCount.toLocaleString()}</span> {totalZombieCount === 1 ? 'request' : 'requests'}
							</span>
							<Button
								variant="outline"
								size="sm"
								disabled={loadingMore}
								onclick={() => void loadMore()}
							>
								{loadingMore ? 'Loading more…' : 'Load more'}
							</Button>
						</div>
					{/if}
				</div>
			{/if}
		</section>
	{/if}
</div>
