import { cleanup, fireEvent, render, screen } from '@testing-library/svelte';
import { afterEach, describe, expect, it, vi } from 'vitest';
import HighlightPatternCard, { type HighlightPatternCardMediaRef } from './HighlightPatternCard.svelte';

const mediaRefWithPoster: HighlightPatternCardMediaRef = {
	serverId: 'srv-plex',
	ratingKey: 'rk-thing',
	mediaType: 'movie',
	title: 'The Thing',
	year: 1982,
	thumbUrl: '/api/v1/media/rk-thing/thumb',
	thumbPath: '/library/metadata/rk-thing/thumb/1',
	mediaAvailable: true
};

describe('HighlightPatternCard', () => {
	afterEach(() => {
		cleanup();
	});

	it('uses Montserrat heading font for eyebrows and JetBrains Mono tabular-nums strictly for metric labels', () => {
		render(HighlightPatternCard, {
			eyebrow: 'Annual Ritual',
			headline: 'Spooky Rewatch: The Thing',
			subtitle: 'Returned to John Carpenter’s classic in late October',
			metricLabel: '3rd October',
			kind: 'timely_halloween_ritual',
			theme: 'halloween'
		});

		const eyebrowEl = screen.getByText('Annual Ritual');
		expect(eyebrowEl.className).toContain('font-heading');
		expect(eyebrowEl.className).not.toContain('uppercase');
		expect(eyebrowEl.className).not.toContain('font-mono');

		const metricEl = screen.getByText('3rd October');
		expect(metricEl.className).toContain('font-mono');
		expect(metricEl.className).toContain('tabular-nums');
		expect(metricEl.className).toContain('text-primary-text');
	});

	it('renders a 36x54 mini-poster and clickable button with focus ring when mediaRef and onselect are provided', async () => {
		const onselect = vi.fn();
		const { container } = render(HighlightPatternCard, {
			eyebrow: 'October Ritual',
			headline: 'Spooky Rewatch: The Thing',
			subtitle: 'Returned every October',
			metricLabel: '3rd October',
			kind: 'timely_halloween_ritual',
			theme: 'halloween',
			mediaRef: mediaRefWithPoster,
			surface: 'card',
			onselect
		});

		const button = screen.getByRole('button', { name: /Spooky Rewatch: The Thing/ });
		expect(button.getAttribute('data-pattern-theme')).toBe('halloween');
		expect(button.className).toContain('focus-visible:outline-focus-ring');
		expect(button.className).toContain('motion-reduce:transition-none');

		const posterImg = container.querySelector('img[src="/api/v1/media/rk-thing/thumb?serverId=srv-plex&w=160"]');
		expect(posterImg).toBeTruthy();

		await fireEvent.click(button);
		expect(onselect).toHaveBeenCalledTimes(1);
		expect(onselect).toHaveBeenCalledWith(mediaRefWithPoster, button);
	});

	it('renders a non-bordered tonal icon fallback when no poster is present and swaps bg-elevated to bg-surface on row surfaces', () => {
		const { container } = render(HighlightPatternCard, {
			eyebrow: 'Milestone',
			headline: '500 Plays Reached',
			subtitle: 'Crossed 500 completed plays across your servers',
			metricLabel: '500 plays',
			kind: 'all_time_milestone',
			theme: null,
			surface: 'row'
		});

		expect(screen.queryByRole('button')).toBeNull();
		const icon = container.querySelector('[data-pattern-icon="trophy"]');
		expect(icon).toBeTruthy();
		const iconWrap = icon?.parentElement;
		expect(iconWrap?.className).toContain('bg-surface');
		expect(iconWrap?.className).not.toContain('border');
	});

	it('omits empty subtitles cleanly and supports compact truncation', () => {
		render(HighlightPatternCard, {
			eyebrow: 'Favorite Era',
			headline: '1990s Cinema',
			subtitle: '   ',
			metricLabel: '14 films',
			kind: 'favorite_decade',
			surface: 'row',
			compact: true
		});

		expect(screen.getByText('1990s Cinema').className).toContain('truncate');
		expect(screen.getByText('14 films').className).toContain('truncate');
	});

	it('clamps unwrapped subtitles with text-pretty, avoids block elements inside button, and preserves visible text in accessible name (WCAG 2.5.3)', () => {
		render(HighlightPatternCard, {
			eyebrow: 'Busiest Day',
			headline: 'Busiest Day: Nov 18',
			subtitle: 'Logged 6.2h across 18 plays on Nov 18',
			metricLabel: '6.2h · 18 plays',
			mediaRef: mediaRefWithPoster,
			onselect: vi.fn()
		});

		const subtitle = screen.getByText('Logged 6.2h across 18 plays on Nov 18');
		expect(subtitle.className).toContain('line-clamp-3');
		expect(subtitle.className).toContain('text-pretty');

		const button = screen.getByRole('button', { name: /Busiest Day: Nov 18/ });
		expect(button.hasAttribute('aria-label')).toBe(false);
		expect(button.querySelector('p')).toBeNull();
		expect(button.querySelector('div')).toBeNull();
		expect(button.textContent).toContain('Logged 6.2h across 18 plays on Nov 18');
		expect(button.textContent).toContain('View details for The Thing');
		expect(screen.getByTestId('pattern-detail-target').textContent).toContain('The Thing');
	});

	it('only sets subtitle title tooltips on non-interactive truncated cards, avoids duplicate poster rings, and differentiates interactive rows', () => {
		const staticTruncated = render(HighlightPatternCard, {
			eyebrow: 'Favorite Era',
			headline: '1990s Cinema',
			subtitle: 'A very long subtitle that gets truncated on compact rows',
			metricLabel: '14 films',
			kind: 'favorite_decade',
			surface: 'row',
			compact: true
		});
		expect(
			screen.getByText('A very long subtitle that gets truncated on compact rows').getAttribute('title')
		).toBe('A very long subtitle that gets truncated on compact rows');
		expect(staticTruncated.container.firstElementChild?.className).not.toContain('border-border/80');
		staticTruncated.unmount();

		const staticExpanded = render(HighlightPatternCard, {
			eyebrow: 'Milestone',
			headline: '500 Plays Reached',
			subtitle: 'Unwrapped multi-line subtitle',
			metricLabel: '500 plays',
			kind: 'all_time_milestone',
			surface: 'card',
			truncateSubtitle: false
		});
		expect(screen.getByText('Unwrapped multi-line subtitle').hasAttribute('title')).toBe(false);
		const iconWrap = staticExpanded.container.querySelector('[data-pattern-icon="trophy"]')?.parentElement;
		expect(iconWrap?.className).toContain('h-9');
		expect(iconWrap?.className).toContain('w-9');
		staticExpanded.unmount();

		const interactiveRow = render(HighlightPatternCard, {
			eyebrow: 'Director Spotlight',
			headline: 'Denis Villeneuve',
			subtitle: 'Watched 4 films',
			metricLabel: '4 films',
			mediaRef: mediaRefWithPoster,
			surface: 'row',
			compact: true,
			onselect: vi.fn()
		});
		const button = screen.getByRole('button', { name: /Denis Villeneuve/ });
		expect(button.className).toContain('border-border/80');
		expect(screen.getByText('Watched 4 films').hasAttribute('title')).toBe(false);
		const posterWrap = interactiveRow.container.querySelector('img')?.parentElement;
		expect(posterWrap?.className).not.toContain('ring-1');
	});

	it('includes eyebrow, headline, subtitle, and metric in button content without aria-label mismatch', () => {
		render(HighlightPatternCard, {
			eyebrow: 'October Ritual',
			headline: 'Spooky Rewatch: The Thing',
			subtitle: 'Returned every October',
			metricLabel: '3rd October',
			mediaRef: mediaRefWithPoster,
			onselect: vi.fn()
		});

		const button = screen.getByRole('button', { name: /Spooky Rewatch: The Thing/ });
		expect(button.hasAttribute('aria-label')).toBe(false);
		expect(button.textContent).toContain('October Ritual');
		expect(button.textContent).toContain('Returned every October');
		expect(button.textContent).toContain('3rd October');
		expect(button.querySelector('p')).toBeNull();
	});

	it('keeps non-interactive themed card borders neutral, avoids duplicate arrows, and suppresses redundant metricLabel', () => {
		const staticSummer = render(HighlightPatternCard, {
			eyebrow: 'Peak Season',
			headline: 'Summer Peak',
			subtitle: 'Your warmest watch month',
			metricLabel: 'Summer Peak',
			kind: 'peak_season',
			theme: 'summer',
			surface: 'card'
		});
		const cardEl = staticSummer.container.firstElementChild as HTMLElement;
		expect(cardEl.className).toContain('border-border');
		expect(cardEl.className).not.toContain('border-primary');
		expect(screen.getAllByText('Summer Peak')).toHaveLength(1);
		staticSummer.unmount();

		render(HighlightPatternCard, {
			eyebrow: 'Busiest Day',
			headline: 'Nov 18',
			subtitle: 'Logged 6.2h across 18 plays',
			metricLabel: '6.2h',
			mediaRef: mediaRefWithPoster,
			onselect: vi.fn()
		});
		const detailTarget = screen.getByTestId('pattern-detail-target');
		expect(detailTarget.textContent).not.toContain('→');
	});

	it('supports muted Tier-4 surface with uniform hairline borders, optional eyebrow suppression, and 2-line compact subtitle wrapping', () => {
		const mutedStatic = render(HighlightPatternCard, {
			eyebrow: '',
			headline: 'Holiday Favorites',
			subtitle: 'Returned to winter classics across 90 days',
			metricLabel: '90 days',
			kind: 'timely_festive_ritual',
			theme: 'festive',
			surface: 'muted',
			compact: true,
			truncateSubtitle: false
		});
		const el = mutedStatic.container.firstElementChild as HTMLElement;
		expect(el.className).toContain('bg-canvas');
		expect(el.className).toContain('border-border/70');
		const subtitle = screen.getByText('Returned to winter classics across 90 days');
		expect(subtitle.className).toContain('line-clamp-2');
		expect(subtitle.className).toContain('break-words');
		expect(subtitle.className).not.toContain('truncate');
		expect(subtitle.getAttribute('title')).toBe('Returned to winter classics across 90 days');
		expect(screen.getByText('Holiday Favorites').getAttribute('title')).toBe('Holiday Favorites');
		mutedStatic.unmount();

		render(HighlightPatternCard, {
			eyebrow: '',
			headline: 'Spooky Rewatch: The Thing',
			subtitle: 'Returned every October',
			metricLabel: '3rd October',
			mediaRef: mediaRefWithPoster,
			surface: 'muted',
			compact: true,
			truncateSubtitle: false,
			onselect: vi.fn()
		});
		const btn = screen.getByRole('button', { name: /Spooky Rewatch: The Thing/ });
		expect(btn.className).toContain('bg-canvas');
		expect(btn.className).toContain('border-border/70');
	});
});
