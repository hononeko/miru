<script lang="ts">
	import { onDestroy, tick } from 'svelte';
	import { flip } from 'svelte/animate';
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import CheckCircle2 from '@lucide/svelte/icons/check-circle-2';
	import ChevronRight from '@lucide/svelte/icons/chevron-right';
	import CircleAlert from '@lucide/svelte/icons/circle-alert';
	import Info from '@lucide/svelte/icons/info';
	import RotateCcw from '@lucide/svelte/icons/rotate-ccw';
	import X from '@lucide/svelte/icons/x';
	import { miruFlip, prefersReducedMotion, toastIn, toastOut } from '$lib/motion';
	import { cn } from '$lib/utils';
	import { MOBILE_VIEWPORT_QUERY, useMediaQuery } from '$lib/viewport';
	import { toastsStore, type ToastItem, type ToastTone } from '$stores/toasts.svelte';

	const MAX_DESKTOP_VISIBLE = 3;
	const MAX_MOBILE_VISIBLE = 2;
	const POPOVER_EXIT_GRACE_MS = 180;
	const POPOVER_REDUCED_EXIT_GRACE_MS = 95;

	const isMobileViewport = useMediaQuery(MOBILE_VIEWPORT_QUERY);
	const isMobile = $derived(isMobileViewport.current);
	const edge = $derived<'top' | 'bottom'>(isMobile ? 'top' : 'bottom');
	const maxVisible = $derived(isMobile ? MAX_MOBILE_VISIBLE : MAX_DESKTOP_VISIBLE);

	const visibleToasts = $derived.by(() => {
		const all = toastsStore.items;
		if (all.length <= maxVisible) {
			return isMobile ? [...all].reverse() : all;
		}
		const slice = all.slice(-maxVisible);
		return isMobile ? [...slice].reverse() : slice;
	});
	const overflowCount = $derived(Math.max(0, toastsStore.items.length - maxVisible));
	const hasAny = $derived(toastsStore.items.length > 0);
	const timersPaused = $derived(toastsStore.isPaused);

	let viewportEl = $state<HTMLDivElement | null>(null);
	let hideTimer: ReturnType<typeof setTimeout> | null = null;
	let popoverSupported = $state(false);
	let priorFocusEl: HTMLElement | null = null;

	function supportsManualPopover(el: HTMLElement | null): boolean {
		return Boolean(
			el &&
				typeof (el as HTMLElement & { showPopover?: () => void }).showPopover === 'function' &&
				typeof (el as HTMLElement & { hidePopover?: () => void }).hidePopover === 'function'
		);
	}

	function clearHideTimer() {
		if (hideTimer !== null) {
			clearTimeout(hideTimer);
			hideTimer = null;
		}
	}

	function openTopLayer(el: HTMLElement) {
		try {
			if (!el.matches(':popover-open')) {
				el.showPopover();
			}
		} catch {
			// Ignore unsupported or detached DOM states
		}
	}

	function closeTopLayer(el: HTMLElement) {
		try {
			if (el.matches(':popover-open')) {
				el.hidePopover();
			}
		} catch {
			// Ignore unsupported or detached DOM states
		}
	}

	$effect(() => {
		const el = viewportEl;
		const shouldOpen = hasAny;
		const supported = supportsManualPopover(el);
		popoverSupported = supported;
		if (!el || !supported) return;

		if (shouldOpen) {
			clearHideTimer();
			openTopLayer(el);
		} else {
			clearHideTimer();
			// Wait for `toastOut` (150ms normal, 80ms reduced-motion opacity fade) before closing top-layer.
			const delay = prefersReducedMotion() ? POPOVER_REDUCED_EXIT_GRACE_MS : POPOVER_EXIT_GRACE_MS;
			hideTimer = setTimeout(() => {
				hideTimer = null;
				if (!toastsStore.hasVisible && viewportEl) {
					closeTopLayer(viewportEl);
				}
			}, delay);
		}
	});

	onDestroy(() => {
		clearHideTimer();
		priorFocusEl = null;
		if (viewportEl && supportsManualPopover(viewportEl)) {
			closeTopLayer(viewportEl);
		}
	});

	const TONE_STYLES: Record<
		ToastTone,
		{
			card: string;
			iconWell: string;
			progressBar: string;
			pulseColor: string;
			icon: typeof Info;
		}
	> = {
		info: {
			card: 'miru-toast--info',
			iconWell: 'bg-accent-soft text-accent-hi ring-1 ring-inset ring-accent/18',
			progressBar: 'bg-accent/45',
			pulseColor: 'var(--accent)',
			icon: Info
		},
		success: {
			card: 'miru-toast--success',
			iconWell: 'bg-success-soft text-success ring-1 ring-inset ring-success/20',
			progressBar: 'bg-success/50',
			pulseColor: 'var(--success)',
			icon: CheckCircle2
		},
		warning: {
			card: 'miru-toast--warning',
			iconWell: 'bg-warning-soft text-warning ring-1 ring-inset ring-warning/22',
			progressBar: 'bg-warning/55',
			pulseColor: 'var(--warning)',
			icon: AlertTriangle
		},
		error: {
			card: 'miru-toast--error',
			iconWell: 'bg-danger-soft text-danger ring-1 ring-inset ring-danger/22',
			progressBar: 'bg-danger/60',
			pulseColor: 'var(--destructive)',
			icon: CircleAlert
		}
	};

	function restorePriorFocus() {
		const target = priorFocusEl;
		priorFocusEl = null;
		if (target && target.isConnected && typeof target.focus === 'function') {
			target.focus({ preventScroll: true });
		}
	}

	async function dismissToast(toastId: string, restoreFocus = false) {
		const currentVisible = visibleToasts;
		const dismissedIdx = currentVisible.findIndex((item) => item.id === toastId);
		const fallbackTargetId =
			dismissedIdx >= 0
				? (currentVisible[dismissedIdx + 1]?.id ?? currentVisible[dismissedIdx - 1]?.id ?? null)
				: null;

		toastsStore.dismiss(toastId);

		if (restoreFocus) {
			await tick();
			if (fallbackTargetId && viewportEl) {
				const nextDismissBtn = viewportEl.querySelector<HTMLButtonElement>(
					`[data-toast-id="${CSS.escape(fallbackTargetId)}"] [data-toast-dismiss]`
				);
				if (nextDismissBtn) {
					nextDismissBtn.focus({ preventScroll: true });
					return;
				}
			}
			if (toastsStore.items.length === 0) {
				restorePriorFocus();
			}
		}
	}

	$effect(() => {
		const el = viewportEl;
		if (!el) return;
		let isHovered = false;
		let isFocused = false;
		const syncPause = () => {
			if (isHovered || isFocused) {
				toastsStore.pauseTimers();
			} else {
				toastsStore.resumeTimers();
			}
		};
		const onEnter = (event: PointerEvent) => {
			if (event.pointerType === 'touch') return;
			isHovered = true;
			syncPause();
		};
		const onLeave = (event: PointerEvent) => {
			if (event.pointerType === 'touch') return;
			isHovered = false;
			syncPause();
		};
		const onFocusIn = (event: FocusEvent) => {
			const previous = event.relatedTarget as HTMLElement | null;
			if (previous && !el.contains(previous)) {
				priorFocusEl = previous;
			}
			isFocused = true;
			syncPause();
		};
		const onFocusOut = (event: FocusEvent) => {
			const next = event.relatedTarget as Node | null;
			if (!next || !el.contains(next)) {
				isFocused = false;
				syncPause();
			}
		};
		const onKeyDown = (event: KeyboardEvent) => {
			if (event.key !== 'Escape') return;
			const target = event.target as HTMLElement | null;
			const toastId = target?.closest<HTMLElement>('[data-toast-id]')?.dataset.toastId;
			if (!toastId) return;
			event.preventDefault();
			event.stopPropagation();
			void dismissToast(toastId, true);
		};
		el.addEventListener('pointerenter', onEnter);
		el.addEventListener('pointerleave', onLeave);
		el.addEventListener('focusin', onFocusIn);
		el.addEventListener('focusout', onFocusOut);
		el.addEventListener('keydown', onKeyDown);
		return () => {
			el.removeEventListener('pointerenter', onEnter);
			el.removeEventListener('pointerleave', onLeave);
			el.removeEventListener('focusin', onFocusIn);
			el.removeEventListener('focusout', onFocusOut);
			el.removeEventListener('keydown', onKeyDown);
			if (isHovered || isFocused) {
				isHovered = false;
				isFocused = false;
				toastsStore.resumeTimers();
			}
		};
	});

	async function handleActionClick(event: MouseEvent, toast: ToastItem) {
		const isKeyboard = event.detail === 0;
		const isNavigation = Boolean(toast.action?.href);
		const actionFn = toast.action?.onclick;
		toastsStore.dismiss(toast.id);
		actionFn?.();
		if (isKeyboard && !isNavigation) {
			await tick();
			if (toastsStore.items.length === 0) {
				restorePriorFocus();
			}
		}
	}

	function handleDismissClick(event: MouseEvent, toastId: string) {
		// Preserve keyboard focus flow when activated via keyboard (`detail === 0`).
		void dismissToast(toastId, event.detail === 0);
	}

	async function handleClearAllClick(event: MouseEvent) {
		const isKeyboard = event.detail === 0;
		toastsStore.clearAll();
		if (isKeyboard) {
			await tick();
			restorePriorFocus();
		}
	}
