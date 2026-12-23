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
		/**
		 * Optional monotonic counter (> 0) that plays a one-shot confirmation pulse when a
		 * success or danger badge reflects an explicit user-triggered state change.
		 */
		confirmPulse?: number;
		mono?: boolean;
		title?: string;
		class?: string;
		/** Optional custom leading indicator (replaces the default status dot, e.g. audio equalizer bars). */
		indicator?: Snippet;
		children?: Snippet;
	};

	let {
		tone = 'neutral',
		pulse = false,
		confirmPulse = 0,
		mono = false,
		title,
		class: className = '',
		indicator,
		children
	}: Props = $props();

	const canConfirmPulse = $derived(
		confirmPulse > 0 && (tone === 'success' || tone === 'danger')
	);
	const pulseColorVar = $derived(
		tone === 'danger' ? 'var(--destructive)' : tone === 'success' ? 'var(--success)' : undefined
	);
</script>

{#key canConfirmPulse ? confirmPulse : 0}
	<span
		data-badge="status"
		data-confirm-pulse={canConfirmPulse ? String(confirmPulse) : undefined}
		{title}
		style:--badge-pulse-color={pulseColorVar}
		class={cn(
			'inline-flex items-center gap-1.5 rounded-full px-2.5 py-1',
			BADGE_TEXT,
			badgeCase(mono),
			BADGE_FILLS[tone],
			canConfirmPulse && 'animate-badge-pulse',
			className
		)}
	>
		{#if indicator}
			{@render indicator()}
		{:else}
			<span class="relative inline-flex h-1.5 w-1.5 shrink-0 items-center justify-center">
				{#if pulse}
					<span aria-hidden="true" class="animate-ping-ring absolute inset-0 rounded-full bg-current opacity-70"></span>
				{/if}
				<span class="relative h-1.5 w-1.5 rounded-full bg-current"></span>
			</span>
		{/if}
		{@render children?.()}
	</span>
{/key}
