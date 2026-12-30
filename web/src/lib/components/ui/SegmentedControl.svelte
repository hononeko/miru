<script lang="ts" module>
	import type { Component } from 'svelte';

	export type SegmentOption<V> = {
		value: V;
		label: string;
		icon?: Component<{ class?: string }>;
		/** Optional trailing tabular count shown beside the label */
		count?: number;
		/** Longer description, shown as a tooltip */
		title?: string;
		/** Optional subtle indicator dot (e.g. unsaved changes or attention state) */
		dot?: boolean;
		/** Semantic color for the optional indicator dot (defaults to 'primary') */
		dotTone?: 'primary' | 'warning';
		/** Screen-reader label appended when `dot` is true */
		dotLabel?: string;
		disabled?: boolean;
	};
</script>

<script lang="ts" generics="T extends string | number">
	import ChevronLeft from '@lucide/svelte/icons/chevron-left';
	import ChevronRight from '@lucide/svelte/icons/chevron-right';
	import { prefersReducedMotion } from '$lib/motion';
	import { cn } from '$lib/utils';

	const OVERFLOW_EPSILON_PX = 2;
	const EDGE_FADE_INSET_PX = 40;

	/**
	 * Picks one of a few options: a time range, a view, a filter. Defaults to a radio group; pass role="tablist" when
	 * switching page panels so screen readers announce tabs (DESIGN.md, Segmented controls).
	 */
	type Props = {
		options: ReadonlyArray<SegmentOption<T>>;
		/** The selected option; unset selects none, and the first enabled option takes the Tab stop */
		value: T | null | undefined;
		onchange: (value: T) => void;
		/** Accessible name of the group, such as "Time range" */
		label: string;
		/** Optional `aria-describedby` ID list for helper or status text below the group */
		ariaDescribedby?: string;
		/** Monospace labels, for numbers such as 7d / 30d */
		mono?: boolean;
		/** Stretch to the container's width with equal segments, as in forms */
		fullWidth?: boolean;
		/** Control height density ('md' aligns to 36px form inputs/selects) */
		size?: 'sm' | 'md';
		/** Raise mobile (<sm) button height to 44px (`min-h-11`) for WCAG touch target compliance */
		mobileTouchTarget?: boolean;
		/** Track background/border treatment ('canvas' matches sunken form controls) */
		surface?: 'surface' | 'canvas';
		/** Visual prominence ('subtle' uses a quiet recessed track for subordinate sub-filters) */
		variant?: 'default' | 'subtle';
		/** Override active pill tone independently of track variant (defaults to neutral on subtle, accent on default) */
		activeTone?: 'default' | 'neutral' | 'accent';
		/** Use "tablist" when the control switches distinct tab panels */
		role?: 'radiogroup' | 'tablist';
		/** When role="tablist", sets id="{idPrefix}-tab-{value}" and aria-controls="{idPrefix}-panel-{value}" */
		idPrefix?: string;
		/** Animate the active indicator when the selected value changes (set false during async preference hydration). */
		animate?: boolean;
		/** Optional `data-testid` on the outer control wrapper */
		testId?: string;
		class?: string;
	};

	let {
		options,
		value,
		onchange,
		label,
		ariaDescribedby,
		mono = false,
		fullWidth = false,
		size = 'sm',
		mobileTouchTarget = false,
		surface = 'surface',
		variant = 'default',
		activeTone = 'default',
		role = 'radiogroup',
		idPrefix,
		animate = true,
		testId,
		class: className = ''
	}: Props = $props();

	let containerEl: HTMLDivElement | undefined = $state();
	let buttons = $state<(HTMLButtonElement | null)[]>([]);
	let indicator = $state<{ x: number; right: number; y: number; height: number } | null>(null);
	let indicatorDirection = $state<'left' | 'right' | 'none'>('none');
	let animateIndicator = $state(false);
	let canScrollLeft = $state(false);
	let canScrollRight = $state(false);
	let hasMeasured = false;
	let prevSelectedIndex: number | null = null;
	let lastRect: { x: number; right: number; y: number; height: number } | null = null;
	const selectedIndex = $derived(options.findIndex((option) => option.value === value));
	const selectedIsDisabled = $derived(selectedIndex >= 0 && Boolean(options[selectedIndex]?.disabled));
	const firstEnabledIndex = $derived(options.findIndex((option) => !option.disabled));
	const focusableIndex = $derived(selectedIndex >= 0 && !selectedIsDisabled ? selectedIndex : firstEnabledIndex);
	const isTabs = $derived(role === 'tablist');
	const useCanvasSurface = $derived(variant === 'subtle' || surface === 'canvas');
	const useNeutralActive = $derived(
		activeTone === 'neutral' || (activeTone === 'default' && variant === 'subtle')
	);
	const optionsSignature = $derived(
		options.map((o) => `${o.value}:${o.label}:${o.count ?? ''}:${o.dot ? '1' : '0'}`).join('|')
	);

	function updateOverflow() {
		const el = containerEl;
		if (!el || fullWidth) {
			canScrollLeft = false;
			canScrollRight = false;
			return;
		}
		const maxScrollLeft = Math.max(0, el.scrollWidth - el.clientWidth);
		canScrollLeft = el.scrollLeft > OVERFLOW_EPSILON_PX;
		canScrollRight = maxScrollLeft - el.scrollLeft > OVERFLOW_EPSILON_PX;
	}

	function scrollContainerTo(el: HTMLDivElement, left: number, allowSmooth: boolean) {
		const maxScroll = Math.max(0, el.scrollWidth - el.clientWidth);
		const clamped = Math.min(maxScroll, Math.max(0, left));
		if (Math.abs(clamped - el.scrollLeft) <= 1) return;
		if (typeof el.scrollTo === 'function') {
			el.scrollTo({ left: clamped, behavior: allowSmooth && !prefersReducedMotion() ? 'smooth' : 'auto' });
		} else {
			el.scrollLeft = clamped;
		}
		updateOverflow();
	}

	function scrollSelectedIntoView(allowSmooth: boolean) {
		const el = containerEl;
		if (!el || fullWidth) return;
		const maxScroll = Math.max(0, el.scrollWidth - el.clientWidth);
		if (maxScroll <= OVERFLOW_EPSILON_PX) return;
		const btn = selectedIndex >= 0 ? buttons[selectedIndex] : null;
		if (!btn || btn.offsetWidth === 0) return;

		const btnLeft = btn.offsetLeft;
		const btnRight = btnLeft + btn.offsetWidth;
		const visibleLeft = el.scrollLeft + (selectedIndex === 0 ? 0 : EDGE_FADE_INSET_PX);
		const visibleRight = el.scrollLeft + el.clientWidth - (selectedIndex === options.length - 1 ? 0 : EDGE_FADE_INSET_PX);

		if (btnLeft < visibleLeft) {
			const target = selectedIndex === 0 ? 0 : btnLeft - EDGE_FADE_INSET_PX;
			scrollContainerTo(el, target, allowSmooth);
		} else if (btnRight > visibleRight) {
			const target =
				selectedIndex === options.length - 1
					? maxScroll
					: btnRight - el.clientWidth + EDGE_FADE_INSET_PX;
			scrollContainerTo(el, target, allowSmooth);
		}
	}

	function scrollStrip(direction: -1 | 1) {
		const el = containerEl;
		if (!el) return;
		const step = Math.max(120, Math.round(el.clientWidth * 0.65));
		scrollContainerTo(el, el.scrollLeft + direction * step, true);
	}

	function measureIndicator(allowAnimate: boolean) {
		const el = containerEl;
		const btn = selectedIndex >= 0 && !selectedIsDisabled ? buttons[selectedIndex] : null;
		if (!el || !btn || btn.offsetWidth === 0 || btn.offsetHeight === 0) {
			if (lastRect !== null) {
				lastRect = null;
				indicator = null;
				indicatorDirection = 'none';
			}
			hasMeasured = false;
			return;
		}
		const next = {
			x: btn.offsetLeft,
			right: el.clientWidth - (btn.offsetLeft + btn.offsetWidth),
			y: btn.offsetTop,
			height: btn.offsetHeight
		};
		if (
			lastRect &&
			lastRect.x === next.x &&
			lastRect.right === next.right &&
			lastRect.y === next.y &&
			lastRect.height === next.height
		) {
			return;
		}
		const prevX = lastRect?.x ?? next.x;
		lastRect = next;
		const effectiveAnimate = allowAnimate && animate;
		if (!hasMeasured) {
			hasMeasured = true;
			animateIndicator = false;
			indicatorDirection = 'none';
			indicator = next;
			if (animate && typeof requestAnimationFrame === 'function') {
				requestAnimationFrame(() => {
					if (animate) animateIndicator = true;
				});
			}
		} else {
			indicatorDirection =
				effectiveAnimate && next.x > prevX
					? 'right'
					: effectiveAnimate && next.x < prevX
						? 'left'
						: 'none';
			animateIndicator = effectiveAnimate;
			indicator = next;
			if (!effectiveAnimate && animate && typeof requestAnimationFrame === 'function') {
				requestAnimationFrame(() => {
					if (animate) animateIndicator = true;
				});
			}
		}
	}

	$effect(() => {
		void selectedIndex;
		void options.length;
		void optionsSignature;
		void fullWidth;
		const selectionChanged = prevSelectedIndex !== null && prevSelectedIndex !== selectedIndex;
		prevSelectedIndex = selectedIndex;
		const allowAnimate = animate && selectionChanged;
		const wasMeasured = hasMeasured;
		measureIndicator(allowAnimate);
		scrollSelectedIntoView(wasMeasured && allowAnimate);
		updateOverflow();
		if (typeof requestAnimationFrame === 'function') {
			const id = requestAnimationFrame(() => {
				measureIndicator(false);
				scrollSelectedIntoView(false);
				updateOverflow();
			});
			return () => {
				if (typeof cancelAnimationFrame === 'function') cancelAnimationFrame(id);
			};
		}
	});

	$effect(() => {
		const el = containerEl;
		if (!el) return;
		let cancelled = false;
		let hadOverflow = false;
		const sync = () => {
			if (cancelled) return;
			measureIndicator(false);
			const nowHasOverflow = !fullWidth && el.scrollWidth - el.clientWidth > OVERFLOW_EPSILON_PX;
			if (nowHasOverflow && !hadOverflow) {
				scrollSelectedIntoView(false);
			}
			hadOverflow = nowHasOverflow;
			updateOverflow();
		};
		let observer: ResizeObserver | null = null;
		if (typeof ResizeObserver !== 'undefined') {
			observer = new ResizeObserver(sync);
			observer.observe(el);
		}
		if (typeof window !== 'undefined') {
			window.addEventListener('resize', sync, { passive: true });
		}
		if (typeof document !== 'undefined' && document.fonts?.ready) {
			void document.fonts.ready.then(() => {
				if (cancelled) return;
				measureIndicator(false);
				scrollSelectedIntoView(false);
				updateOverflow();
			});
		}
		return () => {
			cancelled = true;
			observer?.disconnect();
			if (typeof window !== 'undefined') {
				window.removeEventListener('resize', sync);
			}
		};
	});

	function findEnabledIndex(start: number, step: 1 | -1): number {
		for (let offset = 0; offset < options.length; offset++) {
			const idx = (start + step * offset + options.length) % options.length;
			if (!options[idx]?.disabled) return idx;
		}
		return -1;
	}

	function select(index: number) {
		const option = options[index];
		if (!option || option.disabled) return;
		onchange(option.value);
		buttons[index]?.focus();
	}

	function handleKeydown(event: KeyboardEvent, index: number) {
		if (options.length === 0) return;
		const last = options.length - 1;
		const next =
			event.key === 'ArrowRight' || event.key === 'ArrowDown'
				? findEnabledIndex((index + 1) % options.length, 1)
				: event.key === 'ArrowLeft' || event.key === 'ArrowUp'
					? findEnabledIndex((index - 1 + options.length) % options.length, -1)
					: event.key === 'Home'
						? findEnabledIndex(0, 1)
						: event.key === 'End'
							? findEnabledIndex(last, -1)
							: -1;
		if (next < 0) return;
		event.preventDefault();
		select(next);
	}
