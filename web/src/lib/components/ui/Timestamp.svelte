<script lang="ts">
	import { clock } from '$stores/clock.svelte';
	import { preferencesStore } from '$stores/preferences.svelte';
	import { cn, formatDateTime, formatTimestamp } from '$lib/utils';

	/**
	 * When something happened, shown the same way everywhere and in the user's own formats: relative within the last
	 * day (if they want that), otherwise the date and the time. The full date and time are always in the tooltip.
	 */
	type Props = {
		at: number | null | undefined;
		/** Always the date and the time, never "3h ago": for detail views where the exact moment matters */
		absolute?: boolean;
		class?: string;
	};

	let { at, absolute = false, class: className = '' }: Props = $props();

	$effect(() => clock.use());

	const label = $derived(
		absolute ? formatDateTime(at, preferencesStore.prefs) : formatTimestamp(at, preferencesStore.prefs, clock.now)
	);
	const full = $derived(formatDateTime(at, { ...preferencesStore.prefs, relativeTimestamps: false }));
</script>

{#if at}
	<time datetime={new Date(at).toISOString()} title={full} class={cn('tabular-nums', className)}>{label}</time>
{:else}
	<span class={className}>—</span>
{/if}
