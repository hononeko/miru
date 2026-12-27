import { cleanup, fireEvent, render, screen } from '@testing-library/svelte';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
import PlayRow, { type PlayRowPlay } from './PlayRow.svelte';

const play: PlayRowPlay = {
	id: 'h-1',
	serverId: 'srv-1',
	serverType: 'plex',
	serverName: 'Home Plex',
	ratingKey: '201',
	mediaType: 'episode',
	title: 'Good News About Hell',
	grandparentTitle: 'Severance',
	parentIndex: 1,
	mediaIndex: 1,
	watchedDurationSec: 3_300,
	completionPercent: 97,
	isWatched: true,
	streamDecision: 'direct_stream',
	hwTranscode: false,
	playerName: 'Apple TV 4K',
	stoppedAtMs: new Date(2026, 10, 22, 21, 5, 0).getTime(),
	userId: 'u-1',
	username: 'alex',
	displayName: 'Alex'
};

describe('PlayRow', () => {
	afterEach(() => cleanup());

	it('shows what was watched, by whom and on what, how it was delivered, for how long, when, and how much', () => {
		render(PlayRow, { props: { play } });

		const row = screen.getByTestId('play-row');
		expect(screen.getByRole('button', { name: 'Severance' })).toBeTruthy();
		expect(row.textContent).toContain('Alex');
		expect(row.textContent).toContain('Apple TV 4K');
		expect(row.textContent).toContain('Direct Stream');
		expect(row.textContent).toContain('97%');
		expect(row.querySelector('time')?.getAttribute('datetime')).toBe(new Date(play.stoppedAtMs).toISOString());
		expect(screen.queryByRole('button', { name: /Details/ })).toBeNull();
	});

	it('leaves out the user where every play is theirs, and sits as a row inside a card', () => {
		render(PlayRow, { props: { play, showUser: false, inset: true } });

		const row = screen.getByTestId('play-row');
		expect(row.tagName).toBe('DIV');
		expect(row.textContent).not.toContain('Alex');
		expect(row.className).toContain('bg-elevated');
		expect(row.className).not.toContain('border-border');
	});

	it('offers the play’s details with a quiet ghost affordance and concise title-scoped label when it can open them', async () => {
		const onopen = vi.fn();
		render(PlayRow, { props: { play, onopen } });

		const detailsBtn = screen.getByRole('button', { name: 'Details for Severance' });
		expect(detailsBtn.className).toContain('text-fg-muted');
		expect(detailsBtn.className).not.toContain('border-border');
		expect(detailsBtn.className).not.toContain('bg-elevated/70');
		await fireEvent.click(detailsBtn);
		expect(onopen).toHaveBeenCalledOnce();
	});

	it('renders a clickable non-tab-stop poster when showPoster is true and omits it by default', async () => {
		const openSpy = vi.spyOn(mediaDetailsModal, 'open').mockResolvedValue(undefined);
		const { container, rerender } = render(PlayRow, {
			props: { play: { ...play, thumbUrl: '/api/v1/media/201/thumb' } }
		});
		expect(screen.queryByTestId('play-row-poster-button')).toBeNull();
		expect(container.querySelector('img')).toBeNull();

		rerender({
			play: { ...play, thumbUrl: '/api/v1/media/201/thumb' },
			showPoster: true
		});
		const posterBtn = screen.getByTestId('play-row-poster-button');
		expect(posterBtn.getAttribute('tabindex')).toBe('-1');
		expect(posterBtn.getAttribute('aria-hidden')).toBe('true');
		const img = container.querySelector('img');
		expect(img?.getAttribute('src')).toBe('/api/v1/media/201/thumb?serverId=srv-1&w=160');
		expect(img?.getAttribute('loading')).toBe('lazy');
		expect(img?.getAttribute('decoding')).toBe('async');
		expect(img?.getAttribute('fetchpriority')).toBeNull();
		expect(img?.getAttribute('width')).toBe('56');
		expect(img?.getAttribute('height')).toBe('84');
		expect(img?.getAttribute('sizes')).toBe('(min-width: 640px) 56px, 52px');
		expect(img?.getAttribute('srcset')).toContain('w=160 160w');
		expect(img?.getAttribute('srcset')).toContain('w=320 320w');
		await fireEvent.click(posterBtn);
		expect(openSpy).toHaveBeenCalledWith('201', expect.objectContaining({ serverId: 'srv-1' }));

		// Compact icon fallback when thumbUrl is absent (56px thumbnail avoids clipped display text)
		rerender({
			play: { ...play, thumbUrl: null },
			showPoster: true
		});
		expect(container.querySelector('img')).toBeNull();
		expect(
			screen.getByTestId('play-row-poster-button').querySelector('[data-compact-poster-fallback]')
		).toBeTruthy();
		vi.restoreAllMocks();
	});

	it('always renders an accessible article with concise title and poster triggers instead of a whole-card button', async () => {
		const openSpy = vi.spyOn(mediaDetailsModal, 'open').mockResolvedValue(undefined);
		const onopen = vi.fn();
		render(PlayRow, {
			props: {
				play: { ...play, thumbUrl: '/api/v1/media/201/thumb' },
				showPoster: true,
				clickableCard: true,
				onopen
			}
		});

		const row = screen.getByTestId('play-row');
		expect(row.tagName).toBe('DIV');
		await fireEvent.click(screen.getByRole('button', { name: 'Severance' }));
		expect(openSpy).toHaveBeenCalledWith('201', expect.objectContaining({ serverId: 'srv-1' }));
		await fireEvent.click(screen.getByRole('button', { name: 'Details for Severance' }));
		expect(onopen).toHaveBeenCalledOnce();
		vi.restoreAllMocks();
	});

	it('renders music tracks with Artist · Album metadata and Audio Transcode badge instead of SW Transcode', async () => {
		const openSpy = vi.spyOn(mediaDetailsModal, 'open').mockResolvedValue(undefined);
		const trackPlay: PlayRowPlay = {
			...play,
			id: 'h-trk',
			ratingKey: 'trk-301',
			mediaType: 'track',
			title: 'Feather',
			parentTitle: 'Modal Soul',
			grandparentTitle: 'Nujabes',
			parentIndex: null,
			mediaIndex: null,
			watchedDurationSec: 175,
			completionPercent: 100,
			streamDecision: 'transcode',
			videoDecision: null,
			audioDecision: 'transcode',
			hwTranscode: false,
			playerName: 'iPhone',
			playerProduct: 'Plexamp'
		};

		render(PlayRow, { props: { play: trackPlay } });
		const row = screen.getByTestId('play-row');
		expect(screen.getByRole('button', { name: 'Feather' })).toBeTruthy();
		expect(row.textContent).toContain('Nujabes · Modal Soul');
		expect(row.textContent).toContain('Audio Transcode');
		expect(row.textContent).not.toContain('SW Transcode');

		await fireEvent.click(screen.getByRole('button', { name: 'Feather' }));
		expect(openSpy).toHaveBeenCalledWith('trk-301', expect.objectContaining({ serverId: 'srv-1' }));
		vi.restoreAllMocks();
	});

	it('separates long episode subtitles from shrink-0 viewer attribution so viewer names never clip off', () => {
		const longEpisodePlay: PlayRowPlay = {
			...play,
			title: 'Sport Coupes Shootout - 911 vs. 6 Series vs. XKR Extended Director Cut',
			displayName: 'Diana',
			playerName: 'Living Room Apple TV 4K'
		};
		render(PlayRow, { props: { play: longEpisodePlay, clickableCard: true, showPoster: true } });

		const userEl = screen.getByTestId('play-row-user');
		expect(userEl.textContent).toBe('Diana');
		expect(userEl.className).toContain('shrink-0');
		expect(userEl.parentElement?.textContent).not.toContain('Sport Coupes Shootout');
		expect(userEl.parentElement?.textContent).toContain('Living Room Apple TV 4K');
	});

	it('opens Play Details when tapping the non-link card body without double-firing on title/Details buttons, and highlights jump matches (F12, F24)', async () => {
		const openMediaSpy = vi.spyOn(mediaDetailsModal, 'open').mockResolvedValue(undefined);
		const onopen = vi.fn();
		render(PlayRow, { props: { play, onopen, highlighted: true } });

		const row = screen.getByTestId('play-row');
		expect(row.getAttribute('data-jump-match')).toBe('true');

		// Clicking non-button body text opens Play Details
		await fireEvent.click(screen.getByText(/Good News About Hell/));
		expect(onopen).toHaveBeenCalledTimes(1);

		// Clicking the title button opens Media Details without calling onopen again
		await fireEvent.click(screen.getByRole('button', { name: 'Severance' }));
		expect(openMediaSpy).toHaveBeenCalledOnce();
		expect(onopen).toHaveBeenCalledTimes(1);

		// Clicking the explicit Details button calls onopen once (no double fire from outer div)
		await fireEvent.click(screen.getByRole('button', { name: 'Details for Severance' }));
		expect(onopen).toHaveBeenCalledTimes(2);
		vi.restoreAllMocks();
	});

	it('renders Live TV instead of 0% for live_tv plays, omits redundant server type prefix, and omits Media Details button when supportsMediaDetails is false', () => {
		const liveTvPlay: PlayRowPlay = {
			...play,
			id: 'h-live-1',
			serverId: 'srv-disp',
			serverType: 'dispatcharr',
			serverName: 'Mock Dispatcharr',
			username: 'Infuse',
			displayName: 'Infuse',
			userAnonymous: true,
			playerName: 'Infuse (192.168.1.88)',
			ratingKey: 'channel:espn',
			mediaType: 'live_tv',
			title: 'SportsCenter',
			grandparentTitle: 'ESPN HD',
			completionPercent: 0,
			isWatched: true
		};

		render(PlayRow, { props: { play: liveTvPlay, showPoster: true, showServer: true } });

		const row = screen.getByTestId('play-row');
		expect(row.textContent).toContain('ESPN HD');
		expect(row.textContent).toContain('SportsCenter');
		expect(row.textContent).toContain('Live TV');
		expect(row.textContent).not.toContain('0%');
		expect(row.textContent).toContain('Mock Dispatcharr');
		expect(row.textContent).not.toContain('DISPATCHARR · Mock Dispatcharr');
		expect(screen.queryByTestId('play-row-user')).toBeNull();
		expect(row.textContent).toContain('Infuse (192.168.1.88)');
		expect(screen.queryByRole('button', { name: /ESPN HD/ })).toBeNull();
	});
});
