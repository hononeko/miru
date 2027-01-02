<script lang="ts">
	import { onDestroy, tick, untrack } from 'svelte';
	import { flip } from 'svelte/animate';
	import { pushState, replaceState } from '$app/navigation';
	import { page } from '$app/state';
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import ChevronLeft from '@lucide/svelte/icons/chevron-left';
	import ChevronRight from '@lucide/svelte/icons/chevron-right';
	import ExternalLink from '@lucide/svelte/icons/external-link';
	import Flag from '@lucide/svelte/icons/flag';
	import Info from '@lucide/svelte/icons/info';
	import Link2 from '@lucide/svelte/icons/link-2';
	import PauseCircle from '@lucide/svelte/icons/pause-circle';
	import RefreshCw from '@lucide/svelte/icons/refresh-cw';
	import RotateCw from '@lucide/svelte/icons/rotate-cw';
	import Search from '@lucide/svelte/icons/search';
	import ShieldAlert from '@lucide/svelte/icons/shield-alert';
	import SlidersHorizontal from '@lucide/svelte/icons/sliders-horizontal';
	import X from '@lucide/svelte/icons/x';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type {
		ReportedIssueDetailResponse,
		ReportedIssueItemDto,
		ReportedIssueListResponse,
		ReportedIssueSummaryResponse
	} from '$api/types';
	import IssueDetailSheet from '$components/miru/issues/IssueDetailSheet.svelte';
	import IssueRowCard from '$components/miru/issues/IssueRowCard.svelte';
	import {
		applyReportedIssueMutationToList,
		buildIssueSourceFilterKey,
		isIssueCategoryFilter,
		isIssueSort,
		isIssueStatusFilter,
		ISSUE_CATEGORY_OPTIONS,
		ISSUE_SORT_OPTIONS,
		ISSUE_STATUS_TABS,
		latestIssueSyncTimestampMs,
		parseIssueSourceFilterKey,
		safeIssueExternalUrl,
		sourceSettingsHref,
		type IssueCategoryFilter,
		type IssueDecisionResult,
		type IssueSort,
		type IssueStatusFilter
	} from '$components/miru/issues/issueHelpers';
	import Button from '$components/ui/Button.svelte';
	import EmptyState from '$components/ui/EmptyState.svelte';
	import PageHeader from '$components/ui/PageHeader.svelte';
	import Popover from '$components/ui/Popover.svelte';
	import SegmentedControl, { type SegmentOption } from '$components/ui/SegmentedControl.svelte';
	import Select, { type SelectOption } from '$components/ui/Select.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import Timestamp from '$components/ui/Timestamp.svelte';
	import { searchShortcut } from '$lib/actions/searchShortcut';
	import { smoothResize } from '$lib/actions/smoothResize';
	import { miruFlip, prefersReducedMotion, requestCardOut, streamCardIn } from '$lib/motion';
	import {
		createMiruQuery,
		invalidateMiruQueries,
		queryKeys,
		setMiruQueryData
	} from '$lib/query/createMiruQuery.svelte';
	import { cn } from '$lib/utils';
	import { authStore } from '$stores/auth.svelte';
	import { capabilitiesStore } from '$stores/capabilities.svelte';
	import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
	import { serversStore } from '$stores/servers.svelte';
	import { toastsStore } from '$stores/toasts.svelte';

	type IssuesQueryPayload = {
		response: ReportedIssueListResponse;
		listKey: string;
	};

	const PAGE_SIZE = 25;

	type ParsedUrlParams = {
		status: IssueStatusFilter;
		source: string;
		serverId: string;
		category: IssueCategoryFilter;
		q: string;
		sort: IssueSort;
		issueId: string | null;
	};

	function parseUrlParams(search: string): ParsedUrlParams {
		const params = new URLSearchParams(search);
		const rawStatus = params.get('status');
		const rawSource = params.get('source')?.trim().toLowerCase() || '';
		const rawServerId = params.get('serverId')?.trim() || '';
		const rawCategory = params.get('category');
		const rawQ = params.get('q')?.trim() || '';
		const rawSort = params.get('sort');
		const rawIssue = params.get('issue')?.trim() || null;
		return {
			status: isIssueStatusFilter(rawStatus) ? rawStatus : 'open',
			source: rawSource,
			serverId: rawServerId,
			category: isIssueCategoryFilter(rawCategory) ? rawCategory : 'all',
			q: rawQ,
			sort: isIssueSort(rawSort) ? rawSort : 'reported_desc',
			issueId: rawIssue
		};
	}

	function readUrlParams(): ParsedUrlParams {
		if (typeof window === 'undefined') return parseUrlParams('');
		return parseUrlParams(window.location.search);
	}

	function readPageUrlSearch(): string {
		try {
			return page.url.search;
		} catch {
			return '';
		}
	}

	const initialParams = readUrlParams();

	let status = $state<IssueStatusFilter>(initialParams.status);
	let sourceParam = $state(initialParams.source);
	let serverIdParam = $state(initialParams.serverId);
	let category = $state<IssueCategoryFilter>(initialParams.category);
	let sort = $state<IssueSort>(initialParams.sort);
	let searchInput = $state(initialParams.q);
	let debouncedSearch = $state(initialParams.q);
	let currentPage = $state(1);
	let selectedIssueId = $state<string | null>(initialParams.issueId);
	let selectedFallbackItem = $state.raw<ReportedIssueItemDto | null>(null);
	let openedItemIndex = $state<number | null>(null);
	let lastClosedIssueId = $state<string | null>(null);
	let lastPageSearch: string = readPageUrlSearch();
	let queueTopEl = $state<HTMLDivElement | null>(null);
	let syncing = $state(false);
	let mobileFiltersOpen = $state(false);
	let busyActions = $state<Record<string, 'resolve' | 'dismiss' | 'reopen'>>({});
	let destroyed = false;

	const releaseInlineScope = toastsStore.registerInlineScope('issues:queue');
	onDestroy(() => {
		destroyed = true;
		releaseInlineScope();
	});

	$effect(() => {
		const raw = searchInput.trim();
		if (raw === debouncedSearch) return;
		const timer = setTimeout(() => {
			debouncedSearch = raw;
			currentPage = 1;
			syncUrl({ q: raw });
		}, 220);
		return () => clearTimeout(timer);
	});

	function applyUrlParams(next: ParsedUrlParams) {
		const filtersChanged =
			next.status !== status ||
			next.source !== sourceParam ||
			next.serverId !== serverIdParam ||
			next.category !== category ||
			next.sort !== sort ||
			next.q !== debouncedSearch;
		status = next.status;
		sourceParam = next.source;
		serverIdParam = next.serverId;
		category = next.category;
		sort = next.sort;
		searchInput = next.q;
		debouncedSearch = next.q;
		if (next.issueId !== selectedIssueId) {
			selectedIssueId = next.issueId;
			if (!next.issueId) {
				selectedFallbackItem = null;
			} else if (selectedFallbackItem?.id !== next.issueId) {
				selectedFallbackItem = items.find((candidate) => candidate.id === next.issueId) ?? null;
			}
		} else if (!next.issueId) {
			selectedFallbackItem = null;
		}
		if (filtersChanged) {
			currentPage = 1;
		}
	}

	$effect(() => {
		if (typeof window === 'undefined') return;
		const onPopState = () => {
			lastPageSearch = window.location.search;
			applyUrlParams(readUrlParams());
		};
		window.addEventListener('popstate', onPopState);
		return () => window.removeEventListener('popstate', onPopState);
	});

	$effect(() => {
		const urlSearch = readPageUrlSearch();
		if (urlSearch === lastPageSearch) return;
		lastPageSearch = urlSearch;
		untrack(() => {
			applyUrlParams(parseUrlParams(urlSearch));
		});
	});

	function syncUrl(
		overrides: Partial<{
			status: IssueStatusFilter;
			source: string;
			serverId: string;
			category: IssueCategoryFilter;
			q: string;
			sort: IssueSort;
			issueId: string | null;
		}> = {},
		mode: 'replace' | 'push' = 'replace'
	) {
		if (typeof window === 'undefined') return;
		try {
			const nextStatus = overrides.status ?? status;
			const nextSource = overrides.source !== undefined ? overrides.source : sourceParam;
			const nextServerId = overrides.serverId !== undefined ? overrides.serverId : serverIdParam;
			const nextCategory = overrides.category ?? category;
			const nextQ = overrides.q ?? debouncedSearch;
			const nextSort = overrides.sort ?? sort;
			const nextIssueId = overrides.issueId !== undefined ? overrides.issueId : selectedIssueId;

			const url = new URL(window.location.href);
			if (nextStatus === 'open') url.searchParams.delete('status');
			else url.searchParams.set('status', nextStatus);

			if (!nextSource) url.searchParams.delete('source');
			else url.searchParams.set('source', nextSource);

			if (!nextServerId) url.searchParams.delete('serverId');
			else url.searchParams.set('serverId', nextServerId);

			if (nextCategory === 'all') url.searchParams.delete('category');
			else url.searchParams.set('category', nextCategory);

			if (!nextQ) url.searchParams.delete('q');
			else url.searchParams.set('q', nextQ);

			if (nextSort === 'reported_desc') url.searchParams.delete('sort');
			else url.searchParams.set('sort', nextSort);

			if (nextIssueId) url.searchParams.set('issue', nextIssueId);
			else url.searchParams.delete('issue');

			const target = `${url.pathname}${url.search}${url.hash}`;
			lastPageSearch = url.search;
			let state: App.PageState = {};
			try {
				state = page.state ?? {};
			} catch {
				// Ignore inactive router in unit tests
			}
			const navFn = mode === 'push' ? pushState : replaceState;
			void Promise.resolve(navFn(target, state)).catch(() => {});
		} catch {
			// Best-effort URL sync
		}
	}

	const filterSignature = $derived(
		`${status}|${sourceParam}|${serverIdParam}|${category}|${debouncedSearch}|${sort}|${currentPage}`
	);

	function syncIssuesSummaryCache(response: ReportedIssueListResponse) {
		if (!response.counts) return;
		const enabledSourceCount = response.sources.filter(
			(src) => src.reportingEnabled && src.accessMode !== 'DISABLED'
		).length;
		setMiruQueryData<ReportedIssueSummaryResponse>(queryKeys.adminIssuesSummary(), (prev) => ({
			hasSources: enabledSourceCount > 0,
			configuredSourceCount: prev?.configuredSourceCount ?? response.sources.length,
			enabledSourceCount,
			openCount: response.counts.openCount,
			resolvedCount: response.counts.resolvedCount,
			dismissedCount: response.counts.dismissedCount,
			totalCount: response.counts.totalCount
		}));
	}

	const issuesQuery = createMiruQuery<IssuesQueryPayload>(() => {
		const isAdmin = authStore.isAdmin;
		const featureEnabled = capabilitiesStore.loaded && capabilitiesStore.reportedIssuesEnabled;
		const currentStatus = status;
		const currentSource = sourceParam || undefined;
		const currentServerId = serverIdParam || undefined;
		const currentCategory = category === 'all' ? undefined : category;
		const q = debouncedSearch || undefined;
		const currentSort = sort;
		const pageNum = currentPage;
		const unfiltered = !currentSource && !currentServerId && !currentCategory && !q;
		const sig = filterSignature;
		return {
			key: isAdmin && featureEnabled ? queryKeys.adminIssuesList(sig) : null,
			enabled: isAdmin && !authStore.loading && featureEnabled,
			cache: false,
			keepPreviousData: true,
			fallbackError: "Couldn't load reported issues. Check your connection and try again.",
			fetcher: async (signal) => {
				const response = await api
					.GET('/api/v1/admin/issues', {
						params: {
							query: {
								status: currentStatus,
								sort: currentSort,
								page: pageNum,
								pageSize: PAGE_SIZE,
								...(currentSource ? { source: currentSource } : {}),
								...(currentServerId ? { serverId: currentServerId } : {}),
								...(currentCategory ? { category: currentCategory } : {}),
								...(q ? { q } : {})
							}
						},
						signal
					})
					.then(unwrap);
				return { response, listKey: sig };
			},
			onSuccess: ({ response }) => {
				if (unfiltered) {
					syncIssuesSummaryCache(response);
				}
			}
		};
	});

	const data = $derived(issuesQuery.data?.response ?? null);
	const items = $derived(data?.items ?? []);
	const counts = $derived(data?.counts ?? null);
	const sources = $derived(data?.sources ?? []);
	const unconfiguredSources = $derived(data?.unconfiguredSources ?? []);
	const totalCount = $derived(data?.totalCount ?? 0);
	const totalPages = $derived(Math.max(1, Math.ceil(totalCount / PAGE_SIZE)));
	const pageRangeStart = $derived(totalCount === 0 ? 0 : (currentPage - 1) * PAGE_SIZE + 1);
	const pageRangeEnd = $derived(Math.min(totalCount, currentPage * PAGE_SIZE));
	const lastSyncedAtMs = $derived(latestIssueSyncTimestampMs(sources));

	const statusTabOptions = $derived.by((): ReadonlyArray<SegmentOption<IssueStatusFilter>> =>
		ISSUE_STATUS_TABS.map((tab) => ({
			value: tab.value,
			label: tab.label,
			count: counts ? counts[tab.countKey] : undefined
		}))
	);

	const sourceSelectOptions = $derived.by((): ReadonlyArray<SelectOption<string>> => [
		{ value: 'all', label: 'All sources' },
		...sources.map((src) => ({
			value: buildIssueSourceFilterKey(src.sourceType, src.serverId),
			label: src.displayName
		}))
	]);

	const selectedSourceFilterKey = $derived.by(() => {
		if (!sourceParam && !serverIdParam) return 'all';
		if (sourceParam && serverIdParam) return buildIssueSourceFilterKey(sourceParam, serverIdParam);
		if (sourceParam) return sourceParam;
		const matched = sources.find((src) => src.serverId === serverIdParam);
		return matched ? buildIssueSourceFilterKey(matched.sourceType, matched.serverId) : 'all';
	});

	const countsOnlySources = $derived(sources.filter((src) => src.accessMode === 'COUNTS_ONLY'));
	const unavailableSources = $derived(sources.filter((src) => src.accessMode === 'UNAVAILABLE'));
	const disabledSources = $derived(
		sources.filter((src) => !src.reportingEnabled || src.accessMode === 'DISABLED')
	);
	const hasActiveFilters = $derived(
		sourceParam.length > 0 ||
			serverIdParam.length > 0 ||
			category !== 'all' ||
			debouncedSearch.length > 0
	);
	const activeMobileFilterCount = $derived(
		(sourceParam.length > 0 || serverIdParam.length > 0 ? 1 : 0) +
			(category !== 'all' ? 1 : 0) +
			(sort !== 'reported_desc' ? 1 : 0)
	);

	$effect(() => {
		if (data != null && currentPage > totalPages) {
			currentPage = totalPages;
		}
	});

	const headerSubtitle = $derived.by(() => {
		if (!counts) return 'Track playback and media issues across connected sources';
		if (sources.length === 0) {
			return capabilitiesStore.seerrIntegrationEnabled
				? 'Connect Silo or Seerr to view reported issues in one queue'
				: 'Connect a supported server to view reported issues in one queue';
		}
		const open = counts.openCount;
		if (open > 0) {
			return `${open.toLocaleString()} open ${open === 1 ? 'issue' : 'issues'} · ${counts.totalCount.toLocaleString()} total`;
		}
		return `${counts.totalCount.toLocaleString()} ${counts.totalCount === 1 ? 'issue' : 'issues'} across ${sources.length} ${sources.length === 1 ? 'source' : 'sources'}`;
	});

	function selectStatus(next: IssueStatusFilter) {
		if (next === status) return;
		status = next;
		currentPage = 1;
		syncUrl({ status: next });
	}

	function selectSourceFilter(filterKey: string) {
		const parsed = parseIssueSourceFilterKey(filterKey);
		sourceParam = parsed.source ?? '';
		serverIdParam = parsed.serverId ?? '';
		currentPage = 1;
		syncUrl({ source: sourceParam, serverId: serverIdParam });
	}

	function goToPage(nextPage: number) {
		const clamped = Math.max(1, Math.min(totalPages, nextPage));
		if (clamped === currentPage) return;
		currentPage = clamped;
		queueTopEl?.scrollIntoView?.({
			behavior: prefersReducedMotion() ? 'auto' : 'smooth',
			block: 'start'
		});
	}

	function openDetail(item: ReportedIssueItemDto) {
		const idx = items.findIndex((candidate) => candidate.id === item.id);
		openedItemIndex = idx >= 0 ? idx : null;
		selectedFallbackItem = item;
		selectedIssueId = item.id;
		syncUrl({ issueId: item.id }, 'push');
	}

	function closeDetail() {
		lastClosedIssueId = selectedIssueId;
		selectedIssueId = null;
		selectedFallbackItem = null;
		syncUrl({ issueId: null }, 'replace');
	}

	function handleSheetCloseAutoFocus(event: Event) {
		if (typeof document === 'undefined') return;
		if (mediaDetailsModal.isOpen) {
			event.preventDefault();
			return;
		}
		const closedId = lastClosedIssueId;
		if (closedId) {
			const existingCardBtn = document.querySelector<HTMLElement>(
				`[data-issue-id="${CSS.escape(closedId)}"] button`
			);
			if (existingCardBtn) return;
		}
		event.preventDefault();
		const cards = document.querySelectorAll<HTMLElement>('[data-testid="issue-row-card"]');
		if (cards.length > 0) {
			const targetIdx = Math.min(openedItemIndex ?? 0, cards.length - 1);
			cards[targetIdx]?.querySelector<HTMLElement>('button')?.focus({ preventScroll: true });
			return;
		}
		const activeTab = document.getElementById(`issues-status-tab-${status}`);
		activeTab?.focus({ preventScroll: true });
	}

	function clearFilters() {
		sourceParam = '';
		serverIdParam = '';
		category = 'all';
		searchInput = '';
		debouncedSearch = '';
		currentPage = 1;
		syncUrl({
			source: '',
			serverId: '',
			category: 'all',
			q: ''
		});
	}

	async function triggerSync() {
		if (syncing) return;
		syncing = true;
		try {
			const res = unwrap(await api.POST('/api/v1/admin/issues/sync'));
			await invalidateMiruQueries('admin:issues');
			toastsStore.push({
				tone: res.sourcesFailed > 0 ? 'warning' : 'success',
				title: res.sourcesFailed > 0 ? 'Issue sync completed with issues' : 'Reported issues synced',
				detail: res.summary,
				dedupeKey: 'issues:sync'
			});
		} catch (err) {
			toastsStore.push({
				tone: 'error',
				title: "Couldn't sync reported issues",
				detail: err instanceof MiruApiError ? err.detail : 'Check your connection and try again.',
				dedupeKey: 'issues:sync'
			});
		} finally {
			syncing = false;
		}
	}

	function clearBusyAction(issueId: string) {
		if (destroyed || !busyActions[issueId]) return;
		const { [issueId]: _removed, ...rest } = busyActions;
		busyActions = rest;
	}

	function applyIssueMutationToCurrentList(
		updatedItem: ReportedIssueItemDto,
		previousStatus: string | null | undefined
	) {
		if (destroyed) return;
		const currentSig = filterSignature;
		issuesQuery.setData((prev) => {
			if (!prev || prev.listKey !== currentSig) return prev;
			const nextResponse = applyReportedIssueMutationToList(
				prev.response,
				updatedItem,
				previousStatus,
				{
					status,
					source: sourceParam,
					serverId: serverIdParam,
					category,
					q: debouncedSearch,
					sort,
					page: currentPage,
					pageSize: PAGE_SIZE
				}
			);
			if (nextResponse !== prev.response && !hasActiveFilters) {
				syncIssuesSummaryCache(nextResponse);
			}
			return nextResponse === prev.response ? prev : { ...prev, response: nextResponse };
		});
	}

	async function handleRowDecision(
		item: ReportedIssueItemDto,
		kind: 'resolve' | 'dismiss' | 'reopen',
		note?: string,
		options?: { fromToast?: boolean }
	): Promise<IssueDecisionResult> {
		if (busyActions[item.id]) {
			return { ok: false, error: 'Action already in progress.' };
		}
		if (!destroyed) {
			busyActions = { ...busyActions, [item.id]: kind };
		}
		const showPendingToast =
			kind === 'reopen' &&
			(options?.fromToast || !items.some((candidate) => candidate.id === item.id));
		if (showPendingToast) {
			toastsStore.push({
				tone: 'info',
				variant: 'compact',
				title: `Reopening ${item.title}…`,
				durationMs: null,
				dedupeKey: `admin:issues:decision:${item.id}`
			});
		}
		try {
			let updated: ReportedIssueDetailResponse;
			if (kind === 'resolve') {
				updated = await api
					.POST('/api/v1/admin/issues/{id}/resolve', {
						params: { path: { id: item.id } },
						body: { note: note ?? null }
					})
					.then(unwrap);
			} else if (kind === 'dismiss') {
				updated = await api
					.POST('/api/v1/admin/issues/{id}/dismiss', {
						params: { path: { id: item.id } },
						body: { note: note ?? null }
					})
					.then(unwrap);
			} else {
				updated = await api
					.POST('/api/v1/admin/issues/{id}/reopen', {
						params: { path: { id: item.id } }
					})
					.then(unwrap);
			}
			clearBusyAction(item.id);
			if (!destroyed && selectedIssueId === item.id) {
				selectedFallbackItem = updated.item;
			}
			const title =
				kind === 'resolve'
					? `Resolved ${item.title}`
					: kind === 'dismiss'
						? `Dismissed ${item.title}`
						: `Reopened ${item.title}`;
			toastsStore.push({
				tone: 'success',
				variant: 'compact',
				title,
				action:
					kind === 'resolve' && updated.item.allowedDecisions.includes('reopen')
						? {
								label: 'Reopen',
								icon: 'undo',
								onclick: () =>
									void handleRowDecision(updated.item, 'reopen', undefined, { fromToast: true })
							}
						: null,
				dedupeKey: `admin:issues:decision:${item.id}`
			});
			const shouldInvalidateSummary = hasActiveFilters || destroyed;
			void tick().then(() => {
				applyIssueMutationToCurrentList(updated.item, item.status);
				void invalidateMiruQueries(
					'admin:issues:list:',
					...(shouldInvalidateSummary ? [queryKeys.adminIssuesSummary()] : [])
				);
			});
			return { ok: true, detail: updated };
		} catch (err) {
			clearBusyAction(item.id);
			const msg =
				err instanceof MiruApiError
					? err.detail
					: `Couldn't ${kind} this issue. Please try again.`;
			if (kind !== 'dismiss') {
				// Dismiss errors render inline inside the popover; direct 1-click actions surface via toast.
				toastsStore.push({
					tone: 'error',
					title: `Couldn't ${kind} issue`,
					detail: msg,
					dedupeKey: `admin:issues:decision:${item.id}`
				});
			}
			return { ok: false, error: msg };
		}
	}

	function handleSheetIssueUpdated(detail: ReportedIssueDetailResponse) {
		const previousStatus =
			items.find((candidate) => candidate.id === detail.item.id)?.status ??
			(selectedFallbackItem?.id === detail.item.id ? selectedFallbackItem.status : null);
		if (selectedIssueId === detail.item.id) {
			selectedFallbackItem = detail.item;
		}
		applyIssueMutationToCurrentList(detail.item, previousStatus);
		void invalidateMiruQueries(
			'admin:issues:list:',
			...(hasActiveFilters || destroyed ? [queryKeys.adminIssuesSummary()] : [])
		);
	}
