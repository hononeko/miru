<script lang="ts">
	import { onDestroy, onMount, tick, untrack } from 'svelte';
	import { flip } from 'svelte/animate';
	import { pushState, replaceState } from '$app/navigation';
	import { page } from '$app/state';
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import ChevronLeft from '@lucide/svelte/icons/chevron-left';
	import ChevronRight from '@lucide/svelte/icons/chevron-right';
	import Inbox from '@lucide/svelte/icons/inbox';
	import Info from '@lucide/svelte/icons/info';
	import Link2 from '@lucide/svelte/icons/link-2';
	import Lock from '@lucide/svelte/icons/lock';
	import PauseCircle from '@lucide/svelte/icons/pause-circle';
	import RefreshCw from '@lucide/svelte/icons/refresh-cw';
	import RotateCw from '@lucide/svelte/icons/rotate-cw';
	import Search from '@lucide/svelte/icons/search';
	import ShieldAlert from '@lucide/svelte/icons/shield-alert';
	import SlidersHorizontal from '@lucide/svelte/icons/sliders-horizontal';
	import X from '@lucide/svelte/icons/x';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type {
		MediaRequestItemDto,
		MediaRequestListResponse,
		MediaRequestQueueSort,
		MediaRequestQueueViewFilter,
		MediaRequestSummaryResponse,
		ZombieRequestMediaType
	} from '$api/types';
	import RequestDetailSheet from '$components/miru/requests/RequestDetailSheet.svelte';
	import RequestRowCard from '$components/miru/requests/RequestRowCard.svelte';
	import {
		APPROVE_UNDO_DELAY_MS,
		buildSourceFilterKey,
		isRequestSort,
		isRequestViewFilter,
		latestSyncTimestampMs,
		REQUEST_SORT_OPTIONS,
		REQUEST_VIEW_TABS,
		selectSmartLandingView,
		sourceSettingsHref,
		unconfiguredSourceHref,
		type RequestDecisionKind,
		type RequestDecisionResult
	} from '$components/miru/requests/requestHelpers';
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
	import {
		miruFlip,
		prefersReducedMotion,
		requestCardOut,
		requestListIn,
		requestListOut,
		streamCardIn
	} from '$lib/motion';
	import {
		createMiruQuery,
		invalidateMiruQueries,
		queryKeys,
		setMiruQueryData
	} from '$lib/query/createMiruQuery.svelte';
	import { readRouteCache } from '$lib/routeCache';
	import { cn } from '$lib/utils';
	import { authStore } from '$stores/auth.svelte';
	import { capabilitiesStore } from '$stores/capabilities.svelte';
	import { serversStore } from '$stores/servers.svelte';
	import { toastsStore } from '$stores/toasts.svelte';

	type MediaFilterValue = 'all' | ZombieRequestMediaType;
	type RequestsQueryPayload = {
		response: MediaRequestListResponse;
		listKey: string;
	};

	const PAGE_SIZE = 25;
	const MAX_REQUESTER_NAME_LENGTH = 120;
	const DISMISSED_UNCONFIGURED_STORAGE_KEY = 'miru:requests:dismissed-unconfigured';

	function sanitizeRequesterName(raw: string | null | undefined): string {
		if (!raw) return '';
		let cleaned = '';
		for (let i = 0; i < raw.length; i++) {
			const code = raw.charCodeAt(i);
			cleaned += code <= 0x1f || (code >= 0x7f && code <= 0x9f) ? ' ' : raw[i];
		}
		return cleaned.replace(/\s+/g, ' ').trim().slice(0, MAX_REQUESTER_NAME_LENGTH).trim();
	}

	function readDismissedUnconfigured(): string[] {
		if (typeof window === 'undefined') return [];
		try {
			const raw = window.localStorage.getItem(DISMISSED_UNCONFIGURED_STORAGE_KEY);
			if (!raw) return [];
			const parsed: unknown = JSON.parse(raw);
			return Array.isArray(parsed) ? parsed.filter((v): v is string => typeof v === 'string') : [];
		} catch {
			return [];
		}
	}

	const MEDIA_TYPE_OPTIONS: ReadonlyArray<SegmentOption<MediaFilterValue>> = [
		{ value: 'all', label: 'All' },
		{ value: 'movie', label: 'Movies' },
		{ value: 'tv', label: 'TV Shows' }
	];

	const MOBILE_SORT_OPTIONS: ReadonlyArray<SegmentOption<MediaRequestQueueSort>> = [
		{ value: 'requested_desc', label: 'Newest' },
		{ value: 'updated_desc', label: 'Updated' }
	];

	function isMediaFilterValue(raw: string | null | undefined): raw is MediaFilterValue {
		return raw === 'all' || raw === 'movie' || raw === 'tv';
	}

	type ParsedUrlParams = {
		view: MediaRequestQueueViewFilter;
		hasExplicitView: boolean;
		sort: MediaRequestQueueSort;
		sourceFilter: string;
		mediaTypeFilter: MediaFilterValue;
		requesterId: string;
		requesterName: string;
		q: string;
		requestId: string | null;
	};

	function parseUrlParams(search: string): ParsedUrlParams {
		const params = new URLSearchParams(search);
		const rawView = params.get('view');
		const rawSort = params.get('sort');
		const rawSource = params.get('source')?.trim() || 'all';
		const rawMediaType = params.get('mediaType');
		const rawRequesterId = params.get('requesterId')?.trim() || '';
		const rawRequesterName = rawRequesterId
			? sanitizeRequesterName(params.get('requesterName'))
			: '';
		const rawQ = params.get('q')?.trim() || '';
		const rawRequest = params.get('request')?.trim() || null;
		const hasExplicitView = isRequestViewFilter(rawView);
		return {
			view: hasExplicitView ? rawView : rawRequesterId ? 'all' : 'needs_approval',
			hasExplicitView,
			sort: isRequestSort(rawSort) ? rawSort : 'requested_desc',
			sourceFilter: rawSource,
			mediaTypeFilter: isMediaFilterValue(rawMediaType) ? rawMediaType : 'all',
			requesterId: rawRequesterId,
			requesterName: rawRequesterName,
			q: rawQ,
			requestId: rawRequest
		};
	}

	function readUrlParams(): ParsedUrlParams {
		if (typeof window === 'undefined') {
			return parseUrlParams('');
		}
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
	const initialHasActiveFilters =
		initialParams.sourceFilter !== 'all' ||
		initialParams.mediaTypeFilter !== 'all' ||
		initialParams.requesterId.length > 0 ||
		initialParams.q.length > 0;
	const cachedRequestsSummary =
		!initialParams.hasExplicitView &&
		!initialParams.requestId &&
		!initialHasActiveFilters &&
		initialParams.view === 'needs_approval'
			? readRouteCache<MediaRequestSummaryResponse>(queryKeys.adminRequestsSummary())
			: null;
	const initialSmartLandedView: MediaRequestQueueViewFilter = cachedRequestsSummary
		? selectSmartLandingView(cachedRequestsSummary)
		: initialParams.view;

	let view = $state<MediaRequestQueueViewFilter>(initialSmartLandedView);
	let hasAppliedSmartLanding = $state(
		initialParams.hasExplicitView ||
			Boolean(initialParams.requesterId) ||
			Boolean(initialParams.requestId) ||
			cachedRequestsSummary !== null
	);
	let sort = $state<MediaRequestQueueSort>(initialParams.sort);
	let sourceFilter = $state<string>(initialParams.sourceFilter);
	let mediaTypeFilter = $state<MediaFilterValue>(initialParams.mediaTypeFilter);
	let requesterId = $state(initialParams.requesterId);
	let requesterName = $state(initialParams.requesterName);
	let searchInput = $state(initialParams.q);
	let debouncedSearch = $state(initialParams.q);
	let currentPage = $state(1);
	let selectedRequestId = $state<string | null>(initialParams.requestId);
	let lastPageSearch: string = readPageUrlSearch();
	let selectedFallbackItem = $state.raw<MediaRequestItemDto | null>(null);
	let openedItemIndex = $state<number | null>(null);
	let lastClosedRequestId = $state<string | null>(null);
	let queueTopEl = $state<HTMLDivElement | null>(null);
	let syncing = $state(false);
	let busyActions = $state<Record<string, RequestDecisionKind>>({});
	let pendingApprovals = $state<
		Record<
			string,
			{
				item: MediaRequestItemDto;
				timer: ReturnType<typeof setTimeout>;
				toastId: string | null;
			}
		>
	>({});
	let mobileFiltersOpen = $state(false);
	let dismissedUnconfigured = $state<string[]>(readDismissedUnconfigured());
	let destroyed = false;

	onMount(() => {
		if (cachedRequestsSummary !== null && initialSmartLandedView !== 'needs_approval') {
			syncUrl({ view: initialSmartLandedView }, 'replace');
		}
	});

	onDestroy(() => {
		destroyed = true;
		for (const entry of Object.values(pendingApprovals)) {
			clearTimeout(entry.timer);
		}
	});

	$effect(() => toastsStore.registerInlineScope('requests:queue'));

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
			next.view !== view ||
			next.sort !== sort ||
			next.sourceFilter !== sourceFilter ||
			next.mediaTypeFilter !== mediaTypeFilter ||
			next.requesterId !== requesterId ||
			next.q !== debouncedSearch;
		view = next.view;
		hasAppliedSmartLanding =
			next.hasExplicitView || Boolean(next.requesterId) || Boolean(next.requestId);
		sort = next.sort;
		sourceFilter = next.sourceFilter;
		mediaTypeFilter = next.mediaTypeFilter;
		requesterId = next.requesterId;
		requesterName = next.requesterName;
		searchInput = next.q;
		debouncedSearch = next.q;
		if (next.requestId !== selectedRequestId) {
			selectedRequestId = next.requestId;
			if (!next.requestId) {
				selectedFallbackItem = null;
			} else if (selectedFallbackItem?.id !== next.requestId) {
				selectedFallbackItem = items.find((candidate) => candidate.id === next.requestId) ?? null;
			}
		} else if (!next.requestId) {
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

	let urlObserverReady = false;
	$effect(() => {
		const urlSearch = readPageUrlSearch();
		if (!urlObserverReady) {
			urlObserverReady = true;
			return;
		}
		if (urlSearch === lastPageSearch) return;
		lastPageSearch = urlSearch;
		untrack(() => {
			applyUrlParams(parseUrlParams(urlSearch));
		});
	});

	function syncUrl(
		overrides: Partial<{
			view: MediaRequestQueueViewFilter;
			sort: MediaRequestQueueSort;
			sourceFilter: string;
			mediaTypeFilter: MediaFilterValue;
			requesterId: string;
			requesterName: string;
			q: string;
			requestId: string | null;
		}> = {},
		mode: 'replace' | 'push' = 'replace'
	) {
		if (typeof window === 'undefined') return;
		try {
			const nextView = overrides.view ?? view;
			const nextSort = overrides.sort ?? sort;
			const nextSource = overrides.sourceFilter ?? sourceFilter;
			const nextMedia = overrides.mediaTypeFilter ?? mediaTypeFilter;
			const nextRequesterId = overrides.requesterId ?? requesterId;
			const nextRequesterName = nextRequesterId
				? sanitizeRequesterName(overrides.requesterName ?? requesterName)
				: '';
			const nextQ = overrides.q ?? debouncedSearch;
			const nextRequestId = overrides.requestId !== undefined ? overrides.requestId : selectedRequestId;

			const url = new URL(window.location.href);
			if (nextView === 'needs_approval') url.searchParams.delete('view');
			else url.searchParams.set('view', nextView);

			if (nextSort === 'requested_desc') url.searchParams.delete('sort');
			else url.searchParams.set('sort', nextSort);

			if (nextSource === 'all') url.searchParams.delete('source');
			else url.searchParams.set('source', nextSource);

			if (nextMedia === 'all') url.searchParams.delete('mediaType');
			else url.searchParams.set('mediaType', nextMedia);

			if (!nextRequesterId) {
				url.searchParams.delete('requesterId');
				url.searchParams.delete('requesterName');
			} else {
				url.searchParams.set('requesterId', nextRequesterId);
				if (nextRequesterName) url.searchParams.set('requesterName', nextRequesterName);
				else url.searchParams.delete('requesterName');
			}

			if (!nextQ) url.searchParams.delete('q');
			else url.searchParams.set('q', nextQ);

			if (nextRequestId) url.searchParams.set('request', nextRequestId);
			else url.searchParams.delete('request');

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
		`${view}|${sourceFilter}|${mediaTypeFilter}|${requesterId}|${debouncedSearch}|${sort}|${currentPage}`
	);

	const requestsQuery = createMiruQuery<RequestsQueryPayload>(() => {
		const isAdmin = authStore.isAdmin;
		const featureEnabled = capabilitiesStore.loaded && capabilitiesStore.mediaRequestsEnabled;
		const currentView = view;
		const currentSort = sort;
		const mType = mediaTypeFilter === 'all' ? undefined : mediaTypeFilter;
		const currentRequesterId = requesterId || undefined;
		const q = debouncedSearch || undefined;
		const pageNum = currentPage;
		const { source, serverId } = parsedSourceFilter;
		const unfiltered = !source && !serverId && !mType && !currentRequesterId && !q;
		const sig = filterSignature;
		return {
			key: isAdmin && featureEnabled ? queryKeys.adminRequestsList(sig) : null,
			enabled: isAdmin && !authStore.loading && featureEnabled,
			cache: false,
			keepPreviousData: true,
			fallbackError: "Couldn't load media requests. Check your connection and try again.",
			fetcher: async (signal) => {
				const response = await api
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
								...(currentRequesterId ? { requesterId: currentRequesterId } : {}),
								...(q ? { q } : {})
							}
						},
						signal
					})
					.then(unwrap);
				return { response, listKey: sig };
			},
			onSuccess: ({ response }) => {
				if (unfiltered && response.counts) {
					const enabledSourceCount = response.sources.filter(
						(src) => src.requestsEnabled && src.accessMode !== 'DISABLED'
					).length;
					setMiruQueryData<MediaRequestSummaryResponse>(
						queryKeys.adminRequestsSummary(),
						(prev) => ({
							hasSources: response.sources.length > 0,
							configuredSourceCount: prev?.configuredSourceCount ?? response.sources.length,
							enabledSourceCount,
							needsApproval: response.counts.needsApproval,
							inProgress: response.counts.inProgress,
							failed: response.counts.failed,
							done: response.counts.done,
							total: response.counts.total
						})
					);
				}
			}
		};
	});

	const data = $derived(requestsQuery.data?.response ?? null);
	const resolvedListKey = $derived(requestsQuery.data?.listKey ?? filterSignature);
	const items = $derived(data?.items ?? []);
	const counts = $derived(data?.counts ?? null);
	const sources = $derived(data?.sources ?? []);
	const unconfiguredSources = $derived(data?.unconfiguredSources ?? []);
	const totalCount = $derived(data?.totalCount ?? 0);
	const totalPages = $derived(Math.max(1, Math.ceil(totalCount / PAGE_SIZE)));
	const pageRangeStart = $derived(totalCount === 0 ? 0 : (currentPage - 1) * PAGE_SIZE + 1);
	const pageRangeEnd = $derived(Math.min(totalCount, currentPage * PAGE_SIZE));
	const lastSyncedAtMs = $derived(latestSyncTimestampMs(sources));

	function goToPage(nextPage: number) {
		const clamped = Math.max(1, Math.min(totalPages, nextPage));
		if (clamped === currentPage) return;
		currentPage = clamped;
		queueTopEl?.scrollIntoView?.({
			behavior: prefersReducedMotion() ? 'auto' : 'smooth',
			block: 'start'
		});
	}

	$effect(() => {
		if (hasAppliedSmartLanding || !data || !counts) return;
		hasAppliedSmartLanding = true;
		if (hasActiveFilters || view !== 'needs_approval' || counts.needsApproval > 0) return;
		const nextView = selectSmartLandingView(counts);
		if (nextView !== view) {
			view = nextView;
			currentPage = 1;
			syncUrl({ view: nextView }, 'replace');
		}
	});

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

	const readOnlySources = $derived(
		sources.filter((src) => src.accessMode === 'READ_ONLY' && src.supportedDecisions.length > 0)
	);
	const triageDisabledByConfig = $derived(
		readOnlySources.some((src) => src.triageDisabledByAdmin)
	);
	const keyScopeReadOnlySources = $derived(
		readOnlySources.filter((src) => !src.triageDisabledByAdmin)
	);
	const unavailableSources = $derived(sources.filter((src) => src.accessMode === 'UNAVAILABLE'));
	const countsOnlySources = $derived(sources.filter((src) => src.accessMode === 'COUNTS_ONLY'));
	const disabledSources = $derived(
		sources.filter((src) => !src.requestsEnabled || src.accessMode === 'DISABLED')
	);
	const requesterChipLabel = $derived.by(() => {
		if (!requesterId) return '';
		const fromItems =
			requestsQuery.data?.listKey === filterSignature && items.length > 0
				? items[0].requesterDisplayName?.trim()
				: '';
		return fromItems || requesterName || requesterId;
	});
	const hasActiveFilters = $derived(
		sourceFilter !== 'all' ||
			mediaTypeFilter !== 'all' ||
			requesterId.length > 0 ||
			debouncedSearch.length > 0
	);
	const activeMobileFilterCount = $derived(
		(mediaTypeFilter !== 'all' ? 1 : 0) +
			(sourceFilter !== 'all' ? 1 : 0) +
			(sort !== 'requested_desc' ? 1 : 0)
	);
	const visibleUnconfiguredSources = $derived(
		unconfiguredSources.filter((src) => !dismissedUnconfigured.includes(src.providerType))
	);

	function dismissUnconfiguredCallout() {
		const next = [...new Set([...dismissedUnconfigured, ...unconfiguredSources.map((s) => s.providerType)])];
		dismissedUnconfigured = next;
		if (typeof window !== 'undefined') {
			try {
				window.localStorage.setItem(DISMISSED_UNCONFIGURED_STORAGE_KEY, JSON.stringify(next));
			} catch {
				// Ignore storage errors
			}
		}
	}

	$effect(() => {
		if (data != null && currentPage > totalPages) {
			currentPage = totalPages;
		}
	});

	const headerSubtitle = $derived.by(() => {
		if (!counts) return 'Review and manage media requests across connected sources';
		if (sources.length === 0) {
			return capabilitiesStore.seerrIntegrationEnabled
				? 'Connect Silo or Seerr to manage media requests in one queue'
				: 'Connect a supported server to manage media requests in one queue';
		}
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
		syncUrl({ view: next });
	}

	function openDetail(item: MediaRequestItemDto) {
		const idx = items.findIndex((candidate) => candidate.id === item.id);
		openedItemIndex = idx >= 0 ? idx : null;
		selectedFallbackItem = item;
		selectedRequestId = item.id;
		syncUrl({ requestId: item.id }, 'push');
	}

	function closeDetail() {
		lastClosedRequestId = selectedRequestId;
		selectedRequestId = null;
		selectedFallbackItem = null;
		syncUrl({ requestId: null }, 'replace');
	}

	function handleSheetCloseAutoFocus(event: Event) {
		if (typeof document === 'undefined') return;
		const closedId = lastClosedRequestId;
		if (closedId) {
			const existingCardBtn = document.querySelector<HTMLElement>(
				`[data-request-id="${CSS.escape(closedId)}"] button`
			);
			if (existingCardBtn) return;
		}
		event.preventDefault();
		const cards = document.querySelectorAll<HTMLElement>('[data-testid="request-row-card"]');
		if (cards.length > 0) {
			const targetIdx = Math.min(openedItemIndex ?? 0, cards.length - 1);
			cards[targetIdx]?.querySelector<HTMLElement>('button')?.focus({ preventScroll: true });
			return;
		}
		const activeTab = document.getElementById(`requests-view-tab-${view}`);
		activeTab?.focus({ preventScroll: true });
	}

	function clearRequesterFilter() {
		requesterId = '';
		requesterName = '';
		currentPage = 1;
		syncUrl({ requesterId: '', requesterName: '' });
	}

	function clearFilters() {
		sourceFilter = 'all';
		mediaTypeFilter = 'all';
		requesterId = '';
		requesterName = '';
		searchInput = '';
		debouncedSearch = '';
		currentPage = 1;
		syncUrl({
			sourceFilter: 'all',
			mediaTypeFilter: 'all',
			requesterId: '',
			requesterName: '',
			q: ''
		});
	}

	function invalidateAllRequestData(): Promise<void> {
		return invalidateMiruQueries(
			'admin:requests',
			'libraries:zombie-requests',
			'stats:request-funnel',
			'stats:request-funnel-requesters',
			'stats:request-funnel-me'
		);
	}

	function invalidatePostDecisionRequestData(
		options: {
			detailId?: string | null;
			includeSummary?: boolean;
		} = {}
	): Promise<void> {
		const prefixes: string[] = [
			'admin:requests:list:',
			'libraries:zombie-requests',
			'stats:request-funnel',
			'stats:request-funnel-requesters',
			'stats:request-funnel-me'
		];
		if (options.detailId) {
			prefixes.push(queryKeys.adminRequestDetail(options.detailId));
		}
		if (options.includeSummary) {
			prefixes.push(queryKeys.adminRequestsSummary());
		}
		return invalidateMiruQueries(...prefixes);
	}

	async function triggerSync() {
		if (syncing) return;
		syncing = true;
		try {
			const res = unwrap(await api.POST('/api/v1/admin/requests/sync'));
			await invalidateAllRequestData();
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

	function cancelPendingApproval(requestId: string) {
		const entry = pendingApprovals[requestId];
		if (!entry) return;
		clearTimeout(entry.timer);
		const next = { ...pendingApprovals };
		delete next[requestId];
		pendingApprovals = next;
		if (entry.toastId) {
			toastsStore.dismiss(entry.toastId);
		}
		toastsStore.push({
			tone: 'info',
			title: `Approval cancelled for ${entry.item.title}`,
			detail: `No changes sent to ${entry.item.sourceDisplayName}`,
			dedupeKey: `requests:decision:${requestId}`
		});
	}

	function scheduleApproval(item: MediaRequestItemDto): RequestDecisionResult {
		if (pendingApprovals[item.id] || busyActions[item.id]) return { ok: true };
		const pushedToast = toastsStore.push({
			tone: 'info',
			title: `Approving ${item.title}…`,
			detail: `Sending to ${item.sourceDisplayName} in 3s`,
			durationMs: APPROVE_UNDO_DELAY_MS,
			dedupeKey: `requests:decision:${item.id}`,
			action: {
				label: 'Undo',
				onclick: () => cancelPendingApproval(item.id)
			}
		});
		const toastId = pushedToast?.id ?? null;
		const timer = setTimeout(() => {
			const next = { ...pendingApprovals };
			delete next[item.id];
			pendingApprovals = next;
			void executeDecision(item, 'approve');
		}, APPROVE_UNDO_DELAY_MS);
		pendingApprovals = {
			...pendingApprovals,
			[item.id]: { item, timer, toastId }
		};
		return { ok: true };
	}

	async function executeDecision(
		item: MediaRequestItemDto,
		kind: RequestDecisionKind,
		reason?: string
	): Promise<RequestDecisionResult> {
		if (busyActions[item.id]) return { ok: false, error: 'An action is already in progress.' };
		busyActions = { ...busyActions, [item.id]: kind };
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

			const removedOnCancel =
				kind === 'cancel' && item.sourceType.trim().toLowerCase() === 'seerr';
			const keepDetailOpen = !destroyed && selectedRequestId === item.id && !removedOnCancel;
			if (!destroyed && selectedRequestId === item.id) {
				if (removedOnCancel) {
					closeDetail();
				} else {
					selectedFallbackItem = updated;
				}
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

			// Clear busy state immediately now that the upstream mutation succeeded so
			// the departing card doesn't flash a spinner/label during its exit animation,
			// and let any open confirmation popover unmount on this tick before refetching.
			if (!destroyed) {
				const itemId = item.id;
				const nextBusy = { ...busyActions };
				delete nextBusy[itemId];
				busyActions = nextBusy;
			}
			const detailIdToRefresh = keepDetailOpen ? item.id : null;
			const shouldInvalidateSummary = hasActiveFilters || destroyed;
			void tick().then(() =>
				invalidatePostDecisionRequestData({
					detailId: detailIdToRefresh,
					includeSummary: shouldInvalidateSummary
				})
			);
			return { ok: true, item: updated };
		} catch (err) {
			const detail = err instanceof MiruApiError ? err.detail : 'Try again in a moment.';
			toastsStore.push({
				tone: 'error',
				title: `Couldn't ${kind} ${item.title}`,
				detail,
				dedupeKey: `requests:decision:${item.id}`
			});
			const next = { ...busyActions };
			delete next[item.id];
			busyActions = next;
			return { ok: false, error: detail };
		}
	}

	async function handleDecision(
		item: MediaRequestItemDto,
		kind: RequestDecisionKind,
		reason?: string
	): Promise<RequestDecisionResult> {
		if (kind === 'approve') {
			return scheduleApproval(item);
		}
		return executeDecision(item, kind, reason);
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
{:else if !authStore.loading && capabilitiesStore.loaded && !capabilitiesStore.mediaRequestsEnabled}
	<EmptyState
		icon={Inbox}
		title="Media requests are disabled"
		description="This Miru deployment has media requests turned off via ENABLE_MEDIA_REQUESTS=false."
		action={{ label: 'Open Admin', href: '/admin#servers' }}
	/>
{:else}
	<div class="flex flex-col gap-5" data-testid="requests-page">
		<PageHeader title="Requests" subtitle={headerSubtitle}>
			{#snippet meta()}
				{#if lastSyncedAtMs !== null}
					<p class="text-xs text-fg-muted" data-testid="requests-last-synced">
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

		{#if triageDisabledByConfig || keyScopeReadOnlySources.length > 0}
			{@const hasKeyScopeWarning = keyScopeReadOnlySources.length > 0}
			<div
				role="status"
				data-testid="requests-readonly-callout"
				class={cn(
					'flex flex-col gap-2.5 rounded-xl border px-4 py-3 text-xs',
					hasKeyScopeWarning
						? 'border-warning/40 bg-warning-soft/50'
						: 'border-border bg-elevated/60'
				)}
			>
				{#if triageDisabledByConfig}
					<div class="flex items-start gap-2.5 leading-relaxed text-fg-secondary">
						<Lock class="mt-0.5 h-4 w-4 shrink-0 text-fg-muted" aria-hidden="true" />
						<span class="text-pretty">
							Inline triage actions are disabled by server configuration (<code class="font-mono text-fg-primary">MEDIA_REQUESTS_ALLOW_TRIAGE=false</code>). Requests stay visible in view-only mode.
						</span>
					</div>
				{/if}
				{#each keyScopeReadOnlySources as src (`${src.sourceType}:${src.sourceInstanceId}`)}
					<div class="flex flex-col gap-1.5 sm:flex-row sm:items-center sm:justify-between sm:gap-4">
						<div class="flex min-w-0 flex-1 items-start gap-2.5 leading-relaxed text-fg-secondary">
							<Lock class="mt-0.5 h-4 w-4 shrink-0 text-warning" aria-hidden="true" />
							{#if src.sourceType.toLowerCase() === 'silo'}
								<span class="text-pretty">
									<span class="font-heading font-semibold text-fg-primary">{src.displayName}</span>
									is using a read-only key. Switch to an unscoped admin API key in Admin → Servers to enable approvals — Miru manages the scoped realtime WebSocket key automatically.
								</span>
							{:else}
								<span class="text-pretty">
									<span class="font-heading font-semibold text-fg-primary">{src.displayName}</span>
									is connected with read-only access. Requests stay visible, while approval and decline actions require manage scope.
								</span>
							{/if}
						</div>
						<a
							href={sourceSettingsHref(src)}
							class="inline-flex min-h-11 shrink-0 items-center self-start pl-[26px] font-heading text-xs font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:min-h-0 sm:self-auto sm:pl-0"
						>
							Update key in Admin
						</a>
					</div>
				{/each}
			</div>
		{/if}

		{#if unavailableSources.length > 0}
			<div
				role="alert"
				data-testid="requests-unavailable-callout"
				class="flex flex-col gap-2 rounded-xl border border-danger/40 bg-danger-soft/60 px-4 py-3 text-xs"
			>
				{#each unavailableSources as src (`${src.sourceType}:${src.sourceInstanceId}`)}
					<div class="flex flex-wrap items-center justify-between gap-2">
						<div class="flex min-w-0 items-center gap-2.5 text-fg-secondary">
							<AlertTriangle class="h-4 w-4 shrink-0 text-danger" aria-hidden="true" />
							<span>
								<span class="font-heading font-semibold text-fg-primary">{src.displayName}</span>
								couldn't be reached on the last sync{src.lastError ? ` (${src.lastError})` : ''}. Showing cached requests.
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

		{#if countsOnlySources.length > 0}
			<div
				role="status"
				data-testid="requests-counts-only-callout"
				class="flex flex-col gap-2 rounded-xl border border-border bg-elevated/60 px-4 py-3 text-xs"
			>
				{#each countsOnlySources as src (`${src.sourceType}:${src.sourceInstanceId}`)}
					<div class="flex flex-wrap items-center justify-between gap-2">
						<div class="flex min-w-0 items-center gap-2.5 text-fg-secondary">
							<Info class="h-4 w-4 shrink-0 text-fg-muted" aria-hidden="true" />
							<span>
								<span class="font-heading font-semibold text-fg-primary">{src.displayName}</span>
								only exposes aggregate request counts with the current credentials. Update its key in Admin to list and triage individual requests.
							</span>
						</div>
						<a
							href={sourceSettingsHref(src)}
							class="inline-flex min-h-11 shrink-0 items-center font-heading text-xs font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:min-h-0"
						>
							Update key in Admin
						</a>
					</div>
				{/each}
			</div>
		{/if}

		{#if disabledSources.length > 0}
			<div
				role="status"
				data-testid="requests-disabled-callout"
				class="flex flex-col gap-2.5 rounded-xl border border-border bg-elevated/60 px-4 py-3 text-xs"
			>
				{#each disabledSources as src (`${src.sourceType}:${src.sourceInstanceId}`)}
					<div class="flex flex-col gap-1.5 sm:flex-row sm:items-center sm:justify-between sm:gap-4">
						<div class="flex min-w-0 flex-1 items-start gap-2.5 leading-relaxed text-fg-secondary">
							<PauseCircle class="mt-0.5 h-4 w-4 shrink-0 text-fg-muted" aria-hidden="true" />
							<span class="text-pretty">
								Media requests are paused or disabled on <span class="font-heading font-semibold text-fg-primary">{src.displayName}</span>. Showing cached requests.
							</span>
						</div>
						<a
							href="/admin#integrations"
							class="inline-flex min-h-11 shrink-0 items-center self-start pl-[26px] font-heading text-xs font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:min-h-0 sm:self-auto sm:pl-0"
						>
							Manage in Admin
						</a>
					</div>
				{/each}
			</div>
		{/if}

		{#if visibleUnconfiguredSources.length > 0 && sources.length > 0}
			<div
				data-testid="requests-unconfigured-callout"
				class="flex flex-wrap items-center justify-between gap-3 rounded-xl border border-border bg-elevated/50 px-4 py-2.5 text-xs text-fg-secondary"
			>
				<span class="flex min-w-0 items-center gap-2">
					<Link2 class="h-3.5 w-3.5 shrink-0 text-fg-muted" aria-hidden="true" />
					<span>
						Also available to connect: <span class="font-heading font-semibold text-fg-primary">{visibleUnconfiguredSources.map((s) => s.displayName).join(', ')}</span>
					</span>
				</span>
				<div class="flex shrink-0 items-center gap-3">
					<a
						href={unconfiguredSourceHref(visibleUnconfiguredSources[0].providerType)}
						class="shrink-0 font-heading text-xs font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
					>
						Configure in Admin
					</a>
					<button
						type="button"
						aria-label="Dismiss suggestion"
						onclick={dismissUnconfiguredCallout}
						class="-mr-1.5 inline-flex h-8 w-8 cursor-pointer items-center justify-center rounded-md text-fg-muted transition-colors hover:bg-elevated hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring"
					>
						<X class="h-3.5 w-3.5" aria-hidden="true" />
					</button>
				</div>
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
		{:else if (!capabilitiesStore.loaded || requestsQuery.loading) && !data}
			<div role="status" aria-busy="true" class="flex flex-col gap-3">
				<span class="sr-only">Loading media requests…</span>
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
				capabilitiesStore.seerrIntegrationEnabled || serversStore.hasMediaRequestServer}
			<EmptyState
				icon={Inbox}
				title="No active request sources"
				description={capabilitiesStore.seerrIntegrationEnabled
					? 'Enable requests on a connected integration or connect Silo or Seerr in Admin to view and manage media requests in Miru.'
					: 'Enable requests on a connected server in Admin to view and manage media requests in Miru.'}
				action={{
					label: hasIntegrationsPage ? 'Open Integrations' : 'Open Servers',
					href: hasIntegrationsPage ? '/admin#integrations' : '/admin#servers',
					variant: 'primary'
				}}
			/>
		{:else if data}
			<!-- Queue View Tabs -->
			<div bind:this={queueTopEl} class="flex flex-wrap items-center justify-between gap-3 scroll-mt-16 md:scroll-mt-4">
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
							aria-label="Search requests by title or requester"
							placeholder="Search title or requester…"
							class="h-11 w-full rounded-lg border border-input-border bg-surface pr-10 pl-8 text-xs text-fg-primary placeholder:text-fg-muted focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring sm:h-9 sm:pr-9"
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

					<!-- Compact Mobile Filters Popover -->
					<div class="sm:hidden">
						<Popover
							bind:open={mobileFiltersOpen}
							side="bottom"
							align="end"
							ariaLabel="Filter and sort requests"
							class="w-72 rounded-2xl p-3"
						>
							{#snippet trigger({ props })}
								<button
									{...props}
									type="button"
									data-testid="requests-mobile-filters-trigger"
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
								<div class="flex flex-col gap-1.5">
									<span class="font-heading text-xs font-semibold text-fg-secondary">Media type</span>
									<SegmentedControl
										options={MEDIA_TYPE_OPTIONS}
										value={mediaTypeFilter}
										onchange={(next) => {
											mediaTypeFilter = next;
											currentPage = 1;
											syncUrl({ mediaTypeFilter: next });
										}}
										label="Media type"
										fullWidth
										mobileTouchTarget
									/>
								</div>

								{#if sources.length > 1}
									<div class="flex flex-col gap-1.5">
										<span class="font-heading text-xs font-semibold text-fg-secondary">Source</span>
										<div class="flex flex-wrap gap-1.5">
											{#each sourceSelectOptions as opt (opt.value)}
												{@const active = sourceFilter === opt.value}
												<button
													type="button"
													aria-pressed={active}
													onclick={() => {
														sourceFilter = opt.value;
														currentPage = 1;
														syncUrl({ sourceFilter: opt.value });
													}}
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
									<span class="font-heading text-xs font-semibold text-fg-secondary">Sort by</span>
									<SegmentedControl
										options={MOBILE_SORT_OPTIONS}
										value={sort}
										onchange={(next) => {
											sort = next;
											currentPage = 1;
											syncUrl({ sort: next });
										}}
										label="Sort requests"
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
												sourceFilter = 'all';
												mediaTypeFilter = 'all';
												sort = 'requested_desc';
												currentPage = 1;
												syncUrl({ sourceFilter: 'all', mediaTypeFilter: 'all', sort: 'requested_desc' });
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

				<!-- Desktop Inline Filters (normalized to 36px height & 12px type scale) -->
				<div class="hidden items-center gap-2 sm:flex">
					<SegmentedControl
						options={MEDIA_TYPE_OPTIONS}
						value={mediaTypeFilter}
						onchange={(next) => {
							mediaTypeFilter = next;
							currentPage = 1;
							syncUrl({ mediaTypeFilter: next });
						}}
						label="Media type"
						size="md"
					/>

					{#if sources.length > 1}
						<Select
							options={sourceSelectOptions}
							value={sourceFilter}
							onchange={(next) => {
								sourceFilter = next;
								currentPage = 1;
								syncUrl({ sourceFilter: next });
							}}
							ariaLabel="Filter by request source"
							size="sm"
							surface="surface"
							fullWidth={false}
							class="h-9"
						/>
					{/if}

					<Select
						options={REQUEST_SORT_OPTIONS}
						value={sort}
						onchange={(next) => {
							sort = next;
							currentPage = 1;
							syncUrl({ sort: next });
						}}
						ariaLabel="Sort requests"
						size="sm"
						surface="surface"
						fullWidth={false}
						class="h-9"
					/>
				</div>

				{#if requesterId}
					<div
						data-testid="requests-requester-filter-chip"
						class="inline-flex min-h-11 max-w-full items-center gap-1 rounded-lg border border-accent/60 bg-accent-soft/75 pl-3 pr-0 text-xs text-accent-hi sm:min-h-9 sm:pr-1"
					>
						<span class="truncate font-heading font-semibold">
							<span class="font-medium">Requester:</span> {requesterChipLabel}
						</span>
						<button
							type="button"
							aria-label={`Clear requester filter (${requesterChipLabel})`}
							onclick={clearRequesterFilter}
							class="inline-flex h-11 w-11 shrink-0 cursor-pointer items-center justify-center rounded-md text-accent-hi transition-colors hover:bg-accent/15 focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring sm:h-7 sm:w-7"
						>
							<X class="h-3.5 w-3.5" aria-hidden="true" />
						</button>
					</div>
				{/if}
			</div>

			<div
				role="tabpanel"
				id={`requests-view-panel-${view}`}
				aria-labelledby={`requests-view-tab-${view}`}
				use:smoothResize={{
					duration: 240,
					collapseDuration: 220,
					collapseDelay: 40,
					collapseEasing: 'cubic-bezier(0.25, 1, 0.5, 1)',
					clip: false
				}}
				class="relative"
			>
				{#key items.length === 0 ? `empty:${resolvedListKey}` : `list:${resolvedListKey}`}
					<div in:requestListIn out:requestListOut>
						{#if items.length === 0}
							<EmptyState
								icon={Inbox}
								title={hasActiveFilters
									? 'No matching requests'
									: view === 'needs_approval'
										? counts && counts.failed > 0
											? 'No approvals waiting'
											: 'All caught up'
										: view === 'failed'
											? 'No failed requests'
											: view === 'in_progress'
												? 'Nothing in progress'
												: 'No requests in this view'}
								description={hasActiveFilters
									? 'Try clearing your search or filters to see other requests.'
									: view === 'needs_approval'
										? counts && counts.failed > 0
											? `${counts.failed.toLocaleString()} failed ${counts.failed === 1 ? 'request needs' : 'requests need'} attention.`
											: 'No media requests are waiting for your approval right now.'
										: 'Requests synced from your connected sources will appear here.'}
								action={hasActiveFilters
									? { label: 'Clear filters', onclick: clearFilters }
									: view === 'needs_approval' && counts && counts.failed > 0
										? {
												label: `View ${counts.failed} failed`,
												onclick: () => selectView('failed')
											}
										: view !== 'all' && counts && counts.total > 0
											? { label: 'View all requests', onclick: () => selectView('all') }
											: undefined}
							/>
						{:else}
							<div
								data-testid="requests-list"
								class={cn(
									'relative flex flex-col gap-2.5 transition-opacity duration-150 motion-reduce:transition-none',
									requestsQuery.refreshing && 'opacity-65'
								)}
							>
								{#each items as item (item.id)}
									<div
										in:streamCardIn={{ duration: 180 }}
										out:requestCardOut={{ duration: 100 }}
										animate:flip={miruFlip(220, true, 40)}
									>
										<RequestRowCard
											{item}
											busyAction={busyActions[item.id] ?? null}
											pendingApproval={Boolean(pendingApprovals[item.id])}
											selected={selectedRequestId === item.id}
											showSource={sources.length > 1}
											onSelect={openDetail}
											onUndoApproval={cancelPendingApproval}
											onDecision={handleDecision}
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
											disabled={currentPage <= 1 || requestsQuery.fetching}
											onclick={() => goToPage(currentPage - 1)}
										>
											<ChevronLeft class="h-3.5 w-3.5" aria-hidden="true" />
											Previous
										</Button>
										<Button
											variant="outline"
											size="sm"
											class="min-h-11 sm:min-h-8"
											disabled={currentPage >= totalPages || requestsQuery.fetching}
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
				{/key}
			</div>
		{/if}
	</div>

	<RequestDetailSheet
		requestId={capabilitiesStore.loaded && capabilitiesStore.mediaRequestsEnabled
			? selectedRequestId
			: null}
		fallbackItem={selectedFallbackItem}
		{sources}
		busyAction={selectedRequestId ? (busyActions[selectedRequestId] ?? null) : null}
		pendingApproval={selectedRequestId ? Boolean(pendingApprovals[selectedRequestId]) : false}
		onClose={closeDetail}
		onCloseAutoFocus={handleSheetCloseAutoFocus}
		onUndoApproval={cancelPendingApproval}
		onDecision={handleDecision}
	/>
{/if}
