import { cleanup, fireEvent, render, screen } from '@testing-library/svelte';
import { afterEach, describe, expect, it, vi } from 'vitest';
import Select from './Select.svelte';

describe('Select', () => {
	afterEach(() => {
		cleanup();
		vi.restoreAllMocks();
	});

	it('renders the selected option label and supports empty-string values via sentinel mapping', async () => {
		const onchange = vi.fn();
		render(Select, {
			props: {
				ariaLabel: 'Filter by type',
				value: '',
				options: [
					{ value: '', label: 'All Types' },
					{ value: 'movie', label: 'Movies' },
					{ value: 'episode', label: 'Episodes' }
				],
				onchange
			}
		});

		const trigger = screen.getByLabelText('Filter by type');
		expect(trigger.textContent?.trim()).toBe('All Types');
		expect(trigger.getAttribute('aria-haspopup')).toBe('listbox');

		await fireEvent.click(trigger);
		const movies = await screen.findByRole('option', { name: 'Movies' });
		expect(screen.getByRole('option', { name: 'All Types' }).getAttribute('aria-selected')).toBe('true');

		await fireEvent.pointerUp(movies);
		expect(onchange).toHaveBeenCalledWith('movie');
		expect(trigger.textContent?.trim()).toBe('Movies');

		// Selecting back to the empty-string option emits '' cleanly
		await fireEvent.click(trigger);
		await fireEvent.pointerUp(await screen.findByRole('option', { name: 'All Types' }));
		expect(onchange).toHaveBeenLastCalledWith('');
		expect(trigger.textContent?.trim()).toBe('All Types');
	});
});
