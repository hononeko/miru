import type { TransitionConfig } from 'svelte/transition';
import type { MotionPreference } from '$api/types';

export function applyMotionPreference(mode: MotionPreference): void {
	if (typeof document === 'undefined') return;
	if (mode === 'system') {
		delete document.documentElement.dataset.motion;
	} else {
		document.documentElement.dataset.motion = mode;
	}
}

export function prefersReducedMotion(): boolean {
	if (typeof document !== 'undefined') {
		const override = document.documentElement.dataset.motion;
		if (override === 'reduced') return true;
		if (override === 'full') return false;
	}
	return (
		typeof window !== 'undefined' &&
		typeof window.matchMedia === 'function' &&
		window.matchMedia('(prefers-reduced-motion: reduce)').matches
	);
}

/**
 * Subscribes to changes in effective reduced-motion state (both Miru's `data-motion`
 * attribute override and the OS `prefers-reduced-motion: reduce` media query).
 */
export function watchReducedMotion(onChange: (reduced: boolean) => void): () => void {
	onChange(prefersReducedMotion());
	if (typeof window === 'undefined') return () => {};

	const cleanups: Array<() => void> = [];

	if (typeof window.matchMedia === 'function') {
		const mq = window.matchMedia('(prefers-reduced-motion: reduce)');
		const handleMediaChange = () => onChange(prefersReducedMotion());
		mq.addEventListener?.('change', handleMediaChange);
		cleanups.push(() => mq.removeEventListener?.('change', handleMediaChange));
	}

	if (typeof document !== 'undefined' && typeof MutationObserver === 'function') {
		const observer = new MutationObserver(() => onChange(prefersReducedMotion()));
		observer.observe(document.documentElement, {
			attributes: true,
			attributeFilter: ['data-motion']
		});
		cleanups.push(() => observer.disconnect());
	}

	return () => {
		for (const cleanup of cleanups) cleanup();
	};
}

/** Returns 0 when reduced motion is active (in-app data-motion="reduced" or OS prefers-reduced-motion), otherwise the requested duration in ms. */
export function motionDuration(ms: number): number {
	return prefersReducedMotion() ? 0 : ms;
}

/** Smooth cubic deceleration curve for fluid UI crossfades. */
export function easeOutCubic(t: number): number {
	return 1 - (1 - t) ** 3;
}

/** Symmetric cubic ease-in-out curve for gentle exits without abrupt initial drops. */
export function easeInOutCubic(t: number): number {
	return t < 0.5 ? 4 * t * t * t : 1 - (-2 * t + 2) ** 3 / 2;
}

/** Matches Miru's --ease-out-quart deceleration curve. */
export function easeOutQuart(t: number): number {
	return 1 - (1 - t) ** 4;
}

/** Fast ease-in curve for crisp exits. */
export function easeInQuad(t: number): number {
	return t * t;
}

export interface StreamCardTransitionOptions {
	duration?: number;
	delay?: number;
}

/**
 * Reads any pre-existing transform on a node (notably Svelte `animate:flip`'s `fix()`
 * translation applied to exiting items right before `out:` transitions start) so
 * compositor transitions compose with it instead of snapping elements to `(0, 0)`.
 */
function existingTransform(node: Element): string {
	const computed = typeof getComputedStyle === 'function' ? getComputedStyle(node).transform : '';
	if (computed && computed !== 'none') return computed;
	const inline = (node as HTMLElement).style?.transform ?? '';
	return inline && inline !== 'none' ? inline : '';
}

/** Quick entrance for appearing live stream cards; opacity-only under reduced motion. */
export function streamCardIn(
	node: Element,
	options: StreamCardTransitionOptions = {}
): TransitionConfig {
	const reduced = prefersReducedMotion();
	const requested = options.duration ?? 220;
	const base = reduced ? '' : existingTransform(node);
	const prefix = base ? `${base} ` : '';
	return {
		delay: reduced ? 0 : (options.delay ?? 0),
		duration: reduced ? Math.min(requested, 100) : requested,
		easing: easeOutQuart,
		css: (t, u) =>
			reduced
				? `opacity: ${t};`
				: `opacity: ${t}; transform: ${prefix}translateY(${(u * 6).toFixed(2)}px) scale(${(0.98 + 0.02 * t).toFixed(4)});`
	};
}

