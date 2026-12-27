import { cleanup, fireEvent, render, screen } from '@testing-library/svelte';
import { afterEach, describe, expect, it, vi } from 'vitest';
import BackToTop from './BackToTop.svelte';

function setScrollMetrics({
	clientHeight,
	scrollHeight,
	scrollY
}: {
	clientHeight: number;
	scrollHeight: number;
	scrollY: number;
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
		value: scrollY
	});
}

describe('BackToTop', () => {
	afterEach(() => {
		vi.restoreAllMocks();
		delete document.documentElement.dataset.motion;
		document.body.removeAttribute('data-scroll-locked');
		document.body.style.overflow = '';
		cleanup();
	});

	it('stays hidden on short pages and reveals once scrolled past the threshold on long pages', async () => {
		const rafSpy = vi.spyOn(window, 'requestAnimationFrame').mockImplementation((cb) => {
			cb(16);
			return 1;
		});
		const scrollToSpy = vi.spyOn(window, 'scrollTo').mockImplementation(() => {});

		try {
			// Short page: never shows even if scrollY is nonzero
			setScrollMetrics({ clientHeight: 800, scrollHeight: 1100, scrollY: 300 });
			render(BackToTop);

			const btn = screen.getByTestId('back-to-top');
			expect(btn.getAttribute('data-visible')).toBe('false');
			expect(btn.getAttribute('aria-hidden')).toBe('true');
			expect(btn.getAttribute('tabindex')).toBe('-1');

			// Long page near top: still hidden
			setScrollMetrics({ clientHeight: 800, scrollHeight: 2800, scrollY: 120 });
			await fireEvent.scroll(window);
			expect(btn.getAttribute('data-visible')).toBe('false');

			// Scrolled past threshold: becomes visible and focusable
			setScrollMetrics({ clientHeight: 800, scrollHeight: 2800, scrollY: 640 });
			await fireEvent.scroll(window);
			expect(btn.getAttribute('data-visible')).toBe('true');
			expect(btn.getAttribute('aria-hidden')).toBeNull();
			expect(btn.getAttribute('tabindex')).toBe('0');

			// Clicking scrolls smoothly to top
			await fireEvent.click(btn);
			expect(scrollToSpy).toHaveBeenCalledWith({ top: 0, behavior: 'smooth' });

			// Reduced motion uses instant scroll
			document.documentElement.dataset.motion = 'reduced';
			await fireEvent.click(btn);
			expect(scrollToSpy).toHaveBeenLastCalledWith({ top: 0, behavior: 'instant' });

			// Keyboard activation (detail === 0) shifts focus to #main-content
			const main = document.createElement('main');
			main.id = 'main-content';
			main.tabIndex = -1;
			document.body.appendChild(main);
			const focusSpy = vi.spyOn(main, 'focus');
			btn.dispatchEvent(new MouseEvent('click', { bubbles: true, detail: 0 }));
			expect(focusSpy).toHaveBeenCalledWith({ preventScroll: true });
			main.remove();

			// Scrolling back to top hides the button again
			setScrollMetrics({ clientHeight: 800, scrollHeight: 2800, scrollY: 0 });
			await fireEvent.scroll(window);
			expect(btn.getAttribute('data-visible')).toBe('false');
			expect(btn.getAttribute('tabindex')).toBe('-1');
		} finally {
			rafSpy.mockRestore();
		}
	});

	it('hides while a modal or sheet locks body scroll', async () => {
		const rafSpy = vi.spyOn(window, 'requestAnimationFrame').mockImplementation((cb) => {
			cb(16);
			return 1;
		});

		try {
			setScrollMetrics({ clientHeight: 800, scrollHeight: 3000, scrollY: 900 });
			render(BackToTop);

			const btn = screen.getByTestId('back-to-top');
			expect(btn.getAttribute('data-visible')).toBe('true');

			document.body.setAttribute('data-scroll-locked', 'true');
			await new Promise((r) => setTimeout(r, 0));
			expect(btn.getAttribute('data-visible')).toBe('false');

			document.body.removeAttribute('data-scroll-locked');
			await new Promise((r) => setTimeout(r, 0));
			expect(btn.getAttribute('data-visible')).toBe('true');

			// Also hides when an open popover overlay mounts on document.body (F3)
			const popover = document.createElement('div');
			popover.className = 'miru-popover';
			popover.setAttribute('data-state', 'open');
			document.body.appendChild(popover);
			await new Promise((r) => setTimeout(r, 0));
			expect(btn.getAttribute('data-visible')).toBe('false');

			popover.remove();
			await new Promise((r) => setTimeout(r, 0));
			expect(btn.getAttribute('data-visible')).toBe('true');
		} finally {
			rafSpy.mockRestore();
		}
	});
});
