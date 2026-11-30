<script lang="ts">
	import type { Snippet } from 'svelte';
	import { Popover } from 'bits-ui';
	import { cn } from '$lib/utils';

	export interface BarSegment {
		label: string;
		value: number;
		colorClass: string;
	}

	export interface BarPoint {
		id?: string;
		label: string;
		subLabel?: string;
		value: number;
		tooltip?: string;
		ariaLabel?: string;
		segments?: BarSegment[];
		/** Drawn below the baseline, on the same scale as `value`. */
		negative?: BarSegment;
	}

	type Props = {
		points: BarPoint[];
		heightClass?: string;
		barClass?: string;
		emptyMessage?: string;
		highlightPeak?: boolean;
		ariaLabel?: string;
		class?: string;
		detail?: Snippet<[BarPoint, number, () => void]>;
	};

	let {
		points,
		heightClass = 'h-32',
		barClass = '',
		emptyMessage = 'No plays in this range',
		highlightPeak = true,
		ariaLabel = 'Bar chart',
		class: className = '',
		detail
	}: Props = $props();

	let openKey = $state<string | null>(null);
	let activeIdx = $state(0);
	let scrollEl: HTMLDivElement | undefined = $state();
	let canScrollLeft = $state(false);
	let canScrollRight = $state(false);

	const MIN_SIDE_PCT = 12;
	const MODERATE_DENSE_THRESHOLD = 14;
	const SCROLLABLE_DENSE_THRESHOLD = 31;

	const isDense = $derived(points.length > MODERATE_DENSE_THRESHOLD);
	const isScrollableDense = $derived(points.length > SCROLLABLE_DENSE_THRESHOLD);
	const effectiveActiveIdx = $derived(
		points.length > 0 ? Math.min(activeIdx, points.length - 1) : 0
	);
	const trackGapClass = $derived(
		isScrollableDense ? 'gap-1' : isDense ? 'gap-0.5 sm:gap-1' : 'gap-1.5 sm:gap-2'
	);
	const barWidthClass = $derived(
		isScrollableDense
			? 'min-w-[24px]'
			: isDense
				? 'min-w-[14px] sm:min-w-0'
				: 'min-w-[20px] sm:min-w-0'
	);
	const maxValue = $derived(Math.max(...points.map((p) => p.value), 0));
	const maxNegative = $derived(Math.max(...points.map((p) => p.negative?.value ?? 0), 0));
	// Height of the area below the baseline, leaving room for the smallest bar on either side.
	const baselinePct = $derived.by(() => {
		if (maxNegative === 0) return 0;
		if (maxValue === 0) return 100;
		const proportional = (maxNegative / (maxValue + maxNegative)) * 100;
		return Math.min(100 - MIN_SIDE_PCT, Math.max(MIN_SIDE_PCT, proportional));
	});
	const pctPerUnit = $derived(
		Math.min(
			maxValue > 0 ? (100 - baselinePct) / maxValue : Infinity,
			maxNegative > 0 ? baselinePct / maxNegative : Infinity
		)
	);
	const hasSubLabels = $derived(points.some((p) => Boolean(p.subLabel)));

	function barHeightPct(value: number): number {
		return value > 0 ? Math.max(8, Math.round(value * pctPerUnit)) : 4;
	}

	function shouldShowLabel(idx: number): boolean {
		if (!isDense) return true;
		const lastIdx = points.length - 1;
		if (idx === 0 || idx === lastIdx) return true;
		if (points[idx]?.subLabel) return true;
		const step = points.length > 45 ? 7 : 5;
		if (idx % step !== 0) return false;
		if (lastIdx - idx <= 2) return false;
		if (points[idx - 1]?.subLabel || points[idx + 1]?.subLabel) return false;
		return true;
	}

	/**
	 * The bar's name for assistive tech. It starts with the date shown under the bar when the description does not
	 * already contain it, so speech input users can say what they see (WCAG 2.5.3).
	 */
	function accessibleName(point: BarPoint, idx: number): string {
		const name = point.ariaLabel ?? point.tooltip ?? `${point.label}: ${point.value}`;
		const visible = shouldShowLabel(idx)
			? [point.label, hasSubLabels ? point.subLabel : null].filter(Boolean).join(' ').trim()
			: '';
		return visible && !name.toLowerCase().includes(visible.toLowerCase()) ? `${visible}, ${name}` : name;
	}

	function pointKey(point: BarPoint, idx: number): string {
		return point.id ?? `${idx}:${point.label}`;
	}

	function handleBarKeydown(e: KeyboardEvent, idx: number) {
		if (points.length === 0) return;
		let nextIdx: number | null = null;
		if (e.key === 'ArrowRight') {
			nextIdx = Math.min(points.length - 1, idx + 1);
		} else if (e.key === 'ArrowLeft') {
			nextIdx = Math.max(0, idx - 1);
		} else if (e.key === 'Home') {
			nextIdx = 0;
		} else if (e.key === 'End') {
			nextIdx = points.length - 1;
		}
		if (nextIdx === null) return;
		e.preventDefault();
		if (nextIdx !== idx) {
			openKey = null;
			activeIdx = nextIdx;
			scrollEl?.querySelector<HTMLButtonElement>(`[data-bar-idx="${nextIdx}"]`)?.focus();
		}
	}

	function updateScrollCue() {
		if (!scrollEl) {
			canScrollLeft = false;
			canScrollRight = false;
			return;
		}
		const maxScroll = scrollEl.scrollWidth - scrollEl.clientWidth;
		canScrollLeft = scrollEl.scrollLeft > 2;
		canScrollRight = maxScroll - scrollEl.scrollLeft > 2;
	}

	$effect(() => {
		void points;
		openKey = null;
		activeIdx = 0;
		if (scrollEl) {
			scrollEl.scrollLeft = 0;
			updateScrollCue();
		}
	});

	$effect(() => {
		const el = scrollEl;
		if (!el) return;
		updateScrollCue();
		if (typeof ResizeObserver === 'undefined') return;
		const observer = new ResizeObserver(() => updateScrollCue());
		observer.observe(el);
		return () => observer.disconnect();
	});
