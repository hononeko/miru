<script lang="ts">
	import ChevronDown from '@lucide/svelte/icons/chevron-down';
	import type { ActiveStreamDto } from '$api/types';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Timestamp from '$components/ui/Timestamp.svelte';
	import ProxiedImage from './ProxiedImage.svelte';
	import ServerBadge from './ServerBadge.svelte';
	import StreamDiagnosticsList from './StreamDiagnosticsList.svelte';
	import StreamTerminateAction from './StreamTerminateAction.svelte';
	import StreamTerminationBanner from './StreamTerminationBanner.svelte';
	import { authStore } from '$stores/auth.svelte';
	import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
	import { preferencesStore } from '$stores/preferences.svelte';
	import { serversStore } from '$stores/servers.svelte';
	import {
		blurCrossfade,
		easeInOutCubic,
		easeOutCubic,
		prefersReducedMotion
	} from '$lib/motion';
	import { createSmoothProgress } from '$lib/smoothProgress.svelte';
	import { formatClockMs } from '$lib/format/datetime';
	import { formatBandwidthKbps } from '$lib/format/numbers';
	import {
		formatLivePlayerLabel,
		formatMediaTitle,
		formatStreamDecision,
		getDecisionMeta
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
	const decision = $derived(
		getDecisionMeta(stream.technical.streamDecision, stream.technical.hwTranscode, {
			videoDecision: null,
			audioDecision: stream.technical.audioDecision,
			mediaType: stream.media.mediaType
		})
	);
	const stateLower = $derived((stream.state || 'playing').toLowerCase());
	const isPaused = $derived(stateLower === 'paused');
	const isBuffering = $derived(stateLower === 'buffering');
	const playbackBadgeKey = $derived<'stale' | 'paused' | 'buffering' | 'playing'>(
		stale ? 'stale' : isPaused ? 'paused' : isBuffering ? 'buffering' : 'playing'
	);

	const canTerminate = $derived(serversStore.supportsTermination(stream.serverId, stream.serverType));
	const canOpenMediaDetails = $derived(
		serversStore.supportsMediaDetails(stream.serverId, stream.serverType)
	);
	const hasPlaybackProgress = $derived(
		serversStore.supportsPlaybackProgress(stream.serverId, stream.serverType)
	);
	const hasUserIdentity = $derived(
		serversStore.supportsUserIdentity(stream.serverId, stream.serverType)
	);

	const durationMs = $derived(stream.media.durationMs ?? 0);
	const showProgressBar = $derived(hasPlaybackProgress && durationMs > 0);
	const serverOffsetMs = $derived(stream.viewOffsetMs ?? 0);
	const progressPct = $derived(Math.min(100, Math.max(0, stream.progressPercent ?? 0)));

	let progressFillEl: HTMLDivElement | undefined = $state();

	const smoothProgressActive = $derived.by(() => {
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

	const smoothProgress = createSmoothProgress({
		getActive: () => smoothProgressActive,
		getServerOffsetMs: () => serverOffsetMs,
		getDurationMs: () => durationMs,
		getProgressPct: () => progressPct,
		getElement: () => progressFillEl
	});

	const displayedOffsetMs = $derived(smoothProgress.offsetMs);
	const displayedProgressPct = $derived(smoothProgress.progressPct);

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
				showDiagnosticsAudio ||
				stream.startedAtMs
		)
	);
	const isLiveCard = $derived(!isPaused && !isBuffering && !stale);
	const locationUpper = $derived((stream.player.location ?? 'lan').toUpperCase());
	const progressValueText = $derived(
		`${formatClockMs(displayedOffsetMs)} of ${formatClockMs(stream.media.durationMs)}, ${Math.round(displayedProgressPct)}%`
	);

	function openMedia() {
		if (!canOpenMediaDetails) return;
		const sid = stream.serverId?.trim();
		void mediaDetailsModal.open(stream.media.ratingKey, sid ? { serverId: sid } : undefined);
	}
</script>

<article
	aria-labelledby={titleId}
	data-testid="music-stream-card"
	data-stale={stale ? 'true' : undefined}
	data-buffering={isBuffering && !stale ? 'true' : undefined}
	class={cn(
		'stream-card-shell flex flex-col rounded-2xl border bg-surface p-3 shadow-xs transition-[border-color,background-color] duration-[320ms] ease-[cubic-bezier(0.22,1,0.36,1)] motion-reduce:transition-none dark:shadow-none',
		isLiveCard ? 'stream-card-live' : 'border-border',
		isBuffering && !stale && 'border-warning bg-warning-soft/20',
		stale && 'border-dashed border-border-strong bg-canvas',
		className
	)}
>
	<!-- Top row: Compact 56px square album cover + Track / Artist · Album / Listener & Network -->
	<div class="flex items-center gap-3">
		{#if canOpenMediaDetails}
			<button
				type="button"
				tabindex={-1}
				aria-hidden="true"
				onclick={openMedia}
				class="group shrink-0 cursor-pointer overflow-hidden rounded-lg"
			>
				<ProxiedImage
					src={stream.media.thumbUrl}
					serverId={stream.serverId}
					alt=""
					fallbackLabel={titles.primary}
					variant="poster"
					width={56}
					height={56}
					aspect="square"
					sizes="56px"
					eager
					fetchpriority="high"
					class={cn(
						'h-14 w-14 rounded-lg transition-transform duration-200 ease-[var(--ease-out-quart)] group-hover:scale-[1.03] motion-reduce:transition-none motion-reduce:group-hover:scale-100',
						stale && 'opacity-70 saturate-50'
					)}
				/>
			</button>
		{:else}
			<div class="shrink-0 overflow-hidden rounded-lg">
				<ProxiedImage
					src={stream.media.thumbUrl}
					serverId={stream.serverId}
					alt=""
					fallbackLabel={titles.primary}
					variant="poster"
					width={56}
					height={56}
					aspect="square"
					sizes="56px"
					eager
					fetchpriority="high"
					class={cn('h-14 w-14 rounded-lg', stale && 'opacity-70 saturate-50')}
				/>
			</div>
		{/if}

		<div class="flex min-w-0 flex-1 flex-col gap-1">
			<!-- Line 1: Track title + Server & Playing state -->
			<div class="flex items-start justify-between gap-2">
				<div class="min-w-0 flex-1">
					{#if canOpenMediaDetails}
						<button
							type="button"
							onclick={openMedia}
							class="group -my-1.5 flex min-h-11 max-w-full cursor-pointer flex-col justify-center rounded-sm py-1.5 text-left focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:my-0 sm:min-h-0 sm:py-0"
						>
							<h3
								id={titleId}
								title={titles.primary}
								class="line-clamp-1 font-heading text-sm font-semibold leading-snug text-fg-primary transition-colors group-hover:text-accent-hi group-hover:underline"
							>
								{titles.primary}
							</h3>
							{#if titles.secondary}
								<p
									title={titles.secondary}
									class="truncate text-xs text-fg-secondary transition-colors group-hover:text-fg-primary"
								>
									{titles.secondary}
								</p>
							{/if}
						</button>
					{:else}
						<div class="flex max-w-full flex-col justify-center">
							<h3
								id={titleId}
								title={titles.primary}
								class="line-clamp-1 font-heading text-sm font-semibold leading-snug text-fg-primary"
							>
								{titles.primary}
							</h3>
							{#if titles.secondary}
								<p title={titles.secondary} class="truncate text-xs text-fg-secondary">
									{titles.secondary}
								</p>
							{/if}
						</div>
					{/if}
				</div>

				<div class="flex shrink-0 items-center gap-1.5">
					{#if serversStore.hasMultipleServers}
						<ServerBadge
							serverId={stream.serverId}
							serverType={stream.serverType}
							serverName={stream.serverName}
							omitRedundantType
							class="hidden sm:inline-flex"
						/>
					{/if}
					<span
						data-testid="music-stream-state-slot"
						class="relative inline-flex shrink-0 items-center justify-end"
					>
						{#key playbackBadgeKey}
							<span
								data-testid="stream-state-badge"
								data-stream-state={playbackBadgeKey}
								class="inline-flex origin-right"
								in:blurCrossfade={{ duration: 260, delay: 30, easing: easeOutCubic, blurPx: 4, scale: 0.96 }}
								out:blurCrossfade={{ duration: 200, easing: easeInOutCubic, blurPx: 4, scale: 0.95, pin: true }}
							>
								{#if stale}
									<StatusBadge tone="neutral">
										{isPaused ? 'Last seen paused' : isBuffering ? 'Last seen buffering' : 'Last seen'}
									</StatusBadge>
								{:else if isPaused}
									<StatusBadge tone="neutral">
										{pausedDurationLabel ? `Paused · ${pausedDurationLabel}` : 'Paused'}
									</StatusBadge>
								{:else if isBuffering}
									<StatusBadge tone="warning" pulse>Buffering</StatusBadge>
								{:else}
									<StatusBadge tone="success">
										{#snippet indicator()}
											<span class="miru-eq-bars shrink-0" aria-hidden="true">
												<span></span>
												<span></span>
												<span></span>
											</span>
										{/snippet}
										Playing
									</StatusBadge>
								{/if}
							</span>
						{/key}
					</span>
				</div>
			</div>

			<!-- Line 2: Listener + Player app (left) and LAN/WAN · Bitrate (right) -->
			<div class="flex items-center justify-between gap-2">
				<div class="flex min-w-0 flex-1 items-center gap-1.5">
					{#snippet listenerIdentity()}
						<ProxiedImage
							src={stream.user.avatarUrl}
							alt=""
							fallbackLabel={displayUser}
							variant="avatar"
							width={24}
							height={24}
							eager
							class="h-6 w-6 shrink-0 text-xs"
						/>
						<span class="max-w-[9rem] shrink-0 truncate font-heading text-xs font-semibold text-fg-primary sm:max-w-none">
							{displayUser}
						</span>
						{#if playerLabel}
							<span class="min-w-0 truncate text-xs text-fg-muted" title={playerLabel}>· {playerLabel}</span>
						{/if}
					{/snippet}
					{#if hasUserIdentity && authStore.isAdmin}
						<a
							href={`/users/${encodeURIComponent(stream.user.id)}`}
							class="-my-1.5 flex min-h-11 min-w-0 items-center gap-1.5 rounded-sm py-1.5 hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:my-0 sm:min-h-0 sm:py-0"
						>
							{@render listenerIdentity()}
						</a>
					{:else if hasUserIdentity && authStore.principal}
						<a
							href="/profile"
							class="-my-1.5 flex min-h-11 min-w-0 items-center gap-1.5 rounded-sm py-1.5 hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:my-0 sm:min-h-0 sm:py-0"
						>
							{@render listenerIdentity()}
						</a>
					{:else}
						<div class="flex min-w-0 items-center gap-1.5">
							{@render listenerIdentity()}
						</div>
					{/if}
				</div>

				<div
					data-testid="stream-network"
					class={cn(
						'inline-flex shrink-0 items-center gap-1 py-0.5 font-mono text-xs tabular-nums',
						locationUpper === 'WAN'
							? 'rounded-md bg-primary-soft px-1.5 font-semibold text-primary-text'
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

	<!-- Fixed 19px divider slot: 3px live progress bar when supported, 1px hairline when not -> identical card height -->
	{#if showProgressBar}
		<div
			role="progressbar"
			aria-label={`Playback progress for ${titles.primary}`}
			aria-valuemin={0}
			aria-valuemax={100}
			aria-valuenow={Math.round(displayedProgressPct)}
			aria-valuetext={progressValueText}
			class="relative my-2 h-[3px] w-full overflow-hidden rounded-full bg-elevated dark:bg-subtle"
		>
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
						: isBuffering
							? 'bg-warning'
							: 'bg-chart-1 dark:bg-primary'
				)}
				style:transform={smoothProgressActive
					? undefined
					: `scaleX(${(displayedProgressPct / 100).toFixed(5)})`}
			></div>
		</div>
	{:else}
		<div aria-hidden="true" class="my-[9px] h-px w-full bg-border/70"></div>
	{/if}

	<!-- Compact single-line footer: Delivery badge + audio codec + clock/duration (left) and Details / Stop (right) -->
	<div
		data-testid="music-stream-tech"
		class="flex min-h-8 items-center justify-between gap-2 text-xs text-fg-secondary"
	>
		<div class="flex min-w-0 flex-wrap items-center gap-x-2 gap-y-1">
			<StatusBadge tone={decision.tone} class="shrink-0 font-sans">{decision.label}</StatusBadge>
			{#if audioChain}
				<span class="truncate font-mono text-xs text-fg-secondary">{audioChain}</span>
			{/if}
			<span aria-hidden="true" class="text-fg-muted/60">·</span>
			<span class="inline-flex shrink-0 items-baseline gap-x-1.5 font-mono text-xs tabular-nums">
				{#if showProgressBar}
					<span class="text-fg-secondary">
						{formatClockMs(displayedOffsetMs)} / {formatClockMs(stream.media.durationMs)}
					</span>
				{:else if stream.media.durationMs && stream.media.durationMs > 0}
					<span class="text-fg-secondary">{formatClockMs(stream.media.durationMs)}</span>
					{#if stream.startedAtMs}
						<span aria-hidden="true" class="text-fg-muted/60">·</span>
						<span class="font-sans text-fg-muted">
							<Timestamp at={stream.startedAtMs} />
						</span>
					{/if}
				{:else}
					<span class="font-sans text-fg-muted">Listening now</span>
				{/if}
			</span>
			{#if serversStore.hasMultipleServers}
				<ServerBadge
					serverId={stream.serverId}
					serverType={stream.serverType}
					serverName={stream.serverName}
					omitRedundantType
					class="py-0.5 sm:hidden"
				/>
			{/if}
		</div>

		<div class="flex shrink-0 items-center gap-1">
			{#if hasDiagnostics}
				<button
					type="button"
					aria-expanded={detailsOpen}
					onclick={toggleDetails}
					class="-my-2 inline-flex min-h-11 shrink-0 cursor-pointer items-center gap-0.5 rounded px-2 font-sans text-xs font-medium text-fg-muted transition-colors hover:bg-elevated hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring sm:my-0 sm:min-h-7 sm:px-1.5"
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

			{#if authStore.isAdmin && onTerminate && canTerminate}
				<StreamTerminateAction
					{stream}
					{displayUser}
					{terminating}
					{offline}
					{terminationNotice}
					{onTerminate}
					{onResendTerminate}
					compact
				/>
			{/if}
		</div>
	</div>

	<!-- Expandable audio diagnostics -->
	{#if detailsOpen && hasDiagnostics}
		<StreamDiagnosticsList
			{clientSummary}
			showClient={showDiagnosticsClient}
			ipAddress={stream.player.ipAddress}
			{audioDecisionLabel}
			showAudio={showDiagnosticsAudio}
			containerLabel={containerChain ?? stream.technical.container?.toUpperCase() ?? null}
			startedAtMs={stream.startedAtMs}
			inDuration={240}
			inDelay={45}
			outDuration={180}
			onTransition={setDetailsTransition}
			class="mt-2.5 border-border/60 pt-2.5"
		/>
	{/if}

	{#if terminationNotice}
		<StreamTerminationBanner notice={terminationNotice} compact class="mt-2" />
	{/if}
</article>

<style>
	@keyframes miru-eq-bar {
		0%,
		100% {
			transform: scaleY(0.32);
		}
		50% {
			transform: scaleY(1);
		}
	}

	.miru-eq-bars {
		display: inline-flex;
		align-items: flex-end;
		gap: 1.5px;
		height: 10px;
		width: 9px;
	}

	.miru-eq-bars > span {
		display: block;
		width: 2px;
		height: 100%;
		border-radius: 9999px;
		background-color: currentColor;
		transform-origin: bottom;
		animation: miru-eq-bar 0.85s ease-in-out infinite;
	}

	.miru-eq-bars > span:nth-child(1) {
		animation-duration: 0.9s;
		animation-delay: -0.25s;
	}

	.miru-eq-bars > span:nth-child(2) {
		animation-duration: 0.72s;
		animation-delay: -0.55s;
	}

	.miru-eq-bars > span:nth-child(3) {
		animation-duration: 1.02s;
		animation-delay: -0.1s;
	}

	:global(:root[data-motion='reduced']) .miru-eq-bars > span {
		animation: none !important;
	}

	:global(:root[data-motion='reduced']) .miru-eq-bars > span:nth-child(1) {
		transform: scaleY(0.48);
	}

	:global(:root[data-motion='reduced']) .miru-eq-bars > span:nth-child(2) {
		transform: scaleY(0.92);
	}

	:global(:root[data-motion='reduced']) .miru-eq-bars > span:nth-child(3) {
		transform: scaleY(0.64);
	}

	@media (prefers-reduced-motion: reduce) {
		:global(:root:not([data-motion='full'])) .miru-eq-bars > span {
			animation: none !important;
		}

		:global(:root:not([data-motion='full'])) .miru-eq-bars > span:nth-child(1) {
			transform: scaleY(0.48);
		}

		:global(:root:not([data-motion='full'])) .miru-eq-bars > span:nth-child(2) {
			transform: scaleY(0.92);
		}

		:global(:root:not([data-motion='full'])) .miru-eq-bars > span:nth-child(3) {
			transform: scaleY(0.64);
		}
	}
</style>
