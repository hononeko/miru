<script lang="ts">
	import ChevronDown from '@lucide/svelte/icons/chevron-down';
	import OctagonX from '@lucide/svelte/icons/octagon-x';
	import type { ActiveStreamDto } from '$api/types';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Button from '$components/ui/Button.svelte';
	import Timestamp from '$components/ui/Timestamp.svelte';
	import ProxiedImage from './ProxiedImage.svelte';
	import ServerBadge from './ServerBadge.svelte';
	import { authStore } from '$stores/auth.svelte';
	import { clock } from '$stores/clock.svelte';
	import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
	import { preferencesStore } from '$stores/preferences.svelte';
	import { serversStore } from '$stores/servers.svelte';
	import {
		blurCrossfade,
		easeInOutCubic,
		easeOutCubic,
		prefersReducedMotion,
		staggeredDisclosure
	} from '$lib/motion';
	import {
		cn,
		formatBandwidthKbps,
		formatClockMs,
		formatElapsedWatching,
		formatLivePlayerLabel,
		formatMediaTitle,
		formatResolutionLabel,
		formatStreamDecision,
		getDecisionMeta,
		isLiveTvMedia,
		isTrackMedia
	} from '$lib/utils';

	type Props = {
		stream: ActiveStreamDto;
		class?: string;
		onTerminate?: (stream: ActiveStreamDto) => void;
		terminating?: boolean;
		/** Inline termination status when an admin requested stopping this stream */
		terminationNotice?: { overdue: boolean; reason: string } | null;
		onResendTerminate?: (stream: ActiveStreamDto, reason: string) => void;
		/** Miru is not receiving live updates, so this is the last known state rather than the current one */
		stale?: boolean;
		/** True when the connection to Miru is completely offline and termination cannot be dispatched */
		offline?: boolean;
		/** Notifies parent layout containers (e.g. smoothResize) while Details expand/collapse is in flight */
		onDetailsTransition?: (active: boolean) => void;
	};

	let {
		stream,
		class: className = '',
		onTerminate,
		terminating = false,
		terminationNotice = null,
		onResendTerminate,
		stale = false,
		offline = false,
		onDetailsTransition
	}: Props = $props();

	let detailsOpen = $state(false);
	let detailsTransitionActive = false;

	function setDetailsTransition(active: boolean) {
		if (detailsTransitionActive === active) return;
		detailsTransitionActive = active;
		onDetailsTransition?.(active);
	}

	function toggleDetails() {
		if (!prefersReducedMotion()) {
			setDetailsTransition(true);
		}
		detailsOpen = !detailsOpen;
	}

	$effect(() => {
		return () => {
			if (detailsTransitionActive) {
				detailsTransitionActive = false;
				onDetailsTransition?.(false);
			}
		};
	});

	const titleId = $props.id();
	const titles = $derived(formatMediaTitle(stream.media));
	const isTrack = $derived(isTrackMedia(stream.media.mediaType));
	const isLiveTv = $derived(isLiveTvMedia(stream.media.mediaType));
	const useSquareArtwork = $derived(isTrack || isLiveTv);
	const decision = $derived(
		getDecisionMeta(stream.technical.streamDecision, stream.technical.hwTranscode, {
			videoDecision: stream.technical.videoDecision,
			audioDecision: stream.technical.audioDecision,
			mediaType: stream.media.mediaType
		})
	);
	const stateLower = $derived((stream.state || 'playing').toLowerCase());
	const isPaused = $derived(stateLower === 'paused');
	const isBuffering = $derived(stateLower === 'buffering');
	const playbackBadgeKey = $derived<'stale' | 'paused' | 'buffering' | 'live' | 'playing'>(
		stale ? 'stale' : isPaused ? 'paused' : isBuffering ? 'buffering' : isLiveTv ? 'live' : 'playing'
	);
	const durationMs = $derived(stream.media.durationMs ?? 0);
	const serverOffsetMs = $derived(stream.viewOffsetMs ?? 0);
	const progressPct = $derived(Math.min(100, Math.max(0, stream.progressPercent ?? 0)));

	let progressFillEl: HTMLDivElement | undefined = $state();
	let smoothOffsetMs = $state<number | null>(null);
	let stateBadgeWidth = $state<number | null>(null);
	let activeStateBadgeEl: HTMLElement | null = null;

	function trackStateBadgeWidth(node: HTMLElement) {
		activeStateBadgeEl = node;
		const measure = () => {
			if (activeStateBadgeEl !== node) return;
			// Prefer unscaled layout width (offsetWidth) so enter scale() transforms never skew the slot width.
			const nextWidth = Math.ceil(node.offsetWidth || node.getBoundingClientRect().width);
			if (nextWidth > 0) {
				stateBadgeWidth = nextWidth;
			}
		};
		measure();
		if (typeof ResizeObserver === 'undefined') return;
		const ro = new ResizeObserver(measure);
		ro.observe(node);
		return () => {
			ro.disconnect();
			if (activeStateBadgeEl === node) {
				activeStateBadgeEl = null;
			}
		};
	}

	const canTerminate = $derived(serversStore.supportsTermination(stream.serverId, stream.serverType));
	const canOpenMediaDetails = $derived(
		serversStore.supportsMediaDetails(stream.serverId, stream.serverType)
	);
	const hasPlaybackProgress = $derived(
		serversStore.supportsPlaybackProgress(stream.serverId, stream.serverType)
	);
	const showProgressBar = $derived(hasPlaybackProgress && durationMs > 0);

	$effect(() => {
		if (!isLiveTv || showProgressBar || stale) return;
		return clock.use();
	});

	const elapsedWatchingLabel = $derived(
		isLiveTv && !showProgressBar ? formatElapsedWatching(stream.startedAtMs, clock.now) : null
	);

	const smoothProgressActive = $derived.by(() => {
		// Read motionPreference reactively so switching Reduced <-> Full toggles interpolation immediately.
		void preferencesStore.prefs.motionPreference;
		return (
			hasPlaybackProgress &&
			preferencesStore.prefs.smoothLiveProgress &&
			!isPaused &&
			!isBuffering &&
			!stale &&
			durationMs > 0 &&
			!prefersReducedMotion()
		);
	});

	// Mutable non-reactive anchor updated when serverOffsetMs advances, so the rAF + visibilitychange
	// lifecycle effect below does not tear down and re-register listeners on every SSE progress tick.
	let anchorBaseOffsetMs = 0;
	let anchorNowMs = 0;
	let anchorLastWholeSec = -1;
	let anchorDurationMs = 0;
	let restartRaf: (() => void) | null = null;

	$effect(() => {
		const nextOffset = serverOffsetMs;
		const totalDuration = durationMs;
		anchorBaseOffsetMs = nextOffset;
		anchorDurationMs = totalDuration;
		anchorNowMs = typeof performance !== 'undefined' ? performance.now() : 0;
		anchorLastWholeSec = Math.floor(nextOffset / 1000);
		if (smoothProgressActive && progressFillEl && totalDuration > 0) {
			const scale = Math.min(1, Math.max(0, nextOffset / totalDuration));
			progressFillEl.style.transform = `scaleX(${scale.toFixed(5)})`;
		}
		if (smoothProgressActive) {
			smoothOffsetMs = nextOffset;
			restartRaf?.();
		}
	});

	$effect(() => {
		if (!smoothProgressActive) {
			smoothOffsetMs = null;
			return;
		}
		if (typeof requestAnimationFrame !== 'function' || typeof performance === 'undefined') {
			smoothOffsetMs = null;
			return;
		}

		const totalDurationMs = durationMs;
		anchorDurationMs = totalDurationMs;
		let rafId: number | null = null;
		const MAX_EXTRAPOLATE_MS = 15_000;

		const applyFrame = (now: number) => {
			const elapsed = Math.min(Math.max(0, now - anchorNowMs), MAX_EXTRAPOLATE_MS);
			const nextOffset = Math.min(anchorDurationMs, anchorBaseOffsetMs + elapsed);
			const scale = anchorDurationMs > 0 ? Math.min(1, Math.max(0, nextOffset / anchorDurationMs)) : 0;
			if (progressFillEl) {
				progressFillEl.style.transform = `scaleX(${scale.toFixed(5)})`;
			}
			const wholeSec = Math.floor(nextOffset / 1000);
			if (wholeSec !== anchorLastWholeSec) {
				anchorLastWholeSec = wholeSec;
				smoothOffsetMs = nextOffset;
			}
		};

		const tick = (now: number) => {
			rafId = null;
			if (typeof document !== 'undefined' && document.visibilityState === 'hidden') return;
			applyFrame(now);
			if (now - anchorNowMs < MAX_EXTRAPOLATE_MS) {
				rafId = requestAnimationFrame(tick);
			}
		};

		const schedule = () => {
			if (rafId !== null) return;
			if (typeof document !== 'undefined' && document.visibilityState === 'hidden') return;
			rafId = requestAnimationFrame(tick);
		};

		const onVisibility = () => {
			if (typeof document !== 'undefined' && document.visibilityState === 'hidden') {
				if (rafId !== null && typeof cancelAnimationFrame === 'function') {
					cancelAnimationFrame(rafId);
					rafId = null;
				}
			} else {
				applyFrame(performance.now());
				schedule();
			}
		};

		applyFrame(anchorNowMs);
		restartRaf = schedule;
		schedule();
		if (typeof document !== 'undefined') {
			document.addEventListener('visibilitychange', onVisibility);
		}

		return () => {
			restartRaf = null;
			if (rafId !== null && typeof cancelAnimationFrame === 'function') {
				cancelAnimationFrame(rafId);
			}
			if (typeof document !== 'undefined') {
				document.removeEventListener('visibilitychange', onVisibility);
			}
		};
	});

	const displayedOffsetMs = $derived(smoothOffsetMs ?? serverOffsetMs);
	const displayedProgressPct = $derived(
		smoothOffsetMs !== null && durationMs > 0
			? Math.min(100, Math.max(0, (smoothOffsetMs / durationMs) * 100))
			: progressPct
	);
	const bufferPct = $derived.by(() => {
		const tp = stream.technical.transcodeProgress;
		if (tp == null || tp <= displayedProgressPct) return null;
		return Math.min(100, Math.max(displayedProgressPct, tp));
	});

	const videoChain = $derived.by(() => {
		const srcRes = formatResolutionLabel(stream.technical.videoResolution) ?? '';
		const srcCodec = stream.technical.videoCodec?.toUpperCase() ?? '';
		const dstCodec = stream.technical.transcodeVideoCodec?.toUpperCase() ?? '';
		const left = [srcRes, srcCodec].filter(Boolean).join(' ');
		const isVideoTranscode = (stream.technical.videoDecision ?? '').trim().toLowerCase() === 'transcode';
		if (dstCodec && (dstCodec !== srcCodec || isVideoTranscode)) {
			return `${left || 'Video'} → ${dstCodec}`;
		}
		return left || null;
	});

	const audioChain = $derived.by(() => {
		const src = stream.technical.audioCodec?.toUpperCase() ?? '';
		const dst = stream.technical.transcodeAudioCodec?.toUpperCase() ?? '';
		if (dst && dst !== src) return `${src || 'Audio'} → ${dst}`;
		return src || null;
	});

	const containerChain = $derived.by(() => {
		const src = stream.technical.container?.trim().toUpperCase() ?? '';
		const dst = stream.technical.transcodeContainer?.trim().toUpperCase() ?? '';
		if (src && dst && src !== dst) return `${src} → ${dst}`;
		return null;
	});

	const pausedDurationLabel = $derived.by(() => {
		const sec = stream.currentPausedDurationSec ?? stream.pausedDurationSec ?? 0;
		if (!isPaused || stale || sec < 60) return null;
		const totalMin = Math.floor(sec / 60);
		if (totalMin < 60) return `${totalMin}m`;
		const hours = Math.floor(totalMin / 60);
		const mins = totalMin % 60;
		return mins > 0 ? `${hours}h ${mins}m` : `${hours}h`;
	});

	const remainingMs = $derived(Math.max(0, durationMs - displayedOffsetMs));
	const remainingMin = $derived(Math.ceil(remainingMs / 60_000));
	const remainingLabel = $derived.by(() => {
		if (remainingMin <= 0) return null;
		if (remainingMin < 60) return `${remainingMin}m left`;
		const hours = Math.floor(remainingMin / 60);
		const mins = remainingMin % 60;
		return mins > 0 ? `${hours}h ${mins}m left` : `${hours}h left`;
	});
	const transcodeSpeed = $derived(stream.technical.transcodeSpeed ?? null);
	const isStalledTranscode = $derived(!stream.technical.throttled && transcodeSpeed !== null && transcodeSpeed <= 0);
	const isSlowTranscode = $derived(!stream.technical.throttled && transcodeSpeed !== null && transcodeSpeed < 1);
	const isCriticalSlowTranscode = $derived(isSlowTranscode && transcodeSpeed !== null && transcodeSpeed < 0.8);
	const hasTranscodeSpeedInfo = $derived(stream.technical.throttled || transcodeSpeed !== null);
	const showInlineBuffer = $derived(bufferPct !== null && (isBuffering || isSlowTranscode));
	const videoDecisionLabel = $derived(
		isTrack
			? null
			: formatStreamDecision(
					stream.technical.videoDecision,
					stream.technical.videoDecision?.trim().toLowerCase() === 'transcode'
						? stream.technical.hwTranscode
						: undefined
				)
	);
	const audioDecisionLabel = $derived(formatStreamDecision(stream.technical.audioDecision));
	const displayUser = $derived(stream.user.displayName || stream.user.username || 'Unknown');
	const playerLabel = $derived(formatLivePlayerLabel(stream.player));
	const clientSummary = $derived(
		[stream.player.product, stream.player.platform].filter(Boolean).join(' · ')
	);
	const showDiagnosticsClient = $derived.by(() => {
		if (!clientSummary) return false;
		if (!playerLabel) return true;
		const normClient = clientSummary.trim().toLowerCase();
		const normPlayer = playerLabel.trim().toLowerCase();
		return normClient !== normPlayer && !normPlayer.includes(normClient);
	});
	const showDiagnosticsVideo = $derived(
		Boolean(videoDecisionLabel) &&
			(decision.kind !== 'direct_play' ||
				(stream.technical.videoDecision ?? '').trim().toLowerCase() !== 'direct_play')
	);
	const showDiagnosticsAudio = $derived(
		Boolean(audioDecisionLabel) &&
			(decision.kind !== 'direct_play' ||
				(stream.technical.audioDecision ?? '').trim().toLowerCase() !== 'direct_play')
	);
	const hasDiagnostics = $derived(
		Boolean(
			showDiagnosticsClient ||
				stream.player.ipAddress ||
				stream.technical.container ||
				containerChain ||
				showDiagnosticsVideo ||
				showDiagnosticsAudio ||
				stream.startedAtMs ||
				bufferPct !== null ||
				hasTranscodeSpeedInfo
		)
	);
	const progressValueText = $derived.by(() => {
		const parts = [
			`${formatClockMs(displayedOffsetMs)} of ${formatClockMs(stream.media.durationMs)}`,
			`${Math.round(displayedProgressPct)}%`
		];
		if (remainingLabel) parts.push(remainingLabel);
		if (bufferPct !== null) parts.push(`transcoder buffered to ${Math.round(bufferPct)}%`);
		return parts.join(', ');
	});
	const locationUpper = $derived((stream.player.location ?? 'lan').toUpperCase());
	const hasUserIdentity = $derived(
		serversStore.supportsUserIdentity(stream.serverId, stream.serverType)
	);
	const viewerPlayerSuffix = $derived.by(() => {
		const raw = playerLabel?.trim();
		if (!raw) return null;
		const normUser = displayUser.trim().toLowerCase();
		const normPlayer = raw.toLowerCase();
		if (normPlayer === normUser) return null;
		const prefix = `${normUser} · `;
		if (normPlayer.startsWith(prefix)) {
			const stripped = raw.slice(prefix.length).trim();
			return stripped.length > 0 ? stripped : null;
		}
		return raw;
	});

	function openMedia() {
		if (!canOpenMediaDetails) return;
		const sid = stream.serverId?.trim();
		void mediaDetailsModal.open(stream.media.ratingKey, sid ? { serverId: sid } : undefined);
	}
