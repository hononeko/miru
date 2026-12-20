import { cleanup, render, screen } from '@testing-library/svelte';
import { afterEach, describe, expect, it } from 'vitest';
import KpiCard from './KpiCard.svelte';

describe('KpiCard', () => {
	afterEach(() => {
		cleanup();
	});

	it('renders metric values without misleading interactive hover borders on static tiles', () => {
		const { container } = render(KpiCard, {
			props: {
				label: 'Total Plays',
				value: '412',
				subtitle: '30d window'
			}
		});

		expect(screen.getByText('Total Plays')).toBeTruthy();
		expect(screen.getByText('412')).toBeTruthy();
		expect(screen.getByText('30d window')).toBeTruthy();
		expect(container.firstElementChild?.className).not.toContain('hover:border-border-strong');
	});
});
