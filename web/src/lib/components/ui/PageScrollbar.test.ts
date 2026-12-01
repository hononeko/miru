import { cleanup, fireEvent, render, screen } from '@testing-library/svelte';
import { tick } from 'svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import PageScrollbar from './PageScrollbar.svelte';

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

function setDocumentMetrics({
	clientHeight,
	scrollHeight,
	scrollY = 0
}: {
	clientHeight: number;
	scrollHeight: number;
	scrollY?: number;
}) {
	Object.defineProperty(document.documentElement, 'clientHeight', {
		configurable: true,
		value: clientHeight
	});
	Object.defineProperty(document.documentElement, 'scrollHeight', {
		configurable: true,
		value: scrollHeight
	});
	Object.defineProperty(window, 'scrollY', {
		configurable: true,
		writable: true,
		value: scrollY
	});
}

describe('PageScrollbar', () => {
	beforeEach(() => {
		vi.useFakeTimers();
		vi.stubGlobal('requestAnimationFrame', (cb: FrameRequestCallback) => {
			cb(0);
			return 1;
		});
		vi.stubGlobal('cancelAnimationFrame', vi.fn());
	});

	afterEach(() => {
		delete document.documentElement.dataset.motion;
		vi.useRealTimers();
		vi.unstubAllGlobals();
		vi.restoreAllMocks();
		cleanup();
		document.body.removeAttribute('data-scroll-locked');
		document.body.style.overflow = '';
	});

	it('renders nothing on touch devices or when the page does not overflow', () => {
		mockDesktopFinePointer(false);
		setDocumentMetrics({ clientHeight: 800, scrollHeight: 2400 });
		render(PageScrollbar);
		expect(screen.queryByTestId('page-scrollbar')).toBeNull();
		cleanup();

		mockDesktopFinePointer(true);
		setDocumentMetrics({ clientHeight: 800, scrollHeight: 800 });
		render(PageScrollbar);
		expect(screen.queryByTestId('page-scrollbar')).toBeNull();
	});

	it('stays hidden at rest, reveals while scrolling, and auto-hides after scrolling stops', async () => {
		mockDesktopFinePointer(true);
		setDocumentMetrics({ clientHeight: 800, scrollHeight: 2400, scrollY: 0 });
		render(PageScrollbar);

		const rail = screen.getByTestId('page-scrollbar');
		const thumb = screen.getByTestId('page-scrollbar-thumb');
		expect(rail.getAttribute('data-visible')).toBe('false');
		expect(thumb.getAttribute('style')).toContain('translate3d(0, 4px, 0)');

		// Scroll down halfway
		(window as { scrollY: number }).scrollY = 800;
		await fireEvent(window, new Event('scroll'));
		expect(rail.getAttribute('data-visible')).toBe('true');
		expect(thumb.getAttribute('style')).not.toContain('translate3d(0, 4px, 0)');

		// Still visible just before the idle delay expires
		vi.advanceTimersByTime(800);
		await tick();
		expect(rail.getAttribute('data-visible')).toBe('true');

		// Auto-hides after the 900ms idle timeout
		vi.advanceTimersByTime(150);
		await tick();
		expect(rail.getAttribute('data-visible')).toBe('false');
	});

	it('reveals on right-edge hover and supports dragging the thumb to scroll', async () => {
		mockDesktopFinePointer(true);
		setDocumentMetrics({ clientHeight: 800, scrollHeight: 2400, scrollY: 0 });
		const scrollToSpy = vi.spyOn(window, 'scrollTo').mockImplementation(((opts?: ScrollToOptions) => {
			if (opts && typeof opts.top === 'number') {
				(window as { scrollY: number }).scrollY = opts.top;
			}
		}) as typeof window.scrollTo);

		render(PageScrollbar);
		const rail = screen.getByTestId('page-scrollbar');
		const thumb = screen.getByTestId('page-scrollbar-thumb');

		await fireEvent.pointerEnter(rail);
		expect(rail.getAttribute('data-visible')).toBe('true');

		await fireEvent.pointerDown(thumb, { button: 0, clientY: 20, pointerId: 1 });
		await fireEvent.pointerMove(thumb, { clientY: 284, pointerId: 1 });
		expect(scrollToSpy).toHaveBeenCalledWith({ top: expect.any(Number), behavior: 'instant' });
		expect(window.scrollY).toBeGreaterThan(0);

		await fireEvent.pointerUp(thumb, { pointerId: 1 });
		await fireEvent.pointerLeave(rail);
		vi.advanceTimersByTime(950);
		await tick();
		expect(rail.getAttribute('data-visible')).toBe('false');
	});

	it('hides automatically while body scroll is locked for a modal', async () => {
		mockDesktopFinePointer(true);
		setDocumentMetrics({ clientHeight: 800, scrollHeight: 2400, scrollY: 200 });
		render(PageScrollbar);

		expect(screen.getByTestId('page-scrollbar')).toBeTruthy();

		document.body.setAttribute('data-scroll-locked', '');
		await tick();
		await Promise.resolve();
		expect(screen.queryByTestId('page-scrollbar')).toBeNull();

		document.body.removeAttribute('data-scroll-locked');
		await tick();
		await Promise.resolve();
		expect(screen.getByTestId('page-scrollbar')).toBeTruthy();
	});

	it('honors data-motion overrides when clicking the scrollbar track', async () => {
		mockDesktopFinePointer(true);
		setDocumentMetrics({ clientHeight: 800, scrollHeight: 2400, scrollY: 0 });
		const scrollToSpy = vi.spyOn(window, 'scrollTo').mockImplementation(() => {});

		render(PageScrollbar);
		const rail = screen.getByTestId('page-scrollbar');
		rail.getBoundingClientRect = () =>
			({
				top: 0,
				bottom: 800,
				left: 1266,
				right: 1280,
				width: 14,
				height: 800,
				x: 1266,
				y: 0,
				toJSON: () => ({})
			}) as DOMRect;

		document.documentElement.dataset.motion = 'reduced';
		await fireEvent.pointerDown(rail, { button: 0, clientY: 400 });
		expect(scrollToSpy).toHaveBeenLastCalledWith({ top: expect.any(Number), behavior: 'instant' });

		vi.spyOn(window, 'matchMedia').mockImplementation(
			(query: string) =>
				({
					matches: query.includes('pointer: fine') || query.includes('prefers-reduced-motion'),
					media: query,
					onchange: null,
					addEventListener: vi.fn(),
					removeEventListener: vi.fn(),
					addListener: vi.fn(),
					removeListener: vi.fn(),
					dispatchEvent: vi.fn()
				}) as unknown as MediaQueryList
		);
		document.documentElement.dataset.motion = 'full';
		await fireEvent.pointerDown(rail, { button: 0, clientY: 400 });
		expect(scrollToSpy).toHaveBeenLastCalledWith({ top: expect.any(Number), behavior: 'smooth' });
	});
});
