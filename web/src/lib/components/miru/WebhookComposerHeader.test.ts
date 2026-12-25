import { cleanup, render } from '@testing-library/svelte';
import { afterEach, describe, expect, it, vi } from 'vitest';
import WebhookComposerHeader from './WebhookComposerHeader.svelte';

describe('WebhookComposerHeader', () => {
	afterEach(() => cleanup());

	it('fills step progress connectors progressively as createStep advances', async () => {
		const { container, rerender } = render(WebhookComposerHeader, {
			props: {
				isEdit: false,
				editTab: 'events',
				createStep: 1,
				eventCount: 2,
				onEditTabChange: vi.fn(),
				onGoToStep: vi.fn()
			}
		});

		const connector1 = container.querySelector('[data-step-connector="1"]') as HTMLElement;
		const connector2 = container.querySelector('[data-step-connector="2"]') as HTMLElement;
		expect(connector1.getAttribute('data-completed')).toBe('false');
		expect(connector1.className).toContain('scale-x-0');
		expect(connector2.getAttribute('data-completed')).toBe('false');

		await rerender({
			isEdit: false,
			editTab: 'events',
			createStep: 2,
			eventCount: 2,
			onEditTabChange: vi.fn(),
			onGoToStep: vi.fn()
		});
		expect(connector1.getAttribute('data-completed')).toBe('true');
		expect(connector1.className).toContain('scale-x-100');
		expect(connector2.getAttribute('data-completed')).toBe('false');

		await rerender({
			isEdit: false,
			editTab: 'events',
			createStep: 3,
			eventCount: 2,
			onEditTabChange: vi.fn(),
			onGoToStep: vi.fn()
		});
		expect(connector1.getAttribute('data-completed')).toBe('true');
		expect(connector2.getAttribute('data-completed')).toBe('true');
		expect(connector2.className).toContain('scale-x-100');
	});
});
