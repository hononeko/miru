<script lang="ts">
	import { untrack } from 'svelte';
	import ChevronDown from '@lucide/svelte/icons/chevron-down';
	import type { ActiveStreamDto } from '$api/types';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import ProxiedImage from './ProxiedImage.svelte';
	import ServerBadge from './ServerBadge.svelte';
	import StreamDiagnosticsList from './StreamDiagnosticsList.svelte';
	import StreamTerminateAction from './StreamTerminateAction.svelte';
	import StreamTerminationBanner from './StreamTerminationBanner.svelte';
	import { authStore } from '$stores/auth.svelte';
	import { clock } from '$stores/clock.svelte';
	import { serversStore } from '$stores/servers.svelte';
	import { blurCrossfade } from '$lib/motion';
	import { useStreamCardState } from '$lib/useStreamCardState.svelte';
	import { formatClockMs, formatElapsedWatching } from '$lib/format/datetime';
	import { formatBandwidthKbps } from '$lib/format/numbers';
	import {
		formatResolutionLabel,
		formatStreamDecision,
		formatViewerPlayerSuffix,
		isLiveTvMedia,
		isTrackMedia
	} from '$lib/format/streams';
	import { cn } from '$lib/utils';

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

	const card = useStreamCardState({
		getStream: () => stream,
		getStale: () => stale,
		onDetailsTransition: () => onDetailsTransition
	});

	const titleId = $props.id();
	const isTrack = $derived(isTrackMedia(stream.media.mediaType));
	const isLiveTv = $derived(isLiveTvMedia(stream.media.mediaType));
	const useSquareArtwork = $derived(isTrack || isLiveTv);
	type PlaybackBadgeKey = 'stale' | 'paused' | 'buffering' | 'live' | 'playing';
	const playbackBadgeKey = $derived<PlaybackBadgeKey>(
		stale
			? 'stale'
			: card.isPaused
				? 'paused'
				: card.isBuffering
					? 'buffering'
					: isLiveTv
						? 'live'
						: 'playing'
	);

	let stateBadgeWidth = $state<number | null>(null);
	const stateBadgeEls = new Map<PlaybackBadgeKey, HTMLElement>();

	function measureStateBadge(key: PlaybackBadgeKey) {
		const node = stateBadgeEls.get(key);
		if (!node) return;
		// Prefer unscaled layout width (offsetWidth) so enter scale() transforms never skew the slot width.
		const nextWidth = Math.ceil(node.offsetWidth || node.getBoundingClientRect().width);
		if (nextWidth > 0) {
			stateBadgeWidth = nextWidth;
		}
	}

	function createStateBadgeAttachment(key: PlaybackBadgeKey) {
		return (node: HTMLElement) => {
			stateBadgeEls.set(key, node);
			if (untrack(() => playbackBadgeKey) === key) {
				measureStateBadge(key);
			}
			const ro =
				typeof ResizeObserver !== 'undefined'
					? new ResizeObserver(() => {
							if (playbackBadgeKey === key) {
								measureStateBadge(key);
							}
						})
					: null;
			ro?.observe(node);
			return () => {
				ro?.disconnect();
				if (stateBadgeEls.get(key) === node) {
					stateBadgeEls.delete(key);
				}
			};
		};
	}

	const badgeWidthAttachments: Record<PlaybackBadgeKey, (node: HTMLElement) => () => void> = {
		stale: createStateBadgeAttachment('stale'),
		paused: createStateBadgeAttachment('paused'),
		buffering: createStateBadgeAttachment('buffering'),
		live: createStateBadgeAttachment('live'),
		playing: createStateBadgeAttachment('playing')
	};

	// Re-measure when Svelte resumes an already-onscreen badge branch in place without re-running {@attach}.
	$effect(() => {
		measureStateBadge(playbackBadgeKey);
	});

	$effect(() => {
		if (!isLiveTv || card.showProgressBar || stale) return;
		return clock.use();
	});

	const elapsedWatchingParts = $derived.by(() => {
		if (!isLiveTv || card.showProgressBar) return null;
		const label = formatElapsedWatching(stream.startedAtMs, stale ? stream.lastSeenAtMs : clock.now);
		if (!label) return null;
		const prefix = 'Watching ';
		if (label.startsWith(prefix)) {
			return { prefix: 'Watching', duration: label.slice(prefix.length) };
		}
		return { prefix: null, duration: label };
	});

	const bufferPct = $derived.by(() => {
		const tp = stream.technical.transcodeProgress;
		if (tp == null || tp <= card.displayedProgressPct) return null;
		return Math.min(100, Math.max(card.displayedProgressPct, tp));
	});

	const videoChain = $derived.by(() => {
		const srcRes = formatResolutionLabel(stream.technical.videoResolution) ?? '';
		const srcCodec = stream.technical.videoCodec?.toUpperCase() ?? '';
		const dstCodec = stream.technical.transcodeVideoCodec?.toUpperCase() ?? '';
		const left = [srcRes, srcCodec].filter(Boolean).join(' ');
		const isVideoTranscode = (stream.technical.videoDecision ?? '').trim().toLowerCase() === 'transcode';
		if (dstCodec && dstCodec !== 'COPY' && (dstCodec !== srcCodec || isVideoTranscode)) {
			return `${left || 'Video'} → ${dstCodec}`;
		}
		return left || null;
	});

	const remainingMs = $derived(Math.max(0, card.durationMs - card.displayedOffsetMs));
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
	const isBorderlineTranscode = $derived(
		!stream.technical.throttled &&
			transcodeSpeed !== null &&
			transcodeSpeed >= 1 &&
			transcodeSpeed <= 1.05 &&
			card.decision.kind === 'sw_transcode'
	);
	const hasTranscodeSpeedInfo = $derived(stream.technical.throttled || transcodeSpeed !== null);
	const showInlineBuffer = $derived(bufferPct !== null && (card.isBuffering || isSlowTranscode));
	const showTerminateAction = $derived(Boolean(authStore.isAdmin && onTerminate && card.canTerminate));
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
	const showDiagnosticsVideo = $derived(
		Boolean(videoDecisionLabel) &&
			(card.decision.kind !== 'direct_play' ||
				(stream.technical.videoDecision ?? '').trim().toLowerCase() !== 'direct_play')
	);
	const hasDiagnostics = $derived(
		Boolean(
			card.showDiagnosticsClient ||
				stream.player.ipAddress ||
				stream.technical.container ||
				card.containerChain ||
				showDiagnosticsVideo ||
				card.showDiagnosticsAudio ||
				stream.startedAtMs ||
				bufferPct !== null ||
				hasTranscodeSpeedInfo
		)
	);
	const detailsInFooter = $derived(hasDiagnostics && !showTerminateAction);
	const progressValueText = $derived.by(() => {
		const parts = [
			`${formatClockMs(card.displayedOffsetMs)} of ${formatClockMs(stream.media.durationMs)}`,
			`${Math.round(card.displayedProgressPct)}%`
		];
		if (remainingLabel) parts.push(remainingLabel);
		if (bufferPct !== null) parts.push(`transcoder buffered to ${Math.round(bufferPct)}%`);
		return parts.join(', ');
	});
	const isLiveCard = $derived(card.isLive && !isSlowTranscode);
	const viewerPlayerSuffix = $derived(formatViewerPlayerSuffix(card.displayUser, card.playerLabel));
