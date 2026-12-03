<script lang="ts">
	import { onDestroy, onMount, tick } from 'svelte';
	import { replaceState } from '$app/navigation';
	import { page } from '$app/state';
	import ArrowDown from '@lucide/svelte/icons/arrow-down';
	import ArrowUp from '@lucide/svelte/icons/arrow-up';
	import ArrowUpDown from '@lucide/svelte/icons/arrow-up-down';
	import ChevronLeft from '@lucide/svelte/icons/chevron-left';
	import ChevronRight from '@lucide/svelte/icons/chevron-right';
	import Search from '@lucide/svelte/icons/search';
	import X from '@lucide/svelte/icons/x';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type {
		HistoryDetailResponse,
		HistoryItemDto,
		TranscodeCauseCode,
		UserSummaryDto
	} from '$api/types';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import PageHeader from '$components/ui/PageHeader.svelte';
	import EmptyState from '$components/ui/EmptyState.svelte';
	import Timestamp from '$components/ui/Timestamp.svelte';
	import PlayRow from '$components/miru/PlayRow.svelte';
	import Button, { buttonVariants } from '$components/ui/Button.svelte';
	import DatePicker from '$components/ui/DatePicker.svelte';
	import Select, { type SelectOption } from '$components/ui/Select.svelte';
	import Sheet from '$components/ui/Sheet.svelte';
	import PlayDetailContent from '$components/miru/PlayDetailContent.svelte';
	import HistoryAnalyticsSection from '$components/miru/HistoryAnalyticsSection.svelte';
	import type { TranscodeCauseDrilldown } from '$components/miru/TranscodeCausesPanel.svelte';
	import ServerBadge from '$components/miru/ServerBadge.svelte';
	import ServerFilterBar from '$components/miru/ServerFilterBar.svelte';
	import UnlinkedUserEmptyState from '$components/miru/UnlinkedUserEmptyState.svelte';
	import { authStore } from '$stores/auth.svelte';
	import { preferencesStore } from '$stores/preferences.svelte';
	import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
	import { serversStore } from '$stores/servers.svelte';
	import { searchShortcut } from '$lib/actions/searchShortcut';
	import { quickScrollToElement } from '$lib/motion';
	import { createMiruQuery, queryKeys } from '$lib/query/createMiruQuery.svelte';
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

	type MediaFilter = '' | 'movie' | 'episode' | 'track' | 'clip' | 'live_tv';

	const MEDIA_TYPE_OPTIONS: ReadonlyArray<SelectOption<MediaFilter>> = [
		{ value: '', label: 'All Types' },
		{ value: 'movie', label: 'Movies' },
		{ value: 'episode', label: 'Episodes' },
		{ value: 'track', label: 'Music' },
		{ value: 'live_tv', label: 'Live TV' }
	];

	const DECISION_OPTIONS: ReadonlyArray<SelectOption<DecisionFilter>> = [
		{ value: '', label: 'All Decisions' },
		{ value: 'direct_play', label: 'Direct Play' },
		{ value: 'direct_stream', label: 'Direct Stream' },
		{ value: 'transcode', label: 'Transcode' },
		{ value: 'audio_transcode', label: 'Audio Transcode' }
	];
	type DecisionFilter = '' | 'direct_play' | 'direct_stream' | 'transcode' | 'audio_transcode';
	type TranscodeCauseFilter = '' | TranscodeCauseCode;
	type SortField = 'stopped_at' | 'title' | 'watched_duration' | 'completion_percent';
	type SortDirection = 'asc' | 'desc';

	const VIDEO_ONLY_CAUSES = new Set<TranscodeCauseCode>([
		'subtitle_burn_in',
		'hdr_tone_mapping',
		'resolution_or_bitrate',
		'video_codec'
	]);

	const AUDIO_TRANSCODE_CAUSES = new Set<TranscodeCauseCode>([
		'audio_channels',
		'audio_codec',
		'container_remux',
		'other'
	]);

	const ALL_CAUSE_CODES: readonly TranscodeCauseCode[] = [
		'subtitle_burn_in',
		'hdr_tone_mapping',
		'resolution_or_bitrate',
		'video_codec',
		'audio_channels',
		'audio_codec',
		'subtitle_transcode',
		'container_remux',
		'other'
	];

	function isCauseCompatibleWithDecision(cause: TranscodeCauseCode, dec: DecisionFilter): boolean {
		if (dec === 'direct_play') return false;
		if (dec === 'direct_stream') return !VIDEO_ONLY_CAUSES.has(cause);
		if (dec === 'audio_transcode') return AUDIO_TRANSCODE_CAUSES.has(cause);
		return true;
	}

	const COLUMNS: ReadonlyArray<{ label: string; sort?: SortField; alignRight?: boolean; srOnly?: boolean }> = [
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
	}

	let pageNum = $state(1);
	let pageSize = $state(25);
	let jumpError = $state<string | null>(null);

	let searchInput = $state('');
	let q = $state('');
	let selectedServerId = $state<string | null>(null);
	let userId = $state('');
	let mediaType = $state<MediaFilter>('');
	let decision = $state<DecisionFilter>('');
	// Plays stopped within these inclusive ISO-8601 bounds, e.g. one heatmap hour or an analytics range drill-down
	let fromIso = $state<string | null>(null);
	let toIso = $state<string | null>(null);
	let fromRangeLabel = $state<string | null>(null);
	let transcodeCause = $state<TranscodeCauseCode | null>(null);
	let playerFilter = $state<string | null>(null);
	let platformFilter = $state<string | null>(null);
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

	function abortJumpRequest() {
		if (jumpAbortController) {
			jumpAbortController.abort();
			jumpAbortController = null;
		}
	}

	function scrollToPlaybackLog() {
		cancelPlaybackLogScroll?.();
		cancelPlaybackLogScroll = quickScrollToElement(playbackLogEl, { duration: 320 });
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
		cancelPlaybackLogScroll?.();
		cancelPlaybackLogScroll = null;
	});

	function onSearchInput(val: string) {
		searchInput = val;
		jumpStatus = null;
		if (debounceTimer) clearTimeout(debounceTimer);
		debounceTimer = setTimeout(() => {
			q = val.trim();
			pageNum = 1;
		}, 250);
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
		selectedServerId = null;
		userId = '';
		mediaType = '';
		decision = '';
		fromIso = null;
		toIso = null;
		fromRangeLabel = null;
		transcodeCause = null;
		playerFilter = null;
		platformFilter = null;
		jumpDate = '';
		jumpStatus = null;
		jumpError = null;
		pageNum = 1;
	}

	function clearTimeWindow() {
		fromIso = null;
		toIso = null;
		fromRangeLabel = null;
		jumpStatus = null;
		pageNum = 1;
	}

	function onDecisionChange(next: DecisionFilter) {
		decision = next;
		if (transcodeCause && !isCauseCompatibleWithDecision(transcodeCause, next)) {
			transcodeCause = null;
		}
		jumpStatus = null;
		pageNum = 1;
	}

	function onTranscodeCauseChange(next: TranscodeCauseFilter) {
		const cause = next || null;
		transcodeCause = cause;
		if (cause && !isCauseCompatibleWithDecision(cause, decision)) {
			decision = VIDEO_ONLY_CAUSES.has(cause) ? 'transcode' : '';
		}
		jumpStatus = null;
		pageNum = 1;
	}

	function clearPlayerFilter() {
		playerFilter = null;
		jumpStatus = null;
		pageNum = 1;
	}

	function clearPlatformFilter() {
		platformFilter = null;
		jumpStatus = null;
		pageNum = 1;
	}

	function applyTranscodeCauseDrilldown(target: TranscodeCauseDrilldown) {
		if (debounceTimer) clearTimeout(debounceTimer);
		abortJumpRequest();
		jumpingToDate = false;
		searchInput = '';
		q = '';
		userId = '';
		mediaType = '';
		jumpDate = '';
		jumpStatus = null;
		jumpError = null;

		decision = target.scope === 'video_transcode' ? 'transcode' : '';
		transcodeCause = target.transcodeCause;

		const nextPlayer = target.player?.trim() || null;
		const rawPlatform = target.platform?.trim() || null;
		playerFilter = nextPlayer;
		platformFilter =
			rawPlatform && (!nextPlayer || rawPlatform.toLowerCase() !== nextPlayer.toLowerCase())
				? rawPlatform
				: null;

		fromIso = target.fromMs != null ? new Date(target.fromMs).toISOString() : null;
		toIso = null;
		fromRangeLabel =
			target.fromMs != null && target.range && target.range !== 'all' ? `Last ${target.range}` : null;

		pageNum = 1;
		scrollToPlaybackLog();
	}

	function applyHeatmapWindow(window: { from: string; to: string }) {
		if (debounceTimer) clearTimeout(debounceTimer);
		abortJumpRequest();
		jumpingToDate = false;
		searchInput = '';
		q = '';
		userId = '';
		mediaType = '';
		decision = '';
		transcodeCause = null;
		playerFilter = null;
		platformFilter = null;
		jumpDate = '';
		jumpStatus = null;
		jumpError = null;
		fromIso = window.from;
		toIso = window.to;
		fromRangeLabel = null;
		pageNum = 1;
		scrollToPlaybackLog();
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

		jumpDate = dateStr;

		abortJumpRequest();
		const controller = new AbortController();
		jumpAbortController = controller;
		const targetSortDir: SortDirection = sortBy === 'stopped_at' ? sortDir : 'desc';
		const hadTimeWindow = Boolean(fromIso || toIso);
		const sharedFilters = {
			q: q || undefined,
			serverId: selectedServerId || undefined,
			userId: authStore.isAdmin ? userId || undefined : undefined,
			mediaType: mediaType || undefined,
			decision: decision || undefined,
			transcodeCause: transcodeCause || undefined,
			player: playerFilter || undefined,
			platform: platformFilter || undefined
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
			const knownTotalCount = overall ? overall.totalCount : totalCount;
			const knownTotalPages = overall
				? Math.ceil(overall.totalCount / pageSize)
				: totalPages;
			const countBefore = probe.totalCount;
			const rawPage = Math.floor(countBefore / pageSize) + 1;
			const targetPage = knownTotalPages > 0 ? Math.min(Math.max(1, rawPage), knownTotalPages) : 1;

			fromIso = null;
			toIso = null;
			fromRangeLabel = null;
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
			jumpError = e instanceof MiruApiError ? e.detail : 'Failed to jump to date';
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

	let lastUrlQ = $state<string | null>(null);
	let lastUrlUserId = $state<string | null>(null);
	let lastUrlServerId = $state<string | null>(null);
	let lastUrlWindow = $state<string | null>(null);
	let lastUrlTranscodeCause = $state<string | null>(null);
	let lastUrlPlayer = $state<string | null>(null);
	let lastUrlPlatform = $state<string | null>(null);
	$effect(() => {
		const paramFrom = isoParam('from');
		const paramTo = isoParam('to');
		const windowKey = `${paramFrom ?? ''}/${paramTo ?? ''}`;
		let jumpToLog = false;
		if (windowKey !== lastUrlWindow) {
			lastUrlWindow = windowKey;
			if (paramFrom || paramTo) {
				fromIso = paramFrom;
				toIso = paramTo;
				fromRangeLabel = null;
				pageNum = 1;
				jumpToLog = true;
			}
		}
		const paramQ = page.url.searchParams.get('q')?.trim() ?? '';
		if (paramQ !== lastUrlQ) {
			lastUrlQ = paramQ;
			if (paramQ) {
				searchInput = paramQ;
				q = paramQ;
				pageNum = 1;
				jumpToLog = true;
			}
		}
		const paramUserId = page.url.searchParams.get('userId')?.trim() ?? '';
		if (paramUserId !== lastUrlUserId) {
			lastUrlUserId = paramUserId;
			if (paramUserId && authStore.isAdmin) {
				userId = paramUserId;
				pageNum = 1;
				jumpToLog = true;
			}
		}
		const paramServerId = page.url.searchParams.get('serverId')?.trim() || null;
		if (paramServerId !== lastUrlServerId) {
			lastUrlServerId = paramServerId;
			if (paramServerId) {
				selectedServerId = paramServerId;
				pageNum = 1;
			}
		}
		const paramCause = page.url.searchParams.get('transcodeCause')?.trim().toLowerCase() || null;
		if (paramCause !== lastUrlTranscodeCause) {
			lastUrlTranscodeCause = paramCause;
			if (paramCause && paramCause in TRANSCODE_CAUSE_LABELS) {
				const parsedCause = paramCause as TranscodeCauseCode;
				transcodeCause = parsedCause;
				if (!isCauseCompatibleWithDecision(parsedCause, decision)) {
					decision = '';
				}
				pageNum = 1;
				jumpToLog = true;
			}
		}
		const paramPlayer = page.url.searchParams.get('player')?.trim() || null;
		if (paramPlayer !== lastUrlPlayer) {
			lastUrlPlayer = paramPlayer;
			if (paramPlayer) {
				playerFilter = paramPlayer;
				pageNum = 1;
				jumpToLog = true;
			}
		}
		const paramPlatform = page.url.searchParams.get('platform')?.trim() || null;
		if (paramPlatform !== lastUrlPlatform) {
			lastUrlPlatform = paramPlatform;
			if (paramPlatform) {
				platformFilter = paramPlatform;
				pageNum = 1;
				jumpToLog = true;
			}
		}
		if (jumpToLog && playbackLogEl) {
			void tick().then(() => scrollToPlaybackLog());
		}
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

		// Wait for an active /api/v1/servers fetch so multi-server Plex routing has server metadata,
		// without deadlocking when serversStore is not actively loading (e.g. unit tests or failed fetch).
		if (!serversStore.loaded && serversStore.loading) return;
		if (paramMedia === handledUrlMedia) return;

		handledUrlMedia = paramMedia;
		const configured = serversStore.configuredServers;
		const plexServers = configured.filter((server) => server.serverType.toLowerCase() === 'plex');
		const targetServerId =
			configured.length > 1 && plexServers.length === 1 ? plexServers[0].id : undefined;

		void mediaDetailsModal.open(paramMedia, targetServerId ? { serverId: targetServerId } : undefined);

		const nextUrl = new URL(page.url.href);
		nextUrl.searchParams.delete('media');
		const cleanedPath = `${nextUrl.pathname}${nextUrl.search}${nextUrl.hash}`;
		void Promise.resolve(replaceState(cleanedPath, page.state ?? {})).catch(() => {});
	});

	$effect(() => {
		if (selectedServerId && serversStore.loaded && !serversStore.byId(selectedServerId)) {
			selectedServerId = null;
			userId = '';
			pageNum = 1;
		}
	});

	$effect(() => {
		pageJumpInput = String(pageNum);
	});

	const isDefaultLogQuery = $derived(
		!q &&
			!userId &&
			!mediaType &&
			!decision &&
			!fromIso &&
			!toIso &&
			!transcodeCause &&
			!playerFilter &&
			!platformFilter &&
			pageNum === 1 &&
			pageSize === 25 &&
			sortBy === 'stopped_at' &&
			sortDir === 'desc'
	);

	const historyLogQuery = createMiruQuery<HistoryLogSnapshot>(() => {
		const sid = selectedServerId;
		const isDefault = isDefaultLogQuery;
		const effectiveUserId = authStore.isAdmin ? userId || undefined : undefined;
		const curQ = q;
		const curMediaType = mediaType;
		const curDecision = decision;
		const curFrom = fromIso;
		const curTo = toIso;
		const curCause = transcodeCause;
		const curPlayer = playerFilter;
		const curPlatform = platformFilter;
		const curSortBy = sortBy;
		const curSortDir = sortDir;
		const curPage = pageNum;
		const curPageSize = pageSize;
		const key = isDefault
			? queryKeys.historyLog(sid)
			: queryKeys.historyLogFiltered(
					sid,
					`${curQ}|${effectiveUserId ?? ''}|${curMediaType}|${curDecision}|${curFrom ?? ''}|${curTo ?? ''}|${curCause ?? ''}|${curPlayer ?? ''}|${curPlatform ?? ''}|${curSortBy}|${curSortDir}|${curPage}|${curPageSize}`
				);
		return {
			key,
			cache: isDefault,
			enabled: !authStore.isUnlinkedUser,
			keepPreviousData: true,
			fallbackError: 'Failed to load playback history',
			fetcher: (signal) =>
				api
					.GET('/api/v1/history', {
						params: {
							query: {
								q: curQ || undefined,
								serverId: sid || undefined,
								userId: effectiveUserId,
								mediaType: curMediaType || undefined,
								decision: curDecision || undefined,
								from: curFrom || undefined,
								to: curTo || undefined,
								transcodeCause: curCause || undefined,
								player: curPlayer || undefined,
								platform: curPlatform || undefined,
								sortBy: curSortBy,
								sortDir: curSortDir,
								page: curPage,
								pageSize: curPageSize
							}
						},
						signal
					})
					.then(unwrap)
					.then((res) => ({
						items: res.items,
						totalCount: res.totalCount,
						totalPages: res.totalPages
					})),
			onSuccess: (res) => {
				jumpError = null;
				if (res.totalPages > 0 && pageNum > res.totalPages) {
					pageNum = res.totalPages;
				}
			}
		};
	});

	const historyUsersQuery = createMiruQuery<UserSummaryDto[]>(() => {
		const sid = selectedServerId;
		return {
			key: queryKeys.historyUsers(sid),
			enabled: authStore.isAdmin && !authStore.isUnlinkedUser,
			fetcher: (signal) =>
				api
					.GET('/api/v1/users', {
						...(sid ? { params: { query: { serverId: sid } } } : {}),
						signal
					})
					.then(unwrap)
					.then((res) => res.users)
		};
	});

	const detailQuery = createMiruQuery<HistoryDetailResponse>(() => {
		const id = selectedId;
		return {
			key: detailOpen && id ? queryKeys.historyDetail(id) : null,
			enabled: detailOpen && id !== null,
			cache: false,
			keepPreviousData: false,
			fallbackError: 'Failed to load play details',
			fetcher: (signal) =>
				api
					.GET('/api/v1/history/{id}', {
						params: { path: { id: id! } },
						signal
					})
					.then(unwrap)
		};
	});

	const items = $derived(historyLogQuery.data?.items ?? []);
	const totalCount = $derived(historyLogQuery.data?.totalCount ?? 0);
	const totalPages = $derived(historyLogQuery.data?.totalPages ?? 0);
	const hasLoaded = $derived(authStore.isUnlinkedUser || historyLogQuery.hasLoaded);
	const loading = $derived(historyLogQuery.loading);
	const refreshing = $derived(historyLogQuery.refreshing);
	const error = $derived(jumpError ?? historyLogQuery.error);
	const users = $derived(authStore.isAdmin ? (historyUsersQuery.data ?? []) : []);

	const detail = $derived(detailQuery.data);
	const detailLoading = $derived(detailQuery.loading);
	const detailError = $derived(detailQuery.error);

	// The text as typed, so that Reset is there before the search is applied and for blank searches too
	const hasActiveFilters = $derived(
		Boolean(
			searchInput ||
				q ||
				selectedServerId ||
				userId ||
				mediaType ||
				decision ||
				fromIso ||
				toIso ||
				transcodeCause ||
				playerFilter ||
				platformFilter
		)
	);
	const showCauseFilter = $derived(
		decision === 'transcode' ||
			decision === 'direct_stream' ||
			decision === 'audio_transcode' ||
			transcodeCause !== null
	);
	const causeOptions = $derived<ReadonlyArray<SelectOption<TranscodeCauseFilter>>>([
		{ value: '', label: 'All Causes' },
		...ALL_CAUSE_CODES.filter((code) => isCauseCompatibleWithDecision(code, decision)).map((code) => ({
			value: code,
			label: formatTranscodeCauseLabel(code)
		}))
	]);
	const hasActiveChips = $derived(Boolean(fromIso || toIso || playerFilter || platformFilter));
	const canClearFilters = $derived(hasActiveFilters || Boolean(jumpDate || jumpStatus));
	const activeTranscodeFilter = $derived(
		transcodeCause
			? {
					transcodeCause,
					player: playerFilter,
					platform: platformFilter,
					decision
				}
			: null
	);
	const paginationItems = $derived(buildPaginationItems(pageNum, totalPages));
</script>

<svelte:head>
	<title>Playback History · Miru</title>
</svelte:head>

<div class="flex flex-col gap-5">
	<!-- The count belongs to the subtitle: the right-hand slot is for what acts on the page -->
	<PageHeader
		title="Playback History"
		subtitle={`${hasLoaded ? `${formatCount(totalCount, 'play', 'plays')} · ` : ''}${
			authStore.isAdmin
				? 'Activity analytics and searchable playback log across all users & devices'
				: 'Your playback analytics and watch history across devices'
		}`}
	>
		{#snippet actions()}
			{#if !authStore.isUnlinkedUser}
				<a
					href="#playback-log"
					onclick={handlePlaybackLogJump}
					class={buttonVariants({ variant: 'outline', size: 'sm' })}
				>
					Playback Log ↓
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
			userId = '';
			jumpStatus = null;
			pageNum = 1;
		}}
	/>

	<HistoryAnalyticsSection
		{selectedServerId}
		{activeTranscodeFilter}
		onInspectHour={applyHeatmapWindow}
		onInspectTranscodeCause={applyTranscodeCauseDrilldown}
	/>

	<section
		id="playback-log"
		bind:this={playbackLogEl}
		aria-label="Playback log"
		class="mt-2 flex scroll-mt-20 flex-col gap-4 border-t border-border pt-6 sm:pt-7 md:scroll-mt-4"
	>
		<div class="flex flex-wrap items-baseline justify-between gap-2">
			<h2 class="font-heading text-base font-semibold text-fg-primary">Playback Log</h2>
			{#if hasLoaded}
				<span class="font-mono text-xs text-fg-muted tabular-nums">
					{formatCount(totalCount, 'play', 'plays')}
				</span>
			{/if}
		</div>

	<!-- Filter Toolbar -->
	<div class="flex flex-col gap-2.5 lg:flex-row lg:flex-wrap lg:items-center">
		<div class="relative min-w-[13rem] flex-1">
			<Search class="pointer-events-none absolute left-3 top-1/2 h-4 w-4 -translate-y-1/2 text-fg-muted" />
			<input
				type="search"
				use:searchShortcut
				value={searchInput}
				oninput={(e) => onSearchInput(e.currentTarget.value)}
				placeholder="Search title, show, artist…"
				aria-label="Search playback history"
				aria-keyshortcuts="/"
				title="Press / to focus search"
				class={cn(
					'h-9 w-full rounded-lg border border-input-border bg-surface pl-9 text-sm text-fg-primary placeholder:text-fg-muted focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring [&::-webkit-search-cancel-button]:hidden',
					searchInput ? 'pr-9' : 'pr-3 sm:pr-10'
				)}
			/>
			{#if searchInput}
				<button
					type="button"
					onclick={clearSearch}
					aria-label="Clear search"
					title="Clear search"
					class="absolute right-1 top-1/2 inline-flex h-7 w-7 -translate-y-1/2 cursor-pointer items-center justify-center rounded-md text-fg-muted transition-colors hover:bg-elevated hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring"
				>
					<X class="h-3.5 w-3.5" />
				</button>
			{:else}
				<kbd
					aria-hidden="true"
					class="pointer-events-none absolute right-2.5 top-1/2 hidden -translate-y-1/2 items-center justify-center rounded border border-border-strong bg-elevated px-1.5 py-0.5 font-mono text-xs leading-none text-fg-muted sm:inline-flex"
				>
					/
				</kbd>
			{/if}
		</div>

		<div class="flex flex-wrap items-center gap-2">
			{#if authStore.isAdmin}
				<Select
					options={[
						{ value: '', label: 'All Users' },
						...users.map((u) => ({ value: u.id, label: u.displayName || u.username }))
					]}
					value={userId}
					onchange={(next) => {
						userId = next;
						jumpStatus = null;
						pageNum = 1;
					}}
					ariaLabel="Filter by user"
					size="md"
					surface="surface"
					fullWidth={false}
					class={cn(userId && 'border-cyan/50 bg-cyan-soft/35 hover:border-cyan/70')}
				/>
			{/if}

			<Select
				options={MEDIA_TYPE_OPTIONS}
				bind:value={mediaType}
				onchange={() => {
					jumpStatus = null;
					pageNum = 1;
				}}
				ariaLabel="Filter by media type"
				size="md"
				surface="surface"
				fullWidth={false}
				class={cn(mediaType && 'border-cyan/50 bg-cyan-soft/35 hover:border-cyan/70')}
			/>

			<Select
				options={DECISION_OPTIONS}
				value={decision}
				onchange={onDecisionChange}
				ariaLabel="Filter by stream decision"
				size="md"
				surface="surface"
				fullWidth={false}
				class={cn(decision && 'border-cyan/50 bg-cyan-soft/35 hover:border-cyan/70')}
			/>

			{#if showCauseFilter}
				<Select
					options={causeOptions}
					value={transcodeCause ?? ''}
					onchange={onTranscodeCauseChange}
					ariaLabel="Filter by transcode cause"
					size="md"
					surface="surface"
					fullWidth={false}
					class={cn(
						'max-w-[14.5rem]',
						transcodeCause && 'border-cyan/50 bg-cyan-soft/35 hover:border-cyan/70'
					)}
				/>
			{/if}

			<span aria-hidden="true" class="hidden h-5 w-px bg-border sm:block"></span>

			<div class="flex items-center gap-1.5">
				<label for="history-jump-date" class="whitespace-nowrap text-xs font-medium text-fg-muted">
					Jump to date
				</label>
				<DatePicker
					id="history-jump-date"
					ariaLabel="Jump to date"
					value={jumpDate}
					max={maxJumpDate}
					today={maxJumpDate}
					busy={jumpingToDate}
					onopen={() => (maxJumpDate = formatLocalIsoDate())}
					onchange={(next) => void jumpToDate(next)}
				/>
			</div>

			<!-- The compact cards below md have no column headers to sort by -->
			<div class="flex items-center gap-2 md:hidden">
				<Select
					options={COLUMNS.filter((column): column is typeof column & { sort: SortField } => Boolean(column.sort)).map((column) => ({
						value: column.sort,
						label: `Sort: ${column.label}`
					}))}
					value={sortBy}
					onchange={(next) => sortByField(next)}
					ariaLabel="Sort by"
					size="md"
					surface="surface"
					fullWidth={false}
				/>
				<Button
					variant="outline"
					size="icon"
					onclick={() => sortByField(sortBy)}
					aria-label={sortDir === 'desc' ? 'Sorted descending, switch to ascending' : 'Sorted ascending, switch to descending'}
				>
					{#if sortDir === 'desc'}
						<ArrowDown class="h-3.5 w-3.5" />
					{:else}
						<ArrowUp class="h-3.5 w-3.5" />
					{/if}
				</Button>
			</div>

			{#if canClearFilters}
				<Button
					variant="ghost"
					size="md"
					onclick={clearFilters}
					title="Clear the search and all filters"
				>
					<X class="h-3.5 w-3.5" />
					Clear filters
				</Button>
			{/if}
		</div>
	</div>

	{#if hasActiveChips}
		<div
			class="flex flex-wrap items-center gap-2 rounded-lg bg-elevated/55 px-3 py-2"
			aria-label="Active playback log filters"
			data-testid="history-active-filters"
		>
			<span class="text-xs font-medium text-fg-muted">Scoped to</span>
			{#if fromIso || toIso}
				<span
					class="inline-flex items-center gap-1.5 rounded-md border border-cyan/35 bg-cyan-soft/80 py-0.5 pl-2.5 pr-1 text-xs"
					title={fromRangeLabel ? formatTimeWindow(fromIso, toIso) : undefined}
					data-testid="history-time-window"
				>
					<span class="font-medium text-fg-muted">{fromRangeLabel ? 'Range' : 'Stopped'}</span>
					<span aria-hidden="true" class="h-3 w-px bg-cyan/25"></span>
					<span class="font-mono font-semibold text-cyan-hi tabular-nums">
						{fromRangeLabel ?? formatTimeWindow(fromIso, toIso)}
					</span>
					<button
						type="button"
						onclick={clearTimeWindow}
						aria-label="Remove the time filter"
						class="inline-flex h-6 w-6 cursor-pointer items-center justify-center rounded text-cyan-hi/80 transition-colors hover:bg-cyan/20 hover:text-cyan-hi focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring"
					>
						<X class="h-3 w-3" />
					</button>
				</span>
			{/if}
			{#if playerFilter}
				<span
					class="inline-flex items-center gap-1.5 rounded-md border border-cyan/35 bg-cyan-soft/80 py-0.5 pl-2.5 pr-1 text-xs"
					data-testid="history-player-chip"
				>
					<span class="font-medium text-fg-muted">Player</span>
					<span aria-hidden="true" class="h-3 w-px bg-cyan/25"></span>
					<span class="font-semibold text-cyan-hi">{playerFilter}</span>
					<button
						type="button"
						onclick={clearPlayerFilter}
						aria-label="Remove the player filter"
						class="inline-flex h-6 w-6 cursor-pointer items-center justify-center rounded text-cyan-hi/80 transition-colors hover:bg-cyan/20 hover:text-cyan-hi focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring"
					>
						<X class="h-3 w-3" />
					</button>
				</span>
			{/if}
			{#if platformFilter}
				<span
					class="inline-flex items-center gap-1.5 rounded-md border border-cyan/35 bg-cyan-soft/80 py-0.5 pl-2.5 pr-1 text-xs"
					data-testid="history-platform-chip"
				>
					<span class="font-medium text-fg-muted">Platform</span>
					<span aria-hidden="true" class="h-3 w-px bg-cyan/25"></span>
					<span class="font-semibold text-cyan-hi">{platformFilter}</span>
					<button
						type="button"
						onclick={clearPlatformFilter}
						aria-label="Remove the platform filter"
						class="inline-flex h-6 w-6 cursor-pointer items-center justify-center rounded text-cyan-hi/80 transition-colors hover:bg-cyan/20 hover:text-cyan-hi focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring"
					>
						<X class="h-3 w-3" />
					</button>
				</span>
			{/if}
		</div>
	{/if}

	{#if jumpStatus}
		<p role="status" data-testid="history-jump-status" class="text-xs text-fg-muted">
			{jumpStatus}
		</p>
	{/if}

	{#if error}
		<div role="alert" class="rounded-xl border border-danger/50 bg-danger-soft px-4 py-3 text-xs text-danger">
			{error}
		</div>
	{/if}

	<!-- DESKTOP TABLE (>= md) -->
	<div
		class={cn(
			'hidden md:block overflow-hidden rounded-xl border border-border bg-surface shadow-xs transition-opacity duration-150 dark:shadow-none',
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
				<tbody class="divide-y divide-border text-xs">
					{#if loading && items.length === 0}
						<tr>
							<td colspan={visibleColumns.length} class="px-4 py-12 text-center text-xs text-fg-muted">
								Loading playback history…
							</td>
						</tr>
					{:else if !error && items.length === 0}
						<tr>
							<td colspan={visibleColumns.length}>
								{#if hasActiveFilters}
									<EmptyState compact title="No plays match these filters" action={{ label: 'Clear filters', onclick: clearFilters }} class="py-12" />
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
									<td class="whitespace-nowrap px-4 py-3 font-heading text-xs font-semibold text-fg-primary">
										{mediaUserLabel(item.displayName || item.username || item.userId, item.userDeactivated)}
									</td>
								{/if}
								<td class="max-w-[300px] px-4 py-3">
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
										class="inline-flex min-h-6 max-w-full cursor-pointer items-center text-left text-fg-primary hover:text-cyan-hi hover:underline"
									>
										<span class="block truncate font-heading text-xs font-semibold">
											{titles.primary}
										</span>
									</button>
									<div class="flex flex-wrap items-center gap-1.5">
										<p class="truncate text-xs text-fg-muted">{titles.secondary}</p>
										{#if serversStore.hasMultipleServers || serversStore.isDisconnected(item.serverId)}
											<ServerBadge
												serverId={item.serverId}
												serverType={item.serverType}
												serverName={item.serverName}
											/>
										{/if}
									</div>
								</td>
								<td class="whitespace-nowrap px-4 py-3 text-fg-secondary">
									{item.playerName || item.playerProduct || item.playerPlatform || '—'}
								</td>
								<td class="whitespace-nowrap px-4 py-3">
									<div class="flex flex-col items-start gap-0.5">
										<StatusBadge tone={dec.tone}>{dec.shortLabel}</StatusBadge>
										{#if transcodeCause && item.primaryTranscodeCause && item.primaryTranscodeCause !== transcodeCause}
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
										aria-label="Play details"
										title={`View play details for ${titles.primary}`}
										class="inline-flex min-h-6 cursor-pointer items-center rounded-sm font-heading text-xs font-semibold text-cyan-hi hover:underline"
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

	<!-- MOBILE COMPACT CARDS (< md) -->
	<div class={cn('flex flex-col gap-2.5 transition-opacity duration-150 md:hidden', refreshing && items.length > 0 && 'opacity-65')}>
		{#if loading && items.length === 0}
			<div class="rounded-xl border border-border bg-surface p-8 text-center text-xs text-fg-muted">
				Loading playback history…
			</div>
		{:else if !error && items.length === 0}
			{#if hasActiveFilters}
				<EmptyState title="No plays match these filters" action={{ label: 'Clear filters', onclick: clearFilters }} />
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
					onopen={() => openDetail(item.id)}
				/>
			{/each}
		{/if}
	</div>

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
							class="h-8 w-16 rounded-lg border border-input-border bg-surface px-2 text-center font-mono text-xs text-fg-primary tabular-nums focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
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
	description="Technical stream, player, and timing breakdown"
>
	{#if detailLoading}
		<div class="py-10 text-center text-xs text-fg-muted">Loading session details…</div>
	{:else if detailError}
		<div class="rounded-lg border border-danger/50 bg-danger-soft p-3 text-xs text-danger">
			{detailError}
		</div>
	{:else if detail}
		<PlayDetailContent
			{detail}
			onopenMedia={(ratingKey, meta) => void openMediaFromDetail(ratingKey, meta)}
		/>
	{/if}
</Sheet>
