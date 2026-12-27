<script lang="ts" module>
	import type { DecisionValue, MediaTypeValue } from '$lib/historySearchShorthand';
	import type { PlaybackLogRangePreset } from './PlaybackLogFilterBar.svelte';

	export type QuickDecisionValue = 'transcode' | 'sw_transcode';
	export type QuickRangePreset = '7d' | '30d';

	const QUICK_DECISION_SET: ReadonlySet<DecisionValue> = new Set<DecisionValue>([
		'transcode',
		'sw_transcode'
	]);

	/** Toggles a single media type value while preserving other active media types (OR semantics). */
	export function toggleQuickMediaType(
		current: ReadonlyArray<MediaTypeValue>,
		target: MediaTypeValue
	): MediaTypeValue[] {
		if (current.includes(target)) {
			return current.filter((item) => item !== target);
		}
		return [...current, target];
	}

	/**
	 * Toggles a quick transcode decision chip.
	 * Because `transcode` is a superset of `hw_transcode` and `sw_transcode` on the backend,
	 * switching between broad `transcode` and narrow `sw_transcode` swaps cleanly rather than
	 * stacking a shadowed filter value, while preserving unrelated decisions (e.g. `direct_stream`).
	 */
	export function toggleQuickDecision(
		current: ReadonlyArray<DecisionValue>,
		target: QuickDecisionValue
	): DecisionValue[] {
		if (current.includes(target)) {
			return current.filter((item) => item !== target);
		}
		if (target === 'transcode') {
			const preserved = current.filter((item) => item !== 'sw_transcode' && item !== 'hw_transcode');
			return [...preserved, 'transcode'];
		}
		const preserved = current.filter((item) => item !== 'transcode');
		return [...preserved, 'sw_transcode'];
	}

	/** Toggles a quick time-range chip, resetting to `'all'` when clicking the active preset. */
	export function toggleQuickRange(
		current: PlaybackLogRangePreset,
		target: QuickRangePreset
	): Exclude<PlaybackLogRangePreset, 'custom'> {
		return current === target ? 'all' : target;
	}

	/** True when every active media type is already visibly represented in the quick-filter strip. */
	export function isMediaTypesCoveredByQuickFilters(
		mediaTypes: ReadonlyArray<MediaTypeValue>,
		options: { musicEnabled: boolean; liveTvEnabled: boolean }
	): boolean {
		if (mediaTypes.length === 0) return false;
		return mediaTypes.every((type) => {
			if (type === 'movie' || type === 'episode') return true;
			if (type === 'track') return options.musicEnabled;
			if (type === 'live_tv') return options.liveTvEnabled;
			return false;
		});
	}

	/**
	 * True when every active decision is already visibly represented in the quick-filter strip
	 * and no transcode cause is coupled to the decision pill.
	 */
	export function isDecisionsCoveredByQuickFilters(
		decisions: ReadonlyArray<DecisionValue>,
		transcodeCausesCount: number
	): boolean {
		if (decisions.length === 0 || transcodeCausesCount > 0) return false;
		return decisions.every((decision) => QUICK_DECISION_SET.has(decision));
	}
</script>

<script lang="ts">
	import type { Component } from 'svelte';
	import Clock from '@lucide/svelte/icons/clock';
	import Cpu from '@lucide/svelte/icons/cpu';
	import Film from '@lucide/svelte/icons/film';
	import Headphones from '@lucide/svelte/icons/headphones';
	import Layers from '@lucide/svelte/icons/layers';
	import Radio from '@lucide/svelte/icons/radio';
	import Tv from '@lucide/svelte/icons/tv';
	import X from '@lucide/svelte/icons/x';
	import Button from '$components/ui/Button.svelte';
	import { cn } from '$lib/utils';
	import { useMediaQuery } from '$lib/viewport';

	type QuickMediaChip = {
		value: MediaTypeValue;
		label: string;
		icon: Component<{ class?: string }>;
	};

	const QUICK_WINDOWS: ReadonlyArray<{ preset: QuickRangePreset; shortLabel: string; fullLabel: string }> = [
		{ preset: '7d', shortLabel: '7d', fullLabel: 'Last 7d' },
		{ preset: '30d', shortLabel: '30d', fullLabel: 'Last 30d' }
	];

	type Props = {
		mediaTypes: ReadonlyArray<MediaTypeValue>;
		onToggleMediaType: (value: MediaTypeValue) => void;
		decisions: ReadonlyArray<DecisionValue>;
		onToggleDecision: (value: QuickDecisionValue) => void;
		rangePreset: PlaybackLogRangePreset;
		onToggleRange: (preset: QuickRangePreset) => void;
		musicEnabled: boolean;
		liveTvEnabled: boolean;
		showClear?: boolean;
		onClearFilters?: () => void;
		class?: string;
	};

	let {
		mediaTypes,
		onToggleMediaType,
		decisions,
		onToggleDecision,
		rangePreset,
		onToggleRange,
		musicEnabled,
		liveTvEnabled,
		showClear = false,
		onClearFilters,
		class: className = ''
	}: Props = $props();

	const mediaChips = $derived.by((): ReadonlyArray<QuickMediaChip> => {
		const chips: QuickMediaChip[] = [
			{ value: 'movie', label: 'Movies', icon: Film },
			{ value: 'episode', label: 'Episodes', icon: Tv }
		];
		if (musicEnabled) {
			chips.push({ value: 'track', label: 'Music', icon: Headphones });
		}
		if (liveTvEnabled) {
			chips.push({ value: 'live_tv', label: 'Live TV', icon: Radio });
		}
		return chips;
	});

	const isNarrow = useMediaQuery('(max-width: 639px)');
	const transcodesActive = $derived(decisions.includes('transcode'));
	const swTranscodeActive = $derived(decisions.includes('sw_transcode'));

	function chipClasses(active: boolean): string {
		return cn(
			'group inline-flex h-11 shrink-0 cursor-pointer select-none items-center gap-1.5 whitespace-nowrap rounded-md border px-2.5 font-heading text-xs transition-[background-color,border-color,color,transform,translate,scale] duration-150 ease-[var(--ease-out-quart)] active:scale-[0.97] focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring motion-reduce:transition-colors motion-reduce:active:scale-100 sm:h-7 [-webkit-tap-highlight-color:transparent]',
			active
				? 'border-accent bg-accent-soft font-semibold text-accent-hi hover:bg-accent-soft/85 dark:border-accent-hi/55 dark:hover:border-accent-hi/75'
				: 'border-input-border bg-surface font-medium text-fg-secondary hover:border-accent hover:bg-elevated/60 hover:text-fg-primary'
		);
	}

	function iconClasses(active: boolean): string {
		return cn(
			'h-3.5 w-3.5 shrink-0 transition-colors duration-150',
			active ? 'text-accent-hi' : 'text-fg-muted group-hover:text-fg-secondary'
		);
	}
