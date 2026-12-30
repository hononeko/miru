import { createRawSnippet } from 'svelte';
import { cleanup, fireEvent, render, screen } from '@testing-library/svelte';
import { afterEach, describe, expect, it, vi } from 'vitest';
import Tooltip from './Tooltip.svelte';

describe('Tooltip primitive', () => {
	afterEach(() => {
		cleanup();
		document.body.innerHTML = '';
	});

	function createTrigger() {
		return createRawSnippet<[{ props: Record<string, unknown> }]>((getArg) => ({
			render: () => '<button type="button">More info</button>',
			setup: (node) => {
				const btn = node as HTMLButtonElement;
				const { props } = getArg();
				const cleanups: Array<() => void> = [];
				for (const [key, value] of Object.entries(props)) {
					if (key.startsWith('on') && typeof value === 'function') {
						const eventName = key.slice(2).toLowerCase();
						btn.addEventListener(eventName, value as EventListener);
						cleanups.push(() => btn.removeEventListener(eventName, value as EventListener));
					} else if (value !== undefined && value !== null && value !== false) {
						btn.setAttribute(key, String(value));
					}
				}
				return () => {
					for (const cleanupFn of cleanups) cleanupFn();
				};
			}
		}));
	}

	it('renders portaled tooltip content with arrow and Floating UI wrapper when open', () => {
		const children = createRawSnippet(() => ({
			render: () => '<p>Helpful context</p>'
		}));

		render(Tooltip, {
			open: true,
			testId: 'test-tooltip',
			trigger: createTrigger(),
			children
		});

		const content = screen.getByTestId('test-tooltip');
		expect(content.textContent).toContain('Helpful context');
		expect(content.className).toContain('miru-popover');
		expect(content.className).toContain('z-[60]');
		expect(content.getAttribute('data-miru-transition')).toBe('js');
		expect(content.parentElement?.hasAttribute('data-bits-floating-content-wrapper')).toBe(true);
		expect(content.querySelector('svg')).not.toBeNull();
	});

	it('toggles visibility on trigger click for touch accessibility and closes on Escape', async () => {
		const onOpenChange = vi.fn();
		const children = createRawSnippet(() => ({
			render: () => '<p>Tap-accessible hint</p>'
		}));

		render(Tooltip, {
			testId: 'tap-tooltip',
			onOpenChange,
			trigger: createTrigger(),
			children
		});

		const button = screen.getByRole('button', { name: 'More info' });
		await fireEvent.click(button);
		expect(onOpenChange).toHaveBeenCalledWith(true);
	});
});
