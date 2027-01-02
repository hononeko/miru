<script lang="ts">
	import type { Snippet } from 'svelte';
	import { cn } from '$lib/utils';
	import { BADGE_FILLS, BADGE_TEXT, TAG_BORDERS, badgeCase, type BadgeTone } from './badgeTones';

	/**
	 * A label: a role, a sign-in method, a media type, a codec, a count, a server. A small bordered chip without a dot,
	 * so it never reads as a state (StatusBadge).
	 */
	type Props = {
		tone?: BadgeTone;
		mono?: boolean;
		class?: string;
		'aria-label'?: string;
		children?: Snippet;
	};

	let {
		tone = 'neutral',
		mono = false,
		class: className = '',
		'aria-label': ariaLabel,
		children
	}: Props = $props();
</script>

<span
	data-badge="tag"
	aria-label={ariaLabel}
	class={cn(
		'inline-flex items-center gap-1 rounded-md border px-2 py-1',
		BADGE_TEXT,
		badgeCase(mono),
		BADGE_FILLS[tone],
		TAG_BORDERS[tone],
		className
	)}
>
	{@render children?.()}
</span>
