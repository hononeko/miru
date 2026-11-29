import { cleanup, render } from '@testing-library/svelte';
import { createRawSnippet } from 'svelte';
import { afterEach, describe, expect, it } from 'vitest';
import StatusBadge from './StatusBadge.svelte';
import Tag from './Tag.svelte';

const text = (value: string) => createRawSnippet(() => ({ render: () => `<span>${value}</span>` }));

describe('StatusBadge and Tag', () => {
	afterEach(() => cleanup());

	it('draws a state as a pill with a dot, pulsing only when asked', () => {
		const { container } = render(StatusBadge, { props: { tone: 'direct-play', pulse: true, children: text('Playing') } });
		const badge = container.querySelector('[data-badge="status"]')!;
		expect(badge.className).toContain('rounded-full');
		expect(badge.className).toContain('text-direct-play');
		expect(badge.querySelector('.rounded-full.bg-current')).not.toBeNull();
		expect(badge.querySelector('.animate-ping-ring')).not.toBeNull();
		expect(badge.textContent?.trim()).toBe('Playing');
	});

	it('draws a label as a bordered chip without a dot', () => {
		const { container } = render(Tag, { props: { mono: true, children: text('4K HEVC') } });
		const tag = container.querySelector('[data-badge="tag"]')!;
		expect(tag.className).toContain('rounded-md');
		expect(tag.className).toContain('border-border');
		expect(tag.className).toContain('font-mono');
		expect(tag.querySelector('.bg-current')).toBeNull();
	});
});
