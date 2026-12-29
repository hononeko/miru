<script lang="ts">
	import ChevronRight from '@lucide/svelte/icons/chevron-right';
	import Film from '@lucide/svelte/icons/film';
	import Inbox from '@lucide/svelte/icons/inbox';
	import RotateCw from '@lucide/svelte/icons/rotate-cw';
	import Tv from '@lucide/svelte/icons/tv';
	import type {
		PersonalRequestFunnelResponse,
		PersonalWaitingRequestDto
	} from '$api/types';
	import Button from '$components/ui/Button.svelte';
	import ModeCrossfade from '$components/ui/ModeCrossfade.svelte';
	import SegmentedControl, { type SegmentOption } from '$components/ui/SegmentedControl.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import ProxiedImage from '$components/miru/ProxiedImage.svelte';
	import ServerBadge from '$components/miru/ServerBadge.svelte';
	import { smoothResize } from '$lib/actions/smoothResize';
	import {
		formatFunnelDuration,
		formatFunnelPercent,
		formatFunnelRangeLabel
	} from '$lib/requestFunnel';
	import { formatDateTime, formatRelativeTime } from '$lib/format/datetime';
	import { cn } from '$lib/utils';
	import { clock } from '$stores/clock.svelte';
	import { preferencesStore } from '$stores/preferences.svelte';
	import { serversStore } from '$stores/servers.svelte';

	export type PersonalRequestRange = '90d' | '365d' | 'all';

	type Props = {
		data: PersonalRequestFunnelResponse;
		range: PersonalRequestRange;
		expanded?: boolean;
		refreshing?: boolean;
		error?: string | null;
		onRangeChange: (next: PersonalRequestRange) => void;
		onToggleExpanded?: () => void;
		onSelectItem: (item: PersonalWaitingRequestDto, anchorEl: HTMLElement | null) => void;
		onRetry?: () => void;
	};

	let {
		data,
		range,
		expanded = false,
		refreshing = false,
		error = null,
		onRangeChange,
		onToggleExpanded,
		onSelectItem,
		onRetry
	}: Props = $props();

	const RANGE_OPTIONS: ReadonlyArray<SegmentOption<PersonalRequestRange>> = [
		{ value: '90d', label: '90d' },
		{ value: '365d', label: '365d' },
		{ value: 'all', label: 'All' }
	];

	const DAY_MS = 86_400_000;

	const needsRelativeTick = $derived(
		preferencesStore.prefs.relativeTimestamps !== false &&
			data.waitingToWatch.some((item) => Date.now() - item.availableAtMs < DAY_MS)
	);

	$effect(() => {
		if (!needsRelativeTick) return;
		return clock.use();
	});

	const nowMs = $derived(needsRelativeTick ? clock.now : Date.now());

	const emptyRangeMessage = $derived.by(() => {
		if (range === '90d') return 'No requests in the last 90 days.';
		if (range === '365d') return 'No requests in the last 365 days.';
		return 'No requests in this timeframe.';
	});

	function formatAvailabilityLabel(availableAtMs: number): string {
		const formatted = formatRelativeTime(availableAtMs, nowMs, preferencesStore.prefs);
		return `Available ${formatted}`;
	}

	function formatFullAvailabilityTitle(availableAtMs: number): string {
		return `Available ${formatDateTime(availableAtMs, { ...preferencesStore.prefs, relativeTimestamps: false })}`;
	}

	const bodyMode = $derived<'empty' | 'stats'>(data.requestedCount === 0 ? 'empty' : 'stats');
</script>

<section
	aria-labelledby="profile-requests-heading"
	use:smoothResize
	class="flex min-w-0 flex-col gap-4 rounded-xl border border-border bg-surface p-4 shadow-xs sm:p-5 dark:shadow-none"
