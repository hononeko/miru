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
	import { serversStore } from '$stores/servers.svelte';
	import { blurCrossfade, easeInOutCubic, easeOutCubic } from '$lib/motion';
	import { useStreamCardState } from '$lib/useStreamCardState.svelte';
	import { formatClockMs } from '$lib/format/datetime';
	import { formatBandwidthKbps } from '$lib/format/numbers';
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
		audioOnly: true,
		onDetailsTransition: () => onDetailsTransition
	});

	const titleId = $props.id();
	const playbackBadgeKey = $derived<'stale' | 'paused' | 'buffering' | 'playing'>(
		stale ? 'stale' : card.isPaused ? 'paused' : card.isBuffering ? 'buffering' : 'playing'
	);
	const showTerminateAction = $derived(Boolean(authStore.isAdmin && onTerminate && card.canTerminate));
	const hasDiagnostics = $derived(
		Boolean(
			card.showDiagnosticsClient ||
				stream.player.ipAddress ||
				stream.technical.container ||
				card.containerChain ||
				card.showDiagnosticsAudio ||
				stream.startedAtMs
		)
	);
	const detailsInFooter = $derived(hasDiagnostics && !showTerminateAction);
	const progressValueText = $derived(
		`${formatClockMs(card.displayedOffsetMs)} of ${formatClockMs(stream.media.durationMs)}, ${Math.round(card.displayedProgressPct)}%`
	);
</script>

<article
	aria-labelledby={titleId}
	data-testid="music-stream-card"
	data-stale={stale ? 'true' : undefined}
	data-buffering={card.isBuffering && !stale ? 'true' : undefined}
	class={cn(
		'stream-card-shell flex h-full flex-col rounded-2xl border bg-surface p-3 shadow-xs transition-[border-color,background-color] duration-[320ms] ease-[cubic-bezier(0.22,1,0.36,1)] motion-reduce:transition-none dark:shadow-none',
		card.isLive ? 'stream-card-live' : 'border-border',
		card.isBuffering && !stale && 'border-warning bg-warning-soft/20',
		stale && 'border-dashed border-border-strong bg-canvas',
		className
	)}
