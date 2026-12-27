import { expect, test } from '@playwright/test';
import { startMockPlexServer, type MockPlexServer, type MockPlexSession } from './helpers/mock-plex';
import {
	E2E_ADMIN_PASSWORD,
	E2E_ADMIN_USERNAME,
	loginViaUi,
	startMiruServer,
	type MiruServer
} from './helpers/miru-server';
import { createTautulliFixture, type TautulliFixture } from './helpers/tautulli-fixture';

test.describe('Live Activity SSE, stream lifecycle, KPI strip & Top Watched ranges', () => {
	let mockPlex: MockPlexServer;
	let miru: MiruServer;
	let fixture: TautulliFixture;

	test.beforeAll(async () => {
		mockPlex = await startMockPlexServer({ serverName: 'Miru Lab Plex' });
		miru = await startMiruServer({ mockPlex });
		await mockPlex.waitForWsClient();

		fixture = createTautulliFixture();
		const adminCookie = await miru.apiLogin(E2E_ADMIN_USERNAME, E2E_ADMIN_PASSWORD);
		await miru.waitForUsers(adminCookie, 2);
		await miru.apiImportTautulli(adminCookie, fixture.filePath, false);
	});

	test.afterAll(async () => {
		fixture?.cleanup();
		await miru?.stop();
		await mockPlex?.stop();
	});

	test('streams update in real time over SSE (start, pause, unpause, stop) and Top Watched switches ranges', async ({
		page
	}) => {
		await loginViaUi(page, miru.baseUrl, E2E_ADMIN_USERNAME, E2E_ADMIN_PASSWORD);

		// Verify the live connection + server name displayed in sidebar
		await expect(page.getByTestId('live-page-connection')).toHaveAttribute('data-status', 'connected');
		await expect(page.getByTestId('live-page-connection')).toContainText('Live');
		await expect(page.locator('aside').first()).toContainText('Miru Lab Plex');
		await expect(page.locator('aside').first().getByTestId('live-connection-status')).toHaveAttribute(
			'data-status',
			'connected'
		);

		const liveMetrics = page.getByRole('region', { name: 'Live metrics' });
		await expect(page.getByRole('heading', { name: 'Active Streams (0)' })).toBeVisible();
		await expect(page.getByText('No active streams right now')).toBeVisible();
		await expect(liveMetrics).toContainText('0 playing');
		await expect(liveMetrics).toContainText('0 paused');

		const baseSession: MockPlexSession = {
			sessionKey: 'live-sess-1',
			sessionId: 'live-id-1',
			ratingKey: '101',
			type: 'movie',
			title: 'Spirited Away',
			year: 2001,
			durationMs: 7_500_000,
			viewOffsetMs: 1_200_000,
			state: 'playing',
			user: { id: '1001', title: 'alice' },
			player: {
				machineIdentifier: 'appletv-living-room',
				product: 'Plex for Apple TV',
				platform: 'tvOS',
				device: 'Apple TV',
				title: 'Living Room Apple TV',
				address: '192.168.1.42',
				local: true
			},
			bandwidthKbps: 8_500,
			location: 'lan',
			decision: 'direct_play',
			videoResolution: '4k',
			videoCodec: 'hevc',
			audioCodec: 'eac3'
		};

		// 1. Stream start -> updates live over SSE without page reload
		mockPlex.setActiveSessions([baseSession]);
		mockPlex.pushPlayingNotification(baseSession.sessionKey, baseSession.ratingKey, 'playing', baseSession.viewOffsetMs);

		const streamCard = page.locator('article').filter({ hasText: 'Spirited Away' });
		await expect(page.getByRole('heading', { name: 'Active Streams (1)' })).toBeVisible();
		await expect(streamCard).toBeVisible();
		await expect(streamCard).toContainText('Playing');
		await expect(streamCard).toContainText('Direct Play');
		await expect(streamCard).toContainText('Alice Admin');
		await expect(liveMetrics).toContainText('1 playing');
		await expect(liveMetrics).not.toContainText('paused');
		await expect(liveMetrics).toContainText('8.5 Mbps');

		// 2. Stream pause -> updates live over SSE
		const pausedSession: MockPlexSession = { ...baseSession, state: 'paused', viewOffsetMs: 1_500_000 };
		mockPlex.setActiveSessions([pausedSession]);
		mockPlex.pushPlayingNotification(pausedSession.sessionKey, pausedSession.ratingKey, 'paused', pausedSession.viewOffsetMs);

		await expect(streamCard).toContainText('Paused');
		await expect(liveMetrics).toContainText('0 playing');
		await expect(liveMetrics).toContainText('1 paused');

		// 3. Stream unpause (resume playing) -> updates live over SSE
		const resumedSession: MockPlexSession = { ...baseSession, state: 'playing', viewOffsetMs: 1_800_000 };
		mockPlex.setActiveSessions([resumedSession]);
		mockPlex.pushPlayingNotification(resumedSession.sessionKey, resumedSession.ratingKey, 'playing', resumedSession.viewOffsetMs);

		await expect(streamCard).toContainText('Playing');
		await expect(liveMetrics).toContainText('1 playing');
		await expect(liveMetrics).not.toContainText('paused');

		// 4. Stream stop -> removes card and returns KPIs to 0
		mockPlex.setActiveSessions([]);
		mockPlex.pushPlayingNotification(baseSession.sessionKey, baseSession.ratingKey, 'stopped', 2_100_000);

		// Well within the poll interval: the reported stop ends the stream without waiting for another missed poll
		await expect(page.getByRole('heading', { name: 'Active Streams (0)' })).toBeVisible({ timeout: 4_000 });
		await expect(page.getByText('No active streams right now')).toBeVisible();
		await expect(liveMetrics).toContainText('0 playing');
		await expect(liveMetrics).toContainText('0 paused');

		// 5. Recently Watched on Live Activity (all historical analytics live in /history)
		await expect(page.getByRole('heading', { name: 'Recently Watched' })).toBeVisible();
		await expect(page.getByRole('heading', { name: /Top Watched/ })).toHaveCount(0);
		await expect(page.getByRole('heading', { name: 'Activity Overview' })).toHaveCount(0);
		await expect(page.getByRole('heading', { name: /Viewing Heatmap/ })).toHaveCount(0);

		// 6. Navigate via Analytics & History link -> Playback Log tab by default, Analytics peer tab
		await page.getByRole('link', { name: 'Analytics & History →' }).click();
		await expect(page).toHaveURL(`${miru.baseUrl}/history`);
		await expect(page.getByRole('heading', { name: 'Playback Log' })).toBeVisible();

		await page.getByRole('tab', { name: 'Analytics' }).click();
		await expect(page).toHaveURL(`${miru.baseUrl}/history?tab=analytics`);

		const overviewMetrics = page.getByRole('region', { name: 'Overview metrics' });
		const topWatchedCard = page
			.locator('section[aria-label="Activity overview"] section')
			.filter({ hasText: 'Top Watched' })
			.locator('> div')
			.last();
		const timeRangeGroup = page.getByRole('radiogroup', { name: 'Time range', exact: true });
		await expect(timeRangeGroup.getByRole('radio', { name: 'all', exact: true })).toHaveCount(0);

		await timeRangeGroup.getByRole('radio', { name: '7d', exact: true }).click();
		await expect(topWatchedCard.getByRole('heading', { name: 'Top Watched (7d)' })).toBeVisible();
		await expect(topWatchedCard.getByRole('tab', { name: 'Shows' })).toHaveAttribute('aria-selected', 'true');
		await expect(topWatchedCard).toContainText('Severance');

		await topWatchedCard.getByRole('tab', { name: 'Movies' }).click();
		await expect(topWatchedCard.getByRole('tab', { name: 'Movies' })).toHaveAttribute('aria-selected', 'true');
		await expect(topWatchedCard).toContainText('Spirited Away');
		await expect(topWatchedCard).not.toContainText('Akira');
		await expect(topWatchedCard).not.toContainText('Blade Runner 2049');

		await timeRangeGroup.getByRole('radio', { name: '30d', exact: true }).click();
		await expect(topWatchedCard.getByRole('heading', { name: 'Top Watched (30d)' })).toBeVisible();
		await expect(topWatchedCard.getByRole('tab', { name: 'Movies' })).toHaveAttribute('aria-selected', 'true');
		await expect(topWatchedCard).toContainText('Akira');
		await expect(topWatchedCard).not.toContainText('Blade Runner 2049');

		await timeRangeGroup.getByRole('radio', { name: '90d', exact: true }).click();
		await expect(topWatchedCard.getByRole('heading', { name: 'Top Watched (90d)' })).toBeVisible();
		await expect(topWatchedCard.getByRole('tab', { name: 'Movies' })).toHaveAttribute('aria-selected', 'true');
		await expect(topWatchedCard).toContainText('Blade Runner 2049');
		await expect(overviewMetrics).toContainText('Direct Play (90d)');

		// Viewing Heatmap syncs to Activity Overview (capped at 30d when Overview is 90d), and can still be overridden independently
		await expect(page.getByRole('heading', { name: 'Viewing Heatmap (30d)' })).toBeVisible();
		await expect(page.getByTestId('heatmap-day')).toHaveCount(30);
		const heatmapRangeGroup = page.getByRole('radiogroup', { name: 'Heatmap time range' });
		await heatmapRangeGroup.getByRole('radio', { name: '7d' }).click();
		await expect(page.getByRole('heading', { name: 'Viewing Heatmap (7d)' })).toBeVisible();
		await expect(page.getByTestId('heatmap-day')).toHaveCount(7);
		await expect(page.getByRole('heading', { name: 'Top Players & Apps' })).toBeVisible();
		await expect(page.getByRole('heading', { name: 'Transcode Root Causes' })).toBeVisible();
	});

	test('admins can terminate an active stream with custom reason while USER principals cannot see or invoke termination', async ({
		page,
		browser
	}) => {
		const adminCookie = await miru.apiLogin(E2E_ADMIN_USERNAME, E2E_ADMIN_PASSWORD);
		const users = await miru.apiGetUsers(adminCookie);
		const alice = users.find((u) => u.username === 'alice');
		if (!alice) {
			throw new Error(`Expected alice user in ${JSON.stringify(users)}`);
		}

		const viewerUsername = 'e2e_stream_viewer';
		const viewerPassword = 'StreamViewerPass123!';
		await miru.apiCreateAccount(adminCookie, {
			username: viewerUsername,
			password: viewerPassword,
			role: 'USER',
			linkedMediaUserIds: [alice.id]
		});

		await loginViaUi(page, miru.baseUrl, E2E_ADMIN_USERNAME, E2E_ADMIN_PASSWORD);
		await expect(page.getByTestId('live-page-connection')).toHaveAttribute('data-status', 'connected');

		mockPlex.clearTerminatedSessions();
		const activeSession: MockPlexSession = {
			sessionKey: 'term-sess-1',
			sessionId: 'term-plex-id-1',
			ratingKey: '101',
			type: 'movie',
			title: 'Spirited Away',
			year: 2001,
			durationMs: 7_500_000,
			viewOffsetMs: 1_200_000,
			state: 'playing',
			user: { id: '1001', title: 'alice' },
			player: {
				machineIdentifier: 'appletv-living-room',
				product: 'Plex for Apple TV',
				platform: 'tvOS',
				device: 'Apple TV',
				title: 'Living Room Apple TV',
				address: '192.168.1.42',
				local: true
			},
			bandwidthKbps: 18_500,
			location: 'lan',
			decision: 'transcode',
			hwTranscode: true,
			videoResolution: '4k',
			videoCodec: 'hevc',
			audioCodec: 'eac3'
		};

		mockPlex.setActiveSessions([activeSession]);
		mockPlex.pushPlayingNotification(activeSession.sessionKey, activeSession.ratingKey, 'playing', activeSession.viewOffsetMs);

		const adminStreamCard = page.locator('article').filter({ hasText: 'Spirited Away' });
		await expect(adminStreamCard).toBeVisible();
		await expect(adminStreamCard.getByRole('button', { name: 'Terminate' })).toBeVisible();

		// Verify USER principal sees the stream card without any Terminate button and gets 403 on direct POST
		const viewerContext = await browser.newContext();
		try {
			const viewerPage = await viewerContext.newPage();
			await loginViaUi(viewerPage, miru.baseUrl, viewerUsername, viewerPassword);
			const viewerCard = viewerPage.locator('article').filter({ hasText: 'Spirited Away' });
			await expect(viewerCard).toBeVisible();
			await expect(viewerCard.getByRole('button', { name: 'Terminate' })).toHaveCount(0);

			const forbiddenResp = await viewerPage.request.post(`${miru.baseUrl}/api/v1/streams/term-plex-id-1/terminate`, {
				data: { reason: 'Should fail' }
			});
			expect(forbiddenResp.status()).toBe(403);
		} finally {
			await viewerContext.close();
		}

		// Plex refuses while the server does not have the feature: the sheet says why and the stream stays
		mockPlex.setTerminationEnabled(false);
		await adminStreamCard.getByRole('button', { name: 'Terminate' }).click();
		await page.getByRole('dialog').getByRole('button', { name: 'Terminate Stream' }).click();
		await expect(page.getByRole('dialog').getByRole('alert')).toContainText('does not have this feature enabled');
		await page.getByRole('dialog').getByRole('button', { name: 'Cancel' }).click();
		await expect(page.getByRole('dialog')).not.toBeVisible();
		mockPlex.setTerminationEnabled(true);

		// Admin opens sheet, fills preset, customizes reason, submits, and sees SSE remove the stream + audit entry in /admin
		await adminStreamCard.getByRole('button', { name: 'Terminate' }).click();
		const dialog = page.getByRole('dialog');
		await expect(dialog.getByText('Terminate Active Stream')).toBeVisible();
		await expect(dialog).toContainText('Alice Admin');
		await expect(dialog).toContainText('Spirited Away');

		await dialog.getByRole('button', { name: '4K Transcode' }).click();
		const reasonInput = dialog.getByPlaceholder(/Optional message shown/i);
		await expect(reasonInput).toHaveValue(/4K video transcoding/);
		await reasonInput.fill('Please switch to 1080p for now');
		await dialog.getByRole('button', { name: 'Terminate Stream' }).click();
		await expect(dialog).not.toBeVisible();

		await expect(adminStreamCard.getByTestId('stream-card-termination-status')).toContainText(
			'Termination sent — waiting for client check-in.'
		);
		await expect(adminStreamCard.getByRole('button', { name: 'Terminating…' })).toBeDisabled();
		await expect(page.getByRole('heading', { name: 'Active Streams (0)' })).toBeVisible({ timeout: 5_000 });
		await expect(page.getByTestId('termination-completed-notice')).toContainText(
			'Stopped Alice Admin — Spirited Away'
		);
		await expect(page.getByRole('status')).toHaveCount(0);
		expect(mockPlex.getTerminatedSessions()).toEqual([
			{ sessionId: 'term-plex-id-1', reason: 'Please switch to 1080p for now' }
		]);

		await page.getByRole('navigation', { name: 'Primary navigation' }).getByRole('link', { name: 'Admin' }).click();
		await expect(page).toHaveURL(`${miru.baseUrl}/admin`);
		await page.getByRole('tab', { name: 'Guardrails' }).click();
		const auditSection = page.locator('section').filter({ hasText: 'Termination & Guardrail Audit Log' });
		await expect(auditSection).toContainText('Please switch to 1080p for now');
		await expect(auditSection).toContainText('Failed');
		await expect(auditSection).toContainText('Alice Admin');
	});

	test('says so when live updates stop arriving, keeps the last streams dimmed, and recovers on its own', async ({
		page
	}) => {
		// The page's clock can jump ahead of the server's 15 s heartbeat, which looks exactly like a stalled stream
		await page.clock.install();
		await loginViaUi(page, miru.baseUrl, E2E_ADMIN_USERNAME, E2E_ADMIN_PASSWORD);
		const connection = page.getByTestId('live-page-connection');
		await expect(connection).toHaveAttribute('data-status', 'connected');

		const session: MockPlexSession = {
			sessionKey: 'stall-sess-1',
			sessionId: 'stall-id-1',
			ratingKey: '101',
			type: 'movie',
			title: 'Spirited Away',
			year: 2001,
			durationMs: 7_500_000,
			viewOffsetMs: 1_200_000,
			state: 'playing',
			user: { id: '1001', title: 'alice' },
			player: {
				machineIdentifier: 'stall-player',
				product: 'Plex for Apple TV',
				platform: 'tvOS',
				device: 'Apple TV',
				title: 'Living Room',
				address: '192.168.1.42',
				local: true
			},
			bandwidthKbps: 12_000,
			location: 'lan',
			decision: 'direct_play',
			videoResolution: '1080',
			videoCodec: 'h264',
			audioCodec: 'aac'
		};
		mockPlex.setActiveSessions([session]);
		mockPlex.pushPlayingNotification(session.sessionKey, session.ratingKey, 'playing', session.viewOffsetMs);
		const card = page.locator('article').filter({ hasText: 'Spirited Away' });
		await expect(card).toBeVisible();
		await expect(page.getByTestId('live-stale-notice')).toHaveCount(0);

		// Hold reconnect requests briefly so assertions don't race against an instant localhost snapshot
		let holdReconnect = true;
		await page.route('**/api/v1/streams/events', async (route) => {
			if (holdReconnect) {
				await route.abort('failed');
			} else {
				await route.continue();
			}
		});

		// 33 s without any event: two heartbeats missed, stall timer closes the connection
		await page.clock.fastForward(33_000);
		const notice = page.getByTestId('live-stale-notice');
		await expect(notice).toBeVisible();
		await expect(notice).toContainText('Not receiving live updates');
		await expect(notice).toContainText(/what was playing \d+s ago/);
		await expect(connection).not.toHaveAttribute('data-status', 'connected');
		await expect(connection).toContainText(/Last update \d+s ago/);
		await expect(card).toBeVisible();
		await expect(card).toHaveAttribute('data-stale', 'true');

		// Allow reconnect and advance past backoff so a fresh snapshot makes the page live again
		holdReconnect = false;
		await page.clock.fastForward(5_000);
		await expect(connection).toHaveAttribute('data-status', 'connected');
		await expect(notice).toHaveCount(0);
		await expect(card).not.toHaveAttribute('data-stale', 'true');

		mockPlex.setActiveSessions([]);
		mockPlex.pushPlayingNotification(session.sessionKey, session.ratingKey, 'stopped', 2_000_000);
		await expect(card).toHaveCount(0);
	});
});

