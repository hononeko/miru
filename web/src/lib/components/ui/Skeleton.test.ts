import { cleanup, render } from '@testing-library/svelte';
import { afterEach, describe, expect, it } from 'vitest';
import Skeleton from './Skeleton.svelte';

describe('Skeleton', () => {
	afterEach(() => {
		cleanup();
	});

	it('renders a decorative pulsing block with default neutral tone and reduced-motion guard', () => {
		const { container } = render(Skeleton, {
			props: {
				class: 'h-4 w-32'
			}
		});

		const el = container.querySelector('[data-skeleton]') as HTMLElement;
		expect(el).not.toBeNull();
		expect(el.tagName).toBe('DIV');
		expect(el.getAttribute('aria-hidden')).toBe('true');
		expect(el.className).toContain('bg-subtle');
		expect(el.className).toContain('rounded');
		expect(el.className).toContain('animate-pulse');
		expect(el.className).toContain('motion-reduce:animate-none');
		expect(el.className).toContain('h-4');
		expect(el.className).toContain('w-32');
	});

	it('supports muted tone, rounding presets, and inline span rendering', () => {
		const { container } = render(Skeleton, {
			props: {
				tone: 'muted',
				rounded: 'full',
				inline: true,
				class: 'h-5 w-20',
				'data-testid': 'pill-skeleton'
			}
		});

		const el = container.querySelector('[data-testid="pill-skeleton"]') as HTMLElement;
		expect(el).not.toBeNull();
		expect(el.tagName).toBe('SPAN');
		expect(el.className).toContain('inline-block');
		expect(el.className).toContain('bg-elevated');
		expect(el.className).toContain('rounded-full');
	});
});
