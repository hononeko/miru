import { describe, expect, it, vi } from 'vitest';
import { createPointerAxisAnchor, resolveTriggerElement } from './popoverAnchor';

function makeMockElement(initialRect: { left: number; top: number; width: number; height: number }) {
	let current = { ...initialRect };
	const el = document.createElement('button');
	el.getBoundingClientRect = () =>
		({
			x: current.left,
			y: current.top,
			left: current.left,
			top: current.top,
			width: current.width,
			height: current.height,
			right: current.left + current.width,
			bottom: current.top + current.height,
			toJSON: () => current
		}) as DOMRect;

	return {
		el,
		moveTo(next: Partial<typeof initialRect>) {
			current = { ...current, ...next };
		}
	};
}

describe('createPointerAxisAnchor', () => {
	it('returns original element for compact triggers below wide and tall thresholds', () => {
		const { el } = makeMockElement({ left: 100, top: 200, width: 60, height: 32 });
		const anchor = createPointerAxisAnchor(el, { clientX: 115, clientY: 210 });
		expect(anchor).toBe(el);
		expect(resolveTriggerElement(anchor)).toBe(el);
	});

	it('returns original element for keyboard or synthetic clicks without coordinates', () => {
		const { el } = makeMockElement({ left: 40, top: 80, width: 320, height: 140 });

		expect(createPointerAxisAnchor(el, null)).toBe(el);
		expect(createPointerAxisAnchor(el, undefined)).toBe(el);
		expect(createPointerAxisAnchor(el, { clientX: 0, clientY: 0, detail: 0 })).toBe(el);
	});

	it('returns original element when element has zero dimensions', () => {
		const { el } = makeMockElement({ left: 40, top: 80, width: 0, height: 40 });
		expect(createPointerAxisAnchor(el, { clientX: 40, clientY: 90 })).toBe(el);
	});

	it('tracks clamped X axis on wide triggers and updates dynamically on scroll', () => {
		const { el, moveTo } = makeMockElement({ left: 100, top: 200, width: 300, height: 36 });

		const midAnchor = createPointerAxisAnchor(el, { clientX: 280, clientY: 215 });
		expect(midAnchor).not.toBe(el);
		expect(resolveTriggerElement(midAnchor)).toBe(el);

		let rect = midAnchor.getBoundingClientRect();
		expect(rect.left).toBe(280);
		expect(rect.width).toBe(0);
		expect(rect.top).toBe(200);
		expect(rect.height).toBe(36);

		// Simulates page or container scroll shifting the trigger element
		moveTo({ left: 80, top: 120 });
		rect = midAnchor.getBoundingClientRect();
		expect(rect.left).toBe(260);
		expect(rect.width).toBe(0);
		expect(rect.top).toBe(120);
		expect(rect.height).toBe(36);

		// Clamps near left and right edges with default 12px padding
		const leftEdgeAnchor = createPointerAxisAnchor(el, { clientX: 82, clientY: 130 });
		expect(leftEdgeAnchor.getBoundingClientRect().left).toBe(92);

		const rightEdgeAnchor = createPointerAxisAnchor(el, { clientX: 378, clientY: 130 });
		expect(rightEdgeAnchor.getBoundingClientRect().left).toBe(368);
	});

	it('tracks clamped Y axis on tall triggers and keeps full left/width', () => {
		const { el } = makeMockElement({ left: 150, top: 100, width: 36, height: 140 });

		const anchor = createPointerAxisAnchor(el, { clientX: 168, clientY: 195 });
		expect(anchor).not.toBe(el);

		const rect = anchor.getBoundingClientRect();
		expect(rect.left).toBe(150);
		expect(rect.width).toBe(36);
		expect(rect.top).toBe(195);
		expect(rect.height).toBe(0);

		const topClamped = createPointerAxisAnchor(el, { clientX: 168, clientY: 102 });
		expect(topClamped.getBoundingClientRect().top).toBe(112);

		const bottomClamped = createPointerAxisAnchor(el, { clientX: 168, clientY: 238 });
		expect(bottomClamped.getBoundingClientRect().top).toBe(228);
	});

	it('tracks both X and Y when trigger is both wide and tall', () => {
		const { el } = makeMockElement({ left: 50, top: 60, width: 160, height: 120 });

		const anchor = createPointerAxisAnchor(el, { clientX: 140, clientY: 135 });
		expect(anchor).not.toBe(el);

		const rect = anchor.getBoundingClientRect();
		expect(rect.left).toBe(140);
		expect(rect.top).toBe(135);
		expect(rect.width).toBe(0);
		expect(rect.height).toBe(0);
	});

	it('falls back cleanly when DOMRect constructor is unavailable', () => {
		const { el } = makeMockElement({ left: 10, top: 20, width: 200, height: 30 });
		vi.stubGlobal('DOMRect', undefined);
		try {
			const anchor = createPointerAxisAnchor(el, { clientX: 90, clientY: 30 });
			const rect = anchor.getBoundingClientRect();
			expect(rect.left).toBe(90);
			expect(rect.top).toBe(20);
			expect(rect.width).toBe(0);
			expect(rect.height).toBe(30);
			expect(rect.right).toBe(90);
			expect(rect.bottom).toBe(50);
		} finally {
			vi.unstubAllGlobals();
		}
	});
});
