<script lang="ts" module>
	/** The fields every play has, wherever it comes from (History, a user's recent plays) */
	export type PlayRowPlay = {
		id: string;
		serverId: string;
		serverName?: string | null;
		serverType?: string | null;
		ratingKey: string;
		mediaType: string;
		title: string;
		parentTitle?: string | null;
		grandparentTitle?: string | null;
		parentIndex?: number | null;
		mediaIndex?: number | null;
		year?: number | null;
		thumbUrl?: string | null;
		watchedDurationSec: number;
		completionPercent: number;
		isWatched: boolean;
		streamDecision: string;
		videoDecision?: string | null;
		audioDecision?: string | null;
		hwTranscode: boolean;
		playerName?: string | null;
		playerProduct?: string | null;
		playerPlatform?: string | null;
		stoppedAtMs: number;
		userId?: string;
		username?: string | null;
		displayName?: string | null;
		userDeactivated?: boolean;
		userAnonymous?: boolean;
		mediaAvailable?: boolean | null;
	};
</script>

<script lang="ts">
	import ChevronRight from '@lucide/svelte/icons/chevron-right';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Timestamp from '$components/ui/Timestamp.svelte';
	import ProxiedImage from './ProxiedImage.svelte';
	import ServerBadge from './ServerBadge.svelte';
	import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
	import { serversStore } from '$stores/servers.svelte';
	import { formatDurationSec } from '$lib/format/datetime';
	import {
		formatMediaTitle,
		formatViewerPlayerSuffix,
		getDecisionMeta,
		hasHistoricalCompletion,
		isLiveTvMedia,
		isTrackMedia,
		mediaUserLabel
	} from '$lib/format/streams';
	import { cn } from '$lib/utils';


	/**
	 * One play, laid out the same wherever it appears: what was watched, by whom and on what, how it was delivered,
	 * for how long and when, and how much of it was watched.
	 */
	type Props = {
		play: PlayRowPlay;
		/** Name who watched; off where every play is the same person's */
		showUser?: boolean;
		showServer?: boolean;
		/** A row inside a card (raised, no border) rather than a card of its own */
		inset?: boolean;
		showPoster?: boolean;
		/** @deprecated Whole-card `<button>` is no longer rendered for accessibility; use title/poster and `onopen` triggers instead. */
		clickableCard?: boolean;
		selected?: boolean;
		/** Briefly highlight a row matching a Jump to date target. */
		highlighted?: boolean;
		/** Optional secondary-cause hint shown beneath the stream decision badge (e.g. "Primary: Incompatible Video Codec") */
		causeHint?: string | null;
		/** Opens the play's details; without it there is no Details button */
		onopen?: () => void;
		class?: string;
	};

	let {
		play,
		showUser = true,
		showServer = false,
		inset = false,
		showPoster = false,
		clickableCard: _clickableCard = false,
		selected = false,
		highlighted = false,
		causeHint = null,
		onopen,
		class: className = ''
	}: Props = $props();

	const titles = $derived(formatMediaTitle(play));
	const isTrack = $derived(isTrackMedia(play.mediaType));
	const isLiveTv = $derived(isLiveTvMedia(play.mediaType));
	const useSquareArtwork = $derived(isTrack || isLiveTv);
	const showCompletion = $derived(hasHistoricalCompletion(play.mediaType));
	const canOpenMediaDetails = $derived(
		serversStore.supportsMediaDetails(play.serverId, play.serverType)
	);
	const decision = $derived(
		getDecisionMeta(play.streamDecision, play.hwTranscode, {
			videoDecision: play.videoDecision,
			audioDecision: play.audioDecision,
			mediaType: play.mediaType
		})
	);
	const hasUserIdentity = $derived(
		!play.userAnonymous && serversStore.supportsUserIdentity(play.serverId, play.serverType)
	);
	const who = $derived(
		showUser && hasUserIdentity
			? mediaUserLabel(play.displayName || play.username || play.userId || 'Unknown', play.userDeactivated)
			: null
	);
	const rawPlayer = $derived(play.playerName || play.playerProduct || play.playerPlatform || null);
	const player = $derived(who ? formatViewerPlayerSuffix(who, rawPlayer) : rawPlayer);

	function openMedia(event: MouseEvent) {
		if (!canOpenMediaDetails) return;
		const sid = play.serverId?.trim();
		void mediaDetailsModal.open(play.ratingKey, {
			...(sid ? { serverId: sid } : {}),
			mediaAvailable: play.mediaAvailable,
			title: titles.primary,
			serverName: play.serverName,
			anchorEl: event.currentTarget instanceof HTMLElement ? event.currentTarget : null
		});
	}

	function handleBodyClick(event: MouseEvent) {
		if (!onopen) return;
		const target = event.target instanceof Element ? event.target : null;
		if (target?.closest('a, button, input, select, textarea, [role="button"]')) return;
		if (typeof window !== 'undefined' && window.getSelection?.()?.toString()) return;
		onopen();
	}