test.describe('Live Activity SSE music tracking (ENABLE_MUSIC=true)', () => {
	let mockPlex: MockPlexServer;
	let miru: MiruServer;

	test.beforeAll(async () => {
		mockPlex = await startMockPlexServer({ serverName: 'Miru Lab Plex' });
		miru = await startMiruServer({ mockPlex, extraEnv: { ENABLE_MUSIC: 'true' } });
		await mockPlex.waitForWsClient();

		const adminCookie = await miru.apiLogin(E2E_ADMIN_USERNAME, E2E_ADMIN_PASSWORD);
		await miru.waitForUsers(adminCookie, 2);
	});

	test.afterAll(async () => {
		await miru?.stop();
		await mockPlex?.stop();
	});

	test('streams a live music track over SSE with Audio Transcode and music-aware Media Details', async ({ page }) => {
		await loginViaUi(page, miru.baseUrl, E2E_ADMIN_USERNAME, E2E_ADMIN_PASSWORD);
		await expect(page.getByTestId('live-page-connection')).toHaveAttribute('data-status', 'connected');

		const trackSession: MockPlexSession = {
			sessionKey: 'music-sess-1',
			sessionId: 'music-id-1',
			ratingKey: '301',
			type: 'track',
			title: 'Feather',
			parentTitle: 'Modal Soul',
			grandparentTitle: 'Nujabes',
			parentIndex: 1,
			index: 1,
			year: 2005,
			durationMs: 175_000,
			viewOffsetMs: 45_000,
			state: 'playing',
			user: { id: '1001', title: 'alice' },
			player: {
				machineIdentifier: 'iphone-plexamp',
				product: 'Plexamp',
				platform: 'iOS',
				device: 'iPhone',
				title: 'Alice iPhone',
				address: '198.51.100.77',
				local: false
			},
			bandwidthKbps: 320,
			location: 'wan',
			decision: 'transcode',
			audioCodec: 'flac',
			transcodeAudioCodec: 'opus'
		};

		mockPlex.setActiveSessions([trackSession]);
		mockPlex.pushPlayingNotification(
			trackSession.sessionKey,
			trackSession.ratingKey,
			'playing',
			trackSession.viewOffsetMs
		);

		const trackCard = page.locator('article').filter({ hasText: 'Feather' });
		await expect(page.getByRole('heading', { name: 'Music Streams (1)' })).toBeVisible();
		await expect(page.getByRole('heading', { name: /Active Streams/ })).toHaveCount(0);
		await expect(trackCard).toBeVisible();
		await expect(trackCard).toContainText('Nujabes · Modal Soul');
		await expect(trackCard).toContainText('Audio Transcode');
		await expect(trackCard).toContainText('FLAC → OPUS');
		await expect(trackCard).not.toContainText('SW Transcode');

		const liveMetrics = page.getByRole('region', { name: 'Live metrics' });
		await expect(liveMetrics).toContainText('Audio Transcode');
		await expect(liveMetrics).not.toContainText('SW Transcode');

		// Open Media Details modal directly from the live music card
		await trackCard.getByRole('button', { name: /Feather/ }).first().click();
		const mediaDialog = page.locator('[role="dialog"].media-details-dialog');
		await expect(mediaDialog).toBeVisible();
		await expect(mediaDialog.getByRole('heading', { name: 'Feather' })).toBeVisible();
		await expect(mediaDialog).toContainText('Nujabes · Modal Soul · 2005');
		await expect(mediaDialog).toContainText('Artist');
		await expect(mediaDialog).not.toContainText('Director');
		await mediaDialog.getByRole('button', { name: 'Close', exact: true }).click();
		await expect(mediaDialog).not.toBeVisible();

		// Stop the music stream cleanly
		mockPlex.setActiveSessions([]);
		mockPlex.pushPlayingNotification(trackSession.sessionKey, trackSession.ratingKey, 'stopped', 175_000);
		await expect(page.getByRole('heading', { name: 'Music Streams (1)' })).toHaveCount(0);
		await expect(page.getByRole('heading', { name: 'Active Streams (0)' })).toBeVisible({ timeout: 4_000 });
	});
});
