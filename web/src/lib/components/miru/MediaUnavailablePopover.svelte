<script lang="ts">
	import { tick } from 'svelte';
	import { page } from '$app/state';
	import Archive from '@lucide/svelte/icons/archive';
	import BarChart3 from '@lucide/svelte/icons/bar-chart-3';
	import History from '@lucide/svelte/icons/history';
	import RefreshCw from '@lucide/svelte/icons/refresh-cw';
	import X from '@lucide/svelte/icons/x';
	import Button, { buttonVariants } from '$components/ui/Button.svelte';
	import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
	import { serversStore } from '$stores/servers.svelte';
	import { cn } from '$lib/utils';

	const VIEWPORT_PADDING = 12;
	const ANCHOR_OFFSET = 8;
	const DEFAULT_WIDTH = 336;
	const DEFAULT_HEIGHT = 152;

	const titleId = 'media-unavailable-popover-title';
	const descriptionId = 'media-unavailable-popover-description';

	let popoverEl: HTMLDivElement | undefined = $state();
	let coords = $state<{ left: number; top: number; side: 'top' | 'bottom' } | null>(null);

	const unavailable = $derived(mediaDetailsModal.unavailable);

	const resolvedServerName = $derived.by(() => {
		const u = unavailable;
		if (!u) return null;
		if (u.serverName) return u.serverName;
		const sid = u.serverId?.trim();
		return sid ? (serversStore.byId(sid)?.name?.trim() || null) : null;
	});

	const historyHref = $derived.by(() => {
		const u = unavailable;
		const queryText = u?.historyQuery?.trim() || u?.title?.trim() || null;
		if (!u || !queryText) return null;
		const params = new URLSearchParams();
		params.set('q', queryText);
		const sid = u.serverId?.trim();
		if (sid && (serversStore.servers.length > 1 || serversStore.isDisconnected(sid))) {
			params.set('serverId', sid);
		}
		return `/history?${params.toString()}`;
	});

	function computeAnchorCoords(): { left: number; top: number; side: 'top' | 'bottom' } | null {
		if (typeof window === 'undefined') return null;
		const anchor = unavailable?.anchorEl;
		if (!anchor || !anchor.isConnected) return null;

		const rect = anchor.getBoundingClientRect();
		const hasSize = rect.width > 0 || rect.height > 0;
		const inViewport =
			rect.bottom > 0 &&
			rect.top < window.innerHeight &&
			rect.right > 0 &&
			rect.left < window.innerWidth;
		if (!hasSize || !inViewport) return null;

		const width = Math.min(popoverEl?.offsetWidth || DEFAULT_WIDTH, window.innerWidth - VIEWPORT_PADDING * 2);
		const height = popoverEl?.offsetHeight || DEFAULT_HEIGHT;

		const maxLeft = Math.max(VIEWPORT_PADDING, window.innerWidth - width - VIEWPORT_PADDING);
		const left = Math.min(Math.max(VIEWPORT_PADDING, rect.left), maxLeft);

		const belowTop = rect.bottom + ANCHOR_OFFSET;
		const aboveTop = rect.top - ANCHOR_OFFSET - height;
		const maxTop = Math.max(VIEWPORT_PADDING, window.innerHeight - height - VIEWPORT_PADDING);

		let top: number;
		let side: 'top' | 'bottom';
		if (belowTop + height <= window.innerHeight - VIEWPORT_PADDING) {
			top = belowTop;
			side = 'bottom';
		} else if (aboveTop >= VIEWPORT_PADDING) {
			top = aboveTop;
			side = 'top';
		} else {
			top = Math.min(Math.max(VIEWPORT_PADDING, belowTop), maxTop);
			side = 'bottom';
		}

		return { left: Math.round(left), top: Math.round(top), side };
	}

	function dismiss(restoreFocus = false) {
		const anchor = unavailable?.anchorEl;
		mediaDetailsModal.dismissUnavailable();
		if (restoreFocus && anchor && anchor.isConnected) {
			anchor.focus();
		}
	}

	function viewRecordedStats() {
		const u = unavailable;
		if (!u) return;
		void mediaDetailsModal.open(u.ratingKey, {
			serverId: u.serverId,
			preferSeries: u.preferSeries,
			title: u.title,
			historyQuery: u.historyQuery,
			serverName: u.serverName,
			anchorEl: u.anchorEl,
			forceFetch: true,
			archivedOnly: true
		});
	}

	function checkServerAgain() {
		const u = unavailable;
		if (!u) return;
		void mediaDetailsModal.open(u.ratingKey, {
			serverId: u.serverId,
			preferSeries: u.preferSeries,
			title: u.title,
			historyQuery: u.historyQuery,
			serverName: u.serverName,
			anchorEl: u.anchorEl,
			forceFetch: true
		});
	}

	function getFocusableElements(container: HTMLElement): HTMLElement[] {
		return Array.from(
			container.querySelectorAll<HTMLElement>(
				'a[href], button:not([disabled]), [tabindex]:not([tabindex="-1"])'
			)
		).filter(
			(el) =>
				!el.hasAttribute('disabled') &&
				!el.closest('[hidden], [inert]') &&
				getComputedStyle(el).display !== 'none'
		);
	}

	$effect(() => {
		const current = unavailable;
		if (!current || typeof window === 'undefined') {
			coords = null;
			return;
		}

		let active = true;
		let rafId: number | null = null;
		const updatePosition = () => {
			if (!active) return;
			coords = computeAnchorCoords();
		};
		const scheduleUpdatePosition = () => {
			if (!active || rafId !== null) return;
			if (typeof requestAnimationFrame === 'function') {
				rafId = requestAnimationFrame(() => {
					rafId = null;
					updatePosition();
				});
			} else {
				updatePosition();
			}
		};

		coords = computeAnchorCoords();
		void tick().then(() => {
			updatePosition();
			popoverEl?.focus({ preventScroll: true });
		});

		const onKeyDown = (event: KeyboardEvent) => {
			if (event.key === 'Escape') {
				event.preventDefault();
				dismiss(true);
				return;
			}
			if (event.key === 'Tab' && popoverEl) {
				const focusables = getFocusableElements(popoverEl);
				if (focusables.length === 0) {
					event.preventDefault();
					popoverEl.focus();
					return;
				}
				const first = focusables[0];
				const last = focusables[focusables.length - 1];
				const active = document.activeElement as HTMLElement | null;
				if (event.shiftKey) {
					if (!active || active === popoverEl || active === first || !popoverEl.contains(active)) {
						event.preventDefault();
						last.focus();
					}
				} else if (!active || active === last || !popoverEl.contains(active)) {
					event.preventDefault();
					first.focus();
				}
			}
		};

		const onPointerDown = (event: PointerEvent) => {
			const target = event.target as Node | null;
			if (!target) return;
			if (popoverEl?.contains(target)) return;
			if (current.anchorEl && current.anchorEl.isConnected && current.anchorEl.contains(target)) {
				return;
			}
			dismiss(false);
		};

		window.addEventListener('keydown', onKeyDown);
		window.addEventListener('pointerdown', onPointerDown);
		window.addEventListener('resize', scheduleUpdatePosition, { passive: true });
		window.addEventListener('scroll', scheduleUpdatePosition, { passive: true, capture: true });

		return () => {
			active = false;
			if (rafId !== null && typeof cancelAnimationFrame === 'function') {
				cancelAnimationFrame(rafId);
				rafId = null;
			}
			window.removeEventListener('keydown', onKeyDown);
			window.removeEventListener('pointerdown', onPointerDown);
			window.removeEventListener('resize', scheduleUpdatePosition);
			window.removeEventListener('scroll', scheduleUpdatePosition, true);
		};
	});

	let lastRoute = $derived(`${page.url?.pathname ?? ''}${page.url?.search ?? ''}`);
	let previousRoute = '';
	$effect(() => {
		const nextRoute = lastRoute;
		if (previousRoute && nextRoute !== previousRoute && mediaDetailsModal.unavailable) {
			mediaDetailsModal.dismissUnavailable();
		}
		previousRoute = nextRoute;
	});
