import { createRawSnippet } from 'svelte';
import { cleanup, fireEvent, render, screen } from '@testing-library/svelte';
import { afterEach, describe, expect, it, vi } from 'vitest';
import Popover from './Popover.svelte';

describe('Popover primitive', () => {
	afterEach(() => {
		cleanup();
		document.body.innerHTML = '';
	});

	function createAnchor(): HTMLButtonElement {
		const btn = document.createElement('button');
		btn.type = 'button';
		btn.textContent = 'Anchor';
		document.body.appendChild(btn);
		return btn;
	}

	it('renders portaled content with customAnchor, ARIA label, testId, and directional arrow by default', () => {
		const anchor = createAnchor();
		const children = createRawSnippet(() => ({
			render: () => '<p>Popover details</p>'
		}));

		render(Popover, {
			open: true,
			customAnchor: anchor,
			ariaLabel: 'Details popover',
			testId: 'test-popover',
			class: 'w-64',
			children
		});

		const content = screen.getByTestId('test-popover');
		expect(content.getAttribute('aria-label')).toBe('Details popover');
		expect(content.textContent).toContain('Popover details');
		expect(content.className).toContain('miru-popover');
		expect(content.className).toContain('w-64');
		expect(content.getAttribute('data-miru-transition')).toBe('js');
		expect(content.parentElement?.hasAttribute('data-bits-floating-content-wrapper')).toBe(true);
		expect(content.querySelector('svg')).not.toBeNull();
	});

	it('omits arrow when showArrow is false and calls onOpenChange(false) on Escape', async () => {
		const anchor = createAnchor();
		const onOpenChange = vi.fn();
		const onEscapeKeydown = vi.fn();
		const children = createRawSnippet(() => ({
			render: () => '<div>No arrow body</div>'
		}));

		render(Popover, {
			open: true,
			customAnchor: anchor,
			showArrow: false,
			testId: 'no-arrow-popover',
			onOpenChange,
			onEscapeKeydown,
			children
		});

		const content = screen.getByTestId('no-arrow-popover');
		expect(content.querySelector('svg')).toBeNull();

		await fireEvent.keyDown(content, { key: 'Escape' });
		expect(onEscapeKeydown).toHaveBeenCalledTimes(1);
		expect(onOpenChange).toHaveBeenCalledWith(false);
	});
});
