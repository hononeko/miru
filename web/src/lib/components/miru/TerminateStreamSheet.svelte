<script lang="ts">
	import OctagonX from '@lucide/svelte/icons/octagon-x';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type { ActiveStreamDto, TerminateStreamResponse } from '$api/types';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import Button from '$components/ui/Button.svelte';
	import Sheet from '$components/ui/Sheet.svelte';
	import ProxiedImage from '$components/miru/ProxiedImage.svelte';
	import ServerBadge from '$components/miru/ServerBadge.svelte';
	import { serversStore } from '$stores/servers.svelte';
	import { isApplePlatform } from '$lib/actions/searchShortcut';
	import { modalBanner } from '$lib/motion';
	import { formatClockMs } from '$lib/format/datetime';
	import { formatBandwidthKbps } from '$lib/format/numbers';
	import {
		formatLivePlayerLabel,
		formatMediaTitle,
		formatResolutionLabel,
		getDecisionMeta
	} from '$lib/format/streams';
	import { cn } from '$lib/utils';

	type Props = {
		stream: ActiveStreamDto | null;
		open: boolean;
		onOpenChange: (open: boolean) => void;
		onTerminated?: (result: TerminateStreamResponse, stream: ActiveStreamDto) => void;
		/** True when the targeted stream stopped while this sheet was still open */
		streamEnded?: boolean;
		/** True when live SSE updates are disconnected or reconnecting */
		stale?: boolean;
		/** True when the browser is offline and termination requests cannot be dispatched */
		offline?: boolean;
		/** Optional initial message prefilled when retrying an overdue termination */
		initialReason?: string;
	};

	const REASON_PRESETS: ReadonlyArray<{ label: string; text: string }> = [
		{
			label: '4K Transcode',
			text: '4K video transcoding is disabled on this server. Please select Direct Play or a 1080p version.'
		},
		{
			label: 'Paused Too Long',
			text: 'Your stream was terminated because it remained paused for too long.'
		},
		{
			label: 'Maintenance',
			text: 'The media server is going down briefly for maintenance. Please try again in a few minutes.'
		},
		{
			label: 'Bandwidth Limit',
			text: 'Your stream was stopped to protect shared server bandwidth.'
		}
	];

	let {
		stream,
		open = $bindable(),
		onOpenChange,
		onTerminated,
		streamEnded = false,
		stale = false,
		offline = false,
		initialReason = ''
	}: Props = $props();

	let reason = $state('');
	let overwrittenCustomReason = $state<string | null>(null);
	let formEl = $state<HTMLFormElement | null>(null);
	let submitting = $state(false);
	let error = $state<string | null>(null);
	let lastStreamId = $state<string | null>(null);
	const submitShortcutLabel = isApplePlatform() ? '⌘↵' : 'Ctrl+Enter';

	$effect(() => {
		const nextId = stream ? `${stream.serverId}:${stream.sessionKey}:${stream.media.ratingKey}` : null;
		if (open && nextId !== lastStreamId) {
			reason = initialReason;
			overwrittenCustomReason = null;
			error = null;
			submitting = false;
			lastStreamId = nextId;
		} else if (!open) {
			overwrittenCustomReason = null;
			error = null;
			submitting = false;
			lastStreamId = null;
		}
	});

	const isTrack = $derived(stream?.media.mediaType.trim().toLowerCase() === 'track');
	const titles = $derived(stream ? formatMediaTitle(stream.media) : null);
	const decision = $derived(
		stream
			? getDecisionMeta(stream.technical.streamDecision, stream.technical.hwTranscode, {
					videoDecision: stream.technical.videoDecision,
					audioDecision: stream.technical.audioDecision,
					mediaType: stream.media.mediaType
				})
			: null
	);
	const resolutionLabel = $derived(
		stream ? formatResolutionLabel(stream.technical.videoResolution) : null
	);
	const is4kVideoTranscode = $derived(
		!isTrack &&
			(decision?.kind === 'hw_transcode' || decision?.kind === 'sw_transcode') &&
			resolutionLabel === '4K'
	);
	const isPaused = $derived((stream?.state || '').toLowerCase() === 'paused');
	const availablePresets = $derived.by(() => {
		const filtered = REASON_PRESETS.filter((preset) => {
			if (preset.label === '4K Transcode') return is4kVideoTranscode;
			if (preset.label === 'Paused Too Long') return isPaused;
			return true;
		});
		if (isPaused) {
			const pausedPreset = filtered.find((preset) => preset.label === 'Paused Too Long');
			if (pausedPreset) {
				return [pausedPreset, ...filtered.filter((preset) => preset.label !== 'Paused Too Long')];
			}
		}
		return filtered;
	});
	const displayUser = $derived(
		stream ? stream.user.displayName || stream.user.username || 'Unknown' : ''
	);
	const playerLabel = $derived(stream ? formatLivePlayerLabel(stream.player) : '');
	const playbackSummary = $derived.by(() => {
		if (!stream) return '';
		const parts: string[] = [];
		if (stream.media.durationMs > 0) {
			const pct = Math.min(100, Math.max(0, Math.round(stream.progressPercent)));
			parts.push(
				`${formatClockMs(stream.viewOffsetMs)} / ${formatClockMs(stream.media.durationMs)} (${pct}%)`
			);
		}
		const bw = formatBandwidthKbps(stream.technical.bandwidthKbps);
		if (bw) parts.push(bw);
		return parts.join(' · ');
	});
	const stateMeta = $derived.by(() => {
		const raw = (stream?.state || 'playing').toLowerCase();
		if (raw === 'paused') return { label: 'Paused', tone: 'neutral' as const };
		if (raw === 'buffering') return { label: 'Buffering', tone: 'warning' as const };
		return { label: 'Playing', tone: 'success' as const };
	});

	function applyPreset(presetText: string) {
		if (submitting || streamEnded) return;
		if (reason === presetText) {
			reason = '';
			overwrittenCustomReason = null;
			return;
		}
		const isExistingPreset = REASON_PRESETS.some((preset) => preset.text === reason);
		if (reason.trim().length > 0 && !isExistingPreset) {
			overwrittenCustomReason = reason;
		}
		reason = presetText;
	}

	function restoreCustomReason() {
		if (overwrittenCustomReason === null) return;
		reason = overwrittenCustomReason;
		overwrittenCustomReason = null;
	}

	function handleTextareaKeydown(e: KeyboardEvent) {
		if ((e.metaKey || e.ctrlKey) && e.key === 'Enter' && !submitting && !streamEnded && !offline) {
			e.preventDefault();
			formEl?.requestSubmit();
		}
	}

	async function handleSubmit(e: SubmitEvent) {
		e.preventDefault();
		if (!stream || submitting || streamEnded || offline) return;
		const targetSessionId = stream.sessionId?.trim() || stream.sessionKey;
		if (!targetSessionId) return;

		submitting = true;
		error = null;
		try {
			const trimmedReason = reason.trim();
			const result = unwrap(
				await api.POST('/api/v1/streams/{sessionId}/terminate', {
					params: {
						path: { sessionId: targetSessionId },
						...(stream.serverId
							? { query: { serverId: stream.serverId } }
							: {})
					},
					body: { reason: trimmedReason.length > 0 ? trimmedReason : null }
				})
			);
			const terminatedStream = stream;
			onOpenChange(false);
			onTerminated?.(result, terminatedStream);
		} catch (err) {
			error = err instanceof MiruApiError ? err.detail : 'Failed to terminate stream';
		} finally {
			submitting = false;
		}
	}
