<script lang="ts">
	import ChevronRight from '@lucide/svelte/icons/chevron-right';
	import type { WrappedPatternTheme } from '$api/types';
	import ProxiedImage from '$components/miru/ProxiedImage.svelte';
	import WrappedPatternIcon from '$components/miru/WrappedPatternIcon.svelte';
	import { cn } from '$lib/utils';
	import { getPatternThemeAccent, resolvePatternPosterSrc } from '$lib/wrappedHighlights';

	export interface HighlightPatternCardMediaRef {
		serverId?: string | null;
		ratingKey: string;
		mediaType?: string | null;
		title: string;
		year?: number | null;
		thumbUrl?: string | null;
		thumbPath?: string | null;
		mediaAvailable?: boolean | null;
	}

	type Props = {
		eyebrow?: string | null;
		headline: string;
		subtitle?: string | null;
		metricLabel: string;
		kind?: string | null;
		theme?: WrappedPatternTheme | null;
		mediaRef?: HighlightPatternCardMediaRef | null;
		surface?: 'card' | 'row' | 'muted';
		compact?: boolean;
		truncateSubtitle?: boolean;
		onselect?: (mediaRef: HighlightPatternCardMediaRef, anchorEl: HTMLElement | null) => void;
		class?: string;
	};

	let {
		eyebrow = '',
		headline,
		subtitle = null,
		metricLabel,
		kind = null,
		theme = null,
		mediaRef = null,
		surface = 'card',
		compact = false,
		truncateSubtitle = compact,
		onselect,
		class: className = ''
	}: Props = $props();

	const accent = $derived(getPatternThemeAccent(theme));
	const posterSrc = $derived(resolvePatternPosterSrc(mediaRef));
	const isInteractive = $derived(Boolean(mediaRef && onselect));
	const trimmedEyebrow = $derived(eyebrow?.trim() || '');
	const trimmedSubtitle = $derived(subtitle?.trim() || '');
	const trimmedMetricLabel = $derived(metricLabel.trim());
	const showMetricLabel = $derived(
		trimmedMetricLabel.length > 0 &&
			trimmedMetricLabel.toLowerCase() !== headline.trim().toLowerCase()
	);
	const detailTargetTitle = $derived.by(() => {
		if (!isInteractive || !mediaRef?.title) return null;
		const title = mediaRef.title.trim();
		if (!title || headline.toLowerCase().includes(title.toLowerCase())) return null;
		return title;
	});

	/**
	 * Inside raised rows (`bg-elevated`), swap `bg-elevated` icon containers to `bg-surface`
	 * so neutral, valentines, and winter icon badges keep clear tonal separation without a border.
	 */
	const iconWrapClass = $derived.by(() => {
		if (surface === 'row' && accent.iconWrapClass.includes('bg-elevated')) {
			return accent.iconWrapClass.replace('bg-elevated', 'bg-surface');
		}
		return accent.iconWrapClass;
	});

	const containerClasses = $derived.by(() => {
		const spacing = compact ? 'gap-2.5 p-2.5' : surface === 'row' ? 'gap-3 p-2' : 'gap-3 p-3';
		const alignment = compact ? 'items-start' : 'items-stretch';
		if (surface === 'card') {
			return cn(
				'flex min-w-0 rounded-2xl border bg-surface shadow-xs dark:shadow-none',
				alignment,
				spacing,
				isInteractive ? accent.borderClass : 'border-border',
				isInteractive &&
					'group w-full cursor-pointer text-left transition-[background-color,border-color,transform,translate,scale] duration-150 ease-[var(--ease-out-quart)] hover:-translate-y-px hover:border-border-strong hover:bg-elevated/45 active:scale-[0.99] focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:hover:translate-y-0 motion-reduce:active:scale-100 [-webkit-tap-highlight-color:transparent]',
				className
			);
		}
		if (surface === 'muted') {
			return cn(
				'flex min-w-0 rounded-xl border border-border/70 bg-canvas',
				alignment,
				spacing,
				isInteractive &&
					'group w-full cursor-pointer text-left transition-[background-color,border-color,transform,translate,scale] duration-150 ease-[var(--ease-out-quart)] hover:border-border-strong hover:bg-surface/80 active:scale-[0.99] focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:active:scale-100 [-webkit-tap-highlight-color:transparent]',
				className
			);
		}
		return cn(
			'flex min-w-0 rounded-xl bg-elevated',
			alignment,
			spacing,
			isInteractive &&
				'group w-full cursor-pointer border border-border/80 text-left transition-[background-color,border-color,transform,translate,scale] duration-150 ease-[var(--ease-out-quart)] hover:border-border-strong hover:bg-subtle/70 active:scale-[0.99] focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:active:scale-100 [-webkit-tap-highlight-color:transparent]',
			className
		);
	});