</script>

<svelte:head>
	<title>Issues · Miru</title>
</svelte:head>

{#if !authStore.loading && !authStore.isAdmin}
	<EmptyState
		icon={ShieldAlert}
		title="Admin access required"
		description="Only Miru administrators can view reported media and playback issues."
		action={{ label: 'Go to Profile', href: '/profile' }}
	/>
{:else if !authStore.loading && capabilitiesStore.loaded && !capabilitiesStore.reportedIssuesEnabled}
	<EmptyState
		icon={Flag}
		title="Reported issues are disabled"
		description="This Miru deployment has reported issues turned off via ENABLE_REPORTED_ISSUES=false."
		action={{ label: 'Open Admin', href: '/admin#servers' }}
	/>
{:else}
	<div class="flex flex-col gap-5" data-testid="issues-page">
		<PageHeader title="Issues" subtitle={headerSubtitle}>
			{#snippet meta()}
				{#if lastSyncedAtMs !== null}
					<p class="text-xs text-fg-muted" data-testid="issues-last-synced">
						Last synced <Timestamp at={lastSyncedAtMs} />
					</p>
				{/if}
			{/snippet}
			{#snippet actions()}
				<Button
					variant="outline"
					size="sm"
					disabled={syncing || sources.length === 0}
					onclick={() => void triggerSync()}
					class="min-h-11 bg-surface sm:min-h-8"
				>
					<RefreshCw
						aria-hidden="true"
						class={cn('h-3.5 w-3.5', syncing && 'animate-spin motion-reduce:animate-none')}
					/>
					{syncing ? 'Syncing…' : 'Sync now'}
				</Button>
			{/snippet}
		</PageHeader>

		{#if countsOnlySources.length > 0}
			<div
				role="status"
				data-testid="issues-counts-only-callout"
				class="flex flex-col gap-2.5 rounded-xl border border-border bg-elevated/60 px-4 py-3 text-xs"
			>
				{#each countsOnlySources as src (`${src.sourceType}:${src.sourceInstanceId}`)}
					{@const safeSrcUrl = safeIssueExternalUrl(src.externalUrl)}
					<div class="flex flex-col gap-2 sm:flex-row sm:items-center sm:justify-between sm:gap-4">
						<div class="flex min-w-0 flex-1 items-start gap-2.5 leading-relaxed text-fg-secondary">
							<Info class="mt-0.5 h-4 w-4 shrink-0 text-fg-muted" aria-hidden="true" />
							<span class="text-pretty">
								<span class="font-heading font-semibold text-fg-primary">{src.displayName}</span>
								{#if src.sourceType.toLowerCase() === 'silo'}
									is using a scoped <span class="font-mono">admin:monitor:read</span> key, so only aggregate issue counts are available here. Switch to an unscoped admin key in Admin to inspect the full issue queue and playback diagnostics.
								{:else}
									only exposes aggregate issue counts with the current credentials. Update its key in Admin to inspect individual issues.
								{/if}
							</span>
						</div>
						<div class="flex shrink-0 flex-wrap items-center gap-3 pl-[26px] sm:pl-0">
							{#if safeSrcUrl}
								<a
									href={safeSrcUrl}
									target="_blank"
									rel="noopener noreferrer"
									class="inline-flex min-h-11 shrink-0 items-center gap-1 font-heading text-xs font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:min-h-0"
								>
									<span>Open in {src.displayName}</span>
									<ExternalLink class="h-3 w-3 shrink-0" aria-hidden="true" />
									<span class="sr-only"> (opens in a new tab)</span>
								</a>
							{/if}
							<a
								href={sourceSettingsHref(src)}
								class="inline-flex min-h-11 shrink-0 items-center font-heading text-xs font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:min-h-0"
							>
								Update key in Admin
							</a>
						</div>
					</div>
				{/each}
			</div>
		{/if}

		{#if unavailableSources.length > 0}
			<div
				role="alert"
				data-testid="issues-unavailable-callout"
				class="flex flex-col gap-2 rounded-xl border border-danger/40 bg-danger-soft/60 px-4 py-3 text-xs"
			>
				{#each unavailableSources as src (`${src.sourceType}:${src.sourceInstanceId}`)}
					<div class="flex flex-wrap items-center justify-between gap-2">
						<div class="flex min-w-0 items-center gap-2.5 text-fg-secondary">
							<AlertTriangle class="h-4 w-4 shrink-0 text-danger" aria-hidden="true" />
							<span class="text-pretty">
								<span class="font-heading font-semibold text-fg-primary">{src.displayName}</span>
								couldn't be reached on the last sync{src.lastError ? ` (${src.lastError})` : ''}. Showing cached issues.
							</span>
						</div>
						<div class="flex shrink-0 items-center gap-2">
							<Button
								variant="outline"
								size="sm"
								class="min-h-11 bg-surface sm:min-h-7"
								disabled={syncing}
								onclick={() => void triggerSync()}
							>
								<RefreshCw
									aria-hidden="true"
									class={cn('h-3 w-3', syncing && 'animate-spin motion-reduce:animate-none')}
								/>
								Retry sync
							</Button>
							<a
								href={sourceSettingsHref(src)}
								class="inline-flex min-h-11 shrink-0 items-center font-heading text-xs font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:min-h-0"
							>
								Check settings
							</a>
						</div>
					</div>
				{/each}
			</div>
		{/if}

		{#if disabledSources.length > 0}
			<div
				role="status"
				data-testid="issues-disabled-callout"
				class="flex flex-col gap-2 rounded-xl border border-border bg-elevated/60 px-4 py-3 text-xs"
			>
				{#each disabledSources as src (`${src.sourceType}:${src.sourceInstanceId}`)}
					<div class="flex flex-col gap-1.5 sm:flex-row sm:items-center sm:justify-between sm:gap-4">
						<div class="flex min-w-0 flex-1 items-start gap-2.5 leading-relaxed text-fg-secondary">
							<PauseCircle class="mt-0.5 h-4 w-4 shrink-0 text-fg-muted" aria-hidden="true" />
							<span class="text-pretty">
								Issue reporting is paused or disabled on <span class="font-heading font-semibold text-fg-primary">{src.displayName}</span>.
							</span>
						</div>
						<a
							href={sourceSettingsHref(src)}
							class="inline-flex min-h-11 shrink-0 items-center self-start pl-[26px] font-heading text-xs font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:min-h-0 sm:self-auto sm:pl-0"
						>
							Manage in Admin
						</a>
					</div>
				{/each}
			</div>
		{/if}

		{#if unconfiguredSources.length > 0}
			<div
				role="status"
				data-testid="issues-unconfigured-callout"
				class="flex flex-wrap items-center justify-between gap-3 rounded-xl border border-border bg-elevated/50 px-4 py-2.5 text-xs text-fg-secondary"
			>
				<span class="flex min-w-0 items-center gap-2">
					<Link2 class="h-3.5 w-3.5 shrink-0 text-fg-muted" aria-hidden="true" />
					<span>
						Also available to connect: <span class="font-heading font-semibold text-fg-primary">{unconfiguredSources.map((s) => s.displayName).join(', ')}</span>
					</span>
				</span>
				<a
					href="/admin?section=integrations"
					class="inline-flex min-h-11 shrink-0 items-center font-heading text-xs font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:min-h-0"
				>
					Configure in Admin
				</a>
			</div>
		{/if}

		{#if issuesQuery.error && !data}
			<div
				role="alert"
				class="flex flex-wrap items-center justify-between gap-3 rounded-xl border border-danger/50 bg-danger-soft px-4 py-3 text-xs text-danger"
			>
				<span>{issuesQuery.error}</span>
				<Button
					variant="outline"
					size="sm"
					class="min-h-11 sm:min-h-8"
					onclick={() => void issuesQuery.refetch()}
				>
					<RotateCw class="h-3.5 w-3.5" aria-hidden="true" />
					Try again
				</Button>
			</div>
		{:else if (!capabilitiesStore.loaded || issuesQuery.loading) && !data}
			<div role="status" aria-busy="true" class="flex flex-col gap-3">
				<span class="sr-only">Loading reported issues…</span>
				<Skeleton rounded="lg" class="h-11 w-80 max-w-full sm:h-9" />
				<div class="flex items-center gap-2">
					<Skeleton rounded="lg" class="h-11 flex-1 sm:h-9 sm:max-w-xs" />
					<Skeleton rounded="lg" class="h-11 w-24 sm:h-9 sm:w-44" />
				</div>
				{#each [0, 1, 2, 3] as idx (idx)}
					<div class="flex items-center gap-3 rounded-2xl border border-border bg-surface p-3">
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
			{@const hasIntegrationsPage =
				capabilitiesStore.seerrIntegrationEnabled || serversStore.hasReportedIssueServer}
			<EmptyState
				icon={Flag}
				title="No active issue sources"
				description={capabilitiesStore.seerrIntegrationEnabled
					? 'Enable issues on a connected integration or connect Silo or Seerr in Admin to monitor reported media and playback issues in Miru.'
					: 'Enable issues on a connected server in Admin to monitor reported media and playback issues in Miru.'}
				action={{
					label: hasIntegrationsPage ? 'Open Integrations' : 'Open Servers',
					href: hasIntegrationsPage ? '/admin#integrations' : '/admin#servers',
					variant: 'primary'
				}}
			/>
		{:else if data}
			<!-- Status Tabs -->
			<div bind:this={queueTopEl} class="flex flex-wrap items-center justify-between gap-3 scroll-mt-16 md:scroll-mt-4">
				<SegmentedControl
					options={statusTabOptions}
					value={status}
					onchange={selectStatus}
					label="Issue status"
					role="tablist"
					idPrefix="issues-status"
					mobileTouchTarget
				/>
			</div>

			<!-- Filter Toolbar -->
			<div class="flex flex-wrap items-center gap-2">
				<div class="flex w-full items-center gap-2 sm:w-auto sm:flex-1 sm:max-w-xs">
					<div class="relative min-w-0 flex-1">
						<Search
							aria-hidden="true"
							class="pointer-events-none absolute top-1/2 left-3 h-3.5 w-3.5 -translate-y-1/2 text-fg-muted"
						/>
						<input
							type="search"
							use:searchShortcut
							bind:value={searchInput}
							onkeydown={(e) => {
								if (e.key === 'Escape' && (searchInput || debouncedSearch)) {
									e.preventDefault();
									searchInput = '';
									debouncedSearch = '';
									currentPage = 1;
									syncUrl({ q: '' });
								}
							}}
							aria-label="Search issues by title, reporter, or summary"
							placeholder="Search title, reporter, or summary…"
							class="h-11 w-full rounded-lg border border-input-border bg-surface pr-10 pl-8 text-base text-fg-primary placeholder:text-fg-muted focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring sm:h-9 sm:pr-9 sm:text-xs"
						/>
						{#if searchInput}
							<button
								type="button"
								aria-label="Clear search"
								onclick={() => {
									searchInput = '';
									debouncedSearch = '';
									currentPage = 1;
									syncUrl({ q: '' });
								}}
								class="absolute top-1/2 right-0 inline-flex h-11 w-11 -translate-y-1/2 cursor-pointer items-center justify-center rounded-md text-fg-muted hover:bg-elevated hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring sm:right-1 sm:h-7 sm:w-7"
							>
								<X class="h-3.5 w-3.5" aria-hidden="true" />
							</button>
						{/if}
					</div>

					<!-- Mobile Filters Popover -->
					<div class="sm:hidden">
						<Popover
							bind:open={mobileFiltersOpen}
							side="bottom"
							align="end"
							ariaLabel="Filter and sort issues"
							class="w-72 rounded-2xl p-3"
						>
							{#snippet trigger({ props })}
								<button
									{...props}
									type="button"
									data-testid="issues-mobile-filters-trigger"
									class={cn(
										'inline-flex h-11 shrink-0 cursor-pointer items-center gap-1.5 rounded-lg border px-3 font-heading text-xs font-semibold transition-colors focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring',
										activeMobileFilterCount > 0
											? 'border-accent/60 bg-accent-soft/75 text-accent-hi'
											: 'border-input-border bg-surface text-fg-primary hover:border-border-strong'
									)}
								>
									<SlidersHorizontal aria-hidden="true" class="h-3.5 w-3.5" />
									<span>Filters</span>
									{#if activeMobileFilterCount > 0}
										<span class="rounded-full bg-accent px-1.5 py-0.5 font-mono text-xs leading-none font-bold text-accent-fg tabular-nums">
											{activeMobileFilterCount}
										</span>
									{/if}
								</button>
							{/snippet}

							<div class="flex flex-col gap-3">
								{#if sources.length > 1}
									<div class="flex flex-col gap-1.5">
										<span class="font-heading text-xs font-semibold text-fg-secondary">Source</span>
										<div class="flex flex-wrap gap-1.5">
											{#each sourceSelectOptions as opt (opt.value)}
												{@const active = selectedSourceFilterKey === opt.value}
												<button
													type="button"
													aria-pressed={active}
													onclick={() => selectSourceFilter(opt.value)}
													class={cn(
														'inline-flex min-h-11 cursor-pointer items-center rounded-md border px-2.5 font-heading text-xs font-medium transition-colors focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring',
														active
															? 'border-accent/70 bg-accent-soft font-semibold text-accent-hi'
															: 'border-input-border bg-canvas text-fg-secondary hover:text-fg-primary'
													)}
												>
													{opt.label}
												</button>
											{/each}
										</div>
									</div>
								{/if}

								<div class="flex flex-col gap-1.5">
									<span class="font-heading text-xs font-semibold text-fg-secondary">Category</span>
									<Select
										options={ISSUE_CATEGORY_OPTIONS}
										value={category}
										onchange={(next) => {
											category = next;
											currentPage = 1;
											syncUrl({ category: next });
										}}
										ariaLabel="Filter by issue category"
										size="sm"
										surface="canvas"
										mobileTouchTarget
									/>
								</div>

								<div class="flex flex-col gap-1.5">
									<span class="font-heading text-xs font-semibold text-fg-secondary">Sort by</span>
									<SegmentedControl
										options={[
											{ value: 'reported_desc', label: 'Reported' },
											{ value: 'updated_desc', label: 'Updated' }
										]}
										value={sort}
										onchange={(next) => {
											sort = next;
											currentPage = 1;
											syncUrl({ sort: next });
										}}
										label="Sort issues"
										fullWidth
										mobileTouchTarget
									/>
								</div>

								{#if activeMobileFilterCount > 0}
									<div class="flex justify-end border-t border-border/70 pt-2">
										<Button
											variant="ghost"
											size="sm"
											class="min-h-11"
											onclick={() => {
												sourceParam = '';
												serverIdParam = '';
												category = 'all';
												sort = 'reported_desc';
												currentPage = 1;
												syncUrl({
													source: '',
													serverId: '',
													category: 'all',
													sort: 'reported_desc'
												});
											}}
										>
											Reset filters
										</Button>
									</div>
								{/if}
							</div>
						</Popover>
					</div>
				</div>

				<!-- Desktop Inline Filters -->
				<div class="hidden items-center gap-2 sm:flex">
					{#if sources.length > 1}
						<Select
							options={sourceSelectOptions}
							value={selectedSourceFilterKey}
							onchange={selectSourceFilter}
							ariaLabel="Filter by issue source"
							size="sm"
							surface="surface"
							fullWidth={false}
							class="h-9"
						/>
					{/if}

					<Select
						options={ISSUE_CATEGORY_OPTIONS}
						value={category}
						onchange={(next) => {
							category = next;
							currentPage = 1;
							syncUrl({ category: next });
						}}
						ariaLabel="Filter by issue category"
						size="sm"
						surface="surface"
						fullWidth={false}
						class="h-9"
					/>

					<Select
						options={ISSUE_SORT_OPTIONS}
						value={sort}
						onchange={(next) => {
							sort = next;
							currentPage = 1;
							syncUrl({ sort: next });
						}}
						ariaLabel="Sort issues"
						size="sm"
						surface="surface"
						fullWidth={false}
						class="h-9"
					/>
				</div>
			</div>

			<div
				role="tabpanel"
				id={`issues-status-panel-${status}`}
				aria-labelledby={`issues-status-tab-${status}`}
				use:smoothResize={{
					duration: 240,
					collapseDuration: 220,
					collapseDelay: 40,
					collapseEasing: 'cubic-bezier(0.25, 1, 0.5, 1)',
					clip: false
				}}
				class="relative"
			>
				{#if items.length === 0}
					<EmptyState
						icon={Flag}
						title={hasActiveFilters
							? 'No matching issues'
							: countsOnlySources.length > 0 && countsOnlySources.length === sources.length
								? 'Issue list requires an unscoped key'
								: status === 'open'
									? 'No open issues'
									: status === 'resolved'
										? 'No resolved issues'
										: status === 'dismissed'
											? 'No dismissed issues'
											: 'No reported issues'}
						description={hasActiveFilters
							? 'Try clearing your search or filters to see other reported issues.'
							: countsOnlySources.length > 0 && countsOnlySources.length === sources.length
								? 'Connected sources only expose aggregate issue counts with their current API keys.'
								: status === 'open'
									? 'Everything looks healthy across your connected issue sources.'
									: 'Issues synced from your connected sources will appear here.'}
						action={hasActiveFilters
							? { label: 'Clear filters', onclick: clearFilters }
							: status !== 'all' && counts && counts.totalCount > 0 && countsOnlySources.length < sources.length
								? { label: 'View all issues', onclick: () => selectStatus('all') }
								: undefined}
					/>
				{:else}
					<div
						data-testid="issues-list"
						class={cn(
							'relative flex flex-col gap-2.5 transition-opacity duration-150 motion-reduce:transition-none',
							issuesQuery.refreshing && 'opacity-65'
						)}
					>
						{#each items as item (item.id)}
							<div
								in:streamCardIn={{ duration: 180 }}
								out:requestCardOut={{ duration: 100 }}
								animate:flip={miruFlip(220, true, 40)}
							>
								<IssueRowCard
									{item}
									selected={selectedIssueId === item.id}
									showSource={sources.length > 1}
									busyAction={busyActions[item.id] ?? null}
									onSelect={openDetail}
									onDecision={handleRowDecision}
								/>
							</div>
						{/each}
					</div>

					{#if totalPages > 1}
						<div class="mt-3 flex flex-wrap items-center justify-between gap-3 pt-1 text-xs text-fg-muted">
							<span>
								Showing <span class="font-mono font-semibold text-fg-primary tabular-nums">{pageRangeStart}–{pageRangeEnd}</span> of <span class="font-mono font-semibold text-fg-primary tabular-nums">{totalCount.toLocaleString()}</span>
								<span aria-hidden="true"> · </span>
								Page <span class="font-mono font-semibold text-fg-primary tabular-nums">{currentPage}</span> of <span class="font-mono font-semibold text-fg-primary tabular-nums">{totalPages}</span>
							</span>
							<div class="flex items-center gap-2 sm:gap-1.5">
								<Button
									variant="outline"
									size="sm"
									class="min-h-11 sm:min-h-8"
									disabled={currentPage <= 1 || issuesQuery.fetching}
									onclick={() => goToPage(currentPage - 1)}
								>
									<ChevronLeft class="h-3.5 w-3.5" aria-hidden="true" />
									Previous
								</Button>
								<Button
									variant="outline"
									size="sm"
									class="min-h-11 sm:min-h-8"
									disabled={currentPage >= totalPages || issuesQuery.fetching}
									onclick={() => goToPage(currentPage + 1)}
								>
									Next
									<ChevronRight class="h-3.5 w-3.5" aria-hidden="true" />
								</Button>
							</div>
						</div>
					{/if}
				{/if}
			</div>
		{/if}
	</div>

	<IssueDetailSheet
		issueId={capabilitiesStore.loaded && capabilitiesStore.reportedIssuesEnabled
			? selectedIssueId
			: null}
		fallbackItem={selectedFallbackItem}
		onClose={closeDetail}
		onCloseAutoFocus={handleSheetCloseAutoFocus}
		onIssueUpdated={handleSheetIssueUpdated}
	/>
{/if}
