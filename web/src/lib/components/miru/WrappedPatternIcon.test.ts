import { cleanup, render } from '@testing-library/svelte';
import { afterEach, describe, expect, it } from 'vitest';
import { KIND_EYEBROW_FALLBACKS } from '$lib/wrappedHighlights';
import WrappedPatternIcon, { KIND_ICON_MAP } from './WrappedPatternIcon.svelte';

describe('WrappedPatternIcon', () => {
	afterEach(() => {
		cleanup();
	});

	it('maps every pattern kind in KIND_EYEBROW_FALLBACKS explicitly in KIND_ICON_MAP', () => {
		const unmapped = Object.keys(KIND_EYEBROW_FALLBACKS).filter((kind) => !(kind in KIND_ICON_MAP));
		expect(unmapped).toEqual([]);
	});

	it('renders distinct icons for seasonal and discovery pattern kinds instead of falling back to sparkles', () => {
		const cases: Array<[string, string]> = [
			['signature_genre', 'film'],
			['discovery_rate', 'compass'],
			['new_release_explorer', 'compass'],
			['peak_season', 'calendar'],
			['holiday_cozy_week', 'tree_pine'],
			['occasion_holiday_cozy_week', 'tree_pine'],
			['timely_festive_cozy_week', 'tree_pine'],
			['halloween_week_binge', 'moon'],
			['occasion_halloween_week', 'moon'],
			['valentines_day', 'heart'],
			['occasion_valentines_double_feature', 'heart']
		];

		for (const [kind, expectedIcon] of cases) {
			const { container, unmount } = render(WrappedPatternIcon, { props: { kind } });
			const svg = container.querySelector('[data-pattern-icon]');
			expect(svg?.getAttribute('data-pattern-icon')).toBe(expectedIcon);
			unmount();
		}
	});
});
