<script lang="ts">
	import { prefersReducedMotion } from '$lib/motion';
	import { cn } from '$lib/utils';

	const DESKTOP_SCROLLBAR_QUERY = '(hover: hover) and (pointer: fine) and (forced-colors: none)';
	const INSET_PX = 4;
	const MIN_THUMB_PX = 32;
	const HIDE_DELAY_MS = 900;

	type Props = {
		target: HTMLElement | null | undefined;
		orientation?: 'vertical' | 'horizontal';
		/** Keep the thumb subtly visible at rest when scrollable (helpful for horizontal bars on mouse-only desktops). */
		alwaysVisible?: boolean;
		/** Notified whenever the target's overlay-scrollable state changes. */
		onScrollableChange?: (scrollable: boolean) => void;
	};

	let {
		target,
		orientation = 'vertical',
		alwaysVisible = false,
		onScrollableChange
	}: Props = $props();

	let enabled = $state(false);
	let scrollable = $state(false);
	let scrolling = $state(false);
	let hovering = $state(false);
	let dragging = $state(false);
	let thumbSize = $state(0);
	let thumbOffset = $state(INSET_PX);

	let thumbEl: HTMLDivElement | undefined = $state();
	let maxScroll = 0;
	let trackRange = 0;
	let lastClientSize = 0;
	let lastScrollSize = 0;
	let dragStartPos = 0;
	let dragStartScroll = 0;
	let activePointerId: number | null = null;
	let rafId: number | null = null;
	let metricsDirty = true;
	let hideTimer: ReturnType<typeof setTimeout> | null = null;

	const isHorizontal = $derived(orientation === 'horizontal');
	const activeInteraction = $derived(scrolling || hovering || dragging);
	const isOverlayScrollable = $derived(enabled && scrollable);
	const visible = $derived(isOverlayScrollable && (alwaysVisible || activeInteraction));

	$effect(() => {
		onScrollableChange?.(isOverlayScrollable);
	});

	function clearHideTimer() {
		if (hideTimer !== null) {
			clearTimeout(hideTimer);
			hideTimer = null;
		}
	}

	function scheduleHide() {
		clearHideTimer();
		hideTimer = setTimeout(() => {
			hideTimer = null;
			scrolling = false;
		}, HIDE_DELAY_MS);
	}

	function readClientSize(el: HTMLElement): number {
		return isHorizontal ? el.clientWidth : el.clientHeight;
	}

	function readScrollSize(el: HTMLElement): number {
		return isHorizontal ? el.scrollWidth : el.scrollHeight;
	}

	function readScrollPos(el: HTMLElement): number {
		return isHorizontal ? el.scrollLeft : el.scrollTop;
	}

	function syncMetrics(el: HTMLElement) {
		const clientSize = readClientSize(el);
		const scrollSize = readScrollSize(el);
		lastClientSize = clientSize;
		lastScrollSize = scrollSize;
		const nextMax = Math.max(0, scrollSize - clientSize);
		maxScroll = nextMax;

		if (nextMax <= 1 || clientSize <= INSET_PX * 2) {
			scrollable = false;
			trackRange = 0;
			thumbSize = 0;
			thumbOffset = INSET_PX;
			scrolling = false;
			clearHideTimer();
			return;
		}

		scrollable = true;
		const trackSize = clientSize - INSET_PX * 2;
		const nextThumbSize = Math.min(
			trackSize,
			Math.max(MIN_THUMB_PX, Math.round((clientSize / scrollSize) * trackSize))
		);
		trackRange = Math.max(1, trackSize - nextThumbSize);
		const clamped = Math.min(nextMax, Math.max(0, readScrollPos(el)));
		thumbSize = nextThumbSize;
		thumbOffset = INSET_PX + Math.round((clamped / nextMax) * trackRange);
	}

	function syncThumbPosition(el: HTMLElement) {
		if (
			!scrollable ||
			maxScroll <= 0 ||
			readScrollSize(el) !== lastScrollSize ||
			readClientSize(el) !== lastClientSize
		) {
			syncMetrics(el);
			return;
		}
		const clamped = Math.min(maxScroll, Math.max(0, readScrollPos(el)));
		thumbOffset = INSET_PX + Math.round((clamped / maxScroll) * trackRange);
	}

	function scheduleSync(el: HTMLElement, fullMetrics = true) {
		if (fullMetrics) metricsDirty = true;
		if (rafId !== null) return;
		if (typeof requestAnimationFrame === 'function') {
			rafId = requestAnimationFrame(() => {
				rafId = null;
				if (metricsDirty) {
					metricsDirty = false;
					syncMetrics(el);
				} else {
					syncThumbPosition(el);
				}
			});
		} else {
			if (metricsDirty) {
				metricsDirty = false;
				syncMetrics(el);
			} else {
				syncThumbPosition(el);
			}
		}
	}

	function handleTrackPointerDown(e: PointerEvent) {
		if (!target || e.button !== 0 || e.target === thumbEl || !scrollable) return;
		e.preventDefault();
		const railRect = (e.currentTarget as HTMLElement).getBoundingClientRect();
		const localPos = isHorizontal ? e.clientX - railRect.left : e.clientY - railRect.top;
		const targetThumbOffset = Math.min(
			INSET_PX + trackRange,
			Math.max(INSET_PX, localPos - thumbSize / 2)
		);
		const ratio = (targetThumbOffset - INSET_PX) / trackRange;
		const nextScroll = Math.round(ratio * maxScroll);
		const behavior = prefersReducedMotion() ? 'auto' : 'smooth';
		if (isHorizontal) {
			target.scrollTo({ left: nextScroll, behavior });
		} else {
			target.scrollTo({ top: nextScroll, behavior });
		}
		scrolling = true;
		scheduleHide();
	}

	function handleThumbPointerDown(e: PointerEvent) {
		if (!target || e.button !== 0 || !scrollable) return;
		e.preventDefault();
		e.stopPropagation();
		dragging = true;
		activePointerId = e.pointerId;
		dragStartPos = isHorizontal ? e.clientX : e.clientY;
		dragStartScroll = readScrollPos(target);
		clearHideTimer();
		thumbEl?.setPointerCapture?.(e.pointerId);
	}

	function handleThumbPointerMove(e: PointerEvent) {
		if (!target || !dragging || e.pointerId !== activePointerId) return;
		const delta = (isHorizontal ? e.clientX : e.clientY) - dragStartPos;
		const nextPos = Math.min(
			maxScroll,
			Math.max(0, dragStartScroll + (delta / trackRange) * maxScroll)
		);
		if (isHorizontal) {
			target.scrollLeft = nextPos;
		} else {
			target.scrollTop = nextPos;
		}
	}

	function endDrag(e: PointerEvent) {
		if (!dragging || (activePointerId !== null && e.pointerId !== activePointerId)) return;
		dragging = false;
		if (activePointerId !== null) {
			try {
				thumbEl?.releasePointerCapture?.(activePointerId);
			} catch {
				// Ignore if capture was already released.
			}
			activePointerId = null;
		}
		if (!hovering) {
			scrolling = true;
			scheduleHide();
		}
	}

	$effect(() => {
		const el = target;
		void isHorizontal;
		if (!el || typeof window === 'undefined' || typeof window.matchMedia !== 'function') {
			enabled = false;
			scrollable = false;
			return;
		}

		const mq = window.matchMedia(DESKTOP_SCROLLBAR_QUERY);
		const updateEnabled = () => {
			enabled = mq.matches;
			if (enabled) syncMetrics(el);
			else {
				scrollable = false;
				scrolling = false;
				clearHideTimer();
			}
		};
		updateEnabled();

		const onScroll = () => {
			if (!enabled) return;
			scheduleSync(el, false);
			scrolling = true;
			if (!dragging && !hovering) scheduleHide();
		};

		const onResize = () => {
			if (!enabled) return;
			scheduleSync(el, true);
		};

		mq.addEventListener?.('change', updateEnabled);
		el.addEventListener('scroll', onScroll, { passive: true });
		window.addEventListener('resize', onResize, { passive: true });

		let resizeObserver: ResizeObserver | null = null;
		const observedChildren = new Set<Element>();
		const syncObservedChildren = () => {
			if (!resizeObserver) return;
			const current = new Set(Array.from(el.children));
			for (const prev of observedChildren) {
				if (!current.has(prev)) {
					resizeObserver.unobserve(prev);
					observedChildren.delete(prev);
				}
			}
			for (const child of current) {
				if (!observedChildren.has(child)) {
					resizeObserver.observe(child);
					observedChildren.add(child);
				}
			}
		};

		if (typeof ResizeObserver !== 'undefined') {
			resizeObserver = new ResizeObserver(() => {
				if (enabled) scheduleSync(el, true);
			});
			resizeObserver.observe(el);
			syncObservedChildren();
		}

		let mutationObserver: MutationObserver | null = null;
		if (typeof MutationObserver !== 'undefined') {
			mutationObserver = new MutationObserver(() => {
				syncObservedChildren();
				if (enabled) scheduleSync(el, true);
			});
			mutationObserver.observe(el, { childList: true });
		}

		return () => {
			clearHideTimer();
			if (rafId !== null && typeof cancelAnimationFrame === 'function') {
				cancelAnimationFrame(rafId);
				rafId = null;
			}
			mq.removeEventListener?.('change', updateEnabled);
			el.removeEventListener('scroll', onScroll);
			window.removeEventListener('resize', onResize);
			resizeObserver?.disconnect();
			observedChildren.clear();
			mutationObserver?.disconnect();
		};
	});
