<script lang="ts">
	import ArrowRight from '@lucide/svelte/icons/arrow-right';
	import ListFilter from '@lucide/svelte/icons/list-filter';
	import type { HistoryDetailResponse, TranscodeCauseCode } from '$api/types';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import Timestamp from '$components/ui/Timestamp.svelte';
	import ProxiedImage from './ProxiedImage.svelte';
	import ServerBadge from './ServerBadge.svelte';
	import { authStore } from '$stores/auth.svelte';
	import { serversStore } from '$stores/servers.svelte';
	import { formatClockMs, formatDurationSec } from '$lib/format/datetime';
	import { formatBandwidthKbps, statBarScale } from '$lib/format/numbers';
	import {
		formatAudioStreamSummary,
		formatCodecFlow,
		formatMediaTitle,
		formatPlayerNetwork,
		formatPlayerPlatformApp,
		formatSubtitleDecision,
		formatTranscodeCauseLabel,
		formatVideoStreamSummary,
		getDecisionMeta,
		hasHistoricalCompletion,
		isLiveTvMedia,
		isTrackMedia,
		mediaUserLabel
	} from '$lib/format/streams';

	type OpenMediaMeta = {
		serverId?: string | null;
		mediaAvailable?: boolean | null;
		title?: string | null;
		serverName?: string | null;
	};

	type Props = {
		detail: HistoryDetailResponse;
		onopenMedia: (ratingKey: string, meta?: OpenMediaMeta) => void;
		/** Optional callback when clicking a transcode root-cause tag to filter the Playback Log. */
		onFilterCause?: (cause: TranscodeCauseCode) => void;
	};

	let { detail, onopenMedia, onFilterCause }: Props = $props();

	const titles = $derived(formatMediaTitle(detail.media));
	const isTrack = $derived(isTrackMedia(detail.media.mediaType));
	const isLiveTv = $derived(isLiveTvMedia(detail.media.mediaType));
	const useSquareArtwork = $derived(isTrack || isLiveTv);
	const showCompletion = $derived(hasHistoricalCompletion(detail.media.mediaType));
	const canOpenMediaDetails = $derived(
		serversStore.supportsMediaDetails(detail.serverId, detail.serverType)
	);

	function triggerOpenMedia() {
		if (!canOpenMediaDetails) return;
		onopenMedia(detail.media.ratingKey, {
			serverId: detail.serverId,
			mediaAvailable: detail.media.mediaAvailable,
			title: titles.primary,
			serverName: detail.serverName
		});
	}
	const decision = $derived(
		getDecisionMeta(detail.streamTech.streamDecision, detail.streamTech.hwTranscode, {
			videoDecision: detail.streamTech.videoDecision,
			audioDecision: detail.streamTech.audioDecision,
			mediaType: detail.media.mediaType
		})
	);
	const pct = $derived(Math.min(100, Math.max(0, detail.completionPercent)));
	const hasUserIdentity = $derived(
		!detail.userAnonymous && serversStore.supportsUserIdentity(detail.serverId, detail.serverType)
	);
	const userLabel = $derived(
		hasUserIdentity
			? mediaUserLabel(detail.displayName || detail.username || detail.userId, detail.userDeactivated)
			: null
	);

	const videoSummary = $derived(formatVideoStreamSummary(detail.streamTech));
	const audioSummary = $derived(formatAudioStreamSummary(detail.streamTech));
	const containerSummary = $derived(
		formatCodecFlow(detail.streamTech.container, detail.streamTech.transcodeContainer)
	);
	const subtitleSummary = $derived(
		formatSubtitleDecision(detail.streamTech.subtitleDecision, detail.streamTech.subtitleCodec)
	);
	const rootCauses = $derived.by(() => {
		const list = detail.streamTech.transcodeCauses ?? [];
		if (list.length > 0) return list;
		return detail.streamTech.primaryTranscodeCause ? [detail.streamTech.primaryTranscodeCause] : [];
	});
</script>

