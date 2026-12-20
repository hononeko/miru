<script lang="ts">
	import type { Snippet } from 'svelte';
	import { Popover } from 'bits-ui';
	import OverlayScrollbar from '$components/ui/OverlayScrollbar.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import { prefersReducedMotion } from '$lib/motion';
	import { createPointerAxisAnchor, type PopoverAnchorTarget } from '$lib/popoverAnchor';
	import { cn } from '$lib/utils';

	export interface BarSegment {
		id?: string;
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
		loading?: boolean;
		loadingMessage?: string;
		highlightPeak?: boolean;
		/** Optional Y-axis tick formatter (positive-only series); renders reference ticks and subtle gridlines. */
		formatTick?: (value: number) => string;
		/** When set on stacked bars, highlights matching segments and softly dims the rest. */
		highlightSegment?: string | null;
		ariaLabel?: string;
		class?: string;
		detail?: Snippet<[BarPoint, number, () => void]>;
	};

	let {
		points,
		heightClass = 'h-32',
		barClass = '',
		emptyMessage = 'No plays in this range',
		loading = false,
		loadingMessage = 'Loading chart…',
		highlightPeak = true,
		formatTick,
		highlightSegment = null,
		ariaLabel = 'Bar chart',
		class: className = '',
		detail
	}: Props = $props();

	let openKey = $state<string | null>(null);
	let hoveredKey = $state<string | null>(null);
	let openAnchor = $state<PopoverAnchorTarget | null>(null);
	let openAnchorKey = $state<string | null>(null);
	let openTriggerEl = $state.raw<HTMLElement | null>(null);
	let refocusTriggerEl: HTMLElement | null = null;
	let activeIdx = $state(0);
	let scrollEl: HTMLDivElement | undefined = $state();
	let canScrollLeft = $state(false);
	let canScrollRight = $state(false);

	const openEntry = $derived.by(() => {
		if (openKey === null) return null;
		for (let i = 0; i < points.length; i++) {
			const pt = points[i];
			if (pointKey(pt, i) === openKey) {
				return { point: pt, idx: i, key: openKey };
			}
		}
		return null;
	});

	const hoveredPoint = $derived.by(() => {
		if (openKey !== null || hoveredKey === null) return null;
		for (let i = 0; i < points.length; i++) {
			const pt = points[i];
			if (pointKey(pt, i) === hoveredKey) return pt;
		}
		return null;
	});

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
	const hasHorizontalOverflow = $derived(canScrollLeft || canScrollRight);
	const axisBottomPadClass = $derived(
		hasHorizontalOverflow
			? hasSubLabels
				? 'pb-[2.875rem]'
				: 'pb-8'
			: hasSubLabels
				? 'pb-9'
				: 'pb-[1.375rem]'
	);
	const gridBottomOffsetClass = $derived(
		hasHorizontalOverflow
			? hasSubLabels
				? 'bottom-[2.875rem]'
				: 'bottom-8'
			: hasSubLabels
				? 'bottom-9'
				: 'bottom-[1.375rem]'
	);
	const showYAxis = $derived(Boolean(formatTick) && maxNegative === 0 && maxValue > 0);
	const midTickValue = $derived.by(() => {
		if (!showYAxis || maxValue < 2) return null;
		const half = Math.round(maxValue / 2);
		return half > 0 && half < maxValue ? half : null;
	});
	const maxTickLabel = $derived(showYAxis && formatTick ? formatTick(maxValue) : '');
	const midTickLabel = $derived(
		showYAxis && formatTick && midTickValue !== null ? formatTick(midTickValue) : null
	);
	const zeroTickLabel = $derived(showYAxis && formatTick ? formatTick(0) : '');
	const showMidTick = $derived(
		midTickLabel !== null && midTickLabel !== maxTickLabel && midTickLabel !== zeroTickLabel
	);

	function barHeightPct(value: number): number {
		return value > 0 ? Math.max(2, Math.round(value * pctPerUnit)) : 0;
	}

	function shouldShowLabel(idx: number): boolean {
		if (!isDense) return true;
		const lastIdx = points.length - 1;
		// When a month/year boundary lands right next to the first or last bar (e.g. 31 Oct -> 01 Nov),
		// yield to that boundary tick so adjacent month labels never collide.
		if (idx === 0) return !points[1]?.subLabel && !points[2]?.subLabel;
		if (idx === lastIdx) {
			return (
				Boolean(points[lastIdx]?.subLabel) ||
				(!points[lastIdx - 1]?.subLabel && !points[lastIdx - 2]?.subLabel)
			);
		}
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

	function closePopover() {
		openKey = null;
		openAnchor = null;
		openAnchorKey = null;
		openTriggerEl = null;
	}

	function toggleBarPopover(
		point: BarPoint,
		idx: number,
		trigger: HTMLElement,
		event: MouseEvent | null = null
	) {
		const key = pointKey(point, idx);
		activeIdx = idx;
		hoveredKey = null;
		if (openKey === key) {
			closePopover();
			return;
		}
		openKey = key;
		openTriggerEl = trigger;
		if (event && (event.clientX !== 0 || event.clientY !== 0)) {
			openAnchorKey = key;
			openAnchor = createPointerAxisAnchor(trigger, event);
		} else {
			openAnchorKey = key;
			openAnchor = trigger;
		}
	}

	/** Scrolls a bar into view, focuses it, and opens its detail popover. */
	export function openPointById(id: string) {
		const idx = points.findIndex((p) => p.id === id);
		if (idx < 0) return;
		const key = pointKey(points[idx], idx);
		const btn = scrollEl?.querySelector<HTMLButtonElement>(`[data-bar-idx="${idx}"]`) ?? null;
		activeIdx = idx;
		openTriggerEl = btn;
		openAnchor = btn;
		openAnchorKey = btn ? key : null;
		openKey = key;
		btn?.scrollIntoView?.({
			behavior: prefersReducedMotion() ? 'auto' : 'smooth',
			inline: 'center',
			block: 'nearest'
		});
		btn?.focus();
	}

	function handleBarKeydown(e: KeyboardEvent, point: BarPoint, idx: number) {
		if (e.key === 'Enter' || e.key === ' ') {
			e.preventDefault();
			const trigger = e.currentTarget as HTMLElement;
			toggleBarPopover(point, idx, trigger, null);
			return;
		}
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
			closePopover();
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
		closePopover();
		hoveredKey = null;
		activeIdx = 0;
		if (scrollEl) {
			scrollEl.scrollLeft = isScrollableDense
				? Math.max(0, scrollEl.scrollWidth - scrollEl.clientWidth)
				: 0;
			updateScrollCue();
		} else {
			canScrollLeft = false;
			canScrollRight = false;
		}
	});

	$effect(() => {
		const el = scrollEl;
		if (!el) {
			canScrollLeft = false;
			canScrollRight = false;
			return;
		}
		updateScrollCue();
		if (typeof ResizeObserver === 'undefined') return;
		const observer = new ResizeObserver(() => updateScrollCue());
		observer.observe(el);
		return () => observer.disconnect();
	});
