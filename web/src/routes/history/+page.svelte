<script lang="ts">
	import { onDestroy, onMount, tick } from 'svelte';
	import { goto } from '$app/navigation';
	import { page } from '$app/state';
	import BarChart3 from '@lucide/svelte/icons/bar-chart-3';
	import ChevronDown from '@lucide/svelte/icons/chevron-down';
	import List from '@lucide/svelte/icons/list';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type {
		HistoryFilterOptionsResponse,
		HistoryItemDto,
		TranscodeCausesScope,
		TranscodeCausesStatsResponse,
		UserSummaryDto
	} from '$api/types';
	import PageHeader from '$components/ui/PageHeader.svelte';
	import SegmentedControl, { type SegmentOption } from '$components/ui/SegmentedControl.svelte';
	import HistoryAnalyticsSection from '$components/miru/HistoryAnalyticsSection.svelte';
	import HistoryPlayLog from '$components/miru/HistoryPlayLog.svelte';
	import { VIDEO_ONLY_CAUSES, type SortDirection } from '$components/miru/PlaybackLogFilterBar.svelte';
	import ServerFilterBar from '$components/miru/ServerFilterBar.svelte';
	import TranscodeCausesPanel from '$components/miru/TranscodeCausesPanel.svelte';
	import UnlinkedUserEmptyState from '$components/miru/UnlinkedUserEmptyState.svelte';
	import {
		HistoryFilterState,
		mergeUniqueStrings,
		toHistoryQueryParam,
		VALID_HISTORY_PAGE_SIZES,
		type HistoryViewTab
	} from '$lib/history/HistoryFilterState.svelte';
	import { extractHistorySearchTokens } from '$lib/historySearchShorthand';
	import {
		formatCalendarDate,
		formatIsoDateInTimeZone,
		zonedDateBoundsMs
	} from '$lib/format/datetime';
	import { modalBanner, prefersReducedMotion, quickScrollToElement } from '$lib/motion';
	import { createMiruQuery, queryKeys } from '$lib/query/createMiruQuery.svelte';
	import { ROUTE_CACHE_TTL_MS } from '$lib/routeCache';
	import { cn } from '$lib/utils';
	import { MOBILE_VIEWPORT_QUERY, useMediaQuery } from '$lib/viewport';
	import { authStore } from '$stores/auth.svelte';
	import { capabilitiesStore } from '$stores/capabilities.svelte';
	import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
	import { preferencesStore } from '$stores/preferences.svelte';
	import { serversStore } from '$stores/servers.svelte';

	interface HistoryLogSnapshot {
		items: HistoryItemDto[];
		totalCount: number;
		totalPages: number;
		nextCursor?: string | null;
	}

	const VIEW_TABS: ReadonlyArray<SegmentOption<HistoryViewTab>> = [
		{ value: 'log', label: 'Playback Log', icon: List },
		{ value: 'analytics', label: 'Analytics', icon: BarChart3 }
	];

	const isMobile = useMediaQuery(MOBILE_VIEWPORT_QUERY);

	let animateTabPanel = $state(false);
	let adminTranscodeCausesScope = $state<TranscodeCausesScope>('video_transcode');
	let adminUserPickedTranscodeScope = $state(false);
	let viewerCausesOpen = $state(false);
	let viewerCausesScope = $state<TranscodeCausesScope>('video_transcode');
	let viewerCausesUserPickedScope = $state(false);
	let playbackLogEl: HTMLElement | undefined = $state();
	let paginationFooterEl: HTMLDivElement | undefined = $state();
	let pendingJumpMatchScroll = $state(false);

	const awaitingPreferences = $derived(preferencesStore.awaitingInitialLoad);

	let jumpDateClockTick = $state(0);
	const maxJumpDate = $derived.by(() => {
		void jumpDateClockTick;
		return formatIsoDateInTimeZone(Date.now(), preferencesStore.prefs.timeZone);
	});

	let cancelPlaybackLogScroll: (() => void) | null = null;
	let jumpAbortController: AbortController | null = null;
	let pendingPageSizeScroll = $state<{
		anchorTop: number;
		prevDataKey: string | null;
		targetPageSize: number;
		scopeSignature: string;
	} | null>(null);
	let removePendingPageSizeScrollCancelListeners: (() => void) | null = null;

	function replaceUrlShallow(targetPath: string) {
		void Promise.resolve(
			goto(targetPath, { state: page.state ?? {}, shallow: true, replace: true })
		).catch(() => {});
	}

	function abortJumpRequest() {
		if (jumpAbortController) {
			jumpAbortController.abort();
			jumpAbortController = null;
		}
	}

	function clearPendingPageSizeScroll() {
		pendingPageSizeScroll = null;
		removePendingPageSizeScrollCancelListeners?.();
		removePendingPageSizeScrollCancelListeners = null;
	}

	function scrollToKeepPaginationInView(anchorTop: number) {
		if (!paginationFooterEl?.isConnected || typeof window === 'undefined') return;
		const isMobileViewport = window.innerWidth < 768;
		cancelPlaybackLogScroll?.();
		cancelPlaybackLogScroll = quickScrollToElement(paginationFooterEl, {
			duration: 280,
			block: 'nearest',
			anchorTop,
			topInset: isMobileViewport ? 80 : 16,
			bottomInset: isMobileViewport ? 96 : 24
		});
	}

	function scrollToPlaybackLog() {
		clearPendingPageSizeScroll();
		cancelPlaybackLogScroll?.();
		cancelPlaybackLogScroll = quickScrollToElement(playbackLogEl, { duration: 280 });
	}

	const filters = new HistoryFilterState({
		getDefaultStatsRange: () => preferencesStore.prefs.defaultStatsRange,
		getPreferencesLoaded: () => preferencesStore.loaded,
		getIsAdmin: () => authStore.isAdmin,
		getDateTimePrefs: () => preferencesStore.prefs,
		canSyncUrl: () => !authStore.loading,
		getUrl: () => page.url,
		replaceUrl: replaceUrlShallow,
		onAbortJump: abortJumpRequest,
		onDrilldownApplied: () => {
			animateTabPanel = true;
			if (typeof window !== 'undefined' && window.scrollY > 120) {
				window.scrollTo({
					top: 0,
					behavior: prefersReducedMotion() ? 'instant' : 'smooth'
				});
			}
		}
	});

	onMount(() => {
		const syncFromHash = () => {
			if (window.location.hash === '#playback-log') {
				filters.setTab('log');
			} else if (window.location.hash === '#activity-analytics') {
				filters.setTab('analytics');
			}
		};
		syncFromHash();
		window.addEventListener('hashchange', syncFromHash);
		return () => window.removeEventListener('hashchange', syncFromHash);
	});

	onDestroy(() => {
		abortJumpRequest();
		filters.dispose();
		clearPendingPageSizeScroll();
		cancelPlaybackLogScroll?.();
		cancelPlaybackLogScroll = null;
	});

	// One-way incoming navigation observer: hydrates external URL changes into HistoryFilterState.
	// User-driven filter mutations write back explicitly via `filters.syncUrl()`.
	$effect(() => {
		filters.hydrateFromUrl(page.url.searchParams, authStore.isAdmin);
	});

	let handledUrlMedia: string | null = null;
	$effect(() => {
		if (!authStore.authenticated || authStore.isUnlinkedUser) {
			return;
		}

		const paramMedia = page.url.searchParams.get('media')?.trim() ?? '';
		if (!paramMedia) {
			handledUrlMedia = null;
			return;
		}
		const paramServerId = page.url.searchParams.get('serverId')?.trim() || '';

		// Wait for an active /api/v1/servers fetch so multi-server Plex routing has server metadata,
		// without deadlocking when serversStore is not actively loading (e.g. unit tests or failed fetch).
		if (!serversStore.loaded && serversStore.loading) return;
		const urlMediaKey = `${paramServerId}:${paramMedia}`;
		if (urlMediaKey === handledUrlMedia) return;

		handledUrlMedia = urlMediaKey;
		const configured = serversStore.configuredServers;
		const plexServers = configured.filter((server) => server.serverType.toLowerCase() === 'plex');
		const targetServerId =
			paramServerId ||
			(configured.length > 1 && plexServers.length === 1 ? plexServers[0].id : undefined);

		void mediaDetailsModal.open(
			paramMedia,
			targetServerId ? { serverId: targetServerId } : undefined
		);

		const nextUrl = new URL(page.url.href);
		nextUrl.searchParams.delete('media');
		const cleanedPath = `${nextUrl.pathname}${nextUrl.search}${nextUrl.hash}`;
		filters.recordExternalUrlSync(nextUrl.searchParams);
		replaceUrlShallow(cleanedPath);
	});

	$effect(() => {
		if (
			filters.selectedServerId &&
			serversStore.loaded &&
			!serversStore.byId(filters.selectedServerId)
		) {
			filters.clearServerScope();
		}
	});

	const isLogTab = $derived(filters.activeTab === 'log');

	const historyUsersQuery = createMiruQuery<UserSummaryDto[]>(() => {
		const sid = filters.selectedServerId;
		return {
			key: queryKeys.historyUsers(sid),
			enabled: isLogTab && authStore.isAdmin && !authStore.isUnlinkedUser,
			staleTimeMs: ROUTE_CACHE_TTL_MS,
			fetcher: (signal) =>
				api
					.GET('/api/v1/users', {
						params: {
							query: {
								...(sid ? { serverId: sid } : {}),
								includeStats: false
							}
						},
						signal
					})
					.then(unwrap)
					.then((res) => res.users)
		};
	});

	const historyFilterOptionsQuery = createMiruQuery<HistoryFilterOptionsResponse>(() => {
		const sid = filters.selectedServerId;
		return {
			key: queryKeys.historyFilterOptions(sid),
			enabled: isLogTab && !authStore.isUnlinkedUser,
			staleTimeMs: ROUTE_CACHE_TTL_MS,
			fetcher: (signal) =>
				api
					.GET('/api/v1/history/filter-options', {
						...(sid ? { params: { query: { serverId: sid } } } : {}),
						signal
					})
					.then(unwrap)
		};
	});

	const users = $derived(authStore.isAdmin ? (historyUsersQuery.data ?? []) : []);
	const availablePlayers = $derived(
		(historyFilterOptionsQuery.data?.players ?? []).filter(
			(name) => Boolean(name && name !== 'Unknown')
		)
	);
	const availablePlatforms = $derived(
		(historyFilterOptionsQuery.data?.platforms ?? []).filter(
			(name) => Boolean(name && name !== 'Unknown')
		)
	);
	const searchContext = $derived({
		users,
		availablePlayers,
		availablePlatforms,
		musicEnabled: capabilitiesStore.musicEnabled,
		liveTvEnabled: capabilitiesStore.liveTvEnabled
	});

	const liveSearchParsed = $derived.by(() =>
		extractHistorySearchTokens(filters.q, {
			mode: 'live',
			allowUserFilter: authStore.isAdmin,
			users,
			availablePlayers,
			availablePlatforms,
			musicEnabled: capabilitiesStore.musicEnabled,
			liveTvEnabled: capabilitiesStore.liveTvEnabled
		})
	);
	const effectiveQ = $derived(liveSearchParsed.remainingText.trim());
	const effectiveUserIds = $derived(
		authStore.isAdmin ? mergeUniqueStrings(filters.userIds, liveSearchParsed.promoted.userIds) : []
	);
	const effectiveMediaTypes = $derived(
		mergeUniqueStrings(filters.mediaTypes, liveSearchParsed.promoted.mediaTypes)
	);
	const effectiveDecisions = $derived(
		mergeUniqueStrings(filters.decisions, liveSearchParsed.promoted.decisions)
	);
	const effectiveTranscodeCauses = $derived(
		mergeUniqueStrings(filters.transcodeCauses, liveSearchParsed.promoted.transcodeCauses)
	);
	const effectivePlayers = $derived(
		mergeUniqueStrings(filters.playerFilters, liveSearchParsed.promoted.players, true)
	);
	const effectivePlatforms = $derived(
		mergeUniqueStrings(filters.platformFilters, liveSearchParsed.promoted.platforms, true)
	);

	const isDefaultLogQuery = $derived(
		!effectiveQ &&
			effectiveUserIds.length === 0 &&
			effectiveMediaTypes.length === 0 &&
			effectiveDecisions.length === 0 &&
			!filters.fromIso &&
			!filters.toIso &&
			effectiveTranscodeCauses.length === 0 &&
			effectivePlayers.length === 0 &&
			effectivePlatforms.length === 0 &&
			filters.pageNum === 1 &&
			filters.pageSize === 25 &&
			filters.sortBy === 'stopped_at' &&
			filters.sortDir === 'desc'
	);

	const historyLogScopeSignature = $derived(
		`${filters.selectedServerId ?? ''}|${effectiveQ}|${effectiveUserIds.join(',')}|${effectiveMediaTypes.join(',')}|${effectiveDecisions.join(',')}|${filters.fromIso ?? ''}|${filters.toIso ?? ''}|${effectiveTranscodeCauses.join(',')}|${effectivePlayers.join(',')}|${effectivePlatforms.join(',')}|${filters.sortBy}|${filters.sortDir}`
	);

	const cursorFilterSignature = $derived(`${historyLogScopeSignature}|${filters.pageSize}`);
	const cursorByPage = new Map<number, string>();
	let lastCursorFilterSignature = '';

	$effect.pre(() => {
		const sig = cursorFilterSignature;
		if (sig !== lastCursorFilterSignature) {
			lastCursorFilterSignature = sig;
			cursorByPage.clear();
		}
	});

	const historyLogQuery = createMiruQuery<HistoryLogSnapshot>(() => {
		const sid = filters.selectedServerId;
		const isDefault = isDefaultLogQuery;
		const curUserIds = effectiveUserIds;
		const curQ = effectiveQ;
		const curMediaTypes = effectiveMediaTypes;
		const curDecisions = effectiveDecisions;
		const curFrom = filters.fromIso;
		const curTo = filters.toIso;
		const curCauses = effectiveTranscodeCauses;
		const curPlayers = effectivePlayers;
		const curPlatforms = effectivePlatforms;
		const curSortBy = filters.sortBy;
		const curSortDir = filters.sortDir;
		const curPage = filters.pageNum;
		const curPageSize = filters.pageSize;
		const filterSignature = cursorFilterSignature;
		const activeCursor =
			curSortBy === 'stopped_at' && curPage > 1 ? cursorByPage.get(curPage) : undefined;
		const key = isDefault
			? queryKeys.historyLog(sid)
			: queryKeys.historyLogFiltered(
					sid,
					`${curQ}|${curUserIds.join(',')}|${curMediaTypes.join(',')}|${curDecisions.join(',')}|${curFrom ?? ''}|${curTo ?? ''}|${curCauses.join(',')}|${curPlayers.join(',')}|${curPlatforms.join(',')}|${curSortBy}|${curSortDir}|${curPage}|${curPageSize}`
				);
		return {
			key,
			cache: isDefault,
			enabled: isLogTab && !authStore.isUnlinkedUser && !liveSearchParsed.impossibleMatch,
			keepPreviousData: true,
			fallbackError: 'Couldn’t load playback history.',
			fetcher: (signal) =>
				api
					.GET('/api/v1/history', {
						params: {
							query: {
								q: curQ || undefined,
								serverId: sid || undefined,
								userId: toHistoryQueryParam(curUserIds),
								mediaType: toHistoryQueryParam(curMediaTypes),
								decision: toHistoryQueryParam(curDecisions),
								from: curFrom || undefined,
								to: curTo || undefined,
								transcodeCause: toHistoryQueryParam(curCauses),
								player: toHistoryQueryParam(curPlayers),
								platform: toHistoryQueryParam(curPlatforms),
								sortBy: curSortBy,
								sortDir: curSortDir,
								...(activeCursor ? { cursor: activeCursor } : { page: curPage }),
								pageSize: curPageSize
							}
						},
						signal
					})
					.then(unwrap)
					.then((res) => ({
						items: res.items,
						totalCount: res.totalCount ?? res.items.length,
						totalPages: res.totalPages ?? (res.items.length > 0 ? 1 : 0),
						nextCursor: res.nextCursor ?? null
					})),
			onSuccess: (res) => {
				filters.jumpError = null;
				if (curSortBy === 'stopped_at' && filterSignature === cursorFilterSignature) {
					if (res.nextCursor) {
						cursorByPage.set(curPage + 1, res.nextCursor);
					} else {
						cursorByPage.delete(curPage + 1);
					}
				}
				filters.clampPage(res.totalPages);
			}
		};
	});

	$effect(() => {
		if (!pendingJumpMatchScroll || historyLogQuery.fetching || !filters.highlightedJumpDate) {
			return;
		}
		void tick().then(() => {
			if (!pendingJumpMatchScroll) return;
			const matchEl = playbackLogEl?.querySelector<HTMLElement>('[data-jump-match="true"]');
			if (matchEl) {
				pendingJumpMatchScroll = false;
				matchEl.scrollIntoView?.({
					behavior: prefersReducedMotion() ? 'auto' : 'smooth',
					block: 'center'
				});
			} else if (hasLoaded) {
				pendingJumpMatchScroll = false;
			}
		});
	});

	$effect(() => {
		const pending = pendingPageSizeScroll;
		if (!pending) return;
		if (
			filters.pageSize !== pending.targetPageSize ||
			filters.pageNum !== 1 ||
			historyLogScopeSignature !== pending.scopeSignature
		) {
			clearPendingPageSizeScroll();
			return;
		}
		if (historyLogQuery.error && !historyLogQuery.fetching) {
			clearPendingPageSizeScroll();
			return;
		}
		const currentDataKey = historyLogQuery.dataKey;
		if (
			currentDataKey !== null &&
			currentDataKey !== pending.prevDataKey &&
			!historyLogQuery.isPlaceholderData
		) {
			const { anchorTop } = pending;
			clearPendingPageSizeScroll();
			void tick().then(() => {
				scrollToKeepPaginationInView(anchorTop);
			});
		}
	});

	const viewerTranscodeCausesQuery = createMiruQuery<TranscodeCausesStatsResponse>(() => {
		const r = filters.overviewRange;
		const m = preferencesStore.prefs.analyticsMetric;
		const s = viewerCausesScope;
		const sid = filters.selectedServerId;
		const enabled =
			filters.activeTab === 'analytics' &&
			!authStore.isAdmin &&
			!authStore.isUnlinkedUser &&
			!awaitingPreferences &&
			viewerCausesOpen;
		return {
			key: enabled ? queryKeys.historyTranscodeCauses(r, m, s, sid) : null,
			enabled,
			staleTimeMs: ROUTE_CACHE_TTL_MS,
			keepPreviousData: true,
			fallbackError: 'Couldn’t load transcode root causes.',
			fetcher: (signal) =>
				api
					.GET('/api/v1/stats/transcode-causes', {
						params: {
							query: {
								range: r,
								metric: m,
								scope: s,
								...(sid ? { serverId: sid } : {})
							}
						},
						signal
					})
					.then(unwrap)
		};
	});

	$effect(() => {
		void filters.overviewRange;
		void filters.selectedServerId;
		viewerCausesUserPickedScope = false;
	});

	$effect(() => {
		const stats = viewerTranscodeCausesQuery.data;
		if (
			!viewerCausesUserPickedScope &&
			viewerCausesScope === 'video_transcode' &&
			stats &&
			stats.videoTranscodePlays === 0 &&
			(stats.lightweightConversionPlays ?? 0) > 0
		) {
			viewerCausesScope = 'all_conversions';
		}
	});

	const awaitingViewerAutoSwitch = $derived(
		!viewerCausesUserPickedScope &&
			Boolean(viewerTranscodeCausesQuery.data) &&
			viewerTranscodeCausesQuery.data!.scope === 'video_transcode' &&
			viewerTranscodeCausesQuery.data!.videoTranscodePlays === 0 &&
			(viewerTranscodeCausesQuery.data!.lightweightConversionPlays ?? 0) > 0
	);

	const items = $derived(
		liveSearchParsed.impossibleMatch ? [] : (historyLogQuery.data?.items ?? [])
	);
	const totalCount = $derived(
		liveSearchParsed.impossibleMatch ? 0 : (historyLogQuery.data?.totalCount ?? 0)
	);
	const totalPages = $derived(
		liveSearchParsed.impossibleMatch ? 0 : (historyLogQuery.data?.totalPages ?? 0)
	);
	const hasLoaded = $derived(
		authStore.isUnlinkedUser || liveSearchParsed.impossibleMatch || historyLogQuery.hasLoaded
	);
	const loading = $derived(liveSearchParsed.impossibleMatch ? false : historyLogQuery.loading);
	const refreshing = $derived(
		liveSearchParsed.impossibleMatch ? false : historyLogQuery.refreshing
	);
	const error = $derived(
		liveSearchParsed.impossibleMatch ? filters.jumpError : (filters.jumpError ?? historyLogQuery.error)
	);

	function goToPage(target: number) {
		if (totalPages <= 0) return;
		clearPendingPageSizeScroll();
		const clamped = Math.min(Math.max(1, Math.floor(target)), totalPages);
		filters.setPage(clamped);
		if (playbackLogEl && playbackLogEl.getBoundingClientRect().top < 0) {
			scrollToPlaybackLog();
		}
	}

	function handlePageSizeChange(next: string) {
		const parsed = Number.parseInt(next, 10);
		if (!VALID_HISTORY_PAGE_SIZES.has(parsed) || parsed === filters.pageSize) return;
		clearPendingPageSizeScroll();
		const anchorTop = paginationFooterEl?.getBoundingClientRect().top ?? null;
		if (anchorTop !== null && Number.isFinite(anchorTop)) {
			pendingPageSizeScroll = {
				anchorTop,
				prevDataKey: historyLogQuery.dataKey,
				targetPageSize: parsed,
				scopeSignature: historyLogScopeSignature
			};
			if (typeof window !== 'undefined') {
				const cancelOnUserScroll = () => clearPendingPageSizeScroll();
				window.addEventListener('wheel', cancelOnUserScroll, { passive: true, once: true });
				window.addEventListener('touchstart', cancelOnUserScroll, { passive: true, once: true });
				removePendingPageSizeScrollCancelListeners = () => {
					window.removeEventListener('wheel', cancelOnUserScroll);
					window.removeEventListener('touchstart', cancelOnUserScroll);
				};
			}
		}
		filters.setPageSize(parsed);
	}

	async function jumpToDate(dateStr: string) {
		const trimmed = dateStr.trim();
		if (!trimmed) {
			filters.jumpDate = '';
			abortJumpRequest();
			filters.jumpingToDate = false;
			filters.clearJumpHighlight();
			filters.jumpStatus = null;
			filters.jumpError = null;
			return;
		}
		const bounds = zonedDateBoundsMs(trimmed, preferencesStore.prefs.timeZone);
		if (!bounds) return;

		jumpDateClockTick += 1;
		const today = formatIsoDateInTimeZone(Date.now(), preferencesStore.prefs.timeZone);
		if (trimmed > today) {
			abortJumpRequest();
			filters.jumpingToDate = false;
			filters.clearJumpHighlight();
			filters.jumpStatus = 'Select today or an earlier date';
			return;
		}

		if (liveSearchParsed.impossibleMatch) {
			filters.clearJumpHighlight();
			filters.jumpStatus = 'No matching plays to jump to';
			return;
		}
		filters.jumpDate = dateStr;

		abortJumpRequest();
		const controller = new AbortController();
		jumpAbortController = controller;
		const targetSortDir: SortDirection = filters.sortBy === 'stopped_at' ? filters.sortDir : 'desc';
		const hadTimeWindow = Boolean(filters.fromIso || filters.toIso);
		const hadCustomSort = filters.sortBy !== 'stopped_at';
		const sharedFilters = {
			q: effectiveQ || undefined,
			serverId: filters.selectedServerId || undefined,
			userId: authStore.isAdmin ? toHistoryQueryParam(effectiveUserIds) : undefined,
			mediaType: toHistoryQueryParam(effectiveMediaTypes),
			decision: toHistoryQueryParam(effectiveDecisions),
			transcodeCause: toHistoryQueryParam(effectiveTranscodeCauses),
			player: toHistoryQueryParam(effectivePlayers),
			platform: toHistoryQueryParam(effectivePlatforms)
		};

		filters.jumpingToDate = true;
		filters.jumpStatus = null;
		filters.jumpError = null;
		try {
			const probeQuery =
				targetSortDir === 'desc'
					? {
							...sharedFilters,
							from: new Date(bounds.endOfDayMs + 1).toISOString(),
							page: 1,
							pageSize: 1
						}
					: {
							...sharedFilters,
							to: new Date(bounds.startOfDayMs - 1).toISOString(),
							page: 1,
							pageSize: 1
						};

			const [probeRes, overallRes] = await Promise.all([
				api.GET('/api/v1/history', { params: { query: probeQuery }, signal: controller.signal }),
				hadTimeWindow
					? api.GET('/api/v1/history', {
							params: { query: { ...sharedFilters, page: 1, pageSize: 1 } },
							signal: controller.signal
						})
					: Promise.resolve(null)
			]);
			if (jumpAbortController !== controller || controller.signal.aborted) return;

			const probe = unwrap(probeRes);
			const overall = overallRes ? unwrap(overallRes) : null;
			const overallTotal = overall?.totalCount ?? 0;
			const knownTotalCount = overall ? overallTotal : totalCount;
			const knownTotalPages = overall ? Math.ceil(overallTotal / filters.pageSize) : totalPages;
			const countBefore = probe.totalCount ?? 0;
			const rawPage = Math.floor(countBefore / filters.pageSize) + 1;
			const targetPage =
				knownTotalPages > 0 ? Math.min(Math.max(1, rawPage), knownTotalPages) : 1;

			const resetParts: string[] = [];
			if (hadTimeWindow) resetParts.push('time range reset to All time');
			if (hadCustomSort) resetParts.push('sort reset to When');
			const resetNote = resetParts.length > 0 ? ` (${resetParts.join(', ')})` : '';

			const displayDate = formatCalendarDate(trimmed, preferencesStore.prefs.dateFormat);
			if (knownTotalCount === 0) {
				pendingJumpMatchScroll = false;
				filters.applyDateJumpResult({
					targetSortDir,
					targetPage,
					status: `No matching plays to jump to${resetNote}`,
					highlightIsoDate: null,
					undoLabel: `Jump to ${displayDate}`
				});
			} else if (countBefore >= knownTotalCount) {
				pendingJumpMatchScroll = false;
				filters.applyDateJumpResult({
					targetSortDir,
					targetPage,
					status:
						targetSortDir === 'desc'
							? `No plays on or before ${displayDate} — showing page ${targetPage}${resetNote}`
							: `No plays on or after ${displayDate} — showing page ${targetPage}${resetNote}`,
					highlightIsoDate: null,
					undoLabel: `Jump to ${displayDate}`
				});
			} else {
				pendingJumpMatchScroll = true;
				filters.applyDateJumpResult({
					targetSortDir,
					targetPage,
					status: `Jumped to page ${targetPage} for ${displayDate}${resetNote}`,
					highlightIsoDate: trimmed,
					undoLabel: `Jump to ${displayDate}`
				});
			}
		} catch (e) {
			if (jumpAbortController !== controller || controller.signal.aborted) return;
			filters.jumpError =
				e instanceof MiruApiError
					? e.detail
					: 'Couldn’t jump to that date. Try selecting it again.';
		} finally {
			if (jumpAbortController === controller) {
				jumpAbortController = null;
				filters.jumpingToDate = false;
			}
		}
	}