>
	<div class="flex flex-wrap items-center justify-between gap-x-3 gap-y-2.5">
		<div class="flex min-w-0 flex-1 basis-[200px] items-center gap-3.5">
			<span
				class="flex h-10 w-10 shrink-0 items-center justify-center rounded-lg bg-accent-soft text-accent-hi"
			>
				<Inbox aria-hidden="true" class="h-4.5 w-4.5" />
			</span>
			<div class="flex min-w-0 flex-col gap-0.5">
				<h2
					id="profile-requests-heading"
					class="font-heading text-base font-semibold text-fg-primary"
				>
					Your Requests
				</h2>
				<p class="text-xs text-fg-secondary">
					Track your requested movies and shows
				</p>
			</div>
		</div>

		<SegmentedControl
			options={RANGE_OPTIONS}
			value={range}
			onchange={onRangeChange}
			label="Request timeframe"
			mono
		/>
	</div>

	{#if error}
		<div
			role="alert"
			class="flex flex-wrap items-center justify-between gap-2.5 rounded-lg border border-danger/40 bg-danger-soft px-3.5 py-2.5 text-xs text-danger"
		>
			<span>
				{error}{#if data.range !== range}{' '}Showing previous {formatFunnelRangeLabel(data.range).toLowerCase()} results.{/if}
			</span>
			{#if onRetry}
				<Button
					variant="secondary"
					size="sm"
					onclick={onRetry}
					class="bg-surface hover:bg-surface/85"
				>
					<RotateCw class="h-3.5 w-3.5" aria-hidden="true" />
					Retry
				</Button>
			{/if}
		</div>
	{/if}

	<div
		aria-busy={refreshing ? 'true' : undefined}
		class={cn(
			'flex min-w-0 flex-col gap-4 transition-opacity duration-150 motion-reduce:transition-none',
			refreshing && 'opacity-70'
		)}
	>
		<span class="sr-only" role="status" aria-live="polite">
			{refreshing ? 'Updating requests…' : ''}
		</span>
		<ModeCrossfade mode={bodyMode} innerClass="flex min-w-0 flex-col gap-4">
			{#if bodyMode === 'empty'}
						<div
							class="flex flex-wrap items-center justify-between gap-3 rounded-lg bg-elevated px-3.5 py-3"
						>
							<p class="text-xs text-fg-secondary">{emptyRangeMessage}</p>
							{#if range !== 'all'}
								<Button
									variant="secondary"
									size="sm"
									onclick={() => onRangeChange('all')}
									class="bg-surface hover:bg-surface/85"
								>
									Show all time
								</Button>
							{/if}
						</div>
					{:else}
			<div class="grid grid-cols-2 gap-2.5 lg:grid-cols-4">
				<div class="flex min-w-0 flex-col gap-1 rounded-lg bg-elevated px-3.5 py-3">
					<span class="font-heading text-xs font-semibold text-fg-secondary">Requested</span>
					<span class="font-mono text-xl font-bold tracking-tight text-fg-primary tabular-nums sm:text-2xl">
						{data.requestedCount.toLocaleString('en-US')}
					</span>
					{#if data.pendingCount > 0}
						<span class="text-xs text-fg-secondary">
							<span class="font-mono font-medium tabular-nums">{data.pendingCount.toLocaleString('en-US')}</span> pending
						</span>
					{:else if data.requestedCount > 0 && data.availableCount === data.requestedCount}
						<span class="text-xs text-fg-secondary">All available</span>
					{/if}
				</div>

				<div class="flex min-w-0 flex-col gap-1 rounded-lg bg-elevated px-3.5 py-3">
					<span class="font-heading text-xs font-semibold text-fg-secondary">Available</span>
					<span class="font-mono text-xl font-bold tracking-tight text-fg-primary tabular-nums sm:text-2xl">
						{data.availableCount.toLocaleString('en-US')}
					</span>
					<span class="text-xs text-fg-secondary">
						{#if data.availableRatePercent != null}
							<span class="font-mono font-medium tabular-nums">{formatFunnelPercent(data.availableRatePercent)}</span> of requested
						{:else}
							None available yet
						{/if}
					</span>
				</div>

				<div class="flex min-w-0 flex-col gap-1 rounded-lg bg-elevated px-3.5 py-3">
					<span class="font-heading text-xs font-semibold text-fg-secondary">Watched by you</span>
					<div class="flex flex-wrap items-baseline gap-x-2 gap-y-0.5">
						<span class="font-mono text-xl font-bold tracking-tight text-fg-primary tabular-nums sm:text-2xl">
							{data.watchedByYouCount.toLocaleString('en-US')}
						</span>
						{#if data.watchedByYouRatePercent != null}
							<span class="text-xs text-fg-secondary">
								<span class="font-mono font-semibold tabular-nums">{formatFunnelPercent(data.watchedByYouRatePercent)}</span> of available
							</span>
						{/if}
					</div>
					{#if data.watchedByYouCount > 0}
						<span class="text-xs text-fg-secondary">
							<span class="font-mono font-medium tabular-nums">{data.completedByYouCount.toLocaleString('en-US')}</span> completed
						</span>
					{:else if data.availableCount > 0 && data.unwatchedAvailableCount > 0}
						<span class="text-xs text-fg-secondary">
							<span class="font-mono font-medium tabular-nums">{data.unwatchedAvailableCount.toLocaleString('en-US')}</span> waiting
						</span>
					{:else if data.availableCount === 0}
						<span class="text-xs text-fg-secondary">Awaiting availability</span>
					{/if}
				</div>

				<div class="flex min-w-0 flex-col gap-1 rounded-lg bg-elevated px-3.5 py-3">
					<span class="font-heading text-xs font-semibold text-fg-secondary">Median wait</span>
					<span
						class={cn(
							'font-mono text-xl font-bold tracking-tight tabular-nums [word-spacing:-0.25em] sm:text-2xl',
							data.medianTimeToFirstPlaySec != null ? 'text-fg-primary' : 'text-fg-muted'
						)}
					>
						{formatFunnelDuration(data.medianTimeToFirstPlaySec)}
					</span>
					<span class="text-xs text-fg-secondary">
						Available to first play
					</span>
				</div>
			</div>

			{#if data.waitingToWatch.length > 0}
				<div class="flex min-w-0 flex-col gap-2.5 border-t border-border/70 pt-3.5">
					<div class="flex flex-wrap items-center justify-between gap-2">
						<div class="flex items-baseline gap-2">
							<h3 class="font-heading text-xs font-semibold text-fg-primary">
								Waiting to watch
							</h3>
							<span class="font-mono text-xs font-medium text-fg-secondary tabular-nums">
								{data.waitingToWatchTotalCount.toLocaleString('en-US')}
							</span>
						</div>
						<div class="flex flex-wrap items-center gap-2">
							{#if data.waitingToWatchTotalCount > data.waitingToWatch.length}
								<span class="text-xs text-fg-secondary">
									Showing {data.waitingToWatch.length} most recent
								</span>
							{/if}
							{#if onToggleExpanded && data.waitingToWatchTotalCount > 5}
								<Button
									type="button"
									variant="ghost"
									size="sm"
									aria-expanded={expanded}
									disabled={refreshing}
									onclick={onToggleExpanded}
								>
									{expanded
										? 'Show fewer'
										: `Show all (${data.waitingToWatchTotalCount.toLocaleString('en-US')})`}
								</Button>
							{/if}
						</div>
					</div>

					<ul class="flex min-w-0 flex-col gap-1.5">
						{#each data.waitingToWatch as item (item.id ?? item.requestId)}
							<li class="min-w-0">
								<button
									type="button"
									onclick={(e) => onSelectItem(item, e.currentTarget)}
									class="group flex min-h-[56px] w-full cursor-pointer items-center gap-3 rounded-xl bg-elevated p-2 text-left transition-[background-color,transform,translate,scale] duration-150 ease-[var(--ease-out-quart)] hover:bg-subtle/70 active:scale-[0.99] focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:active:scale-100 [-webkit-tap-highlight-color:transparent]"
								>
									{#if item.thumbUrl}
										<span aria-hidden="true" class="shrink-0">
											<ProxiedImage
												src={item.thumbUrl}
												serverId={item.serverId}
												alt=""
												fallbackLabel={item.title}
												width={32}
												height={48}
												aspect="poster"
												sizes="32px"
												class="h-12 w-8 shrink-0 rounded-sm"
											/>
										</span>
									{:else}
										<span
											aria-hidden="true"
											class="flex h-12 w-8 shrink-0 items-center justify-center rounded-sm bg-surface text-fg-muted"
										>
											{#if item.mediaType === 'tv'}
												<Tv class="h-4 w-4" />
											{:else}
												<Film class="h-4 w-4" />
											{/if}
										</span>
									{/if}

									<div class="flex min-w-0 flex-1 flex-col gap-0.5">
										<div class="flex min-w-0 items-center gap-2">
											<span class="truncate font-heading text-sm font-semibold text-fg-primary">
												{item.title}
											</span>
											{#if item.year != null}
												<span class="shrink-0 font-mono text-xs text-fg-secondary tabular-nums">
													{item.year}
												</span>
											{/if}
											{#if item.is4k}
												<Tag tone="neutral" mono class="shrink-0 px-1.5 py-0.5">4K</Tag>
											{/if}
										</div>
										<div class="flex min-w-0 flex-wrap items-center justify-between gap-x-2 gap-y-1 text-xs text-fg-secondary">
											<span class="inline-flex min-w-0 items-center gap-1.5">
												<span>{item.mediaType === 'tv' ? 'TV Show' : 'Movie'}</span>
												{#if item.sourceName}
													<Tag tone="neutral" class="shrink-0 px-1.5 py-0.5">{item.sourceName}</Tag>
												{/if}
												{#if serversStore.hasMultipleServers && item.serverId}
													<ServerBadge serverId={item.serverId} compact class="bg-surface" />
												{/if}
											</span>
											<time
												datetime={new Date(item.availableAtMs).toISOString()}
												title={formatFullAvailabilityTitle(item.availableAtMs)}
												class="shrink-0 tabular-nums"
											>
												{formatAvailabilityLabel(item.availableAtMs)}
											</time>
										</div>
									</div>

									<ChevronRight
										aria-hidden="true"
										class="h-4 w-4 shrink-0 text-fg-muted transition-[color,transform,translate,scale] duration-150 ease-[var(--ease-out-quart)] group-hover:translate-x-0.5 group-hover:text-fg-primary motion-reduce:transition-none motion-reduce:group-hover:translate-x-0"
									/>
								</button>
							</li>
						{/each}
					</ul>
				</div>
			{/if}
			{/if}
		</ModeCrossfade>
	</div>
</section>
