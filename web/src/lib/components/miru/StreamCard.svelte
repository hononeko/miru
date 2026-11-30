<script lang="ts">
	import OctagonX from '@lucide/svelte/icons/octagon-x';
	import type { ActiveStreamDto } from '$api/types';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Button from '$components/ui/Button.svelte';
	import ProxiedImage from './ProxiedImage.svelte';
	import ServerBadge from './ServerBadge.svelte';
	import { authStore } from '$stores/auth.svelte';
	import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
	import { serversStore } from '$stores/servers.svelte';
	import {
		cn,
		formatBandwidthKbps,
		formatClockMs,
		formatMediaTitle,
		getDecisionMeta
	} from '$lib/utils';

	type Props = {
		stream: ActiveStreamDto;
		class?: string;
		onTerminate?: (stream: ActiveStreamDto) => void;
		terminating?: boolean;
		/** Miru is not receiving live updates, so this is the last known state rather than the current one */
		stale?: boolean;
	};

	let { stream, class: className = '', onTerminate, terminating = false, stale = false }: Props = $props();

	const titles = $derived(formatMediaTitle(stream.media));
	const decision = $derived(getDecisionMeta(stream.technical.streamDecision, stream.technical.hwTranscode));
	const stateLower = $derived((stream.state || 'playing').toLowerCase());
	const isPaused = $derived(stateLower === 'paused');
	const isBuffering = $derived(stateLower === 'buffering');
	const progressPct = $derived(Math.min(100, Math.max(0, stream.progressPercent ?? 0)));
	const bufferPct = $derived.by(() => {
		const tp = stream.technical.transcodeProgress;
		if (tp == null || tp <= progressPct) return null;
		return Math.min(100, Math.max(progressPct, tp));
	});

	const videoChain = $derived.by(() => {
		const srcRes = stream.technical.videoResolution?.toUpperCase() ?? '';
		const srcCodec = stream.technical.videoCodec?.toUpperCase() ?? '';
		const dstCodec = stream.technical.transcodeVideoCodec?.toUpperCase() ?? '';
		const left = [srcRes, srcCodec].filter(Boolean).join(' ');
		if (dstCodec && dstCodec !== srcCodec) {
			return `${left || 'Video'} → ${dstCodec}`;
		}
		return left || null;
	});

	const audioChain = $derived.by(() => {
		const src = stream.technical.audioCodec?.toUpperCase() ?? '';
		const dst = stream.technical.transcodeAudioCodec?.toUpperCase() ?? '';
		if (dst && dst !== src) return `${src || 'Audio'} → ${dst}`;
		return src || null;
	});

	const remainingMs = $derived(Math.max(0, (stream.media.durationMs ?? 0) - (stream.viewOffsetMs ?? 0)));
	const remainingMin = $derived(Math.ceil(remainingMs / 60_000));
	const locationUpper = $derived((stream.player.location ?? 'lan').toUpperCase());
	const displayUser = $derived(stream.user.displayName || stream.user.username || 'Unknown');
	const playerLabel = $derived(
		[stream.player.name || stream.player.product, stream.player.platform].filter(Boolean).join(' · ')
	);

	function openMedia() {
		const sid = stream.serverId?.trim();
		void mediaDetailsModal.open(stream.media.ratingKey, sid ? { serverId: sid } : undefined);
	}
</script>

<article
	data-stale={stale ? 'true' : undefined}
	class={cn(
		'flex flex-col gap-3 rounded-xl border border-border bg-surface p-4 shadow-xs transition-[border-color,background-color] duration-150 ease-[var(--ease-out-quart)] dark:shadow-none',
		!isPaused && !stale && 'stream-card-live',
		stale && 'border-dashed border-border-strong bg-canvas',
		className
	)}
