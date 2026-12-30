import { cleanup, fireEvent, render, screen } from '@testing-library/svelte';
import { afterEach, describe, expect, it, vi } from 'vitest';
import Switch from './Switch.svelte';

describe('Switch', () => {
	afterEach(() => {
		cleanup();
	});

	it('renders with ease-in/ease-out track and thumb transitions and toggles via onCheckedChange', async () => {
		const onCheckedChange = vi.fn();
		const { rerender } = render(Switch, {
			props: {
				checked: false,
				onCheckedChange,
				'aria-label': 'Enable automatic backups'
			}
		});

		const toggle = screen.getByRole('switch', { name: 'Enable automatic backups' });
		expect(toggle.getAttribute('aria-checked')).toBe('false');
		expect(toggle.className).toContain('duration-[220ms]');
		expect(toggle.className).toContain('ease-[var(--ease-in-out)]');
		expect(toggle.className).toContain('motion-reduce:transition-none');
		expect(toggle.className).toContain('h-5');
		expect(toggle.className).toContain('w-9');
		expect(toggle.className).toContain('before:-inset-x-1.5');
		expect(toggle.className).toContain('before:-inset-y-[13px]');

		const thumb = toggle.querySelector('[data-switch-thumb]') as HTMLElement;
		expect(thumb).toBeTruthy();
		expect(thumb.className).toContain('miru-switch-thumb');
		expect(thumb.getAttribute('data-size')).toBe('sm');
		expect(thumb.getAttribute('data-state')).toBe('unchecked');
		expect(thumb.className).toContain('motion-reduce:transition-none');

		await fireEvent.click(toggle);
		expect(onCheckedChange).toHaveBeenCalledWith(true);

		await rerender({
			checked: true,
			onCheckedChange,
			'aria-label': 'Enable automatic backups'
		});
		expect(toggle.getAttribute('aria-checked')).toBe('true');
		expect(toggle.getAttribute('data-state')).toBe('checked');
	});

	it('supports md size, danger tone, ARIA references, and disabled guard', async () => {
		const onCheckedChange = vi.fn();
		render(Switch, {
			props: {
				id: 'disable-account-switch',
				size: 'md',
				tone: 'danger',
				checked: true,
				disabled: true,
				onCheckedChange,
				'aria-label': 'Disable account',
				'aria-describedby': 'disable-account-desc'
			}
		});

		const toggle = screen.getByRole('switch', { name: 'Disable account' });
		expect(toggle.id).toBe('disable-account-switch');
		expect(toggle.getAttribute('aria-describedby')).toBe('disable-account-desc');
		expect(toggle.className).toContain('h-6');
		expect(toggle.className).toContain('w-11');
		expect(toggle.className).toContain('data-[state=checked]:bg-danger');

		const thumb = toggle.querySelector('[data-switch-thumb]') as HTMLElement;
		expect(thumb.className).toContain('miru-switch-thumb');
		expect(thumb.getAttribute('data-size')).toBe('md');
		expect(thumb.className).toContain('data-[state=checked]:bg-danger-fg');

		await fireEvent.click(toggle);
		expect(onCheckedChange).not.toHaveBeenCalled();
	});
});
