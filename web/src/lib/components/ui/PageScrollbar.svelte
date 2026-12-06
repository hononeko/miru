<script lang="ts">
	import { onMount } from 'svelte';
	import { prefersReducedMotion } from '$lib/motion';
	import { cn } from '$lib/utils';

	const DESKTOP_SCROLLBAR_QUERY = '(hover: hover) and (pointer: fine) and (forced-colors: none)';
	const INSET_PX = 4;
	const MIN_THUMB_PX = 36;
	const HIDE_DELAY_MS = 900;

	let enabled = $state(false);
	let scrollable = $state(false);
	let scrollLocked = $state(false);
	let scrolling = $state(false);
	let hovering = $state(false);
	let dragging = $state(false);
	let thumbHeight = $state(0);
	let thumbTop = $state(INSET_PX);

	let thumbEl: HTMLDivElement | undefined = $state();
	let maxScroll = 0;
	let trackRange = 0;
	let lastScrollY = 0;
	let dragStartY = 0;
	let dragStartScrollY = 0;
	let activePointerId: number | null = null;
	let rafId: number | null = null;
	let metricsDirty = true;
	let hideTimer: ReturnType<typeof setTimeout> | null = null;

	const visible = $derived(enabled && scrollable && !scrollLocked && (scrolling || hovering || dragging));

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

	function readScrollLocked(): boolean {
		const body = document.body;
		return body.hasAttribute('data-scroll-locked') || body.style.overflow === 'hidden' || body.style.overflowY === 'hidden';
	}

	function syncMetrics() {
		const doc = document.documentElement;
		const clientHeight = doc.clientHeight;
		const scrollHeight = doc.scrollHeight;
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
		const clampedY = Math.min(nextMax, Math.max(0, window.scrollY));
		thumbHeight = nextThumbHeight;
		thumbTop = INSET_PX + Math.round((clampedY / nextMax) * trackRange);
	}

	function syncThumbPosition() {
		if (!scrollable || maxScroll <= 0) return;
		const clampedY = Math.min(maxScroll, Math.max(0, window.scrollY));
		thumbTop = INSET_PX + Math.round((clampedY / maxScroll) * trackRange);
	}

	function scheduleSync(fullMetrics = true) {
		if (fullMetrics) metricsDirty = true;
		if (rafId !== null) return;
		if (typeof requestAnimationFrame === 'function') {
			rafId = requestAnimationFrame(() => {
				rafId = null;
				if (metricsDirty) {
					metricsDirty = false;
					syncMetrics();
				} else {
					syncThumbPosition();
				}
			});
		} else {
			if (metricsDirty) {
				metricsDirty = false;
				syncMetrics();
			} else {
				syncThumbPosition();
			}
		}
	}

	function handleTrackPointerDown(event: PointerEvent) {
		if (event.button !== 0 || !scrollable || scrollLocked || maxScroll <= 0) return;
		const trackEl = event.currentTarget as HTMLElement;
		const rect = trackEl.getBoundingClientRect();
		const targetThumbTop = event.clientY - rect.top - thumbHeight / 2;
		const ratio = Math.min(1, Math.max(0, (targetThumbTop - INSET_PX) / Math.max(1, trackRange)));
		window.scrollTo({
			top: Math.round(ratio * maxScroll),
			behavior: prefersReducedMotion() ? 'instant' : 'smooth'
		});
		scrolling = true;
		scheduleHide();
	}

	function handleThumbPointerDown(event: PointerEvent) {
		if (event.button !== 0 || !scrollable || scrollLocked || maxScroll <= 0) return;
		event.stopPropagation();
		event.preventDefault();
		dragging = true;
		scrolling = true;
		clearHideTimer();
		dragStartY = event.clientY;
		dragStartScrollY = window.scrollY;
		activePointerId = event.pointerId;
		thumbEl?.setPointerCapture?.(event.pointerId);
	}

	function handleThumbPointerMove(event: PointerEvent) {
		if (!dragging || activePointerId !== event.pointerId || maxScroll <= 0 || trackRange <= 0) return;
		const deltaY = event.clientY - dragStartY;
		const nextScrollY = Math.min(
			maxScroll,
			Math.max(0, dragStartScrollY + (deltaY / trackRange) * maxScroll)
		);
		window.scrollTo({ top: nextScrollY, behavior: 'instant' });
		thumbTop = INSET_PX + Math.round((nextScrollY / maxScroll) * trackRange);
	}

	function endDrag(event: PointerEvent) {
		if (!dragging || activePointerId !== event.pointerId) return;
		dragging = false;
		activePointerId = null;
		if (thumbEl?.hasPointerCapture?.(event.pointerId)) {
			thumbEl.releasePointerCapture(event.pointerId);
		}
		scheduleHide();
	}

	onMount(() => {
		if (typeof window === 'undefined' || typeof window.matchMedia !== 'function') return;

		const mq = window.matchMedia(DESKTOP_SCROLLBAR_QUERY);
		enabled = mq.matches;
		scrollLocked = readScrollLocked();
		lastScrollY = window.scrollY;
		if (enabled) syncMetrics();

		const onMediaChange = (e: MediaQueryListEvent) => {
			enabled = e.matches;
			if (enabled) {
				syncMetrics();
			} else {
				scrolling = false;
				hovering = false;
				dragging = false;
				clearHideTimer();
			}
		};
		mq.addEventListener('change', onMediaChange);

		const onScroll = () => {
			if (!enabled || scrollLocked) return;
			const currentY = window.scrollY;
			if (Math.abs(currentY - lastScrollY) >= 0.5) {
				lastScrollY = currentY;
				scrolling = true;
				if (!dragging) scheduleHide();
			}
			scheduleSync(false);
		};

		const onResize = () => {
			if (!enabled) return;
			lastScrollY = window.scrollY;
			scheduleSync();
		};

		window.addEventListener('scroll', onScroll, { passive: true });
		window.addEventListener('resize', onResize, { passive: true });

		let resizeObserver: ResizeObserver | null = null;
		if (typeof ResizeObserver !== 'undefined') {
			resizeObserver = new ResizeObserver(() => {
				if (!enabled) return;
				scheduleSync();
			});
			resizeObserver.observe(document.documentElement);
			resizeObserver.observe(document.body);
		}

		let mutationObserver: MutationObserver | null = null;
		if (typeof MutationObserver !== 'undefined') {
			mutationObserver = new MutationObserver(() => {
				const locked = readScrollLocked();
				scrollLocked = locked;
				if (locked) {
					scrolling = false;
					hovering = false;
					dragging = false;
					clearHideTimer();
				} else if (enabled) {
					scheduleSync();
				}
			});
			mutationObserver.observe(document.body, {
				attributes: true,
				attributeFilter: ['data-scroll-locked', 'style']
			});
		}

		return () => {
			clearHideTimer();
			if (rafId !== null && typeof cancelAnimationFrame === 'function') {
				cancelAnimationFrame(rafId);
				rafId = null;
			}
			mq.removeEventListener('change', onMediaChange);
			window.removeEventListener('scroll', onScroll);
			window.removeEventListener('resize', onResize);
			resizeObserver?.disconnect();
			mutationObserver?.disconnect();
		};
	});
</script>

{#if enabled && scrollable && !scrollLocked}
	<!-- Pointer-only visual overlay scrollbar; keyboard and assistive technologies scroll the native viewport directly. -->
	<!-- svelte-ignore a11y_no_static_element_interactions -->
	<div
		aria-hidden="true"
		data-testid="page-scrollbar"
		data-visible={visible ? 'true' : 'false'}
		onpointerenter={() => (hovering = true)}
		onpointerleave={() => (hovering = false)}
		onpointerdown={handleTrackPointerDown}
		class="fixed inset-y-0 right-0 z-30 w-3.5 select-none"
	>
		<!-- svelte-ignore a11y_no_static_element_interactions -->
		<div
			bind:this={thumbEl}
			data-testid="page-scrollbar-thumb"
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
