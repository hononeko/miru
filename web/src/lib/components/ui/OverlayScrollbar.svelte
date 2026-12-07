<script lang="ts">
	import { prefersReducedMotion } from '$lib/motion';
	import { cn } from '$lib/utils';

	const DESKTOP_SCROLLBAR_QUERY = '(hover: hover) and (pointer: fine) and (forced-colors: none)';
	const INSET_PX = 4;
	const MIN_THUMB_PX = 32;
	const HIDE_DELAY_MS = 900;

	type Props = {
		target: HTMLElement | null | undefined;
	};

	let { target }: Props = $props();

	let enabled = $state(false);
	let scrollable = $state(false);
	let scrolling = $state(false);
	let hovering = $state(false);
	let dragging = $state(false);
	let thumbHeight = $state(0);
	let thumbTop = $state(INSET_PX);

	let thumbEl: HTMLDivElement | undefined = $state();
	let maxScroll = 0;
	let trackRange = 0;
	let lastClientHeight = 0;
	let lastScrollHeight = 0;
	let dragStartY = 0;
	let dragStartScrollTop = 0;
	let activePointerId: number | null = null;
	let rafId: number | null = null;
	let metricsDirty = true;
	let hideTimer: ReturnType<typeof setTimeout> | null = null;

	const visible = $derived(enabled && scrollable && (scrolling || hovering || dragging));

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

	function syncMetrics(el: HTMLElement) {
		const clientHeight = el.clientHeight;
		const scrollHeight = el.scrollHeight;
		lastClientHeight = clientHeight;
		lastScrollHeight = scrollHeight;
		const nextMax = Math.max(0, scrollHeight - clientHeight);
		maxScroll = nextMax;

		if (nextMax <= 1 || clientHeight <= INSET_PX * 2) {
			scrollable = false;
			trackRange = 0;
			thumbHeight = 0;
			thumbTop = INSET_PX;
			scrolling = false;
			clearHideTimer();
			return;
		}

		scrollable = true;
		const trackHeight = clientHeight - INSET_PX * 2;
		const nextThumbHeight = Math.min(
			trackHeight,
			Math.max(MIN_THUMB_PX, Math.round((clientHeight / scrollHeight) * trackHeight))
		);
		trackRange = Math.max(1, trackHeight - nextThumbHeight);
		const clamped = Math.min(nextMax, Math.max(0, el.scrollTop));
		thumbHeight = nextThumbHeight;
		thumbTop = INSET_PX + Math.round((clamped / nextMax) * trackRange);
	}

	function syncThumbPosition(el: HTMLElement) {
		if (
			!scrollable ||
			maxScroll <= 0 ||
			el.scrollHeight !== lastScrollHeight ||
			el.clientHeight !== lastClientHeight
		) {
			syncMetrics(el);
			return;
		}
		const clamped = Math.min(maxScroll, Math.max(0, el.scrollTop));
		thumbTop = INSET_PX + Math.round((clamped / maxScroll) * trackRange);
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
		const localY = e.clientY - railRect.top;
		const targetThumbTop = Math.min(
			INSET_PX + trackRange,
			Math.max(INSET_PX, localY - thumbHeight / 2)
		);
		const ratio = (targetThumbTop - INSET_PX) / trackRange;
		target.scrollTo({
			top: Math.round(ratio * maxScroll),
			behavior: prefersReducedMotion() ? 'auto' : 'smooth'
		});
		scrolling = true;
		scheduleHide();
	}

	function handleThumbPointerDown(e: PointerEvent) {
		if (!target || e.button !== 0 || !scrollable) return;
		e.preventDefault();
		e.stopPropagation();
		dragging = true;
		activePointerId = e.pointerId;
		dragStartY = e.clientY;
		dragStartScrollTop = target.scrollTop;
		clearHideTimer();
		thumbEl?.setPointerCapture?.(e.pointerId);
	}

	function handleThumbPointerMove(e: PointerEvent) {
		if (!target || !dragging || e.pointerId !== activePointerId) return;
		const deltaY = e.clientY - dragStartY;
		const nextTop = Math.min(
			maxScroll,
			Math.max(0, dragStartScrollTop + (deltaY / trackRange) * maxScroll)
		);
		target.scrollTop = nextTop;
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
		data-visible={visible ? 'true' : 'false'}
		onpointerenter={() => (hovering = true)}
		onpointerleave={() => {
			hovering = false;
			if (!dragging && scrolling) scheduleHide();
		}}
		onpointerdown={handleTrackPointerDown}
		class="absolute inset-y-0 right-0 z-10 w-3.5 select-none"
	>
		<!-- svelte-ignore a11y_no_static_element_interactions -->
		<div
			bind:this={thumbEl}
			onpointerdown={handleThumbPointerDown}
			onpointermove={handleThumbPointerMove}
			onpointerup={endDrag}
			onpointercancel={endDrag}
			style:height={`${thumbHeight}px`}
			style:transform={`translate3d(0, ${thumbTop}px, 0)`}
			class={cn(
				'absolute top-0 right-[3px] rounded-full transition-[opacity,width,background-color] ease-[var(--ease-out-quart)] motion-reduce:transition-none',
				visible ? 'opacity-100 duration-150' : 'pointer-events-none opacity-0 duration-300',
				dragging
					? 'w-2 cursor-grabbing bg-fg-secondary/85'
					: hovering
						? 'w-2 cursor-grab bg-fg-muted/70'
						: 'w-1.5 bg-fg-muted/45'
			)}
		></div>
	</div>
{/if}
