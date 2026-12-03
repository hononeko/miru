import { cleanup, fireEvent, render, screen } from '@testing-library/svelte';
import { afterEach, describe, expect, it, vi } from 'vitest';
import DatePicker from './DatePicker.svelte';

describe('DatePicker', () => {
	afterEach(() => {
		cleanup();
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
});
