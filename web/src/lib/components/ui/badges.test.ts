import { cleanup, render } from '@testing-library/svelte';
import { createRawSnippet } from 'svelte';
import { afterEach, describe, expect, it } from 'vitest';
import StatusBadge from './StatusBadge.svelte';
import Tag from './Tag.svelte';

const text = (value: string) => createRawSnippet(() => ({ render: () => `<span>${value}</span>` }));

describe('StatusBadge and Tag', () => {
	afterEach(() => cleanup());

	it('draws a state as a pill with a dot, pulsing only when asked', () => {
		const { container } = render(StatusBadge, { props: { tone: 'success', pulse: true, children: text('Playing') } });
		const badge = container.querySelector('[data-badge="status"]')!;
		expect(badge.className).toContain('rounded-full');
		expect(badge.className).toContain('text-success');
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

	it('applies a one-shot confirmation pulse only to success and danger StatusBadges when confirmPulse > 0', () => {
		const successRes = render(StatusBadge, {
			props: { tone: 'success', confirmPulse: 1, children: text('Enabled') }
		});
		const successBadge = successRes.container.querySelector('[data-badge="status"]') as HTMLElement;
		expect(successBadge.className).toContain('animate-badge-pulse');
		expect(successBadge.dataset.confirmPulse).toBe('1');
		expect(successBadge.style.getPropertyValue('--badge-pulse-color')).toBe('var(--success)');

		cleanup();
		const dangerRes = render(StatusBadge, {
			props: { tone: 'danger', confirmPulse: 2, children: text('Revoked') }
		});
		const dangerBadge = dangerRes.container.querySelector('[data-badge="status"]') as HTMLElement;
		expect(dangerBadge.className).toContain('animate-badge-pulse');
		expect(dangerBadge.dataset.confirmPulse).toBe('2');
		expect(dangerBadge.style.getPropertyValue('--badge-pulse-color')).toBe('var(--destructive)');

		cleanup();
		const neutralRes = render(StatusBadge, {
			props: { tone: 'neutral', confirmPulse: 3, children: text('Disabled') }
		});
		const neutralBadge = neutralRes.container.querySelector('[data-badge="status"]') as HTMLElement;
		expect(neutralBadge.className).not.toContain('animate-badge-pulse');
		expect(neutralBadge.dataset.confirmPulse).toBeUndefined();

		cleanup();
		const idleRes = render(StatusBadge, {
			props: { tone: 'danger', confirmPulse: 0, children: text('Revoked') }
		});
		const idleBadge = idleRes.container.querySelector('[data-badge="status"]') as HTMLElement;
		expect(idleBadge.className).not.toContain('animate-badge-pulse');
		expect(idleBadge.dataset.confirmPulse).toBeUndefined();
	});
});
