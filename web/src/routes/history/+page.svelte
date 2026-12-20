<script lang="ts">
	import { onDestroy, onMount, tick } from 'svelte';
	import { replaceState } from '$app/navigation';
	import { page } from '$app/state';
	import ArrowDown from '@lucide/svelte/icons/arrow-down';
	import ArrowUp from '@lucide/svelte/icons/arrow-up';
	import ArrowUpDown from '@lucide/svelte/icons/arrow-up-down';
	import ChevronLeft from '@lucide/svelte/icons/chevron-left';
	import ChevronRight from '@lucide/svelte/icons/chevron-right';
	import X from '@lucide/svelte/icons/x';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type {
		HeatmapRange,
		HistoryDetailResponse,
		HistoryFilterOptionsResponse,
		HistoryItemDto,
		StatsRange,
		TranscodeCauseCode,
		UserSummaryDto
	} from '$api/types';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import PageHeader from '$components/ui/PageHeader.svelte';
	import EmptyState from '$components/ui/EmptyState.svelte';
	import Timestamp from '$components/ui/Timestamp.svelte';
	import PlayRow from '$components/miru/PlayRow.svelte';
	import Button, { buttonVariants } from '$components/ui/Button.svelte';
	import Sheet from '$components/ui/Sheet.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import PlayDetailContent from '$components/miru/PlayDetailContent.svelte';
	import HistoryAnalyticsSection from '$components/miru/HistoryAnalyticsSection.svelte';
	import PlaybackLogFilterBar, {
		isCauseCompatibleWithDecisions,
		VIDEO_ONLY_CAUSES,
		type PlaybackLogRangePreset,
		type SortDirection,
		type SortField
	} from '$components/miru/PlaybackLogFilterBar.svelte';
	import {
		extractHistorySearchTokens,
		type DecisionValue,
		type MediaTypeValue
	} from '$lib/historySearchShorthand';
	import type {
		TranscodeCauseDrilldown,
		TranscodeDecisionDrilldown
	} from '$components/miru/TranscodeCausesPanel.svelte';
	import ServerBadge from '$components/miru/ServerBadge.svelte';
	import ServerFilterBar from '$components/miru/ServerFilterBar.svelte';
	import UnlinkedUserEmptyState from '$components/miru/UnlinkedUserEmptyState.svelte';
	import { authStore } from '$stores/auth.svelte';
	import { preferencesStore } from '$stores/preferences.svelte';
	import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
	import { serversStore } from '$stores/servers.svelte';
	import { quickScrollToElement } from '$lib/motion';
	import { createMiruQuery, queryKeys } from '$lib/query/createMiruQuery.svelte';
	import { ROUTE_CACHE_TTL_MS } from '$lib/routeCache';
	import { useMediaQuery } from '$lib/viewport';
	import {
		buildPaginationItems,
		cn,
		formatCalendarDate,
		formatCount,
		formatDateTime,
		formatDurationSec,
		formatHourRange,
		formatIsoDateInTimeZone,
		formatMediaTitle,
		formatTimeZoneShortLabel,
		formatTranscodeCauseLabel,
		getDecisionMeta,
		getZonedDateTimeParts,
		mediaUserLabel,
		TRANSCODE_CAUSE_LABELS,
		zonedDateBoundsMs
	} from '$lib/utils';

	const RANGE_PRESET_DAYS: Record<Exclude<PlaybackLogRangePreset, 'all' | 'custom'>, number> = {
		'7d': 7,
		'30d': 30,
		'90d': 90,
		'365d': 365
	};

	const COLUMNS: ReadonlyArray<{
		label: string;
		sort?: SortField;
		alignRight?: boolean;
		srOnly?: boolean;
	}> = [
		{ label: 'When', sort: 'stopped_at' },
		{ label: 'User' },
		{ label: 'Media', sort: 'title' },
		{ label: 'Player' },
		{ label: 'Decision' },
		{ label: 'Duration', sort: 'watched_duration', alignRight: true },
		{ label: 'Done', sort: 'completion_percent', alignRight: true },
		{ label: 'Details', alignRight: true, srOnly: true }
	];

	const visibleColumns = $derived(
		authStore.isAdmin ? COLUMNS : COLUMNS.filter((column) => column.label !== 'User')
	);

	/** The direction a column starts with: newest, longest or most complete first, but titles from A to Z. */
	const INITIAL_SORT_DIR: Record<SortField, SortDirection> = {
		stopped_at: 'desc',
		title: 'asc',
		watched_duration: 'desc',
		completion_percent: 'desc'
	};

	interface HistoryLogSnapshot {
		items: HistoryItemDto[];
		totalCount: number;
		totalPages: number;
		nextCursor?: string | null;
	}

	const SEARCH_DEBOUNCE_MS = 500;
	const VALID_MEDIA_TYPES = new Set<MediaTypeValue>(['movie', 'episode', 'track', 'clip', 'live_tv']);
	const VALID_DECISIONS = new Set<DecisionValue>([
		'direct_play',
		'direct_stream',
		'audio_transcode',
		'transcode',
		'hw_transcode',
		'sw_transcode'
	]);
	const VALID_LOG_RANGE_PRESETS = new Set<Exclude<PlaybackLogRangePreset, 'all' | 'custom'>>([
		'7d',
		'30d',
		'90d',
		'365d'
	]);
	const VALID_SORT_FIELDS = new Set<SortField>([
		'stopped_at',
		'title',
		'watched_duration',
		'completion_percent'
	]);
	const VALID_SORT_DIRS = new Set<SortDirection>(['asc', 'desc']);
	const VALID_OVERVIEW_RANGES = new Set<StatsRange>(['7d', '30d', '90d']);
	const VALID_HEATMAP_RANGES = new Set<HeatmapRange>(['7d', '30d']);
	const MANAGED_URL_PARAMS = [
		'q',
		'serverId',
		'userId',
		'mediaType',
		'decision',
		'transcodeCause',
		'player',
		'platform',
		'range',
		'from',
		'to',
		'sortBy',
		'sortDir',
		'page',
		'overviewRange',
		'heatmapRange'
	] as const;

	function normalizeOverviewRange(r: StatsRange): StatsRange {
		return r === 'all' ? '30d' : r;
	}

	function canonicalizeSearchParams(params: Pick<URLSearchParams, 'entries'>): string {
		const grouped = new Map<string, string[]>();
		for (const [key, value] of params.entries()) {
			const list = grouped.get(key);
			if (list) {
				list.push(value);
			} else {
				grouped.set(key, [value]);
			}
		}
		return [...grouped.keys()]
			.sort()
			.map((key) => `${key}=${grouped.get(key)!.join('\u0000')}`)
			.join('&');
	}

	function toQueryParam<T extends string>(values: ReadonlyArray<T>): T | T[] | undefined {
		if (values.length === 0) return undefined;
		return values.length === 1 ? values[0] : [...values];
	}

	function mergeUnique<T extends string>(
		current: ReadonlyArray<T>,
		added: ReadonlyArray<T>,
		caseInsensitive = false
	): T[] {
		const next = [...current];
		for (const item of added) {
			const trimmed = item.trim() as T;
			if (!trimmed) continue;
			const exists = caseInsensitive
				? next.some((existing) => existing.toLowerCase() === trimmed.toLowerCase())
				: next.includes(trimmed);
			if (!exists) next.push(trimmed);
		}
		return next;
	}

	function normalizeDistinctStrings(
		values: ReadonlyArray<string>,
		caseInsensitive = false
	): string[] {
		return mergeUnique([], values, caseInsensitive);
	}

	let pageNum = $state(1);
	let pageSize = $state(25);
	let jumpError = $state<string | null>(null);

	let lastDefaultOverviewRange = normalizeOverviewRange(preferencesStore.prefs.defaultStatsRange);
	let overviewRange = $state<StatsRange>(lastDefaultOverviewRange);
	let heatmapRange = $state<HeatmapRange>('7d');

	const defaultOverviewRange = $derived(normalizeOverviewRange(preferencesStore.prefs.defaultStatsRange));

	$effect(() => {
		const nextDefault = defaultOverviewRange;
		if (nextDefault !== lastDefaultOverviewRange) {
			lastDefaultOverviewRange = nextDefault;
			overviewRange = nextDefault;
		}
	});

	let searchInput = $state('');
	let q = $state('');
	let selectedServerId = $state<string | null>(null);
	let userIds = $state<string[]>([]);
	let mediaTypes = $state<MediaTypeValue[]>([]);
	let decisions = $state<DecisionValue[]>([]);
	// Plays stopped within these inclusive ISO-8601 bounds, e.g. a range preset, analytics drill-down, or heatmap hour
	let rangePreset = $state<PlaybackLogRangePreset>('all');
	let fromIso = $state<string | null>(null);
	let toIso = $state<string | null>(null);
	let transcodeCauses = $state<TranscodeCauseCode[]>([]);
	let playerFilters = $state<string[]>([]);
	let platformFilters = $state<string[]>([]);
	let sortBy = $state<SortField>('stopped_at');
	let sortDir = $state<SortDirection>('desc');
	let pageJumpInput = $state<string | number>('1');
	let jumpDate = $state('');
	let maxJumpDate = $state(formatLocalIsoDate());
	let jumpingToDate = $state(false);
	let jumpStatus = $state<string | null>(null);
	let playbackLogEl: HTMLElement | undefined = $state();

	$effect(() => {
		void preferencesStore.prefs.timeZone;
		maxJumpDate = formatLocalIsoDate();
	});

	// Detail drawer / mobile bottom sheet
	let selectedId = $state<string | null>(null);
	let detailOpen = $state(false);

	let debounceTimer: ReturnType<typeof setTimeout> | null = null;
	let cancelPlaybackLogScroll: (() => void) | null = null;
	let jumpAbortController: AbortController | null = null;
	const SCROLL_AFTER_FILTER_MAX_WAIT_MS = 350;
	let pendingScrollToLog = $state(false);
	let pendingScrollFallbackTimer: ReturnType<typeof setTimeout> | null = null;
	let removePendingScrollCancelListeners: (() => void) | null = null;

	function abortJumpRequest() {
		if (jumpAbortController) {
			jumpAbortController.abort();
			jumpAbortController = null;
		}
	}

	function clearPendingScrollToLog() {
		pendingScrollToLog = false;
		if (pendingScrollFallbackTimer !== null) {
			clearTimeout(pendingScrollFallbackTimer);
			pendingScrollFallbackTimer = null;
		}
		removePendingScrollCancelListeners?.();
		removePendingScrollCancelListeners = null;
	}

	function scrollToPlaybackLog() {
		clearPendingScrollToLog();
		cancelPlaybackLogScroll?.();
		cancelPlaybackLogScroll = quickScrollToElement(playbackLogEl, { duration: 320 });
	}

	/**
	 * Waits for the filter-driven playback log query to settle and render its updated row count
	 * before scrolling, preventing the viewport from overshooting the pre-filter table height
	 * and snapping back when filtered results shrink the document.
	 */
	function scrollToPlaybackLogAfterFilter() {
		clearPendingScrollToLog();
		pendingScrollToLog = true;
		if (typeof window !== 'undefined') {
			const cancelOnUserScroll = () => clearPendingScrollToLog();
			window.addEventListener('wheel', cancelOnUserScroll, { passive: true, once: true });
			window.addEventListener('touchstart', cancelOnUserScroll, { passive: true, once: true });
			removePendingScrollCancelListeners = () => {
				window.removeEventListener('wheel', cancelOnUserScroll);
				window.removeEventListener('touchstart', cancelOnUserScroll);
			};
		}
		void tick().then(() => {
			if (!pendingScrollToLog) return;
			if (!historyLogQuery.fetching) {
				scrollToPlaybackLog();
				return;
			}
			pendingScrollFallbackTimer = setTimeout(() => {
				if (pendingScrollToLog) scrollToPlaybackLog();
			}, SCROLL_AFTER_FILTER_MAX_WAIT_MS);
		});
	}

	function handlePlaybackLogJump(event: MouseEvent) {
		if (event.button !== 0 || event.metaKey || event.ctrlKey || event.shiftKey || event.altKey) return;
		event.preventDefault();
		const nextUrl = new URL(page.url.href);
		nextUrl.hash = '#playback-log';
		const targetPath = `${nextUrl.pathname}${nextUrl.search}${nextUrl.hash}`;
		void Promise.resolve(replaceState(targetPath, page.state ?? {})).catch(() => {});
		scrollToPlaybackLog();
	}

	onDestroy(() => {
		abortJumpRequest();
		if (debounceTimer) clearTimeout(debounceTimer);
		clearPendingScrollToLog();
		cancelPlaybackLogScroll?.();
		cancelPlaybackLogScroll = null;
	});

	function reconcileDecisionsForCauses(
		nextCauses: ReadonlyArray<TranscodeCauseCode>,
		currentDecisions: ReadonlyArray<DecisionValue>
	): DecisionValue[] {
		if (nextCauses.length === 0 || currentDecisions.length === 0) {
			return [...currentDecisions];
		}
		const allCompatible = nextCauses.every((cause) =>
			isCauseCompatibleWithDecisions(cause, currentDecisions)
		);
		if (allCompatible) return [...currentDecisions];
		const withoutDirectPlay = currentDecisions.filter((d) => d !== 'direct_play');
		if (
			withoutDirectPlay.length > 0 &&
			nextCauses.every((cause) => isCauseCompatibleWithDecisions(cause, withoutDirectPlay))
		) {
			return withoutDirectPlay;
		}
		if (nextCauses.some((cause) => VIDEO_ONLY_CAUSES.has(cause))) {
			return mergeUnique(withoutDirectPlay, ['transcode']);
		}
		return [];
	}

	function applySearchShorthand(raw: string, mode: 'typing' | 'commit'): boolean {
		const parsed = extractHistorySearchTokens(raw, {
			mode,
			allowUserFilter: authStore.isAdmin,
			users,
			availablePlayers,
			availablePlatforms
		});
		if (!parsed.hasPromotion) return false;

		if (debounceTimer) {
			clearTimeout(debounceTimer);
			debounceTimer = null;
		}
		const { promoted } = parsed;
		if (promoted.userIds.length > 0) {
			userIds = mergeUnique(userIds, promoted.userIds);
		}
		if (promoted.mediaTypes.length > 0) {
			mediaTypes = mergeUnique(mediaTypes, promoted.mediaTypes);
		}
		let nextDecisions = decisions;
		if (promoted.decisions.length > 0) {
			nextDecisions = mergeUnique(decisions, promoted.decisions);
		}
		let nextCauses = transcodeCauses;
		if (promoted.transcodeCauses.length > 0) {
			nextCauses = mergeUnique(transcodeCauses, promoted.transcodeCauses);
			nextDecisions = reconcileDecisionsForCauses(nextCauses, nextDecisions);
		} else if (promoted.decisions.length > 0) {
			nextCauses = nextCauses.filter((cause) =>
				isCauseCompatibleWithDecisions(cause, nextDecisions)
			);
		}
		decisions = nextDecisions;
		transcodeCauses = nextCauses;
		if (promoted.players.length > 0) {
			playerFilters = mergeUnique(playerFilters, promoted.players, true);
		}
		if (promoted.platforms.length > 0) {
			platformFilters = mergeUnique(platformFilters, promoted.platforms, true);
		}
		searchInput = parsed.remainingText;
		q = parsed.remainingText.trim();
		jumpStatus = null;
		pageNum = 1;
		return true;
	}

	function onSearchInput(val: string) {
		if (applySearchShorthand(val, 'typing')) return;
		searchInput = val;
		jumpStatus = null;
		if (debounceTimer) clearTimeout(debounceTimer);
		debounceTimer = setTimeout(() => {
			q = val.trim();
			pageNum = 1;
		}, SEARCH_DEBOUNCE_MS);
	}

	function onSearchCommit() {
		if (debounceTimer) {
			clearTimeout(debounceTimer);
			debounceTimer = null;
		}
		if (applySearchShorthand(searchInput, 'commit')) return;
		q = searchInput.trim();
		jumpStatus = null;
		pageNum = 1;
	}

	function sortByField(field: SortField) {
		if (sortBy === field) {
			sortDir = sortDir === 'desc' ? 'asc' : 'desc';
		} else {
			sortBy = field;
			sortDir = INITIAL_SORT_DIR[field];
		}
		jumpStatus = null;
		pageNum = 1;
	}

	function clearSearch() {
		if (debounceTimer) clearTimeout(debounceTimer);
		searchInput = '';
		q = '';
		jumpStatus = null;
		pageNum = 1;
	}

	function clearFilters() {
		if (debounceTimer) clearTimeout(debounceTimer);
		abortJumpRequest();
		jumpingToDate = false;
		searchInput = '';
		q = '';
		userIds = [];
		mediaTypes = [];
		decisions = [];
		rangePreset = 'all';
		fromIso = null;
		toIso = null;
		transcodeCauses = [];
		playerFilters = [];
		platformFilters = [];
		jumpDate = '';
		jumpStatus = null;
		jumpError = null;
		pageNum = 1;
	}

	function clearServerScope() {
		selectedServerId = null;
		userIds = [];
		jumpStatus = null;
		pageNum = 1;
	}

	function onRangeChange(preset: Exclude<PlaybackLogRangePreset, 'custom'>) {
		abortJumpRequest();
		jumpingToDate = false;
		jumpDate = '';
		jumpStatus = null;
		jumpError = null;
		rangePreset = preset;
		if (preset === 'all') {
			fromIso = null;
			toIso = null;
		} else {
			const days = RANGE_PRESET_DAYS[preset];
			fromIso = new Date(Date.now() - days * 86_400_000).toISOString();
			toIso = null;
		}
		pageNum = 1;
	}

	function clearTimeWindow() {
		rangePreset = 'all';
		fromIso = null;
		toIso = null;
		jumpStatus = null;
		pageNum = 1;
	}

	function onDecisionsChange(next: DecisionValue[]) {
		decisions = [...next];
		transcodeCauses = transcodeCauses.filter((cause) =>
			isCauseCompatibleWithDecisions(cause, next)
		);
		jumpStatus = null;
		pageNum = 1;
	}

	function onTranscodeCausesChange(next: TranscodeCauseCode[]) {
		transcodeCauses = [...next];
		if (next.length > 0) {
			decisions = reconcileDecisionsForCauses(next, decisions);
		}
		jumpStatus = null;
		pageNum = 1;
	}

	function onPlayersChange(next: string[]) {
		playerFilters = normalizeDistinctStrings(next, true);
		jumpStatus = null;
		pageNum = 1;
	}

	function onPlatformsChange(next: string[]) {
		platformFilters = normalizeDistinctStrings(next, true);
		jumpStatus = null;
		pageNum = 1;
	}

	function applyTranscodeCauseDrilldown(target: TranscodeCauseDrilldown) {
		if (debounceTimer) clearTimeout(debounceTimer);
		abortJumpRequest();
		jumpingToDate = false;
		searchInput = '';
		q = '';
		userIds = [];
		mediaTypes = [];
		jumpDate = '';
		jumpStatus = null;
		jumpError = null;

		decisions = target.scope === 'video_transcode' ? ['transcode'] : [];
		transcodeCauses = [target.transcodeCause];

		const nextPlayer = target.player?.trim() || null;
		const rawPlatform = target.platform?.trim() || null;
		playerFilters = nextPlayer ? [nextPlayer] : [];
		platformFilters =
			rawPlatform && (!nextPlayer || rawPlatform.toLowerCase() !== nextPlayer.toLowerCase())
				? [rawPlatform]
				: [];

		fromIso = target.fromMs != null ? new Date(target.fromMs).toISOString() : null;
		toIso = null;
		if (target.fromMs != null && target.range && target.range !== 'all' && target.range !== '1d') {
			rangePreset = target.range;
		} else if (target.fromMs != null) {
			rangePreset = 'custom';
		} else {
			rangePreset = 'all';
		}

		pageNum = 1;
		scrollToPlaybackLogAfterFilter();
	}

	function applyTranscodeDecisionDrilldown(target: TranscodeDecisionDrilldown) {
		if (debounceTimer) clearTimeout(debounceTimer);
		abortJumpRequest();
		jumpingToDate = false;
		searchInput = '';
		q = '';
		userIds = [];
		mediaTypes = [];
		decisions = [target.decision];
		transcodeCauses = [];
		playerFilters = [];
		platformFilters = [];
		jumpDate = '';
		jumpStatus = null;
		jumpError = null;

		fromIso = target.fromMs != null ? new Date(target.fromMs).toISOString() : null;
		toIso = null;
		if (target.fromMs != null && target.range && target.range !== 'all' && target.range !== '1d') {
			rangePreset = target.range;
		} else if (target.fromMs != null) {
			rangePreset = 'custom';
		} else {
			rangePreset = 'all';
		}

		pageNum = 1;
		scrollToPlaybackLogAfterFilter();
	}

	function applyHeatmapWindow(window: { from: string; to: string }) {
		if (debounceTimer) clearTimeout(debounceTimer);
		abortJumpRequest();
		jumpingToDate = false;
		searchInput = '';
		q = '';
		userIds = [];
		mediaTypes = [];
		decisions = [];
		transcodeCauses = [];
		playerFilters = [];
		platformFilters = [];
		jumpDate = '';
		jumpStatus = null;
		jumpError = null;
		rangePreset = 'custom';
		fromIso = window.from;
		toIso = window.to;
		pageNum = 1;
		scrollToPlaybackLogAfterFilter();
	}

	function goToPage(target: number) {
		if (totalPages <= 0) return;
		const clamped = Math.min(Math.max(1, Math.floor(target)), totalPages);
		pageNum = clamped;
		pageJumpInput = String(clamped);
		jumpStatus = null;
	}

	function submitPageJump(event: SubmitEvent) {
		event.preventDefault();
		const parsed = Number.parseInt(String(pageJumpInput ?? '').trim(), 10);
		if (!Number.isFinite(parsed) || totalPages <= 0) {
			pageJumpInput = String(pageNum);
			return;
		}
		goToPage(parsed);
	}

	function isoParam(name: string): string | null {
		const raw = page.url.searchParams.get(name)?.trim();
		return raw && !Number.isNaN(Date.parse(raw)) ? raw : null;
	}

	function formatWindowInstant(iso: string): string {
		const ms = Date.parse(iso);
		const tzLabel = formatTimeZoneShortLabel(preferencesStore.prefs.timeZone, ms);
		return `${formatDateTime(ms, preferencesStore.prefs)} ${tzLabel}`;
	}

	/** One local hour (or 90m/2h DST fall-back overlap of the same local hour) reads as a date and hour slot; any other window as its two ends. */
	function formatTimeWindow(from: string | null, to: string | null): string {
		if (from && to) {
			const startMs = Date.parse(from);
			const endMs = Date.parse(to);
			const tz = preferencesStore.prefs.timeZone;
			const startParts = getZonedDateTimeParts(startMs, tz);
			const endParts = getZonedDateTimeParts(endMs, tz);
			const spanMs = endMs - startMs;
			const startSubMs = ((startMs % 1000) + 1000) % 1000;
			const isSingleLocalHour =
				startParts.minute === 0 &&
				startParts.second === 0 &&
				startSubMs === 0 &&
				(spanMs === 3_600_000 - 1 || spanMs === 5_400_000 - 1 || spanMs === 7_200_000 - 1) &&
				startParts.year === endParts.year &&
				startParts.month === endParts.month &&
				startParts.day === endParts.day &&
				startParts.hour === endParts.hour &&
				endParts.minute === 59 &&
				endParts.second === 59;
			if (isSingleLocalHour) {
				const isoDate = `${startParts.year}-${String(startParts.month).padStart(2, '0')}-${String(startParts.day).padStart(2, '0')}`;
				const date = formatCalendarDate(isoDate, preferencesStore.prefs.dateFormat);
				const hourSlot = formatHourRange(startParts.hour, startParts.hour, preferencesStore.prefs.timeFormat);
				const tzLabel = formatTimeZoneShortLabel(tz, startMs);
				return `${date} · ${hourSlot} ${tzLabel}`;
			}
			return `${formatWindowInstant(from)} – ${formatWindowInstant(to)}`;
		}
		if (from) return `since ${formatWindowInstant(from)}`;
		return to ? `until ${formatWindowInstant(to)}` : '';
	}

	function formatLocalIsoDate(date: Date = new Date()): string {
		return formatIsoDateInTimeZone(date.getTime(), preferencesStore.prefs.timeZone);
	}

	function parseLocalCalendarDate(dateStr: string): { startOfDayMs: number; endOfDayMs: number } | null {
		return zonedDateBoundsMs(dateStr, preferencesStore.prefs.timeZone);
	}

	async function jumpToDate(dateStr: string) {
		const trimmed = dateStr.trim();
		if (!trimmed) {
			jumpDate = '';
			abortJumpRequest();
			jumpingToDate = false;
			jumpStatus = null;
			jumpError = null;
			return;
		}
		const bounds = parseLocalCalendarDate(trimmed);
		if (!bounds) return;

		const today = formatLocalIsoDate();
		maxJumpDate = today;
		if (trimmed > today) {
			abortJumpRequest();
			jumpingToDate = false;
			jumpStatus = 'Select today or an earlier date';
			return;
		}

		if (liveSearchParsed.impossibleMatch) {
			jumpStatus = 'No matching plays to jump to';
			return;
		}
		jumpDate = dateStr;

		abortJumpRequest();
		const controller = new AbortController();
		jumpAbortController = controller;
		const targetSortDir: SortDirection = sortBy === 'stopped_at' ? sortDir : 'desc';
		const hadTimeWindow = Boolean(fromIso || toIso);
		const sharedFilters = {
			q: effectiveQ || undefined,
			serverId: selectedServerId || undefined,
			userId: authStore.isAdmin ? toQueryParam(effectiveUserIds) : undefined,
			mediaType: toQueryParam(effectiveMediaTypes),
			decision: toQueryParam(effectiveDecisions),
			transcodeCause: toQueryParam(effectiveTranscodeCauses),
			player: toQueryParam(effectivePlayers),
			platform: toQueryParam(effectivePlatforms)
		};

		jumpingToDate = true;
		jumpStatus = null;
		jumpError = null;
		try {
			const probeQuery =
				targetSortDir === 'desc'
					? { ...sharedFilters, from: new Date(bounds.endOfDayMs + 1).toISOString(), page: 1, pageSize: 1 }
					: { ...sharedFilters, to: new Date(bounds.startOfDayMs - 1).toISOString(), page: 1, pageSize: 1 };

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
			const knownTotalPages = overall
				? Math.ceil(overallTotal / pageSize)
				: totalPages;
			const countBefore = probe.totalCount ?? 0;
			const rawPage = Math.floor(countBefore / pageSize) + 1;
			const targetPage = knownTotalPages > 0 ? Math.min(Math.max(1, rawPage), knownTotalPages) : 1;

			rangePreset = 'all';
			fromIso = null;
			toIso = null;
			sortBy = 'stopped_at';
			sortDir = targetSortDir;
			pageNum = targetPage;
			pageJumpInput = String(targetPage);

			const displayDate = formatCalendarDate(trimmed, preferencesStore.prefs.dateFormat);
			if (knownTotalCount === 0) {
				jumpStatus = 'No matching plays to jump to';
			} else if (countBefore >= knownTotalCount) {
				jumpStatus =
					targetSortDir === 'desc'
						? `No plays on or before ${displayDate} — showing page ${targetPage}`
						: `No plays on or after ${displayDate} — showing page ${targetPage}`;
			} else {
				jumpStatus = `Jumped to page ${targetPage} for ${displayDate}`;
			}
		} catch (e) {
			if (jumpAbortController !== controller || controller.signal.aborted) return;
			jumpError = e instanceof MiruApiError ? e.detail : 'Couldn’t jump to that date. Try selecting it again.';
		} finally {
			if (jumpAbortController === controller) {
				jumpAbortController = null;
				jumpingToDate = false;
			}
		}
	}

	function openDetail(id: string) {
		selectedId = id;
		detailOpen = true;
	}

	/** The sheet closes first: its focus trap and dismiss handling do not work around a dialog on top of it. */
	async function openMediaFromDetail(
		ratingKey: string,
		meta?: {
			serverId?: string | null;
			mediaAvailable?: boolean | null;
			title?: string | null;
			serverName?: string | null;
		}
	) {
		detailOpen = false;
		await tick();
		const sid = meta?.serverId?.trim();
		void mediaDetailsModal.open(ratingKey, {
			...(sid ? { serverId: sid } : {}),
			mediaAvailable: meta?.mediaAvailable,
			title: meta?.title,
			serverName: meta?.serverName
		});
	}

	onMount(() => {
		const scrollIfHashMatches = () => {
			if (window.location.hash !== '#playback-log') return;
			void tick().then(() => {
				if (typeof requestAnimationFrame === 'function') {
					requestAnimationFrame(() => scrollToPlaybackLog());
				} else {
					scrollToPlaybackLog();
				}
			});
		};
		scrollIfHashMatches();
		window.addEventListener('hashchange', scrollIfHashMatches);
		return () => window.removeEventListener('hashchange', scrollIfHashMatches);
	});

	const isCompactLog = useMediaQuery('(max-width: 1279px)');

	let urlHydrated = false;
	let lastHydratedKey: string | null = null;
	let lastSyncedCanonical: string | null = null;

	function buildManagedSearchParams(baseSearch: string): URLSearchParams {
		const nextParams = new URLSearchParams(baseSearch);
		for (const key of MANAGED_URL_PARAMS) {
			nextParams.delete(key);
		}
		if (q) nextParams.set('q', q);
		if (selectedServerId) nextParams.set('serverId', selectedServerId);
		if (authStore.isAdmin) {
			for (const id of userIds) nextParams.append('userId', id);
		}
		for (const type of mediaTypes) nextParams.append('mediaType', type);
		for (const dec of decisions) nextParams.append('decision', dec);
		for (const cause of transcodeCauses) nextParams.append('transcodeCause', cause);
		for (const player of playerFilters) nextParams.append('player', player);
		for (const platform of platformFilters) nextParams.append('platform', platform);
		if (rangePreset !== 'all' && rangePreset !== 'custom') {
			nextParams.set('range', rangePreset);
		} else if (rangePreset === 'custom') {
			if (fromIso) nextParams.set('from', fromIso);
			if (toIso) nextParams.set('to', toIso);
		}
		if (sortBy !== 'stopped_at') {
			nextParams.set('sortBy', sortBy);
			nextParams.set('sortDir', sortDir);
		} else if (sortDir !== 'desc') {
			nextParams.set('sortDir', sortDir);
		}
		if (pageNum > 1) {
			nextParams.set('page', String(pageNum));
		}
		if (overviewRange !== defaultOverviewRange) {
			nextParams.set('overviewRange', overviewRange);
		}
		if (heatmapRange !== '7d') {
			nextParams.set('heatmapRange', heatmapRange);
		}
		return nextParams;
	}

	$effect(() => {
		const searchParams = page.url.searchParams;
		const incomingCanonical = canonicalizeSearchParams(searchParams);
		const isAdmin = authStore.isAdmin;
		const hydrationKey = `${incomingCanonical}|${isAdmin ? '1' : '0'}`;

		if (urlHydrated && (hydrationKey === lastHydratedKey || incomingCanonical === lastSyncedCanonical)) {
			lastHydratedKey = hydrationKey;
			return;
		}
		const isSubsequentNavigation = urlHydrated;
		urlHydrated = true;
		lastHydratedKey = hydrationKey;
		lastSyncedCanonical = incomingCanonical;

		let jumpToLog = false;

		const paramFrom = isoParam('from');
		const paramTo = isoParam('to');
		const rawRange = searchParams.get('range')?.trim().toLowerCase() ?? '';
		const paramRange = VALID_LOG_RANGE_PRESETS.has(
			rawRange as Exclude<PlaybackLogRangePreset, 'all' | 'custom'>
		)
			? (rawRange as Exclude<PlaybackLogRangePreset, 'all' | 'custom'>)
			: null;
		if (paramFrom || paramTo) {
			rangePreset = 'custom';
			fromIso = paramFrom;
			toIso = paramTo;
			jumpToLog = true;
		} else if (paramRange) {
			rangePreset = paramRange;
			fromIso = new Date(Date.now() - RANGE_PRESET_DAYS[paramRange] * 86_400_000).toISOString();
			toIso = null;
			jumpToLog = true;
		} else if (isSubsequentNavigation) {
			rangePreset = 'all';
			fromIso = null;
			toIso = null;
		}

		const paramQ = searchParams.get('q')?.trim() ?? '';
		if (paramQ) {
			searchInput = paramQ;
			q = paramQ;
			jumpToLog = true;
		} else if (isSubsequentNavigation) {
			searchInput = '';
			q = '';
		}

		const paramUserIds = normalizeDistinctStrings(searchParams.getAll('userId'));
		if (paramUserIds.length > 0 && isAdmin) {
			userIds = paramUserIds;
			jumpToLog = true;
		} else if (isSubsequentNavigation) {
			userIds = [];
		}

		const paramMediaTypes = normalizeDistinctStrings(
			searchParams.getAll('mediaType').map((v) => v.trim().toLowerCase())
		).filter((v): v is MediaTypeValue => VALID_MEDIA_TYPES.has(v as MediaTypeValue));
		if (paramMediaTypes.length > 0) {
			mediaTypes = paramMediaTypes;
			jumpToLog = true;
		} else if (isSubsequentNavigation) {
			mediaTypes = [];
		}

		const paramDecisions = normalizeDistinctStrings(
			searchParams.getAll('decision').map((v) => v.trim().toLowerCase())
		).filter((v): v is DecisionValue => VALID_DECISIONS.has(v as DecisionValue));
		let nextDecisions: DecisionValue[] = isSubsequentNavigation ? [] : decisions;
		if (paramDecisions.length > 0) {
			nextDecisions = paramDecisions;
			jumpToLog = true;
		}

		const paramCauses = normalizeDistinctStrings(
			searchParams.getAll('transcodeCause').map((v) => v.trim().toLowerCase())
		).filter((v): v is TranscodeCauseCode => v in TRANSCODE_CAUSE_LABELS);
		if (paramCauses.length > 0) {
			transcodeCauses = paramCauses;
			nextDecisions = reconcileDecisionsForCauses(paramCauses, nextDecisions);
			jumpToLog = true;
		} else {
			if (isSubsequentNavigation) {
				transcodeCauses = [];
			} else if (paramDecisions.length > 0) {
				transcodeCauses = transcodeCauses.filter((cause) =>
					isCauseCompatibleWithDecisions(cause, nextDecisions)
				);
			}
		}
		decisions = nextDecisions;

		const paramServerId = searchParams.get('serverId')?.trim() || null;
		if (paramServerId) {
			selectedServerId = paramServerId;
		} else if (isSubsequentNavigation) {
			selectedServerId = null;
		}

		const paramPlayers = normalizeDistinctStrings(searchParams.getAll('player'), true);
		if (paramPlayers.length > 0) {
			playerFilters = paramPlayers;
			jumpToLog = true;
		} else if (isSubsequentNavigation) {
			playerFilters = [];
		}

		const paramPlatforms = normalizeDistinctStrings(searchParams.getAll('platform'), true);
		if (paramPlatforms.length > 0) {
			platformFilters = paramPlatforms;
			jumpToLog = true;
		} else if (isSubsequentNavigation) {
			platformFilters = [];
		}

		const rawSortBy = searchParams.get('sortBy')?.trim().toLowerCase() ?? '';
		const parsedSortBy = VALID_SORT_FIELDS.has(rawSortBy as SortField)
			? (rawSortBy as SortField)
			: null;
		const rawSortDir = searchParams.get('sortDir')?.trim().toLowerCase() ?? '';
		const parsedSortDir = VALID_SORT_DIRS.has(rawSortDir as SortDirection)
			? (rawSortDir as SortDirection)
			: null;
		if (parsedSortBy) {
			sortBy = parsedSortBy;
			sortDir = parsedSortDir ?? INITIAL_SORT_DIR[parsedSortBy];
		} else if (parsedSortDir) {
			sortBy = 'stopped_at';
			sortDir = parsedSortDir;
		} else if (isSubsequentNavigation) {
			sortBy = 'stopped_at';
			sortDir = 'desc';
		}

		const rawPage = searchParams.get('page')?.trim() ?? '';
		const parsedPage = /^\d+$/.test(rawPage) ? Number.parseInt(rawPage, 10) : NaN;
		if (Number.isFinite(parsedPage) && parsedPage >= 1) {
			pageNum = parsedPage;
		} else {
			pageNum = 1;
		}

		const rawOverviewRange = searchParams.get('overviewRange')?.trim().toLowerCase() ?? '';
		if (VALID_OVERVIEW_RANGES.has(rawOverviewRange as StatsRange)) {
			overviewRange = rawOverviewRange as StatsRange;
		} else if (isSubsequentNavigation) {
			overviewRange = defaultOverviewRange;
		}

		const rawHeatmapRange = searchParams.get('heatmapRange')?.trim().toLowerCase() ?? '';
		if (VALID_HEATMAP_RANGES.has(rawHeatmapRange as HeatmapRange)) {
			heatmapRange = rawHeatmapRange as HeatmapRange;
		} else if (isSubsequentNavigation) {
			heatmapRange = '7d';
		}

		if (jumpToLog && playbackLogEl) {
			scrollToPlaybackLogAfterFilter();
		}
	});

	$effect(() => {
		if (!urlHydrated || authStore.loading) return;
		const nextParams = buildManagedSearchParams(page.url.search);
		const nextCanonical = canonicalizeSearchParams(nextParams);
		if (nextCanonical === lastSyncedCanonical) return;
		lastSyncedCanonical = nextCanonical;
		const qs = nextParams.toString();
		const targetPath = `${page.url.pathname}${qs ? `?${qs}` : ''}${page.url.hash}`;
		void Promise.resolve(replaceState(targetPath, page.state ?? {})).catch(() => {});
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
			paramServerId || (configured.length > 1 && plexServers.length === 1 ? plexServers[0].id : undefined);

		void mediaDetailsModal.open(paramMedia, targetServerId ? { serverId: targetServerId } : undefined);

		const nextUrl = new URL(page.url.href);
		nextUrl.searchParams.delete('media');
		const cleanedPath = `${nextUrl.pathname}${nextUrl.search}${nextUrl.hash}`;
		void Promise.resolve(replaceState(cleanedPath, page.state ?? {})).catch(() => {});
	});

	$effect(() => {
		if (selectedServerId && serversStore.loaded && !serversStore.byId(selectedServerId)) {
			selectedServerId = null;
			userIds = [];
			pageNum = 1;
		}
	});

	$effect(() => {
		pageJumpInput = String(pageNum);
	});

	const historyUsersQuery = createMiruQuery<UserSummaryDto[]>(() => {
		const sid = selectedServerId;
		return {
			key: queryKeys.historyUsers(sid),
			enabled: authStore.isAdmin && !authStore.isUnlinkedUser,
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
		const sid = selectedServerId;
		return {
			key: queryKeys.historyFilterOptions(sid),
			enabled: !authStore.isUnlinkedUser,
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

	const liveSearchParsed = $derived.by(() =>
		extractHistorySearchTokens(q, {
			mode: 'live',
			allowUserFilter: authStore.isAdmin,
			users,
			availablePlayers,
			availablePlatforms
		})
	);
	const effectiveQ = $derived(liveSearchParsed.remainingText.trim());
	const effectiveUserIds = $derived(
		authStore.isAdmin ? mergeUnique(userIds, liveSearchParsed.promoted.userIds) : []
	);
	const effectiveMediaTypes = $derived(
		mergeUnique(mediaTypes, liveSearchParsed.promoted.mediaTypes)
	);
	const effectiveDecisions = $derived(
		mergeUnique(decisions, liveSearchParsed.promoted.decisions)
	);
	const effectiveTranscodeCauses = $derived(
		mergeUnique(transcodeCauses, liveSearchParsed.promoted.transcodeCauses)
	);
	const effectivePlayers = $derived(
		mergeUnique(playerFilters, liveSearchParsed.promoted.players, true)
	);
	const effectivePlatforms = $derived(
		mergeUnique(platformFilters, liveSearchParsed.promoted.platforms, true)
	);

	const isDefaultLogQuery = $derived(
		!effectiveQ &&
			effectiveUserIds.length === 0 &&
			effectiveMediaTypes.length === 0 &&
			effectiveDecisions.length === 0 &&
			!fromIso &&
			!toIso &&
			effectiveTranscodeCauses.length === 0 &&
			effectivePlayers.length === 0 &&
			effectivePlatforms.length === 0 &&
			pageNum === 1 &&
			pageSize === 25 &&
			sortBy === 'stopped_at' &&
			sortDir === 'desc'
	);

	let cursorFilterSignature = '';
	const cursorByPage = new Map<number, string>();

	const historyLogQuery = createMiruQuery<HistoryLogSnapshot>(() => {
		const sid = selectedServerId;
		const isDefault = isDefaultLogQuery;
		const curUserIds = effectiveUserIds;
		const curQ = effectiveQ;
		const curMediaTypes = effectiveMediaTypes;
		const curDecisions = effectiveDecisions;
		const curFrom = fromIso;
		const curTo = toIso;
		const curCauses = effectiveTranscodeCauses;
		const curPlayers = effectivePlayers;
		const curPlatforms = effectivePlatforms;
		const curSortBy = sortBy;
		const curSortDir = sortDir;
		const curPage = pageNum;
		const curPageSize = pageSize;
		const filterSignature = `${sid ?? ''}|${curQ}|${curUserIds.join(',')}|${curMediaTypes.join(',')}|${curDecisions.join(',')}|${curFrom ?? ''}|${curTo ?? ''}|${curCauses.join(',')}|${curPlayers.join(',')}|${curPlatforms.join(',')}|${curSortBy}|${curSortDir}|${curPageSize}`;
		if (filterSignature !== cursorFilterSignature) {
			cursorFilterSignature = filterSignature;
			cursorByPage.clear();
		}
		const activeCursor = curSortBy === 'stopped_at' && curPage > 1 ? cursorByPage.get(curPage) : undefined;
		const key = isDefault
			? queryKeys.historyLog(sid)
			: queryKeys.historyLogFiltered(
					sid,
					`${curQ}|${curUserIds.join(',')}|${curMediaTypes.join(',')}|${curDecisions.join(',')}|${curFrom ?? ''}|${curTo ?? ''}|${curCauses.join(',')}|${curPlayers.join(',')}|${curPlatforms.join(',')}|${curSortBy}|${curSortDir}|${curPage}|${curPageSize}`
				);
		return {
			key,
			cache: isDefault,
			enabled: !authStore.isUnlinkedUser && !liveSearchParsed.impossibleMatch,
			keepPreviousData: true,
			fallbackError: 'Couldn’t load playback history.',
			fetcher: (signal) =>
				api
					.GET('/api/v1/history', {
						params: {
							query: {
								q: curQ || undefined,
								serverId: sid || undefined,
								userId: toQueryParam(curUserIds),
								mediaType: toQueryParam(curMediaTypes),
								decision: toQueryParam(curDecisions),
								from: curFrom || undefined,
								to: curTo || undefined,
								transcodeCause: toQueryParam(curCauses),
								player: toQueryParam(curPlayers),
								platform: toQueryParam(curPlatforms),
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
				jumpError = null;
				if (curSortBy === 'stopped_at' && filterSignature === cursorFilterSignature) {
					if (res.nextCursor) {
						cursorByPage.set(curPage + 1, res.nextCursor);
					} else {
						cursorByPage.delete(curPage + 1);
					}
				}
				if (res.totalPages > 0 && pageNum > res.totalPages) {
					pageNum = res.totalPages;
				}
			}
		};
	});

	$effect(() => {
		if (pendingScrollToLog && !historyLogQuery.fetching) {
			void tick().then(() => {
				if (pendingScrollToLog && !historyLogQuery.fetching) {
					scrollToPlaybackLog();
				}
			});
		}
	});

	const detailQuery = createMiruQuery<HistoryDetailResponse>(() => {
		const id = selectedId;
		return {
			key: detailOpen && id ? queryKeys.historyDetail(id) : null,
			enabled: detailOpen && id !== null,
			cache: false,
			keepPreviousData: false,
			fallbackError: 'Couldn’t load play details.',
			fetcher: (signal) =>
				api
					.GET('/api/v1/history/{id}', {
						params: { path: { id: id! } },
						signal
					})
					.then(unwrap)
		};
	});

	const items = $derived(liveSearchParsed.impossibleMatch ? [] : (historyLogQuery.data?.items ?? []));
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
		liveSearchParsed.impossibleMatch ? jumpError : (jumpError ?? historyLogQuery.error)
	);
	const customWindowLabel = $derived(
		rangePreset === 'custom' && (fromIso || toIso) ? formatTimeWindow(fromIso, toIso) : null
	);

	const detail = $derived(detailQuery.data);
	const detailLoading = $derived(detailQuery.loading);
	const detailError = $derived(detailQuery.error);

	// The text as typed, so that Reset is there before the search is applied and for blank searches too
	const hasActiveFilters = $derived(
		Boolean(
			searchInput ||
				q ||
				userIds.length > 0 ||
				mediaTypes.length > 0 ||
				decisions.length > 0 ||
				fromIso ||
				toIso ||
				transcodeCauses.length > 0 ||
				playerFilters.length > 0 ||
				platformFilters.length > 0
		)
	);
	const canClearFilters = $derived(hasActiveFilters || Boolean(jumpDate || jumpStatus));
	const activeServerLabel = $derived(
		selectedServerId ? (serversStore.byId(selectedServerId)?.name ?? selectedServerId) : null
	);
	const activeTranscodeFilter = $derived(
		transcodeCauses.length === 1
			? {
					transcodeCause: transcodeCauses[0],
					player: playerFilters.length === 1 ? playerFilters[0] : null,
					platform: platformFilters.length === 1 ? platformFilters[0] : null,
					decision: decisions.length === 1 ? decisions[0] : ''
				}
			: null
	);
	const activeDecisionFilter = $derived<'hw_transcode' | 'sw_transcode' | null>(
		transcodeCauses.length === 0 &&
			decisions.length === 1 &&
			(decisions[0] === 'hw_transcode' || decisions[0] === 'sw_transcode')
			? decisions[0]
			: null
	);
	const primaryUnrecognizedToken = $derived(liveSearchParsed.unrecognizedTokens[0] ?? null);
	const paginationItems = $derived(buildPaginationItems(pageNum, totalPages));
</script>

<svelte:head>
	<title>Playback History · Miru</title>
</svelte:head>

<div class="flex flex-col gap-5">
	<PageHeader
		title="Playback History"
		subtitle={authStore.isAdmin
			? 'Activity analytics and playback log across all users'
			: 'Your playback analytics and watch history'}
	>
		{#snippet actions()}
			{#if !authStore.isUnlinkedUser}
				<a
					href="#playback-log"
					onclick={handlePlaybackLogJump}
					class={buttonVariants({ variant: 'outline', size: 'sm' })}
				>
					<span>Playback Log</span>
					<ArrowDown class="h-3.5 w-3.5" aria-hidden="true" />
				</a>
			{/if}
		{/snippet}
	</PageHeader>

	{#if authStore.isUnlinkedUser}
		<UnlinkedUserEmptyState context="playback history" />
	{:else}
	<ServerFilterBar
		{selectedServerId}
		onchange={(serverId) => {
			selectedServerId = serverId;
			userIds = [];
			jumpStatus = null;
			pageNum = 1;
		}}
	/>

	<HistoryAnalyticsSection
		{selectedServerId}
		{overviewRange}
		onOverviewRangeChange={(next) => (overviewRange = next)}
		{heatmapRange}
		onHeatmapRangeChange={(next) => (heatmapRange = next)}
		{activeTranscodeFilter}
		{activeDecisionFilter}
		onInspectHour={applyHeatmapWindow}
		onInspectTranscodeCause={applyTranscodeCauseDrilldown}
		onInspectTranscodeDecision={applyTranscodeDecisionDrilldown}
	/>

	<section
		id="playback-log"
		bind:this={playbackLogEl}
		aria-label="Playback log"
		class="mt-2 flex scroll-mt-20 flex-col gap-4 border-t border-border pt-6 sm:pt-7 md:scroll-mt-4"
	>
		<div class="flex flex-wrap items-center justify-between gap-2">
			<div class="flex flex-wrap items-center gap-2">
				<h2 class="font-heading text-base font-semibold text-fg-primary">Playback Log</h2>
				{#if selectedServerId && activeServerLabel}
					<span
						data-testid="playback-log-server-scope"
						class="inline-flex h-7 items-center rounded-md border border-cyan/35 bg-cyan-soft/70 text-xs"
					>
						<span class="shrink-0 select-none pl-2.5 pr-1.5 font-medium text-fg-secondary">Server</span>
						<span aria-hidden="true" class="h-3.5 w-px shrink-0 bg-cyan/25"></span>
						<span class="max-w-44 truncate px-2 font-heading font-semibold text-cyan-hi">
							{activeServerLabel}
						</span>
						<span aria-hidden="true" class="h-3.5 w-px shrink-0 bg-cyan/25"></span>
						<button
							type="button"
							onclick={clearServerScope}
							aria-label={`Clear server filter (${activeServerLabel})`}
							title="Show all servers"
							class="inline-flex h-full w-7 shrink-0 cursor-pointer items-center justify-center rounded-r-[5px] text-cyan-hi/80 transition-colors hover:bg-cyan/20 hover:text-cyan-hi focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-focus-ring"
						>
							<X class="h-3 w-3" aria-hidden="true" />
						</button>
					</span>
				{/if}
			</div>
			{#if hasLoaded}
				<span data-testid="playback-log-count" class="font-mono text-xs text-fg-muted tabular-nums">
					{formatCount(totalCount, 'play', 'plays')}
				</span>
			{/if}
		</div>

	<PlaybackLogFilterBar
		{searchInput}
		{onSearchInput}
		{onSearchCommit}
		onClearSearch={clearSearch}
		{rangePreset}
		{customWindowLabel}
		{onRangeChange}
		onClearTimeWindow={clearTimeWindow}
		showUserFilter={authStore.isAdmin}
		{users}
		{userIds}
		onUsersChange={(next) => {
			userIds = [...next];
			jumpStatus = null;
			pageNum = 1;
		}}
		{mediaTypes}
		onMediaTypesChange={(next) => {
			mediaTypes = [...next];
			jumpStatus = null;
			pageNum = 1;
		}}
		{decisions}
		{onDecisionsChange}
		{transcodeCauses}
		{onTranscodeCausesChange}
		{availablePlayers}
		{playerFilters}
		{onPlayersChange}
		{availablePlatforms}
		{platformFilters}
		{onPlatformsChange}
		{jumpDate}
		{maxJumpDate}
		{jumpingToDate}
		onJumpDateOpen={() => (maxJumpDate = formatLocalIsoDate())}
		onJumpDateChange={(next) => void jumpToDate(next)}
		{sortBy}
		{sortDir}
		onSortChange={sortByField}
		{canClearFilters}
		onClearFilters={clearFilters}
		unrecognizedSearchTokens={liveSearchParsed.unrecognizedTokens}
	/>

	{#if jumpStatus}
		<p role="status" data-testid="history-jump-status" class="text-xs text-fg-muted">
			{jumpStatus}
		</p>
	{/if}

	{#if error}
		<div
			role="alert"
			class="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-danger/50 bg-danger-soft px-4 py-3 text-xs text-danger"
		>
			<span>{error}</span>
			<Button
				variant="outline"
				size="sm"
				onclick={() => {
					if (jumpError && jumpDate) {
						void jumpToDate(jumpDate);
					} else {
						void historyLogQuery.refetch();
					}
				}}
			>
				Retry
			</Button>
		</div>
	{/if}

	{#if !isCompactLog.current}
	<!-- DESKTOP TABLE (>= xl) -->
	<div
		class={cn(
			'overflow-hidden rounded-xl border border-border bg-surface shadow-xs transition-opacity duration-150 dark:shadow-none',
			refreshing && items.length > 0 && 'opacity-65'
		)}
	>
		<div class="relative overflow-x-auto">
			<table class="w-full border-collapse text-left">
				<thead>
					<tr class="border-b border-border bg-elevated font-heading text-xs font-semibold text-fg-muted">
						{#each visibleColumns as column (column.label)}
							{#if column.sort}
								{@const sort = column.sort}
								{@const active = sortBy === sort}
								<th
									aria-sort={active ? (sortDir === 'desc' ? 'descending' : 'ascending') : 'none'}
									class={cn('p-0', column.alignRight && 'text-right')}
								>
									<button
										type="button"
										onclick={() => sortByField(sort)}
										class={cn(
											'group inline-flex w-full cursor-pointer items-center gap-1 px-4 py-2.5 transition-colors hover:text-fg-primary focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-focus-ring',
											column.alignRight && 'justify-end',
											active && 'text-fg-primary'
										)}
									>
										{column.label}
										{#if !active}
											<ArrowUpDown class="h-3 w-3 opacity-50 transition-opacity group-hover:opacity-100" />
										{:else if sortDir === 'desc'}
											<ArrowDown class="h-3 w-3 text-fg-primary" />
										{:else}
											<ArrowUp class="h-3 w-3 text-fg-primary" />
										{/if}
									</button>
								</th>
							{:else if column.srOnly}
								<th class={cn('relative px-4 py-2.5', column.alignRight && 'text-right')}>
									<span class="sr-only">{column.label}</span>
								</th>
							{:else}
								<th class="px-4 py-2.5">{column.label}</th>
							{/if}
						{/each}
					</tr>
				</thead>
				<tbody aria-busy={loading && items.length === 0 ? 'true' : undefined} class="divide-y divide-border text-xs">
					{#if loading && items.length === 0}
						{#each [0, 1, 2, 3, 4] as idx (idx)}
							<tr>
								<td class="whitespace-nowrap px-4 py-3.5">
									{#if idx === 0}
										<span role="status" class="sr-only">Loading playback history…</span>
									{/if}
									<Skeleton class="h-3.5 w-24" />
								</td>
								{#if authStore.isAdmin}
									<td class="whitespace-nowrap px-4 py-3.5">
										<Skeleton class="h-3.5 w-20" />
									</td>
								{/if}
								<td class="px-4 py-3.5">
									<div class="flex flex-col gap-1.5">
										<Skeleton class={cn('h-3.5', idx % 2 === 0 ? 'w-44' : 'w-36')} />
										<Skeleton tone="muted" class={cn('h-3', idx % 2 === 0 ? 'w-28' : 'w-32')} />
									</div>
								</td>
								<td class="whitespace-nowrap px-4 py-3.5">
									<Skeleton tone="muted" class="h-3.5 w-24" />
								</td>
								<td class="whitespace-nowrap px-4 py-3.5">
									<Skeleton rounded="full" class="h-5 w-24" />
								</td>
								<td class="whitespace-nowrap px-4 py-3.5 text-right">
									<Skeleton inline tone="muted" class="h-3.5 w-12" />
								</td>
								<td class="whitespace-nowrap px-4 py-3.5 text-right">
									<Skeleton inline tone="muted" class="h-3.5 w-9" />
								</td>
								<td class="whitespace-nowrap px-4 py-3.5 text-right">
									<Skeleton inline tone="muted" class="h-3.5 w-11" />
								</td>
							</tr>
						{/each}
					{:else if !error && items.length === 0}
						<tr>
							<td colspan={visibleColumns.length}>
								{#if primaryUnrecognizedToken}
									<EmptyState
										compact
										title="Unrecognized search filter"
										description={`${primaryUnrecognizedToken.token} didn’t match any known value. ${primaryUnrecognizedToken.hint}.`}
										action={{ label: 'Clear search', onclick: clearSearch }}
										class="py-12"
									/>
								{:else if hasActiveFilters}
									<EmptyState
										compact
										title="No plays match these filters"
										description="Try widening the time range or removing a filter above."
										action={{ label: 'Clear filters', onclick: clearFilters }}
										class="py-12"
									/>
								{:else if selectedServerId && activeServerLabel}
									<EmptyState
										compact
										title={`No playback history for ${activeServerLabel}`}
										description="Completed playback sessions on this server appear here automatically."
										action={{ label: 'Show all servers', onclick: clearServerScope }}
										class="py-12"
									/>
								{:else}
									<EmptyState compact title="No playback history yet" description="Completed playback sessions appear here automatically." class="py-12" />
								{/if}
							</td>
						</tr>
					{:else}
						{#each items as item (item.id)}
							{@const titles = formatMediaTitle(item)}
							{@const dec = getDecisionMeta(item.streamDecision, item.hwTranscode, {
								videoDecision: item.videoDecision,
								audioDecision: item.audioDecision,
								mediaType: item.mediaType
							})}
							{@const userLabel = mediaUserLabel(item.displayName || item.username || item.userId, item.userDeactivated)}
							{@const playerLabel = item.playerName || item.playerProduct || item.playerPlatform || '—'}
							{@const selected = selectedId === item.id && detailOpen}
							<tr
								onclick={() => openDetail(item.id)}
								class={cn(
									'cursor-pointer transition-colors',
									selected ? 'bg-primary-soft/80' : 'hover:bg-elevated/70'
								)}
							>
								<td class="whitespace-nowrap px-4 py-3 font-mono text-xs text-fg-secondary tabular-nums">
									<Timestamp at={item.stoppedAtMs} />
								</td>
								{#if authStore.isAdmin}
									<td
										title={userLabel}
										class="max-w-[12.5rem] truncate whitespace-nowrap px-4 py-3 font-heading text-xs font-semibold text-fg-primary"
									>
										{userLabel}
									</td>
								{/if}
								<td class="max-w-[22rem] px-4 py-3">
									<button
										type="button"
										onclick={(e) => {
											e.stopPropagation();
											const sid = item.serverId?.trim();
											void mediaDetailsModal.open(item.ratingKey, {
												...(sid ? { serverId: sid } : {}),
												mediaAvailable: item.mediaAvailable,
												title: titles.primary,
												serverName: item.serverName,
												anchorEl: e.currentTarget
											});
										}}
										class="inline-flex min-h-6 max-w-full cursor-pointer items-center text-left text-fg-primary hover:text-cyan-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring"
									>
										<span class="block truncate font-heading text-xs font-semibold">
											{titles.primary}
										</span>
									</button>
									<div class="flex min-w-0 items-center gap-1.5">
										<p class="min-w-0 truncate text-xs text-fg-muted">{titles.secondary}</p>
										{#if serversStore.hasMultipleServers || serversStore.isDisconnected(item.serverId)}
											<ServerBadge
												serverId={item.serverId}
												serverType={item.serverType}
												serverName={item.serverName}
												class="shrink-0"
											/>
										{/if}
									</div>
								</td>
								<td
									title={playerLabel}
									class="max-w-[9rem] truncate whitespace-nowrap px-4 py-3 text-fg-secondary"
								>
									{playerLabel}
								</td>
								<td class="whitespace-nowrap px-4 py-3">
									<div class="flex flex-col items-start gap-0.5">
										<StatusBadge tone={dec.tone}>{dec.shortLabel}</StatusBadge>
										{#if transcodeCauses.length > 0 && item.primaryTranscodeCause && !transcodeCauses.includes(item.primaryTranscodeCause)}
											<span class="text-xs text-fg-muted">
												Primary: {formatTranscodeCauseLabel(item.primaryTranscodeCause)}
											</span>
										{/if}
									</div>
								</td>
								<td class="whitespace-nowrap px-4 py-3 text-right font-mono text-xs text-fg-primary tabular-nums">
									{formatDurationSec(item.watchedDurationSec)}
								</td>
								<td
									class={cn(
										'whitespace-nowrap px-4 py-3 text-right font-mono text-xs font-semibold tabular-nums',
										item.isWatched ? 'text-cyan-hi' : 'text-fg-muted'
									)}
								>
									{Math.round(item.completionPercent)}%
								</td>
								<td class="whitespace-nowrap px-4 py-3 text-right">
									<button
										type="button"
										onclick={(e) => {
											e.stopPropagation();
											void openDetail(item.id);
										}}
										aria-label={`Play details for ${titles.primary}`}
										title={`View play details for ${titles.primary}`}
										class="inline-flex min-h-6 cursor-pointer items-center rounded-sm font-heading text-xs font-semibold text-cyan-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring"
									>
										Details
									</button>
								</td>
							</tr>
						{/each}
					{/if}
				</tbody>
			</table>
		</div>
	</div>

	{:else}
	<!-- COMPACT CARDS (< xl: phone, tablet & narrow desktop) -->
	<div class={cn('flex flex-col gap-2.5 transition-opacity duration-150', refreshing && items.length > 0 && 'opacity-65')}>
		{#if loading && items.length === 0}
			<div role="status" aria-busy="true" class="flex flex-col gap-2.5">
				<span class="sr-only">Loading playback history…</span>
				{#each [0, 1, 2] as idx (idx)}
					<div class="flex flex-col gap-2.5 rounded-xl border border-border bg-surface p-3">
						<div class="flex items-start justify-between gap-2">
							<div class="flex flex-1 flex-col gap-1.5">
								<Skeleton class="h-4 w-40" />
								<Skeleton tone="muted" class="h-3 w-56 max-w-full" />
							</div>
							<Skeleton tone="muted" class="h-3.5 w-10 shrink-0" />
						</div>
						<div class="flex items-center justify-between gap-2">
							<Skeleton rounded="full" class="h-5 w-24" />
							<Skeleton tone="muted" class="h-3 w-28" />
						</div>
					</div>
				{/each}
			</div>
		{:else if !error && items.length === 0}
			{#if primaryUnrecognizedToken}
				<EmptyState
					title="Unrecognized search filter"
					description={`${primaryUnrecognizedToken.token} didn’t match any known value. ${primaryUnrecognizedToken.hint}.`}
					action={{ label: 'Clear search', onclick: clearSearch }}
				/>
			{:else if hasActiveFilters}
				<EmptyState
					title="No plays match these filters"
					description="Try widening the time range or removing a filter above."
					action={{ label: 'Clear filters', onclick: clearFilters }}
				/>
			{:else if selectedServerId && activeServerLabel}
				<EmptyState
					title={`No playback history for ${activeServerLabel}`}
					description="Completed playback sessions on this server appear here automatically."
					action={{ label: 'Show all servers', onclick: clearServerScope }}
				/>
			{:else}
				<EmptyState title="No playback history yet" description="Completed playback sessions appear here automatically." />
			{/if}
		{:else}
			{#each items as item (item.id)}
				<PlayRow
					play={item}
					showUser={authStore.isAdmin}
					showServer={serversStore.hasMultipleServers || serversStore.isDisconnected(item.serverId)}
					selected={selectedId === item.id && detailOpen}
					causeHint={transcodeCauses.length > 0 &&
					item.primaryTranscodeCause &&
					!transcodeCauses.includes(item.primaryTranscodeCause)
						? `Primary: ${formatTranscodeCauseLabel(item.primaryTranscodeCause)}`
						: null}
					onopen={() => openDetail(item.id)}
				/>
			{/each}
		{/if}
	</div>
	{/if}

	<!-- Pagination Footer -->
	{#if totalPages > 0}
		<div class="flex flex-wrap items-center justify-between gap-3 pt-1">
			<span class="font-mono text-xs text-fg-muted tabular-nums">
				Page {pageNum} of {totalPages} · {totalCount.toLocaleString()} total
			</span>
			<nav aria-label="History pagination" class="flex flex-wrap items-center gap-2">
				<div class="flex items-center gap-1.5">
					<Button
						variant="outline"
						size="sm"
						disabled={pageNum <= 1 || loading}
						onclick={() => goToPage(pageNum - 1)}
					>
						<ChevronLeft class="h-3.5 w-3.5" />
						Prev
					</Button>

					{#if totalPages > 1}
						<div class="hidden items-center gap-1 sm:flex">
							{#each paginationItems as item, idx (`${item}-${idx}`)}
								{#if item === 'ellipsis'}
									<span aria-hidden="true" class="px-1.5 font-mono text-xs text-fg-muted">…</span>
								{:else}
									{@const active = item === pageNum}
									<Button
										variant="outline"
										size="sm"
										disabled={loading}
										aria-label={`Page ${item}`}
										aria-current={active ? 'page' : undefined}
										onclick={() => goToPage(item)}
										class={cn(
											'min-w-8 px-2 font-mono tabular-nums',
											active && 'border-cyan/60 bg-cyan-soft text-cyan-hi hover:bg-cyan-soft'
										)}
									>
										{item}
									</Button>
								{/if}
							{/each}
						</div>
					{/if}

					<Button
						variant="outline"
						size="sm"
						disabled={pageNum >= totalPages || loading}
						onclick={() => goToPage(pageNum + 1)}
					>
						Next
						<ChevronRight class="h-3.5 w-3.5" />
					</Button>
				</div>

				{#if totalPages > 1}
					<form onsubmit={submitPageJump} novalidate class="flex items-center gap-1.5">
						<label for="history-page-jump" class="sr-only">Go to page</label>
						<input
							id="history-page-jump"
							type="number"
							inputmode="numeric"
							min={1}
							max={totalPages}
							bind:value={pageJumpInput}
							aria-label="Go to page"
							class="h-8 w-16 rounded-lg border border-input-border bg-surface px-2 text-center font-mono text-xs text-fg-primary tabular-nums [appearance:textfield] focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring [&::-webkit-inner-spin-button]:appearance-none [&::-webkit-outer-spin-button]:appearance-none"
						/>
						<Button type="submit" variant="outline" size="sm" disabled={loading}>Go</Button>
					</form>
				{/if}
			</nav>
		</div>
	{/if}
	</section>
	{/if}
</div>

<!-- Responsive Slide-Over Drawer (Desktop) / Bottom Sheet (Mobile) -->
<Sheet
	bind:open={detailOpen}
	onOpenChange={(v) => (detailOpen = v)}
	title="Play Details"
	description="Stream quality, player, and session timing"
>
	{#if detailLoading}
		<div role="status" aria-busy="true" class="flex flex-col gap-4 py-1">
			<span class="sr-only">Loading play details…</span>
			<div class="flex items-start gap-3.5">
				<Skeleton rounded="lg" class="h-24 w-16 shrink-0" />
				<div class="flex min-w-0 flex-1 flex-col gap-2 pt-0.5">
					<Skeleton class="h-5 w-3/4 max-w-52" />
					<Skeleton tone="muted" class="h-3.5 w-1/2 max-w-36" />
					<div class="flex flex-wrap gap-1.5 pt-0.5">
						<Skeleton rounded="md" class="h-5 w-20" />
						<Skeleton tone="muted" rounded="md" class="h-5 w-16" />
					</div>
				</div>
			</div>
			<div class="flex flex-col gap-2 rounded-xl bg-elevated p-3">
				<div class="flex items-center justify-between">
					<Skeleton class="h-3.5 w-20" />
					<Skeleton class="h-3.5 w-28" />
				</div>
				<Skeleton rounded="full" class="h-1.5 w-full" />
			</div>
			<div class="grid grid-cols-2 gap-2.5">
				{#each [0, 1, 2, 3, 4, 5] as idx (idx)}
					<div class="flex flex-col gap-1.5 rounded-lg border border-border p-2.5">
						<Skeleton tone="muted" class="h-3 w-16" />
						<Skeleton class="h-4 w-24" />
					</div>
				{/each}
			</div>
		</div>
	{:else if detailError}
		<div
			role="alert"
			class="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-danger/50 bg-danger-soft p-3 text-xs text-danger"
		>
			<span>{detailError}</span>
			<Button variant="outline" size="sm" onclick={() => void detailQuery.refetch()}>Retry</Button>
		</div>
	{:else if detail}
		<PlayDetailContent
			{detail}
			onopenMedia={(ratingKey, meta) => void openMediaFromDetail(ratingKey, meta)}
		/>
	{/if}
</Sheet>
