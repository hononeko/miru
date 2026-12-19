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
		mediaAvailable?: boolean | null;
	};
</script>

<script lang="ts">
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Timestamp from '$components/ui/Timestamp.svelte';
	import ProxiedImage from './ProxiedImage.svelte';
	import ServerBadge from './ServerBadge.svelte';
	import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
	import { cn, formatDurationSec, formatMediaTitle, getDecisionMeta, mediaUserLabel } from '$lib/utils';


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
		/** Makes the entire card a single clickable button opening media details (ignored when `onopen` is set). */
		clickableCard?: boolean;
		selected?: boolean;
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
		clickableCard = false,
		selected = false,
		causeHint = null,
		onopen,
		class: className = ''
	}: Props = $props();

	const titles = $derived(formatMediaTitle(play));
	const isTrack = $derived(play.mediaType.trim().toLowerCase() === 'track');
	const decision = $derived(
		getDecisionMeta(play.streamDecision, play.hwTranscode, {
			videoDecision: play.videoDecision,
			audioDecision: play.audioDecision,
			mediaType: play.mediaType
		})
	);
	const who = $derived(
		showUser ? mediaUserLabel(play.displayName || play.username || play.userId || 'Unknown', play.userDeactivated) : null
	);
	const player = $derived(play.playerName || play.playerProduct || play.playerPlatform || null);
	const isWholeCardClickable = $derived(clickableCard && !onopen);

	function openMedia(event: MouseEvent) {
		const sid = play.serverId?.trim();
		void mediaDetailsModal.open(play.ratingKey, {
			...(sid ? { serverId: sid } : {}),
			mediaAvailable: play.mediaAvailable,
			title: titles.primary,
			serverName: play.serverName,
			anchorEl: event.currentTarget instanceof HTMLElement ? event.currentTarget : null
		});
	}
</script>

{#snippet posterImage(decorative: boolean)}
	<ProxiedImage
		src={play.thumbUrl}
		serverId={play.serverId}
		alt={decorative ? '' : titles.primary}
		fallbackLabel={titles.primary}
		variant="poster"
		width={isTrack ? 64 : 56}
		height={isTrack ? 64 : 84}
		aspect={isTrack ? 'square' : 'poster'}
		sizes={isTrack ? '(min-width: 640px) 64px, 56px' : '(min-width: 640px) 56px, 52px'}
		class={cn(
			'rounded-md transition-transform duration-200 ease-[var(--ease-out-quart)] group-hover:scale-[1.03] motion-reduce:transition-none motion-reduce:group-hover:scale-100',
			isTrack ? 'h-14 w-14 sm:h-16 sm:w-16' : 'h-[78px] w-[52px] sm:h-[84px] sm:w-14'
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
	<div class="mt-auto flex flex-wrap items-center justify-between gap-x-2 gap-y-1.5 pt-0.5">
		<div class="flex flex-col items-start gap-0.5">
			<div class="flex flex-wrap items-center gap-1.5">
				<StatusBadge tone={decision.tone}>{decision.label}</StatusBadge>
				{#if showServer}
					<ServerBadge serverId={play.serverId} serverType={play.serverType} serverName={play.serverName} />
				{/if}
			</div>
			{#if causeHint}
				<span class="text-xs text-fg-muted">{causeHint}</span>
			{/if}
		</div>
		<div class="flex items-center gap-2.5">
			<span class="font-mono text-xs text-fg-muted tabular-nums">
				{formatDurationSec(play.watchedDurationSec)} · <Timestamp at={play.stoppedAtMs} />
			</span>
			{#if onopen}
				<button
					type="button"
					onclick={onopen}
					class="inline-flex min-h-7 cursor-pointer items-center rounded-sm px-1 font-heading text-xs font-semibold text-cyan-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring"
				>
					Details
				</button>
			{/if}
		</div>
	</div>
{/snippet}

{#if isWholeCardClickable}
	<button
		type="button"
		data-testid="play-row"
		onclick={openMedia}
		class={cn(
			'group miru-card-hover flex h-full w-full cursor-pointer text-left focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring active:scale-[0.99] motion-reduce:active:scale-100',
			showPoster ? 'flex-row items-start gap-3' : 'flex-col gap-2',
			inset
				? 'rounded-xl bg-elevated p-2 hover:bg-subtle/70'
				: 'rounded-2xl border p-3 shadow-xs hover:border-cyan hover:shadow-sm dark:shadow-none dark:hover:shadow-none',
			!inset && (selected ? 'border-primary bg-primary-soft/60' : 'border-border bg-surface'),
			className
		)}
	>
		{#if showPoster}
			<div class="shrink-0 overflow-hidden rounded-md">
				{@render posterImage(true)}
			</div>
		{/if}
		<div class={showPoster ? 'flex min-w-0 flex-1 flex-col gap-1.5 self-stretch' : 'contents'}>
			<div class="flex items-start justify-between gap-2">
				<div class="min-w-0 flex-1">
					<span
						class="block truncate font-heading text-sm font-semibold text-fg-primary transition-colors group-hover:text-cyan-hi group-hover:underline"
					>
						{titles.primary}
					</span>
					{@render playSubtitleAndAttribution()}
				</div>
				<span
					title={`${Math.round(play.completionPercent)}% watched`}
					class={cn(
						'shrink-0 font-mono text-xs font-bold tabular-nums',
						play.isWatched ? 'text-cyan-hi' : 'text-fg-muted'
					)}
				>
					{Math.round(play.completionPercent)}%<span class="sr-only"> watched</span>
				</span>
			</div>
			{@render rowMetaAndFooter()}
		</div>
	</button>
{:else}
	<div
		data-testid="play-row"
		class={cn(
			'flex h-full w-full text-left transition-colors',
			showPoster ? 'flex-row items-start gap-3' : 'flex-col gap-2',
			inset ? 'rounded-xl bg-elevated p-2' : 'rounded-2xl border p-3 shadow-xs dark:shadow-none',
			!inset && (selected ? 'border-primary bg-primary-soft/60' : 'border-border bg-surface'),
			className
		)}
	>
		{#if showPoster}
			<button
				type="button"
				onclick={openMedia}
				aria-label={`View media details for ${titles.primary}`}
				class="group shrink-0 cursor-pointer overflow-hidden rounded-md focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
			>
				{@render posterImage(false)}
			</button>
		{/if}
		<div class={showPoster ? 'flex min-w-0 flex-1 flex-col gap-1.5 self-stretch' : 'contents'}>
			<div class="flex items-start justify-between gap-2">
				<div class="min-w-0 flex-1">
					<button
						type="button"
						onclick={openMedia}
						class="inline-flex min-h-6 max-w-full cursor-pointer items-center rounded-sm text-left text-fg-primary hover:text-cyan-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
					>
						<span class="block truncate font-heading text-sm font-semibold">{titles.primary}</span>
					</button>
					{@render playSubtitleAndAttribution()}
				</div>
				<span
					title={`${Math.round(play.completionPercent)}% watched`}
					class={cn(
						'shrink-0 font-mono text-xs font-bold tabular-nums',
						play.isWatched ? 'text-cyan-hi' : 'text-fg-muted'
					)}
				>
					{Math.round(play.completionPercent)}%<span class="sr-only"> watched</span>
				</span>
			</div>
			{@render rowMetaAndFooter()}
		</div>
	</div>
{/if}
