<script lang="ts" module>
	const loadTerminateSheet = () => import('$components/miru/TerminateStreamSheet.svelte');
	const loadServerFilterBar = () => import('$components/miru/ServerFilterBar.svelte');
	const loadMusicStreamCard = () => import('$components/miru/MusicStreamCard.svelte');
	const loadPlayDetailContent = () => import('$components/miru/PlayDetailContent.svelte');
</script>

<script lang="ts">
	import { onDestroy, tick, untrack } from 'svelte';
	import { flip } from 'svelte/animate';
	import { replaceState } from '$app/navigation';
	import { page } from '$app/state';
	import { api, unwrap } from '$api/client';
	import type {
		ActiveStreamDto,
		HistoryDetailResponse,
		HistoryItemDto,
		TerminateStreamResponse
	} from '$api/types';
	import Button, { buttonVariants } from '$components/ui/Button.svelte';
	import LazyLoadFallback from '$components/ui/LazyLoadFallback.svelte';
	import SegmentedControl, { type SegmentOption } from '$components/ui/SegmentedControl.svelte';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import EmptyState from '$components/ui/EmptyState.svelte';
	import Sheet from '$components/ui/Sheet.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import StreamCard from '$components/miru/StreamCard.svelte';
	import LiveSummaryCard, { type LiveTriageFilter } from '$components/miru/LiveSummaryCard.svelte';
	import UnlinkedUserEmptyState from '$components/miru/UnlinkedUserEmptyState.svelte';
	import RecentlyWatchedPanel from '$components/miru/RecentlyWatchedPanel.svelte';
	import PersonalHighlightsPeek from '$components/miru/PersonalHighlightsPeek.svelte';
	import { hasOpenDialog, isEditableElement } from '$lib/actions/searchShortcut';
	import { smoothResize } from '$lib/actions/smoothResize';
	import { miruFlip, streamCardIn, streamCardOut } from '$lib/motion';
	import { createLazyComponent } from '$lib/lazyComponent.svelte';
	import {
		createMiruQuery,
		invalidateMiruQueries,
		queryKeys
	} from '$lib/query/createMiruQuery.svelte';
	import { authStore } from '$stores/auth.svelte';
	import { capabilitiesStore } from '$stores/capabilities.svelte';
	import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
	import { preferencesStore } from '$stores/preferences.svelte';
	import { serversStore } from '$stores/servers.svelte';
	import { computeStreamBandwidthTotals, streamsStore } from '$stores/streams.svelte';
	import { terminationsStore as terminations } from '$stores/terminations.svelte';
	import { toastsStore } from '$stores/toasts.svelte';
	import { formatRelativeTime } from '$lib/format/datetime';
	import { formatBandwidthKbps, formatCount } from '$lib/format/numbers';
	import {
		getDecisionMeta,
		isLiveTvMedia,
		isTrackMedia,
		sortActiveStreams,
		streamKey
	} from '$lib/format/streams';
	import { cn } from '$lib/utils';
	import CircleAlert from '@lucide/svelte/icons/circle-alert';
	import CheckCircle2 from '@lucide/svelte/icons/check-circle-2';
	import Headphones from '@lucide/svelte/icons/headphones';
	import Link2 from '@lucide/svelte/icons/link-2';
	import Radio from '@lucide/svelte/icons/radio';
	import RefreshCw from '@lucide/svelte/icons/refresh-cw';
	import Server from '@lucide/svelte/icons/server';
	import Tv from '@lucide/svelte/icons/tv';
	import WifiOff from '@lucide/svelte/icons/wifi-off';
	import X from '@lucide/svelte/icons/x';
	import { describeLiveConnection } from '$lib/liveConnection';

	const RECENT_PLAYS_LIMIT = 6;
	const RECENT_WATCHED_VOD_MEDIA_TYPES = ['movie', 'episode', 'clip'] as const;
	const RECENT_WATCHED_LIVE_TV_MEDIA_TYPES = ['live_tv'] as const;
	const RECENT_WATCHED_WITH_LIVE_TV_MEDIA_TYPES = ['movie', 'episode', 'clip', 'live_tv'] as const;

	type MediaTypeFilter = 'all' | 'video' | 'livetv' | 'music';

	let recentArrivals = $state<ReadonlySet<string>>(new Set());
	let selectedServerId = $state<string | null>(page.url.searchParams.get('serverId')?.trim() || null);
	let selectedMediaType = $state<MediaTypeFilter>('all');
	let selectedTriageFilter = $state<LiveTriageFilter | null>(null);
	let streamTieBreakOrder = $state<ReadonlyMap<string, number>>(new Map());
	const prevPausedStateByKey = new Map<string, boolean>();
	let nextTieBreakSeq = 0;
	let streamsGridEl = $state<HTMLDivElement | null>(null);
	let liveTvGridEl = $state<HTMLDivElement | null>(null);
	let musicGridEl = $state<HTMLDivElement | null>(null);
	let streamsRegionEl = $state<HTMLDivElement | null>(null);
	let hoveredGridEl: HTMLDivElement | null = null;
	let streamsGridPointerOver = $state(false);
	let streamsGridFocusInside = $state(false);
	let frozenOrderKeys = $state<readonly string[] | null>(null);
	let refreshNoticeVisible = $state(false);
	let manualRefreshing = $state(false);
	let refreshNoticeTimer: ReturnType<typeof setTimeout> | null = null;
	let selectedPlayId = $state<string | null>(null);
	let playDetailOpen = $state(false);
	let detailsTransitionCount = $state(0);

	function handleStreamDetailsTransition(active: boolean) {
		detailsTransitionCount = Math.max(0, detailsTransitionCount + (active ? 1 : -1));
	}
	let terminateTargetKey = $state<string | null>(null);
	let terminateFallbackStream = $state<ActiveStreamDto | null>(null);
	let terminateInitialReason = $state('');
	let terminateSheetOpen = $state(false);
	const terminateSheetLoader = createLazyComponent(loadTerminateSheet);
	const serverFilterBarLoader = createLazyComponent(loadServerFilterBar);
	const musicStreamCardLoader = createLazyComponent(loadMusicStreamCard);
	const playDetailContentLoader = createLazyComponent(loadPlayDetailContent);

	$effect(() => {
		return toastsStore.registerInlineScope('live:terminations');
	});

	$effect(() => {
		if (terminateSheetOpen) {
			void terminateSheetLoader.load();
		}
	});

	const liveFilterServers = $derived(serversStore.configuredServers);

	$effect(() => {
		if (liveFilterServers.length > 1) {
			void serverFilterBarLoader.load();
		}
	});

	$effect(() => {
		if (showMusicSection) {
			void musicStreamCardLoader.load();
		}
	});

	$effect(() => {
		if (playDetailOpen) {
			void playDetailContentLoader.load();
		}
	});
	let recentArrivalsTimer: ReturnType<typeof setTimeout> | null = null;
	let recentRetryTimer: ReturnType<typeof setTimeout> | null = null;
	let recentBaselineScope: string | null = null;
	let seenRecentIds = new Set<string>();
	let pendingStreamStop: {
		scopeKey: string;
		previousTopId: string | null;
		previousSeen: Set<string>;
		allowRetry: boolean;
	} | null = null;

	function clearRecentArrivals() {
		if (recentArrivalsTimer !== null) {
			clearTimeout(recentArrivalsTimer);
			recentArrivalsTimer = null;
		}
		if (recentArrivals.size > 0) {
			recentArrivals = new Set();
		}
	}

	function clearRecentRetryTimer() {
		if (recentRetryTimer !== null) {
			clearTimeout(recentRetryTimer);
			recentRetryTimer = null;
		}
	}

	function clearRefreshNoticeTimer() {
		if (refreshNoticeTimer !== null) {
			clearTimeout(refreshNoticeTimer);
			refreshNoticeTimer = null;
		}
	}

	function flashRefreshNotice() {
		clearRefreshNoticeTimer();
		refreshNoticeVisible = true;
		refreshNoticeTimer = setTimeout(() => {
			refreshNoticeTimer = null;
			refreshNoticeVisible = false;
		}, 1_600);
	}

	onDestroy(() => {
		clearRecentArrivals();
		clearRecentRetryTimer();
		clearRefreshNoticeTimer();
	});

	function selectServer(id: string | null) {
		selectedServerId = id;
		selectedMediaType = 'all';
		selectedTriageFilter = null;
		frozenOrderKeys = null;
		if (typeof window === 'undefined') return;
		const nextUrl = new URL(page.url.href);
		if (id) nextUrl.searchParams.set('serverId', id);
		else nextUrl.searchParams.delete('serverId');
		const targetPath = `${nextUrl.pathname}${nextUrl.search}${nextUrl.hash}`;
		try {
			void Promise.resolve(replaceState(targetPath, page.state ?? {})).catch(() => {});
		} catch {
			// Router may be inactive in isolated unit tests
		}
	}

	function openTerminateSheet(stream: ActiveStreamDto, initialReason = '') {
		terminateTargetKey = streamKey(stream);
		terminateFallbackStream = stream;
		terminateInitialReason = initialReason;
		terminateSheetOpen = true;
	}

	const liveTerminateStream = $derived(
		terminateTargetKey
			? (streamsStore.streams.find((s) => streamKey(s) === terminateTargetKey) ?? null)
			: null
	);
	const terminateTarget = $derived(liveTerminateStream ?? terminateFallbackStream);
	const terminateStreamEnded = $derived(
		terminateSheetOpen && terminateTargetKey !== null && liveTerminateStream === null
	);

	function handleStreamTerminated(result: TerminateStreamResponse, stream: ActiveStreamDto) {
		const userLabel = stream.user.displayName || stream.user.username || 'viewer';
		terminations.start(streamKey(stream), `${userLabel} — ${stream.media.title}`, result.reason);
	}

	function isMusicOnlyServer(srv: { capabilities?: { supportedMediaTypes?: string[] } } | null | undefined): boolean {
		const types = srv?.capabilities?.supportedMediaTypes;
		return Boolean(
			types &&
				types.length > 0 &&
				types.every((t) => t === 'artist' || t === 'album' || t === 'track')
		);
	}

	const scopeIsMusicOnly = $derived.by(() => {
		if (selectedServerId) {
			return isMusicOnlyServer(serversStore.byId(selectedServerId));
		}
		return (
			serversStore.loaded &&
			serversStore.servers.length > 0 &&
			serversStore.servers.every((srv) => isMusicOnlyServer(srv))
		);
	});

	const sortedVisibleStreams = $derived.by(() => {
		const scoped = streamsStore.visibleStreamsForServer(selectedServerId);
		return sortActiveStreams(scoped, 'attention', streamTieBreakOrder, streamKey);
	});
	const visibleStreams = $derived.by(() => {
		if (!frozenOrderKeys || frozenOrderKeys.length === 0) return sortedVisibleStreams;
		const byKey = new Map(sortedVisibleStreams.map((s) => [streamKey(s), s]));
		const ordered: ActiveStreamDto[] = [];
		const placed = new Set<string>();
		for (const key of frozenOrderKeys) {
			const item = byKey.get(key);
			if (item) {
				ordered.push(item);
				placed.add(key);
			}
		}
		for (const item of sortedVisibleStreams) {
			const key = streamKey(item);
			if (!placed.has(key)) ordered.push(item);
		}
		return ordered;
	});

	const videoStreams = $derived(
		visibleStreams.filter((s) => !isTrackMedia(s.media.mediaType) && !isLiveTvMedia(s.media.mediaType))
	);
	const liveTvStreams = $derived(
		capabilitiesStore.liveTvEnabled
			? visibleStreams.filter((s) => isLiveTvMedia(s.media.mediaType))
			: []
	);
	const musicStreams = $derived(
		capabilitiesStore.musicEnabled
			? visibleStreams.filter((s) => isTrackMedia(s.media.mediaType))
			: []
	);
	const showVideoSection = $derived(visibleStreams.length === 0 || videoStreams.length > 0);
	const showLiveTvSection = $derived(capabilitiesStore.liveTvEnabled && liveTvStreams.length > 0);
	const showMusicSection = $derived(capabilitiesStore.musicEnabled && musicStreams.length > 0);
	const activeStreamSectionCount = $derived(
		(videoStreams.length > 0 ? 1 : 0) + (showLiveTvSection ? 1 : 0) + (showMusicSection ? 1 : 0)
	);
	const hasMultipleStreamSections = $derived(activeStreamSectionCount >= 2);

	function needsStreamAttention(stream: ActiveStreamDto): boolean {
		return (
			stream.state.toLowerCase() === 'buffering' ||
			(!stream.technical.throttled &&
				stream.technical.transcodeSpeed != null &&
				stream.technical.transcodeSpeed < 1)
		);
	}

	const videoAlertCount = $derived(videoStreams.filter(needsStreamAttention).length);
	const liveTvAlertCount = $derived(liveTvStreams.filter(needsStreamAttention).length);
	const musicAlertCount = $derived(
		musicStreams.filter((s) => s.state.toLowerCase() === 'buffering').length
	);
	const mediaFilterOptions = $derived.by((): SegmentOption<MediaTypeFilter>[] => {
		if (!hasMultipleStreamSections) return [];
		const options: SegmentOption<MediaTypeFilter>[] = [
			{ value: 'all', label: 'All', count: visibleStreams.length }
		];
		if (videoStreams.length > 0) {
			options.push({
				value: 'video',
				label: 'Video',
				icon: Tv,
				count: videoStreams.length,
				dot: videoAlertCount > 0,
				dotTone: 'warning',
				dotLabel: `(${videoAlertCount} needing attention)`,
				title: videoAlertCount > 0 ? `${videoAlertCount} needing attention` : undefined
			});
		}
		if (showMusicSection) {
			options.push({
				value: 'music',
				label: 'Music',
				icon: Headphones,
				count: musicStreams.length,
				dot: musicAlertCount > 0,
				dotTone: 'warning',
				dotLabel: `(${musicAlertCount} needing attention)`,
				title: musicAlertCount > 0 ? `${musicAlertCount} needing attention` : undefined
			});
		}
		if (showLiveTvSection) {
			options.push({
				value: 'livetv',
				label: 'Live TV',
				icon: Radio,
				count: liveTvStreams.length,
				dot: liveTvAlertCount > 0,
				dotTone: 'warning',
				dotLabel: `(${liveTvAlertCount} needing attention)`,
				title: liveTvAlertCount > 0 ? `${liveTvAlertCount} needing attention` : undefined
			});
		}
		return options;
	});
	function matchesTriageFilter(stream: ActiveStreamDto, filter: LiveTriageFilter): boolean {
		if (filter === 'buffering') return stream.state.toLowerCase() === 'buffering';
		return (
			getDecisionMeta(stream.technical.streamDecision, stream.technical.hwTranscode, {
				videoDecision: stream.technical.videoDecision,
				audioDecision: stream.technical.audioDecision,
				mediaType: stream.media.mediaType
			}).kind === filter
		);
	}

	const TRIAGE_LABELS: Readonly<Record<LiveTriageFilter, string>> = {
		direct_play: 'Direct Play',
		direct_stream: 'Direct Stream',
		audio_transcode: 'Audio Transcode',
		hw_transcode: 'HW Transcode',
		sw_transcode: 'SW Transcode',
		buffering: 'Buffering'
	};

	const activeTriageFilter = $derived<LiveTriageFilter | null>(
		selectedTriageFilter && visibleStreams.some((s) => matchesTriageFilter(s, selectedTriageFilter!))
			? selectedTriageFilter
			: null
	);
	const displayedVideoStreams = $derived(
		activeTriageFilter ? videoStreams.filter((s) => matchesTriageFilter(s, activeTriageFilter)) : videoStreams
	);
	const displayedLiveTvStreams = $derived(
		activeTriageFilter ? liveTvStreams.filter((s) => matchesTriageFilter(s, activeTriageFilter)) : liveTvStreams
	);
	const displayedMusicStreams = $derived(
		activeTriageFilter ? musicStreams.filter((s) => matchesTriageFilter(s, activeTriageFilter)) : musicStreams
	);

	const activeMediaTypeFilter = $derived<MediaTypeFilter>(
		mediaFilterOptions.some((opt) => opt.value === selectedMediaType) ? selectedMediaType : 'all'
	);
	const showFilteredVideoSection = $derived(
		(visibleStreams.length === 0 || displayedVideoStreams.length > 0) &&
			(activeMediaTypeFilter === 'all' || activeMediaTypeFilter === 'video')
	);
	const showFilteredLiveTvSection = $derived(
		capabilitiesStore.liveTvEnabled &&
			displayedLiveTvStreams.length > 0 &&
			(activeMediaTypeFilter === 'all' || activeMediaTypeFilter === 'livetv')
	);
	const showFilteredMusicSection = $derived(
		capabilitiesStore.musicEnabled &&
			displayedMusicStreams.length > 0 &&
			(activeMediaTypeFilter === 'all' || activeMediaTypeFilter === 'music')
	);
	const triageEmptyForMediaFilter = $derived(
		activeTriageFilter !== null &&
			!showFilteredVideoSection &&
			!showFilteredLiveTvSection &&
			!showFilteredMusicSection
	);
	const showRecentlyWatched = $derived(!scopeIsMusicOnly && activeMediaTypeFilter !== 'music');
	const recentWatchedFilterLabel = $derived(
		activeMediaTypeFilter === 'video'
			? 'Video'
			: activeMediaTypeFilter === 'livetv'
				? 'Live TV'
				: null
	);

	const recentPlaysQuery = createMiruQuery<HistoryItemDto[]>(() => {
		const sid = selectedServerId;
		const includeLiveTv = capabilitiesStore.liveTvEnabled;
		const mediaFilter = activeMediaTypeFilter;
		const showRecent = showRecentlyWatched;
		const mediaTypes =
			mediaFilter === 'livetv'
				? RECENT_WATCHED_LIVE_TV_MEDIA_TYPES
				: mediaFilter === 'video'
					? RECENT_WATCHED_VOD_MEDIA_TYPES
					: includeLiveTv
						? RECENT_WATCHED_WITH_LIVE_TV_MEDIA_TYPES
						: RECENT_WATCHED_VOD_MEDIA_TYPES;
		const filterKey =
			mediaFilter === 'livetv'
				? 'livetv'
				: mediaFilter === 'video'
					? 'vod'
					: includeLiveTv
						? 'tv'
						: 'vod';
		return {
			key: `${queryKeys.liveRecent(sid)}:${filterKey}`,
			enabled: !authStore.isUnlinkedUser && showRecent && !capabilitiesStore.awaitingInitialLoad,
			keepPreviousData: true,
			fallbackError: 'Failed to load recent plays',
			fetcher: (signal) =>
				api
					.GET('/api/v1/history', {
						params: {
							query: {
								page: 1,
								pageSize: RECENT_PLAYS_LIMIT,
								sortBy: 'stopped_at',
								sortDir: 'desc',
								includeTotal: false,
								mediaType: [...mediaTypes],
								...(sid ? { serverId: sid } : {})
							}
						},
						signal
					})
					.then(unwrap)
					.then((res) =>
						res.items.filter((item) => {
							if (isTrackMedia(item.mediaType)) return false;
							if (mediaFilter === 'livetv') return isLiveTvMedia(item.mediaType);
							if (mediaFilter === 'video') return !isLiveTvMedia(item.mediaType);
							return includeLiveTv || !isLiveTvMedia(item.mediaType);
						})
					),
			onSuccess: (nextItems) => {
				const scopeKey = `${sid ?? '__all__'}:${mediaFilter}`;
				if (pendingStreamStop && pendingStreamStop.scopeKey === scopeKey) {
					const { previousSeen, previousTopId, allowRetry } = pendingStreamStop;
					const newlyArrived = nextItems
						.filter((item) => !previousSeen.has(item.id))
						.map((item) => item.id);
					if (newlyArrived.length > 0) {
						pendingStreamStop = null;
						clearRecentArrivals();
						recentArrivals = new Set(newlyArrived);
						recentArrivalsTimer = setTimeout(() => {
							recentArrivalsTimer = null;
							recentArrivals = new Set();
						}, 950);
					} else if (allowRetry && (nextItems[0]?.id ?? null) === previousTopId) {
						pendingStreamStop = { scopeKey, previousTopId, previousSeen, allowRetry: false };
						clearRecentRetryTimer();
						recentRetryTimer = setTimeout(() => {
							recentRetryTimer = null;
							void invalidateMiruQueries('live:recent:');
						}, 550);
					} else {
						pendingStreamStop = null;
					}
				}
				recentBaselineScope = scopeKey;
				seenRecentIds = new Set(nextItems.map((item) => item.id));
			}
		};
	});

	if (recentPlaysQuery.data !== null) {
		recentBaselineScope = untrack(() => `${selectedServerId ?? '__all__'}:${activeMediaTypeFilter}`);
		seenRecentIds = new Set(recentPlaysQuery.data.map((item) => item.id));
	}

	const recentPlays = $derived(recentPlaysQuery.data ?? []);
	const hasLoadedRecent = $derived(recentPlaysQuery.hasLoaded);
	const loadingRecent = $derived(
		recentPlaysQuery.loading || (capabilitiesStore.awaitingInitialLoad && !hasLoadedRecent)
	);
	const refreshingRecent = $derived(recentPlaysQuery.refreshing);
	const recentError = $derived(recentPlaysQuery.error);

	const playDetailQuery = createMiruQuery<HistoryDetailResponse>(() => {
		const id = selectedPlayId;
		return {
			key: playDetailOpen && id ? queryKeys.historyDetail(id) : null,
			enabled: playDetailOpen && id !== null,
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
	const playDetail = $derived(playDetailQuery.data);
	const playDetailLoading = $derived(playDetailQuery.loading);
	const playDetailError = $derived(playDetailQuery.error);

	function openPlayDetail(play: HistoryItemDto) {
		selectedPlayId = play.id;
		playDetailOpen = true;
	}

	/** Close the sheet first: its focus trap and dismiss handling do not work around a dialog on top of it. */
	async function openMediaFromPlayDetail(
		ratingKey: string,
		meta?: {
			serverId?: string | null;
			mediaAvailable?: boolean | null;
			title?: string | null;
			serverName?: string | null;
		}
	) {
		playDetailOpen = false;
		await tick();
		const sid = meta?.serverId?.trim();
		void mediaDetailsModal.open(ratingKey, {
			...(sid ? { serverId: sid } : {}),
			mediaAvailable: meta?.mediaAvailable,
			title: meta?.title,
			serverName: meta?.serverName
		});
	}

	const analyticsHref = $derived.by(() => {
		const params = new URLSearchParams();
		if (selectedServerId) params.set('serverId', selectedServerId);
		if (activeMediaTypeFilter === 'video') {
			for (const t of RECENT_WATCHED_VOD_MEDIA_TYPES) params.append('mediaType', t);
		} else if (activeMediaTypeFilter === 'livetv') {
			params.append('mediaType', 'live_tv');
		}
		const qs = params.toString();
		return qs ? `/history?${qs}` : '/history';
	});

	$effect(() => {
		const scopeKey = `${selectedServerId ?? '__all__'}:${activeMediaTypeFilter}`;
		const unlinked = authStore.isUnlinkedUser;
		untrack(() => {
			if (unlinked) {
				pendingStreamStop = null;
				clearRecentArrivals();
				clearRecentRetryTimer();
				recentBaselineScope = null;
				seenRecentIds = new Set();
				return;
			}
			if (recentBaselineScope !== null && recentBaselineScope !== scopeKey) {
				pendingStreamStop = null;
				clearRecentArrivals();
				clearRecentRetryTimer();
			}
		});
	});

	let prevVideoStreamKeys = new Set<string>();
	$effect(() => {
		const includeLiveTv = capabilitiesStore.liveTvEnabled;
		const videoKeys = new Set(
			streamsStore.streams
				.filter((s) => !isTrackMedia(s.media.mediaType) && (includeLiveTv || !isLiveTvMedia(s.media.mediaType)))
				.map((s) => streamKey(s))
		);
		const stoppedAnyVideo = Array.from(prevVideoStreamKeys).some((key) => !videoKeys.has(key));
		prevVideoStreamKeys = videoKeys;
		if (stoppedAnyVideo) {
			untrack(() => {
				if (authStore.isUnlinkedUser || !showRecentlyWatched) return;
				const scopeKey = `${selectedServerId ?? '__all__'}:${activeMediaTypeFilter}`;
				if (hasLoadedRecent && recentBaselineScope === scopeKey) {
					pendingStreamStop = {
						scopeKey,
						previousTopId: recentPlays[0]?.id ?? null,
						previousSeen: new Set(seenRecentIds),
						allowRetry: true
					};
				}
				clearRecentRetryTimer();
				void invalidateMiruQueries('live:recent:');
			});
		}
	});

	$effect(() => {
		if (
			selectedServerId &&
			serversStore.loaded &&
			!liveFilterServers.some((server) => server.id === selectedServerId)
		) {
			selectServer(null);
		}
	});

	$effect.pre(() => {
		const streams = streamsStore.streams;
		const currentKeys = new Set<string>();
		let maxOrder = nextTieBreakSeq;
		const existingOrder = untrack(() => streamTieBreakOrder);
		for (const s of streams) {
			const key = streamKey(s);
			currentKeys.add(key);
			const ord = existingOrder.get(key) ?? s.startedAtMs;
			if (ord > maxOrder) maxOrder = ord;
		}

		let changed = false;
		let nextOrder: Map<string, number> | null = null;
		const ensureMutable = () => {
			if (!nextOrder) nextOrder = new Map(existingOrder);
			return nextOrder;
		};

		for (const s of streams) {
			const key = streamKey(s);
			const isPaused = (s.state || 'playing').toLowerCase() === 'paused';
			const prevPaused = prevPausedStateByKey.get(key);
			if (prevPaused !== undefined && prevPaused !== isPaused) {
				maxOrder += 1;
				nextTieBreakSeq = maxOrder;
				ensureMutable().set(key, maxOrder);
				changed = true;
			}
			prevPausedStateByKey.set(key, isPaused);
		}

		for (const key of prevPausedStateByKey.keys()) {
			if (!currentKeys.has(key)) {
				prevPausedStateByKey.delete(key);
				if (existingOrder.has(key)) {
					ensureMutable().delete(key);
					changed = true;
				}
			}
		}

		if (changed && nextOrder) {
			streamTieBreakOrder = nextOrder;
		}
	});

	function lockStreamsGridOrder() {
		if (!frozenOrderKeys && sortedVisibleStreams.length > 1) {
			frozenOrderKeys = sortedVisibleStreams.map((s) => streamKey(s));
		}
	}

	function handleStreamsFocusIn() {
		streamsGridFocusInside = true;
		lockStreamsGridOrder();
	}

	function handleStreamsFocusOut(event: FocusEvent) {
		const nextTarget = event.relatedTarget as Node | null;
		if (!nextTarget || !streamsRegionEl?.contains(nextTarget)) {
			streamsGridFocusInside = false;
			if (!streamsGridPointerOver) frozenOrderKeys = null;
		}
	}

	$effect(() => {
		const grids = [streamsGridEl, liveTvGridEl, musicGridEl].filter(
			(el): el is HTMLDivElement => el !== null
		);
		if (hoveredGridEl && !grids.includes(hoveredGridEl)) {
			hoveredGridEl = null;
			streamsGridPointerOver = false;
			if (!streamsGridFocusInside) frozenOrderKeys = null;
		}
		if (grids.length === 0) return;
		const onEnter = (event: PointerEvent) => {
			hoveredGridEl = event.currentTarget as HTMLDivElement;
			streamsGridPointerOver = true;
			lockStreamsGridOrder();
		};
		const onLeave = (event: PointerEvent) => {
			if (hoveredGridEl === null || hoveredGridEl === event.currentTarget) {
				hoveredGridEl = null;
				streamsGridPointerOver = false;
				if (!streamsGridFocusInside) frozenOrderKeys = null;
			}
		};
		for (const el of grids) {
			el.addEventListener('pointerenter', onEnter);
			el.addEventListener('pointerleave', onLeave);
		}
		return () => {
			for (const el of grids) {
				el.removeEventListener('pointerenter', onEnter);
				el.removeEventListener('pointerleave', onLeave);
			}
		};
	});
	const visibleBandwidth = $derived.by(() =>
		selectedServerId === null
			? streamsStore.visibleBandwidthTotals
			: computeStreamBandwidthTotals(visibleStreams)
	);
	const visibleTotalBandwidthKbps = $derived(visibleBandwidth.total);
	const visibleLanBandwidthKbps = $derived(visibleBandwidth.lan);
	const visibleWanBandwidthKbps = $derived(visibleBandwidth.wan);

	const selectedServer = $derived(selectedServerId ? serversStore.byId(selectedServerId) : null);
	const selectedServerName = $derived(selectedServer?.name ?? null);
	const scopedConfiguredServers = $derived.by(() => {
		if (selectedServerId) {
			return selectedServer && selectedServer.configured ? [selectedServer] : [];
		}
		return serversStore.configuredServers;
	});
	const offlineScopedServers = $derived(
		serversStore.loaded && !serversStore.stale
			? scopedConfiguredServers.filter((server) => !server.reachable)
			: []
	);
	const scopedAllOffline = $derived(
		scopedConfiguredServers.length > 0 &&
			offlineScopedServers.length === scopedConfiguredServers.length
	);
	const partialOutage = $derived(
		!selectedServerId && offlineScopedServers.length > 0 && !scopedAllOffline
	);
	const offlineServerNames = $derived(
		offlineScopedServers
			.map((server) => serversStore.disambiguatedNamesById.get(server.id) ?? server.name)
			.join(', ')
	);
	const canManualReconnect = $derived(
		streamsStore.status === 'reconnecting' || streamsStore.status === 'offline'
	);
	const hasNoConfiguredServers = $derived(
		serversStore.loaded && serversStore.configuredServers.length === 0
	);
	const noConfiguredServers = $derived(authStore.isAdmin && hasNoConfiguredServers);
	const suppressEmptySetupPanels = $derived(
		noConfiguredServers && visibleStreams.length === 0 && recentPlays.length === 0
	);

	const connection = $derived(describeLiveConnection(streamsStore.status));
	const pageConnectionBadge = $derived.by(() => {
		if (connection.live && hasNoConfiguredServers) {
			return {
				tone: 'neutral' as const,
				pulse: false,
				label: 'No servers',
				title: 'No media servers configured yet'
			};
		}
		if (connection.live && scopedAllOffline) {
			return {
				tone: 'danger' as const,
				pulse: false,
				label: 'Offline',
				title: selectedServerName
					? `Connected to Miru, but ${selectedServerName} is offline`
					: 'Connected to Miru, but all configured media servers are offline'
			};
		}
		if (connection.live && partialOutage) {
			return {
				tone: 'warning' as const,
				pulse: false,
				label: 'Degraded',
				title: `${offlineServerNames} ${offlineScopedServers.length === 1 ? 'is' : 'are'} offline`
			};
		}
		return {
			tone: connection.tone,
			pulse: connection.live,
			label: connection.label,
			title: undefined
		};
	});
	/** True when AppShell's mobile top bar already renders the exact same status pill at < md. */
	const mobileStatusMatchesAppShell = $derived(
		connection.live && (!selectedServerId || (!scopedAllOffline && !partialOutage))
	);
	let refreshError = $state<string | null>(null);
	let nowMs = $state(Date.now());

	// Ticks only while the page is not live and visible, to say how old what it shows is
	$effect(() => {
		if (connection.live) return;
		nowMs = Date.now();
		const timer = setInterval(() => {
			if (typeof document !== 'undefined' && document.visibilityState === 'hidden') return;
			nowMs = Date.now();
		}, 1_000);
		const onVisibility = () => {
			if (document.visibilityState === 'visible') {
				nowMs = Date.now();
			}
		};
		if (typeof document !== 'undefined') {
			document.addEventListener('visibilitychange', onVisibility);
		}
		return () => {
			clearInterval(timer);
			if (typeof document !== 'undefined') {
				document.removeEventListener('visibilitychange', onVisibility);
			}
		};
	});

	const compactIdleViewer = $derived(
		!authStore.isAdmin && connection.live && !scopedAllOffline && visibleStreams.length === 0
	);
	const showLiveSummaryCard = $derived(authStore.isAdmin || visibleStreams.length > 1);

	const lastUpdateLabel = $derived(
		connection.live || streamsStore.lastEventAtMs === null
			? null
			: formatRelativeTime(streamsStore.lastEventAtMs, nowMs, preferencesStore.prefs)
	);
	const liveAnnouncerText = $derived.by(() => {
		if (!connection.live) return `Live updates ${connection.label.toLowerCase()}.`;
		if (scopedAllOffline) {
			return selectedServerName ? `${selectedServerName} is offline.` : 'All media servers are offline.';
		}
		const latestCompleted = terminations.completedNotices[terminations.completedNotices.length - 1];
		const completedPrefix = latestCompleted ? `Stopped ${latestCompleted.label}. ` : '';
		const count = visibleStreams.length;
		const buffering = visibleStreams.filter((s) => s.state.toLowerCase() === 'buffering').length;
		const base = count === 0 ? 'No active streams.' : `${formatCount(count, 'active stream', 'active streams')}.`;
		return `${completedPrefix}${buffering > 0 ? `${base} ${buffering} buffering.` : base}`;
	});

	async function triggerManualRefresh() {
		if (manualRefreshing) return;
		manualRefreshing = true;
		refreshError = null;
		try {
			if (canManualReconnect) {
				streamsStore.reconnectNow();
				if (!authStore.isUnlinkedUser && showRecentlyWatched) {
					await Promise.allSettled([recentPlaysQuery.refetch()]);
				}
				return;
			}
			const tasks: Promise<unknown>[] = [];
			if (connection.live) {
				tasks.push(streamsStore.refresh());
			}
			if (!authStore.isUnlinkedUser && showRecentlyWatched) {
				tasks.push(recentPlaysQuery.refetch());
			}
			const results = await Promise.allSettled(tasks);
			if (results.some((result) => result.status === 'rejected')) {
				refreshError = 'Refresh failed';
			} else if (connection.live) {
				flashRefreshNotice();
			}
		} finally {
			manualRefreshing = false;
		}
	}

	const hasPlayingStream = $derived(
		connection.live &&
			!scopedAllOffline &&
			!partialOutage &&
			visibleStreams.some((s) => s.state.toLowerCase() !== 'paused')
	);
	const videoBandwidthKbps = $derived(
		videoStreams.reduce((sum, s) => sum + (s.technical.bandwidthKbps ?? 0), 0)
	);
	const liveTvBandwidthKbps = $derived(
		liveTvStreams.reduce((sum, s) => sum + (s.technical.bandwidthKbps ?? 0), 0)
	);
	const musicBandwidthKbps = $derived(
		musicStreams.reduce((sum, s) => sum + (s.technical.bandwidthKbps ?? 0), 0)
	);
	const showHeaderControlsRow = $derived(
		!authStore.isUnlinkedUser && !suppressEmptySetupPanels && liveFilterServers.length > 1
	);

	const orderPausedDiverged = $derived.by(() => {
		if (!frozenOrderKeys || frozenOrderKeys.length <= 1) return false;
		const currentKeys = visibleStreams.map((s) => streamKey(s));
		const targetKeys = sortedVisibleStreams.map((s) => streamKey(s));
		if (currentKeys.length !== targetKeys.length) return false;
		return currentKeys.some((key, idx) => key !== targetKeys[idx]);
	});

	function cycleServerFilter() {
		if (liveFilterServers.length <= 1) return;
		if (!selectedServerId) {
			selectServer(liveFilterServers[0].id);
			return;
		}
		const idx = liveFilterServers.findIndex((server) => server.id === selectedServerId);
		if (idx === -1 || idx + 1 >= liveFilterServers.length) {
			selectServer(null);
		} else {
			selectServer(liveFilterServers[idx + 1].id);
		}
	}

	function handleLiveKeydown(event: KeyboardEvent) {
		if (
			event.defaultPrevented ||
			event.metaKey ||
			event.ctrlKey ||
			event.altKey ||
			event.shiftKey
		) {
			return;
		}
		if (isEditableElement(event.target) || isEditableElement(document.activeElement)) {
			return;
		}
		if (terminateSheetOpen || playDetailOpen || hasOpenDialog()) return;

		const key = event.key.toLowerCase();
		if (key === 'r') {
			void triggerManualRefresh();
			return;
		}
		if (key === 'escape' && frozenOrderKeys !== null) {
			frozenOrderKeys = null;
			return;
		}
		if (authStore.isUnlinkedUser || suppressEmptySetupPanels || liveFilterServers.length <= 1) {
			return;
		}
		if (key === 's') {
			cycleServerFilter();
			return;
		}
		if (key === '0') {
			selectServer(null);
			return;
		}
		if (key >= '1' && key <= '9') {
			const target = liveFilterServers[Number(key) - 1];
			if (target) {
				selectServer(target.id);
			}
		}
	}
</script>

<svelte:window onkeydown={handleLiveKeydown} />

<svelte:head>
	<title>Live Activity · Miru</title>
</svelte:head>

<div class="sr-only" aria-live="polite" aria-atomic="true" data-testid="live-streams-announcer">
	{liveAnnouncerText}
</div>

<div class="live-dashboard flex flex-col gap-3.5 sm:gap-[1.125rem]">
	<div
		data-testid="page-header"
		class="live-header flex flex-col gap-2.5 sm:gap-3"
		data-live={!authStore.isUnlinkedUser && hasPlayingStream ? 'true' : undefined}
		data-refreshing={manualRefreshing || refreshNoticeVisible ? 'true' : undefined}
	>
		<div class="flex flex-wrap items-center justify-between gap-x-4 gap-y-2">
			<div class="flex min-w-0 flex-wrap items-center gap-2.5">
				<h1 class="font-display text-2xl font-bold tracking-wide text-balance text-fg-primary sm:text-3xl">
					Live Activity
				</h1>
				<span
					class={cn(
						'items-center gap-2',
						mobileStatusMatchesAppShell && !refreshNoticeVisible && !refreshError
							? 'hidden md:inline-flex'
							: 'inline-flex'
					)}
					data-testid="live-page-connection"
					data-status={streamsStore.status}
				>
					<StatusBadge
						tone={pageConnectionBadge.tone}
						pulse={pageConnectionBadge.pulse}
						title={pageConnectionBadge.title}
						class={mobileStatusMatchesAppShell ? 'hidden md:inline-flex' : undefined}
					>
						{pageConnectionBadge.label}
					</StatusBadge>
					{#if refreshError}
						<span
							role="alert"
							data-testid="live-refresh-error"
							class="text-xs font-medium text-danger"
						>
							{refreshError}
						</span>
					{:else if refreshNoticeVisible}
						<span
							data-testid="live-refreshed-indicator"
							class="animate-fade-in text-xs font-medium text-fg-secondary"
						>
							Refreshed
						</span>
					{:else if !connection.live && lastUpdateLabel}
						<span class="text-xs text-fg-secondary">Last update {lastUpdateLabel}</span>
					{/if}
				</span>
			</div>

			{#if !authStore.isUnlinkedUser && !suppressEmptySetupPanels}
				<div class="order-2 shrink-0 md:order-3">
					<Button
						variant="ghost"
						size="sm"
						disabled={manualRefreshing}
						onclick={() => void triggerManualRefresh()}
						title={canManualReconnect ? 'Reconnect (R)' : 'Refresh (R)'}
						aria-keyshortcuts="r"
						data-testid="live-refresh-button"
						class="h-11 w-11 px-0 text-fg-muted hover:text-fg-primary sm:h-8 sm:w-auto sm:px-2.5"
					>
						<RefreshCw
							class={cn('h-4 w-4 shrink-0 sm:h-3.5 sm:w-3.5', manualRefreshing && 'animate-spin')}
							aria-hidden="true"
						/>
						<span class="sr-only sm:not-sr-only">{canManualReconnect ? 'Reconnect' : 'Refresh'}</span>
					</Button>
				</div>
			{/if}

			{#if showHeaderControlsRow}
				<div class="order-3 w-full md:order-2 md:ml-auto md:w-auto">
					{#if serverFilterBarLoader.Component}
						{@const ServerFilterBar = serverFilterBarLoader.Component}
						<ServerFilterBar servers={liveFilterServers} {selectedServerId} onchange={selectServer} align="end" />
					{:else if serverFilterBarLoader.error}
						<LazyLoadFallback
							variant="inline"
							label="server filter"
							error={serverFilterBarLoader.error}
							onretry={() => void serverFilterBarLoader.retry()}
						/>
					{/if}
				</div>
			{/if}
		</div>
	</div>

	{#if authStore.isUnlinkedUser}
		<UnlinkedUserEmptyState context="live streams and playback activity" />
	{:else}
		{#if suppressEmptySetupPanels}
			<EmptyState
				icon={Server}
				title="Connect your Media Server"
				description="Add a media server in Admin to monitor live streams, bandwidth, and playback history."
				action={{ label: 'Connect in Admin', href: '/admin', variant: 'primary' }}
				class="py-12"
			/>
		{:else if noConfiguredServers}
			<div class="flex flex-wrap items-center justify-between gap-3 rounded-xl border border-accent/40 bg-accent-soft/50 px-4 py-3 text-xs">
				<div class="flex items-center gap-2.5">
					<Server class="h-4 w-4 shrink-0 text-accent-hi" aria-hidden="true" />
					<div>
						<p class="font-heading font-semibold text-fg-primary">Connect your Media Server</p>
						<p class="text-pretty text-fg-secondary">Connect a media server in Admin to start tracking live streams.</p>
					</div>
				</div>
				<a
					href="/admin"
					class={buttonVariants({ variant: 'primary', size: 'sm' })}
				>
					<Link2 class="h-3.5 w-3.5" aria-hidden="true" />
					Connect in Admin
				</a>
			</div>
		{/if}

		{#if !suppressEmptySetupPanels}
			{#if !connection.live && streamsStore.lastEventAtMs !== null && visibleStreams.length > 0}
				<!-- Hoisted above LiveSummaryCard so stale telemetry is clearly flagged before numbers are read.
				     Keep role="status" on static copy only so the 1 Hz age counter doesn't spam screen readers. -->
				<div
					class="flex flex-wrap items-start justify-between gap-3 rounded-xl border border-warning/40 bg-warning-soft px-3.5 py-2.5 text-xs"
					data-testid="live-stale-notice"
				>
					<div class="flex min-w-0 items-start gap-2.5">
						<WifiOff class="mt-0.5 h-4 w-4 shrink-0 text-warning" aria-hidden="true" />
						<div>
							<p role="status" class="font-heading font-semibold text-fg-primary">
								Not receiving live updates
								<span class="sr-only">
									{streamsStore.status === 'offline'
										? 'Live updates are offline.'
										: 'Miru is reconnecting and will catch up on its own.'}
								</span>
							</p>
							<p class="mt-0.5 text-pretty text-fg-secondary">
								This shows what was playing {lastUpdateLabel}.
								{streamsStore.status === 'offline'
									? 'Live updates are offline.'
									: 'Miru is reconnecting and will catch up on its own.'}
							</p>
						</div>
					</div>
					{#if canManualReconnect}
						<Button
							variant="outline"
							size="sm"
							onclick={() => streamsStore.reconnectNow()}
							class="shrink-0"
						>
							Reconnect now
						</Button>
					{/if}
				</div>
			{/if}

			{#if connection.live && partialOutage}
				<div
					role="status"
					data-testid="live-partial-outage-notice"
					class="flex flex-wrap items-start justify-between gap-3 rounded-xl border border-warning/40 bg-warning-soft px-3.5 py-2.5 text-xs"
				>
					<div class="flex min-w-0 items-start gap-2.5">
						<CircleAlert class="mt-0.5 h-4 w-4 shrink-0 text-warning" aria-hidden="true" />
						<div>
							<p class="font-heading font-semibold text-fg-primary">
								{offlineScopedServers.length === 1
									? `${offlineServerNames} is offline`
									: `${offlineScopedServers.length} media servers are offline`}
							</p>
							<p class="mt-0.5 text-pretty text-fg-secondary">
								{#if !showLiveSummaryCard || compactIdleViewer}
									Streams from {offlineServerNames} are currently unavailable.
								{:else}
									Active counts and streams exclude unreachable
									{offlineScopedServers.length === 1 ? ' server' : ` servers (${offlineServerNames})`}.
								{/if}
							</p>
						</div>
					</div>
					{#if authStore.isAdmin}
						<a href="/admin" class={buttonVariants({ variant: 'outline', size: 'sm' })}>
							Check servers
						</a>
					{/if}
				</div>
			{/if}

			{#if compactIdleViewer}
				<section
					aria-label="Active Streams"
					data-testid="viewer-idle-strip"
					class="flex items-center gap-2.5 rounded-xl border border-border bg-surface px-4 py-3 text-xs text-fg-secondary"
				>
					<Tv class="h-4 w-4 shrink-0 text-fg-muted" aria-hidden="true" />
					<span class="font-heading font-semibold text-fg-primary">No active streams right now</span>
					<span class="hidden sm:inline">· Streams appear here automatically as playback starts.</span>
				</section>
			{:else}
				{#if showLiveSummaryCard}
					<LiveSummaryCard
						streams={visibleStreams}
						totalCount={visibleStreams.length}
						totalBandwidthKbps={visibleTotalBandwidthKbps}
						lanBandwidthKbps={visibleLanBandwidthKbps}
						wanBandwidthKbps={visibleWanBandwidthKbps}
						stale={!connection.live || scopedAllOffline}
						offline={connection.live && scopedAllOffline}
						hydrated={streamsStore.lastEventAtMs !== null}
						selectedTriage={activeTriageFilter}
						onSelectTriage={(next) => (selectedTriageFilter = next)}
					/>
				{/if}

				<!-- Active Video, Live TV & Music Streams Region -->
				<div
					bind:this={streamsRegionEl}
					onfocusin={handleStreamsFocusIn}
					onfocusout={handleStreamsFocusOut}
					class="flex flex-col gap-4 sm:gap-5"
				>
					{#if mediaFilterOptions.length > 0 || activeTriageFilter !== null}
						<div class="-mb-1.5 flex flex-wrap items-center gap-2 sm:-mb-2">
							{#if mediaFilterOptions.length > 0}
								<SegmentedControl
									options={mediaFilterOptions}
									value={activeMediaTypeFilter}
									onchange={(next) => (selectedMediaType = next)}
									label="Filter active streams and recently watched by media type"
									surface="canvas"
									variant="subtle"
									activeTone={activeMediaTypeFilter === 'all' ? 'neutral' : 'accent'}
									mobileTouchTarget
									testId="live-media-type-filter"
									class="self-start"
								/>
							{/if}
							{#if activeTriageFilter}
								<button
									type="button"
									data-testid="live-triage-filter-chip"
									onclick={() => (selectedTriageFilter = null)}
									class="inline-flex min-h-11 cursor-pointer items-center gap-1.5 rounded-lg border border-accent/60 bg-accent-soft px-2.5 py-1 font-heading text-xs font-semibold text-accent-hi transition-colors hover:border-accent focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:min-h-8"
								>
									<span>Delivery: {TRIAGE_LABELS[activeTriageFilter]}</span>
									<X class="h-3.5 w-3.5 shrink-0" aria-hidden="true" />
									<span class="sr-only">Clear delivery filter</span>
								</button>
							{/if}
						</div>
					{/if}

					{#if triageEmptyForMediaFilter && activeTriageFilter}
						<div class="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-dashed border-border-strong bg-surface/50 px-4 py-3 text-xs text-fg-secondary">
							<span class="text-pretty">No {TRIAGE_LABELS[activeTriageFilter]} streams in this media category.</span>
							<Button
								variant="outline"
								size="sm"
								onclick={() => {
									selectedMediaType = 'all';
									selectedTriageFilter = null;
								}}
							>
								Show all streams
							</Button>
						</div>
					{/if}
					{#each terminations.completedNotices as completed (completed.key)}
						<div
							data-testid="termination-completed-notice"
							class="animate-fade-up flex items-center justify-between gap-3 rounded-xl border border-success/40 bg-success-soft px-3.5 py-2 text-xs"
						>
							<div class="flex min-w-0 items-center gap-2">
								<CheckCircle2 aria-hidden="true" class="h-4 w-4 shrink-0 text-success" />
								<p class="truncate font-heading font-semibold text-fg-primary">
									Stopped {completed.label}
								</p>
							</div>
							<button
								type="button"
								onclick={() => terminations.dismissCompleted(completed.key)}
								aria-label="Dismiss stopped stream notice"
								class="-mr-1.5 inline-flex h-11 w-11 shrink-0 cursor-pointer items-center justify-center rounded-lg text-fg-muted transition-colors hover:bg-surface hover:text-fg-primary sm:-mr-1 sm:h-8 sm:w-8 focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring"
							>
								<X class="h-3.5 w-3.5" aria-hidden="true" />
							</button>
						</div>
					{/each}

					{#if orderPausedDiverged}
						<div
							role="status"
							data-testid="live-order-paused-notice"
							class="animate-fade-in flex flex-wrap items-center justify-between gap-2 rounded-xl border border-border-strong bg-elevated/80 px-3.5 py-2 text-xs"
						>
							<span class="text-pretty text-fg-secondary">
								Stream order paused while inspecting — priority changed.
							</span>
							<Button
								variant="outline"
								size="sm"
								onclick={() => {
									frozenOrderKeys = null;
								}}
								class="min-h-11 sm:min-h-7"
							>
								Update order
							</Button>
						</div>
					{/if}

					{#if showFilteredVideoSection}
						<section
							id="live-section-video"
							use:smoothResize={{ enabled: detailsTransitionCount === 0, clip: false }}
							in:streamCardIn={{ duration: 180 }}
							class="flex scroll-mt-20 flex-col gap-3 md:scroll-mt-6"
						>
							<div class="live-section-head">
								<div class="flex items-center gap-2">
									{#if displayedVideoStreams.length > 0 && hasMultipleStreamSections}
										<Tv class="h-4 w-4 shrink-0 text-fg-muted" aria-hidden="true" />
									{/if}
									<h2 class="font-heading text-base font-semibold text-fg-primary tabular-nums">
										{#if connection.live && scopedAllOffline && visibleStreams.length === 0}
											Active Streams
										{:else if visibleStreams.length === 0}
											Active Streams ({visibleStreams.length})
										{:else if hasMultipleStreamSections}
											Video Streams ({displayedVideoStreams.length})
										{:else}
											Active Streams ({displayedVideoStreams.length})
										{/if}
									</h2>
								</div>
								{#if videoBandwidthKbps > 0 && (displayedVideoStreams.length >= 2 || hasMultipleStreamSections)}
									<span class="live-section-meta">
										{formatBandwidthKbps(videoBandwidthKbps)}<span class="sr-only"> total bandwidth</span>
									</span>
								{/if}
							</div>

							<div class="grid">
								{#if visibleStreams.length === 0}
									<div
										class="col-start-1 row-start-1"
										in:streamCardIn={{ duration: 200, delay: 40 }}
										out:streamCardOut={{ duration: 130 }}
									>
										{#if connection.live && scopedAllOffline}
											<EmptyState
												compact
												icon={WifiOff}
												title={selectedServerName
													? `${selectedServerName} is offline`
													: 'All media servers are offline'}
												description={authStore.isAdmin
													? selectedServerName
														? 'Miru cannot reach this server right now. Streams will resume automatically once it comes back online.'
														: 'Miru cannot reach any configured media servers right now. Streams will resume automatically once a server comes back online.'
													: selectedServerName
														? `${selectedServerName} is currently unavailable. Check back shortly or contact your server admin.`
														: 'Media servers are currently unavailable. Check back shortly or contact your server admin.'}
												action={authStore.isAdmin ? { label: 'Check in Admin', href: '/admin' } : undefined}
												class="rounded-xl border border-dashed border-danger/45 bg-danger-soft/40 py-7"
											/>
										{:else if connection.live}
											<EmptyState
												compact
												icon={scopeIsMusicOnly ? Headphones : Tv}
												title="No active streams right now"
												description="Streams appear here automatically as playback starts."
												class="rounded-xl border border-dashed border-border-strong bg-surface/50 py-7"
											/>
										{:else if streamsStore.lastEventAtMs !== null}
											<EmptyState
												compact
												icon={scopeIsMusicOnly ? Headphones : Tv}
												title="Live updates paused"
												description={streamsStore.status === 'offline'
													? `No streams were playing at the last update (${lastUpdateLabel}). Live updates are offline.`
													: `No streams were playing at the last update (${lastUpdateLabel}). Miru will update automatically once reconnected.`}
												action={canManualReconnect
													? { label: 'Reconnect now', onclick: () => streamsStore.reconnectNow() }
													: undefined}
												class="rounded-xl border border-dashed border-border-strong bg-surface/50 py-7"
											/>
										{:else}
											<EmptyState
												compact
												icon={scopeIsMusicOnly ? Headphones : Tv}
												title="Waiting for live updates"
												description={`Miru is ${connection.label.toLowerCase()}. Streams will appear here once connected.`}
												action={canManualReconnect
													? { label: 'Reconnect now', onclick: () => streamsStore.reconnectNow() }
													: undefined}
												class="rounded-xl border border-dashed border-border-strong bg-surface/50 py-7"
											/>
										{/if}
									</div>
								{:else}
									<div
										bind:this={streamsGridEl}
										data-testid="active-streams-grid"
										class={cn(
											'col-start-1 row-start-1 grid grid-cols-1 gap-4 xl:items-start',
											displayedVideoStreams.length > 1 && 'xl:grid-cols-2'
										)}
										out:streamCardOut={{ duration: 150 }}
									>
										{#each displayedVideoStreams as stream (`${stream.serverId}:${stream.sessionKey}:${stream.media.ratingKey}`)}
											<div
												in:streamCardIn
												out:streamCardOut
												animate:flip={miruFlip(240)}
											>
												<StreamCard
													{stream}
													stale={!connection.live}
													offline={streamsStore.status === 'offline'}
													onTerminate={authStore.isAdmin &&
													serversStore.supportsTermination(stream.serverId, stream.serverType)
														? openTerminateSheet
														: undefined}
													onResendTerminate={authStore.isAdmin &&
													serversStore.supportsTermination(stream.serverId, stream.serverType)
														? openTerminateSheet
														: undefined}
													terminating={terminations.isTerminating(streamKey(stream))}
													terminationNotice={terminations.getNotice(streamKey(stream))}
													onDetailsTransition={handleStreamDetailsTransition}
												/>
											</div>
										{/each}
									</div>
								{/if}
							</div>
						</section>
					{/if}

					{#if showFilteredMusicSection}
						<section
							id="live-section-music"
							use:smoothResize={{ enabled: detailsTransitionCount === 0, clip: false }}
							data-testid="music-streams-section"
							in:streamCardIn={{ duration: 180 }}
							class="flex scroll-mt-20 flex-col gap-3 md:scroll-mt-6"
						>
							<div class="live-section-head">
								<div class="flex items-center gap-2">
									<Headphones class="h-4 w-4 shrink-0 text-fg-muted" aria-hidden="true" />
									<h2 class="font-heading text-base font-semibold text-fg-primary tabular-nums">
										Music Streams ({displayedMusicStreams.length})
									</h2>
								</div>
								{#if musicBandwidthKbps > 0 && (displayedMusicStreams.length >= 2 || hasMultipleStreamSections)}
									<span class="live-section-meta">
										{formatBandwidthKbps(musicBandwidthKbps)}<span class="sr-only"> total bandwidth</span>
									</span>
								{/if}
							</div>

							<div
								bind:this={musicGridEl}
								data-testid="music-streams-grid"
								class={cn(
									'grid grid-cols-1 gap-4 xl:items-start',
									displayedMusicStreams.length > 1 && 'xl:grid-cols-2'
								)}
							>
								{#if musicStreamCardLoader.Component}
									{@const MusicStreamCard = musicStreamCardLoader.Component}
									{#each displayedMusicStreams as stream (`${stream.serverId}:${stream.sessionKey}:${stream.media.ratingKey}`)}
										<div
											in:streamCardIn
											out:streamCardOut
											animate:flip={miruFlip(240)}
										>
											<MusicStreamCard
												{stream}
												stale={!connection.live}
												offline={streamsStore.status === 'offline'}
												onTerminate={authStore.isAdmin &&
												serversStore.supportsTermination(stream.serverId, stream.serverType)
													? openTerminateSheet
													: undefined}
												onResendTerminate={authStore.isAdmin &&
												serversStore.supportsTermination(stream.serverId, stream.serverType)
													? openTerminateSheet
													: undefined}
												terminating={terminations.isTerminating(streamKey(stream))}
												terminationNotice={terminations.getNotice(streamKey(stream))}
												onDetailsTransition={handleStreamDetailsTransition}
											/>
										</div>
									{/each}
								{:else if musicStreamCardLoader.error}
									<LazyLoadFallback
										variant="panel"
										label="music stream cards"
										error={musicStreamCardLoader.error}
										onretry={() => void musicStreamCardLoader.retry()}
										class="col-span-full"
									/>
								{:else}
									{#each displayedMusicStreams as stream (`${stream.serverId}:${stream.sessionKey}:${stream.media.ratingKey}`)}
										<Skeleton rounded="xl" class="h-40 w-full rounded-2xl" />
									{/each}
								{/if}
							</div>
						</section>
					{/if}

					{#if showFilteredLiveTvSection}
						<section
							id="live-section-livetv"
							use:smoothResize={{ enabled: detailsTransitionCount === 0, clip: false }}
							data-testid="live-tv-streams-section"
							in:streamCardIn={{ duration: 180 }}
							class="flex scroll-mt-20 flex-col gap-3 md:scroll-mt-6"
						>
							<div class="live-section-head">
								<div class="flex items-center gap-2">
									<Radio class="h-4 w-4 shrink-0 text-fg-muted" aria-hidden="true" />
									<h2 class="font-heading text-base font-semibold text-fg-primary tabular-nums">
										Live TV ({displayedLiveTvStreams.length})
									</h2>
								</div>
								{#if liveTvBandwidthKbps > 0 && (displayedLiveTvStreams.length >= 2 || hasMultipleStreamSections)}
									<span class="live-section-meta">
										{formatBandwidthKbps(liveTvBandwidthKbps)}<span class="sr-only"> total bandwidth</span>
									</span>
								{/if}
							</div>

							<div
								bind:this={liveTvGridEl}
								data-testid="live-tv-streams-grid"
								class={cn(
									'grid grid-cols-1 gap-4 xl:items-start',
									displayedLiveTvStreams.length > 1 && 'xl:grid-cols-2'
								)}
							>
								{#each displayedLiveTvStreams as stream (`${stream.serverId}:${stream.sessionKey}:${stream.media.ratingKey}`)}
									<div
										in:streamCardIn
										out:streamCardOut
										animate:flip={miruFlip(240)}
									>
										<StreamCard
											{stream}
											stale={!connection.live}
											offline={streamsStore.status === 'offline'}
											onTerminate={authStore.isAdmin &&
											serversStore.supportsTermination(stream.serverId, stream.serverType)
												? openTerminateSheet
												: undefined}
											onResendTerminate={authStore.isAdmin &&
											serversStore.supportsTermination(stream.serverId, stream.serverType)
												? openTerminateSheet
												: undefined}
											terminating={terminations.isTerminating(streamKey(stream))}
											terminationNotice={terminations.getNotice(streamKey(stream))}
											onDetailsTransition={handleStreamDetailsTransition}
										/>
									</div>
								{/each}
							</div>
						</section>
					{/if}
				</div>
			{/if}

			{#if showRecentlyWatched}
				<div id="live-section-recent" class="scroll-mt-20 md:scroll-mt-6">
					<RecentlyWatchedPanel
						items={recentPlays}
						loading={hasLoadedRecent ? refreshingRecent : loadingRecent}
						error={recentError}
						onRetry={() => void recentPlaysQuery.refetch()}
						onOpenPlay={openPlayDetail}
						selectedPlayId={playDetailOpen ? selectedPlayId : null}
						{analyticsHref}
						filterLabel={recentWatchedFilterLabel}
						showUser={authStore.isAdmin}
						arrivedIds={recentArrivals}
						class="mt-2 border-t border-border pt-6 sm:mt-3 sm:pt-7"
					/>
				</div>
			{/if}

			<PersonalHighlightsPeek
				{selectedServerId}
				class="mt-1 border-t border-border/75 pt-5 sm:mt-2 sm:pt-6"
			/>
		{/if}
	{/if}
</div>

<Sheet
	bind:open={playDetailOpen}
	onOpenChange={(v) => (playDetailOpen = v)}
	title="Play Details"
	description="Stream quality, player, and session timing"
>
	{#if playDetailLoading || (!playDetailError && !playDetailContentLoader.Component && !playDetailContentLoader.error)}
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
	{:else if playDetailError}
		<div
			role="alert"
			class="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-danger/50 bg-danger-soft p-3 text-xs text-danger"
		>
			<span>{playDetailError}</span>
			<Button variant="outline" size="sm" onclick={() => void playDetailQuery.refetch()}>Retry</Button>
		</div>
	{:else if playDetailContentLoader.error}
		<LazyLoadFallback
			variant="panel"
			label="play details"
			error={playDetailContentLoader.error}
			onretry={() => void playDetailContentLoader.retry()}
		/>
	{:else if playDetail && playDetailContentLoader.Component}
		{@const PlayDetailContent = playDetailContentLoader.Component}
		<PlayDetailContent
			detail={playDetail}
			onopenMedia={(ratingKey, meta) => void openMediaFromPlayDetail(ratingKey, meta)}
		/>
	{/if}
</Sheet>

{#if authStore.isAdmin && terminateSheetLoader.Component}
	{@const TerminateStreamSheet = terminateSheetLoader.Component}
	<TerminateStreamSheet
		stream={terminateTarget}
		streamEnded={terminateStreamEnded}
		stale={!connection.live}
		offline={streamsStore.status === 'offline'}
		initialReason={terminateInitialReason}
		bind:open={terminateSheetOpen}
		onOpenChange={(v) => (terminateSheetOpen = v)}
		onTerminated={handleStreamTerminated}
	/>
{:else if authStore.isAdmin && terminateSheetOpen && terminateSheetLoader.error}
	<LazyLoadFallback
		variant="floating"
		label="stream termination sheet"
		error={terminateSheetLoader.error}
		onretry={() => void terminateSheetLoader.retry()}
		ondismiss={() => {
			terminateSheetOpen = false;
			terminateSheetLoader.reset();
		}}
	/>
{/if}

<style>
	@keyframes -global-miru-live-refresh-sweep {
		0% {
			transform: translateX(-110%);
			opacity: 0;
		}
		20% {
			opacity: 1;
		}
		100% {
			transform: translateX(130%);
			opacity: 0;
		}
	}

	.live-dashboard {
		--live-ease: cubic-bezier(0.16, 1, 0.3, 1);
	}

	.live-header {
		position: relative;
		overflow-x: clip;
	}

	.live-header::after {
		content: '';
		position: absolute;
		left: 0;
		right: 0;
		bottom: -1px;
		height: 2px;
		pointer-events: none;
		opacity: 0;
		background: linear-gradient(
			90deg,
			transparent 0%,
			color-mix(in srgb, var(--primary) 65%, transparent) 45%,
			var(--primary) 72%,
			transparent 100%
		);
	}

	.live-header[data-refreshing='true']::after {
		animation: miru-live-refresh-sweep 560ms var(--live-ease) both;
	}

	.live-section-head {
		display: flex;
		align-items: center;
		justify-content: space-between;
		gap: 0.75rem;
	}

	.live-section-meta {
		font-family: var(--font-mono);
		font-size: 0.75rem;
		font-variant-numeric: tabular-nums;
		color: var(--subtle-fg);
	}

	:global(:root[data-motion='reduced']) .live-header::after {
		display: none !important;
		animation: none !important;
	}

	@media (prefers-reduced-motion: reduce) {
		:global(:root:not([data-motion='full'])) .live-header::after {
			display: none !important;
			animation: none !important;
		}
	}
</style>
