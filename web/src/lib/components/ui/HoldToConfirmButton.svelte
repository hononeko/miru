<script lang="ts" module>
	/** Default hold duration in milliseconds before a destructive confirmation fires. */
	export const HOLD_TO_CONFIRM_DURATION_MS = 1100;

	export type HoldConfirmStatus = 'idle' | 'holding' | 'armed' | 'released' | 'busy';
</script>

<script lang="ts">
	import Loader2 from '@lucide/svelte/icons/loader-2';
	import { onDestroy } from 'svelte';
	import { easeInQuad } from '$lib/motion';
	import { cn } from '$lib/utils';

	const SHORT_PRESS_THRESHOLD_MS = 250;

	type Props = {
		label: string;
		/** Label shown after a single click/tap arms the accessible two-click fallback */
		armedLabel?: string;
		busyLabel: string;
		busy: boolean;
		durationMs?: number;
		disabled?: boolean;
		describedBy?: string;
		onstatuschange?: (status: HoldConfirmStatus) => void;
		onconfirm: () => void;
		class?: string;
	};

	let {
		label,
		armedLabel,
		busyLabel,
		busy,
		durationMs = HOLD_TO_CONFIRM_DURATION_MS,
		disabled = false,
		describedBy,
		onstatuschange,
		onconfirm,
		class: className = ''
	}: Props = $props();

	let buttonEl = $state<HTMLButtonElement | null>(null);
	let holding = $state(false);
	let armed = $state(false);
	let progress = $state(0);
	let completed = $state(false);

	let holdStartMs = 0;
	let rafId: number | null = null;
	let timerId: ReturnType<typeof setTimeout> | null = null;
	let activePointerId: number | null = null;
	let activeKey: ' ' | 'Enter' | null = null;
	let suppressNextClick = false;
	let wasBusy = false;

	const isLocked = $derived(busy || completed);
	const fillProgress = $derived(isLocked ? 1 : progress);
	const resolvedArmedLabel = $derived.by(() => {
		if (armedLabel) return armedLabel;
		const stripped = label.replace(/^hold to\s+/i, '').trim();
		return stripped ? `Click again to ${stripped}` : 'Click again to confirm';
	});

	function nowMs(): number {
		return typeof performance !== 'undefined' ? performance.now() : Date.now();
	}

	function notifyStatus(next: HoldConfirmStatus) {
		onstatuschange?.(next);
	}

	$effect(() => {
		if (wasBusy && !busy) {
			completed = false;
			progress = 0;
			holding = false;
			armed = false;
			suppressNextClick = false;
			notifyStatus('idle');
		}
		wasBusy = busy;
	});

	function clearTimers() {
		if (timerId !== null) {
			clearTimeout(timerId);
			timerId = null;
		}
		if (rafId !== null && typeof cancelAnimationFrame === 'function') {
			cancelAnimationFrame(rafId);
			rafId = null;
		}
	}

	function releasePointerCaptureIfHeld() {
		if (activePointerId !== null && buttonEl && typeof buttonEl.releasePointerCapture === 'function') {
			try {
				if (typeof buttonEl.hasPointerCapture !== 'function' || buttonEl.hasPointerCapture(activePointerId)) {
					buttonEl.releasePointerCapture(activePointerId);
				}
			} catch {
				// Ignore if pointer capture was already released by the browser.
			}
		}
		activePointerId = null;
	}

	function cancelHold(reportReleased = false) {
		if (!holding) return;
		clearTimers();
		releasePointerCaptureIfHeld();
		activeKey = null;
		holding = false;
		progress = 0;
		if (reportReleased) {
			armed = false;
			notifyStatus('released');
		}
	}

	function triggerConfirm(fromHold: boolean) {
		clearTimers();
		releasePointerCaptureIfHeld();
		activeKey = null;
		holding = false;
		armed = false;
		progress = 1;
		completed = true;
		if (fromHold) {
			suppressNextClick = true;
		}
		notifyStatus('busy');
		onconfirm();
		queueMicrotask(() => {
			if (!busy) {
				completed = false;
				progress = 0;
				notifyStatus('idle');
			}
		});
	}

	function startHold() {
		if (holding || isLocked || disabled) return;
		const effectiveDuration = Math.max(50, durationMs);
		holding = true;
		progress = 0;
		holdStartMs = nowMs();
		notifyStatus('holding');

		timerId = setTimeout(() => triggerConfirm(true), effectiveDuration);

		if (typeof requestAnimationFrame === 'function') {
			const tick = () => {
				if (!holding) return;
				const elapsed = Math.min(1, Math.max(0, (nowMs() - holdStartMs) / effectiveDuration));
				progress = easeInQuad(elapsed);
				if (elapsed < 1) {
					rafId = requestAnimationFrame(tick);
				} else {
					rafId = null;
				}
			};
			rafId = requestAnimationFrame(tick);
		}
	}

	function handlePointerDown(e: PointerEvent) {
		if (disabled || isLocked) return;
		if (e.pointerType === 'mouse' && e.button !== 0) return;
		suppressNextClick = false;
		activePointerId = e.pointerId;
		if (typeof e.currentTarget === 'object' && e.currentTarget && 'setPointerCapture' in e.currentTarget) {
			try {
				(e.currentTarget as HTMLButtonElement).setPointerCapture(e.pointerId);
			} catch {
				// Synthetic PointerEvents in tests may not have an active pointer id.
			}
		}
		startHold();
	}

	function handlePointerMove(e: PointerEvent) {
		if (!holding || activePointerId !== e.pointerId || !buttonEl) return;
		const rect = buttonEl.getBoundingClientRect();
		if (rect.width === 0 && rect.height === 0) return;
		const margin = e.pointerType === 'touch' ? 28 : 12;
		const outside =
			e.clientX < rect.left - margin ||
			e.clientX > rect.right + margin ||
			e.clientY < rect.top - margin ||
			e.clientY > rect.bottom + margin;
		if (outside) {
			suppressNextClick = true;
			cancelHold(true);
		}
	}

	function handlePointerEnd(e: PointerEvent) {
		if (activePointerId !== null && e.pointerId !== activePointerId) return;
		if (!holding) return;
		const elapsed = nowMs() - holdStartMs;
		if (e.type === 'pointerup' && elapsed < SHORT_PRESS_THRESHOLD_MS) {
			// Quick click/tap: cancel hold quietly and let the trailing click event arm or confirm.
			cancelHold(false);
			return;
		}
		suppressNextClick = true;
		cancelHold(true);
	}

	function handleKeyDown(e: KeyboardEvent) {
		if (disabled || isLocked) return;
		if (e.key !== ' ' && e.key !== 'Enter') return;
		e.preventDefault();
		if (e.repeat || activeKey !== null) return;
		activeKey = e.key;
		startHold();
	}

	function handleKeyUp(e: KeyboardEvent) {
		if (activeKey === null || e.key !== activeKey) return;
		e.preventDefault();
		if (!holding) {
			activeKey = null;
			return;
		}
		const elapsed = nowMs() - holdStartMs;
		if (elapsed < SHORT_PRESS_THRESHOLD_MS) {
			cancelHold(false);
			if (armed) {
				triggerConfirm(false);
			} else {
				armed = true;
				notifyStatus('armed');
			}
			return;
		}
		cancelHold(true);
	}

	function handleClick(e: MouseEvent) {
		e.preventDefault();
		if (disabled || isLocked) return;
		if (suppressNextClick) {
			suppressNextClick = false;
			return;
		}
		if (armed) {
			triggerConfirm(false);
		} else {
			armed = true;
			notifyStatus('armed');
		}
	}

	function handleBlur() {
		if (holding) {
			cancelHold(false);
		}
	}

	function handleContextMenu(e: MouseEvent) {
		if (holding) e.preventDefault();
	}

	onDestroy(() => {
		clearTimers();
		activePointerId = null;
		activeKey = null;
	});