</script>

<svelte:head>
	<title>Playback History · Miru</title>
</svelte:head>

<div class="flex flex-col gap-5 pb-16 md:pb-14">
	<PageHeader
		title="Playback History"
		subtitle={authStore.isAdmin
			? 'Playback log and activity analytics across all users'
			: 'Your watch history and playback analytics'}
		actionsClass="w-full md:ml-auto md:w-auto md:justify-end"
	>
		{#snippet actions()}
			{#if !authStore.isUnlinkedUser}
				<ServerFilterBar
					selectedServerId={filters.selectedServerId}
					onchange={(serverId) => filters.setServerId(serverId)}
					align="end"
					class="w-full md:w-auto md:self-center"
				/>
			{/if}
		{/snippet}
	</PageHeader>

	{#if authStore.isUnlinkedUser}
		<UnlinkedUserEmptyState context="playback history" />
	{:else}
		<div class="flex flex-wrap items-center justify-between gap-2">
			<SegmentedControl
				role="tablist"
				idPrefix="history-view"
				label="History views"
				options={VIEW_TABS}
				value={filters.activeTab}
				onchange={(next) => {
					if (next !== filters.activeTab) animateTabPanel = true;
					filters.setTab(next);
				}}
				mobileTouchTarget
				fullWidth={isMobile.current}
				testId="history-view-tabs"
			/>
		</div>

		{#if filters.activeTab === 'log'}
			<div
				role="tabpanel"
				id="history-view-panel-log"
				aria-labelledby="history-view-tab-log"
				class={cn(animateTabPanel && 'animate-panel-in')}
			>
				<HistoryPlayLog
					{filters}
					{searchContext}
					{users}
					{availablePlayers}
					{availablePlatforms}
					unrecognizedSearchTokens={liveSearchParsed.unrecognizedTokens}
					{items}
					{totalCount}
					{totalPages}
					{hasLoaded}
					{loading}
					{refreshing}
					{error}
					{maxJumpDate}
					onJumpDateOpen={() => {
						jumpDateClockTick += 1;
					}}
					onJumpDateChange={(next) => void jumpToDate(next)}
					onGoToPage={goToPage}
					onPageSizeChange={handlePageSizeChange}
					onRetry={() => {
						if (filters.jumpError && filters.jumpDate) {
							void jumpToDate(filters.jumpDate);
						} else {
							void historyLogQuery.refetch();
						}
					}}
					onFilterDetailCause={(cause) =>
						filters.applyTranscodeCauseDrilldown({
							transcodeCause: cause,
							scope: VIDEO_ONLY_CAUSES.has(cause) ? 'video_transcode' : 'all_conversions'
						})
					}
					bind:sectionEl={playbackLogEl}
					bind:paginationFooterEl
				/>
			</div>
		{:else}
			<div
				role="tabpanel"
				id="history-view-panel-analytics"
				aria-labelledby="history-view-tab-analytics"
				class={cn(animateTabPanel && 'animate-panel-in')}
			>
				<HistoryAnalyticsSection
					selectedServerId={filters.selectedServerId}
					overviewRange={filters.overviewRange}
					onOverviewRangeChange={(next) => filters.setOverviewRange(next)}
					heatmapRange={filters.heatmapRange}
					onHeatmapRangeChange={(next) => filters.setHeatmapRange(next)}
					transcodeCausesScope={adminTranscodeCausesScope}
					userPickedTranscodeScope={adminUserPickedTranscodeScope}
					onTranscodeCausesScopeChange={(next, userPicked) => {
						adminTranscodeCausesScope = next;
						adminUserPickedTranscodeScope = userPicked;
					}}
					showTranscodeCauses={authStore.isAdmin}
					activeTranscodeFilter={filters.activeTranscodeFilter}
					activeDecisionFilter={filters.activeDecisionFilter}
					onInspectDay={(window) => filters.applyWindowDrilldown(window, 'selected day')}
					onInspectPlayer={(target) => filters.applyPlayerDrilldown(target)}
					onInspectPlatform={(target) => filters.applyPlatformDrilldown(target)}
					onInspectHour={(window) => filters.applyWindowDrilldown(window, 'selected hour')}
					onInspectTranscodeCause={(target) => filters.applyTranscodeCauseDrilldown(target)}
					onInspectTranscodeDecision={(target) => filters.applyTranscodeDecisionDrilldown(target)}
					onInspectChannel={(channel, range) => filters.applyChannelDrilldown(channel, range)}
				>
					{#snippet afterClients()}
						{#if !authStore.isAdmin}
							<section
								aria-label="Transcode diagnostics"
								data-testid="viewer-transcode-causes-disclosure"
								class="flex flex-col gap-3"
							>
								<button
									type="button"
									aria-expanded={viewerCausesOpen}
									onclick={() => (viewerCausesOpen = !viewerCausesOpen)}
									class="flex min-h-11 w-full cursor-pointer items-center justify-between gap-3 rounded-xl border border-input-border bg-surface px-4 py-3 text-left transition-colors hover:border-border-strong hover:bg-elevated/45 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
								>
									<div class="min-w-0">
										<span class="block font-heading text-sm font-semibold text-fg-primary">
											Transcode Root Causes
										</span>
										<span class="block text-xs text-fg-muted">
											Technical stream conversion breakdown for your plays ({filters.overviewRange})
										</span>
									</div>
									<ChevronDown
										aria-hidden="true"
										class={cn(
											'h-4 w-4 shrink-0 text-fg-muted transition-transform duration-200 ease-[var(--ease-out-quart)] motion-reduce:transition-none',
											viewerCausesOpen && 'rotate-180'
										)}
									/>
								</button>

								{#if viewerCausesOpen}
									<div transition:modalBanner={{ duration: 220, slideY: 4 }}>
										<TranscodeCausesPanel
											stats={awaitingViewerAutoSwitch ? null : (viewerTranscodeCausesQuery.data ?? null)}
											scope={awaitingViewerAutoSwitch ? 'all_conversions' : viewerCausesScope}
											metric={preferencesStore.prefs.analyticsMetric}
											loading={(viewerTranscodeCausesQuery.loading && !viewerTranscodeCausesQuery.data) || awaitingViewerAutoSwitch}
											refreshing={viewerTranscodeCausesQuery.refreshing}
											error={viewerTranscodeCausesQuery.error}
											onRetry={() => void viewerTranscodeCausesQuery.refetch()}
											activeFilter={filters.activeTranscodeFilter}
											activeDecisionFilter={filters.activeDecisionFilter}
											onchangeScope={(next) => {
												viewerCausesUserPickedScope = true;
												viewerCausesScope = next;
											}}
											onInspectCause={(target) => filters.applyTranscodeCauseDrilldown(target)}
											onInspectDecision={(target) => filters.applyTranscodeDecisionDrilldown(target)}
										/>
									</div>
								{/if}
							</section>
						{/if}
					{/snippet}
				</HistoryAnalyticsSection>
			</div>
		{/if}
	{/if}
</div>
