import type { TransitionConfig } from 'svelte/transition';

export function prefersReducedMotion(): boolean {
	return (
		typeof window !== 'undefined' &&
		typeof window.matchMedia === 'function' &&
		window.matchMedia('(prefers-reduced-motion: reduce)').matches
	);
}

/** Returns 0 under prefers-reduced-motion: reduce, otherwise the requested duration in ms. */
export function motionDuration(ms: number): number {
	return prefersReducedMotion() ? 0 : ms;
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

/** Quick entrance for appearing live stream cards; opacity-only under reduced motion. */
export function streamCardIn(
	_node: Element,
	options: StreamCardTransitionOptions = {}
): TransitionConfig {
	const reduced = prefersReducedMotion();
	return {
		delay: reduced ? 0 : (options.delay ?? 0),
		duration: reduced ? 100 : (options.duration ?? 220),
		easing: easeOutQuart,
		css: (t, u) =>
			reduced
				? `opacity: ${t};`
				: `opacity: ${t}; transform: translateY(${(u * 6).toFixed(2)}px) scale(${(0.98 + 0.02 * t).toFixed(4)});`
	};
}

/** Faster exit for disappearing live stream cards; opacity-only under reduced motion. */
export function streamCardOut(
	_node: Element,
	options: StreamCardTransitionOptions = {}
): TransitionConfig {
	const reduced = prefersReducedMotion();
	return {
		delay: 0,
		duration: reduced ? 80 : (options.duration ?? 150),
		easing: easeInQuad,
		css: (t, u) =>
			reduced
				? `opacity: ${t}; pointer-events: none;`
				: `opacity: ${t}; pointer-events: none; transform: translateY(${(-u * 4).toFixed(2)}px) scale(${(0.97 + 0.03 * t).toFixed(4)});`
	};
}
