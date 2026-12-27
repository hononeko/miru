<script lang="ts">
	import { replaceState } from '$app/navigation';
	import { page } from '$app/state';
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import ChevronLeft from '@lucide/svelte/icons/chevron-left';
	import ChevronRight from '@lucide/svelte/icons/chevron-right';
	import Inbox from '@lucide/svelte/icons/inbox';
	import Link2 from '@lucide/svelte/icons/link-2';
	import Lock from '@lucide/svelte/icons/lock';
	import PauseCircle from '@lucide/svelte/icons/pause-circle';
	import RefreshCw from '@lucide/svelte/icons/refresh-cw';
	import RotateCw from '@lucide/svelte/icons/rotate-cw';
	import Search from '@lucide/svelte/icons/search';
	import ShieldAlert from '@lucide/svelte/icons/shield-alert';
	import X from '@lucide/svelte/icons/x';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type {
		MediaRequestItemDto,
		MediaRequestListResponse,
		MediaRequestQueueSort,
		MediaRequestQueueViewFilter,
		ZombieRequestMediaType
	} from '$api/types';
	import RequestDetailSheet from '$components/miru/requests/RequestDetailSheet.svelte';
	import RequestRowCard from '$components/miru/requests/RequestRowCard.svelte';
	import {
		buildSourceFilterKey,
		isRequestSort,
		isRequestViewFilter,
		REQUEST_SORT_OPTIONS,
		REQUEST_VIEW_TABS,
		sourceSettingsHref,
		unconfiguredSourceHref,
		type RequestDecisionKind
	} from '$components/miru/requests/requestHelpers';
	import Button from '$components/ui/Button.svelte';
	import EmptyState from '$components/ui/EmptyState.svelte';
	import PageHeader from '$components/ui/PageHeader.svelte';
	import SegmentedControl, { type SegmentOption } from '$components/ui/SegmentedControl.svelte';
	import Select, { type SelectOption } from '$components/ui/Select.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import {
		createMiruQuery,
		invalidateMiruQueries,
		queryKeys
	} from '$lib/query/createMiruQuery.svelte';
	import { cn } from '$lib/utils';
	import { authStore } from '$stores/auth.svelte';
	import { toastsStore } from '$stores/toasts.svelte';

	type MediaFilterValue = 'all' | ZombieRequestMediaType;

	const PAGE_SIZE = 25;

	const MEDIA_TYPE_OPTIONS: ReadonlyArray<SegmentOption<MediaFilterValue>> = [
		{ value: 'all', label: 'All' },
		{ value: 'movie', label: 'Movies' },
		{ value: 'tv', label: 'TV Shows' }
	];

	function readInitialParams(): {
		view: MediaRequestQueueViewFilter;
		sort: MediaRequestQueueSort;
		requestId: string | null;
	} {
		if (typeof window === 'undefined') {
			return { view: 'needs_approval', sort: 'requested_desc', requestId: null };
		}
		const params = new URLSearchParams(window.location.search);
		const rawView = params.get('view');
		const rawSort = params.get('sort');
		const rawRequest = params.get('request')?.trim() || null;
		return {
			view: isRequestViewFilter(rawView) ? rawView : 'needs_approval',
			sort: isRequestSort(rawSort) ? rawSort : 'requested_desc',
			requestId: rawRequest
		};
	}

	const initialParams = readInitialParams();

	let view = $state<MediaRequestQueueViewFilter>(initialParams.view);
	let sort = $state<MediaRequestQueueSort>(initialParams.sort);
	let sourceFilter = $state<string>('all');
	let mediaTypeFilter = $state<MediaFilterValue>('all');
	let searchInput = $state('');
	let debouncedSearch = $state('');
	let currentPage = $state(1);
	let selectedRequestId = $state<string | null>(initialParams.requestId);
	let selectedFallbackItem = $state.raw<MediaRequestItemDto | null>(null);
	let syncing = $state(false);
	let busyIds = $state<Record<string, boolean>>({});

	$effect(() => {
		const raw = searchInput.trim();
		if (raw === debouncedSearch) return;
		const timer = setTimeout(() => {
			debouncedSearch = raw;
			currentPage = 1;
		}, 220);
		return () => clearTimeout(timer);
	});

	function syncUrl(nextView: MediaRequestQueueViewFilter, nextRequestId: string | null) {
		if (typeof window === 'undefined') return;
		try {
			const url = new URL(window.location.href);
			if (nextView === 'needs_approval') {
				url.searchParams.delete('view');
			} else {
				url.searchParams.set('view', nextView);
			}
			if (nextRequestId) {
				url.searchParams.set('request', nextRequestId);
			} else {
				url.searchParams.delete('request');
			}
			const target = `${url.pathname}${url.search}${url.hash}`;
			let state: App.PageState = {};
			try {
				state = page.state ?? {};
			} catch {
				// Ignore inactive router in unit tests
			}
			void Promise.resolve(replaceState(target, state)).catch(() => {});
		} catch {
			// Best-effort URL sync
		}
	}

	const parsedSourceFilter = $derived.by(() => {
		if (sourceFilter === 'all') return { source: undefined, serverId: undefined };
		const sepIdx = sourceFilter.indexOf(':');
		if (sepIdx <= 0) return { source: sourceFilter, serverId: undefined };
		const sourceType = sourceFilter.slice(0, sepIdx);
		const instanceId = sourceFilter.slice(sepIdx + 1);
		return {
			source: sourceType,
			serverId: sourceType === 'silo' ? instanceId : undefined
		};
	});

	const filterSignature = $derived(
		`${view}|${sourceFilter}|${mediaTypeFilter}|${debouncedSearch}|${sort}|${currentPage}`
	);

	const requestsQuery = createMiruQuery<MediaRequestListResponse>(() => {
		const isAdmin = authStore.isAdmin;
		const currentView = view;
		const currentSort = sort;
		const mType = mediaTypeFilter === 'all' ? undefined : mediaTypeFilter;
		const q = debouncedSearch || undefined;
		const pageNum = currentPage;
		const { source, serverId } = parsedSourceFilter;
		const sig = filterSignature;
		return {
			key: isAdmin ? queryKeys.adminRequestsList(sig) : null,
			enabled: isAdmin && !authStore.loading,
			cache: false,
			keepPreviousData: true,
			fallbackError: "Couldn't load media requests. Check your connection and try again.",
			fetcher: (signal) =>
				api
					.GET('/api/v1/admin/requests', {
						params: {
							query: {
								view: currentView,
								sort: currentSort,
								page: pageNum,
								pageSize: PAGE_SIZE,
								...(source ? { source } : {}),
								...(serverId ? { serverId } : {}),
								...(mType ? { mediaType: mType } : {}),
								...(q ? { q } : {})
							}
						},
						signal
					})
					.then(unwrap)
		};
	});

	const data = $derived(requestsQuery.data);
	const items = $derived(data?.items ?? []);
	const counts = $derived(data?.counts ?? null);
	const sources = $derived(data?.sources ?? []);
	const unconfiguredSources = $derived(data?.unconfiguredSources ?? []);
	const totalCount = $derived(data?.totalCount ?? 0);
	const totalPages = $derived(Math.max(1, Math.ceil(totalCount / PAGE_SIZE)));

	const viewTabOptions = $derived.by((): ReadonlyArray<SegmentOption<MediaRequestQueueViewFilter>> =>
		REQUEST_VIEW_TABS.map((tab) => ({
			value: tab.value,
			label: tab.label,
			count: counts ? counts[tab.countKey] : undefined
		}))
	);

	const sourceSelectOptions = $derived.by((): ReadonlyArray<SelectOption<string>> => [
		{ value: 'all', label: 'All sources' },
		...sources.map((src) => ({
			value: buildSourceFilterKey(src.sourceType, src.sourceInstanceId),
			label: src.displayName
		}))
	]);

	const readOnlySources = $derived(sources.filter((src) => src.accessMode === 'READ_ONLY'));
	const unavailableSources = $derived(sources.filter((src) => src.accessMode === 'UNAVAILABLE'));
	const disabledSources = $derived(
		sources.filter((src) => !src.requestsEnabled || src.accessMode === 'DISABLED')
	);
	const hasActiveFilters = $derived(
		sourceFilter !== 'all' || mediaTypeFilter !== 'all' || debouncedSearch.length > 0
	);

	$effect(() => {
		if (data != null && currentPage > totalPages) {
			currentPage = totalPages;
		}
	});

	const headerSubtitle = $derived.by(() => {
		if (!counts) return 'Review and manage media requests across connected sources';
		if (sources.length === 0) return 'Connect Silo or Seerr to manage media requests in one queue';
		const pending = counts.needsApproval;
		if (pending > 0) {
			return `${pending.toLocaleString()} ${pending === 1 ? 'request' : 'requests'} awaiting approval · ${counts.total.toLocaleString()} total`;
		}
		return `${counts.total.toLocaleString()} ${counts.total === 1 ? 'request' : 'requests'} across ${sources.length} ${sources.length === 1 ? 'source' : 'sources'}`;
	});

	function selectView(next: MediaRequestQueueViewFilter) {
		if (next === view) return;
		view = next;
		currentPage = 1;
		syncUrl(next, selectedRequestId);
	}

	function openDetail(item: MediaRequestItemDto) {
		selectedFallbackItem = item;
		selectedRequestId = item.id;
		syncUrl(view, item.id);
	}

	function closeDetail() {
		selectedRequestId = null;
		selectedFallbackItem = null;
		syncUrl(view, null);
	}

	function clearFilters() {
		sourceFilter = 'all';
		mediaTypeFilter = 'all';
		searchInput = '';
		debouncedSearch = '';
		currentPage = 1;
	}

	function invalidateAllRequestData() {
		invalidateMiruQueries('admin:requests');
		invalidateMiruQueries('libraries:zombie-requests');
		invalidateMiruQueries('stats:request-funnel');
	}

	async function triggerSync() {
		if (syncing) return;
		syncing = true;
		try {
			const res = unwrap(await api.POST('/api/v1/admin/requests/sync'));
			invalidateAllRequestData();
			await requestsQuery.refetch();
			toastsStore.push({
				tone: res.sourcesFailed > 0 ? 'warning' : 'success',
				title: res.sourcesFailed > 0 ? 'Request sync completed with issues' : 'Media requests synced',
				detail: res.summary,
				dedupeKey: 'requests:sync'
			});
		} catch (err) {
			toastsStore.push({
				tone: 'error',
				title: "Couldn't sync media requests",
				detail: err instanceof MiruApiError ? err.detail : 'Check your connection and try again.',
				dedupeKey: 'requests:sync'
			});
		} finally {
			syncing = false;
		}
	}

	async function handleDecision(
		item: MediaRequestItemDto,
		kind: RequestDecisionKind,
		reason?: string
	): Promise<MediaRequestItemDto | void> {
		if (busyIds[item.id]) return;
		busyIds = { ...busyIds, [item.id]: true };
		try {
			let updated: MediaRequestItemDto;
			if (kind === 'approve') {
				updated = unwrap(
					await api.POST('/api/v1/admin/requests/{id}/approve', {
						params: { path: { id: item.id } }
					})
				);
			} else if (kind === 'retry') {
				updated = unwrap(
					await api.POST('/api/v1/admin/requests/{id}/retry', {
						params: { path: { id: item.id } }
					})
				);
			} else if (kind === 'decline') {
				updated = unwrap(
					await api.POST('/api/v1/admin/requests/{id}/decline', {
						params: { path: { id: item.id } },
						body: reason ? { reason } : {}
					})
				);
			} else {
				updated = unwrap(
					await api.POST('/api/v1/admin/requests/{id}/cancel', {
						params: { path: { id: item.id } },
						body: reason ? { reason } : {}
					})
				);
			}

			if (selectedRequestId === item.id) {
				selectedFallbackItem = updated;
			}

			const verb =
				kind === 'approve'
					? 'Approved'
					: kind === 'decline'
						? 'Declined'
						: kind === 'retry'
							? 'Retried'
							: 'Cancelled';
			toastsStore.push({
				tone: 'success',
				title: `${verb} ${item.title}`,
				detail: `Updated in ${item.sourceDisplayName}`,
				dedupeKey: `requests:decision:${item.id}`
			});

			invalidateAllRequestData();
			await requestsQuery.refetch();
			return updated;
		} catch (err) {
			toastsStore.push({
				tone: 'error',
				title: `Couldn't ${kind} ${item.title}`,
				detail: err instanceof MiruApiError ? err.detail : 'Try again in a moment.',
				dedupeKey: `requests:decision:${item.id}`
			});
		} finally {
			const next = { ...busyIds };
			delete next[item.id];
			busyIds = next;
		}
	}