</script>

{#snippet posterImage()}
	<ProxiedImage
		src={play.thumbUrl}
		serverId={play.serverId}
		alt=""
		fallbackLabel={titles.primary}
		variant="poster"
		width={useSquareArtwork ? 64 : 56}
		height={useSquareArtwork ? 64 : 84}
		aspect={useSquareArtwork ? 'square' : 'poster'}
		placeholderKind={isLiveTv ? 'live_tv' : isTrack ? 'music' : 'video'}
		sizes={useSquareArtwork ? '(min-width: 640px) 64px, 56px' : '(min-width: 640px) 56px, 52px'}
		class={cn(
			'rounded-md',
			canOpenMediaDetails &&
				'transition-transform duration-200 ease-[var(--ease-out-quart)] group-hover:scale-[1.03] motion-reduce:transition-none motion-reduce:group-hover:scale-100',
			useSquareArtwork ? 'h-14 w-14 sm:h-16 sm:w-16' : 'h-[78px] w-[52px] sm:h-[84px] sm:w-14'
		)}
	/>
{/snippet}

{#snippet playSubtitleAndAttribution()}
	{#if titles.secondary}
		<p class="truncate text-xs text-fg-secondary" title={titles.secondary}>{titles.secondary}</p>
	{/if}
	{#if who || player}
		<p class="flex min-w-0 items-center gap-1 text-xs text-fg-muted">
			{#if who}
				<span class="shrink-0 font-medium text-fg-secondary" data-testid="play-row-user">{who}</span>
			{/if}
			{#if who && player}
				<span aria-hidden="true" class="shrink-0">·</span>
			{/if}
			{#if player}
				<span class="min-w-0 truncate" title={player}>{player}</span>
			{/if}
		</p>
	{/if}
{/snippet}

{#snippet rowMetaAndFooter()}
	<div class="mt-auto flex flex-wrap items-center justify-between gap-x-1.5 gap-y-1.5 pt-0.5">
		<div class="flex flex-col items-start gap-0.5">
			<div class="flex flex-wrap items-center gap-1">
				<StatusBadge tone={decision.tone} hollow={decision.kind === 'audio_transcode'} class="px-2">
					{decision.label}
				</StatusBadge>
				{#if showServer}
					<ServerBadge
						serverId={play.serverId}
						serverType={play.serverType}
						serverName={play.serverName}
						omitRedundantType
					/>
				{/if}
			</div>
			{#if causeHint}
				<span class="text-xs text-fg-muted">{causeHint}</span>
			{/if}
		</div>
		<div class="flex items-center gap-1.5">
			<span class="font-mono text-xs text-fg-muted tabular-nums">
				{formatDurationSec(play.watchedDurationSec)} · <Timestamp at={play.stoppedAtMs} />
			</span>
			{#if onopen}
				<button
					type="button"
					onclick={onopen}
					title={`View play details for ${titles.primary}`}
					class="-my-1.5 inline-flex min-h-11 shrink-0 cursor-pointer items-center gap-0.5 rounded-md px-2 py-1 font-sans text-xs font-medium text-fg-muted transition-[background-color,color,scale] duration-150 ease-[var(--ease-out-quart)] hover:bg-elevated hover:text-fg-primary active:scale-[0.97] focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring motion-reduce:transition-colors motion-reduce:active:scale-100 sm:my-0 sm:-mr-1.5 sm:min-h-7 sm:px-1.5"
				>
					<span>Details</span>
					<ChevronRight aria-hidden="true" class="h-3 w-3 text-fg-muted" />
					<span class="sr-only"> for {titles.primary}</span>
				</button>
			{/if}
		</div>
	</div>
{/snippet}

<!-- svelte-ignore a11y_no_static_element_interactions, a11y_click_events_have_key_events -->
<div
	data-testid="play-row"
	data-jump-match={highlighted ? 'true' : undefined}
	onclick={onopen ? handleBodyClick : undefined}
	class={cn(
		'flex h-full w-full text-left transition-colors',
		showPoster ? 'flex-row items-start gap-3' : 'flex-col gap-2',
		inset ? 'rounded-xl bg-elevated p-2' : 'rounded-2xl border p-3 shadow-xs dark:shadow-none',
		!inset &&
			(selected
				? 'border-primary bg-primary-soft/60'
				: highlighted
					? 'border-accent/60 bg-accent-soft/45'
					: 'border-border bg-surface'),
		onopen && !inset && !selected && 'cursor-pointer hover:border-border-strong hover:bg-elevated/40',
		className
	)}
>
	{#if showPoster}
		{#if canOpenMediaDetails}
			<button
				type="button"
				tabindex={-1}
				aria-hidden="true"
				data-testid="play-row-poster-button"
				onclick={openMedia}
				class="group shrink-0 cursor-pointer overflow-hidden rounded-md"
			>
				{@render posterImage()}
			</button>
		{:else}
			<div class="shrink-0 overflow-hidden rounded-md">
				{@render posterImage()}
			</div>
		{/if}
	{/if}
	<div class={showPoster ? 'flex min-w-0 flex-1 flex-col gap-1.5 self-stretch' : 'contents'}>
		<div class="flex items-start justify-between gap-2">
			<div class="min-w-0 flex-1">
				{#if canOpenMediaDetails}
					<button
						type="button"
						onclick={openMedia}
						title={`View media details for ${titles.primary}`}
						class="-my-2 inline-flex min-h-11 max-w-full cursor-pointer items-center rounded-sm py-2 text-left text-fg-primary underline decoration-border-strong/75 underline-offset-2 transition-colors hover:text-accent-hi hover:decoration-accent-hi focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:my-0 sm:min-h-6 sm:py-0"
					>
						<span class="block truncate font-heading text-sm font-semibold">{titles.primary}</span>
					</button>
				{:else}
					<div class="inline-flex min-h-6 max-w-full items-center text-left text-fg-primary">
						<span title={titles.primary} class="block truncate font-heading text-sm font-semibold">
							{titles.primary}
						</span>
					</div>
				{/if}
				{@render playSubtitleAndAttribution()}
			</div>
			{#if showCompletion}
				<span
					title={`${Math.round(play.completionPercent)}% watched`}
					class={cn(
						'shrink-0 font-mono text-xs font-bold tabular-nums',
						play.isWatched ? 'text-accent-hi' : 'text-fg-muted'
					)}
				>
					{Math.round(play.completionPercent)}%<span class="sr-only"> watched</span>
				</span>
			{:else}
				<span
					title="Live TV"
					class="shrink-0 font-mono text-xs font-semibold text-fg-muted"
				>
					Live TV
				</span>
			{/if}
		</div>
		{@render rowMetaAndFooter()}
	</div>
</div>