</script>

{#snippet segments()}
	{#if indicator}
		<span
			aria-hidden="true"
			data-testid="segmented-indicator"
			data-animate={animateIndicator ? 'true' : 'false'}
			data-direction={indicatorDirection}
			class={cn(
				'miru-segmented-indicator pointer-events-none absolute rounded-md border',
				useNeutralActive
					? 'border-input-border bg-surface'
					: 'border-accent/70 bg-accent-soft'
			)}
			style:left={`${indicator.x}px`}
			style:right={`${indicator.right}px`}
			style:top={`${indicator.y}px`}
			style:height={`${indicator.height}px`}
		></span>
	{/if}
	{#each options as option, index (option.value)}
		{@const active = index === selectedIndex}
		{@const Icon = option.icon}
		<button
			bind:this={buttons[index]}
			type="button"
			id={isTabs && idPrefix ? `${idPrefix}-tab-${option.value}` : undefined}
			role={isTabs ? 'tab' : 'radio'}
			aria-checked={isTabs ? undefined : active}
			aria-selected={isTabs ? active : undefined}
			aria-controls={isTabs && idPrefix ? `${idPrefix}-panel-${option.value}` : undefined}
			disabled={option.disabled}
			tabindex={option.disabled ? -1 : index === focusableIndex ? 0 : -1}
			title={option.title}
			onclick={() => !option.disabled && onchange(option.value)}
			onkeydown={(event) => handleKeydown(event, index)}
			class={cn(
				'relative z-[1] inline-flex shrink-0 cursor-pointer items-center justify-center gap-1.5 rounded-md border py-1 text-xs duration-150 ease-[var(--ease-in-out)] focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring active:scale-[0.97] disabled:cursor-not-allowed disabled:active:scale-100 motion-reduce:transition-none motion-reduce:active:scale-100',
				mobileTouchTarget && !fullWidth ? 'px-1.5 sm:px-2.5' : 'px-2.5',
				size === 'md'
					? mobileTouchTarget
						? 'min-h-11 min-w-11 sm:min-h-[30px] sm:min-w-0'
						: 'min-h-[30px]'
					: mobileTouchTarget
						? 'min-h-11 min-w-11 sm:min-h-[26px] sm:min-w-0 sm:py-0.5'
						: 'min-h-8 sm:min-h-[26px] sm:py-0.5',
				indicator
					? 'transition-[color,scale]'
					: 'transition-[background-color,border-color,color,scale]',
				fullWidth ? 'whitespace-normal text-center leading-tight' : 'whitespace-nowrap',
				mono ? 'font-mono tabular-nums' : 'font-heading',
				active
					? option.disabled
						? 'border-accent/35 bg-accent-soft/75 font-semibold text-accent-hi disabled:opacity-75'
						: useNeutralActive
							? indicator
								? 'border-transparent font-semibold text-fg-primary'
								: 'border-input-border bg-surface font-semibold text-fg-primary'
							: indicator
								? 'border-transparent font-semibold text-accent-hi'
								: 'border-accent/70 bg-accent-soft font-semibold text-accent-hi'
					: 'border-transparent font-medium text-fg-secondary hover:text-fg-primary disabled:opacity-45'
			)}
		>
			{#if Icon}
				<span aria-hidden="true" class="inline-flex shrink-0">
					<Icon class="h-3.5 w-3.5 shrink-0" />
				</span>
			{/if}
			{#if fullWidth}
				{option.label}
			{:else}
				<span class="miru-reserve-bold" data-text={option.label}><span>{option.label}</span></span>
			{/if}
			{#if option.count !== undefined}
				<span
					class={cn(
						'font-mono text-xs tabular-nums',
						active
							? useNeutralActive
								? 'text-fg-secondary'
								: 'text-accent-hi'
							: 'text-fg-muted'
					)}
				>
					{option.count}
				</span>
			{/if}
			{#if option.dot}
				<span
					aria-hidden="true"
					class={cn(
						'h-1.5 w-1.5 shrink-0 rounded-full',
						option.dotTone === 'warning' ? 'bg-warning' : 'bg-primary'
					)}
				></span>
				<span class="sr-only">{option.dotLabel ?? '(unsaved changes)'}</span>
			{/if}
		</button>
	{/each}
{/snippet}

{#if fullWidth}
	<div
		bind:this={containerEl}
		{role}
		aria-label={label}
		aria-describedby={ariaDescribedby}
		data-testid={testId}
		class={cn(
			'relative grid w-full items-stretch gap-0.5 rounded-lg border p-0.5',
			variant === 'subtle' || surface === 'canvas'
				? 'border-input-border bg-canvas'
				: 'border-border bg-surface',
			className
		)}
		style:grid-template-columns={`repeat(${Math.max(1, options.length)}, minmax(0, 1fr))`}
	>
		{@render segments()}
	</div>
{:else}
	<div
		data-testid={testId}
		class={cn(
			'relative inline-flex max-w-full overflow-hidden rounded-lg border',
			variant === 'subtle' || surface === 'canvas'
				? 'border-input-border bg-canvas'
				: 'border-border bg-surface',
			className
		)}
	>
		<div
			bind:this={containerEl}
			onscroll={updateOverflow}
			{role}
			aria-label={label}
			aria-describedby={ariaDescribedby}
			class="miru-no-scrollbar relative flex max-w-full items-center gap-0.5 overflow-x-auto p-0.5"
		>
			{@render segments()}
		</div>
		<div
			aria-hidden="true"
			data-testid="segmented-scroll-left"
			data-visible={canScrollLeft ? 'true' : 'false'}
			class={cn(
				'pointer-events-none absolute inset-y-0 left-0 z-[2] flex w-14 items-center justify-start bg-gradient-to-r from-45% via-72% to-transparent transition-opacity duration-150 ease-[var(--ease-out-quart)] motion-reduce:transition-none sm:w-12',
				useCanvasSurface ? 'from-canvas via-canvas/85' : 'from-surface via-surface/85',
				canScrollLeft ? 'opacity-100' : 'opacity-0'
			)}
		>
			<button
				type="button"
				tabindex="-1"
				disabled={!canScrollLeft}
				onclick={() => scrollStrip(-1)}
				class={cn(
					'inline-flex h-full w-11 items-center justify-start pl-1.5 text-fg-secondary transition-colors duration-150 hover:text-fg-primary active:scale-95 motion-reduce:transition-none motion-reduce:active:scale-100 sm:w-7',
					canScrollLeft ? 'pointer-events-auto cursor-pointer' : 'pointer-events-none'
				)}
			>
				<ChevronLeft class="h-3.5 w-3.5 shrink-0" strokeWidth={2.25} />
			</button>
		</div>
		<div
			aria-hidden="true"
			data-testid="segmented-scroll-right"
			data-visible={canScrollRight ? 'true' : 'false'}
			class={cn(
				'pointer-events-none absolute inset-y-0 right-0 z-[2] flex w-14 items-center justify-end bg-gradient-to-l from-45% via-72% to-transparent transition-opacity duration-150 ease-[var(--ease-out-quart)] motion-reduce:transition-none sm:w-12',
				useCanvasSurface ? 'from-canvas via-canvas/85' : 'from-surface via-surface/85',
				canScrollRight ? 'opacity-100' : 'opacity-0'
			)}
		>
			<button
				type="button"
				tabindex="-1"
				disabled={!canScrollRight}
				onclick={() => scrollStrip(1)}
				class={cn(
					'inline-flex h-full w-11 items-center justify-end pr-1.5 text-fg-secondary transition-colors duration-150 hover:text-fg-primary active:scale-95 motion-reduce:transition-none motion-reduce:active:scale-100 sm:w-7',
					canScrollRight ? 'pointer-events-auto cursor-pointer' : 'pointer-events-none'
				)}
			>
				<ChevronRight class="h-3.5 w-3.5 shrink-0" strokeWidth={2.25} />
			</button>
		</div>
	</div>
{/if}