</script>

<Sheet
	bind:open
	{onOpenChange}
	showCloseButton={false}
	title="Terminate Active Stream"
	description="Stop this stream on the media server and optionally show a message to the viewer."
>
	{#if stream && titles && decision}
		<form bind:this={formEl} onsubmit={handleSubmit} class="flex flex-col gap-4">
			{#if streamEnded}
				<div
					role="status"
					data-testid="terminate-stream-ended"
					transition:modalBanner
					class="rounded-lg border border-success/40 bg-success-soft px-3 py-2 text-xs text-pretty text-fg-primary"
				>
					This stream has already stopped — no action needed.
				</div>
			{:else if offline}
				<div
					role="status"
					data-testid="terminate-stream-offline"
					transition:modalBanner
					class="rounded-lg border border-danger/40 bg-danger-soft px-3 py-2 text-xs text-pretty text-fg-primary"
				>
					You&rsquo;re offline &mdash; termination can&rsquo;t be sent until Miru reconnects.
				</div>
			{:else if stale}
				<div
					role="status"
					data-testid="terminate-stream-stale"
					transition:modalBanner
					class="rounded-lg border border-warning/40 bg-warning-soft px-3 py-2 text-xs text-pretty text-fg-primary"
				>
					Live updates are paused — this stream may already have ended.
				</div>
			{/if}

			{#if error}
				<div
					transition:modalBanner={{ duration: 220 }}
					role="alert"
					data-testid="terminate-stream-error"
					class="rounded-xl border border-danger/50 bg-danger-soft px-3.5 py-2.5 text-xs text-pretty text-danger"
				>
					<p class="font-medium">{error}</p>
					<p class="mt-1 text-fg-secondary">
						Check that the media server is reachable and try again, or verify whether the stream already ended.
					</p>
				</div>
			{/if}

			<div class="flex flex-col gap-2.5 rounded-xl bg-elevated p-3.5">
				<div class="flex items-start justify-between gap-2">
					<div class="min-w-0">
						<p
							title={titles.primary}
							class="line-clamp-2 font-heading text-sm font-semibold break-words text-fg-primary"
						>
							{titles.primary}
						</p>
						{#if titles.secondary}
							<p title={titles.secondary} class="line-clamp-2 text-xs break-words text-fg-secondary">
								{titles.secondary}
							</p>
						{/if}
					</div>
					<StatusBadge tone={stateMeta.tone}>
						{stateMeta.label}
					</StatusBadge>
				</div>

				<div class="flex flex-wrap items-center justify-between gap-2 text-xs">
					<div class="flex min-w-0 items-center gap-2">
						<ProxiedImage
							src={stream.user.avatarUrl}
							alt=""
							fallbackLabel={displayUser}
							variant="avatar"
							width={24}
							height={24}
							class="h-6 w-6 text-xs"
						/>
						<span class="truncate font-heading font-semibold text-fg-primary">{displayUser}</span>
						{#if playerLabel}
							<span class="truncate text-fg-muted">· {playerLabel}</span>
						{/if}
					</div>
				</div>

				<div class="flex flex-wrap items-center gap-1.5">
					{#if serversStore.hasMultipleServers}
						<!-- Several servers can play the same title: name the one this stream is on -->
						<ServerBadge
							serverId={stream.serverId}
							serverType={stream.serverType}
							serverName={stream.serverName}
							wrap
						/>
					{/if}
					<StatusBadge tone={decision.tone}>{decision.label}</StatusBadge>
					{#if resolutionLabel}
						<Tag tone="neutral" mono>{resolutionLabel}</Tag>
					{:else if isTrack && stream.technical.audioCodec}
						<Tag tone="neutral" mono>{stream.technical.audioCodec.toUpperCase()}</Tag>
					{/if}
					<Tag tone={stream.player.location?.toLowerCase() === 'wan' ? 'primary' : 'neutral'} mono>
						{(stream.player.location ?? 'lan').toUpperCase()}
					</Tag>
				</div>

				{#if playbackSummary}
					<p class="truncate font-mono text-xs text-fg-secondary tabular-nums">
						{playbackSummary}
					</p>
				{/if}
			</div>

			<div class="flex flex-col gap-2">
				<span class="font-heading text-xs font-semibold text-fg-primary">Quick Presets</span>
				<div class="flex flex-wrap gap-1.5">
					{#each availablePresets as preset (preset.label)}
						{@const activePreset = reason === preset.text}
						<button
							type="button"
							aria-pressed={activePreset}
							disabled={submitting || streamEnded}
							onclick={() => applyPreset(preset.text)}
							class={cn(
								'inline-flex min-h-11 cursor-pointer items-center rounded-lg border px-3 py-1.5 font-heading text-xs transition-colors focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring disabled:pointer-events-none disabled:opacity-50 sm:min-h-8 sm:px-2.5',
								activePreset
									? 'border-accent/60 bg-accent-soft font-semibold text-accent-hi'
									: 'border-input-border bg-elevated font-medium text-fg-secondary hover:border-accent hover:text-fg-primary'
							)}
						>
							<span class="miru-reserve-bold" data-text={preset.label}><span>{preset.label}</span></span>
						</button>
					{/each}
				</div>
				{#if overwrittenCustomReason !== null && !streamEnded}
					<div
						data-testid="terminate-preset-undo"
						class="flex items-center justify-between gap-2 text-xs text-fg-secondary"
					>
						<span>Preset replaced your custom message.</span>
						<button
							type="button"
							onclick={restoreCustomReason}
							class="cursor-pointer font-heading font-semibold text-accent-hi underline decoration-accent/60 underline-offset-2 hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
						>
							Undo overwrite
						</button>
					</div>
				{/if}
			</div>

			<label class="flex flex-col gap-1.5">
				<div class="flex items-center justify-between gap-2">
					<span class="font-heading text-xs font-semibold text-fg-primary">Message to viewer</span>
					<span class="font-mono text-xs text-fg-muted tabular-nums">
						{reason.length}/500
					</span>
				</div>
				<textarea
					rows={3}
					maxlength={500}
					disabled={submitting || streamEnded}
					bind:value={reason}
					oninput={() => (overwrittenCustomReason = null)}
					onkeydown={handleTextareaKeydown}
					aria-describedby="terminate-default-hint"
					placeholder="Optional message shown on the viewer's screen"
					class="resize-y rounded-lg border border-input-border bg-canvas px-3 py-2 text-sm text-fg-primary placeholder:text-fg-muted focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring disabled:cursor-not-allowed disabled:opacity-60"
				></textarea>
				<span
					id="terminate-default-hint"
					class="flex flex-wrap items-center justify-between gap-x-3 gap-y-1 text-xs text-pretty text-fg-muted"
				>
					<span>Leaving this blank sends &ldquo;Stream terminated by administrator&rdquo;.</span>
					{#if !streamEnded && !offline}
						<span
							data-testid="terminate-shortcut-hint"
							class="hidden items-center gap-1 whitespace-nowrap md:inline-flex"
						>
							<kbd class="rounded border border-border-strong bg-elevated px-1.5 py-0.5 font-mono text-xs leading-none text-fg-muted">
								{submitShortcutLabel}
							</kbd>
							<span>to send</span>
						</span>
					{/if}
				</span>
			</label>

			<div class="flex items-center gap-2 pt-1">
				<Button
					variant="outline"
					size="lg"
					disabled={submitting}
					onclick={() => onOpenChange(false)}
					class="flex-1"
				>
					Cancel
				</Button>
				<Button
					type="submit"
					variant="destructiveSolid"
					size="lg"
					disabled={submitting || streamEnded || offline}
					class="flex-1"
				>
					<OctagonX class="h-4 w-4" aria-hidden="true" />
					{submitting ? 'Terminating…' : streamEnded ? 'Stream Stopped' : offline ? 'Offline' : 'Terminate Stream'}
				</Button>
			</div>
		</form>
	{/if}
</Sheet>