</script>

<svelte:head>
	<title>Requests · Miru</title>
</svelte:head>

{#if !authStore.loading && !authStore.isAdmin}
	<EmptyState
		icon={ShieldAlert}
		title="Admin access required"
		description="Only Miru administrators can review and manage the unified media requests queue."
		action={{ label: 'Go to Profile', href: '/profile' }}
	/>
{:else}
	<div class="flex flex-col gap-5" data-testid="requests-page">
		<PageHeader title="Requests" subtitle={headerSubtitle}>
			{#snippet actions()}
				<Button
					variant="primary"
					size="sm"
					disabled={syncing || sources.length === 0}
					onclick={() => void triggerSync()}
					class="min-h-11 sm:min-h-8"
				>
					<RefreshCw
						aria-hidden="true"
						class={cn('h-3.5 w-3.5', syncing && 'animate-spin motion-reduce:animate-none')}
					/>
					{syncing ? 'Syncing…' : 'Sync now'}
				</Button>
			{/snippet}
		</PageHeader>

		{#if readOnlySources.length > 0}
			<div
				role="status"
				data-testid="requests-readonly-callout"
				class="flex flex-wrap items-center justify-between gap-3 rounded-xl border border-warning/40 bg-warning-soft/50 px-4 py-3 text-xs"
			>
				<div class="flex min-w-0 items-center gap-2.5 text-fg-secondary">
					<Lock class="h-4 w-4 shrink-0 text-warning" aria-hidden="true" />
					<span>
						<span class="font-heading font-semibold text-fg-primary">
							{readOnlySources.map((s) => s.displayName).join(', ')}
						</span>
						{readOnlySources.length === 1 ? ' is' : ' are'} connected with read-only access. Requests stay visible, while approval and decline actions require manage scope.
					</span>
				</div>
				<a
					href={sourceSettingsHref(readOnlySources[0])}
					class="shrink-0 font-heading text-xs font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
				>
					Update key in Admin
				</a>
			</div>
		{/if}

		{#if unavailableSources.length > 0}
			<div
				role="status"
				data-testid="requests-unavailable-callout"
				class="flex flex-wrap items-center justify-between gap-3 rounded-xl border border-danger/40 bg-danger-soft/60 px-4 py-3 text-xs"
			>
				<div class="flex min-w-0 items-center gap-2.5 text-fg-secondary">
					<AlertTriangle class="h-4 w-4 shrink-0 text-danger" aria-hidden="true" />
					<span>
						<span class="font-heading font-semibold text-fg-primary">
							{unavailableSources.map((s) => s.displayName).join(', ')}
						</span>
						couldn't be reached on the last sync{unavailableSources[0].lastError ? ` (${unavailableSources[0].lastError})` : ''}. Showing cached requests.
					</span>
				</div>
				<a
					href={sourceSettingsHref(unavailableSources[0])}
					class="shrink-0 font-heading text-xs font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
				>
					Check settings
				</a>
			</div>
		{/if}

		{#if disabledSources.length > 0}
			<div
				role="status"
				data-testid="requests-disabled-callout"
				class="flex flex-wrap items-center justify-between gap-3 rounded-xl border border-border bg-elevated/60 px-4 py-3 text-xs"
			>
				<div class="flex min-w-0 items-center gap-2.5 text-fg-secondary">
					<PauseCircle class="h-4 w-4 shrink-0 text-fg-muted" aria-hidden="true" />
					<span>
						Media requests are paused or disabled on <span class="font-heading font-semibold text-fg-primary">{disabledSources.map((s) => s.displayName).join(', ')}</span>. Showing cached requests.
					</span>
				</div>
				<a
					href={sourceSettingsHref(disabledSources[0])}
					class="shrink-0 font-heading text-xs font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
				>
					Manage in Admin
				</a>
			</div>
		{/if}

		{#if unconfiguredSources.length > 0 && sources.length > 0}
			<div
				data-testid="requests-unconfigured-callout"
				class="flex flex-wrap items-center justify-between gap-3 rounded-xl border border-border bg-elevated/50 px-4 py-2.5 text-xs text-fg-secondary"
			>
				<span class="flex min-w-0 items-center gap-2">
					<Link2 class="h-3.5 w-3.5 shrink-0 text-fg-muted" aria-hidden="true" />
					<span>
						Also available to connect: <span class="font-heading font-semibold text-fg-primary">{unconfiguredSources.map((s) => s.displayName).join(', ')}</span>
					</span>
				</span>
				<a
					href={unconfiguredSourceHref(unconfiguredSources[0].providerType)}
					class="shrink-0 font-heading text-xs font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
				>
					Configure in Admin
				</a>
			</div>
		{/if}

		{#if requestsQuery.error && !data}
			<div
				role="alert"
				class="flex flex-wrap items-center justify-between gap-3 rounded-xl border border-danger/50 bg-danger-soft px-4 py-3 text-xs text-danger"
			>
				<span>{requestsQuery.error}</span>
				<Button variant="outline" size="sm" onclick={() => void requestsQuery.refetch()}>
					<RotateCw class="h-3.5 w-3.5" aria-hidden="true" />
					Try again
				</Button>
			</div>
		{:else if requestsQuery.loading && !data}
			<div role="status" aria-busy="true" class="flex flex-col gap-3">
				<span class="sr-only">Loading media requests…</span>
				<Skeleton rounded="lg" class="h-9 w-80 max-w-full" />
				{#each [0, 1, 2, 3] as idx (idx)}
					<div class="flex items-center gap-3 rounded-xl border border-border bg-surface p-4">
						<Skeleton rounded="md" class="h-[72px] w-12 shrink-0" />
						<div class="flex flex-1 flex-col gap-2">
							<Skeleton class="h-4 w-52 max-w-full" />
							<Skeleton tone="muted" class="h-3.5 w-36" />
							<Skeleton tone="muted" class="h-3 w-44" />
						</div>
					</div>
				{/each}
			</div>
		{:else if data && sources.length === 0}
			<EmptyState
				icon={Inbox}
				title="No request sources connected"
				description="Connect a Silo server or configure Seerr in Admin to view and triage media requests in Miru."
				action={{ label: 'Open Admin', href: '/admin#servers', variant: 'primary' }}
			/>
		{:else if data}
			<!-- Queue View Tabs -->
			<div class="flex flex-wrap items-center justify-between gap-3">
				<SegmentedControl
					options={viewTabOptions}
					value={view}
					onchange={selectView}
					label="Request queue view"
					role="tablist"
					idPrefix="requests-view"
					mobileTouchTarget
				/>
			</div>

			<!-- Filter Toolbar -->
			<div class="flex flex-wrap items-center gap-2.5">
				<div class="relative min-w-[200px] flex-1 sm:max-w-xs">
					<Search
						aria-hidden="true"
						class="pointer-events-none absolute top-1/2 left-3 h-3.5 w-3.5 -translate-y-1/2 text-fg-muted"
					/>
					<input
						type="search"
						bind:value={searchInput}
						aria-label="Search requests by title or requester"
						placeholder="Search title or requester…"
						class="h-11 w-full rounded-lg border border-input-border bg-surface pr-9 pl-8 text-xs text-fg-primary placeholder:text-fg-muted focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring sm:h-9"
					/>
					{#if searchInput}
						<button
							type="button"
							aria-label="Clear search"
							onclick={() => {
								searchInput = '';
								debouncedSearch = '';
								currentPage = 1;
							}}
							class="absolute top-1/2 right-1.5 inline-flex h-7 w-7 -translate-y-1/2 cursor-pointer items-center justify-center rounded-md text-fg-muted hover:bg-elevated hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring"
						>
							<X class="h-3.5 w-3.5" aria-hidden="true" />
						</button>
					{/if}
				</div>

				<SegmentedControl
					options={MEDIA_TYPE_OPTIONS}
					value={mediaTypeFilter}
					onchange={(next) => {
						mediaTypeFilter = next;
						currentPage = 1;
					}}
					label="Media type"
					mobileTouchTarget
				/>

				{#if sources.length > 1}
					<Select
						options={sourceSelectOptions}
						value={sourceFilter}
						onchange={(next) => {
							sourceFilter = next;
							currentPage = 1;
						}}
						ariaLabel="Filter by request source"
						size="md"
						surface="surface"
						fullWidth={false}
						mobileTouchTarget
					/>
				{/if}

				<Select
					options={REQUEST_SORT_OPTIONS}
					value={sort}
					onchange={(next) => {
						sort = next;
						currentPage = 1;
					}}
					ariaLabel="Sort requests"
					size="md"
					surface="surface"
					fullWidth={false}
					mobileTouchTarget
					class="sm:ml-auto"
				/>
			</div>

			{#if items.length === 0}
				<EmptyState
					icon={Inbox}
					title={hasActiveFilters
						? 'No matching requests'
						: view === 'needs_approval'
							? 'All caught up'
							: view === 'failed'
								? 'No failed requests'
								: view === 'in_progress'
									? 'Nothing in progress'
									: 'No requests in this view'}
					description={hasActiveFilters
						? 'Try clearing your search or filters to see other requests.'
						: view === 'needs_approval'
							? 'No media requests are waiting for your approval right now.'
							: 'Requests synced from your connected sources will appear here.'}
					action={hasActiveFilters
						? { label: 'Clear filters', onclick: clearFilters }
						: view !== 'all' && counts && counts.total > 0
							? { label: 'View all requests', onclick: () => selectView('all') }
							: undefined}
				/>
			{:else}
				<div
					role="tabpanel"
					id={`requests-view-panel-${view}`}
					aria-labelledby={`requests-view-tab-${view}`}
					class={cn(
						'flex flex-col gap-2.5 transition-opacity duration-150 motion-reduce:transition-none',
						requestsQuery.refreshing && 'opacity-65'
					)}
				>
					{#each items as item (item.id)}
						<RequestRowCard
							{item}
							busy={Boolean(busyIds[item.id])}
							selected={selectedRequestId === item.id}
							onSelect={openDetail}
							onDecision={handleDecision}
						/>
					{/each}
				</div>

				{#if totalPages > 1}
					<div class="flex flex-wrap items-center justify-between gap-3 pt-1 text-xs text-fg-muted">
						<span>
							Page <span class="font-mono font-semibold text-fg-primary tabular-nums">{currentPage}</span> of <span class="font-mono font-semibold text-fg-primary tabular-nums">{totalPages}</span>
							<span aria-hidden="true"> · </span>
							<span class="font-mono tabular-nums">{totalCount.toLocaleString()}</span> {totalCount === 1 ? 'request' : 'requests'}
						</span>
						<div class="flex items-center gap-1.5">
							<Button
								variant="outline"
								size="sm"
								disabled={currentPage <= 1 || requestsQuery.fetching}
								onclick={() => (currentPage = Math.max(1, currentPage - 1))}
							>
								<ChevronLeft class="h-3.5 w-3.5" aria-hidden="true" />
								Previous
							</Button>
							<Button
								variant="outline"
								size="sm"
								disabled={currentPage >= totalPages || requestsQuery.fetching}
								onclick={() => (currentPage = Math.min(totalPages, currentPage + 1))}
							>
								Next
								<ChevronRight class="h-3.5 w-3.5" aria-hidden="true" />
							</Button>
						</div>
					</div>
				{/if}
			{/if}
		{/if}
	</div>

	<RequestDetailSheet
		requestId={selectedRequestId}
		fallbackItem={selectedFallbackItem}
		busy={selectedRequestId ? Boolean(busyIds[selectedRequestId]) : false}
		onClose={closeDetail}
		onDecision={handleDecision}
	/>
{/if}
