<script lang="ts">
	import type { Snippet } from 'svelte';
	import type { HTMLAttributes } from 'svelte/elements';
	import { cn } from '$lib/utils';

	export type SkeletonTone = 'default' | 'muted';
	export type SkeletonRounded = 'none' | 'sm' | 'md' | 'lg' | 'xl' | 'full';

	/**
	 * Calm, neutral loading placeholder aligned with DESIGN.md.
	 * Decorative by default (`aria-hidden="true"`): wrap groups in a `role="status" aria-busy="true"`
	 * container with a `.sr-only` loading label. Honors both OS `prefers-reduced-motion` and Miru's
	 * in-app `data-motion="reduced"` override via `motion-reduce:animate-none`.
	 */
	type Props = Omit<HTMLAttributes<HTMLElement>, 'class'> & {
		tone?: SkeletonTone;
		rounded?: SkeletonRounded;
		inline?: boolean;
		class?: string;
		children?: Snippet;
	};

	const TONE_CLASSES: Record<SkeletonTone, string> = {
		default: 'bg-subtle dark:bg-border/85',
		muted: 'bg-elevated dark:bg-subtle'
	};

	const ROUNDED_CLASSES: Record<SkeletonRounded, string> = {
		none: 'rounded-none',
		sm: 'rounded',
		md: 'rounded-md',
		lg: 'rounded-lg',
		xl: 'rounded-xl',
		full: 'rounded-full'
	};

	let {
		tone = 'default',
		rounded = 'sm',
		inline = false,
		class: className = '',
		children,
		...rest
	}: Props = $props();

	const classes = $derived(
		cn(
			inline ? 'inline-block' : 'block',
			'animate-pulse motion-reduce:animate-none',
			TONE_CLASSES[tone],
			ROUNDED_CLASSES[rounded],
			className
		)
	);
</script>

{#if inline}
	<span aria-hidden="true" data-skeleton="" class={classes} {...rest}>
		{@render children?.()}
	</span>
{:else}
	<div aria-hidden="true" data-skeleton="" class={classes} {...rest}>
		{@render children?.()}
	</div>
{/if}