>
	<div class="flex items-start gap-3.5">
		<button
			type="button"
			onclick={openMedia}
			aria-label={`View media details for ${titles.primary}`}
			class="group shrink-0 cursor-pointer overflow-hidden rounded-lg"
		>
			<ProxiedImage
				src={stream.media.thumbUrl}
				serverId={stream.serverId}
				alt={titles.primary}
				fallbackLabel={titles.primary}
				variant="poster"
				class={cn(
					'h-24 w-16 transition-transform duration-200 ease-[var(--ease-out-quart)] group-hover:scale-[1.03] motion-reduce:transition-none motion-reduce:group-hover:scale-100 sm:h-[104px] sm:w-[70px]',
					stale && 'opacity-70 saturate-50'
				)}
			/>
		</button>

		<!-- Container query: the badges sit beside the title only when the card itself is wide enough,
		     so a phone or a two-column desktop grid never squeezes the title -->
		<div class="@container flex min-w-0 flex-1 flex-col gap-2">
			<div class="flex flex-col gap-1.5 @lg:flex-row @lg:items-start @lg:justify-between @lg:gap-2">
				<div class="min-w-0 @lg:flex-1">
					<button
						type="button"
						onclick={openMedia}
						class="group block max-w-full cursor-pointer text-left"
					>
						<h3
							class="line-clamp-2 font-heading text-sm font-semibold break-words text-fg-primary transition-colors group-hover:text-cyan-hi group-hover:underline sm:text-base"
						>
							{titles.primary}
						</h3>
						{#if titles.secondary}
							<p class="truncate text-xs text-fg-secondary transition-colors group-hover:text-fg-primary">
								{titles.secondary}
							</p>
						{/if}
					</button>
				</div>
				<div
					class="flex min-w-0 flex-wrap items-center gap-1.5 @lg:max-w-[60%] @lg:shrink-0 @lg:justify-end"
					data-testid="stream-card-status"
				>
					{#if serversStore.hasMultipleServers}
						<ServerBadge
							serverId={stream.serverId}
							serverType={stream.serverType}
							serverName={stream.serverName}
						/>
					{/if}
					{#if stale}
						<StatusBadge tone="neutral">
							{isPaused ? 'Last seen paused' : isBuffering ? 'Last seen buffering' : 'Last seen playing'}
						</StatusBadge>
					{:else if isPaused}
						<StatusBadge tone="neutral">Paused</StatusBadge>
					{:else if isBuffering}
						<StatusBadge tone="warning" pulse>Buffering</StatusBadge>
					{:else}
						<StatusBadge tone="direct-play" pulse>Playing</StatusBadge>
					{/if}
				</div>
			</div>

			<div class="flex flex-wrap items-center justify-between gap-2">
				<a
					href={`/users/${encodeURIComponent(stream.user.id)}`}
					class="flex min-w-0 items-center gap-2 hover:underline"
				>
					<ProxiedImage
						src={stream.user.avatarUrl}
						alt={displayUser}
						fallbackLabel={displayUser}
						variant="avatar"
						class="h-6 w-6 text-xs"
					/>
					<span class="truncate font-heading text-xs font-semibold text-fg-primary">
						{displayUser}
					</span>
					{#if playerLabel}
						<span class="hidden truncate text-xs text-fg-secondary sm:inline">· {playerLabel}</span>
					{/if}
				</a>

				<div class="flex items-center gap-1.5">
					<span
						class={cn(
							'inline-flex items-center rounded px-1.5 py-0.5 font-mono text-xs leading-tight',
							locationUpper === 'WAN'
								? 'bg-primary-soft font-semibold text-primary-text'
								: 'bg-elevated font-medium text-fg-secondary'
						)}
					>
						{locationUpper}
					</span>
					{#if stream.technical.bandwidthKbps}
						<span
							class={cn(
								'font-mono text-xs font-semibold tabular-nums',
								locationUpper === 'WAN' ? 'text-primary-text' : 'text-fg-primary'
							)}
						>
							{formatBandwidthKbps(stream.technical.bandwidthKbps)}
						</span>
					{/if}
				</div>
			</div>

			<div class="flex flex-wrap items-center gap-x-2.5 gap-y-1">
				<StatusBadge tone={decision.tone}>{decision.label}</StatusBadge>
				{#if videoChain || audioChain || stream.technical.throttled || stream.technical.transcodeSpeed}
					<div class="flex flex-wrap items-center gap-x-1.5 gap-y-0.5 font-mono text-xs text-fg-secondary">
						{#if videoChain}
							<span>{videoChain}</span>
						{/if}
						{#if videoChain && audioChain}
							<span aria-hidden="true" class="text-fg-muted">·</span>
						{/if}
						{#if audioChain}
							<span>{audioChain}</span>
						{/if}
						{#if (videoChain || audioChain) && (stream.technical.throttled || stream.technical.transcodeSpeed)}
							<span aria-hidden="true" class="text-fg-muted">·</span>
						{/if}
						{#if stream.technical.throttled || stream.technical.transcodeSpeed}
							<span
								class={cn(
									'font-medium tabular-nums',
									stream.technical.throttled ? 'text-warning' : 'text-cyan-hi'
								)}
							>
								{stream.technical.throttled ? 'THROTTLED' : 'SPEED'}
								{#if stream.technical.transcodeSpeed}
									· {stream.technical.transcodeSpeed.toFixed(1)}x
								{/if}
							</span>
						{/if}
					</div>
				{/if}
			</div>
		</div>
	</div>

	<!-- Progress + Transcode Buffer Bar -->
	<div class="flex flex-col gap-1.5">
		<div class="relative h-1.5 w-full overflow-hidden rounded-full bg-subtle">
			{#if bufferPct !== null}
				<div
					class="absolute inset-y-0 left-0 rounded-full bg-cyan/45 transition-[width] duration-500 ease-[var(--ease-out-quart)]"
					style:width={`${bufferPct}%`}
				></div>
			{/if}
			<div
				class={cn(
					'absolute inset-y-0 left-0 rounded-full transition-[width,background-color] duration-500 ease-[var(--ease-out-quart)]',
					isPaused || stale ? 'bg-fg-muted' : 'stream-progress-live bg-primary'
				)}
				style:width={`${progressPct}%`}
			></div>
		</div>
		<div class="flex flex-wrap items-center justify-between gap-2">
			<div class="flex flex-wrap items-center gap-x-3 gap-y-1 font-mono text-xs tabular-nums">
				<span class="text-fg-secondary">
					{formatClockMs(stream.viewOffsetMs)} / {formatClockMs(stream.media.durationMs)}
				</span>
				<span class="text-fg-muted">
					{Math.round(progressPct)}%
					{#if remainingMin > 0}
						· {remainingMin}m left
					{/if}
				</span>
			</div>
			{#if authStore.isAdmin && onTerminate}
				<Button
					variant="destructive"
					size="sm"
					disabled={terminating}
					onclick={() => onTerminate(stream)}
					title={`Terminate stream for ${displayUser}`}
				>
					<OctagonX class="h-3.5 w-3.5" />
					{terminating ? 'Terminating…' : 'Terminate'}
				</Button>
			{/if}
		</div>
	</div>
</article>
