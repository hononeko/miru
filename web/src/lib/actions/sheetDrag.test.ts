import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { computeSheetDismissDurationMs, sheetDrag, shouldDismissSheetDrag } from './sheetDrag';

function createSheetDom(scrollTop = 0, tagName: 'div' | 'dialog' = 'div') {
	const sheet = document.createElement(tagName);
	Object.defineProperty(sheet, 'offsetHeight', { configurable: true, value: 480 });
	sheet.getBoundingClientRect = () =>
		({
			top: 100,
			left: 0,
			right: 390,
			bottom: 580,
			width: 390,
			height: 480,
			x: 0,
			y: 100,
			toJSON: () => ({})
		}) as DOMRect;

	const handle = document.createElement('div');
	handle.setAttribute('data-sheet-drag-handle', '');
	const body = document.createElement('div');
	Object.defineProperty(body, 'scrollTop', { configurable: true, writable: true, value: scrollTop });

	sheet.appendChild(handle);
	sheet.appendChild(body);
	document.body.appendChild(sheet);
	return { sheet, handle, body };
}

function dispatchTouch(target: EventTarget, type: string, clientX: number, clientY: number) {
	const touches = type === 'touchend' || type === 'touchcancel' ? [] : [{ clientX, clientY }];
	const event = new Event(type, { bubbles: true, cancelable: true }) as unknown as TouchEvent;
	Object.defineProperty(event, 'touches', { value: touches });
	Object.defineProperty(event, 'changedTouches', { value: [{ clientX, clientY }] });
	target.dispatchEvent(event);
}

function dispatchPointer(
	target: EventTarget,
	type: string,
	clientX: number,
	clientY: number,
	pointerType = 'mouse',
	pointerId = 1
) {
	const event = new Event(type, { bubbles: true, cancelable: true }) as unknown as PointerEvent;
	Object.defineProperty(event, 'clientX', { value: clientX });
	Object.defineProperty(event, 'clientY', { value: clientY });
	Object.defineProperty(event, 'pointerType', { value: pointerType });
	Object.defineProperty(event, 'pointerId', { value: pointerId });
	Object.defineProperty(event, 'button', { value: 0 });
	target.dispatchEvent(event);
}

describe('shouldDismissSheetDrag', () => {
	it('evaluates distance, proportional height, and flick velocity thresholds', () => {
		expect(shouldDismissSheetDrag(0, 1.5, 480)).toBe(false);
		expect(shouldDismissSheetDrag(-20, 1.5, 480)).toBe(false);
		expect(shouldDismissSheetDrag(110, 0.1, 480)).toBe(true);
		expect(shouldDismissSheetDrag(70, 0.05, 240)).toBe(true);
		expect(shouldDismissSheetDrag(45, 0.6, 480)).toBe(true);
		expect(shouldDismissSheetDrag(20, 0.8, 480)).toBe(false);
		expect(shouldDismissSheetDrag(45, 0.2, 480)).toBe(false);
	});
});

describe('computeSheetDismissDurationMs', () => {
	it('scales exit duration by remaining distance and release velocity', () => {
		expect(computeSheetDismissDurationMs(120, 0.1, 480)).toBeGreaterThanOrEqual(85);
		expect(computeSheetDismissDurationMs(120, 0.1, 480)).toBeLessThanOrEqual(200);
		expect(computeSheetDismissDurationMs(440, 0.1, 480)).toBe(85);
		expect(computeSheetDismissDurationMs(60, 5, 480)).toBeLessThan(
			computeSheetDismissDurationMs(60, 0.1, 480)
		);
		expect(computeSheetDismissDurationMs(520, 0.2, 480)).toBe(0);
	});
});

