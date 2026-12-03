<script lang="ts" module>
	import type { TranscodeCauseCode } from '$api/types';

	export type PlaybackLogRangePreset = 'all' | '7d' | '30d' | '90d' | '365d' | 'custom';
	export type MediaFilter = '' | 'movie' | 'episode' | 'track' | 'clip' | 'live_tv';
	export type DecisionFilter = '' | 'direct_play' | 'direct_stream' | 'transcode' | 'audio_transcode';
	export type SortField = 'stopped_at' | 'title' | 'watched_duration' | 'completion_percent';
	export type SortDirection = 'asc' | 'desc';

	export const VIDEO_ONLY_CAUSES = new Set<TranscodeCauseCode>([
		'subtitle_burn_in',
		'hdr_tone_mapping',
		'resolution_or_bitrate',
		'video_codec'
	]);

	export const AUDIO_TRANSCODE_CAUSES = new Set<TranscodeCauseCode>([
		'audio_channels',
		'audio_codec',
		'container_remux',
		'other'
	]);

	export const ALL_CAUSE_CODES: readonly TranscodeCauseCode[] = [
		'subtitle_burn_in',
		'hdr_tone_mapping',
		'resolution_or_bitrate',
		'video_codec',
		'audio_channels',
		'audio_codec',
		'subtitle_transcode',
		'container_remux',
		'other'
	];

	export function isCauseCompatibleWithDecision(
		cause: TranscodeCauseCode,
		dec: DecisionFilter
	): boolean {
		if (dec === 'direct_play') return false;
		if (dec === 'direct_stream') return !VIDEO_ONLY_CAUSES.has(cause);
		if (dec === 'audio_transcode') return AUDIO_TRANSCODE_CAUSES.has(cause);
		return true;
	}
</script>

