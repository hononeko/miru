<script lang="ts">
	import type {
		AnalyticsMetricPreference,
		ClientBreakdownItemDto,
		ClientStatsResponse
	} from '$api/types';
	import SegmentedControl, { type SegmentOption } from '$components/ui/SegmentedControl.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import SegmentedBar, { type ShareSegment } from './SegmentedBar.svelte';
	import { MOBILE_VIEWPORT_QUERY, useMediaQuery } from '$lib/viewport';
	import { formatCount, formatDurationSec, formatStatPercent, statBarWidth } from '$lib/utils';

	type Props = {
		clientStats: ClientStatsResponse | null;
		metric?: AnalyticsMetricPreference;
		loading?: boolean;
	};

	let { clientStats, metric = 'plays', loading = false }: Props = $props();

	type BreakdownTab = 'players' | 'platforms' | 'codecs' | 'reasons';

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

	function singleList(items: ClientBreakdownItemDto[]): Pick<SectionGroup, 'lists' | 'total'> {
		return { lists: [{ items: items.slice(0, MAX_ROWS) }], total: items.length };
	}

	function itemTitle(item: ClientBreakdownItemDto, name = item.name): string {
		return `${name}: ${formatCount(item.playCount, 'play', 'plays')} (${formatDurationSec(item.watchDurationSec)})`;
	}

	function codecSegments(items: ClientBreakdownItemDto[]): ShareSegment[] {
		const segments = items.slice(0, CODEC_COLORS.length).map((item, idx) => ({
			name: item.name,
			percent: item.percent,
			colorClass: CODEC_COLORS[idx],
			title: itemTitle(item)
		}));
		const remaining = items.slice(CODEC_COLORS.length);
		if (remaining.length === 0) return segments;

		const sum = {
			name: remaining.length === 1 ? remaining[0].name : 'Other',
			playCount: remaining.reduce((total, item) => total + item.playCount, 0),
			watchDurationSec: remaining.reduce((total, item) => total + item.watchDurationSec, 0),
			percent: remaining.reduce((total, item) => total + item.percent, 0)
		};
		const names = remaining.map((item) => item.name).join(', ');
		return [
			...segments,
			{ name: sum.name, percent: sum.percent, colorClass: REMAINING_COLOR, title: itemTitle(sum, names) }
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
				emptyLabel: 'No plays in this range'
			},
			{
				id: 'platforms',
				tabLabel: 'Platforms',
				title: 'Platforms & OS',
				...singleList(clientStats?.platforms ?? []),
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
				stacked: true,
				emptyLabel: 'No plays in this range'
			},
			{
				id: 'reasons',
				tabLabel: 'Reasons',
				title: 'Transcode & Direct Stream Reasons',
				subtitle: clientStats
					? formatCount(clientStats.transcodeOrRemuxPlays, 'non-Direct-Play session', 'non-Direct-Play sessions')
					: undefined,
				...singleList(clientStats?.transcodeReasons ?? []),
				emptyLabel: '100% Direct Play — no transcodes or Direct Streams'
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
		<p class="py-6 text-center text-xs text-fg-muted">Loading breakdown…</p>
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
						<SegmentedBar segments={codecSegments(list.items)} />
					{:else}
						{#each list.items as item, idx (item.name)}
							<div class="flex flex-col gap-1">
								<div class="flex items-center justify-between gap-2 text-xs">
									<span class="truncate font-medium text-fg-primary" title={item.name}>
										{item.name}
									</span>
									<span class="shrink-0 font-mono text-xs text-fg-secondary tabular-nums">
										{metric === 'duration' ? formatDurationSec(item.watchDurationSec) : item.playCount} · {formatStatPercent(item.percent)}
									</span>
								</div>
								<div class="h-1.5 w-full overflow-hidden rounded-full bg-subtle">
									<div
										class={`h-full rounded-full transition-[width] duration-500 ease-[var(--ease-out-quart)] ${idx === 0 ? 'bg-cyan' : 'bg-cyan/55'} ${item.percent > 0 ? 'min-w-0.5' : ''}`}
										style:width={statBarWidth(item.percent)}
										title={itemTitle(item)}
									></div>
								</div>
							</div>
						{/each}
					{/if}
				</div>
			{/each}
		</div>
	{/if}
{/snippet}

{#if isMobile.current}
	<div
		class="flex flex-col gap-3 rounded-xl border border-border bg-surface p-4 shadow-xs dark:shadow-none"
		data-testid="clients-codecs-mobile"
	>
		<SegmentedControl
			options={tabOptions}
			value={activeTab}
			onchange={(next) => (activeTab = next)}
			label="Playback breakdown"
			role="tablist"
			idPrefix="breakdown"
			fullWidth
		/>

		<div
			role="tabpanel"
			id={`breakdown-panel-${activeGroup.id}`}
			aria-labelledby={`breakdown-tab-${activeGroup.id}`}
			class="flex flex-col gap-3"
		>
			<div class="flex items-start justify-between gap-2">
				<div>
					<h3 class="font-heading text-sm font-semibold text-fg-primary">{activeGroup.title}</h3>
					{#if activeGroup.subtitle}
						<p class="mt-0.5 text-xs text-fg-muted">{activeGroup.subtitle}</p>
					{/if}
				</div>
				<Tag tone="neutral" mono>{activeGroup.total}</Tag>
			</div>

			{@render groupBody(activeGroup)}
		</div>
	</div>
{:else}
	<div class="grid grid-cols-1 gap-4 md:grid-cols-2">
		{#each groups as group (group.id)}
			<div class="flex flex-col gap-3 rounded-xl border border-border bg-surface p-4 shadow-xs dark:shadow-none">
				<div class="flex items-start justify-between gap-2">
					<div>
						<h3 class="font-heading text-sm font-semibold text-fg-primary">{group.title}</h3>
						{#if group.subtitle}
							<p class="mt-0.5 text-xs text-fg-muted">{group.subtitle}</p>
						{/if}
					</div>
					<Tag tone="neutral" mono>{group.total}</Tag>
				</div>

				{@render groupBody(group)}
			</div>
		{/each}
	</div>
{/if}
