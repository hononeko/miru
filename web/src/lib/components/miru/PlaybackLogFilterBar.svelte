<script lang="ts" module>
	import type { TranscodeCauseCode } from '$api/types';
	import type { DecisionValue, MediaTypeValue } from '$lib/historySearchShorthand';

	export type PlaybackLogRangePreset = 'all' | '7d' | '30d' | '90d' | '365d' | 'custom';
	export type MediaFilter = '' | MediaTypeValue;
	export type DecisionFilter = '' | DecisionValue;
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

	export function isCauseCompatibleWithDecisions(
		cause: TranscodeCauseCode,
		decisions: ReadonlyArray<DecisionValue>
	): boolean {
		if (decisions.length === 0) return true;
		return decisions.some((dec) => isCauseCompatibleWithDecision(cause, dec));
	}
</script>

<script lang="ts">
	import { onDestroy, tick } from 'svelte';
	import DropdownMenu, { type DropdownMenuItemConfig } from '$components/ui/DropdownMenu.svelte';
	import Popover from '$components/ui/Popover.svelte';
	import ArrowDown from '@lucide/svelte/icons/arrow-down';
	import ArrowUp from '@lucide/svelte/icons/arrow-up';
	import ArrowUpDown from '@lucide/svelte/icons/arrow-up-down';
	import CircleHelp from '@lucide/svelte/icons/circle-help';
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
	import type { UnrecognizedSearchToken } from '$lib/historySearchShorthand';
	import Button from '$components/ui/Button.svelte';
	import DatePicker from '$components/ui/DatePicker.svelte';
	import Select, { type SelectOption } from '$components/ui/Select.svelte';
	import FilterFacetPill from './FilterFacetPill.svelte';
	import PlaybackLogQuickFilters, {
		isDecisionsCoveredByQuickFilters,
		isMediaTypesCoveredByQuickFilters,
		toggleQuickDecision,
		toggleQuickMediaType,
		toggleQuickRange,
		type QuickDecisionValue,
		type QuickRangePreset
	} from './PlaybackLogQuickFilters.svelte';
	import { searchShortcut } from '$lib/actions/searchShortcut';
	import { easeInQuad, modalBanner, prefersReducedMotion } from '$lib/motion';
	import { capabilitiesStore } from '$stores/capabilities.svelte';
	import { preferencesStore } from '$stores/preferences.svelte';
	import { useMediaQuery } from '$lib/viewport';
	import { formatIsoDateInTimeZone, zonedDateBoundsMs } from '$lib/format/datetime';
	import { formatTranscodeCauseLabel } from '$lib/format/streams';
	import { cn } from '$lib/utils';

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
		{ value: 'hw_transcode', label: 'HW Transcode' },
		{ value: 'sw_transcode', label: 'SW Transcode' },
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
		onSearchCommit: () => void;
		onClearSearch: () => void;
		rangePreset: PlaybackLogRangePreset;
		fromIso?: string | null;
		toIso?: string | null;
		customWindowLabel: string | null;
		onRangeChange: (preset: Exclude<PlaybackLogRangePreset, 'custom'>) => void;
		onCustomRangeApply?: (window: { from: string | null; to: string | null }) => void;
		onClearTimeWindow: () => void;
		showUserFilter: boolean;
		users: ReadonlyArray<UserSummaryDto>;
		userIds: ReadonlyArray<string>;
		onUsersChange: (next: string[]) => void;
		mediaTypes: ReadonlyArray<MediaTypeValue>;
		onMediaTypesChange: (next: MediaTypeValue[]) => void;
		decisions: ReadonlyArray<DecisionValue>;
		onDecisionsChange: (next: DecisionValue[]) => void;
		transcodeCauses: ReadonlyArray<TranscodeCauseCode>;
		onTranscodeCausesChange: (next: TranscodeCauseCode[]) => void;
		availablePlayers: ReadonlyArray<string>;
		playerFilters: ReadonlyArray<string>;
		onPlayersChange: (next: string[]) => void;
		availablePlatforms: ReadonlyArray<string>;
		platformFilters: ReadonlyArray<string>;
		onPlatformsChange: (next: string[]) => void;
		jumpDate: string;
		maxJumpDate: string;
		jumpingToDate: boolean;
		jumpInvalid?: boolean;
		jumpDescribedBy?: string;
		onJumpDateOpen: () => void;
		onJumpDateChange: (next: string) => void;
		sortBy: SortField;
		sortDir: SortDirection;
		onSortChange: (field: SortField) => void;
		canClearFilters: boolean;
		onClearFilters: () => void;
		unrecognizedSearchTokens?: ReadonlyArray<UnrecognizedSearchToken>;
		suppressTokenHintBanner?: boolean;
	};

	let {
		searchInput,
		onSearchInput,
		onSearchCommit,
		onClearSearch,
		rangePreset,
		fromIso = null,
		toIso = null,
		customWindowLabel,
		onRangeChange,
		onCustomRangeApply,
		onClearTimeWindow,
		showUserFilter,
		users,
		userIds,
		onUsersChange,
		mediaTypes,
		onMediaTypesChange,
		decisions,
		onDecisionsChange,
		transcodeCauses,
		onTranscodeCausesChange,
		availablePlayers,
		playerFilters,
		onPlayersChange,
		availablePlatforms,
		platformFilters,
		onPlatformsChange,
		jumpDate,
		maxJumpDate,
		jumpingToDate,
		jumpInvalid = false,
		jumpDescribedBy,
		onJumpDateOpen,
		onJumpDateChange,
		sortBy,
		sortDir,
		onSortChange,
		canClearFilters,
		onClearFilters,
		unrecognizedSearchTokens = [],
		suppressTokenHintBanner = false
	}: Props = $props();

	let menuOpen = $state(false);
	let addFilterTriggerEl = $state<HTMLButtonElement | null>(null);
	let searchInputEl = $state<HTMLInputElement | null>(null);
	let helpOpen = $state(false);
	let helpTriggerEl = $state<HTMLButtonElement | null>(null);
	let customRangeOpen = $state(false);
	let customStartDate = $state('');
	let customEndDate = $state('');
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
		{ value: 'custom', label: rangePreset === 'custom' ? 'Custom range' : 'Custom range…' }
	]);

	function openCustomRangeEditor() {
		const tz = preferencesStore.prefs.timeZone;
		customStartDate = fromIso ? formatIsoDateInTimeZone(Date.parse(fromIso), tz) : '';
		customEndDate = toIso ? formatIsoDateInTimeZone(Date.parse(toIso), tz) : '';
		customRangeOpen = true;
	}

	function applyCustomRange() {
		const startTrimmed = customStartDate.trim();
		const endTrimmed = customEndDate.trim();
		if (!startTrimmed && !endTrimmed) return;
		const tz = preferencesStore.prefs.timeZone;
		const startBounds = startTrimmed ? zonedDateBoundsMs(startTrimmed, tz) : null;
		const endBounds = endTrimmed ? zonedDateBoundsMs(endTrimmed, tz) : null;
		const nextFrom = startBounds ? new Date(startBounds.startOfDayMs).toISOString() : null;
		const nextTo = endBounds ? new Date(endBounds.endOfDayMs).toISOString() : null;
		if (!nextFrom && !nextTo) return;
		customRangeOpen = false;
		onCustomRangeApply?.({ from: nextFrom, to: nextTo });
	}

	const userOptions = $derived.by<ReadonlyArray<SelectOption<string>>>(() => {
		const list = users.map((u) => ({
			value: u.id,
			label: u.displayName || u.username
		}));
		const knownIds = new Set(list.map((opt) => opt.value));
		const extra = userIds
			.filter((id) => id && !knownIds.has(id))
			.map((id) => ({ value: id, label: id }));
		return extra.length > 0 ? [...extra, ...list] : list;
	});

	const mediaTypeOptions = $derived<ReadonlyArray<SelectOption<Exclude<MediaFilter, ''>>>>(
		MEDIA_TYPE_OPTIONS.filter(
			(opt) =>
				(opt.value !== 'live_tv' ||
					capabilitiesStore.liveTvEnabled ||
					mediaTypes.includes('live_tv')) &&
				(opt.value !== 'track' ||
					capabilitiesStore.musicEnabled ||
					mediaTypes.includes('track'))
		)
	);

	const hasOnlyDirectPlay = $derived(
		decisions.length > 0 && decisions.every((d) => d === 'direct_play')
	);

	const causeOptions = $derived<ReadonlyArray<SelectOption<TranscodeCauseCode>>>(
		(hasOnlyDirectPlay
			? ALL_CAUSE_CODES
			: ALL_CAUSE_CODES.filter((code) => isCauseCompatibleWithDecisions(code, decisions))
		).map((code) => ({
			value: code,
			label: formatTranscodeCauseLabel(code)
		}))
	);

	function buildDistinctTextOptions(
		values: ReadonlyArray<string>,
		current: ReadonlyArray<string>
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
		for (const item of current) add(item);
		for (const item of values) add(item);
		return out;
	}

	const playerOptions = $derived(buildDistinctTextOptions(availablePlayers, playerFilters));
	const platformOptions = $derived(buildDistinctTextOptions(availablePlatforms, platformFilters));

	const mediaTypesCoveredByQuick = $derived(
		isMediaTypesCoveredByQuickFilters(mediaTypes, {
			musicEnabled: capabilitiesStore.musicEnabled,
			liveTvEnabled: capabilitiesStore.liveTvEnabled
		})
	);
	const decisionsCoveredByQuick = $derived(
		isDecisionsCoveredByQuickFilters(decisions, transcodeCauses.length)
	);

	// Count only non-quick facets on the "+ Filter" button badge so toggling quick chips
	// does not create split-brain accounting with the menu trigger.
	const activeFacetCount = $derived(
		(showUserFilter && userIds.length > 0 ? 1 : 0) +
			(mediaTypes.length > 0 && !mediaTypesCoveredByQuick ? 1 : 0) +
			(decisions.length > 0 && !decisionsCoveredByQuick ? 1 : 0) +
			(transcodeCauses.length > 0 ? 1 : 0) +
			(playerFilters.length > 0 ? 1 : 0) +
			(platformFilters.length > 0 ? 1 : 0)
	);

	const showMediaTypeFacet = $derived(
		pendingFacet === 'mediaType' ||
			openFacet === 'mediaType' ||
			(mediaTypes.length > 0 && !mediaTypesCoveredByQuick)
	);
	const showDecisionFacet = $derived(
		pendingFacet === 'decision' ||
			openFacet === 'decision' ||
			(decisions.length > 0 && !decisionsCoveredByQuick)
	);

	const hasCustomWindowChip = $derived(rangePreset === 'custom' && Boolean(customWindowLabel));
	const hasFacetRow = $derived(
		hasCustomWindowChip ||
			(showUserFilter && (userIds.length > 0 || pendingFacet === 'user' || openFacet === 'user')) ||
			showMediaTypeFacet ||
			showDecisionFacet ||
			transcodeCauses.length > 0 ||
			pendingFacet === 'transcodeCause' ||
			openFacet === 'transcodeCause' ||
			playerFilters.length > 0 ||
			pendingFacet === 'player' ||
			openFacet === 'player' ||
			platformFilters.length > 0 ||
			pendingFacet === 'platform' ||
			openFacet === 'platform'
	);
	const showActiveFiltersRow = $derived(hasFacetRow);
	const displayedRangeValue = $derived<PlaybackLogRangePreset>(
		customRangeOpen ? 'custom' : rangePreset
	);

	function isFacetActive(key: FacetKey): boolean {
		switch (key) {
			case 'user':
				return userIds.length > 0;
			case 'mediaType':
				return mediaTypes.length > 0;
			case 'decision':
				return decisions.length > 0;
			case 'transcodeCause':
				return transcodeCauses.length > 0;
			case 'player':
				return playerFilters.length > 0;
			case 'platform':
				return platformFilters.length > 0;
		}
	}

	function isFacetRendered(key: FacetKey): boolean {
		switch (key) {
			case 'mediaType':
				return showMediaTypeFacet;
			case 'decision':
				return showDecisionFacet;
			default:
				return isFacetActive(key);
		}
	}

	function handleQuickMediaTypeToggle(value: MediaTypeValue) {
		onMediaTypesChange(toggleQuickMediaType(mediaTypes, value));
	}

	function handleQuickDecisionToggle(value: QuickDecisionValue) {
		onDecisionsChange(toggleQuickDecision(decisions, value));
	}

	function handleQuickRangeToggle(preset: QuickRangePreset) {
		customRangeOpen = false;
		onRangeChange(toggleQuickRange(rangePreset, preset));
	}

	const FACET_BAR_ENTER_MS = 180;
	const FACET_BAR_EXIT_MS = 150;
	let pendingOpenFacet: FacetKey | null = null;
	let pendingOpenTimer: ReturnType<typeof setTimeout> | null = null;

	function clearPendingFacetOpen() {
		pendingOpenFacet = null;
		if (pendingOpenTimer !== null) {
			clearTimeout(pendingOpenTimer);
			pendingOpenTimer = null;
		}
	}

	function flushPendingFacetOpen() {
		const next = pendingOpenFacet;
		clearPendingFacetOpen();
		if (next && (pendingFacet === next || isFacetRendered(next))) {
			openFacet = next;
		}
	}

	onDestroy(() => {
		clearPendingFacetOpen();
	});

	async function activateFacet(key: FacetKey) {
		const barWasHidden = !showActiveFiltersRow;
		clearPendingFacetOpen();
		suppressMenuCloseFocus = true;
		menuOpen = false;
		if (!isFacetRendered(key)) {
			pendingFacet = key;
		}
		await tick();
		if (barWasHidden && !prefersReducedMotion()) {
			pendingOpenFacet = key;
			pendingOpenTimer = setTimeout(() => {
				flushPendingFacetOpen();
			}, FACET_BAR_ENTER_MS + 30);
		} else {
			openFacet = key;
		}
	}

	function insertSearchExample(token: string) {
		helpOpen = false;
		const trimmed = searchInput.trim();
		const next = trimmed ? `${trimmed} ${token}` : token;
		onSearchInput(next);
		void tick().then(() => {
			searchInputEl?.focus({ preventScroll: true });
		});
	}

	function applyTokenSuggestion(badToken: string, replacement: string) {
		const escaped = badToken.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
		const next = searchInput.replace(new RegExp(escaped), replacement.trim());
		onSearchInput(`${next.trim()} `);
		onSearchCommit();
	}

	function handleFacetOpenChange(key: FacetKey, nextOpen: boolean) {
		if (nextOpen) {
			openFacet = key;
			return;
		}
		if (openFacet === key) {
			openFacet = null;
		}
		if (pendingFacet === key) {
			const willCollapse =
				!isFacetActive(key) ||
				(key === 'mediaType' && mediaTypesCoveredByQuick) ||
				(key === 'decision' && decisionsCoveredByQuick);
			queueMicrotask(() => {
				if (openFacet === key || pendingFacet !== key) return;
				pendingFacet = null;
				if (willCollapse && typeof document !== 'undefined') {
					const active = document.activeElement;
					if (!active || active === document.body || !active.isConnected) {
						addFilterTriggerEl?.focus({ preventScroll: true });
					}
				}
			});
		}
	}

	function removeFacet(key: FacetKey) {
		if (pendingOpenFacet === key) clearPendingFacetOpen();
		if (openFacet === key) openFacet = null;
		if (pendingFacet === key) pendingFacet = null;
		switch (key) {
			case 'user':
				onUsersChange([]);
				break;
			case 'mediaType':
				onMediaTypesChange([]);
				break;
			case 'decision':
				onDecisionsChange([]);
				break;
			case 'transcodeCause':
				onTranscodeCausesChange([]);
				break;
			case 'player':
				onPlayersChange([]);
				break;
			case 'platform':
				onPlatformsChange([]);
				break;
		}
	}

	function handleClearAll() {
		clearPendingFacetOpen();
		customRangeOpen = false;
		pendingFacet = null;
		openFacet = null;
		onClearFilters();
	}
