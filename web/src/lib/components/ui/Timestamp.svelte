<script lang="ts">
	import { clock } from '$stores/clock.svelte';
	import { preferencesStore } from '$stores/preferences.svelte';
	import { formatDateTime, formatTimestamp } from '$lib/format/datetime';
	import { cn } from '$lib/utils';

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

	const DAY_MS = 86_400_000;
	const validAt = $derived(typeof at === 'number' && Number.isFinite(at) ? at : null);
	const needsTick = $derived(
		!absolute &&
			validAt !== null &&
			preferencesStore.prefs.relativeTimestamps !== false &&
			Date.now() - validAt < DAY_MS
	);

	$effect(() => {
		if (!needsTick) return;
		return clock.use();
	});

	const label = $derived(
		validAt === null
			? '—'
			: absolute
				? formatDateTime(validAt, preferencesStore.prefs)
				: formatTimestamp(validAt, preferencesStore.prefs, needsTick ? clock.now : Date.now())
	);
	const full = $derived(
		validAt === null ? '' : formatDateTime(validAt, { ...preferencesStore.prefs, relativeTimestamps: false })
	);
</script>

{#if validAt !== null}
	<time datetime={new Date(validAt).toISOString()} title={full} class={cn('font-mono tabular-nums', className)}>{label}</time>
{:else}
	<span class={className}>—</span>
{/if}