/** Faster exit for disappearing live stream cards; opacity-only under reduced motion. */
export function streamCardOut(
	node: Element,
	options: StreamCardTransitionOptions = {}
): TransitionConfig {
	const reduced = prefersReducedMotion();
	const requested = options.duration ?? 150;
	const base = reduced ? '' : existingTransform(node);
	const prefix = base ? `${base} ` : '';
	return {
		delay: 0,
		duration: reduced ? Math.min(requested, 80) : requested,
		easing: easeInQuad,
		css: (t, u) =>
			reduced
				? `opacity: ${t}; pointer-events: none;`
				: `opacity: ${t}; pointer-events: none; transform: ${prefix}translateY(${(-u * 4).toFixed(2)}px) scale(${(0.97 + 0.03 * t).toFixed(4)});`
	};
}

/**
 * Directional downward entrance for a finished stream sweeping into Recently Watched;
 * opacity-only under reduced motion.
 */
export function sweepIn(
	node: Element,
	options: StreamCardTransitionOptions = {}
): TransitionConfig {
	const reduced = prefersReducedMotion();
	const requested = options.duration ?? 260;
	const base = reduced ? '' : existingTransform(node);
	const prefix = base ? `${base} ` : '';
	return {
		delay: reduced ? 0 : (options.delay ?? 0),
		duration: reduced ? Math.min(requested, 100) : requested,
		easing: easeOutQuart,
		css: (t, u) =>
			reduced
				? `opacity: ${t};`
				: `opacity: ${t}; transform: ${prefix}translateY(${(-u * 10).toFixed(2)}px) scale(${(0.985 + 0.015 * t).toFixed(4)});`
	};
}

/** Clean exit when an older card is evicted from the bottom of Recently Watched. */
export function sweepOut(
	node: Element,
	options: StreamCardTransitionOptions = {}
): TransitionConfig {
	const reduced = prefersReducedMotion();
	const requested = options.duration ?? 150;
	const base = reduced ? '' : existingTransform(node);
	const prefix = base ? `${base} ` : '';
	return {
		delay: 0,
		duration: reduced ? Math.min(requested, 80) : requested,
		easing: easeInQuad,
		css: (t, u) =>
			reduced
				? `opacity: ${t}; pointer-events: none;`
				: `opacity: ${t}; pointer-events: none; transform: ${prefix}translateY(${(u * 4).toFixed(2)}px) scale(${(0.975 + 0.025 * t).toFixed(4)});`
	};
}

export interface LogEventTransitionOptions {
	duration?: number;
	delay?: number;
	y?: number;
}

/**
 * Calm downward settle for a newly logged event row entering the top of an Admin event log;
 * opacity-only under reduced motion and honors explicit `duration: 0`.
 */
export function logEventIn(
	node: Element,
	options: LogEventTransitionOptions = {}
): TransitionConfig {
	const reduced = prefersReducedMotion();
	const requested = options.duration ?? 220;
	const y = options.y ?? -8;
	const base = reduced ? '' : existingTransform(node);
	const prefix = base ? `${base} ` : '';
	return {
		delay: reduced ? 0 : (options.delay ?? 0),
		duration: reduced ? Math.min(requested, 100) : requested,
		easing: easeOutQuart,
		css: (t, u) =>
			reduced
				? `opacity: ${t};`
				: `opacity: ${t}; transform: ${prefix}translateY(${(u * y || 0).toFixed(2)}px);`
	};
}

/**
 * Clean downward exit for an older event row evicted off the bottom of a page when new rows arrive;
 * opacity-only under reduced motion and honors explicit `duration: 0`.
 */