describe('sheetDrag action', () => {
	const originalWidth = window.innerWidth;

	beforeEach(() => {
		vi.useFakeTimers();
		Object.defineProperty(window, 'innerWidth', { configurable: true, writable: true, value: 390 });
	});

	afterEach(() => {
		delete document.documentElement.dataset.motion;
		vi.useRealTimers();
		vi.restoreAllMocks();
		Object.defineProperty(window, 'innerWidth', { configurable: true, writable: true, value: originalWidth });
		document.body.innerHTML = '';
	});

	it('preserves dragged offset and CSS exit variables on dismiss so the sheet glides off without snapping back', () => {
		const onDismiss = vi.fn();
		const { sheet, handle } = createSheetDom();
		const overlay = document.createElement('div');
		sheet.setAttribute('data-state', 'open');
		onDismiss.mockImplementation(() => {
			sheet.setAttribute('data-state', 'closed');
		});
		const action = sheetDrag(sheet, { onDismiss, getOverlay: () => overlay });

		dispatchTouch(handle, 'touchstart', 150, 120);
		dispatchTouch(handle, 'touchmove', 150, 140);
		expect(sheet.style.transform).toBe('translateY(20px)');
		expect(sheet.style.getPropertyValue('--sheet-drag-y')).toBe('20px');

		vi.advanceTimersByTime(100);
		dispatchTouch(handle, 'touchmove', 150, 250);
		expect(sheet.style.transform).toBe('translateY(130px)');

		dispatchTouch(handle, 'touchend', 150, 250);
		expect(onDismiss).toHaveBeenCalledTimes(1);
		expect(sheet.style.transform).toBe('translateY(130px)');
		expect(sheet.style.getPropertyValue('--sheet-drag-y')).toBe('130px');
		expect(sheet.style.getPropertyValue('--sheet-exit-duration')).toMatch(/^\d+ms$/);
		expect(sheet.style.getPropertyValue('--sheet-exit-easing')).toContain('cubic-bezier');
		expect(overlay.style.getPropertyValue('--sheet-overlay-exit-duration')).toMatch(/^\d+ms$/);
		expect(sheet.style.transition).toBe('');

		// After the next frame with data-state="closed", offset stays intact until unmount
		vi.advanceTimersByTime(32);
		expect(sheet.style.transform).toBe('translateY(130px)');
		expect(sheet.style.getPropertyValue('--sheet-drag-y')).toBe('130px');

		// Ignores stray touches while closing
		dispatchTouch(handle, 'touchstart', 150, 250);
		dispatchTouch(handle, 'touchmove', 150, 320);
		expect(sheet.style.transform).toBe('translateY(130px)');

		action.destroy();
		expect(sheet.style.transform).toBe('');
		expect(sheet.style.getPropertyValue('--sheet-drag-y')).toBe('');
		expect(overlay.style.getPropertyValue('--sheet-overlay-exit-duration')).toBe('');
	});

	it('snaps back cleanly if onDismiss is vetoed and the dialog stays open', () => {
		const onDismiss = vi.fn();
		const { sheet, handle } = createSheetDom();
		sheet.setAttribute('data-state', 'open');
		const action = sheetDrag(sheet, { onDismiss });

		dispatchTouch(handle, 'touchstart', 150, 120);
		vi.advanceTimersByTime(80);
		dispatchTouch(handle, 'touchmove', 150, 260);
		dispatchTouch(handle, 'touchend', 150, 260);
		expect(onDismiss).toHaveBeenCalledTimes(1);

		// Next animation frame detects data-state is still "open" and springs back to rest
		vi.advanceTimersByTime(32);
		expect(sheet.style.transform).toBe('translateY(0px)');
		expect(sheet.style.getPropertyValue('--sheet-drag-y')).toBe('');

		vi.advanceTimersByTime(250);
		expect(sheet.style.transform).toBe('');
		action.destroy();
	});

	it('clears inline styles on reopen if data-state flips back from closed to open mid-exit', async () => {
		const { sheet, handle } = createSheetDom();
		sheet.setAttribute('data-state', 'open');
		const action = sheetDrag(sheet, {
			onDismiss: () => sheet.setAttribute('data-state', 'closed')
		});

		dispatchTouch(handle, 'touchstart', 150, 120);
		dispatchTouch(handle, 'touchmove', 150, 260);
		dispatchTouch(handle, 'touchend', 150, 260);
		vi.advanceTimersByTime(32);
		expect(sheet.style.getPropertyValue('--sheet-drag-y')).toBe('140px');

		sheet.setAttribute('data-state', 'open');
		await Promise.resolve();
		expect(sheet.style.transform).toBe('');
		expect(sheet.style.getPropertyValue('--sheet-drag-y')).toBe('');
		action.destroy();
	});

	it('uses 0ms exit duration under reduced motion while still avoiding snap-back before unmount', () => {
		document.documentElement.dataset.motion = 'reduced';
		const { sheet, handle } = createSheetDom();
		const overlay = document.createElement('div');
		sheet.setAttribute('data-state', 'open');
		const action = sheetDrag(sheet, {
			getOverlay: () => overlay,
			onDismiss: () => sheet.setAttribute('data-state', 'closed')
		});

		dispatchTouch(handle, 'touchstart', 150, 120);
		dispatchTouch(handle, 'touchmove', 150, 260);
		dispatchTouch(handle, 'touchend', 150, 260);
		expect(sheet.style.transform).toBe('translateY(140px)');
		expect(sheet.style.getPropertyValue('--sheet-exit-duration')).toBe('0ms');
		expect(overlay.style.getPropertyValue('--sheet-overlay-exit-duration')).toBe('0ms');

		action.destroy();
	});

	it('clears inline styles after a native dialog closes on swipe dismiss', () => {
		const { sheet, handle } = createSheetDom(0, 'dialog');
		Object.defineProperty(sheet, 'open', { configurable: true, writable: true, value: true });
		const onDismiss = vi.fn(() => {
			Object.defineProperty(sheet, 'open', { configurable: true, writable: true, value: false });
		});
		const action = sheetDrag(sheet, { onDismiss });

		dispatchTouch(handle, 'touchstart', 150, 120);
		dispatchTouch(handle, 'touchmove', 150, 260);
		dispatchTouch(handle, 'touchend', 150, 260);
		expect(onDismiss).toHaveBeenCalledTimes(1);

		vi.advanceTimersByTime(32);
		expect(sheet.style.transform).toBe('');
		expect(sheet.style.getPropertyValue('--sheet-drag-y')).toBe('');
		action.destroy();
	});

	it('snaps back without dismissing for small sub-threshold drags', () => {
		const onDismiss = vi.fn();
		const { sheet, handle } = createSheetDom();
		const action = sheetDrag(sheet, { onDismiss });

		dispatchTouch(handle, 'touchstart', 150, 120);
		vi.advanceTimersByTime(300);
		dispatchTouch(handle, 'touchmove', 150, 150);
		expect(sheet.style.transform).toBe('translateY(30px)');

		vi.advanceTimersByTime(300);
		dispatchTouch(handle, 'touchend', 150, 150);
		expect(onDismiss).not.toHaveBeenCalled();
		expect(sheet.style.transform).toBe('translateY(0px)');

		vi.advanceTimersByTime(250);
		expect(sheet.style.transform).toBe('');

		action.destroy();
	});

	it('snaps back immediately without transition under reduced motion preference', () => {
		document.documentElement.dataset.motion = 'reduced';
		const onDismiss = vi.fn();
		const { sheet, handle } = createSheetDom();
		const action = sheetDrag(sheet, { onDismiss });

		dispatchTouch(handle, 'touchstart', 150, 120);
		vi.advanceTimersByTime(300);
		dispatchTouch(handle, 'touchmove', 150, 150);
		expect(sheet.style.transform).toBe('translateY(30px)');

		vi.advanceTimersByTime(300);
		dispatchTouch(handle, 'touchend', 150, 150);
		expect(onDismiss).not.toHaveBeenCalled();
		expect(sheet.style.transform).toBe('');
		expect(sheet.style.transition).toBe('');

		action.destroy();
	});

	it('ignores body drag when scrolled down, and allows body drag when at scrollTop === 0', () => {
		const onDismiss = vi.fn();
		const { sheet, body } = createSheetDom(64);
		const action = sheetDrag(sheet, { onDismiss });

		dispatchTouch(body, 'touchstart', 150, 200);
		dispatchTouch(body, 'touchmove', 150, 360);
		expect(sheet.style.transform).toBe('');
		dispatchTouch(body, 'touchend', 150, 360);
		expect(onDismiss).not.toHaveBeenCalled();

		body.scrollTop = 0;
		dispatchTouch(body, 'touchstart', 150, 200);
		vi.advanceTimersByTime(50);
		dispatchTouch(body, 'touchmove', 150, 340);
		expect(sheet.style.transform).toBe('translateY(140px)');
		dispatchTouch(body, 'touchend', 150, 340);
		expect(onDismiss).toHaveBeenCalledTimes(1);

		action.destroy();
	});

	it('ignores drags on the backdrop of a native dialog, which target the dialog itself', () => {
		const onDismiss = vi.fn();
		const { sheet } = createSheetDom(0, 'dialog');
		const action = sheetDrag(sheet, { onDismiss });

		dispatchTouch(sheet, 'touchstart', 150, 40);
		dispatchTouch(sheet, 'touchmove', 150, 300);
		expect(sheet.style.transform).toBe('');
		dispatchTouch(sheet, 'touchend', 150, 300);
		expect(onDismiss).not.toHaveBeenCalled();

		// The dialog's own padding still drags
		dispatchTouch(sheet, 'touchstart', 150, 120);
		dispatchTouch(sheet, 'touchmove', 150, 300);
		expect(sheet.style.transform).toBe('translateY(180px)');
		dispatchTouch(sheet, 'touchend', 150, 300);
		expect(onDismiss).toHaveBeenCalledTimes(1);

		action.destroy();
	});

	it('does not activate on desktop viewports', () => {
		Object.defineProperty(window, 'innerWidth', { configurable: true, writable: true, value: 1280 });
		const onDismiss = vi.fn();
		const { sheet, handle } = createSheetDom();
		const action = sheetDrag(sheet, { onDismiss });

		dispatchTouch(handle, 'touchstart', 150, 120);
		dispatchTouch(handle, 'touchmove', 150, 300);
		dispatchTouch(handle, 'touchend', 150, 300);
		expect(sheet.style.transform).toBe('');
		expect(onDismiss).not.toHaveBeenCalled();

		action.destroy();
	});

	it('supports mouse/pointer dragging on the drag handle at mobile widths', () => {
		const onDismiss = vi.fn();
		const { sheet, handle } = createSheetDom();
		const action = sheetDrag(sheet, { onDismiss });

		dispatchPointer(handle, 'pointerdown', 180, 110);
		vi.advanceTimersByTime(40);
		dispatchPointer(window, 'pointermove', 180, 230);
		expect(sheet.style.transform).toBe('translateY(120px)');
		dispatchPointer(window, 'pointerup', 180, 230);
		expect(onDismiss).toHaveBeenCalledTimes(1);

		action.destroy();
	});
});