</script>

<article
	aria-labelledby={titleId}
	data-stale={stale ? 'true' : undefined}
	data-buffering={card.isBuffering && !stale ? 'true' : undefined}
	class={cn(
		'stream-card-shell flex h-full flex-col rounded-2xl border bg-surface p-3 shadow-xs transition-[border-color,background-color] duration-[320ms] ease-[cubic-bezier(0.22,1,0.36,1)] motion-reduce:transition-none dark:shadow-none',
		isLiveCard ? 'stream-card-live' : 'border-border',
		!card.isBuffering &&
			!card.isPaused &&
			!stale &&
			!isSlowTranscode &&
			card.decision.kind === 'sw_transcode' &&
			'border-sw-transcode/50',
		card.isBuffering && !stale && 'border-warning bg-warning-soft/20',
		!card.isBuffering && !card.isPaused && !stale && isCriticalSlowTranscode && 'border-danger/70 bg-danger-soft/20',
		!card.isBuffering && !card.isPaused && !stale && isSlowTranscode && !isCriticalSlowTranscode && 'border-warning/70 bg-warning-soft/20',
		stale && 'border-dashed border-border-strong bg-canvas',
		className
	)}
>
	<div
		data-testid="stream-card-top"
		class="grid grid-cols-[auto_minmax(0,1fr)] items-start gap-x-3 gap-y-2 sm:grid-rows-[auto_auto_1fr] sm:gap-x-3.5 sm:gap-y-1.5"
	>
		{#if card.canOpenMediaDetails}
			<button
				type="button"
				tabindex={-1}
				aria-hidden="true"
				onclick={card.openMedia}
				class="group col-start-1 row-span-2 row-start-1 block shrink-0 cursor-pointer overflow-hidden rounded-md sm:row-span-3"
			>
				<ProxiedImage
					src={stream.media.thumbUrl}
					serverId={stream.serverId}
					alt=""
					fallbackLabel={card.titles.primary}
					variant="poster"
					width={useSquareArtwork ? 88 : 70}
					height={useSquareArtwork ? 88 : 104}
					aspect={useSquareArtwork ? 'square' : 'poster'}
					placeholderKind={isLiveTv ? 'live_tv' : isTrack ? 'music' : 'video'}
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
			<div class="col-start-1 row-span-2 row-start-1 shrink-0 overflow-hidden rounded-md sm:row-span-3">
				<ProxiedImage
					src={stream.media.thumbUrl}
					serverId={stream.serverId}
					alt=""
					fallbackLabel={card.titles.primary}
					variant="poster"
					width={useSquareArtwork ? 88 : 70}
					height={useSquareArtwork ? 88 : 104}
					aspect={useSquareArtwork ? 'square' : 'poster'}
					placeholderKind={isLiveTv ? 'live_tv' : isTrack ? 'music' : 'video'}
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

		<!-- Row 1 beside art: badges sit beside the title once the text column reaches @[18.5rem] (296px),
		     keeping 2-column laptop/desktop cards aligned top-right while phones stack cleanly -->
		<div class="@container col-start-2 row-start-1 min-w-0">
			<div class="flex flex-col gap-1.5 @[18.5rem]:flex-row @[18.5rem]:items-start @[18.5rem]:justify-between @[18.5rem]:gap-2">
				<div class="min-w-0 @[18.5rem]:flex-1">
					{#if card.canOpenMediaDetails}
						<button
							type="button"
							onclick={card.openMedia}
							class="group -my-1.5 flex min-h-11 max-w-full cursor-pointer flex-col justify-center rounded-sm py-1.5 text-left focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:my-0 sm:min-h-0 sm:py-0"
						>
							<h3
								id={titleId}
								class="line-clamp-2 font-heading text-sm font-semibold break-words text-fg-primary transition-colors group-hover:text-accent-hi group-hover:underline sm:text-base"
							>
								{card.titles.primary}
							</h3>
							{#if card.titles.secondary}
								<p
									title={card.titles.secondary}
									class="line-clamp-2 text-xs break-words text-fg-secondary transition-colors group-hover:text-fg-primary"
								>
									{card.titles.secondary}
								</p>
							{/if}
						</button>
					{:else}
						<div class="flex max-w-full flex-col justify-center">
							<h3
								id={titleId}
								title={card.titles.primary}
								class="line-clamp-2 font-heading text-sm font-semibold break-words text-fg-primary sm:text-base"
							>
								{card.titles.primary}
							</h3>
							{#if card.titles.secondary}
								<p
									title={card.titles.secondary}
									class="line-clamp-2 text-xs break-words text-fg-secondary"
								>
									{card.titles.secondary}
								</p>
							{/if}
						</div>
					{/if}
				</div>
				<div
					class="flex min-w-0 flex-wrap items-center gap-1 @[18.5rem]:max-w-[70%] @[18.5rem]:shrink-0 @[18.5rem]:justify-end"
					data-testid="stream-card-status"
				>
					{#if serversStore.hasMultipleServers}
						<ServerBadge
							serverId={stream.serverId}
							serverType={stream.serverType}
							serverName={stream.serverName}
							omitRedundantType
							class="px-1.5 sm:px-2"
						/>
					{/if}
					<span
						data-testid="stream-state-slot"
						class="relative inline-flex shrink-0 items-center justify-start transition-[width] duration-[260ms] ease-[cubic-bezier(0.22,1,0.36,1)] motion-reduce:transition-none @[18.5rem]:justify-end"
						style:width={stateBadgeWidth !== null ? `${stateBadgeWidth}px` : undefined}
					>
						{#key playbackBadgeKey}
							<span
								{@attach badgeWidthAttachments[untrack(() => playbackBadgeKey)]}
								data-testid="stream-state-badge"
								data-stream-state={playbackBadgeKey}
								class="left-0 inline-flex origin-left @[18.5rem]:left-auto @[18.5rem]:right-0 @[18.5rem]:origin-right"
								in:blurCrossfade
								out:blurCrossfade
							>
								{#if stale}
									<StatusBadge tone="neutral">
										{card.isPaused ? 'Last seen paused' : card.isBuffering ? 'Last seen buffering' : 'Last seen playing'}
									</StatusBadge>
								{:else if card.isPaused}
									<StatusBadge tone="neutral">
										{card.pausedDurationLabel ? `Paused · ${card.pausedDurationLabel}` : 'Paused'}
									</StatusBadge>
								{:else if card.isBuffering}
									<StatusBadge tone="warning" pulse>Buffering</StatusBadge>
								{:else if isLiveTv}
									<StatusBadge tone="success" pulse>LIVE</StatusBadge>
								{:else}
									<StatusBadge tone="success">Playing</StatusBadge>
								{/if}
							</span>
						{/key}
					</span>
				</div>
			</div>
		</div>

		<!-- Row 2 beside art: Viewer identity + Player (left) and LAN/WAN · Bandwidth (right) -->
		<div class="col-start-2 row-start-2 flex min-w-0 flex-wrap items-center justify-between gap-2">
			{#snippet viewerIdentity()}
				<ProxiedImage
					src={stream.user.avatarUrl}
					alt=""
					fallbackLabel={card.displayUser}
					variant="avatar"
					width={24}
					height={24}
					eager
					class="h-6 w-6 shrink-0 text-xs"
				/>
				<span class="min-w-0">
					<span class="flex min-w-0 items-center gap-1.5">
						<span class="truncate font-heading text-xs font-semibold text-fg-primary sm:max-w-[55%] sm:shrink-0">
							{card.displayUser}
						</span>
						{#if viewerPlayerSuffix}
							<span class="hidden min-w-0 truncate text-xs text-fg-secondary sm:inline" title={viewerPlayerSuffix}>
								· {viewerPlayerSuffix}
							</span>
						{/if}
					</span>
					{#if viewerPlayerSuffix}
						<span class="block truncate text-xs text-fg-muted sm:hidden" title={viewerPlayerSuffix}>
							{viewerPlayerSuffix}
						</span>
					{/if}
				</span>
			{/snippet}
			{#if card.hasUserIdentity && authStore.isAdmin}
				<a
					href={`/users/${encodeURIComponent(stream.user.id)}`}
					class="-my-1.5 flex min-h-11 min-w-0 flex-1 items-center gap-2 rounded-sm py-1.5 hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:my-0 sm:min-h-0 sm:py-0"
				>
					{@render viewerIdentity()}
				</a>
			{:else if card.hasUserIdentity && authStore.principal}
				<a
					href="/profile"
					class="-my-1.5 flex min-h-11 min-w-0 flex-1 items-center gap-2 rounded-sm py-1.5 hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:my-0 sm:min-h-0 sm:py-0"
				>
					{@render viewerIdentity()}
				</a>
			{:else}
				<div class="flex min-w-0 flex-1 items-center gap-2">
					{@render viewerIdentity()}
				</div>
			{/if}

			<div
				data-testid="stream-network"
				class={cn(
					'inline-flex shrink-0 items-center gap-1.5 font-mono text-xs tabular-nums',
					card.locationUpper === 'WAN'
						? 'rounded-md bg-primary-soft px-1.5 py-0.5 font-semibold text-primary-text'
						: 'text-fg-muted'
				)}
			>
				<span>{card.locationUpper}</span>
				{#if stream.technical.bandwidthKbps}
					<span aria-hidden="true" class="opacity-60">·</span>
					<span class={card.locationUpper === 'WAN' ? 'font-semibold text-primary-text' : 'font-medium text-fg-secondary'}>
						{formatBandwidthKbps(stream.technical.bandwidthKbps)}
					</span>
				{/if}
			</div>
		</div>

		<!-- Row 3: Technical strip spans full width on mobile (<sm) and anchors flush to the poster bottom on desktop (sm+) -->
		<div
			data-testid="stream-card-tech"
			class="col-span-2 row-start-3 mt-1 flex min-w-0 flex-wrap items-center gap-x-2 gap-y-1 font-sans text-xs text-fg-secondary sm:col-span-1 sm:col-start-2 sm:mt-0 sm:self-end"
		>
			{#if card.decision.kind === 'audio_transcode'}
				<StatusBadge tone={card.decision.tone} class="shrink-0 font-sans">
					{#snippet indicator()}
						<span
							aria-hidden="true"
							data-indicator="audio-transcode-ring"
							class="h-2 w-2 shrink-0 rounded-full bg-direct-stream-soft ring-[1.5px] ring-inset ring-direct-stream"
						></span>
					{/snippet}
					{card.decision.label}
				</StatusBadge>
			{:else}
				<StatusBadge tone={card.decision.tone} class="shrink-0 font-sans">{card.decision.label}</StatusBadge>
			{/if}
			{#if videoChain || card.audioChain}
				<span class="inline-flex min-w-0 max-w-full flex-wrap items-center gap-x-1.5 gap-y-0.5 font-mono sm:flex-nowrap">
					{#if videoChain}
						<span class="truncate">{videoChain}</span>
					{/if}
					{#if videoChain && card.audioChain}
						<span aria-hidden="true" class="text-fg-muted">·</span>
					{/if}
					{#if card.audioChain}
						<span class="truncate">{card.audioChain}</span>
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
								: isBorderlineTranscode
									? 'Software transcoding right at real-time speed (~1.0x); little headroom before buffering'
									: 'Transcoding faster than real time (>1.0x keeps ahead of playback)'}
					class={cn(
						'font-sans whitespace-nowrap',
						stream.technical.throttled
							? 'font-medium text-fg-secondary'
							: isCriticalSlowTranscode
								? 'font-semibold text-danger'
								: isSlowTranscode || isBorderlineTranscode
									? 'font-semibold text-warning'
									: card.decision.kind === 'direct_play' || card.decision.kind === 'direct_stream'
										? 'font-medium text-fg-secondary'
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
			{#if hasDiagnostics && !detailsInFooter}
				<button
					type="button"
					aria-expanded={card.detailsOpen}
					onclick={card.toggleDetails}
					class="ml-auto -my-2 inline-flex min-h-11 shrink-0 cursor-pointer items-center gap-0.5 rounded px-2 font-sans text-xs font-medium text-fg-muted transition-[background-color,color,scale] duration-150 ease-[var(--ease-out-quart)] hover:bg-elevated hover:text-fg-primary active:scale-[0.97] focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:active:scale-100 sm:my-0 sm:-mr-1.5 sm:min-h-7 sm:px-1.5"
				>
					<span>Details</span><span class="sr-only"> for {card.titles.primary}</span>
					<ChevronDown
						aria-hidden="true"
						class={cn(
							'h-3 w-3 transition-transform duration-200 ease-[var(--ease-out-quart)] motion-reduce:transition-none',
							card.detailsOpen && 'rotate-180'
						)}
					/>
				</button>
			{/if}
		</div>
	</div>

	{#if card.detailsOpen && hasDiagnostics && !detailsInFooter}
		<StreamDiagnosticsList
			clientSummary={card.clientSummary}
			showClient={card.showDiagnosticsClient}
			ipAddress={stream.player.ipAddress}
			{videoDecisionLabel}
			showVideo={showDiagnosticsVideo}
			audioDecisionLabel={card.audioDecisionLabel}
			showAudio={card.showDiagnosticsAudio}
			containerLabel={card.containerChain ?? stream.technical.container?.toUpperCase() ?? null}
			startedAtMs={stream.startedAtMs}
			{bufferPct}
			throttled={Boolean(stream.technical.throttled)}
			{transcodeSpeed}
			{isStalledTranscode}
			{isSlowTranscode}
			onTransition={card.setDetailsTransition}
			class="mt-2 border-border/70 pt-2"
		/>
	{/if}

	<!-- Progress + Transcode Buffer Bar -->
	<div class="mt-auto flex flex-col gap-1.5 pt-2.5">
		{#if card.showProgressBar}
			<div
				role="progressbar"
				aria-label={`Playback progress for ${card.titles.primary}`}
				aria-valuemin={0}
				aria-valuemax={100}
				aria-valuenow={Math.round(card.displayedProgressPct)}
				aria-valuetext={progressValueText}
				data-progress-media="video"
				data-progress-state={card.isPaused || stale
					? 'paused'
					: card.isBuffering || isSlowTranscode
						? isCriticalSlowTranscode
							? 'critical'
							: 'buffering'
						: 'playing'}
				title={bufferPct !== null
					? `Playback ${Math.round(card.displayedProgressPct)}% · Transcode buffer ${Math.round(bufferPct)}%`
					: undefined}
				class="miru-progress-video relative h-1.5 w-full rounded-full bg-elevated dark:bg-subtle"
			>
				<div data-progress-clip class="absolute inset-0 overflow-hidden rounded-full">
					{#if bufferPct !== null}
						<div
							data-buffer-bar
							title={`Transcode buffer: ${Math.round(bufferPct)}%`}
							class="absolute inset-0 origin-left rounded-full bg-buffer-bar transition-transform duration-500 ease-[var(--ease-out-quart)] motion-reduce:transition-none"
							style:transform={`scaleX(${(bufferPct / 100).toFixed(5)})`}
						></div>
					{/if}
					<div
						bind:this={card.progressFillEl}
						data-progress-bar
						class={cn(
							'absolute inset-0 origin-left rounded-full motion-reduce:transition-none',
							card.smoothProgressActive
								? 'transition-[background-color] duration-[320ms] ease-[cubic-bezier(0.22,1,0.36,1)]'
								: 'transition-[transform,translate,scale,background-color] duration-500 ease-[var(--ease-out-quart)]',
							card.isPaused || stale
								? 'bg-fg-muted'
								: card.isBuffering || isSlowTranscode
									? isCriticalSlowTranscode
										? 'bg-danger'
										: 'bg-warning'
									: 'bg-chart-1 dark:bg-primary'
						)}
						style:transform={card.smoothProgressActive
							? undefined
							: `scaleX(${(card.displayedProgressPct / 100).toFixed(5)})`}
					></div>
					<div
						data-progress-fx
						aria-hidden="true"
						class={cn(
							'pointer-events-none absolute inset-0 motion-reduce:transition-none',
							!card.smoothProgressActive && 'transition-transform duration-500 ease-[var(--ease-out-quart)]'
						)}
						style:transform={card.smoothProgressActive
							? undefined
							: `translate3d(${(card.displayedProgressPct - 100).toFixed(4)}%, 0, 0)`}
					></div>
				</div>
				<div
					data-progress-head
					aria-hidden="true"
					class={cn(
						'pointer-events-none motion-reduce:transition-none',
						!card.smoothProgressActive && 'transition-transform duration-500 ease-[var(--ease-out-quart)]'
					)}
					style:transform={card.smoothProgressActive
						? undefined
						: `translate3d(${(card.displayedProgressPct - 100).toFixed(4)}%, 0, 0)`}
				></div>
			</div>
		{:else}
			<div aria-hidden="true" class="h-px w-full bg-border/70"></div>
		{/if}
		<div class="flex items-center justify-between gap-2">
			<div class="flex min-w-0 flex-wrap items-baseline gap-x-1.5 font-mono text-xs tabular-nums">
				{#if card.showProgressBar}
					<span class="text-fg-secondary">
						{formatClockMs(card.displayedOffsetMs)} / {formatClockMs(stream.media.durationMs)}
					</span>
					{#if remainingLabel}
						<span aria-hidden="true" class="text-fg-muted/70">·</span>
						<span class="text-fg-muted">{remainingLabel}</span>
					{/if}
				{:else if isLiveTv}
					{#if elapsedWatchingParts}
						<span data-testid="stream-elapsed-watching" class="font-sans text-fg-muted">
							{#if elapsedWatchingParts.prefix}{elapsedWatchingParts.prefix}{' '}{/if}<span class="font-mono text-fg-secondary tabular-nums">{elapsedWatchingParts.duration}</span>
						</span>
					{:else}
						<span class="font-sans text-fg-muted">Live</span>
					{/if}
				{:else if stream.media.durationMs && stream.media.durationMs > 0}
					<span class="text-fg-muted">{formatClockMs(stream.media.durationMs)}</span>
				{:else}
					<span class="text-fg-muted">Live</span>
				{/if}
			</div>
			{#if showTerminateAction && onTerminate}
				<StreamTerminateAction
					{stream}
					displayUser={card.displayUser}
					{terminating}
					{offline}
					{terminationNotice}
					{onTerminate}
					{onResendTerminate}
				/>
			{:else if detailsInFooter}
				<button
					type="button"
					aria-expanded={card.detailsOpen}
					onclick={card.toggleDetails}
					class="-my-2 inline-flex min-h-11 shrink-0 cursor-pointer items-center gap-0.5 rounded px-2 font-sans text-xs font-medium text-fg-muted transition-[background-color,color,scale] duration-150 ease-[var(--ease-out-quart)] hover:bg-elevated hover:text-fg-primary active:scale-[0.97] focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:active:scale-100 sm:my-0 sm:-mr-1.5 sm:min-h-7 sm:px-1.5"
				>
					<span>Details</span><span class="sr-only"> for {card.titles.primary}</span>
					<ChevronDown
						aria-hidden="true"
						class={cn(
							'h-3 w-3 transition-transform duration-200 ease-[var(--ease-out-quart)] motion-reduce:transition-none',
							card.detailsOpen && 'rotate-180'
						)}
					/>
				</button>
			{/if}
		</div>
		{#if terminationNotice}
			<StreamTerminationBanner notice={terminationNotice} />
		{/if}
	</div>

	{#if card.detailsOpen && detailsInFooter}
		<StreamDiagnosticsList
			clientSummary={card.clientSummary}
			showClient={card.showDiagnosticsClient}
			ipAddress={stream.player.ipAddress}
			{videoDecisionLabel}
			showVideo={showDiagnosticsVideo}
			audioDecisionLabel={card.audioDecisionLabel}
			showAudio={card.showDiagnosticsAudio}
			containerLabel={card.containerChain ?? stream.technical.container?.toUpperCase() ?? null}
			startedAtMs={stream.startedAtMs}
			{bufferPct}
			throttled={Boolean(stream.technical.throttled)}
			{transcodeSpeed}
			{isStalledTranscode}
			{isSlowTranscode}
			onTransition={card.setDetailsTransition}
			class="mt-2 border-border/70 pt-2"
		/>
	{/if}
</article>
