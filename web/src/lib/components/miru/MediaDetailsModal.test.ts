import { cleanup, fireEvent, render, screen } from '@testing-library/svelte';
import { tick } from 'svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { MediaDetailsResponse } from '$api/types';
import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
import { preferencesStore } from '$stores/preferences.svelte';
import MediaDetailsModal from './MediaDetailsModal.svelte';

function makeDetails(overrides: Partial<MediaDetailsResponse> = {}): MediaDetailsResponse {
	return {
		ratingKey: '54321',
		mediaType: 'episode',
		title: 'Ozymandias',
		genres: ['Drama'],
		directors: [],
		thumbUrl: '/api/v1/media/54321/thumb',
		artUrl: '/api/v1/media/54000/art',
		season: {
			ratingKey: '54300',
			title: 'Season 5',
			thumbUrl: '/api/v1/media/54300/thumb'
		},
		series: {
			ratingKey: '54000',
			title: 'Breaking Bad',
			genres: ['Drama'],
			thumbUrl: '/api/v1/media/54000/thumb'
		},
		playSummary: {
			totalPlays: 2,
			uniqueUsers: 1,
			averageCompletionPercent: 0.4,
			directPlay: 2,
			directStream: 0,
			transcode: 0,
			totalWatchDurationSec: 30
		},
		removedFromServer: false,
		...overrides
	};
}