export function logEventOut(
	node: Element,
	options: LogEventTransitionOptions = {}
): TransitionConfig {
	const reduced = prefersReducedMotion();
	const requested = options.duration ?? 140;
	const y = options.y ?? 6;
	const base = reduced ? '' : existingTransform(node);
	const prefix = base ? `${base} ` : '';
	return {
		delay: 0,
		duration: reduced ? Math.min(requested, 80) : requested,
		easing: easeInQuad,
		css: (t, u) =>
			reduced
				? `opacity: ${t}; pointer-events: none;`
				: `opacity: ${t}; pointer-events: none; transform: ${prefix}translateY(${(u * y || 0).toFixed(2)}px);`
	};
}

let cancelActiveScroll: (() => void) | null = null;

const SCROLL_CANCEL_KEYS = new Set(['ArrowUp', 'ArrowDown', 'PageUp', 'PageDown', 'Home', 'End', ' ']);

export interface StepSlideOptions {
	direction?: 1 | -1;
	duration?: number;
}

/**
 * Calm directional cross-slide for stepped composer transitions;
 * opacity-only under reduced motion.
 */
export function stepSlide(
	_node: Element,
	options: StepSlideOptions = {}
): TransitionConfig {
	const reduced = prefersReducedMotion();
	const direction = options.direction ?? 1;
	const requested = options.duration ?? 200;
	return {
		delay: 0,
		duration: reduced ? Math.min(requested, 90) : requested,
		easing: easeOutQuart,
		css: (t, u) =>
			reduced
				? `opacity: ${t};`
				: `opacity: ${t}; transform: translateX(${(u * 14 * direction).toFixed(2)}px);`
	};
}

export interface ModalBannerOptions {
	duration?: number;
	/** Optional vertical slide offset in pixels (default 6; set 0 for inline disclosures with a top border). */
	slideY?: number;
	/** Optional easing curve (defaults to `easeOutQuart`; pass `easeInQuad` for smooth deceleration on `out:` exits). */
	easing?: (t: number) => number;
}

/**
 * Smooth height/margin/padding disclosure for banners and inline panels;
 * scales vertical margins alongside height/padding/borders so neither the first
 * nor final frame snaps, and falls back to opacity-only under reduced motion.
 */
export function modalBanner(
	node: Element,
	options: ModalBannerOptions = {}
): TransitionConfig {
	const reduced = prefersReducedMotion();
	const requested = options.duration ?? 220;
	const easing = options.easing ?? easeOutQuart;
	if (reduced) {
		return {
			delay: 0,
			duration: Math.min(requested, 90),
			easing,
			css: (t) => `opacity: ${t};`
		};
	}
	const style = getComputedStyle(node);
	const height =
		node.getBoundingClientRect().height || node.scrollHeight || parseFloat(style.height) || 0;
	const paddingTop = parseFloat(style.paddingTop) || 0;
	const paddingBottom = parseFloat(style.paddingBottom) || 0;
	const marginTop = parseFloat(style.marginTop) || 0;
	const marginBottom = parseFloat(style.marginBottom) || 0;
	const borderTopWidth = parseFloat(style.borderTopWidth) || 0;
	const borderBottomWidth = parseFloat(style.borderBottomWidth) || 0;
	const slideY = options.slideY ?? 6;
	return {
		delay: 0,
		duration: requested,
		easing,
		css: (t, u) =>
			`overflow: hidden; min-height: 0; height: ${(t * height).toFixed(2)}px; padding-top: ${(t * paddingTop).toFixed(2)}px; padding-bottom: ${(t * paddingBottom).toFixed(2)}px; margin-top: ${(t * marginTop).toFixed(2)}px; margin-bottom: ${(t * marginBottom).toFixed(2)}px; border-top-width: ${(t * borderTopWidth).toFixed(2)}px; border-bottom-width: ${(t * borderBottomWidth).toFixed(2)}px; opacity: ${t};${slideY !== 0 ? ` transform: translateY(${(-u * slideY).toFixed(2)}px);` : ''}`
	};
}

export interface StaggeredDisclosureOptions {
	/** Total duration in milliseconds (default 280 on enter, 200 on exit). */
	duration?: number;
	/** Lead-in delay in milliseconds before card height accelerates so details begin revealing first (default 60ms). */
	heightDelayMs?: number;
	/** Whether this instance runs on enter ('in') or exit ('out'). */
	direction: 'in' | 'out';
}