</script>

{#if loading && (points.length === 0 || (maxValue === 0 && maxNegative === 0))}
	<div class="flex w-full flex-1 p-1">
		<div
			role="status"
			aria-busy="true"
			class={cn(
				'flex w-full flex-1 flex-col justify-end gap-2 rounded-lg bg-elevated/40 px-3 pt-4 pb-2.5',
				heightClass,
				className
			)}
		>
			<span class="sr-only">{loadingMessage}</span>
			<div class="flex flex-1 items-end justify-between gap-1.5 sm:gap-2">
				{#each [34, 58, 44, 82, 52, 68, 92, 60, 46, 74, 56, 40, 78, 64, 48, 36] as pct, idx (idx)}
					<div
						class={cn(
							'flex h-full flex-1 flex-col items-center justify-end gap-1.5',
							idx >= 10 && 'hidden sm:flex'
						)}
					>
						<Skeleton rounded="sm" class="w-full max-w-10" style={`height: ${pct}%`} />
						<Skeleton tone="muted" class="h-2.5 w-3/4 max-w-6" />
					</div>
				{/each}
			</div>
		</div>
	</div>
{:else if points.length === 0 || (maxValue === 0 && maxNegative === 0)}
	<div class="flex w-full flex-1 p-1">
		<div
			class={cn(
				'flex w-full flex-1 items-center justify-center rounded-lg bg-elevated/50 text-xs text-fg-muted',
				heightClass,
				className
			)}
		>
			{emptyMessage}
		</div>
	</div>
{:else}
	<div class="flex w-full flex-1 items-stretch gap-2">
		{#if showYAxis}
			<div
				aria-hidden="true"
				data-testid="bar-chart-y-axis"
				class={cn(
					'flex shrink-0 flex-col justify-between pt-1 text-right font-mono text-[length:var(--text-chart-tick)] leading-none text-fg-muted tabular-nums select-none',
					axisBottomPadClass
				)}
			>
				<span>{maxTickLabel}</span>
				{#if showMidTick}
					<span>{midTickLabel}</span>
				{/if}
				<span>{zeroTickLabel}</span>
			</div>
		{/if}

		<div class="relative flex min-w-0 flex-1 flex-col">
			{#if maxNegative === 0 && maxValue > 0}
				<div
					aria-hidden="true"
					class={cn(
						'pointer-events-none absolute inset-x-1 top-1',
						gridBottomOffsetClass
					)}
				>
					<div class="absolute inset-x-0 top-0 border-t border-dashed border-border-strong/65"></div>
					{#if showMidTick || !showYAxis}
						<div class="absolute inset-x-0 top-1/2 border-t border-dashed border-border-strong/55"></div>
					{/if}
					<div class="absolute inset-x-0 bottom-0 border-t border-border-strong/80"></div>
				</div>
			{/if}

			{#if hoveredPoint && !openEntry}
				<div
					data-testid="bar-chart-hover-readout"
					aria-hidden="true"
					class="pointer-events-none absolute top-1 right-1 z-20 max-w-[calc(100%-0.5rem)] truncate rounded-md border border-border-strong bg-surface/95 px-2 py-0.5 font-mono text-xs font-medium text-fg-primary shadow-sm backdrop-blur-[2px]"
				>
					{hoveredPoint.tooltip ??
						`${hoveredPoint.label}${hoveredPoint.subLabel ? ` ${hoveredPoint.subLabel}` : ''}: ${hoveredPoint.value}`}
				</div>
			{/if}

			{#if canScrollLeft}
				<div
					aria-hidden="true"
					class="pointer-events-none absolute inset-y-0 left-0 z-10 w-6 bg-gradient-to-r from-surface to-transparent"
				></div>
			{/if}
			{#if canScrollRight}
				<div
					aria-hidden="true"
					class="pointer-events-none absolute inset-y-0 right-0 z-10 w-6 bg-gradient-to-l from-surface to-transparent"
				></div>
			{/if}

			<!-- p-1: the scroll container clips the ring around an open bar without it -->
			<div
				bind:this={scrollEl}
				onscroll={updateScrollCue}
				class={cn(
					'miru-overlay-scroll relative z-[1] flex w-full flex-1 overflow-x-auto p-1',
					hasHorizontalOverflow && 'pb-3.5',
					className
				)}
			>
				<div
					role="group"
					aria-label={ariaLabel}
					class={cn('flex w-full items-end', trackGapClass, heightClass)}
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
						<button
							type="button"
							data-bar-idx={idx}
							tabindex={isTabStop ? 0 : -1}
							aria-label={accessibleName(point, idx)}
							aria-haspopup="dialog"
							aria-expanded={isOpen}
							onpointerenter={(e) => {
								if (e.pointerType !== 'touch') hoveredKey = key;
							}}
							onpointerleave={() => {
								if (hoveredKey === key) hoveredKey = null;
							}}
							onpointerdown={(e) => {
								if (openKey !== key) {
									openAnchorKey = key;
									openAnchor = createPointerAxisAnchor(e.currentTarget, e);
								}
							}}
							onclick={(e) => {
								toggleBarPopover(point, idx, e.currentTarget, e);
							}}
							onfocus={() => (activeIdx = idx)}
							onkeydown={(e) => handleBarKeydown(e, point, idx)}
							class={cn(
								'group flex h-full flex-1 cursor-pointer flex-col items-center justify-end gap-1 rounded-t-md transition-colors duration-150 hover:bg-elevated/55 focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring',
								isOpen && 'bg-elevated/70',
								barWidthClass,
								barClass
							)}
						>
							<div class="relative w-full flex-1">
								{#if activeSegments.length > 0}
									<div
										class="animate-segments-reveal absolute inset-x-0 flex min-h-[3px] flex-col-reverse overflow-hidden rounded-t-sm transition-[height,opacity] duration-300 ease-[var(--ease-out-quart)] motion-reduce:transition-none"
										style:animation-delay={`${Math.min(idx * 4, 80)}ms`}
										style:bottom={`${baselinePct}%`}
										style:height={`${barHeightPct(point.value)}%`}
									>
										{#each activeSegments as seg, segIdx (seg.id ?? `${seg.label}:${segIdx}`)}
											{@const segPct = point.value > 0 ? (seg.value / point.value) * 100 : 0}
											{@const isDimmed =
												highlightSegment !== null && (seg.id ?? seg.label) !== highlightSegment && seg.label !== highlightSegment}
											<div
												class={cn(
													'min-h-[2px] w-full transition-opacity duration-200 ease-[var(--ease-out-quart)] motion-reduce:transition-none',
													seg.colorClass,
													isDimmed ? 'opacity-20' : 'group-hover:opacity-90'
												)}
												style:height={`${segPct}%`}
											></div>
										{/each}
									</div>
								{:else if hasUpperBar}
									<div
										class={cn(
											'absolute inset-x-0 rounded-t-sm transition-[height,background-color,opacity] duration-300 ease-[var(--ease-out-quart)] motion-reduce:transition-none',
											point.value <= 0
												? 'min-h-[2px] bg-border-strong/55 group-hover:bg-border-strong'
												: isPeak
													? 'min-h-[3px] bg-chart-1 group-hover:bg-chart-1/85'
													: 'min-h-[3px] bg-accent group-hover:bg-accent-hi'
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
											'absolute inset-x-0 min-h-[3px] rounded-b-sm transition-[height,opacity] duration-300 ease-[var(--ease-out-quart)] group-hover:opacity-90 motion-reduce:transition-none',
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
										'pointer-events-none absolute inset-x-0 transition-[top,bottom,box-shadow] duration-300 ease-[var(--ease-out-quart)] motion-reduce:transition-none',
										hasUpperBar && 'rounded-t-sm',
										negativeValue > 0 && 'rounded-b-sm',
										isOpen && point.value <= 0 && negativeValue <= 0 && 'min-h-[4px]',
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
										'h-3.5 whitespace-nowrap font-mono text-[length:var(--text-chart-tick)] tabular-nums',
										isOpen || isPeak ? 'font-semibold text-fg-primary' : 'text-fg-muted'
									)}
								>
									{showLabel ? point.label : ''}
								</span>
								{#if hasSubLabels}
									<span class="h-3.5 whitespace-nowrap font-mono text-[length:var(--text-chart-tick)] text-fg-muted">
										{showLabel ? (point.subLabel ?? '') : ''}
									</span>
								{/if}
							</div>
						</button>
					{/each}
				</div>
			</div>
			<OverlayScrollbar target={scrollEl} orientation="horizontal" alwaysVisible />
		</div>
	</div>

	<Popover.Root
		open={openEntry !== null}
		onOpenChange={(next) => {
			if (!next) closePopover();
		}}
	>
		<Popover.Portal>
			<Popover.Content
				customAnchor={openEntry && openAnchorKey === openEntry.key ? openAnchor : openTriggerEl}
				side="top"
				sideOffset={8}
				collisionPadding={12}
				aria-label={openEntry
					? `${openEntry.point.label}${openEntry.point.subLabel ? ` ${openEntry.point.subLabel}` : ''} details`
					: 'Bar details'}
				onInteractOutside={(e) => {
					if (openTriggerEl && e.target instanceof Node && openTriggerEl.contains(e.target)) {
						e.preventDefault();
					}
				}}
				onEscapeKeydown={() => {
					refocusTriggerEl = openTriggerEl;
				}}
				onCloseAutoFocus={(e) => {
					e.preventDefault();
					refocusTriggerEl?.focus();
					refocusTriggerEl = null;
				}}
				class="miru-popover z-50 w-72 max-w-[calc(100vw-1.5rem)] rounded-xl border border-border-strong bg-surface p-3 text-fg-primary shadow-xl outline-none"
			>
				<Popover.Arrow class="text-border-strong" width={10} height={5} />
				{#if openEntry}
					{#if detail}
						{@render detail(openEntry.point, openEntry.idx, closePopover)}
					{:else}
						<div class="flex flex-col gap-1">
							<span class="font-mono text-xs font-semibold text-accent-hi">
								{openEntry.point.label}{openEntry.point.subLabel ? ` · ${openEntry.point.subLabel}` : ''}
							</span>
							<p class="text-xs text-fg-secondary">
								{openEntry.point.tooltip ?? String(openEntry.point.value)}
							</p>
						</div>
					{/if}
				{/if}
			</Popover.Content>
		</Popover.Portal>
	</Popover.Root>

	{#if canScrollLeft || canScrollRight}
		<p data-testid="bar-chart-scroll-cue" class="mt-1 px-1 text-right text-xs text-fg-muted">
			Scroll horizontally for full range
		</p>
	{/if}
{/if}
