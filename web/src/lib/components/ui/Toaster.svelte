<script lang="ts">
	import { onDestroy } from 'svelte';
	import { flip } from 'svelte/animate';
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import CheckCircle2 from '@lucide/svelte/icons/check-circle-2';
	import CircleAlert from '@lucide/svelte/icons/circle-alert';
	import Info from '@lucide/svelte/icons/info';
	import X from '@lucide/svelte/icons/x';
	import { miruFlip, motionDuration, toastIn, toastOut } from '$lib/motion';
	import { cn } from '$lib/utils';
	import { MOBILE_VIEWPORT_QUERY, useMediaQuery } from '$lib/viewport';
	import { toastsStore, type ToastItem, type ToastTone } from '$stores/toasts.svelte';

	const MAX_DESKTOP_VISIBLE = 3;
	const MAX_MOBILE_VISIBLE = 2;
	const POPOVER_EXIT_GRACE_MS = 180;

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

	let viewportEl = $state<HTMLDivElement | null>(null);
	let hideTimer: ReturnType<typeof setTimeout> | null = null;
	let popoverSupported = $state(false);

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
			const delay = motionDuration(POPOVER_EXIT_GRACE_MS);
			if (delay <= 0) {
				closeTopLayer(el);
			} else {
				hideTimer = setTimeout(() => {
					hideTimer = null;
					if (!toastsStore.hasVisible && viewportEl) {
						closeTopLayer(viewportEl);
					}
				}, delay);
			}
		}
	});

	onDestroy(() => {
		clearHideTimer();
		if (viewportEl && supportsManualPopover(viewportEl)) {
			closeTopLayer(viewportEl);
		}
	});

	const TONE_STYLES: Record<
		ToastTone,
		{ border: string; iconBg: string; iconText: string; icon: typeof Info }
	> = {
		info: {
			border: 'border-border-strong',
			iconBg: 'bg-accent-soft',
			iconText: 'text-accent-hi',
			icon: Info
		},
		success: {
			border: 'border-success/35',
			iconBg: 'bg-success-soft',
			iconText: 'text-success',
			icon: CheckCircle2
		},
		warning: {
			border: 'border-warning/40',
			iconBg: 'bg-warning-soft',
			iconText: 'text-warning',
			icon: AlertTriangle
		},
		error: {
			border: 'border-danger/45',
			iconBg: 'bg-danger-soft',
			iconText: 'text-danger',
			icon: CircleAlert
		}
	};

	$effect(() => {
		const el = viewportEl;
		if (!el) return;
		const onEnter = () => toastsStore.pauseTimers();
		const onLeave = () => toastsStore.resumeTimers();
		const onFocusIn = () => toastsStore.pauseTimers();
		const onFocusOut = (event: FocusEvent) => {
			const next = event.relatedTarget as Node | null;
			if (!next || !el.contains(next)) {
				toastsStore.resumeTimers();
			}
		};
		const onKeyDown = (event: KeyboardEvent) => {
			if (event.key !== 'Escape') return;
			const target = event.target as HTMLElement | null;
			const toastId = target?.closest<HTMLElement>('[data-toast-id]')?.dataset.toastId;
			if (!toastId) return;
			event.preventDefault();
			event.stopPropagation();
			toastsStore.dismiss(toastId);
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
		};
	});

	function handleActionClick(toast: ToastItem) {
		toast.action?.onclick?.();
		toastsStore.dismiss(toast.id);
	}
</script>

<!-- Dedicated WCAG 2.2 AA screen-reader live regions so dismissing one toast never re-reads others.
     Uses aria-live without permanent role="status"/"alert" so idle pages do not expose empty global landmarks. -->
<div class="sr-only" aria-live="polite" aria-atomic="true" data-testid="toast-announcer-polite">
	{toastsStore.latestPoliteAnnouncement}
</div>
<div class="sr-only" aria-live="assertive" aria-atomic="true" data-testid="toast-announcer-assertive">
	{toastsStore.latestAssertiveAnnouncement}