</script>

{#snippet cardBody()}
	{#if posterSrc && mediaRef}
		<ProxiedImage
			src={posterSrc}
			serverId={mediaRef.serverId}
			alt=""
			fallbackLabel={mediaRef.title || headline}
			width={36}
			height={54}
			aspect="poster"
			sizes="36px"
			class={cn(
				'h-[54px] w-9 shrink-0 self-start overflow-hidden rounded-sm'
			)}
		/>
	{:else}
		<span
			class={cn(
				'flex shrink-0 self-start items-center justify-center rounded-sm',
				compact ? 'h-7 w-7' : 'h-9 w-9',
				iconWrapClass
			)}
		>
			<WrappedPatternIcon {kind} {theme} class={compact ? 'h-3.5 w-3.5' : 'h-4 w-4'} />
		</span>
	{/if}

	<span class={cn('flex min-w-0 flex-1 flex-col', compact ? 'gap-0.5' : 'gap-1')}>
		{#if trimmedEyebrow}
			<span class="flex items-center justify-between gap-2">
				<span class="truncate font-heading text-xs font-semibold text-fg-muted">
					{trimmedEyebrow}
				</span>
				{#if isInteractive}
					<ChevronRight
						aria-hidden="true"
						class={cn(
							'shrink-0 text-fg-secondary transition-[color,transform,translate,scale] duration-150 ease-[var(--ease-out-quart)] group-hover:translate-x-0.5 group-hover:text-accent-hi motion-reduce:transition-none motion-reduce:group-hover:translate-x-0',
							compact ? 'h-3.5 w-3.5' : 'h-4 w-4'
						)}
					/>
				{/if}
			</span>
		{/if}
		<span class={cn(!trimmedEyebrow && isInteractive && 'flex items-center justify-between gap-2')}>
			<span
				title={!isInteractive && compact ? headline : undefined}
				class={cn(
					'block min-w-0 font-heading font-semibold text-fg-primary',
					compact ? 'truncate text-xs leading-snug' : 'text-sm leading-snug',
					isInteractive && 'transition-colors duration-150 group-hover:text-accent-hi motion-reduce:transition-none'
				)}
			>
				{headline}
			</span>
			{#if !trimmedEyebrow && isInteractive}
				<ChevronRight
					aria-hidden="true"
					class={cn(
						'shrink-0 text-fg-secondary transition-[color,transform,translate,scale] duration-150 ease-[var(--ease-out-quart)] group-hover:translate-x-0.5 group-hover:text-accent-hi motion-reduce:transition-none motion-reduce:group-hover:translate-x-0',
						compact ? 'h-3.5 w-3.5' : 'h-4 w-4'
					)}
				/>
			{/if}
		</span>
		{#if trimmedSubtitle}
			<span
				title={!isInteractive && (truncateSubtitle || compact) ? trimmedSubtitle : undefined}
				class={cn(
					'block text-xs text-fg-secondary',
					truncateSubtitle
						? 'truncate'
						: compact
							? 'line-clamp-2 break-words leading-snug text-pretty'
							: 'line-clamp-3 break-words leading-relaxed text-pretty'
				)}
			>
				{trimmedSubtitle}
			</span>
		{/if}
		{#if showMetricLabel}
			<span
				class={cn(
					'block font-mono text-xs font-semibold tabular-nums',
					compact ? 'mt-0.5 truncate' : 'mt-auto pt-1.5',
					accent.metricClass
				)}
			>
				{trimmedMetricLabel}
			</span>
		{/if}
		{#if detailTargetTitle}
			<span
				data-testid="pattern-detail-target"
				class={cn(
					'flex items-center gap-1 truncate text-xs font-medium text-fg-muted transition-colors duration-150 group-hover:text-accent-hi motion-reduce:transition-none',
					showMetricLabel ? 'mt-0.5' : compact ? 'mt-0.5' : 'mt-auto pt-1.5'
				)}
			>
				<span class="sr-only">View details for </span>
				<span class="truncate">{detailTargetTitle}</span>
			</span>
		{/if}
	</span>
{/snippet}

{#if isInteractive && mediaRef && onselect}
	<button
		type="button"
		title={detailTargetTitle ? `View details for ${detailTargetTitle}` : undefined}
		data-pattern-theme={theme ?? 'neutral'}
		onclick={(e) => onselect(mediaRef, e.currentTarget)}
		class={containerClasses}
	>
		{@render cardBody()}
	</button>
{:else}
	<div data-pattern-theme={theme ?? 'neutral'} class={containerClasses}>
		{@render cardBody()}
	</div>
{/if}
