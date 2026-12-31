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

	it('wires full combobox ARIA, option IDs, WCAG >=24px clear button, and mobile auto-focus guard in searchable mode', async () => {
		const onchange = vi.fn();
		render(Select, {
			props: {
				id: 'tz-select',
				ariaLabel: 'Timezone',
				searchable: true,
				searchPlaceholder: 'Search timezone…',
				value: '',
				options: [
					{ value: '', label: 'Auto (Browser)' },
					{ value: 'UTC', label: 'UTC (UTC+0)' },
					{ value: 'America/New_York', label: 'America/New_York (UTC-5)' }
				],
				onchange
			}
		});

		const trigger = screen.getByRole('button', { name: 'Timezone: Auto (Browser)' });
		expect(trigger.getAttribute('aria-haspopup')).toBe('dialog');
		await fireEvent.click(trigger);

		const combobox = await screen.findByRole('combobox', { name: 'Search timezone…' });
		expect(combobox.getAttribute('aria-expanded')).toBe('true');
		expect(combobox.getAttribute('aria-controls')).toBe('tz-select-listbox');
		expect(combobox.getAttribute('aria-autocomplete')).toBe('list');
		expect(combobox.getAttribute('aria-activedescendant')).toBe('tz-select-listbox-opt-0');

		const utcOption = screen.getByRole('option', { name: 'UTC (UTC+0)' });
		expect(utcOption.id).toBe('tz-select-listbox-opt-1');

		// ArrowDown advances aria-activedescendant to the next option and Enter selects it
		await fireEvent.keyDown(combobox, { key: 'ArrowDown' });
		expect(combobox.getAttribute('aria-activedescendant')).toBe('tz-select-listbox-opt-1');
		await fireEvent.keyDown(combobox, { key: 'Enter' });
		expect(onchange).toHaveBeenCalledWith('UTC');

		// Re-open, type query, verify >= 24px Clear search button (h-7 w-7) and empty status announcement
		await fireEvent.click(trigger);
		const reopened = await screen.findByRole('combobox', { name: 'Search timezone…' });
		await fireEvent.input(reopened, { target: { value: 'Mars/Phobos' } });
		expect(screen.getByRole('status').textContent).toContain('No matching options');
		const clearBtn = screen.getByRole('button', { name: 'Clear search' });
		expect(clearBtn.className).toContain('h-7');
		expect(clearBtn.className).toContain('w-7');
		await fireEvent.click(clearBtn);
		expect((reopened as HTMLInputElement).value).toBe('');

		// Coarse-pointer mobile viewport does not auto-focus the search input on open
		cleanup();
		vi.spyOn(window, 'matchMedia').mockImplementation((query: string) => ({
			matches: query.includes('coarse'),
			media: query,
			onchange: null,
			addListener: vi.fn(),
			removeListener: vi.fn(),
			addEventListener: vi.fn(),
			removeEventListener: vi.fn(),
			dispatchEvent: vi.fn()
		}));

		render(Select, {
			props: {
				id: 'tz-mobile',
				ariaLabel: 'Timezone',
				searchable: true,
				searchPlaceholder: 'Search timezone…',
				value: '',
				options: [
					{ value: '', label: 'Auto (Browser)' },
					{ value: 'UTC', label: 'UTC (UTC+0)' }
				],
				onchange
			}
		});

		await fireEvent.click(screen.getByRole('button', { name: 'Timezone: Auto (Browser)' }));
		const mobileSearch = await screen.findByRole('combobox', { name: 'Search timezone…' });
		expect(document.activeElement).not.toBe(mobileSearch);
	});

	it('applies 44px mobile touch option heights when mobileTouchTarget is enabled in standard and searchable modes', async () => {
		render(Select, {
			props: {
				ariaLabel: 'Endpoint filter',
				size: 'sm',
				mobileTouchTarget: true,
				value: '',
				options: [
					{ value: '', label: 'All webhooks' },
					{ value: 'inb-1', label: 'Seerr Nudge' }
				]
			}
		});

		await fireEvent.click(screen.getByLabelText('Endpoint filter'));
		const standardOption = await screen.findByRole('option', { name: 'Seerr Nudge' });
		expect(standardOption.className).toContain('min-h-11');
		expect(standardOption.className).toContain('sm:min-h-0');

		cleanup();
		render(Select, {
			props: {
				ariaLabel: 'Searchable endpoint filter',
				size: 'sm',
				searchable: true,
				mobileTouchTarget: true,
				value: '',
				options: [
					{ value: '', label: 'All webhooks' },
					{ value: 'inb-1', label: 'Seerr Nudge' }
				]
			}
		});

		await fireEvent.click(
			screen.getByRole('button', { name: 'Searchable endpoint filter: All webhooks' })
		);
		const searchableOption = await screen.findByRole('option', { name: 'Seerr Nudge' });
		expect(searchableOption.className).toContain('min-h-11');
		expect(searchableOption.className).toContain('sm:min-h-0');
	});
});
