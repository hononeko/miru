<script lang="ts">
	import ChevronRight from '@lucide/svelte/icons/chevron-right';
	import Film from '@lucide/svelte/icons/film';
	import Link2 from '@lucide/svelte/icons/link-2';
	import Tv from '@lucide/svelte/icons/tv';
	import type { ReportedIssueItemDto } from '$api/types';
	import ProxiedImage from '$components/miru/ProxiedImage.svelte';
	import ServerProviderGlyph from '$components/miru/ServerProviderGlyph.svelte';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import Timestamp from '$components/ui/Timestamp.svelte';
	import { cn } from '$lib/utils';
	import IssueActionControls from './IssueActionControls.svelte';
	import {
		formatIssueCategoryLabel,
		formatIssueEpisodeLabel,
		formatIssueMediaTypeLabel,
		formatIssueStatus,
		hasIssueDecision,
		isTvIssueMediaType,
		issueReporterHref,
		type IssueDecisionResult
	} from './issueHelpers';

	const POPOVER_DISMISS_GUARD_MS = 250;

	type StatusActionKind = 'resolve' | 'dismiss' | 'reopen';

	type Props = {
		item: ReportedIssueItemDto;
		selected?: boolean;
		showSource?: boolean;
		busyAction?: StatusActionKind | null;
		onSelect: (item: ReportedIssueItemDto) => void;
		onDecision?: (
			item: ReportedIssueItemDto,
			kind: StatusActionKind,
			note?: string
		) => Promise<IssueDecisionResult | void> | IssueDecisionResult | void;
	};

	let {
		item,
		selected = false,
		showSource = true,
		busyAction = null,
		onSelect,
		onDecision
	}: Props = $props();

	let actionPopoverOpen = $state(false);
	let lastPopoverClosedAt = 0;

	const status = $derived(formatIssueStatus(item.status));
	const categoryLabel = $derived(formatIssueCategoryLabel(item.category));
	const episodeLabel = $derived(formatIssueEpisodeLabel(item));
	const mediaTypeLabel = $derived(formatIssueMediaTypeLabel(item.mediaType));
	const isTv = $derived(isTvIssueMediaType(item.mediaType));
	const reporterHref = $derived(issueReporterHref(item));
	const showSourceTag = $derived(showSource || item.mirroredSources.length > 0);
	const hasRowActions = $derived(
		Boolean(
			onDecision &&
				(hasIssueDecision(item, 'resolve') ||
					hasIssueDecision(item, 'dismiss') ||
					hasIssueDecision(item, 'reopen'))
		)
	);

	function handleBodyClick(event: MouseEvent) {
		if (actionPopoverOpen || Date.now() - lastPopoverClosedAt < POPOVER_DISMISS_GUARD_MS) return;
		const target = event.target instanceof Element ? event.target : null;
		if (target?.closest('a, button, input, select, textarea, [role="button"]')) return;
		if (typeof window !== 'undefined' && window.getSelection?.()?.toString()) return;
		onSelect(item);
	}
</script>

<!-- svelte-ignore a11y_no_noninteractive_element_interactions, a11y_click_events_have_key_events -->
<article
	data-testid="issue-row-card"
	data-issue-id={item.id}
	onclick={handleBodyClick}
	class={cn(
		'group grid cursor-pointer grid-cols-[auto_minmax(0,1fr)] gap-x-3 gap-y-1.5 rounded-2xl border p-3 shadow-xs transition-[border-color,background-color] duration-150 motion-reduce:transition-none dark:shadow-none md:grid-cols-[auto_minmax(0,1fr)_auto] md:gap-x-4 md:gap-y-1',
		selected
			? 'border-accent/70 bg-accent-soft/20'
			: 'border-border bg-surface hover:border-border-strong hover:bg-elevated/45'
	)}
