import { cleanup, fireEvent, render, screen } from '@testing-library/svelte';
import { afterEach, describe, expect, it, vi } from 'vitest';
import SegmentedControl from './SegmentedControl.svelte';

const OPTIONS = [
	{ value: '7d', label: '7d' },
	{ value: '30d', label: '30d' },
	{ value: '90d', label: '90d' },
	{ value: 'all', label: 'all' }
] as const;

describe('SegmentedControl', () => {
	afterEach(() => cleanup());

	it('is a labelled radio group with the selected option checked', () => {
		render(SegmentedControl, { props: { options: OPTIONS, value: '30d', onchange: vi.fn(), label: 'Time range' } });

		const group = screen.getByRole('radiogroup', { name: 'Time range' });
		const radios = Array.from(group.querySelectorAll('[role="radio"]'));
		expect(radios.map((r) => r.getAttribute('aria-checked'))).toEqual(['false', 'true', 'false', 'false']);
		expect(screen.getByRole('radio', { name: '30d' }).className).toContain('bg-accent-soft');
	});

	it('is one tab stop, on the selected option, or the first when none is selected', () => {
		const { unmount } = render(SegmentedControl, {
			props: { options: OPTIONS, value: '90d', onchange: vi.fn(), label: 'Time range' }
		});
		expect(screen.getAllByRole('radio').map((r) => r.getAttribute('tabindex'))).toEqual(['-1', '-1', '0', '-1']);
		unmount();

		render(SegmentedControl, { props: { options: OPTIONS, value: undefined, onchange: vi.fn(), label: 'Time range' } });
		expect(screen.getAllByRole('radio').map((r) => r.getAttribute('tabindex'))).toEqual(['0', '-1', '-1', '-1']);
	});

	it('selects with a click, and with the arrow keys, Home and End, moving focus along', async () => {
		const onchange = vi.fn();
		render(SegmentedControl, { props: { options: OPTIONS, value: '7d', onchange, label: 'Time range' } });

		await fireEvent.click(screen.getByRole('radio', { name: '90d' }));
		expect(onchange).toHaveBeenLastCalledWith('90d');

		const first = screen.getByRole('radio', { name: '7d' });
		await fireEvent.keyDown(first, { key: 'ArrowRight' });
		expect(onchange).toHaveBeenLastCalledWith('30d');
		expect(document.activeElement).toBe(screen.getByRole('radio', { name: '30d' }));

		await fireEvent.keyDown(first, { key: 'ArrowLeft' });
		expect(onchange).toHaveBeenLastCalledWith('all');

		await fireEvent.keyDown(first, { key: 'End' });
		expect(onchange).toHaveBeenLastCalledWith('all');
		await fireEvent.keyDown(first, { key: 'Home' });
		expect(onchange).toHaveBeenLastCalledWith('7d');

		onchange.mockClear();
		await fireEvent.keyDown(first, { key: 'a' });
		expect(onchange).not.toHaveBeenCalled();
	});

	it('uses monospace for numbers and stretches in forms when asked', () => {
		render(SegmentedControl, {
			props: { options: OPTIONS, value: '7d', onchange: vi.fn(), label: 'Range', mono: true, fullWidth: true }
		});
		const group = screen.getByRole('radiogroup', { name: 'Range' });
		expect(group.className).toContain('grid');
		expect(group.style.gridTemplateColumns).toBe('repeat(4, minmax(0, 1fr))');
		expect(screen.getByRole('radio', { name: '7d' }).className).toContain('font-mono');
	});

	it('raises mobile segment height to min-h-11 when mobileTouchTarget is enabled', () => {
		render(SegmentedControl, {
			props: { options: OPTIONS, value: '7d', onchange: vi.fn(), label: 'Range', mobileTouchTarget: true }
		});
		const btn = screen.getByRole('radio', { name: '7d' });
		expect(btn.className).toContain('min-h-11');
		expect(btn.className).toContain('sm:min-h-[26px]');
	});

	it('supports tablist semantics, skips disabled options, and handles empty options safely', async () => {
		const onchange = vi.fn();
		const { rerender } = render(SegmentedControl, {
			props: {
				options: [
					{ value: 'a', label: 'A' },
					{ value: 'b', label: 'B', disabled: true },
					{ value: 'c', label: 'C' }
				],
				value: 'a',
				onchange,
				label: 'Views',
				role: 'tablist'
			}
		});
		expect(screen.getByRole('tablist', { name: 'Views' })).toBeTruthy();
		const tabA = screen.getByRole('tab', { name: 'A' });
		expect(tabA.getAttribute('aria-selected')).toBe('true');
		await fireEvent.keyDown(tabA, { key: 'ArrowRight' });
		expect(onchange).toHaveBeenLastCalledWith('c');

		await rerender({ options: [], value: null, onchange, label: 'Empty', role: 'radiogroup' });
		expect(screen.getByRole('radiogroup', { name: 'Empty' })).toBeTruthy();
	});

	it('keeps a disabled selected option visibly checked and distinct from inactive disabled options', () => {
		render(SegmentedControl, {
			props: {
				options: [
					{ value: 'USER', label: 'User', disabled: true },
					{ value: 'ADMIN', label: 'Admin', disabled: true }
				],
				value: 'ADMIN',
				onchange: vi.fn(),
				label: 'Account role',
				fullWidth: true
			}
		});

		const userRadio = screen.getByRole('radio', { name: 'User' }) as HTMLButtonElement;
		const adminRadio = screen.getByRole('radio', { name: 'Admin' }) as HTMLButtonElement;
		expect(userRadio.disabled).toBe(true);
		expect(adminRadio.disabled).toBe(true);
		expect(adminRadio.getAttribute('aria-checked')).toBe('true');
		expect(userRadio.getAttribute('aria-checked')).toBe('false');
		expect(adminRadio.className).toContain('bg-accent-soft/75');
		expect(adminRadio.className).toContain('disabled:opacity-75');
		expect(userRadio.className).toContain('disabled:opacity-45');
	});

	it('hides the native scrollbar and shows left/right fade chevrons only when content overflows in that direction', async () => {
		const tabs = [
			{ value: 'servers', label: 'Servers' },
			{ value: 'api-keys', label: 'API Keys' },
			{ value: 'guardrails', label: 'Guardrails' },
			{ value: 'webhooks', label: 'Webhooks' },
			{ value: 'tasks', label: 'Tasks' },
			{ value: 'import', label: 'Import' }
		] as const;

		render(SegmentedControl, {
			props: {
				options: tabs,
				value: 'servers',
				onchange: vi.fn(),
				label: 'Admin sections',
				role: 'tablist',
				idPrefix: 'admin'
			}
		});

		const tablist = screen.getByRole('tablist', { name: 'Admin sections' }) as HTMLDivElement;
		expect(tablist.className).toContain('miru-no-scrollbar');

		const leftFade = screen.getByTestId('segmented-scroll-left');
		const rightFade = screen.getByTestId('segmented-scroll-right');
		expect(leftFade.getAttribute('data-visible')).toBe('false');
		expect(rightFade.getAttribute('data-visible')).toBe('false');

		// Simulate mobile horizontal overflow (600px strip in 300px viewport)
		let currentScrollLeft = 0;
		Object.defineProperty(tablist, 'scrollWidth', { configurable: true, value: 600 });
		Object.defineProperty(tablist, 'clientWidth', { configurable: true, value: 300 });
		Object.defineProperty(tablist, 'scrollLeft', {
			configurable: true,
			get: () => currentScrollLeft,
			set: (v: number) => {
				currentScrollLeft = v;
			}
		});
		tablist.scrollTo = vi.fn((opts?: ScrollToOptions | number) => {
			if (typeof opts === 'object' && typeof opts?.left === 'number') {
				currentScrollLeft = opts.left;
			}
		}) as typeof tablist.scrollTo;

		// At start: only right fade + chevron visible
		await fireEvent.scroll(tablist);
		expect(leftFade.getAttribute('data-visible')).toBe('false');
		expect(rightFade.getAttribute('data-visible')).toBe('true');

		// Click right chevron: scrolls right so both fades become visible
		const rightBtn = rightFade.querySelector('button')!;
		await fireEvent.click(rightBtn);
		expect(currentScrollLeft).toBeGreaterThan(0);
		expect(currentScrollLeft).toBeLessThan(300);
		expect(leftFade.getAttribute('data-visible')).toBe('true');
		expect(rightFade.getAttribute('data-visible')).toBe('true');

		// Scroll all the way to the right end: only left fade visible
		currentScrollLeft = 300;
		await fireEvent.scroll(tablist);
		expect(leftFade.getAttribute('data-visible')).toBe('true');
		expect(rightFade.getAttribute('data-visible')).toBe('false');

		// Click left chevron: scrolls back toward start
		const leftBtn = leftFade.querySelector('button')!;
		await fireEvent.click(leftBtn);
		expect(currentScrollLeft).toBeLessThan(300);
		expect(rightFade.getAttribute('data-visible')).toBe('true');

		// Fit without overflow (desktop): both fades hide
		currentScrollLeft = 0;
		Object.defineProperty(tablist, 'scrollWidth', { configurable: true, value: 300 });
		await fireEvent.scroll(tablist);
		expect(leftFade.getAttribute('data-visible')).toBe('false');
		expect(rightFade.getAttribute('data-visible')).toBe('false');
	});

	it('omits horizontal overflow fade overlays in fullWidth mode', () => {
		render(SegmentedControl, {
			props: { options: OPTIONS, value: '7d', onchange: vi.fn(), label: 'Range', fullWidth: true }
		});
		expect(screen.queryByTestId('segmented-scroll-left')).toBeNull();
		expect(screen.queryByTestId('segmented-scroll-right')).toBeNull();
	});

	it('tracks horizontal travel direction for trailing-edge squeeze animation and scale transition on segments', async () => {
		const rafQueue: FrameRequestCallback[] = [];
		const rafSpy = vi.spyOn(window, 'requestAnimationFrame').mockImplementation((cb) => {
			rafQueue.push(cb);
			return rafQueue.length;
		});
		try {
			const { rerender } = render(SegmentedControl, {
				props: { options: OPTIONS, value: '7d', onchange: vi.fn(), label: 'Range' }
			});
			const group = screen.getByRole('radiogroup', { name: 'Range' });
			Object.defineProperty(group, 'clientWidth', { configurable: true, value: 240 });
			const radios = screen.getAllByRole('radio');
			for (const [i, btn] of radios.entries()) {
				Object.defineProperty(btn, 'offsetLeft', { configurable: true, value: i * 60 });
				Object.defineProperty(btn, 'offsetTop', { configurable: true, value: 2 });
				Object.defineProperty(btn, 'offsetWidth', { configurable: true, value: 56 });
				Object.defineProperty(btn, 'offsetHeight', { configurable: true, value: 28 });
			}
			await rerender({ options: OPTIONS, value: '30d', onchange: vi.fn(), label: 'Range' });
			while (rafQueue.length > 0) rafQueue.shift()?.(16);

			// Moving right sets data-direction="right" so the right edge leads and the left trails
			await rerender({ options: OPTIONS, value: '90d', onchange: vi.fn(), label: 'Range' });
			const indicator = screen.getByTestId('segmented-indicator');
			expect(indicator.className).toContain('miru-segmented-indicator');
			expect(indicator.getAttribute('data-animate')).toBe('true');
			expect(indicator.getAttribute('data-direction')).toBe('right');
			expect(indicator.style.left).toBe('120px');
			expect(indicator.style.right).toBe('64px');

			// Moving left flips data-direction="left" so the left edge leads and the right trails
			await rerender({ options: OPTIONS, value: '7d', onchange: vi.fn(), label: 'Range' });
			expect(indicator.getAttribute('data-direction')).toBe('left');
			expect(indicator.style.left).toBe('0px');
			expect(indicator.style.right).toBe('184px');

			expect(radios[0].className).toContain('transition-[color,scale]');
			expect(radios[0].className).toContain('ease-[var(--ease-in-out)]');

			// When animate={false} (e.g. during async hydration), the indicator snaps cleanly with no slide direction
			await rerender({ options: OPTIONS, value: '90d', onchange: vi.fn(), label: 'Range', animate: false });
			expect(indicator.getAttribute('data-animate')).toBe('false');
			expect(indicator.getAttribute('data-direction')).toBe('none');
			expect(indicator.style.left).toBe('120px');
		} finally {
			rafSpy.mockRestore();
		}
	});

	it('reserves semibold width on auto-width segments without duplicating textContent and matches canvas fade surface', () => {
		render(SegmentedControl, {
			props: { options: OPTIONS, value: '30d', onchange: vi.fn(), label: 'Range', surface: 'canvas' }
		});

		const radio = screen.getByRole('radio', { name: '30d' });
		expect(radio.textContent?.trim()).toBe('30d');
		const reserved = radio.querySelector('.miru-reserve-bold');
		expect(reserved?.getAttribute('data-text')).toBe('30d');

		expect(screen.getByTestId('segmented-scroll-left').className).toContain('from-canvas');
		expect(screen.getByTestId('segmented-scroll-right').className).toContain('from-canvas');
	});

	it('renders optional tabular counts, warning dots with screen-reader labels, and custom testId', () => {
		render(SegmentedControl, {
			props: {
				options: [
					{ value: 'all', label: 'All Streams', count: 5 },
					{
						value: 'livetv',
						label: 'Live TV',
						count: 2,
						dot: true,
						dotTone: 'warning',
						dotLabel: '(1 needing attention)'
					}
				],
				value: 'all',
				onchange: vi.fn(),
				label: 'Filter by media type',
				testId: 'media-filter'
			}
		});

		expect(screen.getByTestId('media-filter')).toBeTruthy();
		const allRadio = screen.getByRole('radio', { name: /All Streams/ });
		expect(allRadio.textContent).toContain('5');
		const liveTvRadio = screen.getByRole('radio', { name: /Live TV/ });
		expect(liveTvRadio.textContent).toContain('2');
		expect(liveTvRadio.textContent).toContain('1 needing attention');
		expect(liveTvRadio.querySelector('.bg-warning')).toBeTruthy();

		cleanup();
		render(SegmentedControl, {
			props: {
				options: OPTIONS,
				value: '30d',
				onchange: vi.fn(),
				label: 'Subtle filter',
				surface: 'canvas',
				variant: 'subtle',
				testId: 'subtle-filter'
			}
		});
		expect(screen.getByTestId('subtle-filter').className).toContain('border-input-border');
		expect(screen.getByTestId('subtle-filter').className).toContain('bg-canvas');
		expect(screen.getByTestId('segmented-scroll-left').className).toContain('from-canvas');
		expect(screen.getByTestId('segmented-scroll-right').className).toContain('from-canvas');
		const selected = screen.getByRole('radio', { name: '30d' });
		expect(selected.className).toContain('text-fg-primary');
		expect(selected.className).not.toContain('bg-accent-soft');

		cleanup();
		render(SegmentedControl, {
			props: {
				options: OPTIONS,
				value: '30d',
				onchange: vi.fn(),
				label: 'Subtle default surface fade',
				variant: 'subtle',
				testId: 'subtle-default-surface'
			}
		});
		expect(screen.getByTestId('subtle-default-surface').className).toContain('bg-canvas');
		expect(screen.getByTestId('segmented-scroll-left').className).toContain('from-canvas');
		expect(screen.getByTestId('segmented-scroll-right').className).toContain('from-canvas');

		cleanup();
		render(SegmentedControl, {
			props: {
				options: OPTIONS,
				value: '90d',
				onchange: vi.fn(),
				label: 'Subtle accented filter',
				surface: 'canvas',
				variant: 'subtle',
				activeTone: 'accent',
				testId: 'subtle-accent-filter'
			}
		});
		expect(screen.getByTestId('subtle-accent-filter').className).toContain('bg-canvas');
		expect(screen.getByRole('radio', { name: '90d' }).className).toContain('bg-accent-soft');
	});
});
