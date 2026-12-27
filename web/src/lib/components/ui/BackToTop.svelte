<script lang="ts">
	import { onMount } from 'svelte';
	import ArrowUp from '@lucide/svelte/icons/arrow-up';
	import { prefersReducedMotion } from '$lib/motion';
	import { cn } from '$lib/utils';
	import { toastsStore } from '$stores/toasts.svelte';

	/** Minimum total scrollable distance before Back to Top is eligible (keeps short pages uncluttered). */
	const MIN_SCROLLABLE_PX = 600;
	/** Minimum scroll offset before revealing the button. */
	const MIN_SHOW_OFFSET_PX = 400;

	let visible = $state(false);
	let overlayOpen = $state(false);
	let rafId: number | null = null;
	let rafPending = false;

	function readOverlayOpen(): boolean {
		if (typeof document === 'undefined') return false;
		const body = document.body;
		if (
			body.hasAttribute('data-scroll-locked') ||
			body.style.overflow === 'hidden' ||
			body.style.overflowY === 'hidden'
		) {
			return true;
		}
		return Boolean(
			document.querySelector(
				'.miru-popover[data-state="open"], [data-state="open"][role="menu"], [data-state="open"][role="listbox"], [data-state="open"][role="dialog"]'
			)
		);
	}

	function evaluateVisibility() {
		if (typeof window === 'undefined' || typeof document === 'undefined') {
			visible = false;
			return;
		}
		if (overlayOpen || toastsStore.hasVisible) {
			visible = false;
			return;
		}
		const doc = document.documentElement;
		const clientHeight = doc.clientHeight || window.innerHeight || 0;
		const scrollHeight = doc.scrollHeight || 0;
		const maxScroll = Math.max(0, scrollHeight - clientHeight);
		if (maxScroll < MIN_SCROLLABLE_PX) {
			visible = false;
			return;
		}
		const threshold = Math.max(MIN_SHOW_OFFSET_PX, Math.round(clientHeight * 0.6));
		visible = window.scrollY >= threshold;
	}

	function scheduleEvaluate() {
		if (rafPending) return;
		if (typeof requestAnimationFrame === 'function') {
			rafPending = true;
			rafId = requestAnimationFrame(() => {
				rafPending = false;
				rafId = null;
				evaluateVisibility();
			});
		} else {
			evaluateVisibility();
		}
	}

	function scrollToTop(event: MouseEvent) {
		if (typeof window === 'undefined') return;
		window.scrollTo({
			top: 0,
			behavior: prefersReducedMotion() ? 'instant' : 'smooth'
		});
		// When activated via keyboard (detail === 0), move focus to main content so focus isn't lost as the button hides.
		if (event.detail === 0 && typeof document !== 'undefined') {
			const main = document.getElementById('main-content');
			main?.focus({ preventScroll: true });
		}
	}

	$effect(() => {
		void toastsStore.hasVisible;
		evaluateVisibility();
	});

	onMount(() => {
		if (typeof window === 'undefined' || typeof document === 'undefined') return;

		overlayOpen = readOverlayOpen();
		evaluateVisibility();

		const onScroll = () => scheduleEvaluate();
		const onResize = () => scheduleEvaluate();

		window.addEventListener('scroll', onScroll, { passive: true });
		window.addEventListener('resize', onResize, { passive: true });

		let bodyObserver: MutationObserver | null = null;
		if (typeof MutationObserver !== 'undefined') {
			bodyObserver = new MutationObserver(() => {
				overlayOpen = readOverlayOpen();
				evaluateVisibility();
			});
			bodyObserver.observe(document.body, {
				attributes: true,
				attributeFilter: ['data-scroll-locked', 'style'],
				childList: true
			});
		}

		let resizeObserver: ResizeObserver | null = null;
		if (typeof ResizeObserver !== 'undefined') {
			resizeObserver = new ResizeObserver(() => scheduleEvaluate());
			resizeObserver.observe(document.documentElement);
		}

		return () => {
			window.removeEventListener('scroll', onScroll);
			window.removeEventListener('resize', onResize);
			bodyObserver?.disconnect();
			resizeObserver?.disconnect();
			if (rafPending && rafId !== null && typeof cancelAnimationFrame === 'function') {
				cancelAnimationFrame(rafId);
			}
			rafPending = false;
			rafId = null;
		};
	});
</script>

<button
	type="button"
	data-testid="back-to-top"
	data-visible={visible ? 'true' : 'false'}
	aria-label="Back to top"
	title="Back to top"
	aria-hidden={!visible ? 'true' : undefined}
	tabindex={visible ? 0 : -1}
	onclick={scrollToTop}
	class={cn(
		'group fixed right-4 bottom-[calc(4.75rem+env(safe-area-inset-bottom,0px))] z-30 inline-flex h-11 w-11 cursor-pointer items-center justify-center rounded-full border border-border-strong bg-surface/95 text-fg-primary shadow-lg backdrop-blur-md transition-[opacity,transform,translate,scale,filter,background-color,border-color,color] duration-200 ease-[var(--ease-in-out)] hover:border-accent/60 hover:bg-surface hover:text-accent-hi active:scale-95 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:active:scale-100 md:right-6 md:bottom-6 md:h-10 md:w-10 [-webkit-tap-highlight-color:transparent]',
		visible
			? 'pointer-events-auto translate-y-0 scale-100 opacity-100 blur-none'
			: 'pointer-events-none translate-y-2.5 scale-90 opacity-0 blur-[2px] motion-reduce:translate-y-0 motion-reduce:scale-100 motion-reduce:blur-none'
	)}
>
	<ArrowUp
		aria-hidden="true"
		class="h-4 w-4 transition-[transform,translate] duration-150 ease-[var(--ease-in-out)] group-hover:-translate-y-0.5 motion-reduce:transition-none motion-reduce:group-hover:translate-y-0"
	/>
</button>