>
	<!-- Unified 3-row art-framed grid matching StreamCard (Video & Live TV) -->
	<div
		data-testid="music-stream-header"
		class="grid grid-cols-[auto_minmax(0,1fr)] items-start gap-x-3.5 gap-y-2 sm:grid-rows-[auto_auto_1fr] sm:gap-y-1.5"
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
					width={88}
					height={88}
					aspect="square"
					placeholderKind="music"
					sizes="(min-width: 640px) 88px, 80px"
					eager
					fetchpriority="high"
					class={cn(
						'h-20 w-20 rounded-md transition-transform duration-200 ease-[var(--ease-out-quart)] group-hover:scale-[1.03] motion-reduce:transition-none motion-reduce:group-hover:scale-100 sm:h-[88px] sm:w-[88px]',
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
					width={88}
					height={88}
					aspect="square"
					placeholderKind="music"
					sizes="(min-width: 640px) 88px, 80px"
					eager
					fetchpriority="high"
					class={cn('h-20 w-20 rounded-md sm:h-[88px] sm:w-[88px]', stale && 'opacity-70 saturate-50')}
				/>
			</div>
		{/if}

		<!-- Row 1 beside art: Track title + Artist · Album (left) and [Server] [Status] (top-right at @[18.5rem]+) -->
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
								title={card.titles.primary}
								class="line-clamp-1 font-heading text-sm font-semibold break-words text-fg-primary transition-colors group-hover:text-accent-hi group-hover:underline sm:text-base"
							>
								{card.titles.primary}
							</h3>
							{#if card.titles.secondary}
								<p
									title={card.titles.secondary}
									class="truncate text-xs text-fg-secondary transition-colors group-hover:text-fg-primary"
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
								class="line-clamp-1 font-heading text-sm font-semibold break-words text-fg-primary sm:text-base"
							>
								{card.titles.primary}
							</h3>
							{#if card.titles.secondary}
								<p title={card.titles.secondary} class="truncate text-xs text-fg-secondary">
									{card.titles.secondary}
								</p>
							{/if}
						</div>
					{/if}
				</div>

				<div
					data-testid="music-stream-status"
					class="flex min-w-0 flex-wrap items-center gap-1 @[18.5rem]:max-w-[70%] @[18.5rem]:shrink-0 @[18.5rem]:justify-end"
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
						data-testid="music-stream-state-slot"
						class="relative inline-flex shrink-0 items-center justify-start @[18.5rem]:justify-end"
					>
						{#key playbackBadgeKey}
							<span
								data-testid="stream-state-badge"
								data-stream-state={playbackBadgeKey}
								class="left-0 inline-flex origin-left @[18.5rem]:left-auto @[18.5rem]:right-0 @[18.5rem]:origin-right"
								in:blurCrossfade={{ duration: 260, delay: 30, easing: easeOutCubic, blurPx: 4, scale: 0.96 }}
								out:blurCrossfade={{ duration: 200, easing: easeInOutCubic, blurPx: 4, scale: 0.95, pin: true }}
							>
								{#if stale}
									<StatusBadge tone="neutral">
										{card.isPaused ? 'Last seen paused' : card.isBuffering ? 'Last seen buffering' : 'Last seen'}
									</StatusBadge>
								{:else if card.isPaused}
									<StatusBadge tone="neutral">
										{card.pausedDurationLabel ? `Paused · ${card.pausedDurationLabel}` : 'Paused'}
									</StatusBadge>
								{:else if card.isBuffering}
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
		</div>

		<!-- Row 2 beside art: Listener + Player app (left) and LAN/WAN · Bitrate (right) -->
		<div data-testid="music-stream-listener" class="col-start-2 row-start-2 flex min-w-0 flex-wrap items-center justify-between gap-2">
			{#snippet listenerIdentity()}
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
						{#if card.playerLabel}
							<span class="hidden min-w-0 truncate text-xs text-fg-secondary sm:inline" title={card.playerLabel}>
								· {card.playerLabel}
							</span>
						{/if}
					</span>
					{#if card.playerLabel}
						<span class="block truncate text-xs text-fg-muted sm:hidden" title={card.playerLabel}>
							{card.playerLabel}
						</span>
					{/if}
				</span>
			{/snippet}
			{#if card.hasUserIdentity && authStore.isAdmin}
				<a
					href={`/users/${encodeURIComponent(stream.user.id)}`}
					class="-my-1.5 flex min-h-11 min-w-0 flex-1 items-center gap-2 rounded-sm py-1.5 hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:my-0 sm:min-h-0 sm:py-0"
				>
					{@render listenerIdentity()}
				</a>
			{:else if card.hasUserIdentity && authStore.principal}
				<a
					href="/profile"
					class="-my-1.5 flex min-h-11 min-w-0 flex-1 items-center gap-2 rounded-sm py-1.5 hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:my-0 sm:min-h-0 sm:py-0"
				>
					{@render listenerIdentity()}
				</a>
			{:else}
				<div class="flex min-w-0 flex-1 items-center gap-2">
					{@render listenerIdentity()}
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

		<!-- Row 3: Audio technical strip spans full width on mobile (<sm) and anchors to bottom of cover on desktop (sm+) -->
		<div
			data-testid="music-stream-tech"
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
			{#if card.audioChain}
				<span class="truncate font-mono text-xs text-fg-secondary">{card.audioChain}</span>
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
			audioDecisionLabel={card.audioDecisionLabel}
			showAudio={card.showDiagnosticsAudio}
			containerLabel={card.containerChain ?? stream.technical.container?.toUpperCase() ?? null}
			startedAtMs={stream.startedAtMs}
			inDuration={240}
			inDelay={45}
			outDuration={180}
			onTransition={card.setDetailsTransition}
			class="mt-2 border-border/70 pt-2"
		/>
	{/if}

	<!-- Full-width Acoustic Waveform / Hairline + Footer (Clock left | Stop / Details right) -->
	<div class="mt-auto flex flex-col gap-1.5 pt-2.5">
		{#if card.showProgressBar}
			<div
				role="progressbar"
				aria-label={`Playback progress for ${card.titles.primary}`}
				aria-valuemin={0}
				aria-valuemax={100}
				aria-valuenow={Math.round(card.displayedProgressPct)}
				aria-valuetext={progressValueText}
				data-progress-media="music"
				data-progress-state={card.isPaused || stale
					? 'paused'
					: card.isBuffering
						? 'buffering'
						: 'playing'}
				class="miru-progress-music relative w-full"
			>
				<div data-progress-clip class="absolute inset-0 overflow-hidden rounded-full">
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
								: card.isBuffering
									? 'bg-warning'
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
			<div aria-hidden="true" class="my-[5px] h-px w-full bg-border/70"></div>
		{/if}

		<div class="flex items-center justify-between gap-2">
			<div class="flex min-w-0 flex-wrap items-baseline gap-x-1.5 font-mono text-xs tabular-nums">
				{#if card.showProgressBar}
					<span class="text-fg-secondary">
						{formatClockMs(card.displayedOffsetMs)} / {formatClockMs(stream.media.durationMs)}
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
					compact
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
			<StreamTerminationBanner notice={terminationNotice} compact />
		{/if}
	</div>

	{#if card.detailsOpen && detailsInFooter}
		<StreamDiagnosticsList
			clientSummary={card.clientSummary}
			showClient={card.showDiagnosticsClient}
			ipAddress={stream.player.ipAddress}
			audioDecisionLabel={card.audioDecisionLabel}
			showAudio={card.showDiagnosticsAudio}
			containerLabel={card.containerChain ?? stream.technical.container?.toUpperCase() ?? null}
			startedAtMs={stream.startedAtMs}
			inDuration={240}
			inDelay={45}
			outDuration={180}
			onTransition={card.setDetailsTransition}
			class="mt-2 border-border/70 pt-2"
		/>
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
