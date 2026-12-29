import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';
import { tick } from 'svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { MediaDetailsResponse, MediaRecentPlayDto } from '$api/types';
import { authStore } from '$stores/auth.svelte';
import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
import { preferencesStore } from '$stores/preferences.svelte';
import { serversStore } from '$stores/servers.svelte';
import MediaDetailsModal from './MediaDetailsModal.svelte';

function makeRecentPlay(overrides: Partial<MediaRecentPlayDto> = {}): MediaRecentPlayDto {
	return {
		id: 'play-1',
		userId: 'u-alice',
		username: 'alice',
		displayName: 'Alice',
		userDeactivated: false,
		ratingKey: '54321',
		mediaType: 'episode',
		title: 'Ozymandias',
		parentIndex: 5,
		mediaIndex: 14,
		durationMs: 2_820_000,
		viewOffsetMs: 2_679_000,
		watchedDurationSec: 2700,
		pausedDurationSec: 120,
		completionPercent: 95.0,
		isWatched: true,
		startedAtMs: 1_700_000_000_000,
		stoppedAtMs: 1_700_002_820_000,
		streamTech: {
			streamDecision: 'transcode',
			videoDecision: 'transcode',
			audioDecision: 'copy',
			hwTranscode: true,
			videoCodec: 'hevc',
			audioCodec: 'eac3',
			videoResolution: '1080p',
			bandwidthKbps: 12000,
			transcodeVideoCodec: 'h264',
			transcodeAudioCodec: null,
			container: 'mkv',
			transcodeContainer: 'mp4',
			subtitleDecision: 'burn'
		},
		player: {
			playerName: 'Living Room Apple TV',
			playerPlatform: 'tvOS',
			playerProduct: 'Plex for Apple TV',
			playerMachineId: 'atv-1',
			ipAddress: '192.168.1.42',
			location: 'lan'
		},
		...overrides
	};
}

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
		recentPlays: [],
		removedFromServer: false,
		...overrides
	};
}

