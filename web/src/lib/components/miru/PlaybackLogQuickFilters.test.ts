import { cleanup, fireEvent, render, screen } from '@testing-library/svelte';
import { afterEach, describe, expect, it, vi } from 'vitest';
import PlaybackLogQuickFilters, {
	isDecisionsCoveredByQuickFilters,
	isMediaTypesCoveredByQuickFilters,
	toggleQuickDecision,
	toggleQuickMediaType,
	toggleQuickRange
} from './PlaybackLogQuickFilters.svelte';

describe('PlaybackLogQuickFilters pure helpers', () => {
	it('toggles media types with multi-select OR semantics', () => {
		expect(toggleQuickMediaType([], 'movie')).toEqual(['movie']);
		expect(toggleQuickMediaType(['movie'], 'episode')).toEqual(['movie', 'episode']);
		expect(toggleQuickMediaType(['movie', 'episode'], 'movie')).toEqual(['episode']);
		expect(toggleQuickMediaType(['episode'], 'episode')).toEqual([]);
	});

	it('swaps cleanly between broad transcode and narrow sw_transcode while preserving unrelated decisions', () => {
		expect(toggleQuickDecision([], 'transcode')).toEqual(['transcode']);
		expect(toggleQuickDecision(['transcode'], 'transcode')).toEqual([]);
		expect(toggleQuickDecision(['transcode'], 'sw_transcode')).toEqual(['sw_transcode']);
		expect(toggleQuickDecision(['sw_transcode'], 'transcode')).toEqual(['transcode']);
		expect(toggleQuickDecision(['hw_transcode', 'sw_transcode'], 'transcode')).toEqual(['transcode']);
		expect(toggleQuickDecision(['direct_stream', 'transcode'], 'sw_transcode')).toEqual([
			'direct_stream',
			'sw_transcode'
		]);
		expect(toggleQuickDecision(['direct_play'], 'sw_transcode')).toEqual([
			'direct_play',
			'sw_transcode'
		]);
	});

	it('toggles quick range presets and resets active preset to all', () => {
		expect(toggleQuickRange('all', '7d')).toBe('7d');
		expect(toggleQuickRange('7d', '7d')).toBe('all');
		expect(toggleQuickRange('7d', '30d')).toBe('30d');
		expect(toggleQuickRange('custom', '30d')).toBe('30d');
		expect(toggleQuickRange('30d', '30d')).toBe('all');
	});

	it('detects whether active media types and decisions are fully covered by visible quick chips', () => {
		expect(
			isMediaTypesCoveredByQuickFilters([], { musicEnabled: true, liveTvEnabled: true })
		).toBe(false);
		expect(
			isMediaTypesCoveredByQuickFilters(['movie', 'episode'], {
				musicEnabled: false,
				liveTvEnabled: false
			})
		).toBe(true);
		expect(
			isMediaTypesCoveredByQuickFilters(['track'], { musicEnabled: false, liveTvEnabled: false })
		).toBe(false);
		expect(
			isMediaTypesCoveredByQuickFilters(['track'], { musicEnabled: true, liveTvEnabled: false })
		).toBe(true);
		expect(
			isMediaTypesCoveredByQuickFilters(['live_tv'], { musicEnabled: false, liveTvEnabled: false })
		).toBe(false);
		expect(
			isMediaTypesCoveredByQuickFilters(['movie', 'episode', 'clip'], {
				musicEnabled: true,
				liveTvEnabled: true
			})
		).toBe(false);

		expect(isDecisionsCoveredByQuickFilters([], 0)).toBe(false);
		expect(isDecisionsCoveredByQuickFilters(['transcode'], 0)).toBe(true);
		expect(isDecisionsCoveredByQuickFilters(['sw_transcode'], 0)).toBe(true);
		expect(isDecisionsCoveredByQuickFilters(['transcode'], 1)).toBe(false);
		expect(isDecisionsCoveredByQuickFilters(['direct_stream', 'transcode'], 0)).toBe(false);
		expect(isDecisionsCoveredByQuickFilters(['hw_transcode'], 0)).toBe(false);
	});
});

describe('PlaybackLogQuickFilters component', () => {
	afterEach(() => {
		cleanup();
	});

	it('renders media, transcode, and window chips respecting music/liveTv capabilities', async () => {
		const onToggleMediaType = vi.fn();
		const onToggleDecision = vi.fn();
		const onToggleRange = vi.fn();
		const onClearFilters = vi.fn();

		render(PlaybackLogQuickFilters, {
			props: {
				mediaTypes: ['movie'],
				onToggleMediaType,
				decisions: ['sw_transcode'],
				onToggleDecision,
				rangePreset: '7d',
				onToggleRange,
				musicEnabled: false,
				liveTvEnabled: true,
				showClear: true,
				onClearFilters
			}
		});

		const moviesBtn = screen.getByRole('button', { name: 'Movies' });
		const episodesBtn = screen.getByRole('button', { name: 'Episodes' });
		const liveTvBtn = screen.getByRole('button', { name: 'Live TV' });
		const transcodesBtn = screen.getByRole('button', { name: 'Transcodes' });
		const swBtn = screen.getByRole('button', { name: 'SW Transcode' });
		const last7dBtn = screen.getByRole('button', { name: 'Last 7d' });
		const last30dBtn = screen.getByRole('button', { name: 'Last 30d' });
		const clearBtn = screen.getByRole('button', { name: 'Clear filters' });

		expect(screen.queryByRole('button', { name: 'Music' })).toBeNull();
		expect(moviesBtn.getAttribute('aria-pressed')).toBe('true');
		expect(episodesBtn.getAttribute('aria-pressed')).toBe('false');
		expect(liveTvBtn.getAttribute('aria-pressed')).toBe('false');
		expect(transcodesBtn.getAttribute('aria-pressed')).toBe('false');
		expect(swBtn.getAttribute('aria-pressed')).toBe('true');
		expect(last7dBtn.getAttribute('aria-pressed')).toBe('true');
		expect(last30dBtn.getAttribute('aria-pressed')).toBe('false');

		// 44px mobile touch targets on all quick chips
		expect(moviesBtn.className).toContain('h-11');
		expect(swBtn.className).toContain('h-11');
		expect(last7dBtn.className).toContain('h-11');

		await fireEvent.click(episodesBtn);
		expect(onToggleMediaType).toHaveBeenCalledWith('episode');

		await fireEvent.click(transcodesBtn);
		expect(onToggleDecision).toHaveBeenCalledWith('transcode');

		await fireEvent.click(last30dBtn);
		expect(onToggleRange).toHaveBeenCalledWith('30d');

		await fireEvent.click(clearBtn);
		expect(onClearFilters).toHaveBeenCalledOnce();
	});

	it('shows Music chip when musicEnabled is true and omits Clear filters when showClear is false', () => {
		render(PlaybackLogQuickFilters, {
			props: {
				mediaTypes: [],
				onToggleMediaType: vi.fn(),
				decisions: [],
				onToggleDecision: vi.fn(),
				rangePreset: 'all',
				onToggleRange: vi.fn(),
				musicEnabled: true,
				liveTvEnabled: false,
				showClear: false
			}
		});

		expect(screen.getByRole('button', { name: 'Music' }).getAttribute('aria-pressed')).toBe('false');
		expect(screen.queryByRole('button', { name: 'Live TV' })).toBeNull();
		expect(screen.queryByRole('button', { name: 'Clear filters' })).toBeNull();
	});
});