</script>

<article
	aria-labelledby={titleId}
	data-stale={stale ? 'true' : undefined}
	data-buffering={isBuffering && !stale ? 'true' : undefined}
	class={cn(
		'stream-card-shell flex h-full flex-col rounded-2xl border border-border bg-surface p-3 shadow-xs transition-[border-color,background-color] duration-[320ms] ease-[cubic-bezier(0.22,1,0.36,1)] motion-reduce:transition-none dark:shadow-none',
		!isPaused && !isBuffering && !stale && !isSlowTranscode && 'stream-card-live',
		isBuffering && !stale && 'border-warning bg-warning-soft/20',
		!isBuffering && !isPaused && !stale && isCriticalSlowTranscode && 'border-danger/70 bg-danger-soft/20',
		!isBuffering && !isPaused && !stale && isSlowTranscode && !isCriticalSlowTranscode && 'border-warning/70 bg-warning-soft/20',
		stale && 'border-dashed border-border-strong bg-canvas',
		className
	)}
>
	<div class="flex items-start gap-3.5">
		{#if canOpenMediaDetails}
			<button
				type="button"
				tabindex={-1}
				aria-hidden="true"
				onclick={openMedia}
				class="group shrink-0 cursor-pointer overflow-hidden rounded-md"
			>
				<ProxiedImage
					src={stream.media.thumbUrl}
					serverId={stream.serverId}
					alt=""
					fallbackLabel={titles.primary}
					variant="poster"
					width={useSquareArtwork ? 88 : 70}
					height={useSquareArtwork ? 88 : 104}
					aspect={useSquareArtwork ? 'square' : 'poster'}
					sizes={useSquareArtwork ? '(min-width: 640px) 88px, 80px' : '(min-width: 640px) 70px, 64px'}
					eager
					fetchpriority="high"
					class={cn(
						'rounded-md',
						useSquareArtwork
							? 'h-20 w-20 transition-transform duration-200 ease-[var(--ease-out-quart)] group-hover:scale-[1.03] motion-reduce:transition-none motion-reduce:group-hover:scale-100 sm:h-[88px] sm:w-[88px]'
							: 'h-24 w-16 transition-transform duration-200 ease-[var(--ease-out-quart)] group-hover:scale-[1.03] motion-reduce:transition-none motion-reduce:group-hover:scale-100 sm:h-[104px] sm:w-[70px]',
						stale && 'opacity-70 saturate-50'
					)}
				/>
			</button>
		{:else}
			<div class="shrink-0 overflow-hidden rounded-md">
				<ProxiedImage
					src={stream.media.thumbUrl}
					serverId={stream.serverId}
					alt=""
					fallbackLabel={titles.primary}
					variant="poster"
					width={useSquareArtwork ? 88 : 70}
					height={useSquareArtwork ? 88 : 104}
					aspect={useSquareArtwork ? 'square' : 'poster'}
					sizes={useSquareArtwork ? '(min-width: 640px) 88px, 80px' : '(min-width: 640px) 70px, 64px'}
					eager
					fetchpriority="high"
					class={cn(
						'rounded-md',
						useSquareArtwork ? 'h-20 w-20 sm:h-[88px] sm:w-[88px]' : 'h-24 w-16 sm:h-[104px] sm:w-[70px]',
						stale && 'opacity-70 saturate-50'
					)}
				/>
			</div>
		{/if}

		<!-- Container query: the badges sit beside the title once the text column reaches @sm (384px),
		     so 2-column desktop cards stay compact while phones keep badges on one clean horizontal strip -->
		<div class="@container flex min-w-0 flex-1 flex-col gap-2">
			<div class="flex flex-col gap-1.5 @sm:flex-row @sm:items-start @sm:justify-between @sm:gap-2">
				<div class="min-w-0 @sm:flex-1">
					{#if canOpenMediaDetails}
						<button
							type="button"
							onclick={openMedia}
							class="group -my-1.5 flex min-h-11 max-w-full cursor-pointer flex-col justify-center rounded-sm py-1.5 text-left focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:my-0 sm:min-h-0 sm:py-0"
						>
							<h3
								id={titleId}
								class="line-clamp-2 font-heading text-sm font-semibold break-words text-fg-primary transition-colors group-hover:text-accent-hi group-hover:underline sm:text-base"
							>
								{titles.primary}
							</h3>
							{#if titles.secondary}
								<p
									title={titles.secondary}
									class="line-clamp-2 text-xs text-fg-secondary transition-colors group-hover:text-fg-primary"
								>
									{titles.secondary}
								</p>
							{/if}
						</button>
					{:else}
						<div class="flex max-w-full flex-col justify-center">
							<h3
								id={titleId}
								class="line-clamp-2 font-heading text-sm font-semibold break-words text-fg-primary sm:text-base"
							>
								{titles.primary}
							</h3>
							{#if titles.secondary}
								<p title={titles.secondary} class="line-clamp-2 text-xs text-fg-secondary">
									{titles.secondary}
								</p>
							{/if}
						</div>
					{/if}
				</div>
				<div
					class="flex min-w-0 flex-wrap items-center gap-1.5 @sm:max-w-[64%] @sm:shrink-0 @sm:justify-end"
					data-testid="stream-card-status"
				>
					{#if serversStore.hasMultipleServers}
						<ServerBadge
							serverId={stream.serverId}
							serverType={stream.serverType}
							serverName={stream.serverName}
							omitRedundantType
						/>
					{/if}
					<span
						data-testid="stream-state-slot"
						class="relative inline-flex shrink-0 items-center justify-start transition-[width] duration-[320ms] ease-[cubic-bezier(0.22,1,0.36,1)] motion-reduce:transition-none @sm:justify-end"
						style:width={stateBadgeWidth !== null ? `${stateBadgeWidth}px` : undefined}
					>
						{#key playbackBadgeKey}
							<span
								{@attach trackStateBadgeWidth}
								data-testid="stream-state-badge"
								data-stream-state={playbackBadgeKey}
								class="left-0 inline-flex origin-left @sm:left-auto @sm:right-0 @sm:origin-right"
								in:blurCrossfade={{ duration: 320, delay: 45, easing: easeOutCubic, blurPx: 5, scale: 0.95 }}
								out:blurCrossfade={{ duration: 240, easing: easeInOutCubic, blurPx: 5, scale: 0.94, pin: true }}
							>
								{#if stale}
									<StatusBadge tone="neutral">
										{isPaused ? 'Last seen paused' : isBuffering ? 'Last seen buffering' : 'Last seen playing'}
									</StatusBadge>
								{:else if isPaused}
									<StatusBadge tone="neutral">
										{pausedDurationLabel ? `Paused · ${pausedDurationLabel}` : 'Paused'}
									</StatusBadge>
								{:else if isBuffering}
									<StatusBadge tone="warning" pulse>Buffering</StatusBadge>
								{:else if isLiveTv}
									<StatusBadge tone="accent" pulse>LIVE</StatusBadge>
								{:else}
									<StatusBadge tone="success">Playing</StatusBadge>
								{/if}
							</span>
						{/key}
					</span>
				</div>
			</div>

			<div class="flex flex-wrap items-center justify-between gap-2">
				{#snippet viewerIdentity()}
					<ProxiedImage
						src={stream.user.avatarUrl}
						alt=""
						fallbackLabel={displayUser}
						variant="avatar"
						width={24}
						height={24}
						eager
						class="h-6 w-6 text-xs"
					/>
					<span class="min-w-0">
						<span class="flex min-w-0 items-center gap-1.5">
							<span class="truncate font-heading text-xs font-semibold text-fg-primary">
								{displayUser}
							</span>
							{#if viewerPlayerSuffix}
								<span class="hidden truncate text-xs text-fg-secondary sm:inline">· {viewerPlayerSuffix}</span>
							{/if}
						</span>
						{#if viewerPlayerSuffix}
							<span class="block truncate text-xs text-fg-muted sm:hidden">{viewerPlayerSuffix}</span>
						{/if}
					</span>
				{/snippet}
				{#if hasUserIdentity && authStore.isAdmin}
					<a
						href={`/users/${encodeURIComponent(stream.user.id)}`}
						class="-my-1.5 flex min-h-11 min-w-0 items-center gap-2 rounded-sm py-1.5 hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:my-0 sm:min-h-0 sm:py-0"
					>
						{@render viewerIdentity()}
					</a>
				{:else if hasUserIdentity && authStore.principal}
					<a
						href="/profile"
						class="-my-1.5 flex min-h-11 min-w-0 items-center gap-2 rounded-sm py-1.5 hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:my-0 sm:min-h-0 sm:py-0"
					>
						{@render viewerIdentity()}
					</a>
				{:else}
					<div class="flex min-w-0 items-center gap-2">
						{@render viewerIdentity()}
					</div>
				{/if}

				<div
					data-testid="stream-network"
					class={cn(
						'inline-flex items-center gap-1.5 font-mono text-xs tabular-nums',
						locationUpper === 'WAN'
							? 'rounded-md bg-primary-soft px-1.5 py-0.5 font-semibold text-primary-text'
							: 'text-fg-muted'
					)}
				>
					<span>{locationUpper}</span>
					{#if stream.technical.bandwidthKbps}
						<span aria-hidden="true" class="opacity-60">·</span>
						<span class={locationUpper === 'WAN' ? 'font-semibold text-primary-text' : 'font-medium text-fg-secondary'}>
							{formatBandwidthKbps(stream.technical.bandwidthKbps)}
						</span>
					{/if}
				</div>
			</div>
		</div>
	</div>

	<div
		data-testid="stream-card-tech"
		class="mt-3 flex flex-wrap items-center gap-x-2 gap-y-1 font-sans text-xs text-fg-secondary"
	>
		<StatusBadge tone={decision.tone} class="shrink-0 font-sans">{decision.label}</StatusBadge>
		{#if videoChain || audioChain}
			<span class="inline-flex max-w-full items-center gap-1.5 font-mono whitespace-nowrap">
				{#if videoChain}
					<span class="truncate">{videoChain}</span>
				{/if}
				{#if videoChain && audioChain}
					<span aria-hidden="true" class="text-fg-muted">·</span>
				{/if}
				{#if audioChain}
					<span class="truncate">{audioChain}</span>
				{/if}
			</span>
		{/if}
		{#if hasTranscodeSpeedInfo}
			<span
				data-testid="stream-transcode-speed"
				title={stream.technical.throttled
					? 'Transcoder is ahead of playback and resting'
					: isStalledTranscode
						? 'Transcoder has stalled at 0.0x; playback will buffer'
						: isSlowTranscode
							? 'Transcoding slower than real time (>1.0x keeps ahead of playback)'
							: 'Transcoding faster than real time (>1.0x keeps ahead of playback)'}
				class={cn(
					'font-sans whitespace-nowrap',
					stream.technical.throttled
						? 'font-medium text-fg-secondary'
						: isCriticalSlowTranscode
							? 'font-semibold text-danger'
							: isSlowTranscode
								? 'font-semibold text-warning'
								: 'font-medium text-accent-hi'
				)}
			>
				{#if stream.technical.throttled}
					Throttled{#if transcodeSpeed} (ahead · <span class="font-mono tabular-nums">{transcodeSpeed.toFixed(1)}x</span>){:else} (ahead){/if}
				{:else if isStalledTranscode}
					<span class="font-mono tabular-nums">0.0x</span> speed (stalled)
				{:else if transcodeSpeed !== null}
					<span class="font-mono tabular-nums">{transcodeSpeed.toFixed(1)}x</span> speed{isSlowTranscode ? ' (slow)' : ''}
				{/if}
			</span>
		{/if}
		{#if showInlineBuffer && bufferPct !== null}
			<span
				data-testid="stream-inline-buffer"
				title="Percent of media pre-transcoded ahead of current playback"
				class={cn(
					'font-sans whitespace-nowrap',
					isCriticalSlowTranscode ? 'font-semibold text-danger' : 'font-medium text-warning'
				)}
			>
				Buffer <span class="font-mono tabular-nums">{Math.round(bufferPct)}%</span>
			</span>
		{/if}
		{#if hasDiagnostics}
			<button
				type="button"
				aria-expanded={detailsOpen}
				onclick={toggleDetails}
				class="ml-auto -my-2 inline-flex min-h-11 shrink-0 cursor-pointer items-center gap-0.5 rounded px-2 font-sans text-xs font-medium text-fg-muted transition-colors hover:bg-elevated hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring sm:my-0 sm:min-h-8 sm:px-1.5"
			>
				<span>Details</span><span class="sr-only"> for {titles.primary}</span>
				<ChevronDown
					aria-hidden="true"
					class={cn(
						'h-3 w-3 transition-transform duration-200 ease-[var(--ease-out-quart)] motion-reduce:transition-none',
						detailsOpen && 'rotate-180'
					)}
				/>
			</button>
		{/if}
	</div>

	{#if detailsOpen && hasDiagnostics}
		<dl
			data-testid="stream-diagnostics"
			in:staggeredDisclosure={{ direction: 'in', duration: 280, heightDelayMs: 60 }}
			out:staggeredDisclosure={{ direction: 'out', duration: 200 }}
			onintrostart={() => setDetailsTransition(true)}
			onintroend={() => setDetailsTransition(false)}
			onoutrostart={() => setDetailsTransition(true)}
			onoutroend={() => setDetailsTransition(false)}
			class="mt-2 flex flex-wrap gap-x-5 gap-y-2 border-t border-border/70 pt-2 text-xs"
		>
			{#if showDiagnosticsClient}
				<div class="min-w-0 max-w-full">
					<dt class="text-fg-muted">Client</dt>
					<dd class="truncate font-sans text-fg-primary" title={clientSummary}>
						{clientSummary}
					</dd>
				</div>
			{/if}
			{#if stream.player.ipAddress}
				<div class="min-w-0 max-w-full">
					<dt class="text-fg-muted">Address</dt>
					<dd
						data-testid="stream-diagnostics-address"
						class="min-w-0 font-mono wrap-anywhere text-fg-primary"
					>
						{stream.player.ipAddress}
					</dd>
				</div>
			{/if}
			{#if showDiagnosticsVideo}
				<div class="min-w-0 max-w-full">
					<dt class="text-fg-muted">Video</dt>
					<dd data-testid="stream-diagnostics-video" class="truncate font-sans text-fg-primary">
						{videoDecisionLabel}
					</dd>
				</div>
			{/if}
			{#if showDiagnosticsAudio}
				<div class="min-w-0 max-w-full">
					<dt class="text-fg-muted">Audio</dt>
					<dd data-testid="stream-diagnostics-audio" class="truncate font-sans text-fg-primary">
						{audioDecisionLabel}
					</dd>
				</div>
			{/if}
			{#if stream.technical.container || containerChain}
				{@const containerLabel = containerChain ?? stream.technical.container?.toUpperCase()}
				<div class="min-w-0 max-w-full">
					<dt class="text-fg-muted">Container</dt>
					<dd class="truncate font-mono text-fg-primary" title={containerLabel}>
						{containerLabel}
					</dd>
				</div>
			{/if}
			{#if stream.startedAtMs}
				<div class="min-w-0 max-w-full">
					<dt class="text-fg-muted">Started</dt>
					<dd data-testid="stream-diagnostics-started" class="truncate font-mono text-fg-primary tabular-nums">
						<Timestamp at={stream.startedAtMs} />
					</dd>
				</div>
			{/if}
			{#if bufferPct !== null}
				<div class="min-w-0 max-w-full">
					<dt class="text-fg-muted">Transcode buffer</dt>
					<dd class="text-fg-primary">
						<span class="font-mono tabular-nums">{Math.round(bufferPct)}%</span>
						<span class="font-sans text-fg-muted">(pre-transcoded ahead)</span>
					</dd>
				</div>
			{/if}
			{#if stream.technical.throttled}
				<div class="basis-full text-fg-secondary">
					Throttled means the transcoder has buffered ahead of playback and is resting.
				</div>
			{:else if transcodeSpeed !== null}
				<div class="basis-full text-fg-secondary" data-testid="stream-diagnostics-speed-hint">
					{#if isStalledTranscode}
						Transcode speed is <span class="font-mono tabular-nums">0.0x</span> — transcoder has stalled and
						playback will buffer.
					{:else if isSlowTranscode}
						Transcode speed is <span class="font-mono tabular-nums">{transcodeSpeed.toFixed(1)}x</span> —
						below real time (<span class="font-mono tabular-nums">&gt;1.0x</span> keeps ahead of playback).
					{:else}
						Transcode speed is <span class="font-mono tabular-nums">{transcodeSpeed.toFixed(1)}x</span> —
						<span class="font-mono tabular-nums">&gt;1.0x</span> keeps ahead of playback.
					{/if}
				</div>
			{/if}
		</dl>
	{/if}

	<!-- Progress + Transcode Buffer Bar -->
	<div class="mt-auto flex flex-col gap-1.5 pt-3">
		{#if showProgressBar}
			<div
				role="progressbar"
				aria-label={`Playback progress for ${titles.primary}`}
				aria-valuemin={0}
				aria-valuemax={100}
				aria-valuenow={Math.round(displayedProgressPct)}
				aria-valuetext={progressValueText}
				title={bufferPct !== null
					? `Playback ${Math.round(displayedProgressPct)}% · Transcode buffer ${Math.round(bufferPct)}%`
					: undefined}
				class="relative h-1.5 w-full overflow-hidden rounded-full bg-elevated dark:bg-subtle"
			>
				{#if bufferPct !== null}
					<div
						data-buffer-bar
						title={`Transcode buffer: ${Math.round(bufferPct)}%`}
						class="absolute inset-0 origin-left rounded-full bg-buffer-bar transition-transform duration-500 ease-[var(--ease-out-quart)] motion-reduce:transition-none"
						style:transform={`scaleX(${(bufferPct / 100).toFixed(5)})`}
					></div>
				{/if}
				<div
					bind:this={progressFillEl}
					data-progress-bar
					class={cn(
						'absolute inset-0 origin-left rounded-full motion-reduce:transition-none',
						smoothProgressActive
							? 'transition-[background-color] duration-[320ms] ease-[cubic-bezier(0.22,1,0.36,1)]'
							: 'transition-[transform,translate,scale,background-color] duration-500 ease-[var(--ease-out-quart)]',
						isPaused || stale
							? 'bg-fg-muted'
							: isBuffering || isSlowTranscode
								? isCriticalSlowTranscode
									? 'bg-danger'
									: 'bg-warning'
								: 'bg-chart-1 dark:bg-primary'
					)}
					style:transform={smoothProgressActive
						? undefined
						: `scaleX(${(displayedProgressPct / 100).toFixed(5)})`}
				></div>
			</div>
		{/if}
		<div class="flex items-center justify-between gap-2">
			<div class="flex min-w-0 flex-wrap items-baseline gap-x-1.5 font-mono text-xs tabular-nums">
				{#if showProgressBar}
					<span class="text-fg-secondary">
						{formatClockMs(displayedOffsetMs)} / {formatClockMs(stream.media.durationMs)}
					</span>
					{#if remainingLabel}
						<span aria-hidden="true" class="text-fg-muted/70">·</span>
						<span class="text-fg-muted">{remainingLabel}</span>
					{/if}
				{:else if isLiveTv}
					<span class="text-fg-secondary">Live</span>
					{#if elapsedWatchingLabel}
						<span aria-hidden="true" class="text-fg-muted/70">·</span>
						<span data-testid="stream-elapsed-watching" class="text-fg-muted">{elapsedWatchingLabel}</span>
					{/if}
				{:else if stream.media.durationMs && stream.media.durationMs > 0}
					<span class="text-fg-muted">{formatClockMs(stream.media.durationMs)}</span>
				{:else}
					<span class="text-fg-muted">Live</span>
				{/if}
			</div>
			{#if authStore.isAdmin && onTerminate && canTerminate}
				<Button
					variant={terminationNotice?.overdue ? 'outline' : 'ghost'}
					size="sm"
					disabled={terminating || offline}
					onclick={() => {
						if (terminationNotice?.overdue && onResendTerminate) {
							onResendTerminate(stream, terminationNotice.reason);
						} else {
							onTerminate(stream);
						}
					}}
					title={offline
						? 'Unavailable while offline'
						: terminationNotice?.overdue
							? `Send termination again for ${displayUser}`
							: `Terminate stream for ${displayUser}`}
					class={cn(
						'min-h-11 shrink-0 sm:min-h-8',
						terminationNotice?.overdue
							? 'border-warning/60 text-warning hover:bg-warning-soft'
							: 'text-fg-muted hover:bg-danger-soft hover:text-danger'
					)}
				>
					<OctagonX class="h-3.5 w-3.5 shrink-0" aria-hidden="true" />
					{terminating ? 'Terminating…' : terminationNotice?.overdue ? 'Send again' : 'Terminate'}
				</Button>
			{/if}
		</div>
		{#if terminationNotice}
			<div
				role={terminationNotice.overdue ? 'alert' : 'status'}
				data-testid="stream-card-termination-status"
				class={cn(
					'flex flex-wrap items-center justify-between gap-2 rounded-md border px-2.5 py-1.5 text-xs',
					terminationNotice.overdue
						? 'border-warning/50 bg-warning-soft text-fg-primary'
						: 'border-success/40 bg-success-soft text-fg-primary'
				)}
			>
				<span>
					{terminationNotice.overdue
						? 'Still active — server accepted stop request, client may be buffered. You can send it again.'
						: 'Termination sent — waiting for client check-in.'}
				</span>
			</div>
		{/if}
	</div>
</article>