/**
 * Choreographed disclosure for StreamCard's inline Details drawer:
 * on enter, details opacity and hairline lead immediately while card height ramps in
 * after a tiny delay and settles together on ease-out-quart; on exit, opacity clears
 * slightly ahead of the symmetric height collapse. Degrades to opacity-only under reduced motion.
 */
export function staggeredDisclosure(
	node: Element,
	options: StaggeredDisclosureOptions
): TransitionConfig {
	const reduced = prefersReducedMotion();
	const isIn = options.direction === 'in';
	const requested = options.duration ?? (isIn ? 280 : 200);
	if (reduced) {
		return {
			delay: 0,
			duration: Math.min(requested, 90),
			easing: easeOutQuart,
			css: (t) => `opacity: ${t};`
		};
	}
	const style = getComputedStyle(node);
	const height =
		node.getBoundingClientRect().height || node.scrollHeight || parseFloat(style.height) || 0;
	const paddingTop = parseFloat(style.paddingTop) || 0;
	const paddingBottom = parseFloat(style.paddingBottom) || 0;
	const marginTop = parseFloat(style.marginTop) || 0;
	const marginBottom = parseFloat(style.marginBottom) || 0;
	const borderTopWidth = parseFloat(style.borderTopWidth) || 0;
	const borderBottomWidth = parseFloat(style.borderBottomWidth) || 0;
	const delayMs = options.heightDelayMs ?? 60;
	const delayRatio = requested > 0 ? Math.min(0.4, Math.max(0, delayMs / requested)) : 0;

	return {
		delay: 0,
		duration: requested,
		// Linear t so details opacity/reveal and card height can follow distinct synced curves.
		easing: (t) => t,
		css: (t) => {
			if (isIn) {
				const opacity = easeOutCubic(Math.min(1, t / 0.65));
				const borderT = Math.min(1, t / Math.max(0.22, delayRatio));
				const heightT =
					delayRatio <= 0
						? easeOutQuart(t)
						: t <= delayRatio
							? 0.03 * (t / delayRatio)
							: 0.03 + 0.97 * easeOutQuart((t - delayRatio) / (1 - delayRatio));
				return `overflow: hidden; min-height: 0; height: ${(heightT * height).toFixed(2)}px; padding-top: ${(heightT * paddingTop).toFixed(2)}px; padding-bottom: ${(heightT * paddingBottom).toFixed(2)}px; margin-top: ${(heightT * marginTop).toFixed(2)}px; margin-bottom: ${(heightT * marginBottom).toFixed(2)}px; border-top-width: ${(borderT * borderTopWidth).toFixed(2)}px; border-bottom-width: ${(heightT * borderBottomWidth).toFixed(2)}px; opacity: ${opacity.toFixed(4)};`;
			}
			const heightT = easeInOutCubic(t);
			const opacity = t <= 0.18 ? 0 : easeOutCubic((t - 0.18) / 0.82);
			return `overflow: hidden; min-height: 0; height: ${(heightT * height).toFixed(2)}px; padding-top: ${(heightT * paddingTop).toFixed(2)}px; padding-bottom: ${(heightT * paddingBottom).toFixed(2)}px; margin-top: ${(heightT * marginTop).toFixed(2)}px; margin-bottom: ${(heightT * marginBottom).toFixed(2)}px; border-top-width: ${(heightT * borderTopWidth).toFixed(2)}px; border-bottom-width: ${(heightT * borderBottomWidth).toFixed(2)}px; opacity: ${opacity.toFixed(4)};`;
		}
	};
}

export interface ModeCrossfadeOptions {
	duration?: number;
	delay?: number;
	/** Vertical settle offset in pixels for entering panels (default 3). */
	y?: number;
}

/**
 * Calm entrance for an in-place panel mode switch (e.g. Transcode Root Causes breakdown <-> empty well).
 * Starts after a short lead so the outgoing pinned mode clears before incoming text settles;
 * falls back to an immediate opacity-only fade under reduced motion.
 */