<script lang="ts">
	import { tick } from 'svelte';
	import { DropdownMenu } from 'bits-ui';
	import ArrowDown from '@lucide/svelte/icons/arrow-down';
	import ArrowUp from '@lucide/svelte/icons/arrow-up';
	import ArrowUpDown from '@lucide/svelte/icons/arrow-up-down';
	import Check from '@lucide/svelte/icons/check';
	import Clock from '@lucide/svelte/icons/clock';
	import Cpu from '@lucide/svelte/icons/cpu';
	import Film from '@lucide/svelte/icons/film';
	import Layers from '@lucide/svelte/icons/layers';
	import Monitor from '@lucide/svelte/icons/monitor';
	import Search from '@lucide/svelte/icons/search';
	import SlidersHorizontal from '@lucide/svelte/icons/sliders-horizontal';
	import Smartphone from '@lucide/svelte/icons/smartphone';
	import User from '@lucide/svelte/icons/user';
	import X from '@lucide/svelte/icons/x';
	import type { UserSummaryDto } from '$api/types';
	import Button from '$components/ui/Button.svelte';
	import DatePicker from '$components/ui/DatePicker.svelte';
	import Select, { type SelectOption } from '$components/ui/Select.svelte';
	import FilterFacetPill from './FilterFacetPill.svelte';
	import { searchShortcut } from '$lib/actions/searchShortcut';
	import { useMediaQuery } from '$lib/viewport';
	import { cn, formatTranscodeCauseLabel } from '$lib/utils';

	type FacetKey = 'user' | 'mediaType' | 'decision' | 'transcodeCause' | 'player' | 'platform';

	const MEDIA_TYPE_OPTIONS: ReadonlyArray<SelectOption<Exclude<MediaFilter, ''>>> = [
		{ value: 'movie', label: 'Movies' },
		{ value: 'episode', label: 'Episodes' },
		{ value: 'track', label: 'Music' },
		{ value: 'live_tv', label: 'Live TV' }
	];

	const DECISION_OPTIONS: ReadonlyArray<SelectOption<Exclude<DecisionFilter, ''>>> = [
		{ value: 'direct_play', label: 'Direct Play' },
		{ value: 'direct_stream', label: 'Direct Stream' },
		{ value: 'transcode', label: 'Transcode' },
		{ value: 'audio_transcode', label: 'Audio Transcode' }
	];

	const SORT_OPTIONS: ReadonlyArray<SelectOption<SortField>> = [
		{ value: 'stopped_at', label: 'Sort: When' },
		{ value: 'title', label: 'Sort: Media' },
		{ value: 'watched_duration', label: 'Sort: Duration' },
		{ value: 'completion_percent', label: 'Sort: Done' }
	];

	const COMPACT_RANGE_LABELS: Record<PlaybackLogRangePreset, string> = {
		all: 'All',
		'7d': '7d',
		'30d': '30d',
		'90d': '90d',
		'365d': '1y',
		custom: 'Custom'
	};

	const COMPACT_SORT_LABELS: Record<SortField, string> = {
		stopped_at: 'When',
		title: 'Media',
		watched_duration: 'Duration',
		completion_percent: 'Done'
	};

	type Props = {
		searchInput: string;
		onSearchInput: (val: string) => void;
		onClearSearch: () => void;
		rangePreset: PlaybackLogRangePreset;
		customWindowLabel: string | null;
		onRangeChange: (preset: Exclude<PlaybackLogRangePreset, 'custom'>) => void;
		onClearTimeWindow: () => void;
		showUserFilter: boolean;
		users: ReadonlyArray<UserSummaryDto>;
		userId: string;
		onUserChange: (next: string) => void;
		mediaType: MediaFilter;
		onMediaTypeChange: (next: MediaFilter) => void;
		decision: DecisionFilter;
		onDecisionChange: (next: DecisionFilter) => void;
		transcodeCause: TranscodeCauseCode | null;
		onTranscodeCauseChange: (next: TranscodeCauseCode | null) => void;
		availablePlayers: ReadonlyArray<string>;
		playerFilter: string | null;
		onPlayerChange: (next: string | null) => void;
		availablePlatforms: ReadonlyArray<string>;
		platformFilter: string | null;
		onPlatformChange: (next: string | null) => void;
		jumpDate: string;
		maxJumpDate: string;
		jumpingToDate: boolean;
		onJumpDateOpen: () => void;
		onJumpDateChange: (next: string) => void;
		sortBy: SortField;
		sortDir: SortDirection;
		onSortChange: (field: SortField) => void;
		canClearFilters: boolean;
		onClearFilters: () => void;
	};

	let {
		searchInput,
		onSearchInput,
		onClearSearch,
		rangePreset,
		customWindowLabel,
		onRangeChange,
		onClearTimeWindow,
		showUserFilter,
		users,
		userId,
		onUserChange,
		mediaType,
		onMediaTypeChange,
		decision,
		onDecisionChange,
		transcodeCause,
		onTranscodeCauseChange,
		availablePlayers,
		playerFilter,
		onPlayerChange,
		availablePlatforms,
		platformFilter,
		onPlatformChange,
		jumpDate,
		maxJumpDate,
		jumpingToDate,
		onJumpDateOpen,
		onJumpDateChange,
		sortBy,
		sortDir,
		onSortChange,
		canClearFilters,
		onClearFilters
	}: Props = $props();

	let menuOpen = $state(false);
	let pendingFacet = $state<FacetKey | null>(null);
	let openFacet = $state<FacetKey | null>(null);
	let suppressMenuCloseFocus = false;
	const isNarrow = useMediaQuery('(max-width: 639px)');

	const rangeOptions = $derived<ReadonlyArray<SelectOption<PlaybackLogRangePreset>>>([
		{ value: 'all', label: 'All time' },
		{ value: '7d', label: 'Last 7d' },
		{ value: '30d', label: 'Last 30d' },
		{ value: '90d', label: 'Last 90d' },
		{ value: '365d', label: 'Last 365d' },
		...(rangePreset === 'custom' ? [{ value: 'custom' as const, label: 'Custom window' }] : [])
	]);

	const userOptions = $derived.by<ReadonlyArray<SelectOption<string>>>(() => {
		const list = users.map((u) => ({
			value: u.id,
			label: u.displayName || u.username
		}));
		if (userId && !list.some((opt) => opt.value === userId)) {
			return [{ value: userId, label: userId }, ...list];
		}
		return list;
	});

	const causeOptions = $derived<ReadonlyArray<SelectOption<TranscodeCauseCode>>>(
		ALL_CAUSE_CODES.filter((code) => isCauseCompatibleWithDecision(code, decision)).map((code) => ({
			value: code,
			label: formatTranscodeCauseLabel(code)
		}))
	);

	function buildDistinctTextOptions(
		values: ReadonlyArray<string>,
		current: string | null
	): ReadonlyArray<SelectOption<string>> {
		const seen = new Set<string>();
		const out: SelectOption<string>[] = [];
		const add = (raw: string | null | undefined) => {
			const trimmed = raw?.trim();
			if (!trimmed) return;
			const key = trimmed.toLowerCase();
			if (seen.has(key)) return;
			seen.add(key);
			out.push({ value: trimmed, label: trimmed });
		};
		if (current) add(current);
		for (const item of values) add(item);
		return out;
	}

	const playerOptions = $derived(buildDistinctTextOptions(availablePlayers, playerFilter));
	const platformOptions = $derived(buildDistinctTextOptions(availablePlatforms, platformFilter));

	const activeFacetCount = $derived(
		(showUserFilter && userId ? 1 : 0) +
			(mediaType ? 1 : 0) +
			(decision ? 1 : 0) +
			(transcodeCause ? 1 : 0) +
			(playerFilter ? 1 : 0) +
			(platformFilter ? 1 : 0)
	);

	const hasCustomWindowChip = $derived(rangePreset === 'custom' && Boolean(customWindowLabel));
	const hasFacetRow = $derived(
		hasCustomWindowChip || activeFacetCount > 0 || pendingFacet !== null
	);

	function isFacetActive(key: FacetKey): boolean {
		switch (key) {
			case 'user':
				return Boolean(userId);
			case 'mediaType':
				return Boolean(mediaType);
			case 'decision':
				return Boolean(decision);
			case 'transcodeCause':
				return Boolean(transcodeCause);
			case 'player':
				return Boolean(playerFilter);
			case 'platform':
				return Boolean(platformFilter);
		}
	}

	async function activateFacet(key: FacetKey) {
		if (key === 'transcodeCause' && decision === 'direct_play') {
			onDecisionChange('');
		}
		suppressMenuCloseFocus = true;
		menuOpen = false;
		if (!isFacetActive(key)) {
			pendingFacet = key;
		}
		await tick();
		openFacet = key;
	}

	function handleFacetOpenChange(key: FacetKey, nextOpen: boolean) {
		if (nextOpen) {
			openFacet = key;
			return;
		}
		if (openFacet === key) {
			openFacet = null;
		}
		if (pendingFacet === key && !isFacetActive(key)) {
			pendingFacet = null;
		}
	}

	function removeFacet(key: FacetKey) {
		if (openFacet === key) openFacet = null;
		if (pendingFacet === key) pendingFacet = null;
		switch (key) {
			case 'user':
				onUserChange('');
				break;
			case 'mediaType':
				onMediaTypeChange('');
				break;
			case 'decision':
				onDecisionChange('');
				break;
			case 'transcodeCause':
				onTranscodeCauseChange(null);
				break;
			case 'player':
				onPlayerChange(null);
				break;
			case 'platform':
				onPlatformChange(null);
				break;
		}
	}

	function handleClearAll() {
		pendingFacet = null;
		openFacet = null;
		onClearFilters();
	}
