import { prefersReducedMotion } from '$lib/motion';

export interface SheetDragOptions {
	onDismiss: () => void;
	/** Optional backdrop/overlay element whose `--sheet-overlay-exit-duration` should stay synced on swipe dismissal. */
	getOverlay?: () => HTMLElement | null | undefined;
	maxViewportWidthPx?: number;
	dismissDistancePx?: number;
	dismissVelocityPxPerMs?: number;
	minFlickDistancePx?: number;
}

const DEFAULT_MAX_VIEWPORT_WIDTH_PX = 767;
const DEFAULT_DISMISS_DISTANCE_PX = 100;
const DEFAULT_DISMISS_VELOCITY_PX_PER_MS = 0.45;
const DEFAULT_MIN_FLICK_DISTANCE_PX = 36;
const SNAP_BACK_MS = 200;
const DEFAULT_EXIT_MS = 180;
const MIN_DRAG_EXIT_MS = 85;
const MAX_DRAG_EXIT_MS = 200;
const MIN_OVERLAY_EXIT_MS = 120;
const EXIT_SHADOW_CLEARANCE_PX = 24;
const DRAG_EXIT_EASING = 'cubic-bezier(0.22, 1, 0.36, 1)';

export function computeSheetDismissDurationMs(
	offsetY: number,
	velocityPxPerMs: number,
	sheetHeight: number
): number {
	const targetDistance = Math.max(1, sheetHeight) + EXIT_SHADOW_CLEARANCE_PX;
	const remaining = Math.max(0, targetDistance - Math.max(0, offsetY));
	if (remaining <= 0) return 0;
	const baseSpeed = targetDistance / DEFAULT_EXIT_MS;
	const speed = Math.max(Math.max(0, velocityPxPerMs), baseSpeed);
	return Math.round(Math.min(MAX_DRAG_EXIT_MS, Math.max(MIN_DRAG_EXIT_MS, remaining / speed)));
}

export function shouldDismissSheetDrag(
	offsetY: number,
	velocityPxPerMs: number,
	sheetHeight: number,
	options: Pick<
		SheetDragOptions,
		'dismissDistancePx' | 'dismissVelocityPxPerMs' | 'minFlickDistancePx'
	> = {}
): boolean {
	if (offsetY <= 0) return false;
	const maxDistance = options.dismissDistancePx ?? DEFAULT_DISMISS_DISTANCE_PX;
	const proportional = Math.max(60, sheetHeight * 0.25);
	const threshold = Math.min(maxDistance, proportional);
	if (offsetY >= threshold) return true;

	const minFlickDist = options.minFlickDistancePx ?? DEFAULT_MIN_FLICK_DISTANCE_PX;
	const minVelocity = options.dismissVelocityPxPerMs ?? DEFAULT_DISMISS_VELOCITY_PX_PER_MS;
	return offsetY >= minFlickDist && velocityPxPerMs >= minVelocity;
}

function isMobileViewport(maxWidthPx: number): boolean {
	if (typeof window === 'undefined') return false;
	if (typeof window.innerWidth === 'number' && window.innerWidth > 0) {
		return window.innerWidth <= maxWidthPx;
	}
	return Boolean(window.matchMedia?.(`(max-width: ${maxWidthPx}px)`).matches);
}

function isInteractiveControl(target: EventTarget | null): boolean {
	return target instanceof Element && Boolean(target.closest('input[type="range"], select, textarea'));
}

function areScrollContainersAtTop(target: EventTarget | null, boundary: HTMLElement): boolean {
	let el: Element | null = target instanceof Element ? target : null;
	while (el) {
		if (el.scrollTop > 0) return false;
		if (el === boundary) break;
		el = el.parentElement;
	}
	return boundary.scrollTop <= 0;
}

/** A native dialog is itself the target of touches on its ::backdrop, which lies outside its box. */
function isOnBackdrop(touch: Touch, target: EventTarget | null, node: HTMLElement): boolean {
	if (!(node instanceof HTMLDialogElement) || target !== node) return false;
	const r = node.getBoundingClientRect();
	return touch.clientX < r.left || touch.clientX > r.right || touch.clientY < r.top || touch.clientY > r.bottom;
}

