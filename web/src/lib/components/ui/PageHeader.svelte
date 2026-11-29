<script lang="ts" module>
	/** The page title's type (DESIGN.md: Wordmark). For a heading a page draws itself, such as an editable name. */
	export const PAGE_TITLE_CLASS = 'font-display text-2xl font-bold tracking-wide text-fg-primary sm:text-3xl';
</script>

<script lang="ts">
	import type { Snippet } from 'svelte';
	import BackLink from './BackLink.svelte';

	/**
	 * The top of every page: an optional way back, the title with any badges, a subtitle, and one place on the right
	 * for what acts on the whole page (a time range, a sync, a create button). Counts belong in the subtitle.
	 */
	type Props = {
		title?: string;
		subtitle?: string;
		/** Where "back" goes, such as the list this page belongs to */
		back?: { href: string; label: string };
		/** Shown before the title block, such as an avatar */
		leading?: Snippet;
		/** Replaces the plain title, such as an editable name. Use PAGE_TITLE_CLASS on its h1. */
		heading?: Snippet;
		/** Shown after the title on the same line */
		badges?: Snippet;
		/** Below the subtitle, for detail that needs markup */
		details?: Snippet;
		actions?: Snippet;
	};

	let { title, subtitle, back, leading, heading, badges, details, actions }: Props = $props();
</script>

<div class="flex flex-wrap items-center justify-between gap-x-4 gap-y-3" data-testid="page-header">
	<div class="flex min-w-0 items-center gap-4">
		{#if leading}
			{@render leading()}
		{/if}
		<div class="flex min-w-0 flex-col gap-1">
			{#if back}
				<BackLink href={back.href} label={back.label} />
			{/if}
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
				<p class="text-xs text-fg-secondary sm:text-sm">{subtitle}</p>
			{/if}
			{#if details}
				{@render details()}
			{/if}
		</div>
	</div>
	{#if actions}
		<div class="flex flex-wrap items-center gap-2.5">
			{@render actions()}
		</div>
	{/if}
</div>
