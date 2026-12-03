import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { DEFAULT_USER_PREFERENCES, preferencesStore } from '$stores/preferences.svelte';
import DatePicker from './DatePicker.svelte';

describe('DatePicker', () => {
	afterEach(() => {
		cleanup();
		preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES };
		vi.restoreAllMocks();
	});

	it('opens a calendar popover, disables dates after max, selects a day, and supports Today/Clear', async () => {
		const onchange = vi.fn();
		render(DatePicker, {
			props: {
				id: 'test-date',
				ariaLabel: 'Jump to date',
				value: '',
				max: '2026-10-15',
				today: '2026-10-15',
				onchange
			}
		});

		const input = screen.getByLabelText('Jump to date') as HTMLInputElement;
		expect(input.max).toBe('2026-10-15');
		expect(input.placeholder).toBe('YYYY-MM-DD');

		await fireEvent.click(screen.getByRole('button', { name: 'Open calendar' }));

		// Future day (2026-10-16) is disabled; valid day (2026-10-10) is enabled
		const futureDay = document.querySelector<HTMLButtonElement>('button[data-date="2026-10-16"]');
		const validDay = document.querySelector<HTMLButtonElement>('button[data-date="2026-10-10"]');
		expect(futureDay?.disabled).toBe(true);
		expect(validDay?.disabled).toBe(false);

		await fireEvent.click(validDay!);
		expect(onchange).toHaveBeenCalledWith('2026-10-10');

		// Reopen and use Today shortcut
		await fireEvent.click(screen.getByRole('button', { name: 'Open calendar' }));
		await fireEvent.click(screen.getByRole('button', { name: 'Today' }));
		expect(onchange).toHaveBeenLastCalledWith('2026-10-15');
	});

	it('adheres to user dateFormat preference for display, placeholder, accessible labels, and manual input', async () => {
		preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES, dateFormat: 'dmy' };
		const onchange = vi.fn();
		render(DatePicker, {
			props: {
				id: 'test-date-dmy',
				ariaLabel: 'Jump to date',
				value: '2026-10-15',
				max: '2026-10-20',
				today: '2026-10-20',
				onchange
			}
		});

		const input = screen.getByLabelText('Jump to date') as HTMLInputElement;
		expect(input.placeholder).toBe('DD/MM/YYYY');
		expect(input.value).toBe('15/10/2026');
		expect(input.inputMode).toBe('numeric');

		// Manual DMY entry emits canonical ISO to onchange
		await fireEvent.change(input, { target: { value: '5/10/2026' } });
		expect(onchange).toHaveBeenLastCalledWith('2026-10-05');

		// Invalid entry restores formatted committed value
		await fireEvent.change(input, { target: { value: 'not-a-date' } });
		expect(input.value).toBe('15/10/2026');

		// Calendar day aria-label reflects DMY format
		await fireEvent.click(screen.getByRole('button', { name: 'Open calendar' }));
		const dayBtn = document.querySelector<HTMLButtonElement>('button[data-date="2026-10-15"]');
		expect(dayBtn?.getAttribute('aria-label')).toBe('Thursday, 15 October 2026');

		// Switching user preference reactively updates placeholder, displayed value, inputMode, and parsing
		preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES, dateFormat: 'mdy' };
		await waitFor(() => {
			expect(input.placeholder).toBe('MMM D, YYYY');
			expect(input.value).toBe('Oct 15, 2026');
			expect(input.inputMode).toBe('text');
		});

		await fireEvent.change(input, { target: { value: 'Oct 9, 2026' } });
		expect(onchange).toHaveBeenLastCalledWith('2026-10-09');

		await fireEvent.change(input, { target: { value: '10/08/2026' } });
		expect(onchange).toHaveBeenLastCalledWith('2026-10-08');
	});

	it('keeps the calendar popover trigger working when toggling into compact mobile mode', async () => {
		const onchange = vi.fn();
		const { rerender } = render(DatePicker, {
			props: {
				id: 'test-date-compact',
				ariaLabel: 'Jump to date',
				value: '',
				max: '2026-10-15',
				today: '2026-10-15',
				compact: false,
				onchange
			}
		});

		await rerender({
			id: 'test-date-compact',
			ariaLabel: 'Jump to date',
			value: '',
			max: '2026-10-15',
			today: '2026-10-15',
			compact: true,
			onchange
		});

		const trigger = screen.getByRole('button', { name: 'Jump to date' });
		await fireEvent.click(trigger);

		const dayBtn = await waitFor(() => {
			const el = document.querySelector<HTMLButtonElement>('button[data-date="2026-10-10"]');
			expect(el).toBeTruthy();
			return el!;
		});
		await fireEvent.click(dayBtn);
		expect(onchange).toHaveBeenCalledWith('2026-10-10');
	});
});
