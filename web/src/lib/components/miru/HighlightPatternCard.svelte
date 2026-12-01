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
		eyebrow: string;
		headline: string;
		subtitle?: string | null;
		metricLabel: string;
		kind?: string | null;
		theme?: WrappedPatternTheme | null;
		mediaRef?: HighlightPatternCardMediaRef | null;
		surface?: 'card' | 'row';
		compact?: boolean;
		truncateSubtitle?: boolean;
		onselect?: (mediaRef: HighlightPatternCardMediaRef, anchorEl: HTMLElement | null) => void;
		class?: string;
	};

	let {
		eyebrow,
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
	const trimmedSubtitle = $derived(subtitle?.trim() || '');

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
		const spacing = compact ? 'gap-2.5 px-3 py-2.5' : surface === 'row' ? 'gap-3 px-3.5 py-3' : 'gap-3 p-4';
		if (surface === 'card') {
			return cn(
				'flex min-w-0 items-start rounded-xl border bg-surface shadow-xs dark:shadow-none',
				spacing,
				accent.borderClass,
				isInteractive &&
					'group w-full cursor-pointer text-left transition-[background-color,border-color,transform] duration-150 ease-[var(--ease-out-quart)] hover:-translate-y-px hover:border-border-strong hover:bg-elevated/50 active:scale-[0.99] focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:hover:translate-y-0 motion-reduce:active:scale-100 [-webkit-tap-highlight-color:transparent]',
				className
			);
		}
		return cn(
			'flex min-w-0 items-start rounded-lg bg-elevated',
			spacing,
			isInteractive &&
				'group w-full cursor-pointer text-left transition-[background-color,transform] duration-150 ease-[var(--ease-out-quart)] hover:bg-subtle/70 active:scale-[0.99] focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:active:scale-100 [-webkit-tap-highlight-color:transparent]',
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
			class="h-[54px] w-9 shrink-0 rounded-md overflow-hidden"
		/>
	{:else}
		<span
			class={cn(
				'flex shrink-0 items-center justify-center',
				compact ? 'h-7 w-7 rounded-md' : 'h-8 w-8 rounded-lg',
				iconWrapClass
			)}
		>
			<WrappedPatternIcon {kind} {theme} class={compact ? 'h-3.5 w-3.5' : 'h-4 w-4'} />
		</span>
	{/if}

	<div class={cn('flex min-w-0 flex-1 flex-col', compact ? 'gap-0.5' : 'gap-1')}>
		<div class="flex items-center justify-between gap-2">
			<span class="truncate font-heading text-xs font-semibold uppercase tracking-wider text-fg-secondary">
				{eyebrow}
			</span>
			{#if isInteractive}
				<ChevronRight
					aria-hidden="true"
					class={cn(
						'shrink-0 text-fg-muted transition-[color,transform] duration-150 ease-[var(--ease-out-quart)] group-hover:translate-x-0.5 group-hover:text-cyan-hi motion-reduce:transition-none motion-reduce:group-hover:translate-x-0',
						compact ? 'h-3.5 w-3.5' : 'h-4 w-4'
					)}
				/>
			{/if}
		</div>
		<p
			class={cn(
				'font-heading font-semibold text-fg-primary',
				compact ? 'truncate text-xs leading-snug' : 'text-sm leading-snug',
				isInteractive && 'transition-colors duration-150 group-hover:text-cyan-hi motion-reduce:transition-none'
			)}
		>
			{headline}
		</p>
		{#if trimmedSubtitle}
			<p class={cn('text-xs text-fg-secondary', truncateSubtitle ? 'truncate' : 'leading-relaxed')}>
				{trimmedSubtitle}
			</p>
		{/if}
		<span
			class={cn(
				'mt-0.5 font-mono text-xs font-medium tabular-nums',
				compact && 'block truncate',
				accent.metricClass
			)}
		>
			{metricLabel}
		</span>
	</div>
{/snippet}

{#if isInteractive && mediaRef && onselect}
	<button
		type="button"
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
