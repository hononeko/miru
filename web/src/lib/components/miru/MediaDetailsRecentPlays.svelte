<script lang="ts">
	import ArrowRight from '@lucide/svelte/icons/arrow-right';
	import ChevronDown from '@lucide/svelte/icons/chevron-down';
	import History from '@lucide/svelte/icons/history';
	import type { MediaDetailsResponse, MediaRecentPlayDto } from '$api/types';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Timestamp from '$components/ui/Timestamp.svelte';
	import { formatClockMs, formatDurationSec } from '$lib/format/datetime';
	import { formatBandwidthKbps } from '$lib/format/numbers';
	import {
		formatAudioStreamSummary,
		formatCodecFlow,
		formatPlayerNetwork,
		formatPlayerPlatformApp,
		formatSubtitleDecision,
		formatVideoStreamSummary,
		getDecisionMeta,
		hasHistoricalCompletion,
		mediaUserLabel
	} from '$lib/format/streams';
	import { modalBanner } from '$lib/motion';
	import { isAnonymousExternalUserId } from '$lib/trackingIgnore';
	import { cn } from '$lib/utils';
	import { authStore } from '$stores/auth.svelte';
	import { serversStore } from '$stores/servers.svelte';

	type Props = {
		data: MediaDetailsResponse;
		itemKey: string;
		isContainerMedia: boolean;
		onOpenChild: (ratingKey: string) => void;
		onNavigateToUser: () => void;
		onIntroStart: (event: Event) => void;
		onIntroEnd: (event: Event) => void;
		onOutroStart: () => void;
		onOutroEnd: () => void;
	};

	let {
		data,
		itemKey,
		isContainerMedia,
		onOpenChild,
		onNavigateToUser,
		onIntroStart,
		onIntroEnd,
		onOutroStart,
		onOutroEnd
	}: Props = $props();

	let expandedPlayId = $state<string | null>(null);
	let lastItemKey: string | null = null;

	$effect(() => {
		if (itemKey !== lastItemKey) {
			lastItemKey = itemKey;
			expandedPlayId = null;
		}
	});

	const recentPlays = $derived(data.recentPlays ?? []);
	const hasMoreRecentPlays = $derived(data.playSummary.totalPlays > recentPlays.length);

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
				{@const showViewerLink =
					authStore.isAdmin &&
					!play.userDeactivated &&
					!isAnonymousExternalUserId(play.userId) &&
					serversStore.supportsUserIdentity(data.serverId, data.serverType)}
				{@const showCompletion = hasHistoricalCompletion(play.mediaType)}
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
								{showCompletion ? `${Math.round(pct)}%` : 'Live'}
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
							onintrostart={onIntroStart}
							onintroend={onIntroEnd}
							onoutrostart={onOutroStart}
							onoutroend={onOutroEnd}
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
										{#if showCompletion && play.durationMs > 0}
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
											onclick={onNavigateToUser}
											class="inline-flex min-h-9 items-center gap-1 rounded-md px-1 -ml-1 font-heading text-xs font-semibold text-accent-hi transition-colors hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:min-h-7"
										>
											View {viewerLabel}
											<ArrowRight class="h-3.5 w-3.5" aria-hidden="true" />
										</a>
									{/if}
									{#if showChildLink}
										<button
											type="button"
											onclick={() => onOpenChild(play.ratingKey)}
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