</script>

<div
	data-testid="history-quick-filters"
	class={cn('mt-2.5 flex items-center gap-2 sm:items-start', className)}
>
	<div
		role="group"
		aria-label="Quick filters"
		class={cn(
			'miru-no-scrollbar -mx-1 -my-1 flex min-w-0 flex-1 flex-nowrap items-center gap-x-2 gap-y-1.5 overflow-x-auto px-1 py-1 sm:mx-0 sm:my-0 sm:flex-wrap sm:gap-x-2.5 sm:overflow-visible sm:px-0 sm:py-0 xl:gap-x-2',
			isNarrow.current && 'miru-scroll-fade-x'
		)}
	>
		<div class="inline-flex shrink-0 items-center gap-1.5">
			{#each mediaChips as chip (chip.value)}
				{@const active = mediaTypes.includes(chip.value)}
				{@const Icon = chip.icon}
				<button
					type="button"
					aria-pressed={active}
					data-quick-filter={`media:${chip.value}`}
					title={active ? `Remove ${chip.label} filter` : `Filter to ${chip.label}`}
					onclick={() => onToggleMediaType(chip.value)}
					class={chipClasses(active)}
				>
					<span aria-hidden="true" class="inline-flex shrink-0">
						<Icon class={iconClasses(active)} />
					</span>
					<span class="miru-reserve-bold" data-text={chip.label}><span>{chip.label}</span></span>
				</button>
			{/each}
		</div>

		<span aria-hidden="true" class="h-4 w-px shrink-0 bg-border"></span>

		<div class="inline-flex shrink-0 items-center gap-1.5">
			<button
				type="button"
				aria-pressed={transcodesActive}
				data-quick-filter="decision:transcode"
				title={transcodesActive ? 'Remove Transcodes filter' : 'Filter to all transcoded plays'}
				onclick={() => onToggleDecision('transcode')}
				class={chipClasses(transcodesActive)}
			>
				<Layers class={iconClasses(transcodesActive)} aria-hidden="true" />
				<span class="miru-reserve-bold" data-text="Transcodes"><span>Transcodes</span></span>
			</button>

			<button
				type="button"
				aria-pressed={swTranscodeActive}
				data-quick-filter="decision:sw_transcode"
				title={swTranscodeActive ? 'Remove SW Transcode filter' : 'Filter to software-transcoded plays'}
				onclick={() => onToggleDecision('sw_transcode')}
				class={chipClasses(swTranscodeActive)}
			>
				<Cpu class={iconClasses(swTranscodeActive)} aria-hidden="true" />
				<span class="miru-reserve-bold" data-text="SW Transcode"><span>SW Transcode</span></span>
			</button>
		</div>

		<span aria-hidden="true" class="h-4 w-px shrink-0 bg-border sm:hidden xl:block"></span>

		<div class="inline-flex shrink-0 items-center gap-1.5">
			{#each QUICK_WINDOWS as windowOption (windowOption.preset)}
				{@const active = rangePreset === windowOption.preset}
				<button
					type="button"
					aria-pressed={active}
					data-quick-filter={`range:${windowOption.preset}`}
					title={active ? `Reset time range to All time` : `Filter to ${windowOption.fullLabel}`}
					onclick={() => onToggleRange(windowOption.preset)}
					class={chipClasses(active)}
				>
					<Clock class={iconClasses(active)} aria-hidden="true" />
					<span class="inline-flex items-baseline gap-1">
						<span class="miru-reserve-bold" data-text="Last"><span>Last</span></span>{' '}<span
							class="miru-reserve-bold font-mono tabular-nums"
							data-text={windowOption.shortLabel}
						>
							<span>{windowOption.shortLabel}</span>
						</span>
					</span>
				</button>
			{/each}
		</div>
	</div>

	{#if showClear && onClearFilters}
		<Button
			variant="ghost"
			size="sm"
			aria-label="Clear filters"
			class="animate-fade-in min-h-11 min-w-11 shrink-0 px-2.5 sm:h-7 sm:min-h-7 sm:min-w-0 sm:px-2"
			onclick={onClearFilters}
			title="Clear search and all filters"
		>
			<X class="h-3.5 w-3.5" aria-hidden="true" />
			<span>Clear{' '}<span class="sr-only sm:not-sr-only">filters</span></span>
		</Button>
	{/if}
</div>
