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
		hwTranscode: boolean;
		playerName?: string | null;
		playerProduct?: string | null;
		playerPlatform?: string | null;
		stoppedAtMs: number;
		userId?: string;
		username?: string | null;
		displayName?: string | null;
		userDeactivated?: boolean;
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
		selected?: boolean;
		/** Opens the play's details; without it there is no Details button */
		onopen?: () => void;
	};

	let {
		play,
		showUser = true,
		showServer = false,
		inset = false,
		showPoster = false,
		selected = false,
		onopen
	}: Props = $props();

	const titles = $derived(formatMediaTitle(play));
	const decision = $derived(getDecisionMeta(play.streamDecision, play.hwTranscode));
	const who = $derived(
		showUser ? mediaUserLabel(play.displayName || play.username || play.userId || 'Unknown', play.userDeactivated) : null
	);
	const player = $derived(play.playerName || play.playerProduct || play.playerPlatform || null);
	const meta = $derived([titles.secondary, who, player].filter(Boolean).join(' · '));

	function openMedia() {
		const sid = play.serverId?.trim();
		void mediaDetailsModal.open(play.ratingKey, sid ? { serverId: sid } : undefined);
	}
</script>

<div
	data-testid="play-row"
	class={cn(
		'flex w-full text-left transition-colors',
		showPoster ? 'flex-row items-center gap-3' : 'flex-col gap-2',
		inset ? 'rounded-lg bg-elevated px-3 py-2.5' : 'rounded-xl border p-3 shadow-xs dark:shadow-none',
		!inset && (selected ? 'border-primary bg-primary-soft/60' : 'border-border bg-surface')
	)}
>
	{#if showPoster}
		<button
			type="button"
			onclick={openMedia}
			aria-label={`View media details for ${titles.primary}`}
			class="group shrink-0 cursor-pointer overflow-hidden rounded-lg focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
		>
			<ProxiedImage
				src={play.thumbUrl}
				serverId={play.serverId}
				alt={titles.primary}
				fallbackLabel={titles.primary}
				variant="poster"
				class="h-[78px] w-[52px] transition-transform duration-200 ease-[var(--ease-out-quart)] group-hover:scale-[1.03] motion-reduce:transition-none motion-reduce:group-hover:scale-100 sm:h-[84px] sm:w-14"
			/>
		</button>
	{/if}
	<div class={showPoster ? 'flex min-w-0 flex-1 flex-col gap-2' : 'contents'}>
		<div class="flex items-start justify-between gap-2">
			<div class="min-w-0">
				<button
					type="button"
					onclick={openMedia}
					class="inline-flex min-h-6 max-w-full cursor-pointer items-center text-left text-fg-primary hover:text-cyan-hi hover:underline"
				>
					<span class="block truncate font-heading text-sm font-semibold">{titles.primary}</span>
				</button>
				{#if meta}
					<p class="truncate text-xs text-fg-secondary">{meta}</p>
				{/if}
				{#if showServer}
					<div class="mt-1">
						<ServerBadge serverId={play.serverId} serverType={play.serverType} serverName={play.serverName} />
					</div>
				{/if}
			</div>
			<span
				class={cn(
					'shrink-0 font-mono text-xs font-bold tabular-nums',
					play.isWatched ? 'text-cyan-hi' : 'text-fg-muted'
				)}
			>
				{Math.round(play.completionPercent)}%
			</span>
		</div>
		<div class="flex flex-wrap items-center justify-between gap-2">
			<StatusBadge tone={decision.tone}>{decision.label}</StatusBadge>
			<div class="flex items-center gap-2.5">
				<span class="font-mono text-xs text-fg-muted tabular-nums">
					{formatDurationSec(play.watchedDurationSec)} · <Timestamp at={play.stoppedAtMs} />
				</span>
				{#if onopen}
					<button
						type="button"
						onclick={onopen}
						class="inline-flex min-h-6 cursor-pointer items-center rounded-sm font-heading text-xs font-semibold text-cyan-hi hover:underline"
					>
						Details
					</button>
				{/if}
			</div>
		</div>
	</div>
</div>