</div>

<div
	bind:this={viewportEl}
	popover="manual"
	data-testid="miru-toaster"
	data-miru-toaster-open={hasAny ? 'true' : 'false'}
	class={cn(
		'pointer-events-none fixed m-0 overflow-visible border-0 bg-transparent p-0',
		!popoverSupported && 'z-[70]',
		'inset-x-3 top-[calc(3.5rem+0.5rem+env(safe-area-inset-top,0px))] bottom-auto mx-auto w-[min(calc(100vw-1.5rem),26rem)]',
		'md:inset-x-auto md:top-auto md:right-6 md:bottom-6 md:left-auto md:mx-0 md:w-[24rem]'
	)}
>
	<section aria-label="Notifications" class="flex flex-col gap-2">
		{#if !isMobile && overflowCount > 0}
			<div
				class="pointer-events-auto self-end rounded-full border border-border-strong bg-surface px-2.5 py-1 font-mono text-xs font-medium text-fg-secondary shadow-md tabular-nums"
			>
				+{overflowCount} earlier
			</div>
		{/if}

		{#each visibleToasts as toast (toast.id)}
			{@const tone = TONE_STYLES[toast.tone]}
			{@const Icon = tone.icon}
			<div
				animate:flip={miruFlip(200)}
				in:toastIn={{ edge }}
				out:toastOut={{ edge }}
				data-testid="miru-toast"
				data-toast-tone={toast.tone}
				data-toast-id={toast.id}
				class={cn(
					'pointer-events-auto flex items-start gap-2.5 rounded-2xl border bg-surface p-3 text-fg-primary shadow-xl',
					tone.border
				)}
			>
				<span
					aria-hidden="true"
					class={cn(
						'mt-0.5 flex h-7 w-7 shrink-0 items-center justify-center rounded-md',
						tone.iconBg,
						tone.iconText
					)}
				>
					<Icon class="h-4 w-4" strokeWidth={2} />
				</span>

				<div class="min-w-0 flex-1">
					<p class="font-heading text-xs leading-snug font-semibold text-balance text-fg-primary">
						{toast.title}
					</p>
					{#if toast.detail}
						<p class="mt-0.5 line-clamp-2 text-xs leading-relaxed text-pretty text-fg-secondary break-words">
							{toast.detail}
						</p>
					{/if}
					{#if toast.action}
						<div class="mt-2 flex items-center gap-2">
							{#if toast.action.href}
								<a
									href={toast.action.href}
									onclick={() => handleActionClick(toast)}
									class="inline-flex min-h-11 items-center rounded-md bg-elevated px-2.5 py-1 font-heading text-xs font-semibold text-accent-hi transition-colors hover:bg-subtle focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:min-h-7"
								>
									{toast.action.label}
								</a>
							{:else}
								<button
									type="button"
									onclick={() => handleActionClick(toast)}
									class="inline-flex min-h-11 cursor-pointer items-center rounded-md bg-elevated px-2.5 py-1 font-heading text-xs font-semibold text-accent-hi transition-colors hover:bg-subtle focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:min-h-7"
								>
									{toast.action.label}
								</button>
							{/if}
						</div>
					{/if}
				</div>

				<button
					type="button"
					onclick={() => toastsStore.dismiss(toast.id)}
					aria-label="Dismiss notification"
					class="-mt-1 -mr-1 inline-flex h-11 w-11 shrink-0 cursor-pointer items-center justify-center rounded-md text-fg-muted transition-colors hover:bg-elevated hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring sm:h-7 sm:w-7"
				>
					<X class="h-3.5 w-3.5" aria-hidden="true" />
				</button>
			</div>
		{/each}

		{#if isMobile && overflowCount > 0}
			<div
				class="pointer-events-auto self-center rounded-full border border-border-strong bg-surface px-2.5 py-1 font-mono text-xs font-medium text-fg-secondary shadow-md tabular-nums"
			>
				+{overflowCount} earlier
			</div>
		{/if}
	</section>
</div>
