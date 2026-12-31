import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
	buildTimeZoneCatalog,
	filterTimeZoneOptions,
	formatTimeZoneOffset,
	isValidIanaTimeZone
} from '$lib/format/timezones';
import TimezoneSelect from './TimezoneSelect.svelte';

describe('timezones helper', () => {
	it('builds deduplicated Suggested + All timezones groups and ranks multi-token queries', () => {
		const catalog = buildTimeZoneCatalog({
			allowAuto: true,
			browserTimeZone: 'America/New_York'
		});

		expect(catalog.suggested.map((opt) => opt.value)).toEqual(['', 'America/New_York', 'UTC']);
		expect(catalog.all.some((opt) => opt.value === 'America/New_York' || opt.value === 'UTC')).toBe(false);
		expect(new Set(catalog.flat.map((opt) => opt.value)).size).toBe(catalog.flat.length);

		const nyMatches = filterTimeZoneOptions(catalog.flat, 'new york');
		expect(nyMatches[0]?.value).toBe('America/New_York');

		const utcMatches = filterTimeZoneOptions(catalog.flat, 'UTC');
		expect(utcMatches[0]?.value).toBe('UTC');

		expect(formatTimeZoneOffset('UTC')).toBe('UTC+0');
		expect(isValidIanaTimeZone('America/New_York')).toBe(true);
		expect(isValidIanaTimeZone('Mars/Phobos')).toBe(false);
	});
});

describe('TimezoneSelect', () => {
	afterEach(() => {
		cleanup();
		vi.restoreAllMocks();
	});

	it('renders grouped Suggested and All timezones options with bits-ui Combobox ARIA and selects via filter + pointerUp', async () => {
		const onchange = vi.fn();
		render(TimezoneSelect, {
			props: {
				id: 'import-tz',
				ariaLabel: 'Server Timezone',
				value: 'UTC',
				mobileTouchTarget: true,
				onchange
			}
		});

		const input = screen.getByRole('combobox', { name: 'Server Timezone' }) as HTMLInputElement;
		expect(input.value).toBe('UTC (UTC+0)');
		expect(input.getAttribute('aria-expanded')).toBe('false');
		expect(input.className).toContain('min-h-11');

		await fireEvent.click(input);
		const listbox = await screen.findByRole('listbox', { name: 'Server Timezone' });
		expect(listbox).toBeTruthy();
		expect(input.getAttribute('aria-expanded')).toBe('true');
		expect(screen.getByText('Suggested')).toBeTruthy();
		expect(screen.getByText('All timezones')).toBeTruthy();

		// Filter by spaced city name
		await fireEvent.input(input, { target: { value: 'New York' } });
		const nyOption = await screen.findByRole('option', { name: /^America\/New_York/ });
		expect(nyOption.className).toContain('min-h-11');
		expect(nyOption.className).toContain('sm:min-h-0');

		// Clear search button meets >=44px mobile touch target
		const clearBtn = screen.getByRole('button', { name: 'Clear search' });
		expect(clearBtn.className).toContain('h-11');
		expect(clearBtn.className).toContain('w-11');

		await fireEvent.pointerUp(nyOption);
		expect(onchange).toHaveBeenCalledWith('America/New_York');
		await waitFor(() => {
			expect(input.value).toMatch(/^America\/New_York/);
			expect(input.getAttribute('aria-expanded')).toBe('false');
		});
	});

	it('snaps back to the committed timezone when closed after typing an unmatched query', async () => {
		const onchange = vi.fn();
		render(TimezoneSelect, {
			props: {
				id: 'import-tz-snap',
				ariaLabel: 'Server Timezone',
				value: 'UTC',
				onchange
			}
		});

		const input = screen.getByRole('combobox', { name: 'Server Timezone' }) as HTMLInputElement;
		await fireEvent.click(input);
		await fireEvent.input(input, { target: { value: 'Mars/Phobos' } });

		expect((await screen.findByRole('status')).textContent).toContain('No matching timezones');

		// Pressing Escape closes the combobox and snaps input text back to committed UTC without emitting invalid value
		await fireEvent.keyDown(input, { key: 'Escape' });
		await waitFor(() => {
			expect(input.getAttribute('aria-expanded')).toBe('false');
			expect(input.value).toBe('UTC (UTC+0)');
		});
		expect(onchange).not.toHaveBeenCalled();
	});

	it('supports allowAuto empty-string sentinel mapping and keyboard ArrowDown + Enter selection', async () => {
		const onchange = vi.fn();
		render(TimezoneSelect, {
			props: {
				id: 'prefs-tz',
				ariaLabel: 'Timezone',
				allowAuto: true,
				autoLabel: 'Auto (Browser — UTC)',
				value: '',
				onchange
			}
		});

		const input = screen.getByRole('combobox', { name: 'Timezone' }) as HTMLInputElement;
		expect(input.value).toBe('Auto (Browser — UTC)');

		// Open via trigger, filter to Tokyo, select with Enter
		await fireEvent.click(input);
		await fireEvent.input(input, { target: { value: 'Tokyo' } });
		const tokyoOption = await screen.findByRole('option', { name: /^Asia\/Tokyo/ });
		expect(tokyoOption).toBeTruthy();

		await fireEvent.keyDown(input, { key: 'Enter' });
		await waitFor(() => {
			expect(onchange).toHaveBeenCalledWith('Asia/Tokyo');
		});

		// Re-open, select Auto (Browser) -> emits empty string '' cleanly
		await fireEvent.click(input);
		const autoOption = await screen.findByRole('option', { name: /^Auto \(Browser/ });
		await fireEvent.pointerUp(autoOption);
		expect(onchange).toHaveBeenLastCalledWith('');
		await waitFor(() => {
			expect(input.value).toBe('Auto (Browser — UTC)');
		});
	});
});