export function modeCrossfadeIn(
	_node: Element,
	options: ModeCrossfadeOptions = {}
): TransitionConfig {
	const reduced = prefersReducedMotion();
	const requested = options.duration ?? 145;
	const y = options.y ?? 3;
	return {
		delay: reduced ? 0 : (options.delay ?? 60),
		duration: reduced ? Math.min(requested, 90) : requested,
		easing: easeOutQuart,
		css: (t, u) =>
			reduced
				? `opacity: ${(0.8 + 0.2 * t).toFixed(4)};`
				: `opacity: ${t}; transform: translateY(${(u * y).toFixed(2)}px);`
	};
}

/**
 * Fast pinned exit for an in-place panel mode switch inside a `relative` container paired with `smoothResize`.
 * Pulls the exiting subtree out of flow synchronously (`position: absolute; top: 0; left: 0; right: 0`)
 * before layout and `ResizeObserver` run, dissolving cleanly before `modeCrossfadeIn` enters so
 * outgoing and incoming text never overlap. Unmounts immediately under reduced motion.
 */
export function modeCrossfadeOut(
	node: Element,
	options: Pick<ModeCrossfadeOptions, 'duration'> = {}
): TransitionConfig {
	const reduced = prefersReducedMotion();
	if (reduced) {
		return { duration: 0 };
	}
	const el = node as HTMLElement;
	el.style.position = 'absolute';
	el.style.top = '0';
	el.style.left = '0';
	el.style.right = '0';
	el.style.pointerEvents = 'none';
	const requested = options.duration ?? 55;
	return {
		delay: 0,
		duration: requested,
		easing: easeInQuad,
		css: (t) => `opacity: ${t};`
	};
}

export interface BlurCrossfadeOptions {
	duration?: number;
	delay?: number;
	blurPx?: number;
	scale?: number;
	easing?: (t: number) => number;
	/** Pulls the exiting node out of document flow (`position: absolute`) so the parent can smoothly animate width to the incoming node. */
	pin?: boolean;
}

/**
 * Overlapping optical blur crossfade for in-place state switches (e.g. Playing <-> Paused on StreamCard);
 * falls back to an opacity-only crossfade under reduced motion.
 */
export function blurCrossfade(
	_node: Element,
	options: BlurCrossfadeOptions = {}
): TransitionConfig {
	const reduced = prefersReducedMotion();
	const requested = options.duration ?? 300;
	const easing = options.easing ?? easeOutCubic;
	const pinCss = options.pin ? 'position: absolute; pointer-events: none; ' : '';
	if (reduced) {
		return {
			delay: 0,
			duration: Math.min(requested, 100),
			easing,
			css: (t) => `${pinCss}opacity: ${t};`
		};
	}
	const blurPx = options.blurPx ?? 5;
	const startScale = options.scale ?? 0.95;
	return {
		delay: options.delay ?? 0,
		duration: requested,
		easing,
		css: (t, u) =>
			`${pinCss}will-change: opacity, filter, transform; opacity: ${t}; filter: blur(${(u * blurPx).toFixed(2)}px); transform: scale(${(startScale + (1 - startScale) * t).toFixed(4)});`
	};
}

export interface QuickScrollOptions {
	/** Scroll animation duration in milliseconds (default 320). */
	duration?: number;
	/**
	 * Vertical alignment inside the viewport (default `'start'`).
	 * - `'start'`: aligns the element's top edge with the top of the viewport (honoring `scroll-margin-top`).
	 * - `'nearest'`: scrolls only as needed to keep the element inside the viewport (honoring `topInset` / `bottomInset`),
	 *   or preserves `anchorTop` (clamped within those insets) when provided.
	 */
	block?: 'start' | 'nearest';
	/** Preferred viewport top offset (px) when `block === 'nearest'`, e.g. to keep a control anchored across a height change. */
	anchorTop?: number;
	/** Top viewport clearance in px when `block === 'nearest'` (defaults to CSS `scroll-margin-top` or 16). */
	topInset?: number;
	/** Bottom viewport clearance in px when `block === 'nearest'` (defaults to 16). */
	bottomInset?: number;
}

/**
 * Animates a crisp, quick ease-out-quart scroll to an element while honoring its CSS `scroll-margin-top`,
 * yielding immediately on manual user scroll input, and snapping instantly when reduced motion is active
 * (Miru's in-app `data-motion` override or OS `prefers-reduced-motion`).
 */
