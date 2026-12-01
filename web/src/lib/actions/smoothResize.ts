import type { Action } from 'svelte/action';
import { prefersReducedMotion } from '$lib/motion';

export interface SmoothResizeOptions {
	/** Animation duration in milliseconds (default 240). */
	duration?: number;
	/** CSS easing function (default Miru ease-out-quart). */
	easing?: string;
	/** Minimum pixel height delta required to animate (default 2). */
	threshold?: number;
	/** When false, height changes are tracked silently without animating (default true). */
	enabled?: boolean;
}

/**
 * Smoothly animates vertical height changes on a self-contained container (cards,
 * panels, collapsible slots) using ResizeObserver + Web Animations API.
 *
 * Uses `fill: 'both'` and `currentTime = 0` so keyframe 0 applies synchronously
 * before paint (preventing 1-frame downsize flashes), ignores self-inflicted
 * ResizeObserver frames during and immediately after animation (preventing
 * double-collapses), and is a no-op under prefers-reduced-motion: reduce.
 */
export const smoothResize: Action<HTMLElement, SmoothResizeOptions | undefined> = (node, initialOptions) => {
	let options = initialOptions ?? {};
	let lastHeight: number | null = null;
	let activeAnim: Animation | null = null;
	let animating = false;
	let settling = false;
	let settleRaf: number | null = null;
	let savedOverflow = '';

	function clearSettleRaf() {
		if (settleRaf !== null && typeof cancelAnimationFrame === 'function') {
			cancelAnimationFrame(settleRaf);
		}
		settleRaf = null;
	}

	function cancelActive() {
		clearSettleRaf();
		if (activeAnim) {
			const anim = activeAnim;
			activeAnim = null;
			anim.cancel();
			node.style.overflow = savedOverflow;
			animating = false;
		}
		settling = false;
	}

	function runResize(fromHeight: number, toHeight: number) {
		savedOverflow = node.style.overflow;
		node.style.overflow = 'hidden';
		animating = true;
		lastHeight = toHeight;

		const anim = node.animate(
			[{ height: `${fromHeight}px` }, { height: `${toHeight}px` }],
			{
				duration: options.duration ?? 240,
				easing: options.easing ?? 'cubic-bezier(0.22, 1, 0.36, 1)',
				fill: 'both'
			}
		);
		// Lock keyframe 0 synchronously before the browser paints to prevent a 1-frame downsize flash.
		try {
			anim.currentTime = 0;
		} catch {
			// Some test shims leave currentTime read-only.
		}
		anim.finished?.catch(() => {});
		activeAnim = anim;

		const finish = () => {
			if (activeAnim !== anim) return;
			activeAnim = null;
			anim.cancel();
			node.style.overflow = savedOverflow;
			animating = false;
			const settledHeight = node.getBoundingClientRect().height;
			lastHeight = settledHeight;
			settling = true;

			if (typeof requestAnimationFrame === 'function') {
				settleRaf = requestAnimationFrame(() => {
					settleRaf = null;
					settling = false;
					const finalHeight = node.getBoundingClientRect().height;
					const threshold = options.threshold ?? 2;
					if (
						lastHeight !== null &&
						Math.abs(finalHeight - lastHeight) >= threshold &&
						!prefersReducedMotion()
					) {
						runResize(lastHeight, finalHeight);
					} else {
						lastHeight = finalHeight;
					}
				});
			} else {
				settling = false;
			}
		};

		anim.onfinish = finish;
		anim.oncancel = finish;
	}

	if (typeof ResizeObserver === 'undefined' || typeof node.animate !== 'function') {
		return {
			update(next) {
				options = next ?? {};
			}
		};
	}

	const observer = new ResizeObserver((entries) => {
		if (animating || settling) return;
		const entryHeight = entries[0]?.borderBoxSize?.[0]?.blockSize;
		const nextHeight =
			typeof entryHeight === 'number' && entryHeight > 0
				? entryHeight
				: node.getBoundingClientRect().height;
		if (lastHeight === null) {
			lastHeight = nextHeight;
			return;
		}
		const threshold = options.threshold ?? 2;
		if (
			options.enabled === false ||
			Math.abs(nextHeight - lastHeight) < threshold ||
			prefersReducedMotion()
		) {
			lastHeight = nextHeight;
			return;
		}
		runResize(lastHeight, nextHeight);
	});

	observer.observe(node);

	return {
		update(next) {
			options = next ?? {};
			if (options.enabled === false) {
				cancelActive();
				lastHeight = node.getBoundingClientRect().height;
			}
		},
		destroy() {
			observer.disconnect();
			cancelActive();
		}
	};
};