</script>

{#snippet overflowPill()}
	<div
		data-testid="miru-toast-overflow"
		class="miru-toast-pill pointer-events-auto inline-flex min-h-7 items-center gap-2 self-center rounded-full border px-2.5 py-1 text-xs text-fg-secondary"
	>
		<span class="inline-flex items-baseline gap-1">
			<span class="font-mono font-semibold text-fg-primary tabular-nums">+{overflowCount}</span>
			<span class="font-heading font-medium">earlier</span>
		</span>
		<span aria-hidden="true" class="h-3 w-px bg-border-strong/70"></span>
		<button
			type="button"
			onclick={(event) => void handleClearAllClick(event)}
			class="relative cursor-pointer rounded-sm font-heading text-xs font-semibold text-accent-hi transition-colors duration-150 hover:text-fg-primary active:scale-[0.98] focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:active:scale-100 [-webkit-tap-highlight-color:transparent] before:absolute before:-inset-x-1.5 before:-inset-y-2 before:content-[''] sm:before:hidden"
		>
			Clear all
		</button>
	</div>
{/snippet}

<!-- Dedicated WCAG 2.2 AA screen-reader live regions (fallback when native document.ariaNotify is unavailable).
     Permanent outer containers with keyed child spans ensure identical repeated saves ("Policy saved") re-announce. -->
<div class="sr-only" aria-live="polite" aria-atomic="true" data-testid="toast-announcer-polite">
	{#if toastsStore.liveRegionFallbackActive && toastsStore.latestPoliteAnnouncement}
		{#key toastsStore.politeAnnouncementSeq}
			<span>{toastsStore.latestPoliteAnnouncement}</span>
		{/key}
	{/if}
</div>
<div class="sr-only" aria-live="assertive" aria-atomic="true" data-testid="toast-announcer-assertive">
	{#if toastsStore.liveRegionFallbackActive && toastsStore.latestAssertiveAnnouncement}
		{#key toastsStore.assertiveAnnouncementSeq}
			<span>{toastsStore.latestAssertiveAnnouncement}</span>
		{/key}
	{/if}
</div>

<div
	bind:this={viewportEl}
	popover="manual"
	data-testid="miru-toaster"
	data-miru-toaster-open={hasAny ? 'true' : 'false'}
	data-paused={timersPaused ? 'true' : 'false'}
	class={cn(
		'pointer-events-none fixed m-0 overflow-visible border-0 bg-transparent p-0',
		!popoverSupported && 'z-[70]',
		'inset-x-3 top-[calc(3.5rem+0.5rem+env(safe-area-inset-top,0px))] bottom-auto mx-auto w-[min(calc(100vw-1.5rem),26rem)]',
		'md:inset-x-auto md:top-auto md:right-auto md:bottom-[calc(1.25rem+env(safe-area-inset-bottom,0px))] md:left-[calc(50%+var(--miru-sidebar-offset,0px)/2)] md:mx-0 md:w-[min(calc(100vw-var(--miru-sidebar-offset,0px)-3rem),24rem)] md:-translate-x-1/2 md:transition-[left,width] md:duration-[220ms] md:ease-[var(--ease-out-quart)] motion-reduce:md:transition-none'
	)}
>
	<section aria-label="Notifications" class="flex flex-col items-center gap-2">
		{#if !isMobile && overflowCount > 0}
			{@render overflowPill()}
		{/if}

		{#each visibleToasts as toast (toast.id)}
			{@const tone = TONE_STYLES[toast.tone]}
			{@const Icon = tone.icon}
			{@const isCompact = toast.variant === 'compact' && !toast.detail}

			<div
				animate:flip={miruFlip(200)}
				in:toastIn={{ edge }}
				out:toastOut={{ edge }}
				data-testid="miru-toast"
				data-toast-tone={toast.tone}
				data-toast-variant={isCompact ? 'compact' : 'default'}
				data-toast-id={toast.id}
				data-toast-key={toast.dedupeKey ?? undefined}
				data-toast-updates={toast.updateCount}
				class={cn(
					'miru-toast pointer-events-auto relative text-fg-primary motion-reduce:transition-none',
					isCompact
						? 'miru-toast--compact inline-flex w-fit max-w-full items-center gap-2 rounded-[1.25rem] border py-1.5 pr-1.5 pl-2'
						: 'flex w-full items-start gap-2.5 rounded-2xl border p-3',
					tone.card
				)}
			>
				<span
					aria-hidden="true"
					class="pointer-events-none absolute inset-0 overflow-hidden rounded-[inherit] motion-reduce:hidden"
				>
					<span class="miru-toast-highlight block h-full w-full"></span>
				</span>

				{#if isCompact}
					{#key toast.updateCount}
						<span
							aria-hidden="true"
							style:--badge-pulse-color={tone.pulseColor}
							class={cn(
								'flex h-6 w-6 shrink-0 items-center justify-center rounded-full motion-reduce:animate-none',
								tone.iconWell,
								toast.updateCount > 1 ? 'animate-badge-pulse' : 'animate-icon-pop'
							)}
						>
							<Icon class="h-3.5 w-3.5" strokeWidth={2.25} />
						</span>
					{/key}

					<p class="min-w-0 font-heading text-xs leading-[1.35] font-semibold tracking-[-0.005em] text-pretty text-fg-primary break-words">
						{toast.title}
					</p>

					{#if toast.action}
						{#if toast.action.href}
							<a
								href={toast.action.href}
								onclick={(event) => void handleActionClick(event, toast)}
								class="miru-toast-action group/action relative inline-flex min-h-7 shrink-0 items-center gap-1 rounded-full border border-border px-2.5 py-1 font-heading text-xs font-semibold text-accent-hi transition-[background-color,border-color,color,transform] duration-150 ease-[var(--ease-out-quart)] hover:border-border-strong active:scale-[0.98] focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:active:scale-100 [-webkit-tap-highlight-color:transparent] before:absolute before:-inset-x-1 before:-inset-y-2 before:content-[''] sm:before:hidden"
							>
								<span>{toast.action.label}</span>
								<ChevronRight
									aria-hidden="true"
									class="h-3.5 w-3.5 text-fg-muted transition-transform duration-150 ease-[var(--ease-out-quart)] group-hover/action:translate-x-0.5 group-hover/action:text-accent-hi motion-reduce:transition-none motion-reduce:group-hover/action:translate-x-0"
								/>
							</a>
						{:else}
							<button
								type="button"
								onclick={(event) => void handleActionClick(event, toast)}
								class="miru-toast-action relative inline-flex min-h-7 shrink-0 cursor-pointer items-center gap-1 rounded-full border border-border px-2.5 py-1 font-heading text-xs font-semibold text-accent-hi transition-[background-color,border-color,color,transform] duration-150 ease-[var(--ease-out-quart)] hover:border-border-strong active:scale-[0.98] focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:active:scale-100 [-webkit-tap-highlight-color:transparent] before:absolute before:-inset-x-1 before:-inset-y-2 before:content-[''] sm:before:hidden"
							>
								{#if toast.action.icon === 'undo' || toast.action.icon === 'retry'}
									<RotateCcw class="h-3 w-3 shrink-0" strokeWidth={2} aria-hidden="true" />
								{/if}
								<span>{toast.action.label}</span>
							</button>
						{/if}
					{/if}

					<span class="inline-flex shrink-0 items-center gap-1 pl-0.5">
						<span aria-hidden="true" class="h-3.5 w-px shrink-0 bg-border-strong/65"></span>

						<button
							type="button"
							data-toast-dismiss
							onclick={(event) => handleDismissClick(event, toast.id)}
							aria-label={`Dismiss notification: ${toast.title}`}
							class="relative inline-flex h-7 w-7 shrink-0 cursor-pointer items-center justify-center rounded-full text-fg-muted transition-[background-color,color,transform] duration-150 ease-[var(--ease-out-quart)] hover:bg-elevated hover:text-fg-primary active:scale-[0.95] focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:active:scale-100 [-webkit-tap-highlight-color:transparent] before:absolute before:-inset-2 before:content-[''] sm:before:hidden"
						>
							<X class="h-3.5 w-3.5" aria-hidden="true" />
						</button>
					</span>
				{:else}
					<span
						aria-hidden="true"
						class={cn(
							'flex h-7 w-7 shrink-0 items-center justify-center rounded-md',
							tone.iconWell
						)}
					>
						<Icon class="h-4 w-4" strokeWidth={2} />
					</span>

					<div class="min-w-0 flex-1 pt-0.5">
						<p class="font-heading text-[0.8125rem] leading-[1.35] font-semibold tracking-[-0.005em] text-balance text-fg-primary break-words">
							{toast.title}
						</p>
						{#if toast.detail}
							<p
								title={toast.detail}
								class="mt-0.5 line-clamp-2 text-xs leading-[1.45] text-pretty text-fg-secondary break-words"
							>
								{toast.detail}
							</p>
						{/if}
						{#if toast.action}
							<div class={cn('flex items-center', toast.detail ? 'mt-2' : 'mt-1.5')}>
								{#if toast.action.href}
									<a
										href={toast.action.href}
										onclick={(event) => void handleActionClick(event, toast)}
										class="miru-toast-action group/action relative inline-flex min-h-7 items-center gap-1 rounded-md border border-border px-2.5 py-1 font-heading text-xs font-semibold text-accent-hi transition-[background-color,border-color,color,transform] duration-150 ease-[var(--ease-out-quart)] hover:border-border-strong active:scale-[0.98] focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:active:scale-100 [-webkit-tap-highlight-color:transparent] before:absolute before:-inset-x-1 before:-inset-y-2 before:content-[''] sm:before:hidden"
									>
										<span>{toast.action.label}</span>
										<ChevronRight
											aria-hidden="true"
											class="h-3.5 w-3.5 text-fg-muted transition-transform duration-150 ease-[var(--ease-out-quart)] group-hover/action:translate-x-0.5 group-hover/action:text-accent-hi motion-reduce:transition-none motion-reduce:group-hover/action:translate-x-0"
										/>
									</a>
								{:else}
									<button
										type="button"
										onclick={(event) => void handleActionClick(event, toast)}
										class="miru-toast-action relative inline-flex min-h-7 cursor-pointer items-center gap-1 rounded-md border border-border px-2.5 py-1 font-heading text-xs font-semibold text-accent-hi transition-[background-color,border-color,color,transform] duration-150 ease-[var(--ease-out-quart)] hover:border-border-strong active:scale-[0.98] focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:active:scale-100 [-webkit-tap-highlight-color:transparent] before:absolute before:-inset-x-1 before:-inset-y-2 before:content-[''] sm:before:hidden"
									>
										{#if toast.action.icon === 'undo' || toast.action.icon === 'retry'}
											<RotateCcw class="h-3 w-3 shrink-0" strokeWidth={2} aria-hidden="true" />
										{/if}
										<span>{toast.action.label}</span>
									</button>
								{/if}
							</div>
						{/if}
					</div>

					<button
						type="button"
						data-toast-dismiss
						onclick={(event) => handleDismissClick(event, toast.id)}
						aria-label={`Dismiss notification: ${toast.title}`}
						class="relative inline-flex h-7 w-7 shrink-0 cursor-pointer items-center justify-center rounded-md text-fg-muted transition-[background-color,color,transform] duration-150 ease-[var(--ease-out-quart)] hover:bg-elevated hover:text-fg-primary active:scale-[0.95] focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:active:scale-100 [-webkit-tap-highlight-color:transparent] before:absolute before:-inset-2 before:content-[''] sm:before:hidden"
					>
						<X class="h-3.5 w-3.5" aria-hidden="true" />
					</button>
				{/if}

				{#if toast.durationMs !== null && toast.durationMs > 0}
					<div
						aria-hidden="true"
						class={cn(
							'pointer-events-none absolute bottom-0 h-[2px] overflow-hidden rounded-full motion-reduce:hidden',
							isCompact ? 'inset-x-5' : 'inset-x-3.5'
						)}
					>
						{#key `${toast.createdAtMs}:${toast.updateCount}`}
							<span
								class={cn('miru-toast-progress block h-full w-full origin-left rounded-full', tone.progressBar)}
								style:--toast-duration={`${toast.durationMs}ms`}
							></span>
						{/key}
					</div>
				{/if}
			</div>
		{/each}

		{#if isMobile && overflowCount > 0}
			{@render overflowPill()}
		{/if}
	</section>
</div>

<style>
	.miru-toast,
	.miru-toast-pill {
		background-color: var(--card);
		box-shadow:
			0 1px 2px rgb(16 32 24 / 0.06),
			0 12px 28px -6px rgb(16 32 24 / 0.14),
			0 4px 10px -4px rgb(16 32 24 / 0.08);
	}

	.miru-toast {
		--toast-tone: var(--accent);
		transition:
			border-color 150ms var(--ease-out-quart),
			background-color 150ms var(--ease-out-quart);
	}

	.miru-toast-pill {
		border-color: var(--ring-muted);
	}

	.miru-toast--info {
		--toast-tone: var(--accent);
		border-color: color-mix(in srgb, var(--accent) 20%, var(--ring-muted));
	}

	.miru-toast--success {
		--toast-tone: var(--success);
		border-color: color-mix(in srgb, var(--success) 26%, var(--ring-muted));
	}

	.miru-toast--warning {
		--toast-tone: var(--warning);
		border-color: color-mix(in srgb, var(--warning) 30%, var(--ring-muted));
	}

	.miru-toast--error {
		--toast-tone: var(--destructive);
		border-color: color-mix(in srgb, var(--destructive) 36%, var(--ring-muted));
	}

	:global(.dark) .miru-toast,
	:global(.dark) .miru-toast-pill {
		background-color: color-mix(in srgb, var(--card) 42%, var(--secondary));
		box-shadow:
			inset 0 1px 0 rgb(255 255 255 / 0.06),
			0 1px 2px rgb(0 0 0 / 0.48),
			0 16px 36px -6px rgb(0 0 0 / 0.68),
			0 6px 14px -4px rgb(0 0 0 / 0.45);
	}

	:global(.dark) .miru-toast--info {
		border-color: color-mix(in srgb, var(--accent) 32%, var(--ring-muted));
	}

	:global(.dark) .miru-toast--success {
		border-color: color-mix(in srgb, var(--success) 30%, var(--ring-muted));
	}

	:global(.dark) .miru-toast--warning {
		border-color: color-mix(in srgb, var(--warning) 32%, var(--ring-muted));
	}

	:global(.dark) .miru-toast--error {
		border-color: color-mix(in srgb, var(--destructive) 42%, var(--ring-muted));
	}

	.miru-toast-highlight {
		opacity: 0;
		background: linear-gradient(
			180deg,
			color-mix(in srgb, var(--toast-tone) 13%, transparent) 0%,
			color-mix(in srgb, var(--toast-tone) 5%, transparent) 100%
		);
	}

	:global(.dark) .miru-toast-highlight {
		background: linear-gradient(
			180deg,
			color-mix(in srgb, var(--toast-tone) 18%, transparent) 0%,
			color-mix(in srgb, var(--toast-tone) 7%, transparent) 100%
		);
	}

	@media (hover: hover) {
		.miru-toast:hover {
			border-color: color-mix(in srgb, var(--toast-tone) 50%, var(--ring-muted));
			background-color: color-mix(in srgb, var(--toast-tone) 3.5%, var(--card));
		}

		:global(.dark) .miru-toast:hover {
			border-color: color-mix(in srgb, var(--toast-tone) 58%, var(--ring-muted));
			background-color: color-mix(in srgb, var(--card) 26%, var(--secondary));
		}

		.miru-toast:hover .miru-toast-highlight {
			animation: miru-toast-hover-flash 420ms var(--ease-out-quart) both;
		}
	}

	.miru-toast:focus-within {
		border-color: color-mix(in srgb, var(--toast-tone) 50%, var(--ring-muted));
		background-color: color-mix(in srgb, var(--toast-tone) 3.5%, var(--card));
	}

	:global(.dark) .miru-toast:focus-within {
		border-color: color-mix(in srgb, var(--toast-tone) 58%, var(--ring-muted));
		background-color: color-mix(in srgb, var(--card) 26%, var(--secondary));
	}

	.miru-toast:focus-within .miru-toast-highlight {
		animation: miru-toast-hover-flash 420ms var(--ease-out-quart) both;
	}

	.miru-toast-action {
		background-color: color-mix(in srgb, var(--secondary) 78%, transparent);
	}

	.miru-toast-action:hover {
		background-color: var(--secondary);
	}

	:global(.dark) .miru-toast-action {
		background-color: color-mix(in srgb, var(--secondary) 72%, var(--muted));
	}

	:global(.dark) .miru-toast-action:hover {
		background-color: var(--muted);
	}

	.miru-toast-progress {
		opacity: 0.78;
		transition: opacity 150ms var(--ease-out-quart);
		animation: miru-toast-countdown var(--toast-duration, 5000ms) linear forwards;
	}

	[data-paused='true'] .miru-toast-progress {
		opacity: 1;
		animation-play-state: paused;
	}

	@media (forced-colors: active) {
		.miru-toast,
		.miru-toast-pill {
			border-color: CanvasText;
		}
	}

	@keyframes miru-toast-hover-flash {
		0% {
			opacity: 0;
		}
		24% {
			opacity: 1;
		}
		100% {
			opacity: 0;
		}
	}

	@keyframes miru-toast-countdown {
		from {
			transform: scaleX(1);
		}
		to {
			transform: scaleX(0);
		}
	}
</style>
