<script lang="ts">
	import ArrowDown from '@lucide/svelte/icons/arrow-down';
	import { Popover } from 'bits-ui';
	import type {
		AnalyticsMetricPreference,
		ClientBreakdownItemDto,
		ClientStatsResponse
	} from '$api/types';
	import Button from '$components/ui/Button.svelte';
	import SegmentedControl, { type SegmentOption } from '$components/ui/SegmentedControl.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import SegmentedBar, { type ShareSegment } from './SegmentedBar.svelte';
	import { smoothResize } from '$lib/actions/smoothResize';
	import { createPointerAxisAnchor, type PopoverAnchorTarget } from '$lib/popoverAnchor';
	import { MOBILE_VIEWPORT_QUERY, useMediaQuery } from '$lib/viewport';
	import { cn, formatCount, formatDurationSec, formatStatPercent, statBarWidth } from '$lib/utils';

	export type ClientBreakdownDrilldown = {
		name: string;
		range?: ClientStatsResponse['range'];
		fromMs?: number | null;
	};

	type Props = {
		clientStats: ClientStatsResponse | null;
		metric?: AnalyticsMetricPreference;
		loading?: boolean;
		refreshing?: boolean;
		error?: string | null;
		onRetry?: () => void;
		onInspectPlayer?: (target: ClientBreakdownDrilldown) => void;
		onInspectPlatform?: (target: ClientBreakdownDrilldown) => void;
	};

	let {
		clientStats,
		metric = 'plays',
		loading = false,
		refreshing = false,
		error = null,
		onRetry,
		onInspectPlayer,
		onInspectPlatform
	}: Props = $props();

	type BreakdownTab = 'players' | 'platforms' | 'codecs';

	/** A labeled run of rows inside a card; percentages are relative to the list they sit in. */
	type ItemList = {
		label?: string;
		items: ClientBreakdownItemDto[];
	};

	type SectionGroup = {
		id: BreakdownTab;
		tabLabel: string;
		title: string;
		subtitle?: string;
		lists: ItemList[];
		total: number;
		unit: [string, string];
		/** Draws each list as one stacked bar instead of a bar per row. */
		stacked?: boolean;
		emptyLabel: string;
	};

	const MAX_ROWS = 5;
	const CODEC_COLORS = ['bg-chart-1', 'bg-chart-2', 'bg-chart-3', 'bg-chart-4'];
	// Gray reads as "the rest" rather than as one more codec.
	const REMAINING_COLOR = 'bg-fg-muted';

	const isMobile = useMediaQuery(MOBILE_VIEWPORT_QUERY);
	let activeTab = $state<BreakdownTab>('players');
	let animateTabPanel = $state(false);
	let openRow = $state<{ groupId: BreakdownTab; item: ClientBreakdownItemDto } | null>(null);
	let rowAnchor = $state<PopoverAnchorTarget | null>(null);
	let rowTriggerEl: HTMLElement | null = null;
	let refocusAnchor: HTMLElement | null = null;

	$effect(() => {
		void clientStats;
		void activeTab;
		openRow = null;
		rowAnchor = null;
		rowTriggerEl = null;
	});

	function toggleRowPopover(
		groupId: BreakdownTab,
		item: ClientBreakdownItemDto,
		anchorEl: HTMLElement,
		event: MouseEvent
	) {
		if (openRow?.groupId === groupId && openRow.item.name === item.name) {
			openRow = null;
			rowAnchor = null;
			rowTriggerEl = null;
			return;
		}
		openRow = { groupId, item };
		rowAnchor = createPointerAxisAnchor(anchorEl, event);
		rowTriggerEl = anchorEl;
	}

	function formatGroupCount(group: Pick<SectionGroup, 'stacked' | 'total' | 'unit'>): string {
		if (!group.stacked && group.total > MAX_ROWS) {
			return `Top ${MAX_ROWS} of ${group.total} ${group.unit[1]}`;
		}
		return formatCount(group.total, group.unit[0], group.unit[1]);
	}

	function inspectOpenRow() {
		if (!openRow) return;
		const { groupId, item } = openRow;
		openRow = null;
		rowAnchor = null;
		rowTriggerEl = null;
		const payload: ClientBreakdownDrilldown = {
			name: item.name,
			...(clientStats?.range ? { range: clientStats.range } : {}),
			...(clientStats?.fromMs != null ? { fromMs: clientStats.fromMs } : {})
		};
		if (groupId === 'players') {
			onInspectPlayer?.(payload);
		} else if (groupId === 'platforms') {
			onInspectPlatform?.(payload);
		}
	}

	const canInspectOpenRow = $derived(
		Boolean(
			openRow &&
				((openRow.groupId === 'players' && onInspectPlayer) ||
					(openRow.groupId === 'platforms' && onInspectPlatform))
		)
	);

	function singleList(items: ClientBreakdownItemDto[]): Pick<SectionGroup, 'lists' | 'total'> {
		return { lists: [{ items: items.slice(0, MAX_ROWS) }], total: items.length };
	}

	function itemSummary(item: Pick<ClientBreakdownItemDto, 'playCount' | 'watchDurationSec'>): string {
		return `${formatCount(item.playCount, 'play', 'plays')} · ${formatDurationSec(item.watchDurationSec)}`;
	}

	function codecSegments(items: ClientBreakdownItemDto[]): ShareSegment[] {
		const segments: ShareSegment[] = items.slice(0, CODEC_COLORS.length).map((item, idx) => ({
			name: item.name,
			percent: item.percent,
			colorClass: CODEC_COLORS[idx],
			title: itemSummary(item)
		}));
		const remaining = items.slice(CODEC_COLORS.length);
		if (remaining.length === 0) return segments;

		const sum = {
			name: remaining.length === 1 ? remaining[0].name : 'Other',
			playCount: remaining.reduce((total, item) => total + item.playCount, 0),
			watchDurationSec: remaining.reduce((total, item) => total + item.watchDurationSec, 0),
			percent: remaining.reduce((total, item) => total + item.percent, 0)
		};
		return [
			...segments,
			{
				name: sum.name,
				percent: sum.percent,
				colorClass: REMAINING_COLOR,
				title: itemSummary(sum),
				items:
					remaining.length > 1
						? remaining.map((item) => ({
								name: item.name,
								summary: `${formatCount(item.playCount, 'play', 'plays')} · ${formatStatPercent(item.percent, 0)}`
							}))
						: undefined
			}
		];
	}

	const groups = $derived.by<SectionGroup[]>(() => {
		const videoCodecs = clientStats?.videoCodecs ?? [];
		const audioCodecs = clientStats?.audioCodecs ?? [];
		return [
			{
				id: 'players',
				tabLabel: 'Players',
				title: 'Top Players & Apps',
				...singleList(clientStats?.players ?? []),
				unit: ['player', 'players'],
				emptyLabel: 'No plays in this range'
			},
			{
				id: 'platforms',
				tabLabel: 'Platforms',
				title: 'Platforms & OS',
				...singleList(clientStats?.platforms ?? []),
				unit: ['platform', 'platforms'],
				emptyLabel: 'No plays in this range'
			},
			{
				id: 'codecs',
				tabLabel: 'Codecs',
				title: 'Video & Audio Codecs',
				lists: [
					{ label: 'Video', items: videoCodecs },
					{ label: 'Audio', items: audioCodecs }
				].filter((list) => list.items.length > 0),
				total: videoCodecs.length + audioCodecs.length,
				unit: ['codec', 'codecs'],
				stacked: true,
				emptyLabel: 'No plays in this range'
			}
		];
	});

	const tabOptions = $derived<SegmentOption<BreakdownTab>[]>(
		groups.map((g) => ({ value: g.id, label: g.tabLabel }))
	);
	const activeGroup = $derived(groups.find((g) => g.id === activeTab) ?? groups[0]);