>
	<!-- Col 1: Poster -->
	<div class="col-start-1 row-span-3 row-start-1 self-start md:row-span-2">
		{#if item.thumbUrl}
			<ProxiedImage
				src={item.thumbUrl}
				serverId={item.liveServerId ?? undefined}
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
				{#if isTv}
					<Tv class="h-4.5 w-4.5" />
				{:else}
					<Film class="h-4.5 w-4.5" />
				{/if}
			</span>
		{/if}
	</div>

	<!-- Col 2, Row 1: Title + Episode/Year + Category -->
	<div class="col-start-2 row-start-1 flex min-w-0 flex-wrap items-center gap-x-2 gap-y-0.5 self-start md:flex-nowrap">
		<button
			type="button"
			onclick={() => onSelect(item)}
			title={item.title}
			class="min-w-0 max-w-full cursor-pointer rounded-sm text-left font-heading text-sm font-semibold text-fg-primary transition-colors group-hover:text-accent-hi focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring md:truncate"
		>
			{item.title}
		</button>
		{#if item.year != null}
			<span class="hidden shrink-0 font-mono text-xs text-fg-muted tabular-nums md:inline">{item.year}</span>
		{/if}
		<Tag tone="neutral" class="shrink-0">{categoryLabel}</Tag>
		{#if item.reportCount > 1}
			<Tag tone="neutral" mono class="shrink-0">{item.reportCount} reports</Tag>
		{/if}
	</div>

	<!-- Status pill: under title on mobile, pinned top-right on md+ -->
	<div class="col-start-2 row-start-2 flex items-center md:col-start-3 md:row-start-1 md:justify-self-end md:self-start">
		<StatusBadge tone={status.tone} class="shrink-0">
			{status.label}
		</StatusBadge>
	</div>

	<!-- Col 2, Metadata + Reporter + Summary -->
	<div class="col-start-2 row-start-3 flex min-w-0 flex-col gap-1 md:row-start-2">
		<div class="flex flex-wrap items-center gap-x-2 gap-y-1 text-xs text-fg-secondary">
			{#if showSourceTag}
				<Tag tone="neutral" class="gap-1">
					{#if item.sourceType === 'silo'}
						<ServerProviderGlyph serverType="silo" class="h-3 w-3 shrink-0 text-fg-muted" />
					{/if}
					<span>{item.sourceDisplayName}</span>
				</Tag>
			{/if}

			{#if item.mirroredSources.length > 0}
				<Tag tone="neutral" class="gap-1 text-fg-muted">
					<Link2 class="h-3 w-3 shrink-0" aria-hidden="true" />
					<span>Also in {item.mirroredSources[0].displayName}{item.mirroredSources.length > 1 ? ` +${item.mirroredSources.length - 1}` : ''}</span>
				</Tag>
			{/if}

			<span>{mediaTypeLabel}</span>
			{#if item.year != null}
				<span aria-hidden="true" class="text-fg-muted md:hidden">·</span>
				<span class="font-mono text-fg-muted tabular-nums md:hidden">{item.year}</span>
			{/if}
			{#if episodeLabel}
				<span aria-hidden="true" class="text-fg-muted">·</span>
				<span class="min-w-0 break-words font-mono text-fg-secondary tabular-nums">{episodeLabel}</span>
			{/if}
		</div>

		<div class="flex flex-wrap items-center gap-x-2 gap-y-0.5 text-xs text-fg-muted">
			<span>
				Reported by
				{#if reporterHref}
					<a
						href={reporterHref}
						class="-my-2 inline-flex min-h-11 items-center rounded-sm py-2 font-heading font-semibold text-fg-primary hover:text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:my-0 sm:min-h-6 sm:py-0"
					>
						{item.reporterDisplayName}
					</a>
				{:else}
					<span class="font-medium text-fg-secondary">{item.reporterDisplayName}</span>
				{/if}
			</span>
			<span aria-hidden="true">·</span>
			<Timestamp at={item.reportedAtMs} />
		</div>

		{#if item.summaryText}
			<p class="line-clamp-2 max-w-[68ch] text-xs leading-relaxed text-pretty break-words text-fg-secondary">
				{item.summaryText}
			</p>
		{/if}
	</div>

	<!-- Inline triage & Details button: full-width footer on mobile, bottom-right on md+ -->
	<div
		class={cn(
			'col-span-2 row-start-4 flex flex-wrap items-center justify-between gap-2 md:col-span-1 md:col-start-3 md:row-start-2 md:mt-0 md:justify-end md:self-end md:justify-self-end md:border-t-0 md:pt-0',
			hasRowActions ? 'mt-1 border-t border-border/60 pt-2.5' : '-mt-1'
		)}
	>
		{#if onDecision}
			<IssueActionControls
				{item}
				{busyAction}
				compact
				quickResolve
				onDecision={(kind, note) => onDecision(item, kind, note)}
				onPopoverOpenChange={(open) => {
					if (actionPopoverOpen && !open) {
						lastPopoverClosedAt = Date.now();
					}
					actionPopoverOpen = open;
				}}
			/>
		{/if}
		<button
			type="button"
			onclick={() => onSelect(item)}
			title={`View issue details for ${item.title}`}
			class={cn(
				'ml-auto inline-flex min-h-11 shrink-0 cursor-pointer items-center gap-0.5 rounded-lg px-2 font-sans text-xs font-medium text-fg-muted transition-[background-color,color,scale] duration-150 ease-[var(--ease-out-quart)] hover:bg-elevated hover:text-fg-primary active:scale-[0.97] focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring motion-reduce:transition-colors motion-reduce:active:scale-100 md:ml-0 md:min-h-8',
				!hasRowActions && '-my-1.5 md:my-0'
			)}
		>
			<span>Details</span>
			<ChevronRight aria-hidden="true" class="h-3.5 w-3.5 text-fg-muted" />
			<span class="sr-only"> for {item.title}</span>
		</button>
	</div>
</article>
