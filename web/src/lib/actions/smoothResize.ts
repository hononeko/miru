import type { Action } from 'svelte/action';
import { prefersReducedMotion } from '$lib/motion';

export interface SmoothResizeOptions {
	/** Animation duration in milliseconds when expanding (default 240). */
	duration?: number;
	/** Optional faster duration in milliseconds when shrinking height (defaults to 75% of `duration`, e.g. 180ms for 240ms). */
	collapseDuration?: number;
	/** Optional delay in milliseconds before shrinking height begins (default 0; useful to stay in lockstep with delayed FLIP collapses). */
	collapseDelay?: number;
	/** CSS easing function (default Miru ease-out-quart). */
	easing?: string;
	/** Optional CSS easing function when shrinking height (defaults to `easing`). */
	collapseEasing?: string;
	/** Minimum pixel height delta required to animate (default 2). */
	threshold?: number;
	/** When false, height changes are tracked silently without animating (default true). */
	enabled?: boolean;
	/** When true, still animates vertical height changes even when container width changes simultaneously (default false). */
	animateOnWidthChange?: boolean;
	/** Whether to apply `overflow: hidden` during height animation (default true; set false for borderless card grids so exiting cards don't clip mid-fade). */
	clip?: boolean;
}

/**
 * Smoothly animates vertical height changes on a self-contained container (cards,
 * panels, collapsible slots) using ResizeObserver + Web Animations API.
 *
 * Uses `fill: 'both'` and `currentTime = 0` so keyframe 0 applies synchronously
 * before paint (preventing 1-frame downsize flashes), ignores self-inflicted
 * ResizeObserver frames during and immediately after animation (preventing
 * double-collapses), and is a no-op when reduced motion is active (Miru's in-app
 * `data-motion` override or OS `prefers-reduced-motion`).
 */
export const smoothResize: Action<HTMLElement, SmoothResizeOptions | undefined> = (node, initialOptions) => {
	let options = initialOptions ?? {};
	let lastHeight: number | null = null;
	let lastWidth: number | null = null;
	let activeAnim: Animation | null = null;
	let animating = false;
	let settling = false;
	let settleRaf: number | null = null;
	let savedOverflow = '';
	let savedContain = '';
	let clipped = false;

	function readSize(entry?: ResizeObserverEntry): { height: number; width: number | null } {
		const box = entry?.borderBoxSize?.[0];
		if (box && typeof box.blockSize === 'number' && box.blockSize > 0) {
			return {
				height: box.blockSize,
				width: typeof box.inlineSize === 'number' ? box.inlineSize : null
			};
		}
		const rect = node.getBoundingClientRect();
		return {
			height: rect.height,
			width: typeof rect.width === 'number' ? rect.width : null
		};
	}

	function didWidthChange(nextWidth: number | null): boolean {
		return lastWidth !== null && nextWidth !== null && Math.abs(nextWidth - lastWidth) >= 1;
	}

	function clearSettleRaf() {
		if (settleRaf !== null && typeof cancelAnimationFrame === 'function') {
			cancelAnimationFrame(settleRaf);
		}
		settleRaf = null;
	}

	function restoreClipStyles() {
		if (!clipped) return;
		node.style.overflow = savedOverflow;
		node.style.contain = savedContain;
		clipped = false;
	}

	function cancelActive() {
		clearSettleRaf();
		if (activeAnim) {
			const anim = activeAnim;
			activeAnim = null;
			anim.cancel();
			restoreClipStyles();
			animating = false;
		}
		settling = false;
	}

	function runResize(fromHeight: number, toHeight: number, isCatchup = false) {
		if (options.clip !== false) {
			savedOverflow = node.style.overflow;
			savedContain = node.style.contain;
			node.style.overflow = 'hidden';
			node.style.contain = 'layout style';
			clipped = true;
		}
		animating = true;
		lastHeight = toHeight;

		const shrinking = toHeight < fromHeight;
		const expandDuration = options.duration ?? 240;
		const shrinkDuration = options.collapseDuration ?? Math.round(expandDuration * 0.75);
		const collapseDelay = shrinking ? (options.collapseDelay ?? 0) : 0;
		const anim = node.animate(
			[{ height: `${fromHeight}px` }, { height: `${toHeight}px` }],
			{
				delay: collapseDelay,
				duration: shrinking ? shrinkDuration : expandDuration,
				easing: shrinking
					? (options.collapseEasing ?? options.easing ?? 'cubic-bezier(0.22, 1, 0.36, 1)')
					: (options.easing ?? 'cubic-bezier(0.22, 1, 0.36, 1)'),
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
			restoreClipStyles();
			animating = false;
			const { height: settledHeight, width: settledWidth } = readSize();
			const widthChanged = didWidthChange(settledWidth);
			if (settledWidth !== null) lastWidth = settledWidth;
			const threshold = options.threshold ?? 2;

			// If content changed while the animation was in flight (and width didn't, unless allowed), catch up smoothly once.
			if (
				(!widthChanged || options.animateOnWidthChange) &&
				!isCatchup &&
				options.enabled !== false &&
				Math.abs(settledHeight - toHeight) >= threshold &&
				!prefersReducedMotion()
			) {
				runResize(toHeight, settledHeight, true);
				return;
			}

			lastHeight = settledHeight;
			settling = true;

			if (typeof requestAnimationFrame === 'function') {
				settleRaf = requestAnimationFrame(() => {
					settleRaf = null;
					settling = false;
					const { height: finalHeight, width: finalWidth } = readSize();
					const rafWidthChanged = didWidthChange(finalWidth);
					if (finalWidth !== null) lastWidth = finalWidth;
					if (
						(!rafWidthChanged || options.animateOnWidthChange) &&
						options.enabled !== false &&
						lastHeight !== null &&
						Math.abs(finalHeight - lastHeight) >= threshold &&
						!prefersReducedMotion()
					) {
						runResize(lastHeight, finalHeight, true);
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
		const { height: nextHeight, width: nextWidth } = readSize(entries[0]);
		if (lastHeight === null) {
			lastHeight = nextHeight;
			lastWidth = nextWidth;
			return;
		}
		const widthChanged = didWidthChange(nextWidth);
		if (nextWidth !== null) lastWidth = nextWidth;
		const threshold = options.threshold ?? 2;
		if (
			(widthChanged && !options.animateOnWidthChange) ||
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
			const wasDisabled = options.enabled === false;
			options = next ?? {};
			if (options.enabled === false || wasDisabled) {
				if (options.enabled === false) cancelActive();
				const { height, width } = readSize();
				lastHeight = height;
				if (width !== null) lastWidth = width;
			}
		},
		destroy() {
			observer.disconnect();
			cancelActive();
		}
	};
};
