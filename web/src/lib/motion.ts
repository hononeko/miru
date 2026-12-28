import type { FlipParams } from 'svelte/animate';
import type { TransitionConfig } from 'svelte/transition';
import type { MotionPreference } from '$api/types';

export type TransitionDirection = 'in' | 'out' | 'both';
export type TransitionMeta = { direction?: TransitionDirection };
export type DeferredTransition = (opts: { direction: 'in' | 'out' }) => TransitionConfig;

const ASYMMETRIC_EXIT_RATIO = 0.75;
const MODAL_BANNER_DEFAULT_MS = 220;
const LOG_EVENT_IN_MS = 220;
const LOG_EVENT_OUT_MS = 140;
const LOG_EVENT_STAGGER_MS = 30;
const LOG_EVENT_STAGGER_MAX_MS = 120;
const MODE_CROSSFADE_IN_MS = 150;
const MODE_CROSSFADE_DELAY_MS = 75;
const MODE_CROSSFADE_OUT_MS = 45;
const MODE_CROSSFADE_Y = 3;
const BLUR_CROSSFADE_IN_MS = 215;
const BLUR_CROSSFADE_DELAY_MS = 45;
const BLUR_CROSSFADE_OUT_MS = 120;
const FLIP_DEFAULT_MS = 240;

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