</script>

{#snippet groupBody(group: SectionGroup)}
	{#if loading && !clientStats}
		<div role="status" aria-busy="true" class="flex flex-col gap-3 py-1">
			<span class="sr-only">Loading breakdown…</span>
			{#if group.stacked}
				<div class="flex flex-col gap-2.5">
					<Skeleton class="h-3 w-24" />
					<Skeleton rounded="full" class="h-2.5 w-full" />
					<div class="flex flex-wrap gap-2">
						<Skeleton tone="muted" rounded="full" class="h-4 w-20" />
						<Skeleton tone="muted" rounded="full" class="h-4 w-16" />
						<Skeleton tone="muted" rounded="full" class="h-4 w-14" />
					</div>
				</div>
				<div class="flex flex-col gap-2.5 border-t border-border pt-3">
					<Skeleton class="h-3 w-20" />
					<Skeleton rounded="full" class="h-2.5 w-full" />
					<div class="flex flex-wrap gap-2">
						<Skeleton tone="muted" rounded="full" class="h-4 w-18" />
						<Skeleton tone="muted" rounded="full" class="h-4 w-16" />
					</div>
				</div>
			{:else}
				{#each [78, 56, 38, 24] as barPct, idx (idx)}
					<div class="flex flex-col gap-1.5">
						<div class="flex items-center justify-between gap-2">
							<Skeleton class="h-3.5 w-28" />
							<Skeleton tone="muted" class="h-3.5 w-14" />
						</div>
						<Skeleton rounded="full" class="h-1.5" style={`width: ${barPct}%`} />
					</div>
				{/each}
			{/if}
		</div>
	{:else if group.lists.every((list) => list.items.length === 0)}
		<p class="rounded-lg bg-elevated/50 px-3 py-6 text-center text-xs text-fg-muted">
			{group.emptyLabel}
		</p>
	{:else}
		<div class="flex flex-col gap-3">
			{#each group.lists as list, listIdx (list.label ?? listIdx)}
				<div
					class={listIdx > 0
						? 'flex flex-col gap-2.5 border-t border-border pt-3'
						: 'flex flex-col gap-2.5'}
					role={list.label ? 'group' : undefined}
					aria-label={list.label}
				>
					{#if list.label}
						<p class="font-heading text-xs font-semibold text-fg-muted">
							{list.label}
						</p>
					{/if}
					{#if group.stacked}
						<SegmentedBar segments={codecSegments(list.items)} monoLabels />
					{:else}
						<div class="flex flex-col gap-1">
							{#each list.items as item, idx (item.name)}
								{@const isOpen = openRow?.groupId === group.id && openRow.item.name === item.name}
								<button
									type="button"
									aria-expanded={isOpen}
									aria-haspopup="dialog"
									onclick={(e) => toggleRowPopover(group.id, item, e.currentTarget, e)}
									class={cn(
										'group -mx-2 flex w-[calc(100%+1rem)] cursor-pointer flex-col gap-1 rounded-lg px-2 py-1.5 text-left transition-[background-color,transform,translate,scale] duration-150 ease-[var(--ease-out-quart)] focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring active:scale-[0.99] motion-reduce:active:scale-100',
										isOpen ? 'bg-elevated' : 'hover:bg-elevated/65'
									)}
								>
									<div class="flex w-full items-center justify-between gap-2 text-xs">
										<span class="truncate font-medium text-fg-primary transition-colors group-hover:text-accent-hi">
											{item.name}
										</span>
										<span class="shrink-0 font-mono text-xs text-fg-secondary tabular-nums">
											{metric === 'duration' ? formatDurationSec(item.watchDurationSec) : item.playCount} · {formatStatPercent(item.percent)}
										</span>
									</div>
									<div class="h-1.5 w-full overflow-hidden rounded-full bg-subtle">
										<div
											data-breakdown-bar={item.name}
											class={cn(
												'h-full rounded-full transition-[width] duration-500 ease-[var(--ease-out-quart)] motion-reduce:transition-none',
												idx === 0 ? 'bg-accent-hi' : 'bg-accent',
												item.percent > 0 && 'min-w-0.5'
											)}
											style:width={statBarWidth(item.percent)}
										></div>
									</div>
								</button>
							{/each}
						</div>
					{/if}
				</div>
			{/each}
		</div>
	{/if}
{/snippet}

{#if error && !clientStats}
	<div
		use:smoothResize
		data-testid="clients-codecs-error"
		class="flex flex-col gap-3 rounded-xl border border-border bg-surface p-4 shadow-xs dark:shadow-none"
	>
		<h3 class="font-heading text-sm font-semibold text-fg-primary">Players, Platforms & Codecs</h3>
		<div
			role="alert"
			class="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-danger/50 bg-danger-soft px-3 py-2.5 text-xs text-danger"
		>
			<span>{error}</span>
			{#if onRetry}
				<Button variant="outline" size="sm" onclick={onRetry}>Retry</Button>
			{/if}
		</div>
	</div>
{:else if isMobile.current}
	<div
		use:smoothResize
		class={cn(
			'flex flex-col gap-3 rounded-xl border border-border bg-surface p-4 shadow-xs transition-opacity duration-150 motion-reduce:transition-none dark:shadow-none',
			refreshing && clientStats && 'opacity-65'
		)}
		data-testid="clients-codecs-mobile"
	>
		{#if error}
			<div
				role="alert"
				data-testid="clients-codecs-error"
				class="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-danger/50 bg-danger-soft px-3 py-2.5 text-xs text-danger"
			>
				<span>{error}</span>
				{#if onRetry}
					<Button variant="outline" size="sm" onclick={onRetry}>Retry</Button>
				{/if}
			</div>
		{/if}
		<SegmentedControl
			options={tabOptions}
			value={activeTab}
			onchange={(next) => {
				animateTabPanel = true;
				activeTab = next;
			}}
			label="Playback breakdown"
			role="tablist"
			idPrefix="breakdown"
			fullWidth
		/>

		{#key activeGroup.id}
			<div
				role="tabpanel"
				id={`breakdown-panel-${activeGroup.id}`}
				aria-labelledby={`breakdown-tab-${activeGroup.id}`}
				class={cn('flex flex-col gap-3', animateTabPanel && 'animate-panel-in')}
			>
				<div class="flex items-start justify-between gap-2">
					<div>
						<h3 class="font-heading text-sm font-semibold text-fg-primary">{activeGroup.title}</h3>
						{#if activeGroup.subtitle}
							<p class="mt-0.5 text-xs text-fg-muted">{activeGroup.subtitle}</p>
						{/if}
					</div>
					{#if loading && !clientStats}
						<Skeleton inline tone="muted" class="mt-0.5 h-3.5 w-14 shrink-0" />
					{:else}
						<span class="shrink-0 font-mono text-xs text-fg-muted tabular-nums">
							{formatGroupCount(activeGroup)}
						</span>
					{/if}
				</div>

				{@render groupBody(activeGroup)}
			</div>
		{/key}
	</div>
{:else}
	<div
		class={cn(
			'flex flex-col gap-3 transition-opacity duration-150 motion-reduce:transition-none',
			refreshing && clientStats && 'opacity-65'
		)}
	>
		{#if error}
			<div
				role="alert"
				data-testid="clients-codecs-error"
				class="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-danger/50 bg-danger-soft px-4 py-3 text-xs text-danger"
			>
				<span>{error}</span>
				{#if onRetry}
					<Button variant="outline" size="sm" onclick={onRetry}>Retry</Button>
				{/if}
			</div>
		{/if}
		<div class="grid grid-cols-1 gap-4 md:grid-cols-3">
			{#each groups as group (group.id)}
				<div
					use:smoothResize
					class="flex flex-col gap-3 rounded-xl border border-border bg-surface p-4 shadow-xs dark:shadow-none"
				>
					<div class="flex items-start justify-between gap-2">
						<div>
							<h3 class="font-heading text-sm font-semibold text-fg-primary">{group.title}</h3>
							{#if group.subtitle}
								<p class="mt-0.5 text-xs text-fg-muted">{group.subtitle}</p>
							{/if}
						</div>
						{#if loading && !clientStats}
							<Skeleton inline tone="muted" class="mt-0.5 h-3.5 w-14 shrink-0" />
						{:else}
							<span class="shrink-0 font-mono text-xs text-fg-muted tabular-nums">
								{formatGroupCount(group)}
							</span>
						{/if}
					</div>

					{@render groupBody(group)}
				</div>
			{/each}
		</div>
	</div>
{/if}

<Popover.Root
	open={openRow !== null}
	onOpenChange={(next) => {
		if (!next) {
			openRow = null;
			rowAnchor = null;
			rowTriggerEl = null;
		}
	}}
>
	<Popover.Portal>
		<Popover.Content
			customAnchor={rowAnchor}
			side="top"
			sideOffset={6}
			collisionPadding={12}
			aria-label={openRow ? `${openRow.item.name} playback breakdown` : undefined}
			onInteractOutside={(e) => {
				if (rowTriggerEl && e.target instanceof Node && rowTriggerEl.contains(e.target)) {
					e.preventDefault();
				}
			}}
			onEscapeKeydown={() => (refocusAnchor = rowTriggerEl)}
			onCloseAutoFocus={(e) => {
				e.preventDefault();
				refocusAnchor?.focus();
				refocusAnchor = null;
			}}
			class="miru-popover z-50 w-64 max-w-[calc(100vw-1.5rem)] rounded-xl border border-border-strong bg-surface p-3 text-fg-primary shadow-xl outline-none"
		>
			<Popover.Arrow class="text-border-strong" width={10} height={5} />
			{#if openRow}
				{@const item = openRow.item}
				<div class="flex flex-col gap-2 text-xs" data-testid="breakdown-row-popover">
					<div class="flex items-center justify-between gap-2 border-b border-border pb-1.5">
						<span class="truncate font-heading font-semibold text-fg-primary">{item.name}</span>
						<span class="shrink-0 font-mono font-semibold text-accent-hi tabular-nums">
							{formatStatPercent(item.percent)}
						</span>
					</div>
					<dl class="grid grid-cols-2 gap-2">
						<div>
							<dt class="text-fg-muted">Plays</dt>
							<dd class="font-mono font-semibold text-fg-primary tabular-nums">
								{item.playCount.toLocaleString()}
							</dd>
						</div>
						<div>
							<dt class="text-fg-muted">Watch time</dt>
							<dd class="font-mono font-semibold text-fg-primary tabular-nums">
								{formatDurationSec(item.watchDurationSec)}
							</dd>
						</div>
					</dl>
					{#if canInspectOpenRow}
						<div class="border-t border-border pt-2">
							<button
								type="button"
								onclick={inspectOpenRow}
								class="inline-flex min-h-6 cursor-pointer items-center gap-1 rounded-sm font-heading text-xs font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
							>
								<span>Filter in Playback Log</span>
								<ArrowDown class="h-3.5 w-3.5" aria-hidden="true" />
							</button>
						</div>
					{/if}
				</div>
			{/if}
		</Popover.Content>
	</Popover.Portal>
</Popover.Root>
