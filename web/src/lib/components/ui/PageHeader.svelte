<script lang="ts" module>
	/** The page title's type (DESIGN.md: Wordmark). For a heading a page draws itself, such as an editable name. */
	export const PAGE_TITLE_CLASS = 'font-display text-2xl font-bold tracking-wide text-balance text-fg-primary sm:text-3xl';
</script>

<script lang="ts">
	import type { Snippet } from 'svelte';
	import { cn } from '$lib/utils';
	import BackLink from './BackLink.svelte';

	/**
	 * The top of every page: an optional way back, the title with any badges, a subtitle, and one place on the right
	 * for what acts on the whole page (a time range, a sync, a create button). Counts belong in the subtitle.
	 */
	type Props = {
		title?: string;
		subtitle?: string;
		/** Where "back" goes, such as the list this page belongs to */
		back?: { href: string; label: string; mobileOnly?: boolean };
		/** Shown before the title block, such as an avatar */
		leading?: Snippet;
		/** Replaces the plain title, such as an editable name. Use PAGE_TITLE_CLASS on its h1. */
		heading?: Snippet;
		/** Shown after the title on the same line */
		badges?: Snippet;
		/** Rich subtitle/metadata markup directly below the heading/badges */
		meta?: Snippet;
		/** Below the header identity block (full-width on mobile when `leading` is set) */
		details?: Snippet;
		actions?: Snippet;
		/** Extra classes merged onto the `actions` container */
		actionsClass?: string;
	};

	let { title, subtitle, back, leading, heading, badges, meta, details, actions, actionsClass }: Props = $props();
</script>

<div class="flex flex-col gap-2" data-testid="page-header">
	{#if back}
		<div class={back.mobileOnly ? 'md:hidden' : undefined}>
			<BackLink href={back.href} label={back.label} />
		</div>
	{/if}
	<div class="flex flex-wrap items-center justify-between gap-x-4 gap-y-3">
		{#if leading}
			<div class="grid min-w-0 flex-1 grid-cols-[auto_minmax(0,1fr)] items-center gap-x-3.5 gap-y-2.5 sm:flex-initial sm:gap-x-4 sm:gap-y-1.5">
				<div class="shrink-0 sm:row-span-2 sm:self-center">
					{@render leading()}
				</div>
				<div class="flex min-w-0 flex-col gap-0.5">
					<div class="flex min-w-0 flex-wrap items-center gap-2">
						{#if heading}
							{@render heading()}
						{:else if title}
							<h1 class={PAGE_TITLE_CLASS}>{title}</h1>
						{/if}
						{#if badges}
							{@render badges()}
						{/if}
					</div>
					{#if subtitle}
						<p class="text-xs text-fg-secondary text-pretty sm:text-sm">{subtitle}</p>
					{/if}
					{#if meta}
						{@render meta()}
					{/if}
				</div>
				{#if details}
					<div class="col-span-2 sm:col-span-1 sm:col-start-2">
						{@render details()}
					</div>
				{/if}
			</div>
		{:else}
			<div class="flex min-w-0 flex-col gap-1">
				<div class="flex min-w-0 flex-wrap items-center gap-2">
					{#if heading}
						{@render heading()}
					{:else if title}
						<h1 class={PAGE_TITLE_CLASS}>{title}</h1>
					{/if}
					{#if badges}
						{@render badges()}
					{/if}
				</div>
				{#if subtitle}
					<p class="text-xs text-fg-secondary text-pretty sm:text-sm">{subtitle}</p>
				{/if}
				{#if meta}
					{@render meta()}
				{/if}
				{#if details}
					{@render details()}
				{/if}
			</div>
		{/if}
		{#if actions}
			<div class={cn('flex flex-wrap items-center gap-2.5', leading && 'w-full sm:w-auto', actionsClass)}>
				{@render actions()}
			</div>
		{/if}
	</div>
</div>