/** Smooth quadratic deceleration curve for balanced list crossfades. */
export function easeOutQuad(t: number): number {
	return 1 - (1 - t) ** 2;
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
 * Standardized Svelte `animate:flip` options using Miru's ease-out-quart curve
 * and automatic reduced-motion suppression.
 */
export function miruFlip(
	duration: number | ((distance: number) => number) = FLIP_DEFAULT_MS,
	enabled = true,
	delay = 0
): FlipParams {
	return {
		delay: enabled ? motionDuration(delay) : 0,
		duration: (distance) => {
			if (!enabled) return 0;
			const resolved = typeof duration === 'function' ? duration(distance) : duration;
			return motionDuration(resolved);
		},
		easing: easeOutQuart
	};
}

/**
 * Shared enter options for Admin event-log rows with capped arrival stagger.
 */
export function logEventInOptions(arrived: boolean, arrivalIdx: number): LogEventTransitionOptions {
	if (!arrived) return { duration: 0 };
	return {
		duration: LOG_EVENT_IN_MS,
		delay: arrivalIdx >= 0 ? Math.min(arrivalIdx * LOG_EVENT_STAGGER_MS, LOG_EVENT_STAGGER_MAX_MS) : 0
	};
}

/**
 * Shared exit options for Admin event-log rows evicted when new rows arrive.
 */
export function logEventOutOptions(hasArrivals: boolean): LogEventTransitionOptions {
	return { duration: hasArrivals ? LOG_EVENT_OUT_MS : 0 };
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
	const requested = options.duration ?? LOG_EVENT_IN_MS;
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
	const requested = options.duration ?? LOG_EVENT_OUT_MS;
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

interface BoxMetrics {
	height: number;
	paddingTop: number;
	paddingBottom: number;
	marginTop: number;
	marginBottom: number;
	borderTopWidth: number;
	borderBottomWidth: number;
}

function measureBoxMetrics(node: Element): BoxMetrics {
	const style = getComputedStyle(node);
	return {
		height:
			node.getBoundingClientRect().height || node.scrollHeight || parseFloat(style.height) || 0,
		paddingTop: parseFloat(style.paddingTop) || 0,
		paddingBottom: parseFloat(style.paddingBottom) || 0,
		marginTop: parseFloat(style.marginTop) || 0,
		marginBottom: parseFloat(style.marginBottom) || 0,
		borderTopWidth: parseFloat(style.borderTopWidth) || 0,
		borderBottomWidth: parseFloat(style.borderBottomWidth) || 0
	};
}

function formatBoxMetricsCss(
	metrics: BoxMetrics,
	heightT: number,
	borderTopT = heightT
): string {
	return `overflow: hidden; min-height: 0; height: ${(heightT * metrics.height).toFixed(2)}px; padding-top: ${(heightT * metrics.paddingTop).toFixed(2)}px; padding-bottom: ${(heightT * metrics.paddingBottom).toFixed(2)}px; margin-top: ${(heightT * metrics.marginTop).toFixed(2)}px; margin-bottom: ${(heightT * metrics.marginBottom).toFixed(2)}px; border-top-width: ${(borderTopT * metrics.borderTopWidth).toFixed(2)}px; border-bottom-width: ${(heightT * metrics.borderBottomWidth).toFixed(2)}px;`;
}

export interface ModalBannerOptions {
	/** Enter duration in milliseconds (default 220). */
	duration?: number;
	/** Optional faster duration when collapsing on exit (defaults to 75% of `duration`, e.g. 165ms for 220ms). */
	exitDuration?: number;
	/** Optional vertical slide offset in pixels (default 6; set 0 for inline disclosures with a top border). */
	slideY?: number;
	/** Optional easing curve (defaults to `easeOutQuart` on enter and `easeOutCubic` on exit for immediate-response collapse). */
	easing?: (t: number) => number;
	/** Optional duration cap in milliseconds under reduced motion (defaults to `Math.min(effectiveDuration, 90)`; pass 0 for instant). */
	reducedDuration?: number;
}

function buildModalBanner(
	node: Element,
	options: ModalBannerOptions,
	isExit: boolean,
	cachedMetrics?: BoxMetrics | null
): { config: TransitionConfig; metrics: BoxMetrics | null } {
	const reduced = prefersReducedMotion();
	const enterDuration = options.duration ?? MODAL_BANNER_DEFAULT_MS;
	const effectiveDuration = isExit
		? (options.exitDuration ?? Math.round(enterDuration * ASYMMETRIC_EXIT_RATIO))
		: enterDuration;
	const easing = options.easing ?? (isExit ? easeOutCubic : easeOutQuart);
	if (reduced) {
		return {
			metrics: cachedMetrics ?? null,
			config: {
				delay: 0,
				duration: options.reducedDuration ?? (isExit ? 0 : Math.min(effectiveDuration, 90)),
				easing,
				css: (t) => `opacity: ${t};`
			}
		};
	}
	const inFlight = typeof node.getAnimations === 'function' && node.getAnimations().length > 0;
	const metrics = inFlight && cachedMetrics ? cachedMetrics : measureBoxMetrics(node);
	const slideY = options.slideY ?? 6;
	return {
		metrics: metrics.height > 0 ? metrics : (cachedMetrics ?? metrics),
		config: {
			delay: 0,
			duration: effectiveDuration,
			easing,
			css: (t, u) => {
				// On exit, clear opacity slightly ahead of the final 18% of height collapse so
				// text is never guillotined by overflow: hidden during the closing frames.
				const opacity = isExit ? (t <= 0.18 ? 0 : Math.min(1, (t - 0.18) / 0.82)) : t;
				const opacityCss = isExit ? opacity.toFixed(4) : String(opacity);
				return `${formatBoxMetricsCss(metrics, t)} opacity: ${opacityCss};${slideY !== 0 ? ` transform: translateY(${(-u * slideY).toFixed(2)}px);` : ''}`;
			}
		}
	};
}

/**
 * Smooth asymmetric height/margin/padding disclosure for banners and inline panels:
 * expands with `easeOutQuart` and collapses faster (`75%` duration, `easeOutCubic` for
 * immediate response with cushioned settle and anti-guillotine opacity lead), caches resting
 * box metrics across mid-flight interruptions so reversals never snap, and falls back to
 * opacity-only under reduced motion.
 */
export function modalBanner(node: Element, options?: ModalBannerOptions): TransitionConfig;
export function modalBanner(
	node: Element,
	options: ModalBannerOptions | undefined,
	meta: TransitionMeta
): TransitionConfig | DeferredTransition;
export function modalBanner(
	node: Element,
	options: ModalBannerOptions = {},
	meta?: TransitionMeta
): TransitionConfig | DeferredTransition {
	if (meta?.direction === 'both') {
		let cachedMetrics: BoxMetrics | null = null;
		return ({ direction }) => {
			const result = buildModalBanner(node, options, direction === 'out', cachedMetrics);
			cachedMetrics = result.metrics;
			return result.config;
		};
	}
	return buildModalBanner(node, options, meta?.direction === 'out').config;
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
	const metrics = measureBoxMetrics(node);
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
				return `${formatBoxMetricsCss(metrics, heightT, borderT)} opacity: ${opacity.toFixed(4)};`;
			}
			const heightT = easeInOutCubic(t);
			const opacity = t <= 0.18 ? 0 : easeOutCubic((t - 0.18) / 0.82);
			return `${formatBoxMetricsCss(metrics, heightT)} opacity: ${opacity.toFixed(4)};`;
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
	const requested = options.duration ?? MODE_CROSSFADE_IN_MS;
	const y = options.y ?? MODE_CROSSFADE_Y;
	return {
		delay: reduced ? 0 : (options.delay ?? MODE_CROSSFADE_DELAY_MS),
		duration: reduced ? Math.min(requested, 90) : requested,
		easing: easeOutCubic,
		css: (t, u) =>
			reduced
				? `opacity: ${(0.8 + 0.2 * t).toFixed(4)};`
				: `opacity: ${t}; transform: translateY(${(u * y).toFixed(2)}px);`
	};
}

/**
 * Fast pinned exit for an in-place panel mode switch inside a `relative` container paired with `smoothResize`.
 * Pulls the exiting subtree out of flow synchronously (`position: absolute; top: 0; left: 0; right: 0`)
 * before layout and `ResizeObserver` run, front-loading the dissolve (`easeOutQuart` over 45ms) so
 * outgoing text clears before a collapsing `smoothResize` border reaches it. Unmounts immediately under reduced motion.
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
	const requested = options.duration ?? MODE_CROSSFADE_OUT_MS;
	return {
		delay: 0,
		duration: requested,
		easing: easeOutQuart,
		css: (t) => `opacity: ${t};`
	};
}

/**
 * Calm entrance for a filtered request queue view settling in after an outgoing list departs;
 * opacity-only with zero spatial movement under reduced motion.
 */
export function requestListIn(
	_node: Element,
	options: ModeCrossfadeOptions = {}
): TransitionConfig {
	const reduced = prefersReducedMotion();
	const requested = options.duration ?? 180;
	const y = options.y ?? 6;
	return {
		delay: reduced ? 0 : (options.delay ?? 35),
		duration: reduced ? Math.min(requested, 90) : requested,
		easing: easeOutQuart,
		css: (t, u) =>
			reduced
				? `opacity: ${(0.8 + 0.2 * t).toFixed(4)};`
				: `opacity: ${t}; transform: translateY(${(u * y).toFixed(2)}px);`
	};
}

/**
 * Crisp upward-lifting dissolve for an outgoing filtered request list when switching tabs or filters.
 * Uses pure vertical translation (no container scale, so tall 25-card lists lift upward identically
 * to 3-card lists) and `easeOutQuad` over `95ms` paired with `requestListIn`'s `35ms` lead-in,
 * keeping combined opacity >= 0.50 with zero dark-trough blink and zero double-text muddiness.
 * Unmounts immediately under reduced motion.
 */
export function requestListOut(
	node: Element,
	options: Pick<ModeCrossfadeOptions, 'duration' | 'y'> = {}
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
	el.style.transformOrigin = '50% 0';
	const requested = options.duration ?? 95;
	const y = options.y ?? 6;
	return {
		delay: 0,
		duration: requested,
		easing: easeOutQuad,
		css: (t, u) => `opacity: ${t}; transform: translateY(${(-u * y).toFixed(2)}px);`
	};
}

/**
 * Front-loaded exit for a single request card leaving a FLIP-animated queue (Approve/Decline/Cancel/Sync).
 * Drops opacity quickly via `easeOutCubic` (`t = (1 - p)^3`) over `100ms` with `transform-origin: 50% 0`
 * so the card lifts upward cleanly before delayed sibling FLIP cards cross its lower half.
 * Unmounts immediately under reduced motion (where FLIP is 0ms) so exiting cards never overlap snapped siblings.
 */
export function requestCardOut(
	node: Element,
	options: StreamCardTransitionOptions = {}
): TransitionConfig {
	const reduced = prefersReducedMotion();
	if (reduced) {
		return { duration: 0 };
	}
	const requested = options.duration ?? 100;
	const base = existingTransform(node);
	const prefix = base ? `${base} ` : '';
	return {
		delay: 0,
		duration: requested,
		easing: easeOutCubic,
		css: (t, u) =>
			`transform-origin: 50% 0; opacity: ${t}; pointer-events: none; transform: ${prefix}translateY(${(-u * 4).toFixed(2)}px) scale(${(0.98 + 0.02 * t).toFixed(4)});`
	};
}

export interface BlurCrossfadeOptions {
	duration?: number;
	delay?: number;
	blurPx?: number;
	scale?: number;
	easing?: (t: number) => number;
	/** Pulls the exiting node out of document flow (`position: absolute`) so the parent can smoothly animate width to the incoming node. Defaults to true on `out:`. */
	pin?: boolean;
}

/**
 * Overlapping optical blur crossfade for in-place state switches (e.g. Playing <-> Paused on StreamCard);
 * front-loads the pinned exit (`120ms` `easeOutCubic`) before the entering badge sharpens (`45ms` lead + `215ms` = `260ms`)
 * so wider exiting labels never overhang narrower incoming pills. Under reduced motion, exits unmount immediately
 * (`duration: 0`) and entrances fade cleanly with zero text overlap.
 */
export function blurCrossfade(
	_node: Element,
	options: BlurCrossfadeOptions = {},
	meta?: TransitionMeta
): TransitionConfig {
	const reduced = prefersReducedMotion();
	const isExit = meta?.direction === 'out' || options.pin === true;
	const requested = options.duration ?? (isExit ? BLUR_CROSSFADE_OUT_MS : BLUR_CROSSFADE_IN_MS);
	const easing = options.easing ?? easeOutCubic;
	const pin = options.pin ?? meta?.direction === 'out';
	const pinCss = pin ? 'position: absolute; pointer-events: none; ' : '';
	if (reduced) {
		return {
			delay: 0,
			duration: isExit ? 0 : Math.min(requested, 90),
			easing,
			css: (t) => `${pinCss}opacity: ${t};`
		};
	}
	const blurPx = options.blurPx ?? 5;
	const startScale = options.scale ?? (isExit ? 0.95 : 0.96);
	return {
		delay: options.delay ?? (isExit ? 0 : BLUR_CROSSFADE_DELAY_MS),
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

export interface ToastTransitionOptions {
	/** Entrance edge (`'bottom'` on desktop, `'top'` on mobile). */
	edge?: 'top' | 'bottom';
	duration?: number;
}

/** Crisp entrance for floating in-app toast notifications; opacity-only under reduced motion. */
export function toastIn(
	node: Element,
	options: ToastTransitionOptions = {}
): TransitionConfig {
	const reduced = prefersReducedMotion();
	const requested = options.duration ?? 220;
	const y = options.edge === 'top' ? -8 : 8;
	const base = reduced ? '' : existingTransform(node);
	const prefix = base ? `${base} ` : '';
	return {
		delay: 0,
		duration: reduced ? Math.min(requested, 90) : requested,
		easing: easeOutQuart,
		css: (t, u) =>
			reduced
				? `opacity: ${t};`
				: `opacity: ${t}; transform: ${prefix}translateY(${(u * y).toFixed(2)}px) scale(${(0.98 + 0.02 * t).toFixed(4)});`
	};
}

/** Faster exit for dismissed or expired toast notifications; opacity-only under reduced motion. */
export function toastOut(
	node: Element,
	options: ToastTransitionOptions = {}
): TransitionConfig {
	const reduced = prefersReducedMotion();
	const requested = options.duration ?? 150;
	const isTop = options.edge === 'top';
	const base = reduced ? '' : existingTransform(node);
	const prefix = base ? `${base} ` : '';
	return {
		delay: 0,
		duration: reduced ? Math.min(requested, 80) : requested,
		easing: easeInQuad,
		css: (t, u) =>
			reduced
				? `opacity: ${t}; pointer-events: none;`
				: isTop
					? `opacity: ${t}; pointer-events: none; transform: ${prefix}translateY(${(-u * 6).toFixed(2)}px) scale(${(0.985 + 0.015 * t).toFixed(4)});`
					: `opacity: ${t}; pointer-events: none; transform: ${prefix}translateX(${(u * 10).toFixed(2)}px) scale(${(0.985 + 0.015 * t).toFixed(4)});`
	};
}

export interface PopoverTransitionOptions {
	duration?: number;
}

function popoverShift(side: string | null, distance: number): { x: number; y: number } {
	switch (side) {
		case 'top':
			return { x: 0, y: distance };
		case 'left':
			return { x: distance, y: 0 };
		case 'right':
			return { x: -distance, y: 0 };
		case 'bottom':
		default:
			return { x: 0, y: -distance };
	}
}

/**
 * Directional entrance for Floating UI popover/menu/select content; applies only to the inner
 * content element (inside `<div {...wrapperProps}>`) and degrades to opacity-only under reduced motion.
 */
export function popoverIn(
	node: Element,
	options: PopoverTransitionOptions = {}
): TransitionConfig {
	const reduced = prefersReducedMotion();
	const requested = options.duration ?? 180;
	if (reduced) {
		return {
			delay: 0,
			duration: Math.min(requested, 100),
			easing: easeOutQuart,
			css: (t) => `opacity: ${t};`
		};
	}
	const { x, y } = popoverShift(node.getAttribute('data-side'), 8);
	return {
		delay: 0,
		duration: requested,
		easing: easeOutQuart,
		css: (t, u) =>
			`opacity: ${t}; transform: translate3d(${(u * x).toFixed(2)}px, ${(u * y).toFixed(2)}px, 0) scale(${(0.95 + 0.05 * t).toFixed(4)});`
	};
}

/**
 * Crisp directional exit for Floating UI popover/menu/select content; disables pointer events
 * while exiting and degrades to opacity-only under reduced motion.
 */
export function popoverOut(
	node: Element,
	options: PopoverTransitionOptions = {}
): TransitionConfig {
	const reduced = prefersReducedMotion();
	const requested = options.duration ?? 120;
	if (reduced) {
		return {
			delay: 0,
			duration: Math.min(requested, 80),
			easing: easeInQuad,
			css: (t) => `opacity: ${t}; pointer-events: none;`
		};
	}
	const { x, y } = popoverShift(node.getAttribute('data-side'), 5);
	return {
		delay: 0,
		duration: requested,
		easing: easeInQuad,
		css: (t, u) =>
			`opacity: ${t}; pointer-events: none; transform: translate3d(${(u * x).toFixed(2)}px, ${(u * y).toFixed(2)}px, 0) scale(${(0.97 + 0.03 * t).toFixed(4)});`
	};
}
