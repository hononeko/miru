import { cleanup, fireEvent, render, screen } from '@testing-library/svelte';
import { afterEach, describe, expect, it, vi } from 'vitest';
import Checkbox from './Checkbox.svelte';

describe('Checkbox', () => {
	afterEach(() => {
		cleanup();
	});

	it('renders a native styled checkbox and toggles via onCheckedChange', async () => {
		const onCheckedChange = vi.fn();
		const { container, rerender } = render(Checkbox, {
			props: {
				checked: false,
				onCheckedChange,
				'aria-label': 'WAN Only'
			}
		});

		const input = screen.getByRole('checkbox', { name: 'WAN Only' }) as HTMLInputElement;
		expect(input.type).toBe('checkbox');
		expect(input.checked).toBe(false);
		expect(input.getAttribute('data-state')).toBe('unchecked');
		expect(input.className).toContain('miru-checkbox-box');
		expect(input.className).toContain('appearance-none');
		expect(input.className).toContain('focus-visible:outline-focus-ring');

		const mark = container.querySelector('.miru-checkbox-mark') as SVGElement;
		expect(mark).toBeTruthy();
		expect(mark.getAttribute('data-visible')).toBe('false');

		await fireEvent.click(input);
		expect(onCheckedChange).toHaveBeenCalledWith(true);

		await rerender({
			checked: true,
			onCheckedChange,
			'aria-label': 'WAN Only'
		});
		expect(input.checked).toBe(true);
		expect(input.getAttribute('data-state')).toBe('checked');
		expect(mark.getAttribute('data-visible')).toBe('true');
	});

	it('syncs DOM indeterminate state and renders dash mark', () => {
		const { container } = render(Checkbox, {
			props: {
				checked: false,
				indeterminate: true,
				'aria-label': 'Select all events'
			}
		});

		const input = screen.getByRole('checkbox', { name: 'Select all events' }) as HTMLInputElement;
		expect(input.indeterminate).toBe(true);
		expect(input.getAttribute('data-state')).toBe('indeterminate');

		const mark = container.querySelector('.miru-checkbox-mark') as SVGElement;
		expect(mark.getAttribute('data-visible')).toBe('true');
		const path = mark.querySelector('path');
		expect(path?.getAttribute('d')).toBe('M3.5 8h9');
	});

	it('supports sizes, danger tone, ARIA references, and disabled guard', async () => {
		const onCheckedChange = vi.fn();
		const { container } = render(Checkbox, {
			props: {
				id: 'clear-secret-checkbox',
				size: 'lg',
				tone: 'danger',
				checked: true,
				disabled: true,
				onCheckedChange,
				'aria-label': 'Clear existing signing secret',
				'aria-describedby': 'clear-secret-desc'
			}
		});

		const input = screen.getByRole('checkbox', {
			name: 'Clear existing signing secret'
		}) as HTMLInputElement;
		expect(input.id).toBe('clear-secret-checkbox');
		expect(input.getAttribute('aria-describedby')).toBe('clear-secret-desc');
		expect(input.getAttribute('data-tone')).toBe('danger');
		expect(input.className).toContain('h-5');
		expect(input.className).toContain('w-5');
		expect(input.disabled).toBe(true);

		const wrapper = container.firstElementChild as HTMLElement;
		expect(wrapper.className).toContain('opacity-50');

		const mark = container.querySelector('.miru-checkbox-mark') as SVGElement;
		expect(mark.getAttribute('class')).toContain('text-danger-fg');

		await fireEvent.click(input);
		expect(onCheckedChange).not.toHaveBeenCalled();
	});

	it('renders an aria-hidden visual box without an inner input or double-opacity in decorative mode', () => {
		const { container } = render(Checkbox, {
			props: {
				decorative: true,
				checked: true,
				disabled: true,
				size: 'sm'
			}
		});

		expect(container.querySelector('input')).toBeNull();
		const wrapper = container.firstElementChild as HTMLElement;
		expect(wrapper.getAttribute('aria-hidden')).toBe('true');
		expect(wrapper.getAttribute('data-disabled')).toBe('true');
		expect(wrapper.className).toContain('miru-checkbox');
		expect(wrapper.className).toContain('h-3.5');
		expect(wrapper.className).toContain('w-3.5');
		expect(wrapper.className).not.toContain('opacity-50');

		const box = container.querySelector('.miru-checkbox-box') as HTMLElement;
		expect(box.getAttribute('data-state')).toBe('checked');
		expect(box.getAttribute('data-disabled')).toBe('true');
		const mark = container.querySelector('.miru-checkbox-mark') as SVGElement;
		expect(mark.getAttribute('data-visible')).toBe('true');
	});
});