</script>

{#if enabled && scrollable}
	<!-- Pointer-only visual overlay scrollbar matching PageScrollbar; keyboard & AT scroll the native container directly. -->
	<!-- svelte-ignore a11y_no_static_element_interactions -->
	<div
		aria-hidden="true"
		data-orientation={orientation}
		data-visible={visible ? 'true' : 'false'}
		onpointerenter={() => (hovering = true)}
		onpointerleave={() => {
			hovering = false;
			if (!dragging && scrolling) scheduleHide();
		}}
		onpointerdown={handleTrackPointerDown}
		class={cn(
			'absolute z-10 select-none',
			isHorizontal ? 'inset-x-0 bottom-0 h-3.5' : 'inset-y-0 right-0 w-3.5'
		)}
	>
		<!-- svelte-ignore a11y_no_static_element_interactions -->
		<div
			bind:this={thumbEl}
			onpointerdown={handleThumbPointerDown}
			onpointermove={handleThumbPointerMove}
			onpointerup={endDrag}
			onpointercancel={endDrag}
			style:width={isHorizontal ? `${thumbSize}px` : undefined}
			style:height={isHorizontal ? undefined : `${thumbSize}px`}
			style:transform={isHorizontal
				? `translate3d(${thumbOffset}px, 0, 0)`
				: `translate3d(0, ${thumbOffset}px, 0)`}
			class={cn(
				'absolute rounded-full ease-[var(--ease-out-quart)] motion-reduce:transition-none',
				isHorizontal
					? 'bottom-[3px] left-0 transition-[opacity,height,background-color]'
					: 'top-0 right-[3px] transition-[opacity,width,background-color]',
				visible
					? activeInteraction
						? 'opacity-100 duration-150'
						: 'opacity-75 duration-200'
					: 'pointer-events-none opacity-0 duration-300',
				dragging
					? isHorizontal
						? 'h-2 cursor-grabbing bg-fg-secondary/85'
						: 'w-2 cursor-grabbing bg-fg-secondary/85'
					: hovering
						? isHorizontal
							? 'h-2 cursor-grab bg-fg-muted/70'
							: 'w-2 cursor-grab bg-fg-muted/70'
						: isHorizontal
							? 'h-1.5 bg-fg-muted/45'
							: 'w-1.5 bg-fg-muted/45'
			)}
		></div>
	</div>
{/if}