export function quickScrollToElement(
	el: HTMLElement | null | undefined,
	options: QuickScrollOptions = {}
): () => void {
	cancelActiveScroll?.();
	cancelActiveScroll = null;

	if (!el || typeof window === 'undefined') return () => {};

	const scrollMarginTop =
		typeof getComputedStyle === 'function'
			? Number.parseFloat(getComputedStyle(el).scrollMarginTop) || 0
			: 0;
	const block = options.block ?? 'start';
	const topPad = options.topInset ?? (scrollMarginTop || 16);
	const bottomPad = options.bottomInset ?? 16;
	const hasAnchorTop = typeof options.anchorTop === 'number' && Number.isFinite(options.anchorTop);

	// For `block: 'nearest'` without an explicit anchorTop, pick the alignment edge once so the target
	// cannot flip mid-animation once the element enters the viewport.
	let nearestEdge: 'top' | 'bottom' | null = null;
	if (block === 'nearest' && !hasAnchorTop) {
		const initialRect = el.getBoundingClientRect();
		const initialHeight = Number.isFinite(initialRect.height) ? initialRect.height : 0;
		const initialMaxTop = Math.max(topPad, window.innerHeight - bottomPad - initialHeight);
		if (initialRect.top < topPad) {
			nearestEdge = 'top';
		} else if (initialRect.top > initialMaxTop) {
			nearestEdge = 'bottom';
		} else {
			return () => {};
		}
	}

	const docEl = document.documentElement;
	const readTargetY = () => {
		const liveMaxScroll = Math.max(0, (docEl?.scrollHeight ?? 0) - window.innerHeight);
		const rect = el.getBoundingClientRect();
		let desiredTop = scrollMarginTop;
		if (block === 'nearest') {
			const rectHeight = Number.isFinite(rect.height) ? rect.height : 0;
			const maxTop = Math.max(topPad, window.innerHeight - bottomPad - rectHeight);
			if (hasAnchorTop) {
				desiredTop = Math.min(Math.max(options.anchorTop!, topPad), maxTop);
			} else {
				desiredTop = nearestEdge === 'bottom' ? maxTop : topPad;
			}
		}
		const liveRawTarget = rect.top + window.scrollY - desiredTop;
		return Math.min(Math.max(0, liveRawTarget), liveMaxScroll);
	};
	const targetY = readTargetY();
	const startY = window.scrollY;
	const delta = targetY - startY;

	if (Math.abs(delta) < 1) {
		return () => {};
	}

	if (
		prefersReducedMotion() ||
		typeof requestAnimationFrame !== 'function' ||
		typeof window.scrollTo !== 'function'
	) {
		if (typeof window.scrollTo === 'function') {
			window.scrollTo(0, targetY);
		} else if (typeof el.scrollIntoView === 'function') {
			el.scrollIntoView({ behavior: 'auto', block: block === 'nearest' ? 'nearest' : 'start' });
		}
		return () => {};
	}

	const duration = Math.max(1, options.duration ?? 320);
	const startTime = performance.now();
	let rafId: number | null = null;
	let stopped = false;

	const stop = () => {
		if (stopped) return;
		stopped = true;
		if (rafId !== null && typeof cancelAnimationFrame === 'function') {
			cancelAnimationFrame(rafId);
			rafId = null;
		}
		window.removeEventListener('wheel', stop);
		window.removeEventListener('touchstart', stop);
		window.removeEventListener('keydown', onKeyDown);
		if (cancelActiveScroll === stop) cancelActiveScroll = null;
	};

	const onKeyDown = (e: KeyboardEvent) => {
		if (SCROLL_CANCEL_KEYS.has(e.key)) stop();
	};

	window.addEventListener('wheel', stop, { passive: true });
	window.addEventListener('touchstart', stop, { passive: true });
	window.addEventListener('keydown', onKeyDown, { passive: true });
	cancelActiveScroll = stop;

	const step = (now: number) => {
		if (stopped) return;
		const liveTargetY = readTargetY();
		const progress = Math.min(1, Math.max(0, (now - startTime) / duration));
		window.scrollTo(0, startY + (liveTargetY - startY) * easeOutQuart(progress));
		if (progress < 1) {
			rafId = requestAnimationFrame(step);
		} else {
			stop();
		}
	};

	rafId = requestAnimationFrame(step);
	return stop;
}