</script>

{#if unavailable}
	<div
		bind:this={popoverEl}
		role="dialog"
		aria-labelledby={titleId}
		aria-describedby={descriptionId}
		tabindex="-1"
		data-testid="media-unavailable-popover"
		data-placement={coords ? 'anchored' : 'floating'}
		data-state="open"
		data-side={coords?.side ?? 'top'}
		style:left={coords ? `${coords.left}px` : undefined}
		style:top={coords ? `${coords.top}px` : undefined}
		class={cn(
			'miru-popover fixed z-50 w-[21rem] max-w-[calc(100vw-1.5rem)] rounded-2xl border border-border-strong bg-surface p-3 text-fg-primary shadow-xl outline-none',
			!coords && 'inset-x-0 bottom-20 mx-auto md:bottom-6'
		)}
	>
		<div class="flex items-start justify-between gap-2.5">
			<div class="flex min-w-0 items-start gap-2.5">
				<div
					class="mt-0.5 flex h-7 w-7 shrink-0 items-center justify-center rounded-md bg-elevated text-fg-secondary"
					aria-hidden="true"
				>
					<Archive class="h-3.5 w-3.5" />
				</div>
				<div class="min-w-0">
					<h2 id={titleId} class="font-heading text-xs font-semibold text-fg-primary">
						Removed from server
					</h2>
					<p id={descriptionId} class="mt-1 text-xs leading-relaxed text-fg-secondary">
						{#if unavailable.title && resolvedServerName}
							<span class="font-medium text-fg-primary">{unavailable.title}</span> is no longer in
							{resolvedServerName}'s library, so live details aren't available.
						{:else if unavailable.title}
							<span class="font-medium text-fg-primary">{unavailable.title}</span> is no longer on the
							media server, so live details aren't available.
						{:else if resolvedServerName}
							This item is no longer in {resolvedServerName}'s library, so live details aren't available.
						{:else}
							This media item is no longer available on the server, so live details aren't available.
						{/if}
					</p>
				</div>
			</div>
			<button
				type="button"
				onclick={() => dismiss(true)}
				aria-label="Dismiss removed media notice"
				class="inline-flex h-10 w-10 shrink-0 cursor-pointer items-center justify-center rounded-md text-fg-muted transition-[background-color,color,transform,translate,scale] duration-150 hover:bg-elevated hover:text-fg-primary active:scale-90 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:active:scale-100 sm:h-8 sm:w-8"
			>
				<X class="h-3.5 w-3.5" aria-hidden="true" />
			</button>
		</div>

		<div class="mt-3 flex flex-wrap items-center gap-2 border-t border-border pt-2.5">
			{#if unavailable.canViewRecordedStats}
				<Button variant="secondary" size="sm" onclick={viewRecordedStats} class="min-h-10 rounded-md px-2.5 sm:min-h-8">
					<BarChart3 class="h-3.5 w-3.5 text-accent-hi" aria-hidden="true" />
					View Recorded Stats
				</Button>
			{:else}
				<Button variant="secondary" size="sm" onclick={checkServerAgain} class="min-h-10 rounded-md px-2.5 sm:min-h-8">
					<RefreshCw class="h-3.5 w-3.5 text-accent-hi" aria-hidden="true" />
					Check server again
				</Button>
			{/if}
			{#if historyHref}
				<a
					href={historyHref}
					data-sveltekit-reset={typeof window !== 'undefined' && window.location.pathname === '/history' ? 'false' : undefined}
					onclick={() => mediaDetailsModal.dismissUnavailable()}
					class={cn(buttonVariants({ variant: 'ghost', size: 'sm' }), 'min-h-10 rounded-md px-2.5 sm:min-h-8')}
				>
					<History class="h-3.5 w-3.5 text-accent-hi" aria-hidden="true" />
					Filter in History
				</a>
			{/if}
		</div>
	</div>
{/if}
