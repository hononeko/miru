<script lang="ts">
	import OctagonX from '@lucide/svelte/icons/octagon-x';
	import type { ActiveStreamDto } from '$api/types';
	import Button from '$components/ui/Button.svelte';
	import { cn } from '$lib/utils';

	type Props = {
		stream: ActiveStreamDto;
		displayUser: string;
		terminating?: boolean;
		offline?: boolean;
		terminationNotice?: { overdue: boolean; reason: string } | null;
		onTerminate: (stream: ActiveStreamDto) => void;
		onResendTerminate?: (stream: ActiveStreamDto, reason: string) => void;
		/** Compact variant used by `MusicStreamCard` ("Stop" / "Stopping…", icon-only on narrow screens). */
		compact?: boolean;
	};

	let {
		stream,
		displayUser,
		terminating = false,
		offline = false,
		terminationNotice = null,
		onTerminate,
		onResendTerminate,
		compact = false
	}: Props = $props();
</script>

<Button
	variant={terminationNotice?.overdue ? 'outline' : 'ghost'}
	size="sm"
	disabled={terminating || offline}
	onclick={() => {
		if (terminationNotice?.overdue && onResendTerminate) {
			onResendTerminate(stream, terminationNotice.reason);
		} else {
			onTerminate(stream);
		}
	}}
	title={offline
		? 'Unavailable while offline'
		: terminationNotice?.overdue
			? `Send termination again for ${displayUser}`
			: `Terminate stream for ${displayUser}`}
	class={cn(
		'min-h-11 shrink-0',
		compact ? 'sm:min-h-7 sm:px-2' : 'sm:min-h-8',
		terminationNotice?.overdue
			? 'border-warning/60 text-warning hover:bg-warning-soft'
			: 'text-fg-muted hover:bg-danger-soft hover:text-danger'
	)}
>
	<OctagonX class="h-3.5 w-3.5 shrink-0" aria-hidden="true" />
	{#if compact}
		<span class="sr-only sm:not-sr-only">
			{terminating ? 'Stopping…' : terminationNotice?.overdue ? 'Send again' : 'Stop'}
		</span>
	{:else}
		{terminating ? 'Terminating…' : terminationNotice?.overdue ? 'Send again' : 'Terminate'}
	{/if}
</Button>