</script>

<div class="flex flex-col">
	<!-- Primary Bar: Search, Range, + Filter, Jump to date, Clear -->
	<div class="flex flex-col gap-2.5 lg:flex-row lg:flex-wrap lg:items-center">
		<div class="relative min-w-[13rem] flex-1">
			<Search
				class="pointer-events-none absolute left-3 top-1/2 h-4 w-4 -translate-y-1/2 text-fg-muted"
				aria-hidden="true"
			/>
			<input
				bind:this={searchInputEl}
				type="search"
				use:searchShortcut
				value={searchInput}
				oninput={(e) => {
					const input = e.currentTarget;
					onSearchInput(input.value);
					if (input.value !== searchInput) {
						input.value = searchInput;
					}
				}}
				onkeydown={(e) => {
					if (e.key === 'Enter') {
						e.preventDefault();
						const input = e.currentTarget;
						onSearchCommit();
						if (input.value !== searchInput) {
							input.value = searchInput;
						}
					}
				}}
				placeholder={isNarrow.current
					? 'Search title, show, artist…'
					: 'Search title, show, artist… or decision:sw'}
				aria-label="Search playback history"
				aria-keyshortcuts="/"
				class={cn(
					'h-11 w-full rounded-lg border border-input-border bg-surface pl-9 text-sm text-fg-primary placeholder:text-fg-muted focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring sm:h-9 [&::-webkit-search-cancel-button]:hidden',
					searchInput ? 'pr-24 sm:pr-16' : 'pr-12 sm:pr-16'
				)}
			/>
			<div class="absolute right-0 top-1/2 flex -translate-y-1/2 items-center gap-0.5 sm:right-1">
				{#if searchInput}
					<button
						type="button"
						onclick={onClearSearch}
						aria-label="Clear search"
						title="Clear search"
						class="inline-flex h-11 w-11 cursor-pointer items-center justify-center rounded-md text-fg-muted transition-colors hover:bg-elevated hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring sm:h-7 sm:w-7"
					>
						<X class="h-3.5 w-3.5" aria-hidden="true" />
					</button>
				{:else}
					<kbd
						aria-hidden="true"
						class="pointer-events-none mr-1 hidden items-center justify-center rounded border border-border-strong bg-elevated px-1.5 py-0.5 font-mono text-xs leading-none text-fg-muted sm:inline-flex"
					>
						/
					</kbd>
				{/if}

				<Popover
					bind:open={helpOpen}
					align="end"
					side="bottom"
					ariaLabel="Search shorthand syntax"
					testId="history-search-help-popover"
					onCloseAutoFocus={(e) => {
						e.preventDefault();
						helpTriggerEl?.focus({ preventScroll: true });
					}}
					class="z-[60] w-96 max-w-[calc(100vw-1.5rem)] rounded-2xl text-xs"
				>
					{#snippet trigger({ props })}
						<button
							{...props}
							bind:this={helpTriggerEl}
							type="button"
							aria-label="Search shorthand syntax help"
							title="Search shorthand syntax"
							data-testid="history-search-help-trigger"
							class={cn(
								'inline-flex h-11 w-11 cursor-pointer items-center justify-center rounded-md transition-colors focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring sm:h-7 sm:w-7',
								helpOpen
									? 'bg-accent-soft text-accent-hi'
									: 'text-fg-muted hover:bg-elevated hover:text-fg-primary'
							)}
						>
							<CircleHelp class="h-3.5 w-3.5" aria-hidden="true" />
						</button>
					{/snippet}
							<div class="flex flex-col gap-2.5">
								<div class="flex items-center justify-between gap-2 border-b border-border pb-1.5">
									<span class="font-heading text-xs font-semibold text-fg-primary">
										Search Shorthand
									</span>
									<span class="font-mono text-xs text-fg-muted">key:value</span>
								</div>
								<dl class="flex flex-col gap-1.5">
									<div class="flex items-baseline justify-between gap-3">
										<dt class="shrink-0 font-mono font-semibold text-accent-hi">decision: / is:</dt>
										<dd class="text-right font-mono text-fg-secondary">
											dp, ds, hw, sw, tc, audio
										</dd>
									</div>
									<div class="flex items-baseline justify-between gap-3">
										<dt class="shrink-0 font-mono font-semibold text-accent-hi">type: / media:</dt>
										<dd class="text-right font-mono text-fg-secondary">
											movie, episode, clip{#if capabilitiesStore.musicEnabled}, track{/if}{#if capabilitiesStore.liveTvEnabled}, live_tv{/if}
										</dd>
									</div>
									<div class="flex items-baseline justify-between gap-3">
										<dt class="shrink-0 font-mono font-semibold text-accent-hi">cause:</dt>
										<dd class="text-right font-mono text-fg-secondary">
											burn_in, hdr, resolution, video, channels, audio, subtitle_transcode, remux, other
										</dd>
									</div>
									<div class="flex items-baseline justify-between gap-3">
										<dt class="shrink-0 font-mono font-semibold text-accent-hi">player:</dt>
										<dd class="text-right font-mono text-fg-secondary">
											"Apple TV", infuse, roku
										</dd>
									</div>
									<div class="flex items-baseline justify-between gap-3">
										<dt class="shrink-0 font-mono font-semibold text-accent-hi">platform:</dt>
										<dd class="text-right font-mono text-fg-secondary">
											tvos, ios, android, chrome
										</dd>
									</div>
									{#if showUserFilter}
										<div class="flex items-baseline justify-between gap-3">
											<dt class="shrink-0 font-mono font-semibold text-accent-hi">user:</dt>
											<dd class="text-right text-fg-secondary">username or display name</dd>
										</div>
									{/if}
								</dl>
								<div class="flex flex-col gap-1.5 border-t border-border pt-2">
									<span class="text-fg-muted">Try an example (click to insert):</span>
									<div class="flex flex-wrap gap-1.5">
										{#each ['is:hw,sw ', 'type:movie ', 'cause:burn_in ', 'player:"Apple TV" '] as example (example)}
											<button
												type="button"
												onclick={() => insertSearchExample(example)}
												class="inline-flex min-h-7 cursor-pointer items-center rounded-md border border-input-border bg-elevated/60 px-2 py-0.5 font-mono text-xs text-fg-primary transition-colors hover:border-accent hover:bg-accent-soft/70 hover:text-accent-hi focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring"
											>
												{example.trim()}
											</button>
										{/each}
									</div>
									<p class="text-fg-muted">
										Combine values with commas and quote spaces. Press Space or Enter to turn tokens into pills.
									</p>
								</div>
							</div>
				</Popover>
			</div>
		</div>

		<div class="flex flex-wrap items-center gap-2">
			<Select
				options={rangeOptions}
				value={displayedRangeValue}
				onchange={(next) => {
					if (next === 'custom') {
						openCustomRangeEditor();
						return;
					}
					customRangeOpen = false;
					onRangeChange(next);
				}}
				ariaLabel="Filter by time range"
				icon={isNarrow.current ? Clock : undefined}
				displayLabel={isNarrow.current ? COMPACT_RANGE_LABELS[displayedRangeValue] : undefined}
				size="md"
				surface="surface"
				fullWidth={false}
				class={cn(
					'h-11 shrink-0 px-2.5 sm:h-9 sm:px-3',
					(rangePreset !== 'all' || customRangeOpen) && 'border-accent/50 bg-accent-soft/35 hover:border-accent/70'
				)}
			/>

			<DropdownMenu
				bind:open={menuOpen}
				align="start"
				contentClass="min-w-52"
				onCloseAutoFocus={(e) => {
					if (suppressMenuCloseFocus) {
						e.preventDefault();
						suppressMenuCloseFocus = false;
					}
				}}
				items={[
					...(showUserFilter
						? [
								{
									id: 'user',
									label: 'User',
									icon: User,
									badge: userIds.length > 1 ? userIds.length : undefined,
									checked: userIds.length === 1,
									onselect: () => void activateFacet('user')
								} satisfies DropdownMenuItemConfig
							]
						: []),
					{
						id: 'mediaType',
						label: 'Media Type',
						icon: Film,
						badge: mediaTypes.length > 1 ? mediaTypes.length : undefined,
						checked: mediaTypes.length === 1,
						onselect: () => void activateFacet('mediaType')
					},
					{
						id: 'decision',
						label: 'Stream Decision',
						icon: Layers,
						badge: decisions.length > 1 ? decisions.length : undefined,
						checked: decisions.length === 1,
						onselect: () => void activateFacet('decision')
					},
					{
						id: 'transcodeCause',
						label: 'Transcode Cause',
						icon: Cpu,
						separatorBefore: true,
						badge: transcodeCauses.length > 1 ? transcodeCauses.length : undefined,
						checked: transcodeCauses.length === 1,
						onselect: () => void activateFacet('transcodeCause')
					},
					{
						id: 'player',
						label: 'Player',
						icon: Monitor,
						badge: playerFilters.length > 1 ? playerFilters.length : undefined,
						checked: playerFilters.length === 1,
						onselect: () => void activateFacet('player')
					},
					{
						id: 'platform',
						label: 'Platform',
						icon: Smartphone,
						badge: platformFilters.length > 1 ? platformFilters.length : undefined,
						checked: platformFilters.length === 1,
						onselect: () => void activateFacet('platform')
					}
				]}
			>
				{#snippet trigger({ props })}
					<button
						{...props}
						bind:this={addFilterTriggerEl}
						type="button"
						aria-label="Add filter"
						title="Add filter"
						data-testid="history-add-filter"
						class={cn(
							'inline-flex h-11 shrink-0 cursor-pointer items-center justify-center gap-1.5 rounded-lg border px-3 text-sm font-medium transition-[border-color,background-color] duration-150 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:h-9 sm:gap-2',
							activeFacetCount > 0
								? 'border-accent/50 bg-accent-soft/35 text-fg-primary hover:border-accent/70'
								: 'border-input-border bg-surface text-fg-primary hover:border-border-strong'
						)}
					>
						<SlidersHorizontal
							class={cn(
								'h-3.5 w-3.5 shrink-0',
								activeFacetCount > 0 ? 'text-accent-hi' : 'text-fg-muted'
							)}
							aria-hidden="true"
						/>
						<span>Filter</span>
						{#if activeFacetCount > 0}
							<span
								class="inline-flex h-5 min-w-5 items-center justify-center rounded bg-accent-soft px-1 font-mono text-xs font-semibold text-accent-hi tabular-nums"
							>
								{activeFacetCount}
							</span>
						{/if}
					</button>
				{/snippet}
			</DropdownMenu>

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
					invalid={jumpInvalid}
					describedBy={jumpDescribedBy}
					compact={isNarrow.current}
					compactLabel="Jump"
					onopen={onJumpDateOpen}
					onchange={onJumpDateChange}
				/>
			</div>

			<!-- The compact cards below xl have no column headers to sort by -->
			<div class="flex min-w-[10.5rem] flex-1 items-center gap-1.5 sm:min-w-0 sm:flex-none sm:gap-2 xl:hidden">
				<Select
					options={SORT_OPTIONS}
					value={sortBy}
					onchange={(next) => onSortChange(next)}
					ariaLabel="Sort by"
					icon={isNarrow.current ? ArrowUpDown : undefined}
					displayLabel={isNarrow.current ? COMPACT_SORT_LABELS[sortBy] : undefined}
					size="md"
					surface="surface"
					fullWidth={isNarrow.current}
					class="h-11 min-w-0 flex-1 px-2.5 sm:h-9 sm:flex-none sm:px-3"
				/>
				<Button
					variant="outline"
					size="icon"
					class="h-11 w-11 shrink-0 sm:h-9 sm:w-9"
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
		</div>
	</div>

	<!-- Composable Quick Filters: 1-click toggles for media types, transcode triage, and recent windows; Clear filters anchored permanently here -->
	<PlaybackLogQuickFilters
		{mediaTypes}
		onToggleMediaType={handleQuickMediaTypeToggle}
		{decisions}
		onToggleDecision={handleQuickDecisionToggle}
		{rangePreset}
		onToggleRange={handleQuickRangeToggle}
		musicEnabled={capabilitiesStore.musicEnabled}
		liveTvEnabled={capabilitiesStore.liveTvEnabled}
		showClear={canClearFilters}
		onClearFilters={handleClearAll}
	/>

	<!-- Custom Date Range Editor -->
	{#if customRangeOpen}
		<div
			in:modalBanner={{ duration: FACET_BAR_ENTER_MS, slideY: 4 }}
			out:modalBanner={{ duration: FACET_BAR_EXIT_MS, slideY: 4, easing: easeInQuad }}
			role="region"
			aria-label="Custom date range"
			data-testid="history-custom-range-panel"
			class="mt-2.5 flex flex-wrap items-end gap-2.5 rounded-lg border border-accent/35 bg-elevated/65 px-3 py-2.5"
		>
			<div class="flex flex-col gap-1">
				<label for="history-custom-from" class="text-xs font-medium text-fg-secondary">From</label>
				<DatePicker
					id="history-custom-from"
					ariaLabel="Start date"
					bind:value={customStartDate}
					max={customEndDate || maxJumpDate}
					today={maxJumpDate}
				/>
			</div>
			<div class="flex flex-col gap-1">
				<label for="history-custom-to" class="text-xs font-medium text-fg-secondary">To</label>
				<DatePicker
					id="history-custom-to"
					ariaLabel="End date"
					bind:value={customEndDate}
					min={customStartDate || undefined}
					max={maxJumpDate}
					today={maxJumpDate}
				/>
			</div>
			<div class="flex items-center gap-2">
				<Button
					variant="accent"
					size="sm"
					class="min-h-11 px-3 sm:min-h-9"
					disabled={!customStartDate && !customEndDate}
					onclick={applyCustomRange}
				>
					Apply range
				</Button>
				<Button
					variant="ghost"
					size="sm"
					class="min-h-11 px-3 sm:min-h-9"
					onclick={() => (customRangeOpen = false)}
				>
					Cancel
				</Button>
			</div>
		</div>
	{/if}

	<!-- Interactive Facet Row: rendered when >= 1 non-quick facet or custom time window is active -->
	{#if showActiveFiltersRow}
		<div
			in:modalBanner={{ duration: FACET_BAR_ENTER_MS, slideY: 4 }}
			out:modalBanner={{ duration: FACET_BAR_EXIT_MS, slideY: 4, easing: easeInQuad }}
			onintroend={flushPendingFacetOpen}
			onoutrostart={(e) => {
				e.currentTarget.setAttribute('inert', '');
			}}
			class="mt-2.5 flex flex-wrap items-center gap-2 rounded-lg bg-elevated/55 px-3 py-2"
			aria-label="Active playback log filters"
			data-testid="history-active-filters"
		>
			{#if hasCustomWindowChip && customWindowLabel}
				<span
					class="inline-flex h-11 items-center rounded-md border border-accent/35 bg-accent-soft/70 text-xs sm:h-8"
					data-testid="history-time-window"
				>
					<span class="shrink-0 select-none pl-2.5 pr-2 font-medium text-fg-secondary">Stopped</span>
					<span aria-hidden="true" class="h-4 w-px shrink-0 bg-accent/25 sm:h-3.5"></span>
					<button
						type="button"
						onclick={openCustomRangeEditor}
						title="Edit custom date range"
						class="inline-flex h-full cursor-pointer items-center px-2 font-mono font-semibold text-accent-hi tabular-nums transition-colors hover:bg-accent/15 focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-focus-ring"
					>
						{customWindowLabel}
					</button>
					<span aria-hidden="true" class="h-4 w-px shrink-0 bg-accent/25 sm:h-3.5"></span>
					<button
						type="button"
						onclick={onClearTimeWindow}
						aria-label="Remove time filter"
						class="inline-flex h-full w-11 shrink-0 cursor-pointer items-center justify-center rounded-r-[5px] text-accent-hi/80 transition-colors hover:bg-accent/20 hover:text-accent-hi focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-focus-ring sm:w-7"
					>
						<X class="h-3.5 w-3.5 sm:h-3 sm:w-3" aria-hidden="true" />
					</button>
				</span>
			{/if}

			{#if showUserFilter && (userIds.length > 0 || pendingFacet === 'user' || openFacet === 'user')}
				<FilterFacetPill
					label="User"
					values={userIds}
					options={userOptions}
					onchange={(next) => {
						if (next.length > 0) pendingFacet = null;
						onUsersChange(next);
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

			{#if showMediaTypeFacet}
				<FilterFacetPill
					label="Type"
					values={mediaTypes}
					options={mediaTypeOptions}
					onchange={(next) => {
						if (next.length > 0 && openFacet !== 'mediaType') pendingFacet = null;
						onMediaTypesChange(next);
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

			{#if showDecisionFacet}
				<FilterFacetPill
					label="Decision"
					values={decisions}
					options={DECISION_OPTIONS}
					onchange={(next) => {
						if (next.length > 0 && openFacet !== 'decision') pendingFacet = null;
						onDecisionsChange(next);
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

			{#if transcodeCauses.length > 0 || pendingFacet === 'transcodeCause' || openFacet === 'transcodeCause'}
				<FilterFacetPill
					label="Cause"
					values={transcodeCauses}
					options={causeOptions}
					onchange={(next) => {
						if (next.length > 0) pendingFacet = null;
						onTranscodeCausesChange(next);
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

			{#if playerFilters.length > 0 || pendingFacet === 'player' || openFacet === 'player'}
				<FilterFacetPill
					label="Player"
					values={playerFilters}
					options={playerOptions}
					onchange={(next) => {
						if (next.length > 0) pendingFacet = null;
						onPlayersChange(next);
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

			{#if platformFilters.length > 0 || pendingFacet === 'platform' || openFacet === 'platform'}
				<FilterFacetPill
					label="Platform"
					values={platformFilters}
					options={platformOptions}
					onchange={(next) => {
						if (next.length > 0) pendingFacet = null;
						onPlatformsChange(next);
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

	{#if unrecognizedSearchTokens.length > 0 && !suppressTokenHintBanner}
		<div
			in:modalBanner={{ duration: FACET_BAR_ENTER_MS, slideY: 4 }}
			out:modalBanner={{ duration: FACET_BAR_EXIT_MS, slideY: 4, easing: easeInQuad }}
			role="status"
			data-testid="history-search-token-hint"
			class="mt-2 flex flex-col gap-1.5 rounded-lg border border-warning/40 bg-warning-soft px-3 py-2 text-xs text-warning"
		>
			{#each unrecognizedSearchTokens as item (item.token)}
				<div class="flex flex-col gap-1.5">
					<p>
						Unrecognized filter <span class="font-mono font-semibold">{item.token}</span> — {item.hint}.
					</p>
					{#if item.suggestions.length > 0}
						<div class="flex flex-wrap gap-1.5">
							{#each item.suggestions as suggestion (suggestion.label)}
								<button
									type="button"
									onclick={() => applyTokenSuggestion(item.token, suggestion.token)}
									class="inline-flex min-h-7 cursor-pointer items-center rounded-md border border-warning/40 bg-surface px-2 py-0.5 font-mono text-xs text-fg-primary transition-colors hover:border-warning hover:bg-elevated focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring"
								>
									{suggestion.label}
								</button>
							{/each}
						</div>
					{/if}
				</div>
			{/each}
		</div>
	{/if}
</div>