</script>

<button
	bind:this={buttonEl}
	type="button"
	{disabled}
	aria-disabled={disabled || isLocked ? 'true' : undefined}
	aria-busy={busy || undefined}
	aria-describedby={describedBy}
	data-hold-to-confirm="true"
	data-holding={holding ? 'true' : undefined}
	data-armed={armed ? 'true' : undefined}
	data-hold-progress={fillProgress.toFixed(2)}
	onpointerdown={handlePointerDown}
	onpointermove={handlePointerMove}
	onpointerup={handlePointerEnd}
	onpointercancel={handlePointerEnd}
	onlostpointercapture={() => cancelHold(false)}
	onkeydown={handleKeyDown}
	onkeyup={handleKeyUp}
	onblur={handleBlur}
	onclick={handleClick}
	oncontextmenu={handleContextMenu}
	class={cn(
		'relative isolate flex min-h-11 w-full cursor-pointer items-center justify-center overflow-hidden rounded-lg border bg-danger-soft px-3.5 py-2 text-center font-heading text-xs leading-snug font-semibold text-[var(--hold-confirm-fg)] select-none touch-none transition-[border-color,background-color,scale] duration-150 ease-[var(--ease-out-quart)] focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring disabled:pointer-events-none disabled:cursor-default aria-disabled:cursor-default motion-reduce:transition-none md:min-h-9',
		isLocked
			? 'hold-confirm-busy border-danger'
			: holding
				? 'scale-[0.985] border-danger motion-reduce:scale-100'
				: armed
					? 'border-danger bg-[var(--hold-confirm-fill)]'
					: 'border-danger/70 hover:border-danger hover:bg-[color-mix(in_srgb,var(--destructive)_12%,var(--destructive-soft))]',
		className
	)}