describe('MediaDetailsModal', () => {
	beforeEach(() => {
		mediaDetailsModal.close();
		mediaDetailsModal.data = null;
	});

	afterEach(() => {
		authStore.principal = null;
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
		render(MediaDetailsModal);

		const dialog = screen.getByRole('dialog');
		expect(dialog.className).toContain('media-details-dialog');
		expect(dialog.className).toContain('h-[90dvh]');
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

		render(MediaDetailsModal);

		expect(screen.getByText('<1%').parentElement?.textContent).toContain('<1% avg completion');

		const dialog = screen.getByRole('dialog');
		const backdrop = () => dialog.querySelector<HTMLImageElement>('img[aria-hidden="true"]');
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

		render(MediaDetailsModal);
		const dialog = screen.getByRole('dialog');
		expect(screen.getByText('3 Direct Play')).toBeTruthy();
		expect(screen.getByText('2 Direct Stream')).toBeTruthy();
		expect(screen.getByText('1 Transcode')).toBeTruthy();
		expect(dialog.textContent).not.toContain('Remux');
		expect(dialog.textContent).not.toMatch(/\b(direct_play|direct_stream|transcode)\b/);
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
		const plexLink = screen.getByRole('link', { name: /Open in Plex/i });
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
		const jfLink = screen.getByRole('link', { name: /Open in Jellyfin/i });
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
		expect(screen.getByRole('link', { name: /Open on server/i })).toBeTruthy();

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

	it('omits the redundant header close icon button when footer Close is present, uses h2 for modal title, and title-cases mediaType', async () => {
		mediaDetailsModal.isOpen = true;
		mediaDetailsModal.loading = false;
		mediaDetailsModal.error = null;
		mediaDetailsModal.data = makeDetails({ mediaType: 'episode' });

		const closeSpy = vi.spyOn(mediaDetailsModal, 'close');
		render(MediaDetailsModal);

		expect(screen.getByRole('heading', { level: 2, name: 'Ozymandias' })).toBeTruthy();
		expect(screen.getByText('Episode')).toBeTruthy();
		expect(screen.queryByRole('button', { name: 'Close media details' })).toBeNull();

		const closeBtn = screen.getByRole('button', { name: 'Close' });
		await fireEvent.click(closeBtn);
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

		render(MediaDetailsModal);
		const dialog = screen.getByRole('dialog');

		expect(screen.getByTestId('media-details-archived-banner')).toBeTruthy();
		expect(screen.getByText(/no longer in Main Plex's library/i)).toBeTruthy();
		expect(screen.getByText('Miru Play Summary')).toBeTruthy();
		expect(screen.getByText('3 Direct Play')).toBeTruthy();
		expect(screen.queryByText('Synopsis')).toBeNull();
		expect(screen.queryByText('Technical Specs')).toBeNull();
		expect(screen.queryByRole('link', { name: /Open in|Open on server/ })).toBeNull();
		expect(screen.queryByRole('button', { name: 'Retry' })).toBeNull();
		expect(dialog.querySelector('img')).toBeNull();

		const historyLink = screen.getByRole('link', { name: /Filter series in History/i });
		expect(historyLink.getAttribute('href')).toContain('q=Archived+Show');
	});

	it('shows Retry button in modal error view for transient failures and hides it for non-retryable errors', () => {
		mediaDetailsModal.isOpen = true;
		mediaDetailsModal.loading = false;
		mediaDetailsModal.ratingKey = '54321';
		mediaDetailsModal.error = 'Plex server is temporarily unreachable';
		mediaDetailsModal.errorRetryable = true;
		mediaDetailsModal.errorStatus = 503;
		mediaDetailsModal.errorCanViewRecordedStats = true;
		mediaDetailsModal.data = null;

		render(MediaDetailsModal);
		expect(screen.getByRole('alert')).toBeTruthy();
		expect(screen.getByRole('heading', { name: 'Media server unreachable' })).toBeTruthy();
		expect(screen.getByText('Plex server is temporarily unreachable')).toBeTruthy();
		expect(screen.getByRole('button', { name: 'Retry' })).toBeTruthy();
		expect(screen.getByRole('button', { name: /View Recorded Stats/i })).toBeTruthy();

		cleanup();
		mediaDetailsModal.error = "Access to media '1003' is forbidden";
		mediaDetailsModal.errorRetryable = false;
		mediaDetailsModal.errorStatus = 403;
		mediaDetailsModal.errorCanViewRecordedStats = false;
		render(MediaDetailsModal);
		expect(screen.getByRole('heading', { name: 'Library access restricted' })).toBeTruthy();
		expect(screen.getByText("Access to media '1003' is forbidden")).toBeTruthy();
		expect(screen.queryByRole('button', { name: 'Retry' })).toBeNull();
		expect(screen.queryByRole('button', { name: /View Recorded Stats/i })).toBeNull();
		expect(screen.getByRole('button', { name: 'Close' })).toBeTruthy();
	});

	it('renders the hero poster eagerly and fades in uncached backdrop images on load', async () => {
		mediaDetailsModal.isOpen = true;
		mediaDetailsModal.loading = false;
		mediaDetailsModal.error = null;
		mediaDetailsModal.data = makeDetails({ artUrl: '/api/v1/media/fresh-art/art' });

		render(MediaDetailsModal);
		const dialog = screen.getByRole('dialog');

		const poster = screen.getByRole('img', { name: 'Ozymandias' });
		expect(poster.getAttribute('loading')).toBe('eager');
		expect(poster.getAttribute('fetchpriority')).toBe('high');
		expect(poster.getAttribute('decoding')).toBe('async');
		expect(poster.getAttribute('width')).toBe('102');
		expect(poster.getAttribute('height')).toBe('152');
		expect(poster.getAttribute('sizes')).toBe('(min-width: 640px) 102px, 76px');
		expect(poster.getAttribute('srcset')).toContain('w=160 160w');
		expect(poster.getAttribute('srcset')).toContain('w=320 320w');

		const backdrop = dialog.querySelector<HTMLImageElement>('img[aria-hidden="true"]')!;
		expect(backdrop.getAttribute('loading')).toBe('eager');
		expect(backdrop.getAttribute('fetchpriority')).toBe('high');
		expect(backdrop.getAttribute('width')).toBe('960');
		expect(backdrop.getAttribute('height')).toBe('540');
		expect(backdrop.getAttribute('sizes')).toBe('(min-width: 672px) 672px, 100vw');
		expect(backdrop.getAttribute('srcset')).toBe(
			[
				'/api/v1/media/fresh-art/art?w=640 640w',
				'/api/v1/media/fresh-art/art?w=960 960w',
				'/api/v1/media/fresh-art/art?w=1280 1280w'
			].join(', ')
		);
		expect(backdrop.className).toContain('opacity-0');
		await fireEvent.load(backdrop);
		expect(backdrop.className).toContain('opacity-15');
	});

	it('does not reset failed backdrop fallback or scroll position when same-item data revalidates', async () => {
		mediaDetailsModal.isOpen = true;
		mediaDetailsModal.loading = false;
		mediaDetailsModal.error = null;
		mediaDetailsModal.data = makeDetails();

		render(MediaDetailsModal);
		const dialog = screen.getByRole('dialog');
		const backdrop = () => dialog.querySelector<HTMLImageElement>('img[aria-hidden="true"]');
		expect(backdrop()?.getAttribute('src')).toBe('/api/v1/media/54000/art?w=960');

		// Primary art fails -> falls back to episode thumb
		await fireEvent.error(backdrop()!);
		expect(backdrop()?.getAttribute('src')).toBe('/api/v1/media/54321/thumb?w=960');

		const body = dialog.querySelector<HTMLDivElement>('[data-modal-body]')!;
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

		render(MediaDetailsModal);
		expect(screen.queryByRole('dialog')).toBeNull();

		mediaDetailsModal.isOpen = true;
		await tick();

		const dialog = screen.getByRole('dialog');
		expect(dialog.className).toContain('media-details-dialog');
		expect(dialog.getAttribute('tabindex')).toBe('-1');

		await waitFor(() => {
			expect(document.activeElement).toBe(dialog);
		});
		expect(document.activeElement).not.toBe(screen.getByRole('button', { name: 'Close' }));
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
		const expandBtn = screen.getByRole('button', { name: /\+2 more subtitle languages/i });
		expect(expandBtn.getAttribute('aria-expanded')).toBe('false');
		expect(expandBtn.getAttribute('aria-controls')).toBe('media-details-subtitle-list');

		await fireEvent.click(expandBtn);
		expect(screen.getByText('Dutch')).toBeTruthy();
		expect(screen.getByText('Swedish')).toBeTruthy();
		expect(screen.getByRole('button', { name: /Show less subtitle languages/i }).getAttribute('aria-expanded')).toBe('true');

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
		expect(screen.getByRole('button', { name: /\+1 more subtitle languages/i })).toBeTruthy();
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

		render(MediaDetailsModal);
		const dialog = screen.getByRole('dialog');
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
		expect(dialog.textContent).not.toContain('Last watched');
	});

	it('omits the Recent Plays section when recentPlays is empty', () => {
		mediaDetailsModal.isOpen = true;
		mediaDetailsModal.loading = false;
		mediaDetailsModal.error = null;
		mediaDetailsModal.data = makeDetails({ recentPlays: [] });

		render(MediaDetailsModal);
		expect(screen.queryByTestId('media-details-recent-plays')).toBeNull();
	});

	it('renders expandable Recent Plays for admins with inline technical details and viewer links', async () => {
		authStore.principal = {
			accountId: 'acc-admin',
			username: 'admin',
			role: 'ADMIN',
			authSource: 'SESSION_COOKIE',
			linkedMediaUserIds: []
		};
		mediaDetailsModal.isOpen = true;
		mediaDetailsModal.loading = false;
		mediaDetailsModal.error = null;
		mediaDetailsModal.data = makeDetails({
			mediaType: 'movie',
			ratingKey: 'mov-1',
			title: 'Dune',
			series: null,
			season: null,
			playSummary: {
				totalPlays: 12,
				uniqueUsers: 2,
				averageCompletionPercent: 95,
				directPlay: 10,
				directStream: 0,
				transcode: 2,
				totalWatchDurationSec: 72_000,
				lastWatchedAtMs: 1_700_002_820_000,
				lastWatchedUsername: 'Alice'
			},
			recentPlays: [
				makeRecentPlay({
					id: 'play-active',
					ratingKey: 'mov-1',
					mediaType: 'movie',
					title: 'Dune'
				}),
				makeRecentPlay({
					id: 'play-deactivated',
					userId: 'u-bob',
					username: 'bob',
					displayName: 'Bob',
					userDeactivated: true,
					ratingKey: 'mov-1',
					mediaType: 'movie',
					title: 'Dune',
					streamTech: {
						streamDecision: 'direct_play',
						hwTranscode: false
					}
				})
			]
		});

		const closeSpy = vi.spyOn(mediaDetailsModal, 'close');
		render(MediaDetailsModal);

		const section = screen.getByTestId('media-details-recent-plays');
		expect(section.textContent).toContain('Recent Plays');
		expect(section.textContent).toContain('Latest 2 of 12');
		expect(screen.queryByRole('link', { name: /View all in History/i })).toBeNull();
		const historyLink = screen.getByRole('link', { name: 'Filter in History' });
		expect(historyLink.getAttribute('href')).toBe('/history?q=Dune');

		const rowButtons = Array.from(section.querySelectorAll('li > button[aria-expanded]'));
		expect(rowButtons).toHaveLength(2);
		// WCAG 2.2 AA: no nested interactive elements inside accordion row buttons.
		for (const btn of rowButtons) {
			expect(btn.querySelector('a, button')).toBeNull();
		}
		expect(rowButtons[0].getAttribute('aria-expanded')).toBe('false');
		expect(rowButtons[0].textContent).toContain('Alice');
		expect(rowButtons[0].textContent).toContain('HW Transcode');
		expect(rowButtons[0].textContent).toContain('95%');
		expect(rowButtons[1].textContent).toContain('Bob (deactivated)');

		// Expand first row
		await fireEvent.click(rowButtons[0]);
		expect(rowButtons[0].getAttribute('aria-expanded')).toBe('true');
		const detailPanel = screen.getByTestId('media-recent-play-detail-play-active');
		expect(detailPanel.textContent).toContain('1080P · HEVC → H264 · Transcode');
		expect(detailPanel.textContent).toContain('EAC3 · Direct Stream');
		expect(detailPanel.textContent).toContain('MKV → MP4');
		expect(detailPanel.textContent).toContain('Burn-in');
		expect(detailPanel.textContent).toContain('Enabled');
		expect(detailPanel.textContent).toContain('Living Room Apple TV');
		expect(detailPanel.textContent).toContain('LAN · 192.168.1.42');

		const viewerLink = screen.getByRole('link', { name: /View Alice/i });
		expect(viewerLink.getAttribute('href')).toBe('/users/u-alice');

		// Expanding the deactivated user's row omits the profile link and omits Hardware Accel on Direct Play
		await fireEvent.click(rowButtons[1]);
		await waitFor(() => expect(screen.queryByTestId('media-recent-play-detail-play-active')).toBeNull());
		const deactivatedDetail = screen.getByTestId('media-recent-play-detail-play-deactivated');
		expect(deactivatedDetail.querySelector('a[href^="/users/"]')).toBeNull();
		expect(deactivatedDetail.textContent).not.toContain('Hardware Accel');

		await fireEvent.click(historyLink);
		expect(closeSpy).toHaveBeenCalledWith({ restoreFocus: false });
		closeSpy.mockRestore();
	});

	it('hides viewer names and profile links in Recent Plays for non-admin USER accounts', async () => {
		authStore.principal = {
			accountId: 'acc-user',
			username: 'alice',
			role: 'USER',
			authSource: 'SESSION_COOKIE',
			linkedMediaUserIds: ['u-alice']
		};
		mediaDetailsModal.isOpen = true;
		mediaDetailsModal.loading = false;
		mediaDetailsModal.error = null;
		mediaDetailsModal.data = makeDetails({
			mediaType: 'movie',
			ratingKey: 'mov-1',
			title: 'Dune',
			series: null,
			season: null,
			playSummary: {
				totalPlays: 1,
				uniqueUsers: 1,
				averageCompletionPercent: 95,
				directPlay: 1,
				directStream: 0,
				transcode: 0,
				totalWatchDurationSec: 2700
			},
			recentPlays: [
				makeRecentPlay({
					id: 'play-user',
					userId: 'u-alice',
					displayName: 'Alice Secret Name',
					ratingKey: 'mov-1',
					mediaType: 'movie',
					title: 'Dune'
				})
			]
		});

		render(MediaDetailsModal);
		const section = screen.getByTestId('media-details-recent-plays');
		expect(section.textContent).not.toContain('Alice Secret Name');
		expect(screen.queryByRole('link', { name: /View all in History/i })).toBeNull();

		const rowButton = section.querySelector<HTMLButtonElement>('li > button[aria-expanded]');
		expect(rowButton).toBeTruthy();
		await fireEvent.click(rowButton!);
		const detailPanel = screen.getByTestId('media-recent-play-detail-play-user');
		expect(detailPanel.querySelector('a[href^="/users/"]')).toBeNull();
	});

	it('shows child episode/track labels for container items and resets expanded state on navigation', async () => {
		authStore.principal = {
			accountId: 'acc-admin',
			username: 'admin',
			role: 'ADMIN',
			authSource: 'SESSION_COOKIE',
			linkedMediaUserIds: []
		};
		mediaDetailsModal.isOpen = true;
		mediaDetailsModal.loading = false;
		mediaDetailsModal.error = null;
		mediaDetailsModal.data = makeDetails({
			ratingKey: '54000',
			serverId: 'srv-1',
			mediaType: 'show',
			title: 'Breaking Bad',
			recentPlays: [
				makeRecentPlay({
					id: 'ep-play-1',
					ratingKey: '54321',
					mediaType: 'episode',
					title: 'Ozymandias',
					parentIndex: 5,
					mediaIndex: 14
				})
			]
		});

		const openSpy = vi.spyOn(mediaDetailsModal, 'open').mockResolvedValue();
		render(MediaDetailsModal);

		const section = screen.getByTestId('media-details-recent-plays');
		expect(section.textContent).toContain('S05·E14 · Ozymandias');

		const rowButton = section.querySelector<HTMLButtonElement>('li > button[aria-expanded]');
		await fireEvent.click(rowButton!);
		const viewEpisodeBtn = screen.getByRole('button', { name: /View episode/i });
		await fireEvent.click(viewEpisodeBtn);
		expect(openSpy).toHaveBeenCalledWith('54321', { serverId: 'srv-1' });

		// Simulate navigating to the episode: expanded state must reset
		mediaDetailsModal.data = makeDetails({
			ratingKey: '54321',
			serverId: 'srv-1',
			mediaType: 'episode',
			title: 'Ozymandias',
			recentPlays: [
				makeRecentPlay({
					id: 'ep-play-1',
					ratingKey: '54321',
					mediaType: 'episode',
					title: 'Ozymandias'
				})
			]
		});
		await tick();
		await waitFor(() => expect(screen.queryByTestId('media-recent-play-detail-ep-play-1')).toBeNull());
		openSpy.mockRestore();
	});

	it('renders Open in Seerr footer link and expandable multi-request provenance for admins', async () => {
		authStore.principal = {
			accountId: 'acc-admin',
			username: 'admin',
			role: 'ADMIN',
			authSource: 'SESSION_COOKIE',
			linkedMediaUserIds: []
		};
		mediaDetailsModal.isOpen = true;
		mediaDetailsModal.loading = false;
		mediaDetailsModal.error = null;
		mediaDetailsModal.data = makeDetails({
			ratingKey: '54321',
			serverId: 'srv-1',
			seerr: {
				seerrUrl: 'https://requests.example.com/tv/1396',
				tmdbId: 1396,
				requests: [
					{
						id: 'seerr-int-302',
						requestId: 302,
						is4k: true,
						requestStatus: 'completed',
						mediaStatus: 'available',
						requesterDisplayName: 'Alice',
						miruUserId: 'u-alice',
						miruAccountId: 'acc-alice',
						requesterMatched: true,
						requestedByViewer: false,
						requestedAtMs: Date.UTC(2026, 9, 12, 12, 0, 0),
						availableAtMs: Date.UTC(2026, 9, 12, 14, 0, 0)
					},
					{
						id: 'silo-srv-1-301',
						requestId: 301,
						is4k: false,
						requestStatus: 'approved',
						mediaStatus: 'available',
						requesterDisplayName: 'Guest Bob',
						miruUserId: null,
						miruAccountId: null,
						requesterMatched: false,
						requestedByViewer: false,
						requestedAtMs: Date.UTC(2026, 8, 1, 12, 0, 0),
						availableAtMs: null
					}
				]
			}
		});

		render(MediaDetailsModal);

		// Footer link
		const seerrLink = screen.getByRole('link', { name: /Open in Seerr/i });
		expect(seerrLink.getAttribute('href')).toBe('https://requests.example.com/tv/1396');
		expect(seerrLink.getAttribute('target')).toBe('_blank');
		expect(seerrLink.getAttribute('rel')).toBe('noopener noreferrer');

		// Primary provenance line with admin link, 4K tag, and +1 more toggle
		const provenance = screen.getByTestId('media-details-seerr-provenance');
		expect(provenance.textContent).toContain('Requested by');
		expect(provenance.textContent).toContain('4K');
		const aliceLink = screen.getByRole('link', { name: 'Alice' });
		expect(aliceLink.getAttribute('href')).toBe('/users/acc-alice');
		const primaryQueueLink = within(provenance).getByRole('link', { name: 'View in Requests' });
		expect(primaryQueueLink.getAttribute('href')).toBe('/requests?request=seerr-int-302');

		expect(screen.queryByTestId('media-details-seerr-extra-requests')).toBeNull();
		const moreBtn = screen.getByRole('button', { name: /\+1 more requests/i });
		await fireEvent.click(moreBtn);

		const extraList = screen.getByTestId('media-details-seerr-extra-requests');
		expect(extraList.textContent).toContain('Guest Bob');
		const extraQueueLink = within(extraList).getByRole('link', { name: 'View in Requests' });
		expect(extraQueueLink.getAttribute('href')).toBe('/requests?request=silo-srv-1-301');
		expect(screen.getByRole('button', { name: /Show less requests/i })).toBeTruthy();

		// Clicking View in Requests closes the modal cleanly
		await fireEvent.click(extraQueueLink);
		expect(mediaDetailsModal.isOpen).toBe(false);

		// Re-open to verify navigating to another item resets expanded provenance state
		mediaDetailsModal.isOpen = true;
		mediaDetailsModal.data = makeDetails({
			ratingKey: '99999',
			serverId: 'srv-1',
			seerr: {
				seerrUrl: 'javascript:alert(1)',
				tmdbId: 550,
				requests: []
			}
		});
		await tick();
		expect(screen.queryByRole('link', { name: 'Open in Seerr' })).toBeNull();
		expect(screen.queryByTestId('media-details-seerr-provenance')).toBeNull();
	});

	it('renders self-only "Requested by you" provenance without user links for non-admin viewers and keeps Open in Seerr on archived items', () => {
		authStore.principal = {
			accountId: 'acc-alice',
			username: 'alice',
			role: 'USER',
			authSource: 'SESSION_COOKIE',
			linkedMediaUserIds: ['u-alice']
		};
		mediaDetailsModal.isOpen = true;
		mediaDetailsModal.loading = false;
		mediaDetailsModal.error = null;
		mediaDetailsModal.data = makeDetails({
			removedFromServer: true,
			externalUrl: 'https://app.plex.tv/should-hide-on-archived',
			seerr: {
				seerrUrl: 'https://requests.example.com/tv/1396',
				tmdbId: 1396,
				requests: [
					{
						id: 'seerr-int-302',
						requestId: 302,
						is4k: false,
						requestStatus: 'completed',
						mediaStatus: 'available',
						requesterDisplayName: 'Alice',
						miruUserId: null,
						miruAccountId: null,
						requesterMatched: true,
						requestedByViewer: true,
						requestedAtMs: Date.UTC(2026, 9, 12, 12, 0, 0),
						availableAtMs: null
					}
				]
			}
		});

		render(MediaDetailsModal);

		const provenance = screen.getByTestId('media-details-seerr-provenance');
		expect(provenance.textContent).toContain('Requested by you');
		expect(provenance.querySelector('a')).toBeNull();
		expect(screen.queryByRole('link', { name: 'View in Requests' })).toBeNull();

		// Archived items hide Open in Plex but still show Open in Seerr when server provides it
		expect(screen.queryByRole('link', { name: /Open in Plex/i })).toBeNull();
		const seerrLink = screen.getByRole('link', { name: /Open in Seerr/i });
		expect(seerrLink.getAttribute('href')).toBe('https://requests.example.com/tv/1396');
	});

	it('wraps long IPv6 addresses inside Recent Plays detail cards without overflowing the 3-column grid', async () => {
		const ipv6 = '2001:0db8:85a3:0000:0000:8a2e:0370:7334';
		authStore.principal = {
			accountId: 'acc-admin',
			username: 'admin',
			role: 'ADMIN',
			authSource: 'SESSION_COOKIE',
			linkedMediaUserIds: []
		};
		mediaDetailsModal.isOpen = true;
		mediaDetailsModal.loading = false;
		mediaDetailsModal.error = null;
		mediaDetailsModal.data = makeDetails({
			recentPlays: [
				makeRecentPlay({
					id: 'play-ipv6',
					player: {
						playerName: 'Living Room Apple TV',
						playerPlatform: 'tvOS',
						playerProduct: 'Plex for Apple TV',
						playerMachineId: 'atv-ipv6',
						ipAddress: ipv6,
						location: 'wan'
					}
				})
			]
		});

		render(MediaDetailsModal);

		const section = screen.getByTestId('media-details-recent-plays');
		const rowButton = section.querySelector('ul > li > button') as HTMLButtonElement;
		await fireEvent.click(rowButton);

		const detailPanel = screen.getByTestId('media-recent-play-detail-play-ipv6');
		const networkValue = screen.getByTestId('media-recent-play-network');
		expect(networkValue.textContent?.trim()).toBe(`WAN · ${ipv6}`);
		expect(networkValue.className).toContain('min-w-0');
		expect(networkValue.className).toContain('wrap-anywhere');
		expect(networkValue.className).not.toContain('truncate');

		const row = networkValue.parentElement;
		expect(row?.querySelector('dt')?.className).toContain('shrink-0');

		// All 3 grid columns must set min-w-0 so unbreakable IPv6 tokens never blow out the 3-column grid
		const grid = detailPanel.querySelector('.grid');
		expect(grid?.children.length).toBe(3);
		for (const col of Array.from(grid?.children ?? [])) {
			expect(col.className).toContain('min-w-0');
		}
	});

	it('renders compact Series & Season context bar, Back navigation, and moves focus on drill-down', async () => {
		mediaDetailsModal.isOpen = true;
		mediaDetailsModal.loading = false;
		mediaDetailsModal.error = null;
		mediaDetailsModal.history = [{ ratingKey: '54000', serverId: 'srv-1', title: 'Breaking Bad', archivedOnly: false }];
		mediaDetailsModal.data = makeDetails({
			season: {
				ratingKey: '54300',
				title: 'Season 5',
				seasonIndex: 5,
				currentEpisodeIndex: 14,
				episodeCount: 16,
				thumbUrl: '/api/v1/media/54300/thumb'
			}
		});

		const backSpy = vi.spyOn(mediaDetailsModal, 'back').mockResolvedValue();
		render(MediaDetailsModal);
		const dialog = screen.getByRole('dialog');

		// Persistent top bar sits outside [data-modal-body] and renders Back button
		const topBar = screen.getByTestId('media-details-top-bar');
		const modalBody = dialog.querySelector('[data-modal-body]')!;
		expect(modalBody.contains(topBar)).toBe(false);

		const backBtn = screen.getByTestId('media-details-back');
		await fireEvent.click(backBtn);
		expect(backSpy).toHaveBeenCalledTimes(1);

		// Compact Series & Season bar replaces separate Series Overview + Season Details cards
		const contextBar = screen.getByTestId('media-details-series-context');
		expect(contextBar.textContent).toContain('Breaking Bad');
		expect(contextBar.textContent).toContain('Season 5');
		expect(contextBar.textContent).toContain('Episode 14 of 16');
		expect(screen.queryByRole('heading', { name: 'Series Overview' })).toBeNull();
		expect(screen.queryByRole('heading', { name: 'Season Details' })).toBeNull();

		// Switching items moves focus back to the dialog container so focus is not stranded
		const viewSeriesBtn = screen.getByRole('button', { name: 'View Series' });
		viewSeriesBtn.focus();
		expect(document.activeElement).toBe(viewSeriesBtn);
		mediaDetailsModal.data = makeDetails({
			ratingKey: '54000',
			mediaType: 'show',
			title: 'Breaking Bad',
			series: null,
			season: null
		});
		await waitFor(() => expect(document.activeElement).toBe(dialog));

		backSpy.mockRestore();
	});

	it('splits HW, SW, and Audio Transcode tags in Miru Play Summary and hides History link when 0 plays', () => {
		authStore.principal = {
			accountId: 'acc-user',
			username: 'alice',
			role: 'USER',
			authSource: 'SESSION_COOKIE',
			linkedMediaUserIds: ['u-alice']
		};
		mediaDetailsModal.isOpen = true;
		mediaDetailsModal.loading = false;
		mediaDetailsModal.error = null;
		mediaDetailsModal.data = makeDetails({
			ratingKey: 'mov-tc',
			mediaType: 'movie',
			title: 'Interstellar',
			series: null,
			season: null,
			playSummary: {
				totalPlays: 5,
				uniqueUsers: 1,
				averageCompletionPercent: 91,
				directPlay: 1,
				directStream: 1,
				transcode: 3,
				hwTranscode: 1,
				swTranscode: 1,
				audioTranscode: 1,
				totalWatchDurationSec: 25_000,
				lastWatchedUsername: 'Alice'
			}
		});

		render(MediaDetailsModal);
		const dialog = screen.getByRole('dialog');
		expect(screen.getByText('1 Direct Play')).toBeTruthy();
		expect(screen.getByText('1 Direct Stream')).toBeTruthy();
		expect(screen.getByText('1 Audio Transcode')).toBeTruthy();
		expect(screen.getByText('1 HW Transcode')).toBeTruthy();
		expect(screen.getByText('1 SW Transcode')).toBeTruthy();
		// Non-admin USER omits Users column and lastWatchedUsername
		expect(screen.queryByText('Users')).toBeNull();
		expect(dialog.textContent).not.toContain('Alice');

		// 0 plays across item & series hides History link
		cleanup();
		mediaDetailsModal.data = makeDetails({
			ratingKey: 'mov-unwatched',
			mediaType: 'movie',
			title: 'Unwatched Film',
			series: null,
			season: null,
			playSummary: {
				totalPlays: 0,
				uniqueUsers: 0,
				directPlay: 0,
				directStream: 0,
				transcode: 0,
				totalWatchDurationSec: 0
			}
		});
		render(MediaDetailsModal);
		expect(screen.queryByRole('link', { name: /Filter( series)? in History/i })).toBeNull();
	});

	it('renders high-contrast refreshing badge + inert body without dimming opacity while switching items', () => {
		mediaDetailsModal.isOpen = true;
		mediaDetailsModal.loading = true;
		mediaDetailsModal.refreshing = true;
		mediaDetailsModal.error = null;
		mediaDetailsModal.data = makeDetails();

		render(MediaDetailsModal);
		const dialog = screen.getByRole('dialog');
		expect(screen.getByTestId('media-details-refreshing-badge')).toBeTruthy();
		const body = dialog.querySelector<HTMLElement>('[data-modal-body]')!;
		expect(body.className).not.toContain('opacity-65');
		expect(body.hasAttribute('inert')).toBe(true);
	});

	it('renders Credits & Library metadata strip on episodes and music tracks with clean resolution labels', () => {
		mediaDetailsModal.isOpen = true;
		mediaDetailsModal.loading = false;
		mediaDetailsModal.error = null;
		mediaDetailsModal.data = makeDetails({
			mediaType: 'episode',
			originallyAvailableAt: '2013-09-15',
			librarySectionTitle: 'TV Shows',
			directors: ['Rian Johnson'],
			technical: {
				videoResolution: '2160',
				videoCodec: 'hevc',
				audioCodec: 'eac3',
				audioChannels: 6,
				container: 'mkv',
				subtitleLanguages: []
			}
		});

		render(MediaDetailsModal);
		const dialog = screen.getByRole('dialog');
		expect(dialog.textContent).toContain('Aired');
		expect(dialog.textContent).toContain('Rian Johnson');
		expect(dialog.textContent).toContain('4K HEVC');

		cleanup();
		mediaDetailsModal.data = makeDetails({
			ratingKey: 'trk-1',
			mediaType: 'track',
			title: 'Feather',
			grandparentTitle: 'Nujabes',
			parentTitle: 'Modal Soul',
			series: null,
			season: null,
			librarySectionTitle: 'Music',
			directors: []
		});
		render(MediaDetailsModal);
		expect(screen.getByText('Artist')).toBeTruthy();
		expect(screen.getByText('Nujabes')).toBeTruthy();
		expect(screen.getByText('Album')).toBeTruthy();
		expect(screen.getByText('Modal Soul')).toBeTruthy();
	});

	it('renders Live instead of 0% for live_tv recent plays and omits /users/ viewer links when server lacks user identity', async () => {
		serversStore.reset();
		authStore.principal = {
			accountId: 'acc-admin',
			username: 'admin',
			role: 'ADMIN',
			authSource: 'SESSION_COOKIE',
			linkedMediaUserIds: []
		};
		mediaDetailsModal.isOpen = true;
		mediaDetailsModal.loading = false;
		mediaDetailsModal.error = null;
		mediaDetailsModal.data = makeDetails({
			serverId: 'srv-disp',
			serverType: 'dispatcharr',
			serverName: 'Dispatcharr',
			ratingKey: 'channel:espn',
			mediaType: 'live_tv',
			title: 'ESPN HD',
			series: null,
			season: null,
			recentPlays: [
				makeRecentPlay({
					id: 'play-live-1',
					userId: 'client:tivimate',
					username: 'TiviMate',
					displayName: 'TiviMate',
					mediaType: 'live_tv',
					ratingKey: 'channel:espn',
					title: 'SportsCenter',
					completionPercent: 0,
					durationMs: 3_600_000,
					viewOffsetMs: 0,
					watchedDurationSec: 900
				})
			]
		});

		render(MediaDetailsModal);
		const recentSection = screen.getByTestId('media-details-recent-plays');
		expect(recentSection.textContent).toContain('Live');
		expect(recentSection.textContent).not.toContain('0%');

		// Expand play row -> omits /users/ link (dispatcharr supportsUserIdentity=false) and omits Progress row
		const toggleBtn = recentSection.querySelector('button[aria-expanded="false"]') as HTMLButtonElement;
		await fireEvent.click(toggleBtn);
		const detailPanel = screen.getByTestId('media-recent-play-detail-play-live-1');
		expect(detailPanel.querySelector('a[href*="/users/"]')).toBeNull();
		expect(detailPanel.textContent).not.toContain('Progress');
	});

	it('renders as a Bits UI Dialog with focusable container and closes on Escape key', async () => {
		mediaDetailsModal.isOpen = true;
		mediaDetailsModal.loading = false;
		mediaDetailsModal.error = null;
		mediaDetailsModal.data = makeDetails();

		const closeSpy = vi.spyOn(mediaDetailsModal, 'close');
		render(MediaDetailsModal);

		const dialog = screen.getByRole('dialog');
		expect(dialog.tagName).not.toBe('DIALOG');
		expect(dialog.className).toContain('media-details-dialog');
		expect(dialog.getAttribute('tabindex')).toBe('-1');

		await fireEvent.keyDown(dialog, { key: 'Escape' });
		expect(closeSpy).toHaveBeenCalledTimes(1);
		closeSpy.mockRestore();
	});
});
