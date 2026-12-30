import { cleanup, fireEvent, render, screen } from '@testing-library/svelte';
import Tv from '@lucide/svelte/icons/tv';
import { afterEach, describe, expect, it, vi } from 'vitest';
import EmptyState from './EmptyState.svelte';

describe('EmptyState', () => {
	afterEach(() => cleanup());

	it('says what is missing and offers the next step as a button', async () => {
		const onclick = vi.fn();
		render(EmptyState, {
			props: { title: 'No plays match these filters', icon: Tv, action: { label: 'Clear filters', onclick } }
		});

		const panel = screen.getByTestId('empty-state');
		expect(panel.className).toContain('border-dashed');
		expect(panel.querySelector('svg')).not.toBeNull();
		const button = screen.getByRole('button', { name: 'Clear filters' });
		expect(button.className).toContain('min-h-11');
		expect(button.className).toContain('sm:min-h-8');
		await fireEvent.click(button);
		expect(onclick).toHaveBeenCalledOnce();
	});

	it('can send the user elsewhere with a link', () => {
		render(EmptyState, { props: { title: 'No media users yet', action: { label: 'Go to Admin', href: '/admin' } } });
		const link = screen.getByRole('link', { name: 'Go to Admin' });
		expect(link.getAttribute('href')).toBe('/admin');
		expect(link.className).toContain('min-h-11');
		expect(link.className).toContain('sm:min-h-8');
	});

	it('sits as a quiet line inside a card, without an action when there is no next step', () => {
		render(EmptyState, { props: { title: 'No deliveries yet', description: 'Send a test to see one.', compact: true } });
		const line = screen.getByTestId('empty-state');
		expect(line.className).not.toContain('border-dashed');
		expect(line.textContent).toContain('Send a test to see one.');
		expect(screen.queryByRole('button')).toBeNull();
	});

	it('honors icon and heading emphasis in compact mode when an icon is passed', () => {
		render(EmptyState, {
			props: { title: 'No active streams right now', icon: Tv, compact: true }
		});
		const line = screen.getByTestId('empty-state');
		expect(line.querySelector('svg')).not.toBeNull();
		expect(screen.getByText('No active streams right now').className).toContain('font-semibold');
	});
});
