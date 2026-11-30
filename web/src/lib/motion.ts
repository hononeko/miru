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
