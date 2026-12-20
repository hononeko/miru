<script lang="ts">
	import ArrowRight from '@lucide/svelte/icons/arrow-right';
	import Film from '@lucide/svelte/icons/film';
	import Music from '@lucide/svelte/icons/music';
	import Tv from '@lucide/svelte/icons/tv';
	import Layers from '@lucide/svelte/icons/layers';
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
	import { modalBanner } from '$lib/motion';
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
			stopRecentPlayScrollFollow?.();
			return;
		}
		const itemKey = data ? `${data.serverId ?? ''}:${data.ratingKey}` : null;
		if (!itemKey || itemKey === lastResetItemKey) return;
		lastResetItemKey = itemKey;
		failedBackdrops = [];
		showAllSubtitles = false;
		showAllSeerrRequests = false;
		expandedPlayId = null;
		recentPlayTransitionCount = 0;
		stopRecentPlayScrollFollow?.();
		if (modalBodyEl) {
			modalBodyEl.scrollTop = 0;
		}
	});

	function handleNativeClose() {
		if (mediaDetailsModal.isOpen) {
			mediaDetailsModal.close();
		}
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
			return [data.parentTitle ?? data.grandparentTitle, data.year, data.studio]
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
		return Math.min(100, Math.max(4, (cur / total) * 100));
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

	const technicalItems = $derived.by(() => {
		const tech = data?.technical;
		if (!tech) return [];
		const videoValue = [
			tech.videoResolution?.toUpperCase(),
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
		const items: { tone: 'direct-play' | 'direct-stream' | 'hw-transcode'; count: number; label: string }[] = [
			{ tone: 'direct-play', count: summary.directPlay, label: 'Direct Play' },
			{ tone: 'direct-stream', count: summary.directStream, label: 'Direct Stream' },
			{
				tone: isMusicMedia ? 'direct-stream' : 'hw-transcode',
				count: summary.transcode,
				label: isMusicMedia ? 'Audio Transcode' : 'Transcode'
			}
		];
		return items.filter((item) => item.count > 0);
	});

	const modalHeading = $derived.by(() => {
		if (data) return data.title;
		if (mediaDetailsModal.loading) return 'Loading media details';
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
	use:sheetDrag={{ onDismiss: () => mediaDetailsModal.close() }}
	class={cn(
		'media-details-dialog fixed inset-x-0 bottom-0 top-auto z-50 m-0 max-h-[90dvh] w-full max-w-none overflow-hidden rounded-t-2xl border-t border-border-strong bg-surface text-fg-primary shadow-2xl focus:outline-none md:inset-0 md:m-auto md:max-h-[88dvh] md:w-[calc(100%-2rem)] md:rounded-2xl md:border',
		isErrorOnly ? 'md:max-w-lg' : 'md:max-w-3xl',
		mediaDetailsModal.loading && !data && 'h-[90dvh] md:h-fit md:min-h-[28rem]'
	)}
>
	{#if mediaDetailsModal.isOpen}
	<div
		use:smoothResize={{ duration: 240, enabled: !isMobile.current && recentPlayTransitionCount === 0 }}
		class="relative flex min-h-0 flex-auto flex-col overflow-hidden"
	>
	{#if mediaDetailsModal.loading && !data}
		<div class="flex min-h-0 flex-auto flex-col overflow-hidden" aria-busy="true">
			<!-- Skeleton hero matching the loaded sheet proportions so height never jumps when data arrives -->
			<div class="relative border-b border-border bg-elevated">
				<div
					data-sheet-drag-handle
					class="absolute inset-x-0 top-0 z-10 flex cursor-grab touch-none justify-center pt-2.5 pb-2 active:cursor-grabbing md:hidden"
				>
					<div class="h-1 w-10 rounded-full bg-border-strong"></div>
				</div>
				<button
					type="button"
					onclick={() => mediaDetailsModal.close()}
					aria-label="Close media details"
					class="absolute top-2.5 right-2.5 z-20 inline-flex h-8 w-8 cursor-pointer items-center justify-center rounded-md border border-border/80 bg-surface/90 text-fg-secondary backdrop-blur-sm transition-[background-color,color,transform,translate,scale] duration-150 hover:bg-surface hover:text-fg-primary active:scale-90 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:active:scale-100"
				>
					<X class="h-4 w-4" aria-hidden="true" />
				</button>
				<h2 id={titleId} class="sr-only">{modalHeading}</h2>
				<div class="relative flex flex-row items-start gap-3.5 p-4 pt-7 sm:items-end sm:gap-5 sm:p-6 sm:pt-7 md:pt-6">
					<Skeleton rounded="lg" class="h-[114px] w-[76px] shrink-0 sm:h-[152px] sm:w-[102px]" />
					<div class="flex min-w-0 flex-1 flex-col gap-2.5 pr-9">
						<Skeleton rounded="lg" class="h-7 w-2/3 max-w-xs" />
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
				<Button variant="ghost" size="sm" onclick={() => mediaDetailsModal.close()}>Close</Button>
			</footer>
		</div>
	{:else if isErrorOnly}
		<div class="relative flex items-center justify-between gap-3 border-b border-border px-5 pt-7 pb-3.5 md:pt-4">
			<div
				data-sheet-drag-handle
				class="absolute inset-x-0 top-0 z-10 flex cursor-grab touch-none justify-center pt-2.5 pb-2 active:cursor-grabbing md:hidden"
			>
				<div class="h-1 w-10 rounded-full bg-border-strong"></div>
			</div>
			<h2 id={titleId} class="font-heading text-base font-semibold text-fg-primary">
				{modalHeading}
			</h2>
			<button
				type="button"
				onclick={() => mediaDetailsModal.close()}
				aria-label="Close media details"
				class="inline-flex h-8 w-8 shrink-0 cursor-pointer items-center justify-center rounded-lg text-fg-muted transition-[background-color,color,transform,translate,scale] duration-150 hover:bg-elevated hover:text-fg-primary active:scale-90 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:active:scale-100"
			>
				<X class="h-4 w-4" aria-hidden="true" />
			</button>
		</div>
		<div class="flex flex-1 flex-col items-center justify-center gap-3.5 px-6 py-10 text-center safe-pb sm:py-12">
			<div class="flex h-11 w-11 items-center justify-center rounded-full bg-danger-soft text-danger">
				<AlertCircle class="h-5 w-5" aria-hidden="true" />
			</div>
			<div class="max-w-md">
				<p class="font-heading text-sm font-semibold text-fg-primary">Unable to load media details</p>
				<p class="mt-1.5 text-xs leading-relaxed text-fg-secondary">{mediaDetailsModal.error}</p>
			</div>
			<div class="flex items-center gap-2 pt-1">
				{#if mediaDetailsModal.ratingKey && mediaDetailsModal.errorRetryable}
					<Button
						variant="secondary"
						size="sm"
						onclick={() => {
							if (mediaDetailsModal.ratingKey) {
								const sid = mediaDetailsModal.serverId?.trim();
								void mediaDetailsModal.open(
									mediaDetailsModal.ratingKey,
									sid ? { serverId: sid } : undefined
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
					onclick={() => mediaDetailsModal.close()}
				>
					Close
				</Button>
			</div>
		</div>
	{:else if data}
		{#if mediaDetailsModal.refreshing}
			<div
				class="pointer-events-none absolute inset-x-0 top-0 z-30 h-0.5 overflow-hidden bg-subtle/60"
				aria-hidden="true"
			>
				<div class="h-full w-2/5 rounded-full bg-primary animate-indeterminate motion-reduce:animate-none"></div>
			</div>
		{/if}
		<!-- Scrollable body: flex-auto, not flex-1, because WebKit before 26.4 resolves a 0% basis to 0px in an
		auto-height dialog and collapses the modal -->
		<div
			bind:this={modalBodyEl}
			data-modal-body
			aria-busy={mediaDetailsModal.refreshing || undefined}
			class={cn(
				'media-details-body min-h-0 flex-auto overflow-y-auto overscroll-contain transition-opacity duration-150 motion-reduce:transition-none',
				mediaDetailsModal.refreshing && 'opacity-65'
			)}
		>
			<!-- Hero Banner -->
			<div class="relative overflow-hidden border-b border-border bg-elevated">
				<!-- Mobile drag indicator sits inside the hero so art reaches the top edge without floating over scrolled content -->
				<div
					data-sheet-drag-handle
					class="absolute inset-x-0 top-0 z-10 flex cursor-grab touch-none justify-center pt-2.5 pb-2 active:cursor-grabbing md:hidden"
				>
					<div class="h-1 w-10 rounded-full bg-border-strong"></div>
				</div>
				<button
					type="button"
					onclick={() => mediaDetailsModal.close()}
					aria-label="Close media details"
					class="absolute top-2.5 right-2.5 z-20 inline-flex h-8 w-8 cursor-pointer items-center justify-center rounded-md border border-border/80 bg-surface/90 text-fg-secondary backdrop-blur-sm transition-[background-color,color,transform,translate,scale] duration-150 hover:bg-surface hover:text-fg-primary active:scale-90 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:active:scale-100"
				>
					<X class="h-4 w-4" aria-hidden="true" />
				</button>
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
							backdropReady ? 'opacity-25' : 'opacity-0'
						)}
					/>
				{/if}
				<div
					class="pointer-events-none absolute inset-0 bg-gradient-to-t from-surface via-surface/85 to-surface/40"
				></div>

				<div class="relative flex flex-row items-start gap-3.5 p-4 pt-7 sm:items-end sm:gap-5 sm:p-6 sm:pt-7 md:pt-6">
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
								'shrink-0 shadow-sm',
								isMusicMedia
									? 'h-[96px] w-[96px] sm:h-[136px] sm:w-[136px]'
									: 'h-[114px] w-[76px] sm:h-[152px] sm:w-[102px]'
							)}
						/>
					{/if}

					<div class="flex min-w-0 flex-1 flex-col gap-1.5">
						<h2
							id={titleId}
							class="pr-10 font-display text-xl font-bold leading-tight text-balance text-fg-primary sm:text-[1.75rem]"
						>
							{data.title}
						</h2>

						{#if heroSubtitle}
							<p class="text-xs font-medium text-fg-secondary sm:text-sm">{heroSubtitle}</p>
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
							{#if data.technical?.videoResolution}
								<Tag tone="neutral" mono>{data.technical.videoResolution.toUpperCase()}</Tag>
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
								<div class="flex flex-wrap items-center gap-x-1.5 gap-y-0.5">
									<span class="inline-flex items-center gap-1">
										<span>Requested by</span>
										{#if !authStore.isAdmin}
											<span class="font-medium text-fg-primary">you</span>
										{:else if primaryHref}
											<a
												href={primaryHref}
												onclick={() => mediaDetailsModal.close()}
												class="inline-flex min-h-6 items-center rounded-sm font-heading font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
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
											class="inline-flex min-h-6 cursor-pointer items-center rounded-md px-0.5 font-heading text-xs font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
										>
											{showAllSeerrRequests ? 'Show less' : `+${extraSeerrRequests.length} more`}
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
											<li class="flex flex-wrap items-center gap-x-1.5 gap-y-0.5">
												{#if !authStore.isAdmin}
													<span class="inline-flex min-h-6 items-center font-medium text-fg-primary">You</span>
												{:else if reqHref}
													<a
														href={reqHref}
														onclick={() => mediaDetailsModal.close()}
														class="inline-flex min-h-6 items-center rounded-sm font-heading font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
													>{req.requesterDisplayName}</a>
												{:else}
													<span class="inline-flex min-h-6 items-center font-medium text-fg-primary">{req.requesterDisplayName}</span>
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

			<!-- Main Details Content -->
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
						<h3 class="font-heading text-xs font-semibold text-fg-muted">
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

				<!-- Dedicated Series Overview + Season Details Cards -->
				{#if !isArchived && (data.series || data.season)}
					<div class="grid grid-cols-1 gap-3.5 md:grid-cols-2">
						{#if data.series}
							<section class="flex flex-col gap-3 rounded-xl bg-elevated p-4">
								<div class="flex items-center justify-between gap-2">
									<div class="flex items-center gap-2">
										<Tv class="h-4 w-4 shrink-0 text-fg-secondary" aria-hidden="true" />
										<h3 class="font-heading text-xs font-semibold text-fg-primary">
											Series Overview
										</h3>
									</div>
									{#if data.series.ratingKey && data.series.ratingKey !== data.ratingKey}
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
											class="inline-flex min-h-7 shrink-0 cursor-pointer items-center gap-1 rounded-md px-1 -mr-1 font-heading text-xs font-semibold text-accent-hi transition-colors hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
										>
											View Series
											<ArrowRight class="h-3.5 w-3.5" aria-hidden="true" />
										</button>
									{/if}
								</div>

								<div>
									<p class="font-heading text-sm font-bold text-fg-primary">{data.series.title}</p>
									{#if data.series.year || data.series.studio || data.series.contentRating}
										<p class="mt-0.5 text-xs text-fg-secondary">
											{[data.series.year, data.series.studio, data.series.contentRating]
												.filter(Boolean)
												.join(' · ')}
										</p>
									{/if}
								</div>

								<dl class="grid grid-cols-2 divide-x divide-border border-y border-border/80 py-2.5">
									<div class="pr-3">
										<dt class="text-xs font-medium text-fg-muted">Seasons</dt>
										<dd class="mt-0.5 font-mono text-base font-bold text-fg-primary tabular-nums">
											{data.series.seasonCount != null ? data.series.seasonCount : '—'}
										</dd>
									</div>
									<div class="pl-3">
										<dt class="text-xs font-medium text-fg-muted">Total Episodes</dt>
										<dd class="mt-0.5 font-mono text-base font-bold text-fg-primary tabular-nums">
											{data.series.episodeCount != null ? data.series.episodeCount : '—'}
										</dd>
									</div>
								</dl>

								{#if data.series.summary}
									<p class="line-clamp-4 text-xs leading-relaxed text-fg-secondary">
										{data.series.summary}
									</p>
								{/if}
							</section>
						{/if}

						{#if data.season}
							<section class="flex flex-col gap-3 rounded-xl bg-elevated p-4">
								<div class="flex items-center justify-between gap-2">
									<div class="flex items-center gap-2">
										<Layers class="h-4 w-4 shrink-0 text-fg-secondary" aria-hidden="true" />
										<h3 class="font-heading text-xs font-semibold text-fg-primary">
											Season Details
										</h3>
									</div>
									{#if data.season.ratingKey && data.season.ratingKey !== data.ratingKey}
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
											class="inline-flex min-h-7 shrink-0 cursor-pointer items-center gap-1 rounded-md px-1 -mr-1 font-heading text-xs font-semibold text-accent-hi transition-colors hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
										>
											View Season
											<ArrowRight class="h-3.5 w-3.5" aria-hidden="true" />
										</button>
									{/if}
								</div>

								<div>
									<p class="font-heading text-sm font-bold text-fg-primary">{data.season.title}</p>
									{#if seasonSubtitle}
										<p class="mt-0.5 text-xs text-fg-secondary">{seasonSubtitle}</p>
									{/if}
								</div>

								{#if seasonProgressPercent !== null}
									<div class="flex flex-col gap-1.5 border-y border-border/80 py-2.5">
										<div class="flex items-center justify-between text-xs">
											<span class="font-medium text-fg-secondary">
												Episode {data.season.currentEpisodeIndex} of {data.season.episodeCount}
											</span>
											<span class="font-mono text-fg-muted tabular-nums">
												{data.season.currentEpisodeIndex}/{data.season.episodeCount}
											</span>
										</div>
										<div class="h-1.5 w-full overflow-hidden rounded-full bg-subtle">
											<div
												class="h-full rounded-full bg-accent transition-[width] duration-500 ease-[var(--ease-out-quart)] motion-reduce:transition-none"
												style:width={`${seasonProgressPercent}%`}
											></div>
										</div>
									</div>
								{:else if data.season.currentEpisodeIndex != null}
									<p class="border-y border-border/80 py-2.5 text-xs font-medium text-fg-secondary">
										Episode {data.season.currentEpisodeIndex}
									</p>
								{/if}

								{#if data.season.summary}
									<p class="line-clamp-4 text-xs leading-relaxed text-fg-secondary">
										{data.season.summary}
									</p>
								{/if}
							</section>
						{/if}
					</div>
				{:else if !isArchived}
					<!-- Credits & Library strip for standalone movies / items -->
					<section class="grid grid-cols-2 gap-x-4 gap-y-3 rounded-xl bg-elevated p-4 sm:grid-cols-4">
						<div class="min-w-0">
							{#if isMusicMedia}
								<span class="flex items-center gap-1.5 text-xs font-medium text-fg-muted">
									<Music class="h-3.5 w-3.5 shrink-0" aria-hidden="true" /> Artist
								</span>
								<p class="mt-1 break-words text-xs font-medium text-fg-primary">
									{normalizedMediaType === 'artist'
										? data.title
										: (data.grandparentTitle || data.parentTitle || '—')}
								</p>
							{:else}
								<span class="flex items-center gap-1.5 text-xs font-medium text-fg-muted">
									<Film class="h-3.5 w-3.5 shrink-0" aria-hidden="true" /> Director
								</span>
								<p class="mt-1 break-words text-xs font-medium text-fg-primary">
									{data.directors.length > 0 ? data.directors.join(', ') : '—'}
								</p>
							{/if}
						</div>
						<div class="min-w-0">
							<span class="flex items-center gap-1.5 text-xs font-medium text-fg-muted">
								<Calendar class="h-3.5 w-3.5 shrink-0" aria-hidden="true" /> Released
							</span>
							<p class="mt-1 font-mono text-xs font-medium text-fg-primary tabular-nums">
								{releaseDateDisplay}
							</p>
						</div>
						<div class="min-w-0">
							<span class="flex items-center gap-1.5 text-xs font-medium text-fg-muted">
								<FolderOpen class="h-3.5 w-3.5 shrink-0" aria-hidden="true" /> Library
							</span>
							<p class="mt-1 break-words text-xs font-medium text-fg-primary">
								{data.librarySectionTitle || '—'}
							</p>
						</div>
						<div class="min-w-0">
							<span class="flex items-center gap-1.5 text-xs font-medium text-fg-muted">
								<Clock class="h-3.5 w-3.5 shrink-0" aria-hidden="true" /> Added
							</span>
							<p class="mt-1 font-mono text-xs font-medium text-fg-primary tabular-nums">
								<Timestamp at={data.addedAtMs} />
							</p>
						</div>
					</section>
				{/if}

				<!-- Technical Specs & Miru Play Summary -->
				<div class="grid grid-cols-1 gap-3.5 md:grid-cols-2">
					{#if data.technical}
						<section class="flex flex-col gap-3 rounded-xl bg-elevated p-4">
							<div class="flex items-center gap-2">
								<HardDrive class="h-4 w-4 shrink-0 text-fg-secondary" aria-hidden="true" />
								<h3 class="font-heading text-xs font-semibold text-fg-primary">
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
												class="inline-flex min-h-7 cursor-pointer items-center rounded-md px-1 -mr-1 font-heading text-xs font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
											>
												{showAllSubtitles ? 'Show less' : `+${hiddenSubtitleCount} more`}
											</button>
										{/if}
									</div>
									<div class="mt-2 flex flex-wrap gap-1.5">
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
								<h3 class="font-heading text-xs font-semibold text-fg-primary">
									Miru Play Summary
								</h3>
							</div>
							{#if data.playSummary.averageCompletionPercent != null}
								<Tag tone="neutral" class="tabular-nums">
									{formatStatPercent(data.playSummary.averageCompletionPercent, 0)} avg completion
								</Tag>
							{/if}
						</div>

						<dl class="grid grid-cols-3 divide-x divide-border border-y border-border/80 py-2.5">
							<div class="pr-2.5">
								<dt class="text-xs font-medium text-fg-muted">Plays</dt>
								<dd class="mt-0.5 font-mono text-base font-bold text-fg-primary tabular-nums">
									{data.playSummary.totalPlays}
								</dd>
							</div>
							<div class="px-2.5">
								<dt class="text-xs font-medium text-fg-muted">Users</dt>
								<dd class="mt-0.5 font-mono text-base font-bold text-fg-primary tabular-nums">
									{data.playSummary.uniqueUsers}
								</dd>
							</div>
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
								{#if data.playSummary.lastWatchedUsername}
									by <span class="font-semibold text-fg-primary">{data.playSummary.lastWatchedUsername}</span>
								{/if}
							{:else}
								{isMusicMedia ? 'Not played yet.' : 'Not watched yet.'}
							{/if}
						</div>

						{#if data.seriesPlaySummary && data.seriesPlaySummary.totalPlays > 0 && data.mediaType !== 'movie' && data.mediaType !== 'show'}
							<div class="border-t border-border/80 pt-2.5 text-xs text-fg-secondary">
								<span class="font-heading font-semibold text-fg-primary">Series Total:</span>
								<span class="font-mono font-medium text-fg-primary tabular-nums">{data.seriesPlaySummary.totalPlays}</span>
								{data.seriesPlaySummary.totalPlays === 1 ? 'play' : 'plays'}
								<span class="mx-1 text-fg-muted" aria-hidden="true">·</span>
								<span class="font-mono font-medium text-fg-primary tabular-nums">{data.seriesPlaySummary.uniqueUsers}</span>
								{data.seriesPlaySummary.uniqueUsers === 1 ? 'user' : 'users'}
								<span class="mx-1 text-fg-muted" aria-hidden="true">·</span>
								<span class="font-mono font-medium text-fg-primary tabular-nums">
									{formatDurationSec(data.seriesPlaySummary.totalWatchDurationSec)}
								</span>
								watched
							</div>
						{/if}
					</section>
				</div>

				<!-- Recent Plays -->
				{#if recentPlays.length > 0}
					<section
						data-testid="media-details-recent-plays"
						class="flex flex-col gap-3 rounded-xl bg-elevated p-4"
					>
						<div class="flex flex-wrap items-center justify-between gap-2">
							<div class="flex flex-wrap items-center gap-2">
								<History class="h-4 w-4 shrink-0 text-fg-secondary" aria-hidden="true" />
								<h3 class="font-heading text-xs font-semibold text-fg-primary">
									Recent Plays
								</h3>
								{#if hasMoreRecentPlays}
									<span class="font-mono text-xs text-fg-muted tabular-nums">
										Latest {recentPlays.length} of {data.playSummary.totalPlays.toLocaleString()}
									</span>
								{/if}
							</div>
							{#if hasMoreRecentPlays}
								<a
									href={historyHref}
									data-sveltekit-reset={typeof window !== 'undefined' && window.location.pathname === '/history' ? 'false' : undefined}
									onclick={() => mediaDetailsModal.close()}
									class="inline-flex min-h-7 shrink-0 items-center gap-1 rounded-md px-1 -mr-1 font-heading text-xs font-semibold text-accent-hi transition-colors hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
								>
									View all in History
									<ArrowRight class="h-3.5 w-3.5" aria-hidden="true" />
								</a>
							{/if}
						</div>

						<ul class="flex flex-col divide-y divide-border/80 overflow-hidden rounded-lg border border-border/80 bg-surface/60">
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
								{@const showViewerLink = authStore.isAdmin && !play.userDeactivated}
								{@const showChildLink =
									isContainerMedia && Boolean(play.ratingKey) && play.ratingKey !== data.ratingKey}
								<li class="flex flex-col">
									<button
										type="button"
										aria-expanded={isExpanded}
										aria-controls={panelId}
										onclick={() => toggleRecentPlay(play.id)}
										class="flex w-full cursor-pointer flex-col gap-2 px-3 py-2.5 text-left transition-colors duration-150 hover:bg-subtle/60 focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none sm:flex-row sm:items-center sm:justify-between sm:gap-3"
									>
										<div class="flex min-w-0 flex-1 flex-col gap-0.5">
											{#if childLabel}
												<span class="truncate text-xs font-semibold text-fg-primary">
													{childLabel}
												</span>
											{/if}
											<div class="flex flex-wrap items-center gap-x-1.5 gap-y-0.5 text-xs">
												{#if authStore.isAdmin}
													<span
														class={cn(
															'truncate',
															play.userDeactivated
																? 'text-fg-muted'
																: 'font-medium text-fg-primary'
														)}
													>
														{viewerLabel}
													</span>
													<span class="text-fg-muted" aria-hidden="true">·</span>
												{/if}
												<span class="text-fg-muted">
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
											class="flex flex-col gap-3 border-t border-border/70 bg-elevated/80 px-3.5 py-3 text-xs"
										>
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
														{#if !playIsTrack || decision.kind === 'hw_transcode'}
															<div class="flex items-baseline justify-between gap-2">
																<dt class="shrink-0 text-fg-secondary">Hardware Accel</dt>
																<dd class="min-w-0 text-right font-medium text-fg-primary">
																	{decision.kind === 'hw_transcode' ? 'Enabled (HW)' : 'No'}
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
															onclick={() => mediaDetailsModal.close()}
															class="inline-flex min-h-7 items-center gap-1 rounded-md px-1 -ml-1 font-heading text-xs font-semibold text-accent-hi transition-colors hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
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
															class="inline-flex min-h-7 cursor-pointer items-center gap-1 rounded-md px-1 font-heading text-xs font-semibold text-accent-hi transition-colors hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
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

		<!-- Footer -->
		<footer class="flex shrink-0 flex-wrap items-center gap-2 border-t border-border bg-surface px-4 py-3 safe-pb sm:px-5 sm:py-3.5">
			<a
				href={historyHref}
				data-sveltekit-reset={typeof window !== 'undefined' && window.location.pathname === '/history' ? 'false' : undefined}
				onclick={() => mediaDetailsModal.close()}
				class={cn(
					buttonVariants({ variant: 'secondary', size: 'sm' }),
					'px-2.5 sm:h-9 sm:px-3.5'
				)}
			>
				<History class="h-3.5 w-3.5 text-accent-hi" aria-hidden="true" />
				Filter in History
			</a>
			{#if safeExternalUrl}
				<a
					href={safeExternalUrl}
					target="_blank"
					rel="noopener noreferrer"
					class={cn(
						buttonVariants({ variant: 'secondary', size: 'sm' }),
						'px-2.5 sm:h-9 sm:px-3.5'
					)}
				>
					<ExternalLink class="h-3.5 w-3.5 text-accent-hi" aria-hidden="true" />
					{openExternalLabel}
				</a>
			{/if}
			{#if safeSeerrUrl}
				<a
					href={safeSeerrUrl}
					target="_blank"
					rel="noopener noreferrer"
					class={cn(
						buttonVariants({ variant: 'secondary', size: 'sm' }),
						'px-2.5 sm:h-9 sm:px-3.5'
					)}
				>
					<ExternalLink class="h-3.5 w-3.5 text-accent-hi" aria-hidden="true" />
					Open in Seerr
				</a>
			{/if}
			<Button
				variant="ghost"
				size="sm"
				class="ml-auto sm:h-9 sm:px-3.5"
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
