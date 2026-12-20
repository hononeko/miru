<script lang="ts">
	import { tick } from 'svelte';
	import ArrowLeft from '@lucide/svelte/icons/arrow-left';
	import ArrowRight from '@lucide/svelte/icons/arrow-right';
	import BarChart3 from '@lucide/svelte/icons/bar-chart-3';
	import Disc3 from '@lucide/svelte/icons/disc-3';
	import Film from '@lucide/svelte/icons/film';
	import Music from '@lucide/svelte/icons/music';
	import Tv from '@lucide/svelte/icons/tv';
	import Clock from '@lucide/svelte/icons/clock';
	import Calendar from '@lucide/svelte/icons/calendar';
	import FolderOpen from '@lucide/svelte/icons/folder-open';
	import Play from '@lucide/svelte/icons/play';
	import HardDrive from '@lucide/svelte/icons/hard-drive';
	import Subtitles from '@lucide/svelte/icons/subtitles';
	import History from '@lucide/svelte/icons/history';
	import ExternalLink from '@lucide/svelte/icons/external-link';
	import AlertCircle from '@lucide/svelte/icons/alert-circle';
	import Archive from '@lucide/svelte/icons/archive';
	import ChevronDown from '@lucide/svelte/icons/chevron-down';
	import X from '@lucide/svelte/icons/x';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import Timestamp from '$components/ui/Timestamp.svelte';
	import Button, { buttonVariants } from '$components/ui/Button.svelte';
	import ProxiedImage from './ProxiedImage.svelte';
	import ServerBadge from './ServerBadge.svelte';
	import type { MediaRecentPlayDto, MediaSeerrRequestDto } from '$api/types';
	import { modalDialog } from '$lib/actions/modalDialog';
	import { sheetDrag } from '$lib/actions/sheetDrag';
	import { smoothResize } from '$lib/actions/smoothResize';
	import { modalBanner, prefersReducedMotion } from '$lib/motion';
	import {
		BACKDROP_SRCSET_BUCKETS,
		DEFAULT_BACKDROP_WIDTH,
		buildMediaArtworkSrcSet,
		buildProxiedImageUrl
	} from '$lib/artwork';
	import { evictCachedImageUrl, isCachedImageUrl, markCachedImageUrl } from '$lib/routeCache';
	import { MOBILE_VIEWPORT_QUERY, useMediaQuery } from '$lib/viewport';
	import { authStore } from '$stores/auth.svelte';
	import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
	import { preferencesStore } from '$stores/preferences.svelte';
	import { serversStore } from '$stores/servers.svelte';
	import {
		cn,
		formatAudioStreamSummary,
		formatBandwidthKbps,
		formatBytes,
		formatCalendarDate,
		formatClockMs,
		formatCodecFlow,
		formatCount,
		formatDateTime,
		formatDurationSec,
		formatIsoDateInTimeZone,
		formatPlayerNetwork,
		formatPlayerPlatformApp,
		formatResolutionLabel,
		formatStatPercent,
		formatSubtitleDecision,
		formatVideoStreamSummary,
		getDecisionMeta,
		mediaUserLabel,
		safeHttpUrl
	} from '$lib/utils';

	const titleId = 'media-details-modal-title';
	const SUBTITLE_PREVIEW_LIMIT = 6;
	const isMobile = useMediaQuery(MOBILE_VIEWPORT_QUERY);

	let dialogEl: HTMLDialogElement | undefined = $state();
	let modalBodyEl: HTMLDivElement | undefined = $state();
	let backdropImgEl: HTMLImageElement | undefined = $state();
	// Backdrop candidates that failed to load, so the hero falls back to the next one.
	let failedBackdrops = $state<string[]>([]);
	let loadedBackdropSrc = $state<string | null>(null);
	let showAllSubtitles = $state(false);
	let showAllSeerrRequests = $state(false);
	let expandedPlayId = $state<string | null>(null);
	let recentPlayTransitionCount = $state(0);
	let bodyScrolled = $state(false);
	let statusAnnouncement = $state('');
	let dismissAnimating = false;
	let lastResetItemKey: string | null = null;
	let stopRecentPlayScrollFollow: (() => void) | null = null;

	function scrollExpandedRowIntoView(rowEl: HTMLElement | null): void {
		const body = modalBodyEl;
		if (!body || !rowEl) return;
		const bodyRect = body.getBoundingClientRect();
		const rowRect = rowEl.getBoundingClientRect();
		const bottomOverflow = rowRect.bottom - (bodyRect.bottom - 16);
		if (bottomOverflow > 0) {
			const maxScrollDelta = Math.max(0, rowRect.top - (bodyRect.top + 12));
			const delta = Math.min(bottomOverflow, maxScrollDelta);
			if (delta > 0.5) {
				body.scrollTop += delta;
			}
		}
	}

	function startRecentPlayScrollFollow(panelEl: HTMLElement): void {
		stopRecentPlayScrollFollow?.();
		stopRecentPlayScrollFollow = null;
		const body = modalBodyEl;
		const rowEl = panelEl.closest('li');
		if (!body || !rowEl || typeof requestAnimationFrame !== 'function') return;

		let rafId: number | null = null;
		let stopped = false;

		const stop = () => {
			if (stopped) return;
			stopped = true;
			if (rafId !== null && typeof cancelAnimationFrame === 'function') {
				cancelAnimationFrame(rafId);
				rafId = null;
			}
			body.removeEventListener('wheel', stop);
			body.removeEventListener('touchstart', stop);
			if (stopRecentPlayScrollFollow === stop) {
				stopRecentPlayScrollFollow = null;
			}
		};

		const step = () => {
			if (stopped) return;
			scrollExpandedRowIntoView(rowEl);
			rafId = requestAnimationFrame(step);
		};

		body.addEventListener('wheel', stop, { passive: true });
		body.addEventListener('touchstart', stop, { passive: true });
		stopRecentPlayScrollFollow = stop;
		rafId = requestAnimationFrame(step);
	}

	function onRecentPlayIntroStart(event: Event) {
		recentPlayTransitionCount += 1;
		const panelEl = event.currentTarget;
		if (panelEl instanceof HTMLElement) {
			startRecentPlayScrollFollow(panelEl);
		}
	}

	function onRecentPlayIntroEnd(event: Event) {
		recentPlayTransitionCount = Math.max(0, recentPlayTransitionCount - 1);
		stopRecentPlayScrollFollow?.();
		const panelEl = event.currentTarget;
		if (panelEl instanceof HTMLElement) {
			scrollExpandedRowIntoView(panelEl.closest('li'));
		}
	}

	function onRecentPlayOutroStart() {
		recentPlayTransitionCount += 1;
	}

	function onRecentPlayOutroEnd() {
		recentPlayTransitionCount = Math.max(0, recentPlayTransitionCount - 1);
	}

	const data = $derived(mediaDetailsModal.data);
	const normalizedMediaType = $derived(data?.mediaType?.trim().toLowerCase() ?? '');
	const isTrack = $derived(normalizedMediaType === 'track');
	const isMusicMedia = $derived(
		normalizedMediaType === 'track' || normalizedMediaType === 'album' || normalizedMediaType === 'artist'
	);
	const isContainerMedia = $derived(
		normalizedMediaType === 'show' ||
			normalizedMediaType === 'season' ||
			normalizedMediaType === 'album' ||
			normalizedMediaType === 'artist'
	);
	const recentPlays = $derived(data?.recentPlays ?? []);
	const hasMoreRecentPlays = $derived(
		Boolean(data && data.playSummary.totalPlays > recentPlays.length)
	);
	const isArchived = $derived(Boolean(data?.removedFromServer));
	const isErrorOnly = $derived(Boolean(mediaDetailsModal.error && !data));
	const isColdLoading = $derived(Boolean(mediaDetailsModal.loading && !data));

	$effect(() => {
		const el = dialogEl;
		if (!el) return;
		if (mediaDetailsModal.isOpen && !el.open) {
			el.showModal();
			el.focus({ preventScroll: true });
		} else if (!mediaDetailsModal.isOpen && el.open) {
			el.close();
		}
	});

	$effect(() => {
		if (!mediaDetailsModal.isOpen) {
			lastResetItemKey = null;
			showAllSubtitles = false;
			showAllSeerrRequests = false;
			expandedPlayId = null;
			recentPlayTransitionCount = 0;
			bodyScrolled = false;
			statusAnnouncement = '';
			stopRecentPlayScrollFollow?.();
			return;
		}
		const itemKey = data ? `${data.serverId ?? ''}:${data.ratingKey}` : null;
		if (!itemKey || itemKey === lastResetItemKey) return;
		const hadPreviousItem = lastResetItemKey !== null;
		lastResetItemKey = itemKey;
		failedBackdrops = [];
		showAllSubtitles = false;
		showAllSeerrRequests = false;
		expandedPlayId = null;
		recentPlayTransitionCount = 0;
		bodyScrolled = false;
		stopRecentPlayScrollFollow?.();
		if (modalBodyEl) {
			modalBodyEl.scrollTop = 0;
		}
		if (data) {
			statusAnnouncement = `${data.title}, ${formatMediaTypeLabel(data.mediaType)}`;
			if (hadPreviousItem) {
				void tick().then(() => {
					dialogEl?.focus({ preventScroll: true });
				});
			}
		}
	});

	$effect(() => {
		if (!mediaDetailsModal.isOpen) return;
		if (mediaDetailsModal.refreshing) {
			statusAnnouncement = 'Loading media details…';
		} else if (isErrorOnly) {
			statusAnnouncement = 'Unable to load media details.';
			void tick().then(() => {
				dialogEl?.focus({ preventScroll: true });
			});
		}
	});

	function handleNativeClose() {
		if (mediaDetailsModal.isOpen) {
			mediaDetailsModal.close();
		}
	}

	function handleSwipeDismiss() {
		const el = dialogEl;
		if (!el || dismissAnimating || prefersReducedMotion() || typeof el.animate !== 'function') {
			mediaDetailsModal.close();
			return;
		}
		const rawY = el.style.getPropertyValue('--sheet-drag-y').trim();
		const rawDur = el.style.getPropertyValue('--sheet-exit-duration').trim();
		const startY = Number.parseFloat(rawY) || 0;
		const duration = Math.min(260, Math.max(120, Number.parseFloat(rawDur) || 180));
		dismissAnimating = true;
		const anim = el.animate(
			[
				{ transform: `translate3d(0, ${startY}px, 0)`, opacity: 1 },
				{ transform: 'translate3d(0, 100%, 0)', opacity: 0.7 }
			],
			{ duration, easing: 'cubic-bezier(0.22, 1, 0.36, 1)', fill: 'forwards' }
		);
		const finish = () => {
			dismissAnimating = false;
			anim.cancel();
			mediaDetailsModal.close();
		};
		anim.onfinish = finish;
		anim.oncancel = () => {
			dismissAnimating = false;
		};
	}

	function formatMediaTypeLabel(rawType: string): string {
		const normalized = rawType.trim().toLowerCase();
		if (normalized === 'live_tv') return 'Live TV';
		if (normalized === 'show') return 'Show';
		if (normalized === 'season') return 'Season';
		if (normalized === 'episode') return 'Episode';
		if (normalized === 'movie') return 'Movie';
		if (normalized === 'track') return 'Track';
		if (normalized === 'album') return 'Album';
		if (normalized === 'artist') return 'Artist';
		return normalized
			.split('_')
			.filter(Boolean)
			.map((part) => part.charAt(0).toUpperCase() + part.slice(1))
			.join(' ');
	}

	// First backdrop that has not failed: the item's art, then its poster, then the season/series poster.
	const heroBackdrop = $derived.by(() => {
		if (!data || isArchived) return null;
		return (
			[data.artUrl, data.thumbUrl, data.season?.thumbUrl, data.series?.thumbUrl].find(
				(candidate): candidate is string =>
					!!candidate && candidate.startsWith('/api/v1/') && !failedBackdrops.includes(candidate)
			) ?? null
		);
	});

	const heroBackdropSrc = $derived.by(() => {
		if (!heroBackdrop) return null;
		return buildProxiedImageUrl(heroBackdrop, {
			serverId: data?.serverId,
			width: DEFAULT_BACKDROP_WIDTH,
			quantizeWidth: true
		});
	});

	const heroBackdropSrcSet = $derived.by(() => {
		if (!heroBackdrop) return undefined;
		return buildMediaArtworkSrcSet(heroBackdrop, {
			serverId: data?.serverId,
			buckets: BACKDROP_SRCSET_BUCKETS
		});
	});

	const backdropCached = $derived(heroBackdropSrc !== null && isCachedImageUrl(heroBackdropSrc));
	const backdropReady = $derived(
		heroBackdropSrc !== null && (loadedBackdropSrc === heroBackdropSrc || backdropCached)
	);

	function handleBackdropLoad(img: HTMLImageElement, src: string, candidate: string) {
		if (img.naturalWidth === 1 && img.naturalHeight === 1) {
			evictCachedImageUrl(src);
			if (loadedBackdropSrc === src) loadedBackdropSrc = null;
			if (!failedBackdrops.includes(candidate)) {
				failedBackdrops = [...failedBackdrops, candidate];
			}
			return;
		}
		markCachedImageUrl(src);
		loadedBackdropSrc = src;
	}

	$effect(() => {
		const src = heroBackdropSrc;
		const candidate = heroBackdrop;
		const img = backdropImgEl;
		if (!src || !candidate || !img) return;
		if (img.complete && img.naturalWidth > 0) {
			handleBackdropLoad(img, src, candidate);
		}
	});

	const heroPosterSrc = $derived.by(() => {
		if (!data) return null;
		return data.thumbUrl ?? data.season?.thumbUrl ?? data.series?.thumbUrl ?? null;
	});

	const episodeCodeParts = $derived.by(() => {
		if (!data) return null;
		if (normalizedMediaType === 'episode') {
			const season = data.parentIndex != null ? `S${String(data.parentIndex).padStart(2, '0')}` : null;
			const episode = data.mediaIndex != null ? `E${String(data.mediaIndex).padStart(2, '0')}` : null;
			if (!season && !episode) return null;
			return { kind: 'episode' as const, season, episode };
		}
		if (normalizedMediaType === 'season' && data.mediaIndex != null) {
			return { kind: 'season' as const, text: `Season ${data.mediaIndex}` };
		}
		if (normalizedMediaType === 'track' && data.mediaIndex != null) {
			return { kind: 'track' as const, text: `Track ${data.mediaIndex}` };
		}
		return null;
	});

	const heroSubtitle = $derived.by(() => {
		if (!data) return '';
		if (normalizedMediaType === 'episode') {
			return [data.series?.title ?? data.grandparentTitle, data.season?.title ?? data.parentTitle, data.year]
				.filter(Boolean)
				.join(' · ');
		}
		if (normalizedMediaType === 'season') {
			return [data.series?.title ?? data.parentTitle, data.year].filter(Boolean).join(' · ');
		}
		if (normalizedMediaType === 'track') {
			return [
				data.grandparentTitle,
				data.parentTitle,
				data.year,
				data.durationMs ? formatClockMs(data.durationMs) : null
			]
				.filter(Boolean)
				.join(' · ');
		}
		if (normalizedMediaType === 'album') {
			return [data.grandparentTitle ?? data.parentTitle, data.year, data.studio]
				.filter(Boolean)
				.join(' · ');
		}
		return [data.year, data.durationMs ? formatClockMs(data.durationMs) : null, data.studio]
			.filter(Boolean)
			.join(' · ');
	});

	const displayGenres = $derived.by(() => {
		if (!data || isArchived) return [];
		const list = data.genres.length > 0 ? data.genres : (data.series?.genres ?? []);
		return list.slice(0, 6);
	});

	const seasonProgressPercent = $derived.by(() => {
		const cur = data?.season?.currentEpisodeIndex;
		const total = data?.season?.episodeCount;
		if (cur == null || total == null || total <= 0) return null;
		if (cur <= 0) return 0;
		return Math.min(100, (cur / total) * 100);
	});

	const seasonSubtitle = $derived.by(() => {
		const season = data?.season;
		if (!season) return '';
		const seasonNumberLabel = season.seasonIndex != null ? `Season ${season.seasonIndex}` : null;
		const duplicatesTitle =
			seasonNumberLabel !== null &&
			season.title.trim().toLowerCase() === seasonNumberLabel.toLowerCase();
		const episodeCountLabel =
			season.episodeCount != null && seasonProgressPercent === null
				? formatCount(season.episodeCount, 'episode', 'episodes')
				: null;
		return [duplicatesTitle ? null : seasonNumberLabel, season.year, episodeCountLabel]
			.filter(Boolean)
			.join(' · ');
	});

	const releaseDateDisplay = $derived.by(() => {
		if (!data) return '—';
		if (data.originallyAvailableAt) {
			return formatCalendarDate(data.originallyAvailableAt, preferencesStore.prefs.dateFormat);
		}
		return data.year ? String(data.year) : '—';
	});

	const historyHref = $derived.by(() => {
		if (!data) return '/history';
		const params = new URLSearchParams();
		const queryText = isMusicMedia
			? data.title
			: (data.series?.title ?? data.grandparentTitle ?? data.title);
		params.set('q', queryText);
		const sid = data.serverId?.trim();
		if (sid && (serversStore.servers.length > 1 || serversStore.isDisconnected(sid))) {
			params.set('serverId', sid);
		}
		return `/history?${params.toString()}`;
	});

	const safeExternalUrl = $derived(isArchived ? null : safeHttpUrl(data?.externalUrl));
	const safeSeerrUrl = $derived(safeHttpUrl(data?.seerr?.seerrUrl));
	const seerrRequests = $derived(data?.seerr?.requests ?? []);
	const primarySeerrRequest = $derived(seerrRequests[0] ?? null);
	const extraSeerrRequests = $derived(seerrRequests.slice(1));

	function formatSeerrRequestDate(atMs: number | null | undefined): {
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

	function seerrRequesterHref(req: MediaSeerrRequestDto): string | null {
		if (!authStore.isAdmin || !req.requesterMatched) return null;
		const target = req.miruAccountId ?? req.miruUserId;
		return target ? `/users/${encodeURIComponent(target)}` : null;
	}

	const openExternalLabel = $derived.by(() => {
		const type = data?.serverType?.trim().toLowerCase();
		if (type === 'plex') return 'Open in Plex';
		if (type === 'jellyfin') return 'Open in Jellyfin';
		if (type === 'silo') return 'Open in Silo';
		return 'Open on server';
	});

	const isSeriesHistoryQuery = $derived(
		Boolean(
			data &&
				!isMusicMedia &&
				normalizedMediaType !== 'show' &&
				(data.series?.title || data.grandparentTitle)
		)
	);

	const hasAnyRecordedPlays = $derived(
		Boolean(
			data && (data.playSummary.totalPlays > 0 || (data.seriesPlaySummary?.totalPlays ?? 0) > 0)
		)
	);

	const historyLinkLabel = $derived(
		isSeriesHistoryQuery ? 'Filter series in History' : 'Filter in History'
	);

	const formattedHeroResolution = $derived(
		formatResolutionLabel(data?.technical?.videoResolution)
	);

	const errorDisplay = $derived.by(() => {
		const status = mediaDetailsModal.errorStatus;
		const raw = mediaDetailsModal.error?.trim() || 'Unable to load media details.';
		if (status === 403) {
			return {
				heading: 'Library access restricted',
				body: "You don't have access to this library section. Ask your server administrator if this library should be shared with your account.",
				detail: raw
			};
		}
		if (status === 401) {
			return {
				heading: 'Session expired',
				body: 'Sign in again to view media details.',
				detail: null
			};
		}
		if (status != null && (status >= 500 || status === 408)) {
			return {
				heading: 'Media server unreachable',
				body: 'Live metadata could not be loaded right now. You can retry or view Miru’s recorded playback stats instead.',
				detail: raw
			};
		}
		if (status === 429) {
			return {
				heading: 'Too many requests',
				body: 'Wait a moment and try again.',
				detail: raw
			};
		}
		return {
			heading: 'Unable to load media details',
			body: raw,
			detail: null
		};
	});

	const technicalItems = $derived.by(() => {
		const tech = data?.technical;
		if (!tech) return [];
		const resLabel = formatResolutionLabel(tech.videoResolution);
		const videoValue = [
			resLabel,
			tech.videoCodec?.toUpperCase(),
			tech.videoProfile ? `(${tech.videoProfile})` : null
		]
			.filter(Boolean)
			.join(' ');

		const items: { label: string; value: string; secondary: string | null }[] = [];
		if (!isMusicMedia || videoValue) {
			items.push({ label: 'Video', value: videoValue || '—', secondary: null });
		}
		items.push(
			{
				label: 'Audio',
				value: tech.audioCodec?.toUpperCase() || (tech.audioChannels ? `${tech.audioChannels}ch` : '—'),
				secondary: tech.audioCodec && tech.audioChannels ? `${tech.audioChannels}ch` : null
			},
			{ label: 'Container', value: tech.container?.toUpperCase() || '—', secondary: null },
			{
				label: 'Bitrate',
				value: tech.bitrateKbps ? formatBandwidthKbps(tech.bitrateKbps) : '—',
				secondary: null
			},
			{
				label: 'File Size',
				value: tech.fileSizeBytes ? formatBytes(tech.fileSizeBytes) : '—',
				secondary: null
			},
			{
				label: 'Duration',
				value: data?.durationMs ? formatClockMs(data.durationMs) : '—',
				secondary: null
			}
		);
		return items;
	});

	const visibleSubtitles = $derived.by(() => {
		const list = data?.technical?.subtitleLanguages ?? [];
		if (showAllSubtitles || list.length <= SUBTITLE_PREVIEW_LIMIT) return list;
		return list.slice(0, SUBTITLE_PREVIEW_LIMIT);
	});

	const hiddenSubtitleCount = $derived.by(() => {
		const total = data?.technical?.subtitleLanguages?.length ?? 0;
		return showAllSubtitles ? 0 : Math.max(0, total - SUBTITLE_PREVIEW_LIMIT);
	});

	const deliveryTags = $derived.by(() => {
		const summary = data?.playSummary;
		if (!summary || summary.totalPlays <= 0) return [];
		const items: {
			tone: 'direct-play' | 'direct-stream' | 'hw-transcode' | 'sw-transcode' | 'neutral';
			count: number;
			label: string;
		}[] = [
			{ tone: 'direct-play', count: summary.directPlay, label: 'Direct Play' },
			{ tone: 'direct-stream', count: summary.directStream, label: 'Direct Stream' }
		];

		const hw = summary.hwTranscode ?? 0;
		const sw = summary.swTranscode ?? 0;
		const audio = summary.audioTranscode ?? 0;
		const hasBreakdown = hw > 0 || sw > 0 || audio > 0;

		if (hasBreakdown) {
			if (audio > 0) items.push({ tone: 'direct-stream', count: audio, label: 'Audio Transcode' });
			if (hw > 0) items.push({ tone: 'hw-transcode', count: hw, label: 'HW Transcode' });
			if (sw > 0) items.push({ tone: 'sw-transcode', count: sw, label: 'SW Transcode' });
		} else if (summary.transcode > 0) {
			items.push({
				tone: isMusicMedia ? 'direct-stream' : 'neutral',
				count: summary.transcode,
				label: isMusicMedia ? 'Audio Transcode' : 'Transcode'
			});
		}

		return items.filter((item) => item.count > 0);
	});

	const modalHeading = $derived.by(() => {
		if (data) return data.title;
		if (mediaDetailsModal.loading) return mediaDetailsModal.pendingTitle || 'Loading media details';
		return 'Media Details';
	});

	function formatRecentPlayChildLabel(play: MediaRecentPlayDto): string {
		const type = play.mediaType.trim().toLowerCase();
		if (type === 'episode') {
			const season = play.parentIndex != null ? `S${String(play.parentIndex).padStart(2, '0')}` : null;
			const ep = play.mediaIndex != null ? `E${String(play.mediaIndex).padStart(2, '0')}` : null;
			const code = [season, ep].filter(Boolean).join('·');
			return [code, play.title].filter(Boolean).join(' · ') || play.title;
		}
		return play.title;
	}

	function toggleRecentPlay(playId: string): void {
		expandedPlayId = expandedPlayId === playId ? null : playId;
	}
</script>

<dialog
	bind:this={dialogEl}
	tabindex="-1"
	aria-labelledby={titleId}
	onclose={handleNativeClose}
	use:modalDialog
	use:sheetDrag={{ onDismiss: handleSwipeDismiss }}
	class={cn(
		'media-details-dialog fixed inset-x-0 bottom-0 top-auto z-50 m-0 max-h-[90dvh] w-full max-w-none overflow-hidden rounded-t-2xl border-t border-border-strong bg-surface text-fg-primary shadow-xl focus:outline-none md:inset-0 md:m-auto md:max-h-[88dvh] md:w-[calc(100%-2rem)] md:rounded-2xl md:border',
		isErrorOnly ? 'md:max-w-lg' : 'md:max-w-3xl',
		isColdLoading && 'h-[90dvh] md:h-fit md:min-h-[28rem]'
	)}
>
	{#if mediaDetailsModal.isOpen}
	<div
		use:smoothResize={{ duration: 240, enabled: !isMobile.current && recentPlayTransitionCount === 0 }}
		class="relative flex min-h-0 flex-auto flex-col overflow-hidden"
	>
	<div class="sr-only" role="status" aria-live="polite" aria-atomic="true">
		{statusAnnouncement}
	</div>

	{#if isColdLoading}
		<div class="flex min-h-0 flex-auto flex-col overflow-hidden" aria-busy="true">
			<!-- Skeleton hero matching the loaded sheet proportions so height never jumps when data arrives -->
			<div class="relative border-b border-border bg-elevated">
				<div
					data-sheet-drag-handle
					class="absolute inset-x-0 top-0 z-10 flex cursor-grab touch-none justify-center pt-2.5 pb-2 active:cursor-grabbing md:hidden"
				>
					<div class="h-1 w-10 rounded-full bg-input-border"></div>
				</div>
				<button
					type="button"
					onclick={() => mediaDetailsModal.close()}
					aria-label="Close media details"
					class="absolute top-2 right-2 z-20 inline-flex h-10 w-10 cursor-pointer items-center justify-center rounded-md border border-border/80 bg-surface/90 text-fg-secondary backdrop-blur-sm transition-[background-color,color,transform,translate,scale] duration-150 hover:bg-surface hover:text-fg-primary active:scale-90 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:active:scale-100 sm:top-2.5 sm:right-2.5 sm:h-8 sm:w-8"
				>
					<X class="h-4 w-4" aria-hidden="true" />
				</button>
				<div class="relative flex flex-row items-start gap-3.5 p-4 pt-7 sm:items-end sm:gap-5 sm:p-6 sm:pt-7 md:pt-6">
					<Skeleton rounded="lg" class="h-[114px] w-[76px] shrink-0 sm:h-[152px] sm:w-[102px]" />
					<div class="flex min-w-0 flex-1 flex-col gap-2.5 pr-11">
						{#if mediaDetailsModal.pendingTitle}
							<h2
								id={titleId}
								class="font-display text-xl font-bold leading-tight tracking-wide text-balance wrap-anywhere text-fg-primary sm:text-[1.75rem]"
							>
								{mediaDetailsModal.pendingTitle}
							</h2>
						{:else}
							<h2 id={titleId} class="sr-only">{modalHeading}</h2>
							<Skeleton rounded="lg" class="h-7 w-2/3 max-w-xs" />
						{/if}
						<Skeleton rounded="md" class="h-4 w-1/2 max-w-[14rem] opacity-80" />
						<div class="flex flex-wrap gap-1.5 pt-0.5">
							<Skeleton rounded="md" class="h-6 w-16" />
							<Skeleton rounded="md" class="h-6 w-24" />
							<Skeleton rounded="md" class="h-6 w-14" />
						</div>
						<Skeleton class="h-3.5 w-44 opacity-75" />
					</div>
				</div>
			</div>

			<div class="flex min-h-0 flex-1 flex-col gap-4 overflow-hidden p-4 sm:p-6">
				<div class="flex flex-col gap-2">
					<Skeleton class="h-3.5 w-16" />
					<Skeleton class="h-3.5 w-full max-w-[68ch] opacity-80" />
					<Skeleton class="h-3.5 w-5/6 max-w-[56ch] opacity-80" />
				</div>
				<div class="grid grid-cols-1 gap-3.5 md:grid-cols-2">
					<div class="flex flex-col gap-3 rounded-xl bg-elevated p-4">
						<Skeleton class="h-4 w-28" />
						<div class="grid grid-cols-2 gap-3 pt-1">
							<Skeleton rounded="md" class="h-10 opacity-70" />
							<Skeleton rounded="md" class="h-10 opacity-70" />
							<Skeleton rounded="md" class="h-10 opacity-70" />
							<Skeleton rounded="md" class="h-10 opacity-70" />
						</div>
					</div>
					<div class="flex flex-col gap-3 rounded-xl bg-elevated p-4">
						<Skeleton class="h-4 w-32" />
						<div class="grid grid-cols-3 gap-2 pt-1">
							<Skeleton rounded="md" class="h-12 opacity-70" />
							<Skeleton rounded="md" class="h-12 opacity-70" />
							<Skeleton rounded="md" class="h-12 opacity-70" />
						</div>
						<div class="flex gap-1.5 pt-1">
							<Skeleton rounded="md" class="h-6 w-24 opacity-75" />
							<Skeleton rounded="md" class="h-6 w-24 opacity-75" />
						</div>
					</div>
				</div>
				<p class="sr-only" role="status">Loading media details…</p>
			</div>

			<footer class="flex shrink-0 items-center justify-end border-t border-border bg-surface px-4 py-3 safe-pb sm:px-5 sm:py-3.5">
				<Button variant="ghost" size="sm" class="h-11 sm:h-9" onclick={() => mediaDetailsModal.close()}>Close</Button>
			</footer>
		</div>
	{:else if isErrorOnly}
		<div class="relative flex items-center justify-between gap-3 border-b border-border px-5 pt-7 pb-3.5 md:pt-4">
			<div
				data-sheet-drag-handle
				class="absolute inset-x-0 top-0 z-10 flex cursor-grab touch-none justify-center pt-2.5 pb-2 active:cursor-grabbing md:hidden"
			>
				<div class="h-1 w-10 rounded-full bg-input-border"></div>
			</div>
			<div class="flex min-w-0 items-center gap-2">
				{#if mediaDetailsModal.canGoBack}
					<button
						type="button"
						onclick={() => void mediaDetailsModal.back()}
						class="inline-flex min-h-10 shrink-0 cursor-pointer items-center gap-1 rounded-md border border-border/80 bg-surface px-2.5 font-heading text-xs font-semibold text-fg-secondary transition-colors hover:bg-elevated hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:min-h-8"
					>
						<ArrowLeft class="h-3.5 w-3.5" aria-hidden="true" />
						Back
					</button>
				{/if}
				<h2 id={titleId} class="truncate font-heading text-base font-semibold text-fg-primary">
					{errorDisplay.heading}
				</h2>
			</div>
			<button
				type="button"
				onclick={() => mediaDetailsModal.close()}
				aria-label="Close media details"
				class="inline-flex h-10 w-10 shrink-0 cursor-pointer items-center justify-center rounded-md border border-border/80 bg-surface/90 text-fg-secondary transition-[background-color,color,transform,translate,scale] duration-150 hover:bg-elevated hover:text-fg-primary active:scale-90 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:active:scale-100 sm:h-8 sm:w-8"
			>
				<X class="h-4 w-4" aria-hidden="true" />
			</button>
		</div>
		<div
			role="alert"
			class="flex flex-1 flex-col items-center justify-center gap-3.5 px-6 py-10 text-center safe-pb sm:py-12"
		>
			<div class="flex h-11 w-11 items-center justify-center rounded-full bg-danger-soft text-danger">
				<AlertCircle class="h-5 w-5" aria-hidden="true" />
			</div>
			<div class="max-w-md">
				<p class="font-heading text-sm font-semibold text-fg-primary">{errorDisplay.heading}</p>
				<p class="mt-1.5 text-xs leading-relaxed text-fg-secondary">{errorDisplay.body}</p>
				{#if errorDisplay.detail && errorDisplay.detail !== errorDisplay.body}
					<p class="mt-1 text-xs text-fg-muted">{errorDisplay.detail}</p>
				{/if}
			</div>
			<div class="flex flex-wrap items-center justify-center gap-2 pt-1">
				{#if mediaDetailsModal.ratingKey && mediaDetailsModal.errorCanViewRecordedStats}
					<Button
						variant="secondary"
						size="sm"
						class="h-11 sm:h-9"
						onclick={() => {
							if (mediaDetailsModal.ratingKey) {
								const sid = mediaDetailsModal.serverId?.trim();
								void mediaDetailsModal.open(mediaDetailsModal.ratingKey, {
									...(sid ? { serverId: sid } : {}),
									forceFetch: true,
									archivedOnly: true,
									skipHistoryPush: true
								});
							}
						}}
					>
						<BarChart3 class="h-3.5 w-3.5 text-accent-hi" aria-hidden="true" />
						View Recorded Stats
					</Button>
				{/if}
				{#if mediaDetailsModal.ratingKey && mediaDetailsModal.errorRetryable}
					<Button
						variant={mediaDetailsModal.errorCanViewRecordedStats ? 'outline' : 'secondary'}
						size="sm"
						class="h-11 sm:h-9"
						onclick={() => {
							if (mediaDetailsModal.ratingKey) {
								const sid = mediaDetailsModal.serverId?.trim();
								void mediaDetailsModal.open(
									mediaDetailsModal.ratingKey,
									sid ? { serverId: sid, skipHistoryPush: true } : { skipHistoryPush: true }
								);
							}
						}}
					>
						Retry
					</Button>
				{/if}
				<Button
					variant={mediaDetailsModal.errorRetryable ? 'ghost' : 'secondary'}
					size="sm"
					class="h-11 sm:h-9"
					onclick={() => mediaDetailsModal.close()}
				>
					Close
				</Button>
			</div>
		</div>
	{:else if data}
		<!-- Persistent top chrome: stays pinned above scroll so mobile drag pill, Back button, scrolled title, and Close X never scroll off-screen -->
		<div
			data-testid="media-details-top-bar"
			class={cn(
				'pointer-events-none absolute inset-x-0 top-0 z-20 flex flex-col transition-[background-color,border-color] duration-150 motion-reduce:transition-none',
				(bodyScrolled || mediaDetailsModal.refreshing) &&
					'pointer-events-auto border-b border-border bg-surface/95 backdrop-blur-md'
			)}
		>
			{#if mediaDetailsModal.refreshing}
				<div
					class="pointer-events-none h-0.5 w-full overflow-hidden bg-subtle/60"
					aria-hidden="true"
				>
					<div class="h-full w-2/5 rounded-full bg-primary animate-indeterminate motion-reduce:hidden"></div>
				</div>
			{/if}
			<div
				data-sheet-drag-handle
				class="pointer-events-auto flex cursor-grab touch-none justify-center pt-2 pb-1 active:cursor-grabbing md:hidden"
			>
				<div class="h-1 w-10 rounded-full bg-input-border"></div>
			</div>
			<div class="flex items-center justify-between gap-2 px-2.5 pb-1.5 md:pt-2.5 md:pb-2">
				<div class="flex min-w-0 items-center gap-2">
					{#if mediaDetailsModal.canGoBack}
						<button
							type="button"
							data-testid="media-details-back"
							onclick={() => void mediaDetailsModal.back()}
							title={mediaDetailsModal.previousItem ? `Back to ${mediaDetailsModal.previousItem.title}` : 'Back'}
							class="pointer-events-auto inline-flex h-10 shrink-0 cursor-pointer items-center gap-1 rounded-md border border-border/80 bg-surface/90 px-2.5 font-heading text-xs font-semibold text-fg-primary backdrop-blur-sm transition-colors hover:bg-surface focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:h-8"
						>
							<ArrowLeft class="h-3.5 w-3.5" aria-hidden="true" />
							<span>Back</span>
							{#if mediaDetailsModal.previousItem}
								<span class="sr-only"> to {mediaDetailsModal.previousItem.title}</span>
							{/if}
						</button>
					{/if}
					{#if bodyScrolled}
						<span
							data-testid="media-details-sticky-title"
							class="truncate font-heading text-sm font-semibold text-fg-primary"
						>
							{data.title}
						</span>
					{/if}
				</div>
				<div class="flex shrink-0 items-center gap-2">
					{#if mediaDetailsModal.refreshing}
						<span
							role="status"
							data-testid="media-details-refreshing-badge"
							class="pointer-events-auto inline-flex items-center rounded-md border border-border-strong bg-surface px-2 py-1 font-heading text-xs font-semibold text-fg-primary"
						>
							Loading…
						</span>
					{/if}
					<button
						type="button"
						onclick={() => mediaDetailsModal.close()}
						aria-label="Close media details"
						class="pointer-events-auto inline-flex h-10 w-10 shrink-0 cursor-pointer items-center justify-center rounded-md border border-border/80 bg-surface/90 text-fg-secondary backdrop-blur-sm transition-[background-color,color,transform,translate,scale] duration-150 hover:bg-surface hover:text-fg-primary active:scale-90 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:active:scale-100 sm:h-8 sm:w-8"
					>
						<X class="h-4 w-4" aria-hidden="true" />
					</button>
				</div>
			</div>
		</div>

		<!-- Scrollable body: flex-auto, not flex-1, because WebKit before 26.4 resolves a 0% basis to 0px in an
		auto-height dialog and collapses the modal -->
		<div
			bind:this={modalBodyEl}
			data-modal-body
			aria-busy={mediaDetailsModal.refreshing || undefined}
			inert={mediaDetailsModal.refreshing || undefined}
			onscroll={(e) => {
				bodyScrolled = (e.currentTarget as HTMLDivElement).scrollTop > 48;
			}}
			class="media-details-body min-h-0 flex-auto overflow-y-auto overscroll-contain"
		>
			<!-- Hero Banner -->
			<div class="relative overflow-hidden border-b border-border bg-elevated">
				{#if heroBackdropSrc && heroBackdrop}
					{@const currentBackdrop = heroBackdrop}
					{@const currentSrc = heroBackdropSrc}
					<img
						bind:this={backdropImgEl}
						src={currentSrc}
						srcset={heroBackdropSrcSet}
						sizes={heroBackdropSrcSet ? '(min-width: 672px) 672px, 100vw' : undefined}
						alt=""
						aria-hidden="true"
						width={960}
						height={540}
						loading="eager"
						fetchpriority="high"
						decoding="async"
						onload={(e) => handleBackdropLoad(e.currentTarget as HTMLImageElement, currentSrc, currentBackdrop)}
						onerror={() => {
							evictCachedImageUrl(currentSrc);
							if (loadedBackdropSrc === currentSrc) loadedBackdropSrc = null;
							if (!failedBackdrops.includes(currentBackdrop)) {
								failedBackdrops = [...failedBackdrops, currentBackdrop];
							}
						}}
						class={cn(
							'pointer-events-none absolute inset-0 h-full w-full transform-gpu object-cover blur-[1px]',
							!backdropCached && 'transition-opacity duration-200 ease-[var(--ease-out-quart)] motion-reduce:transition-none',
							backdropReady ? 'opacity-15' : 'opacity-0'
						)}
					/>
				{/if}
				<div
					class="pointer-events-none absolute inset-0 bg-gradient-to-t from-surface via-surface/92 to-surface/75"
				></div>

				<div
					class={cn(
						'relative flex flex-row items-start gap-3.5 p-4 sm:items-end sm:gap-5 sm:p-6',
						mediaDetailsModal.canGoBack ? 'pt-14 sm:pt-12' : 'pt-9 sm:pt-7 md:pt-6'
					)}
				>
					{#if !isArchived}
						<ProxiedImage
							src={heroPosterSrc}
							serverId={data.serverId}
							alt={data.title}
							fallbackLabel={data.title}
							variant="poster"
							width={isMusicMedia ? 136 : 102}
							height={isMusicMedia ? 136 : 152}
							aspect={isMusicMedia ? 'square' : 'poster'}
							sizes={isMusicMedia ? '(min-width: 640px) 136px, 96px' : '(min-width: 640px) 102px, 76px'}
							eager
							fetchpriority="high"
							class={cn(
								'shrink-0',
								isMusicMedia
									? 'h-[96px] w-[96px] sm:h-[136px] sm:w-[136px]'
									: 'h-[114px] w-[76px] sm:h-[152px] sm:w-[102px]'
							)}
						/>
					{/if}

					<div class="flex min-w-0 flex-1 flex-col gap-1.5">
						<h2
							id={titleId}
							class="pr-11 font-display text-xl font-bold leading-tight tracking-wide text-balance wrap-anywhere text-fg-primary sm:text-[1.75rem]"
						>
							{data.title}
						</h2>

						{#if heroSubtitle}
							<p class="text-xs font-medium wrap-anywhere text-fg-secondary sm:text-sm">{heroSubtitle}</p>
						{/if}

						<div class="flex flex-wrap items-center gap-1.5 pt-1">
							<Tag tone="neutral">{formatMediaTypeLabel(data.mediaType)}</Tag>
							{#if episodeCodeParts}
								{#if episodeCodeParts.kind === 'episode'}
									<Tag tone="neutral" mono>
										{#if episodeCodeParts.season && episodeCodeParts.episode}
											<span>{episodeCodeParts.season}</span><span
												class="font-sans text-fg-muted"
												aria-hidden="true">·</span
											><span>{episodeCodeParts.episode}</span>
										{:else}
											{episodeCodeParts.season ?? episodeCodeParts.episode}
										{/if}
									</Tag>
								{:else}
									<Tag tone="neutral">{episodeCodeParts.text}</Tag>
								{/if}
							{/if}
							{#if serversStore.hasMultipleServers || serversStore.isDisconnected(data.serverId)}
								<ServerBadge
									serverId={data.serverId}
									serverType={data.serverType}
									serverName={data.serverName}
								/>
							{/if}
							{#if isArchived && data.librarySectionTitle}
								<Tag tone="neutral">{data.librarySectionTitle}</Tag>
							{/if}
							{#if data.contentRating ?? data.series?.contentRating}
								<Tag tone="neutral">{data.contentRating ?? data.series?.contentRating}</Tag>
							{/if}
							{#if formattedHeroResolution}
								<Tag tone="neutral" mono>{formattedHeroResolution}</Tag>
							{:else if isMusicMedia && data.technical?.audioCodec}
								<Tag tone="neutral" mono>{data.technical.audioCodec.toUpperCase()}</Tag>
							{/if}
						</div>

						{#if displayGenres.length > 0}
							<p class="pt-0.5 text-xs text-fg-muted">
								{displayGenres.join(' · ')}
							</p>
						{/if}

						{#if primarySeerrRequest}
							{@const primaryDate = formatSeerrRequestDate(primarySeerrRequest.requestedAtMs)}
							{@const primaryHref = seerrRequesterHref(primarySeerrRequest)}
							<div
								data-testid="media-details-seerr-provenance"
								class="flex flex-col gap-1.5 pt-0.5 text-xs text-fg-secondary"
							>
								<div class="flex flex-wrap items-center gap-x-2 gap-y-1">
									<span class="inline-flex items-center gap-1">
										<span>Requested by</span>
										{#if !authStore.isAdmin}
											<span class="font-medium text-fg-primary">you</span>
										{:else if primaryHref}
											<a
												href={primaryHref}
												onclick={() => mediaDetailsModal.close({ restoreFocus: false })}
												class="inline-flex min-h-9 items-center rounded-sm font-heading font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:min-h-6"
											>{primarySeerrRequest.requesterDisplayName}</a>
										{:else}
											<span class="font-medium text-fg-primary">{primarySeerrRequest.requesterDisplayName}</span>
										{/if}
									</span>
									{#if primaryDate}
										<span class="text-fg-muted" aria-hidden="true">·</span>
										<time
											datetime={primaryDate.iso}
											title={primaryDate.full}
											class="font-mono text-fg-muted tabular-nums"
										>{primaryDate.label}</time>
									{/if}
									{#if primarySeerrRequest.is4k}
										<Tag tone="accent" mono>4K</Tag>
									{/if}
									{#if extraSeerrRequests.length > 0}
										<button
											type="button"
											aria-expanded={showAllSeerrRequests}
											aria-controls="media-details-seerr-extra-requests"
											onclick={() => (showAllSeerrRequests = !showAllSeerrRequests)}
											class="inline-flex min-h-9 cursor-pointer items-center rounded-md px-1 font-heading text-xs font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:min-h-6"
										>
											{#if showAllSeerrRequests}
												Show less<span class="sr-only"> requests</span>
											{:else}
												+{extraSeerrRequests.length} more<span class="sr-only"> requests</span>
											{/if}
										</button>
									{/if}
								</div>

								{#if showAllSeerrRequests && extraSeerrRequests.length > 0}
									<ul
										id="media-details-seerr-extra-requests"
										data-testid="media-details-seerr-extra-requests"
										class="flex flex-col gap-0.5 rounded-lg bg-surface/75 px-2.5 py-1.5 text-xs text-fg-secondary"
									>
										{#each extraSeerrRequests as req (req.requestId)}
											{@const reqDate = formatSeerrRequestDate(req.requestedAtMs)}
											{@const reqHref = seerrRequesterHref(req)}
											<li class="flex flex-wrap items-center gap-x-2 gap-y-0.5">
												{#if !authStore.isAdmin}
													<span class="inline-flex min-h-7 items-center font-medium text-fg-primary">You</span>
												{:else if reqHref}
													<a
														href={reqHref}
														onclick={() => mediaDetailsModal.close({ restoreFocus: false })}
														class="inline-flex min-h-9 items-center rounded-sm font-heading font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:min-h-6"
													>{req.requesterDisplayName}</a>
												{:else}
													<span class="inline-flex min-h-7 items-center font-medium text-fg-primary">{req.requesterDisplayName}</span>
												{/if}
												{#if reqDate}
													<span class="text-fg-muted" aria-hidden="true">·</span>
													<time
														datetime={reqDate.iso}
														title={reqDate.full}
														class="font-mono text-fg-muted tabular-nums"
													>{reqDate.label}</time>
												{/if}
												{#if req.is4k}
													<Tag tone="accent" mono>4K</Tag>
												{/if}
											</li>
										{/each}
									</ul>
								{/if}
							</div>
						{/if}
					</div>
				</div>
			</div>

			<!-- Main Details Content (catalog-first, compact Series/Season context, full provenance) -->
			<div class="flex flex-col gap-4 p-4 sm:gap-5 sm:p-6">
				{#if isArchived}
					<div
						role="status"
						data-testid="media-details-archived-banner"
						class="flex items-start gap-3 rounded-xl border border-border bg-elevated px-4 py-3 text-xs text-fg-secondary"
					>
						<Archive class="mt-0.5 h-4 w-4 shrink-0 text-fg-muted" aria-hidden="true" />
						<div class="min-w-0 max-w-[68ch]">
							<p class="font-heading font-semibold text-fg-primary">Removed from server</p>
							<p class="mt-0.5 leading-relaxed">
								{data.serverName
									? `This item is no longer in ${data.serverName}'s library, so live metadata and artwork aren't available. Miru's recorded ${isMusicMedia ? 'playback' : 'watch'} history is shown below.`
									: `This item is no longer on the media server, so live metadata and artwork aren't available. Miru's recorded ${isMusicMedia ? 'playback' : 'watch'} history is shown below.`}
							</p>
						</div>
					</div>
				{:else if data.summary || !isMusicMedia}
					<!-- Synopsis -->
					<section class="flex flex-col gap-1.5">
						<h3 class="font-heading text-sm font-semibold text-fg-primary">
							Synopsis
						</h3>
						<p
							class={cn(
								'max-w-[68ch] text-sm leading-relaxed',
								data.summary ? 'text-fg-secondary' : 'text-fg-muted italic'
							)}
						>
							{data.summary || 'No synopsis available for this item.'}
						</p>
					</section>
				{/if}

				<!-- Compact Series & Season Context Bar (replaces two tall summary cards) -->
				{#if !isArchived && (data.series || data.season)}
					<section
						data-testid="media-details-series-context"
						aria-label="Series and season context"
						class="flex flex-col gap-2.5 rounded-xl bg-elevated px-4 py-3"
					>
						<div class="flex flex-wrap items-center justify-between gap-x-4 gap-y-2">
							<div class="flex min-w-0 flex-wrap items-center gap-x-2 gap-y-1 text-xs">
								<Tv class="h-4 w-4 shrink-0 text-fg-secondary" aria-hidden="true" />
								{#if data.series}
									<span class="font-heading text-sm font-semibold wrap-anywhere text-fg-primary">
										{data.series.title}
									</span>
									{#if data.series.seasonCount != null || data.series.episodeCount != null}
										<span class="font-mono text-fg-muted tabular-nums">
											{[
												data.series.seasonCount != null
													? formatCount(data.series.seasonCount, 'season', 'seasons')
													: null,
												data.series.episodeCount != null
													? formatCount(data.series.episodeCount, 'episode', 'episodes')
													: null
											]
												.filter(Boolean)
												.join(' · ')}
										</span>
									{/if}
								{/if}
								{#if data.series && data.season}
									<span class="text-fg-muted" aria-hidden="true">·</span>
								{/if}
								{#if data.season}
									<span class="font-heading font-semibold wrap-anywhere text-fg-primary">
										{data.season.title}
									</span>
									{#if seasonSubtitle}
										<span class="text-fg-muted">{seasonSubtitle}</span>
									{/if}
									{#if data.season.currentEpisodeIndex != null && data.season.episodeCount != null}
										<span class="text-fg-secondary">
											Episode <span class="font-mono font-medium text-fg-primary tabular-nums">{data.season.currentEpisodeIndex}</span> of <span class="font-mono font-medium text-fg-primary tabular-nums">{data.season.episodeCount}</span> in season
										</span>
									{:else if data.season.currentEpisodeIndex != null}
										<span class="text-fg-secondary">
											Episode <span class="font-mono font-medium text-fg-primary tabular-nums">{data.season.currentEpisodeIndex}</span>
										</span>
									{/if}
								{/if}
							</div>

							<div class="flex shrink-0 flex-wrap items-center gap-3">
								{#if data.series?.ratingKey && data.series.ratingKey !== data.ratingKey}
									<button
										type="button"
										onclick={() => {
											if (data.series?.ratingKey) {
												const sid = data.serverId?.trim();
												void mediaDetailsModal.open(
													data.series.ratingKey,
													sid ? { serverId: sid } : undefined
												);
											}
										}}
										class="inline-flex min-h-9 shrink-0 cursor-pointer items-center gap-1 rounded-md px-1 font-heading text-xs font-semibold text-accent-hi transition-colors hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:min-h-7"
									>
										View Series
										<ArrowRight class="h-3.5 w-3.5" aria-hidden="true" />
									</button>
								{/if}
								{#if data.season?.ratingKey && data.season.ratingKey !== data.ratingKey}
									<button
										type="button"
										onclick={() => {
											if (data.season?.ratingKey) {
												const sid = data.serverId?.trim();
												void mediaDetailsModal.open(
													data.season.ratingKey,
													sid ? { serverId: sid } : undefined
												);
											}
										}}
										class="inline-flex min-h-9 shrink-0 cursor-pointer items-center gap-1 rounded-md px-1 font-heading text-xs font-semibold text-accent-hi transition-colors hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:min-h-7"
									>
										View Season
										<ArrowRight class="h-3.5 w-3.5" aria-hidden="true" />
									</button>
								{/if}
							</div>
						</div>

						{#if seasonProgressPercent !== null}
							<div aria-hidden="true" class="h-1.5 w-full overflow-hidden rounded-full bg-subtle">
								<div
									class="h-full rounded-full bg-accent transition-[width] duration-500 ease-[var(--ease-out-quart)] motion-reduce:transition-none"
									style:width={`${seasonProgressPercent}%`}
								></div>
							</div>
						{/if}
					</section>
				{/if}

				<!-- Credits & Library provenance strip (shown for movies, episodes, seasons, shows, and music) -->
				{#if !isArchived}
					<section aria-label="Metadata and library provenance" class="rounded-xl bg-elevated p-4">
						<dl class="grid grid-cols-2 gap-x-4 gap-y-3 sm:grid-cols-4">
							{#if isMusicMedia && normalizedMediaType === 'track'}
								<div class="min-w-0">
									<dt class="flex items-center gap-1.5 text-xs font-medium text-fg-muted">
										<Music class="h-3.5 w-3.5 shrink-0" aria-hidden="true" /> Artist
									</dt>
									<dd class="mt-1 break-words text-xs font-medium text-fg-primary">
										{data.grandparentTitle || '—'}
									</dd>
								</div>
								<div class="min-w-0">
									<dt class="flex items-center gap-1.5 text-xs font-medium text-fg-muted">
										<Disc3 class="h-3.5 w-3.5 shrink-0" aria-hidden="true" /> Album
									</dt>
									<dd class="mt-1 break-words text-xs font-medium text-fg-primary">
										{data.parentTitle || '—'}
									</dd>
								</div>
							{:else if isMusicMedia && normalizedMediaType === 'album'}
								<div class="min-w-0">
									<dt class="flex items-center gap-1.5 text-xs font-medium text-fg-muted">
										<Music class="h-3.5 w-3.5 shrink-0" aria-hidden="true" /> Artist
									</dt>
									<dd class="mt-1 break-words text-xs font-medium text-fg-primary">
										{data.grandparentTitle || data.parentTitle || '—'}
									</dd>
								</div>
							{:else if !isMusicMedia}
								<div class="min-w-0">
									<dt class="flex items-center gap-1.5 text-xs font-medium text-fg-muted">
										<Film class="h-3.5 w-3.5 shrink-0" aria-hidden="true" /> Director
									</dt>
									<dd class="mt-1 break-words text-xs font-medium text-fg-primary">
										{data.directors.length > 0 ? data.directors.join(', ') : '—'}
									</dd>
								</div>
							{/if}
							{#if !(isMusicMedia && normalizedMediaType === 'track')}
								<div class="min-w-0">
									<dt class="flex items-center gap-1.5 text-xs font-medium text-fg-muted">
										<Calendar class="h-3.5 w-3.5 shrink-0" aria-hidden="true" />
										{normalizedMediaType === 'episode' ? 'Aired' : 'Released'}
									</dt>
									<dd class="mt-1 font-mono text-xs font-medium text-fg-primary tabular-nums">
										{releaseDateDisplay}
									</dd>
								</div>
							{/if}
							<div class="min-w-0">
								<dt class="flex items-center gap-1.5 text-xs font-medium text-fg-muted">
									<FolderOpen class="h-3.5 w-3.5 shrink-0" aria-hidden="true" /> Library
								</dt>
								<dd class="mt-1 break-words text-xs font-medium text-fg-primary">
									{data.librarySectionTitle || '—'}
								</dd>
							</div>
							<div class="min-w-0">
								<dt class="flex items-center gap-1.5 text-xs font-medium text-fg-muted">
									<Clock class="h-3.5 w-3.5 shrink-0" aria-hidden="true" /> Added
								</dt>
								<dd class="mt-1 font-mono text-xs font-medium text-fg-primary tabular-nums">
									<Timestamp at={data.addedAtMs} />
								</dd>
							</div>
						</dl>
					</section>
				{/if}

				<!-- Technical Specs & Miru Play Summary -->
				<div class="grid grid-cols-1 gap-3.5 md:grid-cols-2">
					{#if data.technical}
						<section class="flex flex-col gap-3 rounded-xl bg-elevated p-4">
							<div class="flex items-center gap-2">
								<HardDrive class="h-4 w-4 shrink-0 text-fg-secondary" aria-hidden="true" />
								<h3 class="font-heading text-sm font-semibold text-fg-primary">
									Technical Specs
								</h3>
							</div>
							<dl class="grid grid-cols-2 gap-x-4 gap-y-2.5 text-xs">
								{#each technicalItems as spec (spec.label)}
									<div class="min-w-0">
										<dt class="text-xs font-medium text-fg-muted">
											{spec.label}
										</dt>
										<dd class="mt-0.5 break-words font-mono text-xs font-medium text-fg-primary tabular-nums">
											{#if spec.secondary}
												<span>{spec.value}</span><span
													class="mx-1 font-sans text-fg-muted"
													aria-hidden="true">·</span
												><span>{spec.secondary}</span>
											{:else}
												{spec.value}
											{/if}
										</dd>
									</div>
								{/each}
							</dl>
							{#if data.technical.subtitleLanguages.length > 0}
								<div class="border-t border-border/80 pt-3">
									<div class="flex items-center justify-between gap-2">
										<span class="flex items-center gap-1.5 text-xs font-medium text-fg-muted">
											<Subtitles class="h-3.5 w-3.5 shrink-0" aria-hidden="true" /> Subtitles
										</span>
										{#if data.technical.subtitleLanguages.length > SUBTITLE_PREVIEW_LIMIT}
											<button
												type="button"
												onclick={() => (showAllSubtitles = !showAllSubtitles)}
												aria-expanded={showAllSubtitles}
												aria-controls="media-details-subtitle-list"
												class="inline-flex min-h-9 cursor-pointer items-center rounded-md px-1 -mr-1 font-heading text-xs font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:min-h-7"
											>
												{#if showAllSubtitles}
													Show less<span class="sr-only"> subtitle languages</span>
												{:else}
													+{hiddenSubtitleCount} more<span class="sr-only"> subtitle languages</span>
												{/if}
											</button>
										{/if}
									</div>
									<div id="media-details-subtitle-list" class="mt-2 flex flex-wrap gap-1.5">
										{#each visibleSubtitles as lang, idx (`${lang}-${idx}`)}
											<Tag tone="neutral">{lang}</Tag>
										{/each}
									</div>
								</div>
							{/if}
						</section>
					{/if}

					<section
						class={cn(
							'flex flex-col gap-3 rounded-xl bg-elevated p-4',
							!data.technical && 'md:col-span-2'
						)}
					>
						<div class="flex flex-wrap items-center justify-between gap-2">
							<div class="flex items-center gap-2">
								<Play class="h-4 w-4 shrink-0 text-fg-secondary" aria-hidden="true" />
								<h3 class="font-heading text-sm font-semibold text-fg-primary">
									Miru Play Summary
								</h3>
							</div>
							{#if data.playSummary.averageCompletionPercent != null}
								<Tag tone="neutral">
									<span class="font-mono tabular-nums">
										{formatStatPercent(data.playSummary.averageCompletionPercent, 0)}
									</span> avg completion
								</Tag>
							{/if}
						</div>

						<dl
							class={cn(
								'grid divide-x divide-border border-y border-border/80 py-2.5',
								authStore.isAdmin ? 'grid-cols-3' : 'grid-cols-2'
							)}
						>
							<div class="pr-2.5">
								<dt class="text-xs font-medium text-fg-muted">Plays</dt>
								<dd class="mt-0.5 font-mono text-base font-bold text-fg-primary tabular-nums">
									{data.playSummary.totalPlays}
								</dd>
							</div>
							{#if authStore.isAdmin}
								<div class="px-2.5">
									<dt class="text-xs font-medium text-fg-muted">Users</dt>
									<dd class="mt-0.5 font-mono text-base font-bold text-fg-primary tabular-nums">
										{data.playSummary.uniqueUsers}
									</dd>
								</div>
							{/if}
							<div class="pl-2.5">
								<dt class="text-xs font-medium text-fg-muted">{isMusicMedia ? 'Listen Time' : 'Watch Time'}</dt>
								<dd class="mt-0.5 font-mono text-base font-bold text-fg-primary tabular-nums">
									{formatDurationSec(data.playSummary.totalWatchDurationSec)}
								</dd>
							</div>
						</dl>

						{#if deliveryTags.length > 0}
							<div class="flex flex-wrap items-center gap-1.5 text-xs">
								{#each deliveryTags as item (`${item.tone}:${item.label}`)}
									<Tag tone={item.tone}>
										{item.count} {item.label}
									</Tag>
								{/each}
							</div>
						{/if}

						<div class="text-xs text-fg-secondary">
							{#if data.playSummary.lastWatchedAtMs}
								{isMusicMedia ? 'Last played' : 'Last watched'} <Timestamp at={data.playSummary.lastWatchedAtMs} />
								{#if authStore.isAdmin && data.playSummary.lastWatchedUsername}
									by <span class="font-semibold text-fg-primary">{data.playSummary.lastWatchedUsername}</span>
								{/if}
							{:else}
								{isMusicMedia ? 'Not played yet.' : 'Not watched yet.'}
							{/if}
						</div>

						{#if data.seriesPlaySummary && data.seriesPlaySummary.totalPlays > 0 && normalizedMediaType !== 'movie' && normalizedMediaType !== 'show'}
							<div class="border-t border-border/80 pt-2.5 text-xs text-fg-secondary">
								<span class="font-heading font-semibold text-fg-primary">Series Total:</span>
								<span class="font-mono font-medium text-fg-primary tabular-nums">{data.seriesPlaySummary.totalPlays}</span>
								{data.seriesPlaySummary.totalPlays === 1 ? 'play' : 'plays'}
								{#if authStore.isAdmin}
									<span class="mx-1 text-fg-muted" aria-hidden="true">·</span>
									<span class="font-mono font-medium text-fg-primary tabular-nums">{data.seriesPlaySummary.uniqueUsers}</span>
									{data.seriesPlaySummary.uniqueUsers === 1 ? 'user' : 'users'}
								{/if}
								<span class="mx-1 text-fg-muted" aria-hidden="true">·</span>
								<span class="font-mono font-medium text-fg-primary tabular-nums">
									{formatDurationSec(data.seriesPlaySummary.totalWatchDurationSec)}
								</span>
								watched
							</div>
						{/if}
					</section>
				</div>

				<!-- Recent Plays (flattened hairline-divided rows directly in bg-elevated card, no nested bordered box) -->
				{#if recentPlays.length > 0}
					<section
						data-testid="media-details-recent-plays"
						class="flex flex-col gap-3 rounded-xl bg-elevated p-4"
					>
						<div class="flex flex-wrap items-center justify-between gap-2">
							<div class="flex flex-wrap items-center gap-2">
								<History class="h-4 w-4 shrink-0 text-fg-secondary" aria-hidden="true" />
								<h3 class="font-heading text-sm font-semibold text-fg-primary">
									Recent Plays
								</h3>
								{#if hasMoreRecentPlays}
									<span class="font-mono text-xs text-fg-muted tabular-nums">
										Latest {recentPlays.length} of {data.playSummary.totalPlays.toLocaleString()}
									</span>
								{/if}
							</div>
						</div>

						<ul class="-mx-1 flex flex-col divide-y divide-border/80 border-t border-border/80">
							{#each recentPlays as play (play.id)}
								{@const isExpanded = expandedPlayId === play.id}
								{@const panelId = `media-recent-play-panel-${play.id}`}
								{@const playIsTrack = play.mediaType.trim().toLowerCase() === 'track'}
								{@const pct = Math.min(100, Math.max(0, play.completionPercent))}
								{@const decision = getDecisionMeta(
									play.streamTech.streamDecision,
									play.streamTech.hwTranscode,
									{
										videoDecision: play.streamTech.videoDecision,
										audioDecision: play.streamTech.audioDecision,
										mediaType: play.mediaType
									}
								)}
								{@const viewerLabel = mediaUserLabel(
									play.displayName || play.username || play.userId,
									play.userDeactivated
								)}
								{@const childLabel = isContainerMedia ? formatRecentPlayChildLabel(play) : null}
								{@const videoSummary = formatVideoStreamSummary(play.streamTech)}
								{@const audioSummary = formatAudioStreamSummary(play.streamTech)}
								{@const containerSummary = formatCodecFlow(
									play.streamTech.container,
									play.streamTech.transcodeContainer
								)}
								{@const subtitleSummary = formatSubtitleDecision(play.streamTech.subtitleDecision)}
								{@const isVideoTranscode = decision.kind === 'hw_transcode' || decision.kind === 'sw_transcode'}
								{@const showViewerLink = authStore.isAdmin && !play.userDeactivated}
								{@const showChildLink =
									isContainerMedia && Boolean(play.ratingKey) && play.ratingKey !== data.ratingKey}
								<li class="flex flex-col">
									<button
										type="button"
										aria-expanded={isExpanded}
										aria-controls={panelId}
										onclick={() => toggleRecentPlay(play.id)}
										class="flex w-full cursor-pointer flex-col gap-2 rounded-lg px-2 py-2.5 text-left transition-colors duration-150 hover:bg-surface/75 focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none sm:flex-row sm:items-center sm:justify-between sm:gap-3"
									>
										<div class="flex min-w-0 flex-1 flex-col gap-0.5">
											{#if childLabel}
												<span title={childLabel} class="truncate text-xs font-semibold text-fg-primary">
													{childLabel}
												</span>
											{/if}
											<div class="flex flex-wrap items-center gap-x-1.5 gap-y-0.5 text-xs">
												{#if authStore.isAdmin}
													<span
														class={cn(
															'truncate',
															play.userDeactivated
																? 'text-fg-secondary'
																: 'font-medium text-fg-primary'
														)}
													>
														{viewerLabel}
													</span>
													<span class="text-fg-muted" aria-hidden="true">·</span>
												{/if}
												<span class="text-fg-secondary">
													<Timestamp at={play.stoppedAtMs} />
												</span>
											</div>
										</div>

										<div class="flex shrink-0 flex-wrap items-center gap-2 sm:flex-nowrap">
											<StatusBadge tone={decision.tone}>{decision.label}</StatusBadge>
											<span class="font-mono text-xs text-fg-secondary tabular-nums">
												{Math.round(pct)}%
												<span class="mx-1 font-sans text-fg-muted" aria-hidden="true">·</span>
												{formatDurationSec(play.watchedDurationSec)}
											</span>
											<ChevronDown
												class={cn(
													'ml-auto h-4 w-4 shrink-0 text-fg-muted transition-transform duration-150 motion-reduce:transition-none sm:ml-0',
													isExpanded && 'rotate-180 text-fg-primary'
												)}
												aria-hidden="true"
											/>
										</div>
									</button>

									{#if isExpanded}
										<div
											id={panelId}
											data-testid={`media-recent-play-detail-${play.id}`}
											transition:modalBanner={{ duration: 220, slideY: 0 }}
											onintrostart={onRecentPlayIntroStart}
											onintroend={onRecentPlayIntroEnd}
											onoutrostart={onRecentPlayOutroStart}
											onoutroend={onRecentPlayOutroEnd}
											class="mb-2 flex flex-col gap-3 rounded-lg bg-surface/75 px-3 py-3 text-xs"
										>
											{#if childLabel}
												<p class="font-heading text-xs font-semibold wrap-anywhere text-fg-primary">
													{childLabel}
												</p>
											{/if}
											<div class="grid grid-cols-1 gap-3 sm:grid-cols-3">
												<div class="flex min-w-0 flex-col gap-1.5">
													<h4 class="font-heading text-xs font-semibold text-fg-primary">
														Stream
													</h4>
													<dl class="flex flex-col gap-1">
														{#if !playIsTrack || videoSummary !== '—'}
															<div class="flex items-baseline justify-between gap-2">
																<dt class="shrink-0 text-fg-secondary">Video</dt>
																<dd class="min-w-0 text-right font-mono break-words text-fg-primary">{videoSummary}</dd>
															</div>
														{/if}
														<div class="flex items-baseline justify-between gap-2">
															<dt class="shrink-0 text-fg-secondary">Audio</dt>
															<dd class="min-w-0 text-right font-mono break-words text-fg-primary">{audioSummary}</dd>
														</div>
														{#if containerSummary}
															<div class="flex items-baseline justify-between gap-2">
																<dt class="shrink-0 text-fg-secondary">Container</dt>
																<dd class="min-w-0 text-right font-mono break-words text-fg-primary">{containerSummary}</dd>
															</div>
														{/if}
														{#if subtitleSummary}
															<div class="flex items-baseline justify-between gap-2">
																<dt class="shrink-0 text-fg-secondary">Subtitles</dt>
																<dd class="min-w-0 text-right font-medium break-words text-fg-primary">{subtitleSummary}</dd>
															</div>
														{/if}
														{#if isVideoTranscode}
															<div class="flex items-baseline justify-between gap-2">
																<dt class="shrink-0 text-fg-secondary">Hardware Accel</dt>
																<dd class="min-w-0 text-right font-medium text-fg-primary">
																	{decision.kind === 'hw_transcode' ? 'Enabled' : 'Software only'}
																</dd>
															</div>
														{/if}
														<div class="flex items-baseline justify-between gap-2">
															<dt class="shrink-0 text-fg-secondary">Bandwidth</dt>
															<dd class="min-w-0 text-right font-mono text-fg-primary tabular-nums">
																{play.streamTech.bandwidthKbps
																	? formatBandwidthKbps(play.streamTech.bandwidthKbps)
																	: '—'}
															</dd>
														</div>
													</dl>
												</div>

												<div class="flex min-w-0 flex-col gap-1.5">
													<h4 class="font-heading text-xs font-semibold text-fg-primary">
														Player & Network
													</h4>
													<dl class="flex flex-col gap-1">
														<div class="flex items-baseline justify-between gap-2">
															<dt class="shrink-0 text-fg-secondary">Player</dt>
															<dd class="min-w-0 text-right font-medium break-words text-fg-primary">
																{play.player.playerName || '—'}
															</dd>
														</div>
														<div class="flex items-baseline justify-between gap-2">
															<dt class="shrink-0 text-fg-secondary">Platform / App</dt>
															<dd class="min-w-0 text-right break-words text-fg-secondary">
																{formatPlayerPlatformApp(play.player)}
															</dd>
														</div>
														<div class="flex items-baseline justify-between gap-2">
															<dt class="shrink-0 text-fg-secondary">Network</dt>
															<dd
																data-testid="media-recent-play-network"
																class="min-w-0 text-right font-mono wrap-anywhere text-fg-primary"
															>
																{formatPlayerNetwork(play.player)}
															</dd>
														</div>
													</dl>
												</div>

												<div class="flex min-w-0 flex-col gap-1.5">
													<h4 class="font-heading text-xs font-semibold text-fg-primary">
														Session Timing
													</h4>
													<dl class="flex flex-col gap-1">
														<div class="flex items-baseline justify-between gap-2">
															<dt class="shrink-0 text-fg-secondary">Started</dt>
															<dd class="min-w-0 text-right font-mono text-fg-secondary">
																<Timestamp at={play.startedAtMs} absolute />
															</dd>
														</div>
														<div class="flex items-baseline justify-between gap-2">
															<dt class="shrink-0 text-fg-secondary">Stopped</dt>
															<dd class="min-w-0 text-right font-mono text-fg-secondary">
																<Timestamp at={play.stoppedAtMs} absolute />
															</dd>
														</div>
														<div class="flex items-baseline justify-between gap-2">
															<dt class="shrink-0 text-fg-secondary">
																{playIsTrack ? 'Played / Paused' : 'Watched / Paused'}
															</dt>
															<dd class="min-w-0 text-right font-mono text-fg-primary tabular-nums">
																{formatDurationSec(play.watchedDurationSec)} / {formatDurationSec(play.pausedDurationSec)}
															</dd>
														</div>
														{#if play.durationMs > 0}
															<div class="flex items-baseline justify-between gap-2">
																<dt class="shrink-0 text-fg-secondary">Progress</dt>
																<dd class="min-w-0 text-right font-mono text-fg-secondary tabular-nums">
																	{formatClockMs(play.viewOffsetMs)} / {formatClockMs(play.durationMs)}
																</dd>
															</div>
														{/if}
													</dl>
												</div>
											</div>

											{#if showViewerLink || showChildLink}
												<div class="flex flex-wrap items-center gap-x-4 gap-y-1.5 border-t border-border/70 pt-2.5">
													{#if showViewerLink}
														<a
															href={`/users/${encodeURIComponent(play.userId)}`}
															onclick={() => mediaDetailsModal.close({ restoreFocus: false })}
															class="inline-flex min-h-9 items-center gap-1 rounded-md px-1 -ml-1 font-heading text-xs font-semibold text-accent-hi transition-colors hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:min-h-7"
														>
															View {viewerLabel}
															<ArrowRight class="h-3.5 w-3.5" aria-hidden="true" />
														</a>
													{/if}
													{#if showChildLink}
														<button
															type="button"
															onclick={() => {
																const sid = data.serverId?.trim();
																void mediaDetailsModal.open(
																	play.ratingKey,
																	sid ? { serverId: sid } : undefined
																);
															}}
															class="inline-flex min-h-9 cursor-pointer items-center gap-1 rounded-md px-1 font-heading text-xs font-semibold text-accent-hi transition-colors hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:min-h-7"
														>
															View {playIsTrack ? 'track' : 'episode'}
															<ArrowRight class="h-3.5 w-3.5" aria-hidden="true" />
														</button>
													{/if}
												</div>
											{/if}
										</div>
									{/if}
								</li>
							{/each}
						</ul>
					</section>
				{/if}
			</div>
		</div>

		<!-- Footer: primary external server action is secondary; secondary internal/Seerr links are outline/ghost; 44px mobile touch targets -->
		<footer
			inert={mediaDetailsModal.refreshing || undefined}
			class="flex shrink-0 flex-wrap items-center gap-2 border-t border-border bg-surface px-4 py-3 safe-pb sm:px-5 sm:py-3.5"
		>
			{#if safeExternalUrl}
				<a
					href={safeExternalUrl}
					target="_blank"
					rel="noopener noreferrer"
					class={cn(
						buttonVariants({ variant: 'secondary', size: 'sm' }),
						'h-11 px-3 sm:h-9 sm:px-3.5'
					)}
				>
					<ExternalLink class="h-3.5 w-3.5 text-accent-hi" aria-hidden="true" />
					{openExternalLabel}<span class="sr-only"> (opens in a new tab)</span>
				</a>
			{/if}
			{#if hasAnyRecordedPlays}
				<a
					href={historyHref}
					data-sveltekit-reset={typeof window !== 'undefined' && window.location.pathname === '/history' ? 'false' : undefined}
					onclick={() => mediaDetailsModal.close({ restoreFocus: false })}
					class={cn(
						buttonVariants({ variant: safeExternalUrl ? 'outline' : 'secondary', size: 'sm' }),
						'h-11 px-3 sm:h-9 sm:px-3.5'
					)}
				>
					<History class="h-3.5 w-3.5 text-fg-secondary" aria-hidden="true" />
					{historyLinkLabel}
				</a>
			{/if}
			{#if safeSeerrUrl}
				<a
					href={safeSeerrUrl}
					target="_blank"
					rel="noopener noreferrer"
					class={cn(
						buttonVariants({ variant: 'ghost', size: 'sm' }),
						'h-11 px-3 sm:h-9 sm:px-3.5'
					)}
				>
					<ExternalLink class="h-3.5 w-3.5 text-fg-secondary" aria-hidden="true" />
					Open in Seerr<span class="sr-only"> (opens in a new tab)</span>
				</a>
			{/if}
			<Button
				variant="ghost"
				size="sm"
				class="ml-auto h-11 px-3 sm:h-9 sm:px-3.5"
				onclick={() => mediaDetailsModal.close()}
			>
				Close
			</Button>
		</footer>
	{/if}
	</div>
	{/if}
</dialog>

<style>
	.media-details-dialog:modal {
		overscroll-behavior: contain;
	}

	.media-details-dialog::backdrop {
		background: var(--modal-backdrop-bg);
		backdrop-filter: var(--modal-backdrop-filter);
		overflow: hidden;
		overscroll-behavior: contain;
	}

	.media-details-dialog[open] {
		display: flex;
		flex-direction: column;
		animation: miru-sheet-up 230ms var(--ease-out-quart) backwards;
	}

	.media-details-dialog[open]::backdrop {
		animation: miru-fade-in 180ms var(--ease-out-quart) backwards;
	}

	.media-details-body {
		scrollbar-width: thin;
		scrollbar-color: var(--ring-muted) transparent;
	}

	@media (min-width: 768px) {
		.media-details-dialog[open] {
			animation: miru-dialog-in 210ms var(--ease-out-quart) backwards;
		}
	}

	:global(:root[data-motion='reduced']) .media-details-dialog[open],
	:global(:root[data-motion='reduced']) .media-details-dialog[open]::backdrop {
		animation: none;
	}

	@media (prefers-reduced-motion: reduce) {
		:global(:root:not([data-motion='full'])) .media-details-dialog[open],
		:global(:root:not([data-motion='full'])) .media-details-dialog[open]::backdrop {
			animation: none;
		}
	}
</style>
