<script lang="ts">
	import type { Snippet } from 'svelte';
	import { cn } from '$lib/utils';
	import { BADGE_FILLS, BADGE_TEXT, badgeCase, type BadgeTone } from './badgeTones';

	/**
	 * A state: how a stream is delivered, whether something is live, healthy, paused or revoked. A pill with a dot, so
	 * it never reads as a label (Tag). The dot pulses only for live states.
	 */
	type Props = {
		tone?: BadgeTone;
		pulse?: boolean;
		mono?: boolean;
		title?: string;
		class?: string;
		children?: Snippet;
	};

	let { tone = 'neutral', pulse = false, mono = false, title, class: className = '', children }: Props = $props();
</script>

<span
	data-badge="status"
	{title}
	class={cn(
		'inline-flex items-center gap-1.5 rounded-full px-2.5 py-1',
		BADGE_TEXT,
		badgeCase(mono),
		BADGE_FILLS[tone],
		className
	)}
>
	<span class="relative inline-flex h-1.5 w-1.5 shrink-0 items-center justify-center">
		{#if pulse}
			<span aria-hidden="true" class="animate-ping-ring absolute inset-0 rounded-full bg-current opacity-70"></span>
		{/if}
		<span class="relative h-1.5 w-1.5 rounded-full bg-current"></span>
	</span>
	{@render children?.()}
</span>
