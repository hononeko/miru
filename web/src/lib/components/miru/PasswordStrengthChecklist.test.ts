import { cleanup, render, screen } from '@testing-library/svelte';
import { afterEach, describe, expect, it } from 'vitest';
import { testPassword, testWeakPassword } from '$testing/testCredentials';
import PasswordStrengthChecklist from './PasswordStrengthChecklist.svelte';

describe('PasswordStrengthChecklist', () => {
	afterEach(() => {
		cleanup();
	});

	it('renders an idle requirement hint with the bound id and optional suffix when empty', () => {
		render(PasswordStrengthChecklist, {
			props: {
				id: 'pwd-rules',
				password: '',
				hintSuffix: 'Revokes active sessions once saved.'
			}
		});

		const container = document.getElementById('pwd-rules');
		expect(container).toBeTruthy();
		expect(container?.textContent).toContain(
			'At least 12 characters with 1 lowercase letter, 1 uppercase letter, and 1 digit.'
		);
		expect(container?.textContent).toContain('Revokes active sessions once saved.');
	});

	it('uses distinct met vs unmet icons and sr-only status text for WCAG 1.4.1 compliance', () => {
		const { container } = render(PasswordStrengthChecklist, {
			props: {
				id: 'pwd-rules',
				password: testWeakPassword()
			}
		});

		const list = screen.getByRole('list', { name: 'Password requirements' });
		const items = Array.from(list.querySelectorAll('li'));
		expect(items).toHaveLength(4);

		// Lowercase is met -> CircleCheck icon + "Met:" sr-only prefix
		const lowercaseItem = items.find((li) => li.textContent?.includes('Lowercase letter'))!;
		expect(lowercaseItem.querySelector('.sr-only')?.textContent).toBe('Met: ');
		expect(lowercaseItem.querySelector('svg.lucide-circle-check')).toBeTruthy();
		expect(lowercaseItem.querySelector('svg.lucide-circle')).toBeNull();

		// 12+ characters, Uppercase letter, and Digit are unmet -> hollow Circle icon + "Missing:" sr-only prefix
		for (const label of ['12+ characters', 'Uppercase letter', 'Digit']) {
			const item = items.find((li) => li.textContent?.includes(label))!;
			expect(item.querySelector('.sr-only')?.textContent).toBe('Missing: ');
			expect(item.querySelector('svg.lucide-circle')).toBeTruthy();
			expect(item.querySelector('svg.lucide-circle-check')).toBeNull();
		}

		// All 4 rules met when strong password is provided
		cleanup();
		render(PasswordStrengthChecklist, {
			props: {
				id: 'pwd-rules',
				password: testPassword()
			}
		});
		const metItems = Array.from(
			screen.getByRole('list', { name: 'Password requirements' }).querySelectorAll('li')
		);
		expect(metItems.every((li) => li.querySelector('.sr-only')?.textContent === 'Met: ')).toBe(true);
		expect(metItems.every((li) => li.querySelector('svg.lucide-circle-check') !== null)).toBe(true);
		expect(container).toBeTruthy();
	});

	it('supports alwaysShow and grid layout for setup and settings forms', () => {
		render(PasswordStrengthChecklist, {
			props: {
				id: 'setup-pwd-rules',
				password: '',
				alwaysShow: true,
				layout: 'grid'
			}
		});

		const list = screen.getByRole('list', { name: 'Password requirements' });
		expect(list.className).toContain('grid-cols-2');
		const items = Array.from(list.querySelectorAll('li'));
		expect(items).toHaveLength(4);
		expect(items.every((li) => li.getAttribute('data-met') === 'false')).toBe(true);
	});
});
