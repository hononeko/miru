<script lang="ts">
	import Film from '@lucide/svelte/icons/film';
	import Link2 from '@lucide/svelte/icons/link-2';
	import Tv from '@lucide/svelte/icons/tv';
	import type { MediaRequestItemDto } from '$api/types';
	import ProxiedImage from '$components/miru/ProxiedImage.svelte';
	import ServerProviderGlyph from '$components/miru/ServerProviderGlyph.svelte';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import Timestamp from '$components/ui/Timestamp.svelte';
	import { statBarScale } from '$lib/format/numbers';
	import { cn } from '$lib/utils';
	import RequestActionControls from './RequestActionControls.svelte';
	import {
		formatDownloadSummary,
		formatRequestStatus,
		formatSeasonSummary,
		requesterProfileHref,
		type RequestDecisionKind
	} from './requestHelpers';

	type Props = {
		item: MediaRequestItemDto;
		busy?: boolean;
		selected?: boolean;
		onSelect: (item: MediaRequestItemDto) => void;
		onDecision: (item: MediaRequestItemDto, kind: RequestDecisionKind, reason?: string) => Promise<unknown> | unknown;
	};

	let {
		item,
		busy = false,
		selected = false,
		onSelect,
		onDecision
	}: Props = $props();

	const status = $derived(formatRequestStatus(item.requestStatus, item.mediaStatus));
	const seasonSummary = $derived(item.mediaType === 'tv' ? formatSeasonSummary(item.seasons) : null);
	const profileHref = $derived(requesterProfileHref(item));
	const downloadSummary = $derived(formatDownloadSummary(item.download));
	const downloadPercent = $derived(
		item.download && typeof item.download.percent === 'number' && Number.isFinite(item.download.percent)
			? Math.max(0, Math.min(100, item.download.percent))
			: null
	);
</script>

<article
	data-testid="request-row-card"
	data-request-id={item.id}
	class={cn(
		'group relative flex flex-col gap-3 rounded-xl border bg-surface p-3.5 transition-[border-color,background-color] duration-150 motion-reduce:transition-none sm:flex-row sm:items-center sm:justify-between sm:gap-4 sm:p-4',
		selected
			? 'border-accent/70 bg-accent-soft/20'
			: 'border-border hover:border-border-strong hover:bg-elevated/45'
	)}
>
	<div class="flex min-w-0 flex-1 items-start gap-3">
		{#if item.thumbUrl && item.liveServerId}
			<ProxiedImage
				src={item.thumbUrl}
				serverId={item.liveServerId}
				alt=""
				fallbackLabel={item.title}
				variant="poster"
				width={48}
				height={72}
				aspect="poster"
				sizes="48px"
				class="h-[72px] w-12 shrink-0 rounded-md"
			/>
		{:else}
			<span
				aria-hidden="true"
				class="flex h-[72px] w-12 shrink-0 items-center justify-center rounded-md border border-border bg-elevated text-fg-muted"
			>
				{#if item.mediaType === 'tv'}
					<Tv class="h-4.5 w-4.5" />
				{:else}
					<Film class="h-4.5 w-4.5" />
				{/if}
			</span>
		{/if}

		<div class="flex min-w-0 flex-1 flex-col gap-1.5">
			<div class="flex flex-wrap items-center gap-x-2 gap-y-1">
				<button
					type="button"
					onclick={() => onSelect(item)}
					class="min-w-0 cursor-pointer truncate rounded-sm text-left font-heading text-sm font-semibold text-fg-primary transition-colors group-hover:text-accent-hi focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring after:absolute after:inset-0 after:rounded-xl"
				>
					{item.title}
				</button>
				{#if item.year != null}
					<span class="shrink-0 font-mono text-xs text-fg-muted tabular-nums">{item.year}</span>
				{/if}
				{#if item.is4k}
					<Tag tone="accent" mono>4K</Tag>
				{/if}
				<StatusBadge tone={status.tone} pulse={status.pulse}>
					{status.label}
				</StatusBadge>
			</div>

			<div class="flex flex-wrap items-center gap-x-2 gap-y-1 text-xs text-fg-secondary">
				<Tag tone="neutral" class="gap-1">
					{#if item.sourceType === 'silo'}
						<ServerProviderGlyph serverType="silo" class="h-3 w-3 shrink-0 text-fg-muted" />
					{/if}
					<span>{item.sourceDisplayName}</span>
				</Tag>

				{#if item.mirroredSources.length > 0}
					<span
						title={`Also tracked in ${item.mirroredSources.map((m) => m.displayName).join(', ')}`}
						class="inline-flex items-center gap-1 rounded-md border border-border bg-elevated/70 px-1.5 py-0.5 text-xs text-fg-muted"
					>
						<Link2 class="h-3 w-3 shrink-0" aria-hidden="true" />
						<span>Mirrored in {item.mirroredSources[0].displayName}{item.mirroredSources.length > 1 ? ` +${item.mirroredSources.length - 1}` : ''}</span>
					</span>
				{/if}

				<span>{item.mediaType === 'tv' ? 'TV Show' : 'Movie'}</span>
				{#if seasonSummary}
					<span aria-hidden="true" class="text-fg-muted">·</span>
					<span class="font-mono tabular-nums">{seasonSummary}</span>
				{/if}
			</div>

			<div class="flex flex-wrap items-center gap-x-2 gap-y-0.5 text-xs text-fg-muted">
				<span>
					Requested by
					{#if profileHref}
						<a
							href={profileHref}
							class="relative z-10 rounded-sm font-heading font-semibold text-fg-primary hover:text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
						>
							{item.requesterDisplayName}
						</a>
					{:else}
						<span class="font-medium text-fg-secondary">{item.requesterDisplayName}</span>
					{/if}
				</span>
				<span aria-hidden="true">·</span>
				<Timestamp at={item.requestedAtMs} />
			</div>

			{#if downloadSummary}
				<div class="mt-0.5 flex flex-col gap-1">
					<div class="flex items-center justify-between gap-2 text-xs text-fg-secondary">
						<span class="truncate font-mono text-xs tabular-nums">{downloadSummary}</span>
					</div>
					{#if downloadPercent !== null}
						<div aria-hidden="true" class="h-1.5 w-full max-w-sm overflow-hidden rounded-full bg-subtle">
							<div
								class="h-full w-full origin-left rounded-full bg-accent transition-transform duration-300 ease-[var(--ease-out-quart)] motion-reduce:transition-none"
								style:transform={statBarScale(downloadPercent)}
							></div>
						</div>
					{/if}
				</div>
			{/if}

			{#if item.outcomeReason && (item.requestStatus === 'declined' || item.requestStatus === 'cancelled' || item.requestStatus === 'failed')}
				<p class="line-clamp-2 text-xs text-fg-secondary">
					<span class="font-heading font-medium text-fg-muted">Note:</span> {item.outcomeReason}
				</p>
			{/if}
		</div>
	</div>

	<div class="relative z-10 flex shrink-0 items-center sm:justify-end">
		<RequestActionControls
			{item}
			{busy}
			compact
			onDecision={async (kind, reason) => {
				await onDecision(item, kind, reason);
			}}
		/>
	</div>
</article>