export function sheetDrag(node: HTMLElement, initialOptions: SheetDragOptions) {
	let currentOptions = initialOptions;
	let tracking = false;
	let active = false;
	let startOnHandle = false;
	let activePointerId: number | null = null;
	let startX = 0;
	let startY = 0;
	let startTime = 0;
	let lastY = 0;
	let lastTime = 0;
	let offsetY = 0;
	let velocity = 0;
	let windowPointerAttached = false;
	let snapBackTimer: ReturnType<typeof setTimeout> | null = null;
	let dismissCheckFrame: number | ReturnType<typeof setTimeout> | null = null;
	let dismissCheckUsesRaf = false;
	let reopenObserver: MutationObserver | null = null;
	let dismissing = false;

	function attachWindowPointerListeners() {
		if (windowPointerAttached) return;
		windowPointerAttached = true;
		window.addEventListener('pointermove', onPointerMove, { passive: false });
		window.addEventListener('pointerup', onPointerUp);
		window.addEventListener('pointercancel', onPointerCancel);
	}

	function detachWindowPointerListeners() {
		if (!windowPointerAttached) return;
		windowPointerAttached = false;
		window.removeEventListener('pointermove', onPointerMove);
		window.removeEventListener('pointerup', onPointerUp);
		window.removeEventListener('pointercancel', onPointerCancel);
	}

	function clearSnapBackTimer() {
		if (snapBackTimer !== null) {
			clearTimeout(snapBackTimer);
			snapBackTimer = null;
		}
	}

	function clearDismissCheck() {
		if (dismissCheckFrame !== null) {
			if (dismissCheckUsesRaf && typeof cancelAnimationFrame === 'function') {
				cancelAnimationFrame(dismissCheckFrame as number);
			} else {
				clearTimeout(dismissCheckFrame as ReturnType<typeof setTimeout>);
			}
			dismissCheckFrame = null;
			dismissCheckUsesRaf = false;
		}
	}

	function stopReopenObserver() {
		reopenObserver?.disconnect();
		reopenObserver = null;
	}

	function clearDismissVars() {
		node.style.removeProperty('--sheet-drag-y');
		node.style.removeProperty('--sheet-exit-duration');
		node.style.removeProperty('--sheet-exit-easing');
		const overlay = currentOptions.getOverlay?.();
		overlay?.style.removeProperty('--sheet-overlay-exit-duration');
	}

	function clearInlineStyles() {
		clearSnapBackTimer();
		clearDismissCheck();
		stopReopenObserver();
		dismissing = false;
		node.style.transition = '';
		node.style.transform = '';
		node.style.willChange = '';
		clearDismissVars();
	}

	function resetGestureState() {
		detachWindowPointerListeners();
		tracking = false;
		active = false;
		startOnHandle = false;
		activePointerId = null;
		offsetY = 0;
		velocity = 0;
	}

	function beginTracking(x: number, y: number, target: EventTarget | null, viaPointerId: number | null) {
		clearSnapBackTimer();
		const now = performance.now();
		tracking = true;
		active = false;
		startOnHandle = target instanceof Element && Boolean(target.closest('[data-sheet-drag-handle]'));
		activePointerId = viaPointerId;
		startX = x;
		startY = y;
		startTime = now;
		lastY = y;
		lastTime = now;
		offsetY = 0;
		velocity = 0;
	}

	function updateMovement(x: number, y: number, target: EventTarget | null, preventDefault: () => void): boolean {
		if (!tracking) return false;

		const dx = x - startX;
		const dy = y - startY;

		if (!active) {
			if (dy < -4 || (!startOnHandle && Math.abs(dx) > dy && Math.abs(dx) > 4)) {
				resetGestureState();
				return false;
			}
			const minDelta = startOnHandle ? 4 : 8;
			const directionOk = startOnHandle ? dy >= Math.abs(dx) : dy > Math.abs(dx);
			if (dy < minDelta || !directionOk) {
				return false;
			}
			if (!startOnHandle && !areScrollContainersAtTop(target, node)) {
				resetGestureState();
				return false;
			}
			active = true;
			node.style.transition = 'none';
			node.style.willChange = 'transform';
		}

		preventDefault();
		const nextOffset = Math.max(0, dy);
		const now = performance.now();
		const dt = now - lastTime;
		if (dt > 0) {
			velocity = Math.max(0, (y - lastY) / dt);
		} else if (now > startTime) {
			velocity = Math.max(0, nextOffset / (now - startTime));
		}
		lastY = y;
		lastTime = now;
		offsetY = nextOffset;
		node.style.setProperty('--sheet-drag-y', `${offsetY}px`);
		node.style.transform = `translateY(${offsetY}px)`;
		return true;
	}

	function snapBack() {
		dismissing = false;
		clearDismissCheck();
		stopReopenObserver();
		clearDismissVars();
		if (prefersReducedMotion()) {
			clearInlineStyles();
			return;
		}
		node.style.transition = `transform ${SNAP_BACK_MS}ms cubic-bezier(0.22, 1, 0.36, 1)`;
		node.style.transform = 'translateY(0px)';
		clearSnapBackTimer();
		snapBackTimer = setTimeout(() => {
			clearInlineStyles();
		}, SNAP_BACK_MS + 40);
	}

	function watchForReopen() {
		stopReopenObserver();
		if (typeof MutationObserver === 'undefined') return;
		reopenObserver = new MutationObserver(() => {
			if (node.getAttribute('data-state') === 'open') {
				clearInlineStyles();
			}
		});
		reopenObserver.observe(node, { attributes: true, attributeFilter: ['data-state'] });
	}

	function scheduleDismissVerification() {
		clearDismissCheck();
		const verify = () => {
			dismissCheckFrame = null;
			dismissCheckUsesRaf = false;
			if (!dismissing) return;
			if (!node.isConnected) {
				clearInlineStyles();
				return;
			}
			if (node instanceof HTMLDialogElement) {
				if (!node.open) {
					clearInlineStyles();
				} else {
					snapBack();
				}
				return;
			}
			const state = node.getAttribute('data-state');
			if (state === 'closed') {
				watchForReopen();
				return;
			}
			if (state === 'open') {
				// Dismiss was vetoed (e.g. busy or unsaved-changes confirmation); return smoothly to rest.
				snapBack();
				return;
			}
		};

		if (typeof requestAnimationFrame === 'function') {
			dismissCheckUsesRaf = true;
			dismissCheckFrame = requestAnimationFrame(verify);
		} else {
			dismissCheckUsesRaf = false;
			dismissCheckFrame = setTimeout(verify, 0);
		}
	}

	function finishGesture(cancelled: boolean) {
		if (!tracking) return;
		const wasActive = active;
		const finalOffset = offsetY;
		const finalVelocity = velocity;
		resetGestureState();

		if (!wasActive) return;

		const height = node.getBoundingClientRect().height || node.offsetHeight || 400;
		if (!cancelled && shouldDismissSheetDrag(finalOffset, finalVelocity, height, currentOptions)) {
			dismissing = true;
			const reduced = prefersReducedMotion();
			const exitDurationMs = reduced
				? 0
				: computeSheetDismissDurationMs(finalOffset, finalVelocity, height);
			node.style.transition = '';
			node.style.setProperty('--sheet-drag-y', `${finalOffset}px`);
			node.style.setProperty('--sheet-exit-duration', `${exitDurationMs}ms`);
			node.style.setProperty('--sheet-exit-easing', DRAG_EXIT_EASING);
			node.style.transform = `translateY(${finalOffset}px)`;
			const overlay = currentOptions.getOverlay?.();
			if (overlay) {
				const overlayDurationMs = reduced ? 0 : Math.max(exitDurationMs, MIN_OVERLAY_EXIT_MS);
				overlay.style.setProperty('--sheet-overlay-exit-duration', `${overlayDurationMs}ms`);
			}
			currentOptions.onDismiss();
			scheduleDismissVerification();
		} else {
			snapBack();
		}
	}

	function onTouchStart(e: TouchEvent) {
		if (dismissing || node.getAttribute('data-state') === 'closed') return;
		if (e.touches.length !== 1) {
			if (active) {
				finishGesture(true);
			} else {
				resetGestureState();
			}
			return;
		}
		const maxWidth = currentOptions.maxViewportWidthPx ?? DEFAULT_MAX_VIEWPORT_WIDTH_PX;
		if (!isMobileViewport(maxWidth)) return;

		const touch = e.touches[0];
		if (isOnBackdrop(touch, e.target, node)) return;

		const onHandle = e.target instanceof Element && Boolean(e.target.closest('[data-sheet-drag-handle]'));
		if (!onHandle) {
			if (isInteractiveControl(e.target)) return;
			if (!areScrollContainersAtTop(e.target, node)) return;
		}

		beginTracking(touch.clientX, touch.clientY, e.target, null);
	}

	function onTouchMove(e: TouchEvent) {
		if (!tracking || activePointerId !== null) return;
		if (e.touches.length !== 1) {
			finishGesture(true);
			return;
		}
		const touch = e.touches[0];
		updateMovement(touch.clientX, touch.clientY, e.target, () => {
			if (e.cancelable) e.preventDefault();
		});
	}

	function onTouchEnd() {
		if (!tracking || activePointerId !== null) return;
		finishGesture(false);
	}

	function onTouchCancel() {
		if (!tracking || activePointerId !== null) return;
		finishGesture(true);
	}

	function onPointerDown(e: PointerEvent) {
		if (dismissing || node.getAttribute('data-state') === 'closed') return;
		if (e.pointerType === 'touch' || e.button !== 0) return;
		const maxWidth = currentOptions.maxViewportWidthPx ?? DEFAULT_MAX_VIEWPORT_WIDTH_PX;
		if (!isMobileViewport(maxWidth)) return;
		if (!(e.target instanceof Element) || !e.target.closest('[data-sheet-drag-handle]')) return;
		beginTracking(e.clientX, e.clientY, e.target, e.pointerId);
		attachWindowPointerListeners();
	}

	function onPointerMove(e: PointerEvent) {
		if (!tracking || activePointerId !== e.pointerId) return;
		updateMovement(e.clientX, e.clientY, e.target, () => {
			if (e.cancelable) e.preventDefault();
		});
	}

	function onPointerUp(e: PointerEvent) {
		if (!tracking || activePointerId !== e.pointerId) return;
		finishGesture(false);
	}

	function onPointerCancel(e: PointerEvent) {
		if (!tracking || activePointerId !== e.pointerId) return;
		finishGesture(true);
	}

	function onTransitionEnd(e: TransitionEvent) {
		if (e.target === node && e.propertyName === 'transform' && !active && !dismissing) {
			clearInlineStyles();
		}
	}

	node.addEventListener('touchstart', onTouchStart, { passive: true });
	node.addEventListener('touchmove', onTouchMove, { passive: false });
	node.addEventListener('touchend', onTouchEnd, { passive: true });
	node.addEventListener('touchcancel', onTouchCancel, { passive: true });
	node.addEventListener('pointerdown', onPointerDown);
	node.addEventListener('transitionend', onTransitionEnd);

	return {
		update(nextOptions: SheetDragOptions) {
			currentOptions = nextOptions;
		},
		destroy() {
			clearInlineStyles();
			resetGestureState();
			node.removeEventListener('touchstart', onTouchStart);
			node.removeEventListener('touchmove', onTouchMove);
			node.removeEventListener('touchend', onTouchEnd);
			node.removeEventListener('touchcancel', onTouchCancel);
			node.removeEventListener('pointerdown', onPointerDown);
			node.removeEventListener('transitionend', onTransitionEnd);
		}
	};
}
