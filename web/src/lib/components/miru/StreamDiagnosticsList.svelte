<script lang="ts">
	import Timestamp from '$components/ui/Timestamp.svelte';
	import { staggeredDisclosure } from '$lib/motion';
	import { cn } from '$lib/utils';

	type Props = {
		clientSummary?: string | null;
		showClient?: boolean;
		ipAddress?: string | null;
		videoDecisionLabel?: string | null;
		showVideo?: boolean;
		audioDecisionLabel?: string | null;
		showAudio?: boolean;
		containerLabel?: string | null;
		startedAtMs?: number | null;
		bufferPct?: number | null;
		throttled?: boolean;
		transcodeSpeed?: number | null;
		isStalledTranscode?: boolean;
		isSlowTranscode?: boolean;
		inDuration?: number;
		inDelay?: number;
		outDuration?: number;
		onTransition?: (active: boolean) => void;
		class?: string;
	};

	let {
		clientSummary = null,
		showClient = false,
		ipAddress = null,
		videoDecisionLabel = null,
		showVideo = false,
		audioDecisionLabel = null,
		showAudio = false,
		containerLabel = null,
		startedAtMs = null,
		bufferPct = null,
		throttled = false,
		transcodeSpeed = null,
		isStalledTranscode = false,
		isSlowTranscode = false,
		inDuration = 280,
		inDelay = 60,
		outDuration = 200,
		onTransition,
		class: className = ''
	}: Props = $props();
</script>

<dl
	data-testid="stream-diagnostics"
	in:staggeredDisclosure={{ direction: 'in', duration: inDuration, heightDelayMs: inDelay }}
	out:staggeredDisclosure={{ direction: 'out', duration: outDuration }}
	onintrostart={() => onTransition?.(true)}
	onintroend={() => onTransition?.(false)}
	onoutrostart={() => onTransition?.(true)}
	onoutroend={() => onTransition?.(false)}
	class={cn('flex flex-wrap gap-x-5 gap-y-2 border-t text-xs', className)}
>
	{#if showClient && clientSummary}
		<div class="min-w-0 max-w-full">
			<dt class="text-fg-muted">Client</dt>
			<dd class="truncate font-sans text-fg-primary" title={clientSummary}>
				{clientSummary}
			</dd>
		</div>
	{/if}
	{#if ipAddress}
		<div class="min-w-0 max-w-full">
			<dt class="text-fg-muted">Address</dt>
			<dd data-testid="stream-diagnostics-address" class="min-w-0 font-mono wrap-anywhere text-fg-primary">
				{ipAddress}
			</dd>
		</div>
	{/if}
	{#if showVideo && videoDecisionLabel}
		<div class="min-w-0 max-w-full">
			<dt class="text-fg-muted">Video</dt>
			<dd data-testid="stream-diagnostics-video" class="truncate font-sans text-fg-primary">
				{videoDecisionLabel}
			</dd>
		</div>
	{/if}
	{#if showAudio && audioDecisionLabel}
		<div class="min-w-0 max-w-full">
			<dt class="text-fg-muted">Audio</dt>
			<dd data-testid="stream-diagnostics-audio" class="truncate font-sans text-fg-primary">
				{audioDecisionLabel}
			</dd>
		</div>
	{/if}
	{#if containerLabel}
		<div class="min-w-0 max-w-full">
			<dt class="text-fg-muted">Container</dt>
			<dd class="truncate font-mono text-fg-primary" title={containerLabel}>
				{containerLabel}
			</dd>
		</div>
	{/if}
	{#if startedAtMs}
		<div class="min-w-0 max-w-full">
			<dt class="text-fg-muted">Started</dt>
			<dd data-testid="stream-diagnostics-started" class="truncate font-mono text-fg-primary tabular-nums">
				<Timestamp at={startedAtMs} />
			</dd>
		</div>
	{/if}
	{#if bufferPct !== null}
		<div class="min-w-0 max-w-full">
			<dt class="text-fg-muted">Transcode buffer</dt>
			<dd class="text-fg-primary">
				<span class="font-mono tabular-nums">{Math.round(bufferPct)}%</span>
				<span class="font-sans text-fg-muted">(pre-transcoded ahead)</span>
			</dd>
		</div>
	{/if}
	{#if throttled}
		<div class="basis-full text-pretty text-fg-secondary">
			Throttled means the transcoder has buffered ahead of playback and is resting.
		</div>
	{:else if transcodeSpeed !== null}
		<div class="basis-full text-pretty text-fg-secondary" data-testid="stream-diagnostics-speed-hint">
			{#if isStalledTranscode}
				Transcode speed is <span class="font-mono tabular-nums">0.0x</span> — transcoder has stalled and
				playback will buffer.
			{:else if isSlowTranscode}
				Transcode speed is <span class="font-mono tabular-nums">{transcodeSpeed.toFixed(1)}x</span> —
				below real time (<span class="font-mono tabular-nums">&gt;1.0x</span> keeps ahead of playback).
			{:else}
				Transcode speed is <span class="font-mono tabular-nums">{transcodeSpeed.toFixed(1)}x</span> —
				<span class="font-mono tabular-nums">&gt;1.0x</span> keeps ahead of playback.
			{/if}
		</div>
	{/if}
</dl>
