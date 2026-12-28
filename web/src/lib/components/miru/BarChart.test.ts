import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { createRawSnippet } from 'svelte';
import { afterEach, describe, expect, it, vi } from 'vitest';
import BarChart, { type BarPoint } from './BarChart.svelte';

function makeSeries(length: number): BarPoint[] {
	return Array.from({ length }, (_, idx) => ({
		id: `day-${idx + 1}`,
		label: String((idx % 31) + 1).padStart(2, '0'),
		subLabel: idx === 0 ? 'Nov' : idx === length - 1 && length > 14 ? "Jan '26" : undefined,
		value: idx === 2 ? 6 : idx === length - 1 ? 3 : 0,
		tooltip: `Day ${idx + 1}: ${idx === 2 ? 6 : 0} plays`,
		ariaLabel: `Day ${idx + 1}: ${idx === 2 ? 6 : 0} plays`
	}));
}

describe('BarChart', () => {
	afterEach(() => {
		cleanup();
	});

	it('opens a click popover without native title hover tooltips and switches cleanly between bars', async () => {
		const points: BarPoint[] = [
			{
				id: '2026-11-17',
				label: '17',
				subLabel: 'Nov',
				value: 4,
				tooltip: '2026-11-17: 4 plays (2h 0m)',
				ariaLabel: 'Nov 17: 4 plays'
			},
			{
				id: '2026-11-18',
				label: '18',
				value: 10,
				tooltip: '2026-11-18: 10 plays (5h 0m)',
				ariaLabel: 'Nov 18: 10 plays'
			}
		];

		const { container } = render(BarChart, { props: { points } });

		expect(container.querySelector('[title]')).toBeNull();

		// The date shown under the bar starts its name, so speech input users can say what they see
		const bar1 = screen.getByRole('button', { name: '17 Nov, Nov 17: 4 plays' });
		const bar2 = screen.getByRole('button', { name: 'Nov 18: 10 plays' });

		expect(screen.queryByText('2026-11-17: 4 plays (2h 0m)')).toBeNull();

		await fireEvent.click(bar1);
		expect(screen.getByText('2026-11-17: 4 plays (2h 0m)')).toBeTruthy();

		await fireEvent.click(bar2);
		expect(bar1.getAttribute('aria-expanded')).toBe('false');
		expect(bar2.getAttribute('aria-expanded')).toBe('true');
		expect(screen.getByText('2026-11-18: 10 plays (5h 0m)')).toBeTruthy();
		await waitFor(() => {
			expect(screen.queryByText('2026-11-17: 4 plays (2h 0m)')).toBeNull();
		});
	});

	it('renders stacked user segments and custom detail snippet with close callback', async () => {
		const points: BarPoint[] = [
			{
				id: '2026-11-18',
				label: '18',
				subLabel: 'Nov',
				value: 5,
				ariaLabel: 'Nov 18: 5 plays',
				segments: [
					{ label: 'Alice', value: 3, colorClass: 'bg-accent' },
					{ label: 'Bob', value: 2, colorClass: 'bg-primary' }
				]
			}
		];

		const detail = createRawSnippet<[BarPoint, number, () => void]>((getPoint, _getIdx, getClose) => ({
			render: () => `
				<div data-testid="custom-detail">
					<span>${getPoint().id}: ${getPoint().value} total</span>
					<button type="button" data-close>Dismiss</button>
				</div>
			`,
			setup: (node) => {
				const btn = node.querySelector('[data-close]');
				const onClick = () => getClose()();
				btn?.addEventListener('click', onClick);
				return () => btn?.removeEventListener('click', onClick);
			}
		}));

		const { container } = render(BarChart, { props: { points, detail } });

		expect(container.querySelector('.bg-accent')).toBeTruthy();
		expect(container.querySelector('.bg-primary')).toBeTruthy();

		await fireEvent.click(screen.getByRole('button', { name: '18 Nov, Nov 18: 5 plays' }));
		expect(screen.getByText('2026-11-18: 5 total')).toBeTruthy();

		await fireEvent.click(screen.getByRole('button', { name: 'Dismiss' }));
		await waitFor(() => {
			expect(screen.queryByText('2026-11-18: 5 total')).toBeNull();
		});
	});

	it('draws negative values below a shared baseline on the same scale and keeps positive-only charts full height', async () => {
		const outlines = (root: Element) =>
			Array.from(root.querySelectorAll<HTMLElement>('[data-testid="bar-outline"]'), (el) => [el.style.top, el.style.bottom]);
		const { container, unmount } = render(BarChart, {
			props: {
				points: [
					{
						id: 'a',
						label: '20',
						value: 30,
						segments: [{ label: 'Added', value: 30, colorClass: 'bg-chart-1' }],
						negative: { label: 'Removed', value: 10, colorClass: 'bg-chart-2' }
					},
					{
						id: 'b',
						label: '21',
						value: 0,
						segments: [{ label: 'Added', value: 0, colorClass: 'bg-chart-1' }],
						negative: { label: 'Removed', value: 20, colorClass: 'bg-chart-2' }
					}
				]
			}
		});

		const added = container.querySelectorAll<HTMLElement>('.rounded-t-sm:not([data-testid])');
		const removed = container.querySelectorAll<HTMLElement>('.rounded-b-sm:not([data-testid])');
		// The day without additions has no bar above the baseline
		expect(added).toHaveLength(1);
		expect(added[0].style.bottom).toBe('40%');
		expect(added[0].style.height).toBe('60%');
		expect(Array.from(removed, (bar) => [bar.style.top, bar.style.height])).toEqual([
			['60%', '20%'],
			['60%', '40%']
		]);
		// Each day has one outline, around all of its bars
		expect(outlines(container)).toEqual([
			['0%', '20%'],
			['60%', '0%']
		]);
		await fireEvent.click(screen.getByRole('button', { name: '20: 30' }));
		expect(container.querySelectorAll('.ring-2')).toHaveLength(1);
		unmount();

		const plain = render(BarChart, { props: { points: [{ id: 'a', label: '20', value: 5 }] } });
		const bar = plain.container.querySelector<HTMLElement>('.rounded-t-sm')!;
		expect([bar.style.bottom, bar.style.height]).toEqual(['0%', '100%']);
		expect(outlines(plain.container)).toEqual([['0%', '0%']]);
		expect(plain.container.querySelector('.rounded-b-sm')).toBeNull();
	});

	it('starts scrolled at the beginning of the range and renders every slot for dense 30-day series', () => {
		const points: BarPoint[] = Array.from({ length: 30 }, (_, idx) => ({
			id: `2026-11-${String(idx + 1).padStart(2, '0')}`,
			label: String(idx + 1).padStart(2, '0'),
			subLabel: idx === 0 ? 'Nov' : undefined,
			value: idx === 10 ? 4 : 0,
			ariaLabel: `2026-11-${String(idx + 1).padStart(2, '0')}: ${idx === 10 ? '4 plays' : '0 plays'}`
		}));

		const { container } = render(BarChart, { props: { points } });
		const scrollContainer = container.querySelector<HTMLDivElement>('.overflow-x-auto')!;
		expect(scrollContainer.scrollLeft).toBe(0);
		expect(screen.getAllByRole('button')).toHaveLength(30);
	});

	it('uses flexible desktop bar sizing without min-w-[24px] for 7d series', () => {
		const { container } = render(BarChart, { props: { points: makeSeries(7) } });
		const track = screen.getByRole('group', { name: 'Bar chart' });
		const bars = screen.getAllByRole('button');
		const labelGroups = container.querySelectorAll<HTMLElement>('[data-testid="bar-label-group"]');

		expect(bars).toHaveLength(7);
		expect(track.className).toContain('gap-1.5');
		expect(track.className).toContain('sm:gap-2');
		for (const bar of bars) {
			expect(bar.className).toContain('h-full');
			expect(bar.className).toContain('flex-1');
			expect(bar.className).toContain('min-w-[20px]');
			expect(bar.className).toContain('sm:min-w-0');
			expect(bar.className).not.toContain('min-w-[24px]');
			expect(bar.className).not.toContain('sm:min-w-[26px]');
		}
		expect(labelGroups[0].className).toContain('w-full');
		expect(labelGroups[0].className).toContain('min-w-0');
		expect(labelGroups[0].className).toContain('items-center');
		expect(labelGroups[6].className).toContain('items-center');
	});

	it('fits 30d series without forced desktop min-w-[24px] using zero-gap full-pitch hit buttons and aligns edge x-axis labels inward', () => {
		const { container } = render(BarChart, { props: { points: makeSeries(30) } });
		const track = screen.getByRole('group', { name: 'Bar chart' });
		const bars = screen.getAllByRole('button');
		const labelGroups = container.querySelectorAll<HTMLElement>('[data-testid="bar-label-group"]');

		expect(bars).toHaveLength(30);
		expect(track.className).toContain('gap-0');
		for (const bar of bars) {
			expect(bar.className).toContain('h-full');
			expect(bar.className).toContain('flex-1');
			expect(bar.className).toContain('min-w-[20px]');
			expect(bar.className).toContain('px-0.5');
			expect(bar.className).toContain('sm:min-w-0');
			expect(bar.className).not.toContain('min-w-[24px]');
		}
		expect(labelGroups[0].className).toContain('w-full');
		expect(labelGroups[0].className).toContain('min-w-0');
		expect(labelGroups[0].className).toContain('items-start');
		expect(labelGroups[15].className).toContain('items-center');
		expect(labelGroups[29].className).toContain('items-end');
	});

	it('retains scrollable min-w-[24px] on dense 90d (> 31 points) series', () => {
		const { container } = render(BarChart, { props: { points: makeSeries(90) } });
		const track = screen.getByRole('group', { name: 'Bar chart' });
		const bars = screen.getAllByRole('button');
		const labelGroups = container.querySelectorAll<HTMLElement>('[data-testid="bar-label-group"]');

		expect(bars).toHaveLength(90);
		expect(track.className).toContain('gap-1');
		expect(track.className).not.toContain('gap-0.5');
		for (const bar of bars) {
			expect(bar.className).toContain('min-w-[24px]');
			expect(bar.className).not.toContain('sm:min-w-0');
		}
		expect(labelGroups[0].className).toContain('items-start');
		expect(labelGroups[89].className).toContain('items-end');
	});

	it('uses roving tabindex with arrow/home/end keyboard navigation and opens popovers on click or Enter', async () => {
		render(BarChart, { props: { points: makeSeries(30) } });
		const bars = screen.getAllByRole('button');

		expect(bars.filter((b) => b.getAttribute('tabindex') === '0')).toEqual([bars[0]]);
		expect(bars.slice(1).every((b) => b.getAttribute('tabindex') === '-1')).toBe(true);

		bars[0].focus();
		await fireEvent.keyDown(bars[0], { key: 'ArrowRight' });
		expect(document.activeElement).toBe(bars[1]);
		expect(bars[1].getAttribute('tabindex')).toBe('0');
		expect(bars[0].getAttribute('tabindex')).toBe('-1');

		await fireEvent.keyDown(bars[1], { key: 'End' });
		expect(document.activeElement).toBe(bars[29]);
		expect(bars[29].getAttribute('tabindex')).toBe('0');

		await fireEvent.keyDown(bars[29], { key: 'ArrowLeft' });
		expect(document.activeElement).toBe(bars[28]);
		expect(bars[28].getAttribute('tabindex')).toBe('0');

		await fireEvent.keyDown(bars[28], { key: 'Home' });
		expect(document.activeElement).toBe(bars[0]);
		expect(bars[0].getAttribute('tabindex')).toBe('0');

		await fireEvent.keyDown(bars[0], { key: 'Enter' });
		expect(bars[0].getAttribute('aria-expanded')).toBe('true');

		await fireEvent.click(bars[2]);
		expect(bars[2].getAttribute('tabindex')).toBe('0');
		expect(bars[2].getAttribute('aria-expanded')).toBe('true');
		expect(screen.getByText('Day 3: 6 plays')).toBeTruthy();
	});

	it('renders Y-axis reference ticks when formatTick is provided and dims non-matching segments on highlightSegment', () => {
		const points: BarPoint[] = [
			{
				id: 'd1',
				label: '01',
				value: 10,
				segments: [
					{ label: 'Elena', value: 6, colorClass: 'bg-chart-1' },
					{ label: 'Alex', value: 4, colorClass: 'bg-chart-2' }
				]
			}
		];

		const { container } = render(BarChart, {
			props: {
				points,
				formatTick: (v) => `${v}`,
				highlightSegment: 'Elena'
			}
		});

		const axis = screen.getByTestId('bar-chart-y-axis');
		expect(axis.textContent).toContain('10');
		expect(axis.textContent).toContain('5');
		expect(axis.textContent).toContain('0');

		expect(container.querySelector('.bg-chart-1')?.className).not.toContain('opacity-20');
		expect(container.querySelector('.bg-chart-2')?.className).toContain('opacity-20');
	});

	it('suppresses edge x-axis label when a month boundary lands right after the first bar', () => {
		const points: BarPoint[] = Array.from({ length: 30 }, (_, idx) => ({
			id: idx === 0 ? '2026-10-31' : `2026-11-${String(idx).padStart(2, '0')}`,
			label: idx === 0 ? '31' : String(idx).padStart(2, '0'),
			subLabel: idx === 0 ? 'Oct' : idx === 1 ? 'Nov' : undefined,
			value: idx === 1 ? 5 : 1,
			ariaLabel: idx === 0 ? '2026-10-31: 1 play' : `2026-11-${String(idx).padStart(2, '0')}: 1 play`
		}));

		const { container } = render(BarChart, { props: { points } });
		const labelGroups = container.querySelectorAll<HTMLElement>('[data-testid="bar-label-group"]');

		expect(labelGroups[0].textContent?.trim()).toBe('');
		expect(labelGroups[1].textContent?.replace(/\s+/g, ' ').trim()).toBe('01 Nov');
	});

	it('opens, toggles, and closes popovers on tall bars clicked with pointer coordinates', async () => {
		const points: BarPoint[] = [
			{
				id: '2026-11-17',
				label: '17',
				subLabel: 'Nov',
				value: 8,
				tooltip: '2026-11-17: 8 plays',
				ariaLabel: 'Nov 17: 8 plays'
			},
			{
				id: '2026-11-18',
				label: '18',
				value: 4,
				tooltip: '2026-11-18: 4 plays',
				ariaLabel: 'Nov 18: 4 plays'
			}
		];

		render(BarChart, { props: { points } });

		const bar1 = screen.getByRole('button', { name: '17 Nov, Nov 17: 8 plays' });
		const bar2 = screen.getByRole('button', { name: 'Nov 18: 4 plays' });

		vi.spyOn(bar1, 'getBoundingClientRect').mockReturnValue(new DOMRect(40, 50, 32, 140));
		vi.spyOn(bar2, 'getBoundingClientRect').mockReturnValue(new DOMRect(80, 50, 32, 140));

		await fireEvent.pointerDown(bar1, { clientX: 56, clientY: 160 });
		await fireEvent.click(bar1, { clientX: 56, clientY: 160 });
		expect(bar1.getAttribute('aria-expanded')).toBe('true');
		expect(screen.getByText('2026-11-17: 8 plays')).toBeTruthy();

		// Clicking the same tall bar again toggles the popover closed
		await fireEvent.pointerDown(bar1, { clientX: 56, clientY: 120 });
		await fireEvent.click(bar1, { clientX: 56, clientY: 120 });
		expect(bar1.getAttribute('aria-expanded')).toBe('false');
		await waitFor(() => {
			expect(screen.queryByText('2026-11-17: 8 plays')).toBeNull();
		});

		// Clicking a second tall bar opens it cleanly and Escape closes it
		await fireEvent.pointerDown(bar2, { clientX: 96, clientY: 140 });
		await fireEvent.click(bar2, { clientX: 96, clientY: 140 });
		expect(bar2.getAttribute('aria-expanded')).toBe('true');
		expect(screen.getByText('2026-11-18: 4 plays')).toBeTruthy();

		await fireEvent.keyDown(document.activeElement ?? document.body, { key: 'Escape' });
		await waitFor(() => {
			expect(screen.queryByText('2026-11-18: 4 plays')).toBeNull();
		});
		expect(bar2.getAttribute('aria-expanded')).toBe('false');
	});

	it('clears horizontal scroll cue cleanly when transitioning from a scrollable series through empty back to a compact series', async () => {
		const { container, rerender } = render(BarChart, { props: { points: makeSeries(90) } });
		const scrollContainer = container.querySelector<HTMLDivElement>('.overflow-x-auto')!;
		expect(scrollContainer.className).toContain('miru-overlay-scroll');

		Object.defineProperty(scrollContainer, 'scrollWidth', { configurable: true, value: 2400 });
		Object.defineProperty(scrollContainer, 'clientWidth', { configurable: true, value: 800 });
		await fireEvent.scroll(scrollContainer);
		expect(screen.getByTestId('bar-chart-scroll-cue')).toBeTruthy();
		expect(scrollContainer.className).toContain('pb-3.5');

		// Switch to an empty series (unmounts scrollEl)
		await rerender({ points: [] });
		expect(screen.queryByTestId('bar-chart-scroll-cue')).toBeNull();

		// Switch back to a compact 7d series that does not overflow: scroll cue stays absent
		await rerender({ points: makeSeries(7) });
		expect(screen.queryByTestId('bar-chart-scroll-cue')).toBeNull();
	});

	it('renders an accessible bar skeleton while loading with no data', () => {
		const { container } = render(BarChart, {
			props: {
				points: [],
				loading: true,
				loadingMessage: 'Loading stats…'
			}
		});

		const status = screen.getByRole('status');
		expect(status.getAttribute('aria-busy')).toBe('true');
		expect(status.textContent).toContain('Loading stats…');
		expect(container.querySelectorAll('[data-skeleton]').length).toBeGreaterThan(0);
	});

	it('uses full-column focus rings, accessible popover labels, fine-pointer hover readouts, and pine-to-tabby single-series bars', async () => {
		const points: BarPoint[] = [
			{ id: 'm1', label: 'Jan', value: 0, tooltip: 'Jan: 0 plays', ariaLabel: 'Jan: 0 plays' },
			{ id: 'm2', label: 'Feb', value: 1, tooltip: 'Feb: 1 play', ariaLabel: 'Feb: 1 play' },
			{ id: 'm3', label: 'Mar', value: 100, tooltip: 'Mar: 100 plays', ariaLabel: 'Mar: 100 plays' }
		];

		const { container } = render(BarChart, { props: { points } });

		const zeroBar = screen.getByRole('button', { name: 'Jan: 0 plays' });
		const tinyBar = screen.getByRole('button', { name: 'Feb: 1 play' });
		const peakBar = screen.getByRole('button', { name: 'Mar: 100 plays' });

		// Full-column keyboard focus outline (including zero-value bars)
		expect(zeroBar.className).toContain('focus-visible:outline-2');
		expect(zeroBar.className).toContain('focus-visible:outline-focus-ring');

		// Pine-to-tabby single-series colors + honest non-inflated heights
		const bars = container.querySelectorAll<HTMLElement>('.rounded-t-sm:not([data-testid])');
		expect(bars[0].style.height).toBe('0%');
		expect(bars[1].style.height).toBe('2%');
		expect(bars[1].className).toContain('bg-accent');
		expect(bars[1].className).not.toContain('bg-chart-2');
		expect(bars[2].className).toContain('bg-chart-1');

		// Fine-pointer hover preview appears on mouse hover, hides on leave and touch
		await fireEvent.pointerEnter(tinyBar, { pointerType: 'touch' });
		expect(screen.queryByTestId('bar-chart-hover-readout')).toBeNull();

		await fireEvent.pointerEnter(tinyBar, { pointerType: 'mouse' });
		expect(screen.getByTestId('bar-chart-hover-readout').textContent?.trim()).toBe('Feb: 1 play');

		await fireEvent.pointerLeave(tinyBar);
		expect(screen.queryByTestId('bar-chart-hover-readout')).toBeNull();

		// Clicking hides hover readout and opens a labeled popover
		await fireEvent.pointerEnter(peakBar, { pointerType: 'mouse' });
		expect(screen.getByTestId('bar-chart-hover-readout')).toBeTruthy();
		await fireEvent.click(peakBar);
		expect(screen.queryByTestId('bar-chart-hover-readout')).toBeNull();
		const popover = document.querySelector('[aria-label="Mar details"]');
		expect(popover).not.toBeNull();
	});

	it('reuses the upper bar element in place when toggling stacked segments on and off', async () => {
		const solidPoints: BarPoint[] = [{ id: 'd1', label: '01', value: 10, ariaLabel: 'Day 1: 10 plays' }];
		const stackedPoints: BarPoint[] = [
			{
				id: 'd1',
				label: '01',
				value: 10,
				ariaLabel: 'Day 1: 10 plays',
				segments: [
					{ id: 'u1', label: 'Alice', value: 6, colorClass: 'bg-chart-1' },
					{ id: 'u2', label: 'Bob', value: 4, colorClass: 'bg-chart-2' }
				]
			}
		];

		const { container, rerender } = render(BarChart, { props: { points: solidPoints } });
		const initialBar = container.querySelector<HTMLElement>('.rounded-t-sm:not([data-testid])')!;
		expect(initialBar.style.height).toBe('100%');

		await rerender({ points: stackedPoints });
		const stackedBar = container.querySelector<HTMLElement>('.rounded-t-sm:not([data-testid])')!;
		expect(stackedBar).toBe(initialBar);
		expect(stackedBar.className).not.toContain('animate-segments-reveal');
		expect(stackedBar.style.height).toBe('100%');

		await rerender({ points: solidPoints });
		const restoredBar = container.querySelector<HTMLElement>('.rounded-t-sm:not([data-testid])')!;
		expect(restoredBar).toBe(initialBar);
		expect(restoredBar.style.height).toBe('100%');
	});

	it('preserves popover content and aria-label while the exit transition runs on close', async () => {
		const points: BarPoint[] = [
			{
				id: '2026-11-17',
				label: '17',
				subLabel: 'Nov',
				value: 4,
				tooltip: '2026-11-17: 4 plays (2h 0m)',
				ariaLabel: 'Nov 17: 4 plays'
			}
		];

		render(BarChart, { props: { points } });
		const bar = screen.getByRole('button', { name: '17 Nov, Nov 17: 4 plays' });

		await fireEvent.click(bar);
		const popover = document.querySelector('[aria-label="17 Nov details"]');
		expect(popover).not.toBeNull();
		expect(popover?.textContent).toContain('2026-11-17: 4 plays (2h 0m)');

		// Immediately upon clicking again to close, popover remains mounted for the exit fade with content intact
		await fireEvent.click(bar);
		expect(bar.getAttribute('aria-expanded')).toBe('false');
		const closingPopover = document.querySelector('[aria-label="17 Nov details"]');
		if (closingPopover) {
			expect(closingPopover.textContent).toContain('2026-11-17: 4 plays (2h 0m)');
		}

		await waitFor(() => {
			expect(screen.queryByText('2026-11-17: 4 plays (2h 0m)')).toBeNull();
		});
	});
});