</script>

{#if points.length === 0 || (maxValue === 0 && maxNegative === 0)}
	<div
		class={cn(
			'flex items-center justify-center rounded-lg bg-elevated/50 text-xs text-fg-muted',
			heightClass,
			className
		)}
	>
		{emptyMessage}
	</div>
{:else}
	<div class="relative w-full">
		{#if canScrollLeft}
			<div
				aria-hidden="true"
				class="pointer-events-none absolute inset-y-0 left-0 z-10 w-5 bg-gradient-to-r from-surface to-transparent"
			></div>
		{/if}
		{#if canScrollRight}
			<div
				aria-hidden="true"
				class="pointer-events-none absolute inset-y-0 right-0 z-10 w-5 bg-gradient-to-l from-surface to-transparent"
			></div>
		{/if}

		<!-- p-1: the scroll container clips the ring around an open bar without it -->
		<div
			bind:this={scrollEl}
			onscroll={updateScrollCue}
			class={cn('w-full overflow-x-auto p-1', className)}
		>
			<div
				role="group"
				aria-label={ariaLabel}
				class={cn('flex items-end', trackGapClass, heightClass)}
			>
				{#each points as point, idx (pointKey(point, idx))}
					{@const key = pointKey(point, idx)}
					{@const isOpen = openKey === key}
					{@const isPeak = highlightPeak && point.value === maxValue && point.value > 0}
					{@const activeSegments = point.segments?.filter((s) => s.value > 0) ?? []}
					{@const negativeValue = point.negative?.value ?? 0}
					{@const hasUpperBar = point.value > 0 || negativeValue === 0}
					{@const showLabel = shouldShowLabel(idx)}
					{@const isTabStop = idx === effectiveActiveIdx}
					<Popover.Root
						open={isOpen}
						onOpenChange={(next) => {
							if (next) {
								openKey = key;
								activeIdx = idx;
							} else if (openKey === key) {
								openKey = null;
							}
						}}
					>
						<Popover.Trigger
							type="button"
							data-bar-idx={idx}
							tabindex={isTabStop ? 0 : -1}
							aria-label={accessibleName(point, idx)}
							onclick={() => (activeIdx = idx)}
							onfocus={() => (activeIdx = idx)}
							onkeydown={(e) => handleBarKeydown(e, idx)}
							class={cn(
								'group flex h-full flex-1 cursor-pointer flex-col items-center justify-end gap-1 focus-visible:outline-none',
								barWidthClass,
								barClass
							)}
						>
							<div class="relative w-full flex-1">
								{#if activeSegments.length > 0}
									<div
										class="absolute inset-x-0 flex flex-col-reverse gap-[2px] overflow-hidden rounded-t-sm transition-[height,opacity] duration-300 ease-[var(--ease-out-quart)]"
										style:bottom={`${baselinePct}%`}
										style:height={`${barHeightPct(point.value)}%`}
									>
										{#each activeSegments as seg (seg.label)}
											{@const segPct = point.value > 0 ? (seg.value / point.value) * 100 : 0}
											<div
												class={cn(
													'min-h-[2px] w-full transition-opacity group-hover:opacity-90',
													seg.colorClass
												)}
												style:height={`${segPct}%`}
											></div>
										{/each}
									</div>
								{:else if hasUpperBar}
									<div
										class={cn(
											'absolute inset-x-0 rounded-t-sm transition-[height,background-color,opacity] duration-300 ease-[var(--ease-out-quart)]',
											point.value <= 0
												? 'bg-subtle/80 group-hover:bg-border-strong'
												: isPeak
													? 'bg-chart-1 group-hover:bg-chart-1/85'
													: 'bg-chart-2/85 group-hover:bg-chart-2'
										)}
										style:bottom={`${baselinePct}%`}
										style:height={`${barHeightPct(point.value)}%`}
									></div>
								{/if}
								{#if maxNegative > 0}
									<div
										class="absolute -inset-x-[3px] h-px bg-border-strong sm:-inset-x-1"
										style:bottom={`${baselinePct}%`}
									></div>
								{/if}
								{#if point.negative && negativeValue > 0}
									<div
										class={cn(
											'absolute inset-x-0 rounded-b-sm transition-[height,opacity] duration-300 ease-[var(--ease-out-quart)] group-hover:opacity-90',
											point.negative.colorClass
										)}
										style:top={`${100 - baselinePct}%`}
										style:height={`${barHeightPct(negativeValue)}%`}
									></div>
								{/if}
								<!-- One outline around the bars above and below the baseline -->
								<div
									data-testid="bar-outline"
									class={cn(
										'pointer-events-none absolute inset-x-0 transition-[top,bottom,box-shadow] duration-300 ease-[var(--ease-out-quart)]',
										'group-focus-visible:ring-2 group-focus-visible:ring-focus-ring group-focus-visible:ring-offset-1 group-focus-visible:ring-offset-surface',
										hasUpperBar && 'rounded-t-sm',
										negativeValue > 0 && 'rounded-b-sm',
										isOpen && 'ring-2 ring-focus-ring ring-offset-1 ring-offset-surface'
									)}
									style:top={`${100 - baselinePct - (hasUpperBar ? barHeightPct(point.value) : 0)}%`}
									style:bottom={`${baselinePct - (negativeValue > 0 ? barHeightPct(negativeValue) : 0)}%`}
								></div>
							</div>

							<div
								data-testid="bar-label-group"
								class={cn(
									'flex w-full min-w-0 flex-col leading-tight',
									isDense && idx === 0
										? 'items-start'
										: isDense && idx === points.length - 1
											? 'items-end'
											: 'items-center'
								)}
							>
								<span
									class={cn(
										'h-3.5 whitespace-nowrap font-mono text-chart-tick tabular-nums',
										isOpen || isPeak ? 'font-semibold text-fg-primary' : 'text-fg-muted'
									)}
								>
									{showLabel ? point.label : ''}
								</span>
								{#if hasSubLabels}
									<span class="h-3.5 whitespace-nowrap font-mono text-chart-tick text-fg-muted">
										{showLabel ? (point.subLabel ?? '') : ''}
									</span>
								{/if}
							</div>
						</Popover.Trigger>

						<Popover.Portal>
							<Popover.Content
								side="top"
								sideOffset={8}
								collisionPadding={12}
								class="z-50 w-72 max-w-[calc(100vw-1.5rem)] rounded-xl border border-border-strong bg-surface p-3 text-fg-primary shadow-xl outline-none data-[state=open]:animate-popover-in"
							>
								<Popover.Arrow class="text-border-strong" width={10} height={5} />
								{#if detail}
									{@render detail(point, idx, () => (openKey = null))}
								{:else}
									<div class="flex flex-col gap-1">
										<span class="font-mono text-xs font-semibold text-cyan-hi">
											{point.label}{point.subLabel ? ` · ${point.subLabel}` : ''}
										</span>
										<p class="text-xs text-fg-secondary">
											{point.tooltip ?? String(point.value)}
										</p>
									</div>
								{/if}
							</Popover.Content>
						</Popover.Portal>
					</Popover.Root>
				{/each}
			</div>
		</div>

		{#if canScrollLeft || canScrollRight}
			<p data-testid="bar-chart-scroll-cue" class="mt-1 text-right text-xs text-fg-muted">
				Scroll horizontally to view full range
			</p>
		{/if}
	</div>
{/if}
