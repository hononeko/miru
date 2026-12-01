import { afterEach, describe, expect, it, vi } from 'vitest';
import { easeInQuad, easeOutQuart, motionDuration, streamCardIn, streamCardOut } from './motion';

describe('motion helpers', () => {
	afterEach(() => {
		vi.restoreAllMocks();
	});

	it('produces compositor-friendly opacity + transform CSS under normal motion and opacity-only under reduced motion', () => {
		const el = document.createElement('div');
		vi.spyOn(window, 'matchMedia').mockReturnValue({ matches: false } as MediaQueryList);

		const enter = streamCardIn(el);
		expect(enter.duration).toBe(220);
		expect(enter.easing).toBe(easeOutQuart);
		expect(enter.css?.(0, 1)).toContain('opacity: 0');
		expect(enter.css?.(0, 1)).toContain('translateY(6.00px)');
		expect(enter.css?.(1, 0)).toContain('scale(1.0000)');

		const exit = streamCardOut(el);
		expect(exit.duration).toBe(150);
		expect(exit.easing).toBe(easeInQuad);
		expect(exit.css?.(0, 1)).toContain('opacity: 0');
		expect(exit.css?.(0, 1)).toContain('pointer-events: none');
		expect(exit.css?.(0, 1)).toContain('translateY(-4.00px)');
		expect(motionDuration(220)).toBe(220);

		vi.spyOn(window, 'matchMedia').mockReturnValue({ matches: true } as MediaQueryList);
		const reducedEnter = streamCardIn(el, { delay: 40 });
		expect(reducedEnter.delay).toBe(0);
		expect(reducedEnter.duration).toBe(100);
		expect(reducedEnter.css?.(0.5, 0.5)).toBe('opacity: 0.5;');

		const reducedExit = streamCardOut(el);
		expect(reducedExit.duration).toBe(80);
		expect(reducedExit.css?.(0.5, 0.5)).toBe('opacity: 0.5; pointer-events: none;');
		expect(motionDuration(220)).toBe(0);
	});
});
