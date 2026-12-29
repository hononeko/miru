import { cleanup, fireEvent, render } from '@testing-library/svelte';
import { tick } from 'svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import OverlayScrollbar from './OverlayScrollbar.svelte';

function mockDesktopFinePointer(matches: boolean) {
	vi.spyOn(window, 'matchMedia').mockImplementation(
		(query: string) =>
			({
				matches: matches && query.includes('pointer: fine'),
				media: query,
				onchange: null,
				addEventListener: vi.fn(),
				removeEventListener: vi.fn(),
				addListener: vi.fn(),
				removeListener: vi.fn(),
				dispatchEvent: vi.fn()
			}) as unknown as MediaQueryList
	);
}

function setElementMetrics(
	el: HTMLElement,
	{
		clientHeight,
		scrollHeight,
		scrollTop = 0
	}: {
		clientHeight: number;
		scrollHeight: number;
		scrollTop?: number;
	}
) {
	Object.defineProperty(el, 'clientHeight', {
		configurable: true,
		value: clientHeight
	});
	Object.defineProperty(el, 'scrollHeight', {
		configurable: true,
		value: scrollHeight
	});
	Object.defineProperty(el, 'scrollTop', {
		configurable: true,
		writable: true,
		value: scrollTop
	});
}

describe('OverlayScrollbar', () => {
	beforeEach(() => {
		vi.useFakeTimers();
		vi.stubGlobal('requestAnimationFrame', (cb: FrameRequestCallback) => {
			cb(0);
			return 1;
		});
		vi.stubGlobal('cancelAnimationFrame', vi.fn());
	});

	afterEach(() => {
		vi.useRealTimers();
		vi.unstubAllGlobals();
		vi.restoreAllMocks();
		cleanup();
	});

	it('updates metrics when direct children swap from non-overflowing to overflowing and on scroll', async () => {
		mockDesktopFinePointer(true);

		const target = document.createElement('div');
		const initialChild = document.createElement('div');
		target.appendChild(initialChild);
		document.body.appendChild(target);

		// Start short (not scrollable)
		setElementMetrics(target, { clientHeight: 400, scrollHeight: 300, scrollTop: 0 });
		const { container } = render(OverlayScrollbar, { props: { target } });
		expect(container.querySelector('[data-visible]')).toBeNull();

		// Swap child to a tall step (e.g., modal loading spinner -> server list)
		target.removeChild(initialChild);
		const tallChild = document.createElement('div');
		target.appendChild(tallChild);
		setElementMetrics(target, { clientHeight: 400, scrollHeight: 1200, scrollTop: 0 });
		await Promise.resolve();
		await tick();

		const rail = container.querySelector('[data-visible]');
		expect(rail).not.toBeNull();
		expect(rail?.getAttribute('data-visible')).toBe('false');

		// Scrolling reveals the thumb and recalculates if height changed again without ResizeObserver firing
		setElementMetrics(target, { clientHeight: 400, scrollHeight: 1600, scrollTop: 400 });
		await fireEvent.scroll(target);
		expect(rail?.getAttribute('data-visible')).toBe('true');

		target.remove();
	});

	it('supports horizontal orientation with alwaysVisible and updates thumb offset on horizontal scroll', async () => {
		mockDesktopFinePointer(true);

		const target = document.createElement('div');
		Object.defineProperty(target, 'clientWidth', { configurable: true, value: 400 });
		Object.defineProperty(target, 'scrollWidth', { configurable: true, value: 1600 });
		Object.defineProperty(target, 'scrollLeft', { configurable: true, writable: true, value: 0 });
		document.body.appendChild(target);

		const { container } = render(OverlayScrollbar, {
			props: { target, orientation: 'horizontal', alwaysVisible: true }
		});

		const rail = container.querySelector('[data-orientation="horizontal"]') as HTMLElement | null;
		expect(rail).not.toBeNull();
		expect(rail?.getAttribute('data-visible')).toBe('true');

		const thumb = rail?.firstElementChild as HTMLElement | null;
		expect(thumb?.style.width).toBe('98px');
		expect(thumb?.style.transform).toBe('translate3d(4px, 0, 0)');

		target.scrollLeft = 600;
		await fireEvent.scroll(target);
		expect(thumb?.style.transform).toBe('translate3d(151px, 0, 0)');

		target.remove();
	});

	it('notifies onScrollableChange when overlay scrollability toggles', async () => {
		mockDesktopFinePointer(true);
		vi.stubGlobal('requestAnimationFrame', (cb: FrameRequestCallback) =>
			window.setTimeout(() => cb(0), 0)
		);
		vi.stubGlobal('cancelAnimationFrame', (id: number) => window.clearTimeout(id));
		const onScrollableChange = vi.fn();

		const target = document.createElement('div');
		Object.defineProperty(target, 'clientWidth', { configurable: true, value: 400 });
		Object.defineProperty(target, 'scrollWidth', { configurable: true, value: 300 });
		document.body.appendChild(target);

		render(OverlayScrollbar, {
			props: { target, orientation: 'horizontal', alwaysVisible: true, onScrollableChange }
		});
		await tick();
		expect(onScrollableChange).toHaveBeenLastCalledWith(false);

		Object.defineProperty(target, 'scrollWidth', { configurable: true, value: 900 });
		window.dispatchEvent(new Event('resize'));
		await vi.advanceTimersByTimeAsync(0);
		await tick();
		expect(onScrollableChange).toHaveBeenLastCalledWith(true);

		Object.defineProperty(target, 'scrollWidth', { configurable: true, value: 350 });
		window.dispatchEvent(new Event('resize'));
		await vi.advanceTimersByTimeAsync(0);
		await tick();
		expect(onScrollableChange).toHaveBeenLastCalledWith(false);

		target.remove();
	});
});
