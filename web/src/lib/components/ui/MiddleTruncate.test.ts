import { cleanup, render, screen } from '@testing-library/svelte';
import { afterEach, describe, expect, it } from 'vitest';
import MiddleTruncate from './MiddleTruncate.svelte';

describe('MiddleTruncate', () => {
	afterEach(() => cleanup());

	it('splits filename into a truncatable stem and non-shrinking suffix with atomic accessible text', () => {
		const filename = 'miru-backup-20261225T120000Z-scheduled-abcd1234.db.gz.enc';
		render(MiddleTruncate, { props: { text: filename } });

		const accessibleNode = screen.getByText(filename);
		expect(accessibleNode.className).toContain('sr-only');
		expect(accessibleNode.className).toContain('select-none');

		const wrapper = document.querySelector('[data-middle-truncate]') as HTMLElement;
		expect(wrapper).toBeTruthy();
		expect(wrapper.getAttribute('title')).toBe(filename);

		const visualSpans = wrapper.querySelectorAll('span[aria-hidden="true"]');
		expect(visualSpans).toHaveLength(2);
		expect(visualSpans[0].textContent).toBe('miru-backup-20261225T120000Z-scheduled-abcd1234');
		expect(visualSpans[0].className).toContain('truncate');
		expect(visualSpans[1].textContent).toBe('.db.gz.enc');
		expect(visualSpans[1].className).toContain('shrink-0');
	});

	it('renders extensionless names in a single truncatable span with custom title support', () => {
		render(MiddleTruncate, { props: { text: 'Dockerfile', title: 'Container build file' } });

		const wrapper = document.querySelector('[data-middle-truncate]') as HTMLElement;
		expect(wrapper).toBeTruthy();
		expect(wrapper.getAttribute('title')).toBe('Container build file');
		expect(screen.getByText('Dockerfile').className).toContain('truncate');
		expect(wrapper.querySelectorAll('span')).toHaveLength(1);
	});
});