<div class="flex flex-col gap-4">
	<!-- Media Hero -->
	<div class="flex items-start gap-3.5">
		<div class="shrink-0 overflow-hidden rounded-lg">
			<ProxiedImage
				src={detail.media.thumbUrl}
				serverId={detail.serverId}
				alt={titles.primary}
				fallbackLabel={titles.primary}
				variant="poster"
				width={useSquareArtwork ? 80 : 64}
				height={useSquareArtwork ? 80 : 96}
				aspect={useSquareArtwork ? 'square' : 'poster'}
				placeholderKind={isLiveTv ? 'live_tv' : isTrack ? 'music' : 'video'}
				sizes={useSquareArtwork ? '80px' : '64px'}
				eager
				class={useSquareArtwork ? 'h-20 w-20' : 'h-24 w-16'}
			/>
		</div>
		<div class="flex min-w-0 flex-1 flex-col gap-1.5">
			<h3 class="font-heading text-lg font-semibold leading-tight text-fg-primary">
				{titles.primary}
			</h3>
			<p class="text-xs text-fg-secondary">{titles.secondary}</p>
			<div class="mt-0.5 flex flex-wrap items-center gap-1.5">
				{#if showCompletion}
					<Tag tone={detail.isWatched ? 'accent' : 'neutral'}>
						{detail.isWatched ? `${isTrack ? 'Played' : 'Watched'} · ${Math.round(pct)}%` : `${Math.round(pct)}%`}
					</Tag>
				{:else}
					<Tag tone={detail.isWatched ? 'accent' : 'neutral'}>Live TV</Tag>
				{/if}
				{#if serversStore.hasMultipleServers || serversStore.isDisconnected(detail.serverId)}
					<ServerBadge
						serverId={detail.serverId}
						serverType={detail.serverType}
						serverName={detail.serverName}
						wrap
					/>
				{/if}
				{#if userLabel}
					{#if authStore.isAdmin && !detail.userDeactivated}
						<a
							href={`/users/${encodeURIComponent(detail.userId)}`}
							class="inline-flex rounded-md transition-opacity hover:opacity-85 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
						>
							<Tag tone="neutral">{userLabel}</Tag>
						</a>
					{:else}
						<!-- Non-admin viewers and deactivated users do not link to /users/[id]. -->
						<Tag tone="neutral">{userLabel}</Tag>
					{/if}
				{/if}
				{#if canOpenMediaDetails}
					<button
						type="button"
						onclick={triggerOpenMedia}
						class="inline-flex min-h-6 cursor-pointer items-center gap-1 rounded-sm font-heading text-xs font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
					>
						<span>Media info</span>
						<ArrowRight class="h-3.5 w-3.5" aria-hidden="true" />
					</button>
				{/if}
			</div>
		</div>
	</div>

	{#if showCompletion}
		<!-- Completion bar -->
		<div class="flex flex-col gap-2 rounded-xl bg-elevated p-3">
			<div class="flex items-center justify-between text-xs">
				<span class="font-heading font-semibold text-fg-secondary">Completion</span>
				<span class="font-mono font-semibold text-accent-hi tabular-nums">
					{formatClockMs(detail.viewOffsetMs)} / {formatClockMs(detail.media.durationMs)} ({pct.toFixed(1)}%)
				</span>
			</div>
			<div class="h-1.5 w-full overflow-hidden rounded-full bg-subtle">
				<div
					data-testid="completion-progress-bar"
					class="h-full w-full origin-left rounded-full bg-accent transition-transform duration-300 ease-[var(--ease-out-quart)] motion-reduce:transition-none"
					style:transform={statBarScale(pct)}
				></div>
			</div>
		</div>
	{/if}

	<!-- Stream & Transcode -->
	<div class="flex flex-col gap-2 rounded-xl bg-elevated p-3.5">
		<h4 class="font-heading text-xs font-semibold text-fg-primary">
			Stream & Transcode
		</h4>
		<dl class="flex flex-col gap-1.5 text-xs">
			<div class="flex items-center justify-between gap-2">
				<dt class="shrink-0 text-fg-muted">Decision</dt>
				<dd>
					<StatusBadge tone={decision.tone} hollow={decision.kind === 'audio_transcode'}>
						{decision.label}
					</StatusBadge>
				</dd>
			</div>
			{#if rootCauses.length > 0}
				<div class="flex items-start justify-between gap-2" data-testid="play-detail-transcode-causes">
					<dt class="shrink-0 whitespace-nowrap pt-0.5 text-fg-muted">
						{rootCauses.length > 1 ? 'Root Causes' : 'Root Cause'}
					</dt>
					<dd class="flex flex-wrap justify-end gap-1">
						{#each rootCauses as cause (cause)}
							{@const causeLabel = formatTranscodeCauseLabel(cause)}
							{#if onFilterCause}
								<button
									type="button"
									onclick={() => onFilterCause(cause)}
									aria-label={`Filter Playback Log by ${causeLabel}`}
									title={`Filter Playback Log by ${causeLabel}`}
									class="group inline-flex min-h-6 cursor-pointer items-center gap-1 rounded-md border border-warning/45 bg-warning-soft px-2 py-0.5 font-heading text-xs font-semibold text-warning transition-colors hover:border-warning/80 hover:bg-warning/15 focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring"
								>
									<span>{causeLabel}</span>
									<ListFilter
										aria-hidden="true"
										class="h-3 w-3 shrink-0 opacity-75 transition-opacity group-hover:opacity-100"
									/>
								</button>
							{:else}
								<Tag tone="warning">{causeLabel}</Tag>
							{/if}
						{/each}
					</dd>
				</div>
			{/if}
			{#if !isTrack || videoSummary !== '—'}
				<div class="flex items-center justify-between gap-2">
					<dt class="shrink-0 text-fg-muted">Video</dt>
					<dd class="text-right font-mono text-xs text-fg-primary">
						{videoSummary}
					</dd>
				</div>
			{/if}
			{#if detail.streamTech.hdrToneMapped}
				<div class="flex items-center justify-between gap-2" data-testid="play-detail-hdr-tone-mapped">
					<dt class="shrink-0 text-fg-muted">Tone Mapping</dt>
					<dd><Tag tone="warning"><span class="font-mono">HDR → SDR</span></Tag></dd>
				</div>
			{/if}
			<div class="flex items-center justify-between gap-2">
				<dt class="shrink-0 text-fg-muted">Audio</dt>
				<dd class="text-right font-mono text-xs text-fg-primary">
					{audioSummary}
				</dd>
			</div>
			{#if containerSummary}
				<div class="flex items-center justify-between gap-2">
					<dt class="shrink-0 text-fg-muted">Container</dt>
					<dd class="text-right font-mono text-xs text-fg-primary">{containerSummary}</dd>
				</div>
			{/if}
			{#if subtitleSummary}
				<div class="flex items-center justify-between gap-2">
					<dt class="shrink-0 text-fg-muted">Subtitles</dt>
					<dd class="text-right text-xs font-medium text-fg-primary">{subtitleSummary}</dd>
				</div>
			{/if}
			{#if decision.kind === 'hw_transcode' || decision.kind === 'sw_transcode'}
				<div class="flex items-center justify-between gap-2">
					<dt class="shrink-0 text-fg-muted">Hardware Accel</dt>
					<dd class="text-right text-xs font-medium text-fg-primary">
						{decision.kind === 'hw_transcode' ? 'Enabled (HW)' : 'No'}
					</dd>
				</div>
			{/if}
			<div class="flex items-center justify-between gap-2">
				<dt class="shrink-0 text-fg-muted">Bandwidth</dt>
				<dd class="text-right font-mono text-xs text-fg-primary tabular-nums">
					{detail.streamTech.bandwidthKbps ? formatBandwidthKbps(detail.streamTech.bandwidthKbps) : '—'}
				</dd>
			</div>
		</dl>
	</div>

	<!-- Player & Network -->
	<div class="flex min-w-0 flex-col gap-2 rounded-xl bg-elevated p-3.5">
		<h4 class="font-heading text-xs font-semibold text-fg-primary">
			Player & Network
		</h4>
		<dl class="flex flex-col gap-1.5 text-xs">
			<div class="flex items-baseline justify-between gap-2">
				<dt class="shrink-0 text-fg-muted">Player</dt>
				<dd class="min-w-0 text-right text-xs font-medium break-words text-fg-primary">
					{detail.player.playerName || '—'}
				</dd>
			</div>
			<div class="flex items-baseline justify-between gap-2">
				<dt class="shrink-0 text-fg-muted">Platform / App</dt>
				<dd class="min-w-0 text-right text-xs break-words text-fg-secondary">
					{formatPlayerPlatformApp(detail.player)}
				</dd>
			</div>
			<div class="flex items-baseline justify-between gap-2">
				<dt class="shrink-0 text-fg-muted">Network</dt>
				<dd
					data-testid="play-detail-network"
					class="min-w-0 text-right font-mono text-xs wrap-anywhere text-fg-primary"
				>
					{formatPlayerNetwork(detail.player)}
				</dd>
			</div>
		</dl>
	</div>

	<!-- Session Timing -->
	<div class="flex flex-col gap-2 rounded-xl bg-elevated p-3.5">
		<h4 class="font-heading text-xs font-semibold text-fg-primary">
			Session Timing
		</h4>
		<dl class="flex flex-col gap-1.5 text-xs">
			<div class="flex items-center justify-between gap-2">
				<dt class="shrink-0 text-fg-muted">Started</dt>
				<dd class="text-right font-mono text-xs text-fg-secondary"><Timestamp at={detail.startedAtMs} absolute /></dd>
			</div>
			<div class="flex items-center justify-between gap-2">
				<dt class="shrink-0 text-fg-muted">Stopped</dt>
				<dd class="text-right font-mono text-xs text-fg-secondary"><Timestamp at={detail.stoppedAtMs} absolute /></dd>
			</div>
			<div class="flex items-center justify-between gap-2">
				<dt class="shrink-0 text-fg-muted">{isTrack ? 'Played / Paused' : 'Watched / Paused'}</dt>
				<dd class="text-right font-mono text-xs text-fg-primary tabular-nums">
					{formatDurationSec(detail.watchedDurationSec)} / {formatDurationSec(detail.pausedDurationSec)}
				</dd>
			</div>
		</dl>
	</div>
</div>