>
	<span
		aria-hidden="true"
		data-hold-fill="true"
		class={cn(
			'pointer-events-none absolute inset-0 origin-left bg-[var(--hold-confirm-fill)] will-change-transform',
			!holding && !isLocked && 'transition-transform duration-[220ms] ease-[cubic-bezier(0.22,1,0.36,1)] motion-reduce:transition-none'
		)}
		style:transform={`scaleX(${fillProgress})`}
	></span>

	<!-- High-contrast WCAG 1.4.11 (>= 4.6:1) progress rail along the top edge so a mobile thumb never obscures it -->
	<span
		aria-hidden="true"
		data-hold-rail="true"
		class={cn(
			'pointer-events-none absolute inset-x-0 top-0 h-[3px] origin-left bg-danger will-change-transform',
			!holding && !isLocked && 'transition-transform duration-[220ms] ease-[cubic-bezier(0.22,1,0.36,1)] motion-reduce:transition-none'
		)}
		style:transform={`scaleX(${armed && !holding && !isLocked ? 1 : fillProgress})`}
	></span>

	{#if isLocked}
		<span class="relative z-10 inline-flex items-center justify-center gap-1.5">
			<Loader2 class="h-3.5 w-3.5 shrink-0 animate-spin motion-reduce:animate-none" aria-hidden="true" />
			<span>{busyLabel}</span>
		</span>
	{:else}
		<span class="relative z-10 inline-flex items-center justify-center gap-1.5">
			{armed ? resolvedArmedLabel : label}
		</span>
	{/if}
</button>

<style>
	@keyframes miru-progress-flow {
		0% {
			opacity: 0;
			transform: translateX(-110%);
		}
		15% {
			opacity: 1;
		}
		75% {
			opacity: 1;
		}
		100% {
			opacity: 0;
			transform: translateX(120%);
		}
	}

	.hold-confirm-busy::after {
		content: '';
		position: absolute;
		inset: 0;
		z-index: 5;
		pointer-events: none;
		background: linear-gradient(
			90deg,
			transparent 0%,
			var(--hold-confirm-shimmer) 50%,
			transparent 100%
		);
		animation: miru-progress-flow 1.4s cubic-bezier(0.4, 0, 0.2, 1) infinite;
	}

	:global(:root[data-motion='reduced']) .hold-confirm-busy::after {
		animation: none !important;
		display: none !important;
	}

	@media (prefers-reduced-motion: reduce) {
		:global(:root:not([data-motion='full'])) .hold-confirm-busy::after {
			animation: none !important;
			display: none !important;
		}
	}
</style>