export type ThemeTransitionOrigin =
	| Element
	| { clientX: number; clientY: number }
	| { x: number; y: number }
	| null
	| undefined;

export interface ThemeTransitionOptions {
	origin?: ThemeTransitionOrigin;
	duration?: number;
}

interface ViewTransitionLike {
	ready: Promise<void>;
	finished: Promise<void>;
}

let themeTransitionSeq = 0;

function resolveThemeTransitionOrigin(origin: ThemeTransitionOrigin): { x: number; y: number } {
	const fallbackX = typeof window !== 'undefined' ? window.innerWidth / 2 : 0;
	const fallbackY = typeof window !== 'undefined' ? window.innerHeight / 2 : 0;

	if (!origin) return { x: fallbackX, y: fallbackY };

	if (typeof Element !== 'undefined' && origin instanceof Element) {
		const rect = origin.getBoundingClientRect();
		if (rect.width > 0 || rect.height > 0) {
			return {
				x: rect.left + rect.width / 2,
				y: rect.top + rect.height / 2
			};
		}
		return { x: fallbackX, y: fallbackY };
	}

	if ('clientX' in origin && 'clientY' in origin) {
		if (
			Number.isFinite(origin.clientX) &&
			Number.isFinite(origin.clientY) &&
			(origin.clientX !== 0 || origin.clientY !== 0)
		) {
			return { x: origin.clientX, y: origin.clientY };
		}
		return { x: fallbackX, y: fallbackY };
	}

	if ('x' in origin && 'y' in origin && Number.isFinite(origin.x) && Number.isFinite(origin.y)) {
		return { x: origin.x, y: origin.y };
	}

	return { x: fallbackX, y: fallbackY };
}

/**
 * Runs a light/dark theme mutation inside a radial View Transition expanding from the
 * clicked/focused toggle control's center. Falls back immediately and synchronously when
 * reduced motion is active, the View Transitions API is unavailable, or WAAPI is absent.
 */
export function runThemeTransition(
	apply: () => void,
	options: ThemeTransitionOptions = {}
): void {
	if (typeof document === 'undefined' || typeof window === 'undefined' || prefersReducedMotion()) {
		apply();
		return;
	}

	const root = document.documentElement;
	if (
		typeof document.startViewTransition !== 'function' ||
		typeof root?.animate !== 'function'
	) {
		apply();
		return;
	}

	const { x, y } = resolveThemeTransitionOrigin(options.origin);
	const endRadius = Math.hypot(
		Math.max(x, window.innerWidth - x),
		Math.max(y, window.innerHeight - y)
	);
	const duration = Math.max(1, options.duration ?? 360);
	const seq = ++themeTransitionSeq;

	root.dataset.themeTransition = 'true';

	let transition: ViewTransitionLike;
	try {
		transition = document.startViewTransition(() => {
			apply();
		});
	} catch {
		if (seq === themeTransitionSeq) {
			delete root.dataset.themeTransition;
		}
		apply();
		return;
	}

	void Promise.resolve(transition.ready)
		.then(() => {
			root.animate(
				{
					clipPath: [
						`circle(0px at ${x.toFixed(1)}px ${y.toFixed(1)}px)`,
						`circle(${endRadius.toFixed(1)}px at ${x.toFixed(1)}px ${y.toFixed(1)}px)`
					]
				},
				{
					duration,
					easing: 'cubic-bezier(0.22, 1, 0.36, 1)',
					pseudoElement: '::view-transition-new(root)'
				}
			);
		})
		.catch(() => {
			// Ignore aborted or skipped view transitions
		});

	void Promise.resolve(transition.finished)
		.catch(() => {})
		.finally(() => {
			if (seq === themeTransitionSeq) {
				delete root.dataset.themeTransition;
			}
		});
}
