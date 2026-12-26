import { expect, test } from '@playwright/test';
import { startMockPlexServer, type MockPlexServer, type MockPlexSession } from './helpers/mock-plex';
import {
	E2E_ADMIN_PASSWORD,
	E2E_ADMIN_USERNAME,
	loginViaUi,
	startMiruServer,
	type MiruServer
} from './helpers/miru-server';

test.describe('Per-media-user tracking ignore (live eviction, guardrails notice, resume)', () => {
	let mockPlex: MockPlexServer;
	let miru: MiruServer;
	let bobMediaUserId: string;

	test.beforeAll(async () => {
		mockPlex = await startMockPlexServer({ serverName: 'Miru Lab Plex' });
		miru = await startMiruServer({ mockPlex });
		await mockPlex.waitForWsClient();

		const adminCookie = await miru.apiLogin(E2E_ADMIN_USERNAME, E2E_ADMIN_PASSWORD);
		await miru.waitForUsers(adminCookie, 2);
		const users = await miru.apiGetUsers(adminCookie);
		const bob = users.find((u) => u.username === 'bob');
		if (!bob) {
			throw new Error(`Expected bob in users list, got: ${JSON.stringify(users)}`);
		}
		bobMediaUserId = bob.id;
	});

	test.afterAll(async () => {
		await miru?.stop();
		await mockPlex?.stop();
	});

	test('evicts an active stream without saving history, surfaces guardrails exemption notice, and resumes tracking', async ({
		page
	}) => {
		await loginViaUi(page, miru.baseUrl, E2E_ADMIN_USERNAME, E2E_ADMIN_PASSWORD);

		const bobSession: MockPlexSession = {
			sessionKey: 'bob-ignore-sess-1',
			sessionId: 'bob-ignore-id-1',
			ratingKey: '202',
			type: 'movie',
			title: 'Blade Runner 2049',
			year: 2017,
			durationMs: 9_800_000,
			viewOffsetMs: 600_000,
			state: 'playing',
			user: { id: '1002', title: 'bob' },
			player: {
				machineIdentifier: 'bob-shield-tv',
				product: 'Plex for Android (TV)',
				platform: 'Android',
				device: 'SHIELD Android TV',
				title: 'Den SHIELD',
				address: '192.168.1.99',
				local: true
			},
			bandwidthKbps: 12_000,
			location: 'lan',
			decision: 'direct_play',
			videoResolution: '4k',
			videoCodec: 'hevc',
			audioCodec: 'truehd'
		};

		// 1. Start Bob's live stream and confirm it renders on Live Activity
		mockPlex.setActiveSessions([bobSession]);
		mockPlex.pushPlayingNotification(
			bobSession.sessionKey,
			bobSession.ratingKey,
			'playing',
			bobSession.viewOffsetMs
		);
		await expect(page.getByRole('heading', { name: 'Active Streams (1)' })).toBeVisible({ timeout: 10_000 });
		await expect(page.getByRole('heading', { name: 'Blade Runner 2049' })).toBeVisible();

		// 2. Navigate to /users and turn off tracking for Bob with confirmation
		const nav = page.getByRole('navigation', { name: 'Primary navigation' });
		await nav.getByRole('link', { name: 'Users' }).click();
		await expect(page).toHaveURL(`${miru.baseUrl}/users`);

		await page.getByRole('button', { name: /Turn off tracking for Bob/i }).click();
		await expect(page.getByText(/1 active stream will be cleared/i)).toBeVisible();
		await expect(page.getByText(/all stream guardrails will be bypassed/i)).toBeVisible();
		await page.getByRole('button', { name: 'Turn off tracking', exact: true }).click();

		await expect(page.getByText(/1 active stream cleared/i)).toBeVisible();
		await expect(page.getByTestId('users-tracking-ignored-filter')).toContainText('Tracking off (1)');

		// 3. Live Activity is immediately cleared and no playback history row was finalized
		await nav.getByRole('link', { name: 'Live' }).click();
		await expect(page).toHaveURL(`${miru.baseUrl}/`);
		await expect(page.getByRole('heading', { name: 'Active Streams (0)' })).toBeVisible();

		const historyResp = await page.request.get(`${miru.baseUrl}/api/v1/history?userId=${bobMediaUserId}`);
		expect(historyResp.status()).toBe(200);
		const historyBody = (await historyResp.json()) as { items: unknown[] };
		expect(historyBody.items).toHaveLength(0);

		// 4. /admin#guardrails displays the exemption notice linking to /users?tracking=ignored
		await page.goto(`${miru.baseUrl}/admin#guardrails`);
		const notice = page.getByTestId('guardrails-ignored-users-notice');
		await expect(notice).toBeVisible();
		await expect(notice).toContainText(
			'1 server profile has tracking off and is exempt from stream guardrails.'
		);
		await notice.getByRole('link', { name: 'Review in Users' }).click();

		await expect(page).toHaveURL(`${miru.baseUrl}/users?tracking=ignored`);
		await expect(page.getByTestId('users-tracking-ignored-banner')).toBeVisible();
		await expect(page.getByRole('link', { name: /\bbob\b/i })).toBeVisible();
		await expect(page.getByRole('link', { name: /Alice/i })).toHaveCount(0);

		// 5. Open Bob's detail page and resume tracking -> Bob's ongoing stream resumes on Live Activity
		await page.getByRole('link', { name: /\bbob\b/i }).click();
		await expect(page).toHaveURL(`${miru.baseUrl}/users/${bobMediaUserId}`);
		const ignoredBanner = page.getByTestId('user-detail-tracking-ignored-banner');
		await expect(ignoredBanner).toBeVisible();
		await expect(page.getByRole('button', { name: 'Resume tracking' })).toHaveCount(1);
		await ignoredBanner.getByRole('button', { name: 'Resume tracking' }).click();
		await expect(ignoredBanner).toHaveCount(0);

		// Push a playing tick so MockPlex triggers reconciliation immediately without waiting for the 15s poll
		mockPlex.pushPlayingNotification(
			bobSession.sessionKey,
			bobSession.ratingKey,
			'playing',
			bobSession.viewOffsetMs + 5_000
		);
		await nav.getByRole('link', { name: 'Live' }).click();
		await expect(page.getByRole('heading', { name: 'Active Streams (1)' })).toBeVisible({ timeout: 10_000 });
		await expect(page.getByRole('heading', { name: 'Blade Runner 2049' })).toBeVisible();
	});
});