describe('MediaDetailsModal', () => {
	beforeEach(() => {
		if (!HTMLDialogElement.prototype.showModal) {
			HTMLDialogElement.prototype.showModal = function showModal() {
				this.setAttribute('open', '');
			};
		}
		if (!HTMLDialogElement.prototype.close) {
			HTMLDialogElement.prototype.close = function close() {
				this.removeAttribute('open');
			};
		}
		mediaDetailsModal.close();
		mediaDetailsModal.data = null;
	});

	afterEach(() => {
		mediaDetailsModal.close();
		mediaDetailsModal.data = null;
		cleanup();
	});

	it('offers a stable full-height loading skeleton and Close button so users can dismiss slow requests without height jump', async () => {
		mediaDetailsModal.isOpen = true;
		mediaDetailsModal.loading = true;
		mediaDetailsModal.error = null;
		mediaDetailsModal.data = null;

		const closeSpy = vi.spyOn(mediaDetailsModal, 'close');
		const { container } = render(MediaDetailsModal);

		const dialog = container.querySelector('dialog.media-details-dialog');
		expect(dialog?.className).toContain('h-[90dvh]');
		const closeBtn = screen.getByRole('button', { name: 'Close' });
		expect(closeBtn).toBeTruthy();
		await fireEvent.click(closeBtn);
		expect(closeSpy).toHaveBeenCalledTimes(1);
		closeSpy.mockRestore();
	});

	it('falls back through art -> item thumb -> season thumb -> series thumb and formats sub-1% average completion as "<1%"', async () => {
		mediaDetailsModal.isOpen = true;
		mediaDetailsModal.loading = false;
		mediaDetailsModal.error = null;
		mediaDetailsModal.data = makeDetails();

		const { container } = render(MediaDetailsModal);

		expect(screen.getByText('<1% avg completion')).toBeTruthy();

		const backdrop = () => container.querySelector<HTMLImageElement>('img[aria-hidden="true"]');
		expect(backdrop()?.getAttribute('src')).toBe('/api/v1/media/54000/art?w=960');

		await fireEvent.error(backdrop()!);
		expect(backdrop()?.getAttribute('src')).toBe('/api/v1/media/54321/thumb?w=960');

		await fireEvent.error(backdrop()!);
		expect(backdrop()?.getAttribute('src')).toBe('/api/v1/media/54300/thumb?w=960');

		await fireEvent.error(backdrop()!);
		expect(backdrop()?.getAttribute('src')).toBe('/api/v1/media/54000/thumb?w=960');
	});

	it('uses unified stream decision labels without Remux or raw decision enums', () => {
		mediaDetailsModal.isOpen = true;
		mediaDetailsModal.loading = false;
		mediaDetailsModal.error = null;
		mediaDetailsModal.data = makeDetails({
			playSummary: {
				totalPlays: 6,
				uniqueUsers: 2,
				averageCompletionPercent: 85,
				directPlay: 3,
				directStream: 2,
				transcode: 1,
				totalWatchDurationSec: 9_000
			}
		});

		const { container } = render(MediaDetailsModal);
		expect(screen.getByText('3 Direct Play')).toBeTruthy();
		expect(screen.getByText('2 Direct Stream')).toBeTruthy();
		expect(screen.getByText('1 Transcode')).toBeTruthy();
		expect(container.textContent).not.toContain('Remux');
		expect(container.textContent).not.toMatch(/\b(direct_play|direct_stream|transcode)\b/);
	});

	it('renders an Open in Plex / Jellyfin / fallback external link only for valid http(s) URLs', () => {
		mediaDetailsModal.isOpen = true;
		mediaDetailsModal.loading = false;
		mediaDetailsModal.error = null;
		mediaDetailsModal.data = makeDetails({
			serverType: 'plex',
			externalUrl: 'https://app.plex.tv/desktop/#!/server/mach-1/details?key=%2Flibrary%2Fmetadata%2F54321'
		});

		render(MediaDetailsModal);
		const plexLink = screen.getByRole('link', { name: 'Open in Plex' });
		expect(plexLink.getAttribute('href')).toBe(
			'https://app.plex.tv/desktop/#!/server/mach-1/details?key=%2Flibrary%2Fmetadata%2F54321'
		);
		expect(plexLink.getAttribute('target')).toBe('_blank');
		expect(plexLink.getAttribute('rel')).toBe('noopener noreferrer');

		cleanup();
		mediaDetailsModal.data = makeDetails({
			serverType: 'jellyfin',
			externalUrl: 'https://media.example.com/jellyfin/web/#/details?id=54321&serverId=jf-1'
		});
		render(MediaDetailsModal);
		const jfLink = screen.getByRole('link', { name: 'Open in Jellyfin' });
		expect(jfLink.getAttribute('href')).toBe(
			'https://media.example.com/jellyfin/web/#/details?id=54321&serverId=jf-1'
		);
		expect(jfLink.getAttribute('target')).toBe('_blank');
		expect(jfLink.getAttribute('rel')).toBe('noopener noreferrer');

		cleanup();
		mediaDetailsModal.data = makeDetails({
			serverType: undefined,
			externalUrl: 'https://media.example.com/item/54321'
		});
		render(MediaDetailsModal);
		expect(screen.getByRole('link', { name: 'Open on server' })).toBeTruthy();

		for (const unsafeUrl of [null, undefined, '', 'javascript:alert(1)', 'ftp://media.example.com', 'https://user:pass@media.example.com']) {
			cleanup();
			mediaDetailsModal.data = makeDetails({
				serverType: 'plex',
				externalUrl: unsafeUrl
			});
			render(MediaDetailsModal);
			expect(screen.queryByRole('link', { name: /Open in|Open on server/ })).toBeNull();
		}
	});

	it('provides a top-right close icon button in hero state, uses h2 for modal title, and title-cases mediaType', async () => {
		mediaDetailsModal.isOpen = true;
		mediaDetailsModal.loading = false;
		mediaDetailsModal.error = null;
		mediaDetailsModal.data = makeDetails({ mediaType: 'episode' });

		const closeSpy = vi.spyOn(mediaDetailsModal, 'close');
		render(MediaDetailsModal);

		expect(screen.getByRole('heading', { level: 2, name: 'Ozymandias' })).toBeTruthy();
		expect(screen.getByText('Episode')).toBeTruthy();

		const closeIconBtn = screen.getByRole('button', { name: 'Close media details' });
		await fireEvent.click(closeIconBtn);
		expect(closeSpy).toHaveBeenCalledTimes(1);
		closeSpy.mockRestore();
	});

	it('renders calm archived banner and recorded stats without artwork, synopsis, external link, or Retry when removedFromServer is true', () => {
		mediaDetailsModal.isOpen = true;
		mediaDetailsModal.loading = false;
		mediaDetailsModal.error = null;
		mediaDetailsModal.data = makeDetails({
			ratingKey: 'del-ep-1',
			mediaType: 'episode',
			title: 'Lost Pilot',
			grandparentTitle: 'Archived Show',
			parentTitle: 'Season 1',
			parentIndex: 1,
			mediaIndex: 1,
			serverId: 'srv-1',
			serverName: 'Main Plex',
			serverType: 'plex',
			librarySectionTitle: 'TV Shows',
			thumbUrl: null,
			artUrl: null,
			externalUrl: 'https://app.plex.tv/desktop/#!/server/mach-1/details?key=%2Flibrary%2Fmetadata%2Fdel-ep-1',
			summary: null,
			technical: null,
			series: null,
			season: null,
			removedFromServer: true,
			playSummary: {
				totalPlays: 4,
				uniqueUsers: 2,
				averageCompletionPercent: 95,
				directPlay: 3,
				directStream: 1,
				transcode: 0,
				totalWatchDurationSec: 7200
			}
		});

		const { container } = render(MediaDetailsModal);

		expect(screen.getByTestId('media-details-archived-banner')).toBeTruthy();
		expect(screen.getByText(/no longer in Main Plex's library/i)).toBeTruthy();
		expect(screen.getByText('Miru Play Summary')).toBeTruthy();
		expect(screen.getByText('3 Direct Play')).toBeTruthy();
		expect(screen.queryByText('Synopsis')).toBeNull();
		expect(screen.queryByText('Technical Specs')).toBeNull();
		expect(screen.queryByRole('link', { name: /Open in|Open on server/ })).toBeNull();
		expect(screen.queryByRole('button', { name: 'Retry' })).toBeNull();
		expect(container.querySelector('img')).toBeNull();

		const historyLink = screen.getByRole('link', { name: /Filter in History/i });
		expect(historyLink.getAttribute('href')).toContain('q=Archived+Show');
	});

	it('shows Retry button in modal error view for transient failures and hides it for non-retryable errors', () => {
		mediaDetailsModal.isOpen = true;
		mediaDetailsModal.loading = false;
		mediaDetailsModal.ratingKey = '54321';
		mediaDetailsModal.error = 'Plex server is temporarily unreachable';
		mediaDetailsModal.errorRetryable = true;
		mediaDetailsModal.data = null;

		render(MediaDetailsModal);
		expect(screen.getByText('Unable to load media details')).toBeTruthy();
		expect(screen.getByText('Plex server is temporarily unreachable')).toBeTruthy();
		expect(screen.getByRole('button', { name: 'Retry' })).toBeTruthy();

		cleanup();
		mediaDetailsModal.error = "Access to media '1003' is forbidden";
		mediaDetailsModal.errorRetryable = false;
		render(MediaDetailsModal);
		expect(screen.getByText("Access to media '1003' is forbidden")).toBeTruthy();
		expect(screen.queryByRole('button', { name: 'Retry' })).toBeNull();
		expect(screen.getByRole('button', { name: 'Close' })).toBeTruthy();
	});

	it('renders the hero poster eagerly and fades in uncached backdrop images on load', async () => {
		mediaDetailsModal.isOpen = true;
		mediaDetailsModal.loading = false;
		mediaDetailsModal.error = null;
		mediaDetailsModal.data = makeDetails({ artUrl: '/api/v1/media/fresh-art/art' });

		const { container } = render(MediaDetailsModal);

		const poster = screen.getByRole('img', { name: 'Ozymandias' });
		expect(poster.getAttribute('loading')).toBe('eager');
		expect(poster.getAttribute('decoding')).toBe('async');

		const backdrop = container.querySelector<HTMLImageElement>('img[aria-hidden="true"]')!;
		expect(backdrop.className).toContain('opacity-0');
		await fireEvent.load(backdrop);
		expect(backdrop.className).toContain('opacity-25');
	});

	it('does not reset failed backdrop fallback or scroll position when same-item data revalidates', async () => {
		mediaDetailsModal.isOpen = true;
		mediaDetailsModal.loading = false;
		mediaDetailsModal.error = null;
		mediaDetailsModal.data = makeDetails();

		const { container } = render(MediaDetailsModal);
		const backdrop = () => container.querySelector<HTMLImageElement>('img[aria-hidden="true"]');
		expect(backdrop()?.getAttribute('src')).toBe('/api/v1/media/54000/art?w=960');

		// Primary art fails -> falls back to episode thumb
		await fireEvent.error(backdrop()!);
		expect(backdrop()?.getAttribute('src')).toBe('/api/v1/media/54321/thumb?w=960');

		const body = container.querySelector<HTMLDivElement>('[data-modal-body]')!;
		body.scrollTop = 180;

		// Same-item SWR update (e.g. play count changed) must not reset fallback art or scrollTop
		mediaDetailsModal.data = makeDetails({
			playSummary: {
				totalPlays: 3,
				uniqueUsers: 1,
				averageCompletionPercent: 100,
				directPlay: 3,
				directStream: 0,
				transcode: 0,
				totalWatchDurationSec: 90
			}
		});
		await tick();

		expect(backdrop()?.getAttribute('src')).toBe('/api/v1/media/54321/thumb?w=960');
		expect(body.scrollTop).toBe(180);
	});

	it('focuses the dialog container (tabindex="-1") on open instead of preselecting the close button', async () => {
		mediaDetailsModal.isOpen = false;
		mediaDetailsModal.loading = false;
		mediaDetailsModal.error = null;
		mediaDetailsModal.data = makeDetails();

		const { container } = render(MediaDetailsModal);
		const dialog = container.querySelector<HTMLDialogElement>('dialog.media-details-dialog')!;
		expect(dialog.getAttribute('tabindex')).toBe('-1');

		mediaDetailsModal.isOpen = true;
		await tick();

		expect(document.activeElement).toBe(dialog);
		expect(document.activeElement).not.toBe(screen.getByRole('button', { name: 'Close media details' }));
	});

	it('collapses long subtitle lists behind a toggle and resets expansion when switching items', async () => {
		mediaDetailsModal.isOpen = true;
		mediaDetailsModal.loading = false;
		mediaDetailsModal.error = null;
		mediaDetailsModal.data = makeDetails({
			ratingKey: 'movie-subs-1',
			mediaType: 'movie',
			title: 'Dune: Part Two',
			series: null,
			season: null,
			technical: {
				videoResolution: '4k',
				videoCodec: 'hevc',
				audioCodec: 'truehd',
				audioChannels: 8,
				container: 'mkv',
				bitrateKbps: 64200,
				fileSizeBytes: 79_800_000_000,
				subtitleLanguages: ['English', 'French', 'Arabic', 'Spanish', 'Italian', 'Portuguese', 'Dutch', 'Swedish']
			}
		});

		render(MediaDetailsModal);
		expect(screen.getByText('English')).toBeTruthy();
		expect(screen.queryByText('Dutch')).toBeNull();
		const expandBtn = screen.getByRole('button', { name: '+2 more' });
		expect(expandBtn.getAttribute('aria-expanded')).toBe('false');

		await fireEvent.click(expandBtn);
		expect(screen.getByText('Dutch')).toBeTruthy();
		expect(screen.getByText('Swedish')).toBeTruthy();
		expect(screen.getByRole('button', { name: 'Show less' }).getAttribute('aria-expanded')).toBe('true');

		mediaDetailsModal.data = makeDetails({
			ratingKey: 'movie-subs-2',
			mediaType: 'movie',
			title: 'Blade Runner 2049',
			series: null,
			season: null,
			technical: {
				videoResolution: '4k',
				videoCodec: 'hevc',
				subtitleLanguages: ['English', 'French', 'German', 'Spanish', 'Italian', 'Portuguese', 'Japanese']
			}
		});
		await tick();

		expect(screen.queryByText('Japanese')).toBeNull();
		expect(screen.getByRole('button', { name: '+1 more' })).toBeTruthy();
	});

	it('omits zero-count stream decision tags and respects user dateFormat for movie release dates', () => {
		const previousDateFormat = preferencesStore.prefs.dateFormat;
		preferencesStore.prefs = { ...preferencesStore.prefs, dateFormat: 'mdy' };
		try {
			mediaDetailsModal.isOpen = true;
			mediaDetailsModal.loading = false;
			mediaDetailsModal.error = null;
			mediaDetailsModal.data = makeDetails({
				mediaType: 'movie',
				title: 'Spirited Away',
				originallyAvailableAt: '2001-07-20',
				series: null,
				season: null,
				playSummary: {
					totalPlays: 4,
					uniqueUsers: 2,
					averageCompletionPercent: 100,
					directPlay: 4,
					directStream: 0,
					transcode: 0,
					totalWatchDurationSec: 30_000
				}
			});

			render(MediaDetailsModal);
			expect(screen.getByText('4 Direct Play')).toBeTruthy();
			expect(screen.queryByText(/Direct Stream/)).toBeNull();
			expect(screen.queryByText(/Transcode/)).toBeNull();
			expect(screen.getByText('Jul 20, 2001')).toBeTruthy();
		} finally {
			preferencesStore.prefs = { ...preferencesStore.prefs, dateFormat: previousDateFormat };
		}
	});

	it('uses music-aware labels (Artist, Listen Time, Last played) and omits empty Video specs for tracks', () => {
		mediaDetailsModal.isOpen = true;
		mediaDetailsModal.loading = false;
		mediaDetailsModal.error = null;
		mediaDetailsModal.data = makeDetails({
			ratingKey: 'trk-1',
			mediaType: 'track',
			title: 'Feather',
			grandparentTitle: 'Nujabes',
			parentTitle: 'Modal Soul',
			year: 2005,
			durationMs: 180_000,
			genres: ['Hip-Hop'],
			directors: [],
			series: null,
			season: null,
			technical: {
				audioCodec: 'flac',
				audioChannels: 2,
				container: 'flac',
				bitrateKbps: 960,
				subtitleLanguages: []
			},
			playSummary: {
				totalPlays: 5,
				uniqueUsers: 2,
				averageCompletionPercent: 100,
				directPlay: 4,
				directStream: 0,
				transcode: 1,
				totalWatchDurationSec: 900,
				lastWatchedAtMs: 1_700_000_000_000
			},
			summary: null
		});

		const { container } = render(MediaDetailsModal);
		expect(screen.getByText('Nujabes · Modal Soul · 2005 · 3:00')).toBeTruthy();
		expect(screen.getByText('Artist')).toBeTruthy();
		expect(screen.queryByText('Director')).toBeNull();
		expect(screen.queryByText('Video')).toBeNull();
		expect(screen.getByText('Listen Time')).toBeTruthy();
		expect(screen.getByText('Last played')).toBeTruthy();
		expect(screen.getByText('1 Audio Transcode')).toBeTruthy();
		expect(screen.queryByText('Synopsis')).toBeNull();
		expect(screen.getByRole('link', { name: /Filter in History/i }).getAttribute('href')).toBe('/history?q=Feather');
		expect(screen.queryByText('Watch Time')).toBeNull();
		expect(container.textContent).not.toContain('Last watched');
	});
});