</script>

<div class="flex flex-col gap-2.5">
	<!-- Primary Bar: Search, Range, + Filter, Jump to date, Clear -->
	<div class="flex flex-col gap-2.5 lg:flex-row lg:flex-wrap lg:items-center">
		<div class="relative min-w-[13rem] flex-1">
			<Search
				class="pointer-events-none absolute left-3 top-1/2 h-4 w-4 -translate-y-1/2 text-fg-muted"
				aria-hidden="true"
			/>
			<input
				type="search"
				use:searchShortcut
				value={searchInput}
				oninput={(e) => onSearchInput(e.currentTarget.value)}
				placeholder="Search title, show, artist…"
				aria-label="Search playback history"
				aria-keyshortcuts="/"
				title="Press / to focus search"
				class={cn(
					'h-9 w-full rounded-lg border border-input-border bg-surface pl-9 text-sm text-fg-primary placeholder:text-fg-muted focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring [&::-webkit-search-cancel-button]:hidden',
					searchInput ? 'pr-9' : 'pr-3 sm:pr-10'
				)}
			/>
			{#if searchInput}
				<button
					type="button"
					onclick={onClearSearch}
					aria-label="Clear search"
					title="Clear search"
					class="absolute right-1 top-1/2 inline-flex h-7 w-7 -translate-y-1/2 cursor-pointer items-center justify-center rounded-md text-fg-muted transition-colors hover:bg-elevated hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring"
				>
					<X class="h-3.5 w-3.5" aria-hidden="true" />
				</button>
			{:else}
				<kbd
					aria-hidden="true"
					class="pointer-events-none absolute right-2.5 top-1/2 hidden -translate-y-1/2 items-center justify-center rounded border border-border-strong bg-elevated px-1.5 py-0.5 font-mono text-xs leading-none text-fg-muted sm:inline-flex"
				>
					/
				</kbd>
			{/if}
		</div>

		<div class="flex flex-nowrap items-center gap-1.5 sm:flex-wrap sm:gap-2">
			<Select
				options={rangeOptions}
				value={rangePreset}
				onchange={(next) => {
					if (next === 'custom') return;
					onRangeChange(next);
				}}
				ariaLabel="Filter by time range"
				icon={isNarrow.current ? Clock : undefined}
				displayLabel={isNarrow.current ? COMPACT_RANGE_LABELS[rangePreset] : undefined}
				hideChevron={isNarrow.current}
				size="md"
				surface="surface"
				fullWidth={false}
				class={cn(
					'shrink-0 px-2 sm:px-3',
					rangePreset !== 'all' && 'border-cyan/50 bg-cyan-soft/35 hover:border-cyan/70'
				)}
			/>

			<DropdownMenu.Root bind:open={menuOpen}>
				<DropdownMenu.Trigger>
					{#snippet child({ props })}
						<button
							{...props}
							type="button"
							aria-label="Add filter"
							title="Add filter"
							data-testid="history-add-filter"
							class={cn(
								'inline-flex h-9 shrink-0 cursor-pointer items-center justify-center gap-1.5 rounded-lg border text-sm font-medium transition-[border-color,background-color] duration-150 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:gap-2 sm:px-3',
								activeFacetCount > 0 ? 'px-2' : 'w-9 sm:w-auto',
								activeFacetCount > 0
									? 'border-cyan/50 bg-cyan-soft/35 text-fg-primary hover:border-cyan/70'
									: 'border-input-border bg-surface text-fg-primary hover:border-border-strong'
							)}
						>
							<SlidersHorizontal
								class={cn(
									'h-3.5 w-3.5 shrink-0',
									activeFacetCount > 0 ? 'text-cyan-hi' : 'text-fg-muted'
								)}
								aria-hidden="true"
							/>
							<span class="hidden sm:inline">Filter</span>
							{#if activeFacetCount > 0}
								<span
									class="inline-flex h-5 min-w-5 items-center justify-center rounded bg-cyan-soft px-1 font-mono text-xs font-semibold text-cyan-hi tabular-nums"
								>
									{activeFacetCount}
								</span>
							{/if}
						</button>
					{/snippet}
				</DropdownMenu.Trigger>

				<DropdownMenu.Portal>
					<DropdownMenu.Content
						align="start"
						sideOffset={6}
						collisionPadding={12}
						loop
						onCloseAutoFocus={(e) => {
							if (suppressMenuCloseFocus) {
								e.preventDefault();
								suppressMenuCloseFocus = false;
							}
						}}
						class="miru-popover z-[60] min-w-52 rounded-xl border border-border-strong bg-surface p-1 text-fg-primary shadow-xl outline-none"
					>
						{#if showUserFilter}
							<DropdownMenu.Item
								onSelect={() => void activateFacet('user')}
								class="flex w-full cursor-pointer select-none items-center justify-between gap-2 rounded-lg px-2.5 py-2 text-left text-xs font-medium text-fg-primary outline-none transition-colors data-[highlighted]:bg-elevated"
							>
								<span class="flex items-center gap-2">
									<User class="h-3.5 w-3.5 shrink-0 text-fg-muted" aria-hidden="true" />
									<span>User</span>
								</span>
								{#if userId}
									<Check class="h-3.5 w-3.5 shrink-0 text-cyan-hi" aria-hidden="true" />
								{/if}
							</DropdownMenu.Item>
						{/if}

						<DropdownMenu.Item
							onSelect={() => void activateFacet('mediaType')}
							class="flex w-full cursor-pointer select-none items-center justify-between gap-2 rounded-lg px-2.5 py-2 text-left text-xs font-medium text-fg-primary outline-none transition-colors data-[highlighted]:bg-elevated"
						>
							<span class="flex items-center gap-2">
								<Film class="h-3.5 w-3.5 shrink-0 text-fg-muted" aria-hidden="true" />
								<span>Media Type</span>
							</span>
							{#if mediaType}
								<Check class="h-3.5 w-3.5 shrink-0 text-cyan-hi" aria-hidden="true" />
							{/if}
						</DropdownMenu.Item>

						<DropdownMenu.Item
							onSelect={() => void activateFacet('decision')}
							class="flex w-full cursor-pointer select-none items-center justify-between gap-2 rounded-lg px-2.5 py-2 text-left text-xs font-medium text-fg-primary outline-none transition-colors data-[highlighted]:bg-elevated"
						>
							<span class="flex items-center gap-2">
								<Layers class="h-3.5 w-3.5 shrink-0 text-fg-muted" aria-hidden="true" />
								<span>Stream Decision</span>
							</span>
							{#if decision}
								<Check class="h-3.5 w-3.5 shrink-0 text-cyan-hi" aria-hidden="true" />
							{/if}
						</DropdownMenu.Item>

						<DropdownMenu.Separator class="my-1 h-px bg-border" />

						<DropdownMenu.Item
							onSelect={() => void activateFacet('transcodeCause')}
							class="flex w-full cursor-pointer select-none items-center justify-between gap-2 rounded-lg px-2.5 py-2 text-left text-xs font-medium text-fg-primary outline-none transition-colors data-[highlighted]:bg-elevated"
						>
							<span class="flex items-center gap-2">
								<Cpu class="h-3.5 w-3.5 shrink-0 text-fg-muted" aria-hidden="true" />
								<span>Transcode Cause</span>
							</span>
							{#if transcodeCause}
								<Check class="h-3.5 w-3.5 shrink-0 text-cyan-hi" aria-hidden="true" />
							{/if}
						</DropdownMenu.Item>

						<DropdownMenu.Item
							onSelect={() => void activateFacet('player')}
							class="flex w-full cursor-pointer select-none items-center justify-between gap-2 rounded-lg px-2.5 py-2 text-left text-xs font-medium text-fg-primary outline-none transition-colors data-[highlighted]:bg-elevated"
						>
							<span class="flex items-center gap-2">
								<Monitor class="h-3.5 w-3.5 shrink-0 text-fg-muted" aria-hidden="true" />
								<span>Player</span>
							</span>
							{#if playerFilter}
								<Check class="h-3.5 w-3.5 shrink-0 text-cyan-hi" aria-hidden="true" />
							{/if}
						</DropdownMenu.Item>

						<DropdownMenu.Item
							onSelect={() => void activateFacet('platform')}
							class="flex w-full cursor-pointer select-none items-center justify-between gap-2 rounded-lg px-2.5 py-2 text-left text-xs font-medium text-fg-primary outline-none transition-colors data-[highlighted]:bg-elevated"
						>
							<span class="flex items-center gap-2">
								<Smartphone class="h-3.5 w-3.5 shrink-0 text-fg-muted" aria-hidden="true" />
								<span>Platform</span>
							</span>
							{#if platformFilter}
								<Check class="h-3.5 w-3.5 shrink-0 text-cyan-hi" aria-hidden="true" />
							{/if}
						</DropdownMenu.Item>
					</DropdownMenu.Content>
				</DropdownMenu.Portal>
			</DropdownMenu.Root>

			<span aria-hidden="true" class="hidden h-5 w-px bg-border sm:block"></span>

			<div class="flex shrink-0 items-center gap-1.5">
				<label
					for="history-jump-date"
					class="hidden whitespace-nowrap text-xs font-medium text-fg-muted sm:inline"
				>
					Jump to date
				</label>
				<DatePicker
					id="history-jump-date"
					ariaLabel="Jump to date"
					value={jumpDate}
					max={maxJumpDate}
					today={maxJumpDate}
					busy={jumpingToDate}
					compact={isNarrow.current}
					onopen={onJumpDateOpen}
					onchange={onJumpDateChange}
				/>
			</div>

			<!-- The compact cards below xl have no column headers to sort by -->
			<div class="flex min-w-0 flex-1 items-center gap-1.5 sm:flex-none sm:gap-2 xl:hidden">
				<Select
					options={SORT_OPTIONS}
					value={sortBy}
					onchange={(next) => onSortChange(next)}
					ariaLabel="Sort by"
					icon={isNarrow.current ? ArrowUpDown : undefined}
					displayLabel={isNarrow.current ? COMPACT_SORT_LABELS[sortBy] : undefined}
					hideChevron={isNarrow.current}
					size="md"
					surface="surface"
					fullWidth={isNarrow.current}
					class="min-w-0 flex-1 justify-center px-2 sm:flex-none sm:justify-between sm:px-3"
				/>
				<Button
					variant="outline"
					size="icon"
					class="shrink-0"
					onclick={() => onSortChange(sortBy)}
					aria-label={sortDir === 'desc'
						? 'Sorted descending, switch to ascending'
						: 'Sorted ascending, switch to descending'}
				>
					{#if sortDir === 'desc'}
						<ArrowDown class="h-3.5 w-3.5" />
					{:else}
						<ArrowUp class="h-3.5 w-3.5" />
					{/if}
				</Button>
			</div>

			{#if canClearFilters}
				<Button
					variant="ghost"
					size="md"
					class="w-9 shrink-0 px-0 sm:w-auto sm:px-3"
					onclick={handleClearAll}
					aria-label="Clear filters"
					title="Clear the search and all filters"
				>
					<X class="h-3.5 w-3.5" />
					<span class="hidden sm:inline">Clear filters</span>
				</Button>
			{/if}
		</div>
	</div>

	<!-- Interactive Facet Row: only rendered when >= 1 facet or custom time window is active -->
	{#if hasFacetRow}
		<div
			class="flex flex-wrap items-center gap-2 rounded-lg bg-elevated/55 px-3 py-2"
			aria-label="Active playback log filters"
			data-testid="history-active-filters"
		>
			{#if hasCustomWindowChip && customWindowLabel}
				<span
					class="inline-flex h-8 items-center rounded-md border border-cyan/35 bg-cyan-soft/70 text-xs"
					data-testid="history-time-window"
				>
					<span class="shrink-0 select-none pl-2.5 pr-2 font-medium text-fg-secondary">Stopped</span>
					<span aria-hidden="true" class="h-3.5 w-px shrink-0 bg-cyan/25"></span>
					<span class="px-2 font-mono font-semibold text-cyan-hi tabular-nums">
						{customWindowLabel}
					</span>
					<span aria-hidden="true" class="h-3.5 w-px shrink-0 bg-cyan/25"></span>
					<button
						type="button"
						onclick={onClearTimeWindow}
						aria-label="Remove the time filter"
						class="inline-flex h-full w-7 shrink-0 cursor-pointer items-center justify-center rounded-r-[5px] text-cyan-hi/80 transition-colors hover:bg-cyan/20 hover:text-cyan-hi focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-focus-ring"
					>
						<X class="h-3 w-3" aria-hidden="true" />
					</button>
				</span>
			{/if}

			{#if showUserFilter && (userId || pendingFacet === 'user')}
				<FilterFacetPill
					label="User"
					value={userId}
					options={userOptions}
					onchange={(next) => {
						pendingFacet = null;
						onUserChange(next);
					}}
					onremove={() => removeFacet('user')}
					open={openFacet === 'user'}
					onOpenChange={(nextOpen) => handleFacetOpenChange('user', nextOpen)}
					ariaLabel="Filter by user"
					removeLabel="Remove user filter"
					placeholder="Select user…"
					emptyMessage="No users found"
					testid="history-user-facet"
				/>
			{/if}

			{#if mediaType || pendingFacet === 'mediaType'}
				<FilterFacetPill
					label="Type"
					value={mediaType}
					options={MEDIA_TYPE_OPTIONS}
					onchange={(next) => {
						pendingFacet = null;
						onMediaTypeChange(next);
					}}
					onremove={() => removeFacet('mediaType')}
					open={openFacet === 'mediaType'}
					onOpenChange={(nextOpen) => handleFacetOpenChange('mediaType', nextOpen)}
					ariaLabel="Filter by media type"
					removeLabel="Remove media type filter"
					placeholder="Select type…"
					testid="history-media-type-facet"
				/>
			{/if}

			{#if decision || pendingFacet === 'decision'}
				<FilterFacetPill
					label="Decision"
					value={decision}
					options={DECISION_OPTIONS}
					onchange={(next) => {
						pendingFacet = null;
						onDecisionChange(next);
					}}
					onremove={() => removeFacet('decision')}
					open={openFacet === 'decision'}
					onOpenChange={(nextOpen) => handleFacetOpenChange('decision', nextOpen)}
					ariaLabel="Filter by stream decision"
					removeLabel="Remove stream decision filter"
					placeholder="Select decision…"
					testid="history-decision-facet"
				/>
			{/if}

			{#if transcodeCause || pendingFacet === 'transcodeCause'}
				<FilterFacetPill
					label="Cause"
					value={transcodeCause ?? ''}
					options={causeOptions}
					onchange={(next) => {
						pendingFacet = null;
						onTranscodeCauseChange(next ? (next as TranscodeCauseCode) : null);
					}}
					onremove={() => removeFacet('transcodeCause')}
					open={openFacet === 'transcodeCause'}
					onOpenChange={(nextOpen) => handleFacetOpenChange('transcodeCause', nextOpen)}
					ariaLabel="Filter by transcode cause"
					removeLabel="Remove transcode cause filter"
					placeholder="Select cause…"
					testid="history-transcode-cause-facet"
				/>
			{/if}

			{#if playerFilter || pendingFacet === 'player'}
				<FilterFacetPill
					label="Player"
					value={playerFilter ?? ''}
					options={playerOptions}
					onchange={(next) => {
						pendingFacet = null;
						onPlayerChange(next || null);
					}}
					onremove={() => removeFacet('player')}
					open={openFacet === 'player'}
					onOpenChange={(nextOpen) => handleFacetOpenChange('player', nextOpen)}
					ariaLabel="Filter by player"
					removeLabel="Remove player filter"
					placeholder="Select player…"
					emptyMessage="No players recorded"
					testid="history-player-facet"
				/>
			{/if}

			{#if platformFilter || pendingFacet === 'platform'}
				<FilterFacetPill
					label="Platform"
					value={platformFilter ?? ''}
					options={platformOptions}
					onchange={(next) => {
						pendingFacet = null;
						onPlatformChange(next || null);
					}}
					onremove={() => removeFacet('platform')}
					open={openFacet === 'platform'}
					onOpenChange={(nextOpen) => handleFacetOpenChange('platform', nextOpen)}
					ariaLabel="Filter by platform"
					removeLabel="Remove platform filter"
					placeholder="Select platform…"
					emptyMessage="No platforms recorded"
					testid="history-platform-facet"
				/>
			{/if}
		</div>
	{/if}
</div>
