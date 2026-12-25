<script lang="ts">
	import { cn } from '$lib/utils';

	type Props = {
		notice: { overdue: boolean; reason: string };
		/** Compact overdue copy used by `MusicStreamCard`. */
		compact?: boolean;
		class?: string;
	};

	let { notice, compact = false, class: className = '' }: Props = $props();
</script>

<div
	role={notice.overdue ? 'alert' : 'status'}
	data-testid="stream-card-termination-status"
	class={cn(
		'flex flex-wrap items-center justify-between gap-2 rounded-md border px-2.5 py-1.5 text-xs',
		notice.overdue
			? 'border-warning/50 bg-warning-soft text-fg-primary'
			: 'border-success/40 bg-success-soft text-fg-primary',
		className
	)}
>
	<span class="text-pretty">
		{#if notice.overdue}
			{compact
				? 'Still active — server accepted stop request. You can send it again.'
				: 'Still active — server accepted stop request, client may be buffered. You can send it again.'}
		{:else}
			Termination sent — waiting for client check-in.
		{/if}
	</span>
</div>
