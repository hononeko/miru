import { expect, test } from '@playwright/test';
import { startMockJellyfinServer, type MockJellyfinServer, type MockJellyfinSession } from './helpers/mock-jellyfin';
import { startMockPlexServer, type MockPlexServer, type MockPlexSession } from './helpers/mock-plex';
import {
	E2E_ADMIN_PASSWORD,
	E2E_ADMIN_USERNAME,
	loginViaUi,
	startMiruServer,
	type MiruServer
} from './helpers/miru-server';

const SCOPED_USER_PASSWORD = 'MultiServerUser123!';

test.describe.serial('Multi-server Plex + Jellyfin E2E (live SSE, artwork proxy, filters, termination, admin readiness & RBAC)', () => {
	let mockPlex: MockPlexServer;
	let mockJellyfin: MockJellyfinServer;
	let miru: MiruServer;
	let adminCookie: string;

	test.beforeAll(async () => {
		mockPlex = await startMockPlexServer({ serverName: 'Miru Lab Plex' });
		mockJellyfin = await startMockJellyfinServer({ serverName: 'Studio Jellyfin' });
		miru = await startMiruServer({ mockPlex, mockJellyfin });

		await Promise.all([mockPlex.waitForWsClient(), mockJellyfin.waitForWsClient()]);

		adminCookie = await miru.apiLogin(E2E_ADMIN_USERNAME, E2E_ADMIN_PASSWORD);
		await miru.waitForUsers(adminCookie, 5);
		await miru.apiTriggerLibrarySync(adminCookie, true);
		await miru.waitForLibraries(adminCookie, 4);
	});

	test.afterAll(async () => {
		await miru?.stop();
		await mockJellyfin?.stop();
		await mockPlex?.stop();
	});

	test('shows unified Plex & Jellyfin live streams with artwork proxy, server filter bar, and terminates Jellyfin stream live', async ({
		page
	}) => {
		await loginViaUi(page, miru.baseUrl, E2E_ADMIN_USERNAME, E2E_ADMIN_PASSWORD);
		await expect(page.getByTestId('live-page-connection')).toHaveAttribute('data-status', 'connected');

		const plexSession: MockPlexSession = {
			sessionKey: 'ms-plex-1',
			sessionId: 'ms-plex-id-1',
			ratingKey: '101',
			type: 'movie',
			title: 'Spirited Away',
			year: 2001,
			durationMs: 7_500_000,
			viewOffsetMs: 1_200_000,
			state: 'playing',
			user: { id: '1001', title: 'alice' },
			player: {
				machineIdentifier: 'appletv-ms',
				product: 'Plex for Apple TV',
				platform: 'tvOS',
				device: 'Apple TV',
				title: 'Living Room Apple TV',
				address: '192.168.1.42',
				local: true
			},
			bandwidthKbps: 12_000,
			location: 'lan',
			decision: 'direct_play',
			videoResolution: '4k',
			videoCodec: 'hevc',
			audioCodec: 'eac3'
		};

		const jfSession: MockJellyfinSession = {
			sessionId: 'ms-jf-1',
			itemId: 'jf-m1',
			type: 'Movie',
			title: 'Arrival',
			year: 2016,
			durationMs: 6_960_000,
			positionMs: 1_800_000,
			paused: false,
			userId: 'jf-u-alice',
			userName: 'alice',
			client: 'Jellyfin Web',
			deviceName: 'Firefox Desktop',
			deviceId: 'jf-dev-ms-1',
			remoteEndPoint: '203.0.113.15',
			playMethod: 'Transcode',
			hwAccel: 'vaapi',
			bitrateKbps: 8_500,
			videoWidth: 3840,
			videoHeight: 2160,
			videoCodec: 'hevc',
			audioCodec: 'truehd'
		};

		mockJellyfin.clearTerminatedSessions();
		mockPlex.setActiveSessions([plexSession]);
		mockJellyfin.setActiveSessions([jfSession]);
		mockPlex.pushPlayingNotification(plexSession.sessionKey, plexSession.ratingKey, 'playing', plexSession.viewOffsetMs);
		mockJellyfin.pushSessionsUpdate();

		await expect(page.getByRole('heading', { name: 'Active Streams (2)' })).toBeVisible({ timeout: 8_000 });
		const plexCard = page.locator('article').filter({ hasText: 'Spirited Away' });
		const jfCard = page.locator('article').filter({ hasText: 'Arrival' });
		await expect(plexCard).toBeVisible();
		await expect(jfCard).toBeVisible();
		await expect(plexCard).toContainText('Miru Lab Plex');
		await expect(plexCard.locator('[data-server-glyph="plex"]')).toBeVisible();
		await expect(jfCard).toContainText('Studio Jellyfin');
		await expect(jfCard.locator('[data-server-glyph="jellyfin"]')).toBeVisible();
		await expect(jfCard).toContainText('Transcode');

		// At phone width the server and state badges must not squeeze the titles or overflow the cards
		await page.setViewportSize({ width: 390, height: 844 });
		for (const [card, title] of [
			[plexCard, 'Spirited Away'],
			[jfCard, 'Arrival']
		] as const) {
			const heading = card.getByRole('heading', { name: title });
			await expect(heading).toBeVisible();
			const box = await heading.boundingBox();
			expect(box?.width ?? 0).toBeGreaterThan(40);
			// Compare edges rather than scrollWidth: the live card's decorative glow sits 1px outside the border
			const overflowing = await card.evaluate((el) => {
				const right = el.getBoundingClientRect().right;
				return [...el.querySelectorAll('*')]
					.filter((child) => child.getBoundingClientRect().right > right + 0.5)
					.map((child) => child.textContent?.trim());
			});
			expect(overflowing).toEqual([]);
		}

		// On phone width ServerFilterBar switches to a full-width trigger + bottom sheet with no horizontal overflow
		const mobilePickerTrigger = page.getByTestId('server-filter-trigger');
		await expect(mobilePickerTrigger).toBeVisible();
		const mobileOverflow = await page.evaluate(
			() => document.documentElement.scrollWidth - document.documentElement.clientWidth
		);
		expect(mobileOverflow).toBe(0);
		await mobilePickerTrigger.click();
		const pickerSheet = page.getByRole('dialog');
		await expect(pickerSheet.getByText('Filter by Server')).toBeVisible();
		await pickerSheet.getByRole('option', { name: /Studio Jellyfin/i }).click();
		await expect(pickerSheet).not.toBeVisible();
		await expect(mobilePickerTrigger).toContainText('Studio Jellyfin');
		await expect(jfCard).toBeVisible();
		await expect(plexCard).toHaveCount(0);
		await mobilePickerTrigger.click();
		await pickerSheet.getByRole('option', { name: /All Servers/i }).click();
		await expect(pickerSheet).not.toBeVisible();
		await expect(plexCard).toBeVisible();
		await expect(jfCard).toBeVisible();

		await page.setViewportSize({ width: 1280, height: 720 });

		// Verify Jellyfin poster image actually loaded through Miru's artwork proxy
		const jfPosterImg = jfCard.locator('img').first();
		await expect(jfPosterImg).toBeVisible();
		await expect
			.poll(async () => jfPosterImg.evaluate((img: HTMLImageElement) => img.complete && img.naturalWidth > 0))
			.toBe(true);

		// Filter live streams with ServerFilterBar
		const serverFilter = page.getByRole('group', { name: 'Filter by media server' });
		await expect(serverFilter).toBeVisible();

		await serverFilter.getByRole('button', { name: /Studio Jellyfin/i }).click();
		await expect(jfCard).toBeVisible();
		await expect(plexCard).toHaveCount(0);

		await serverFilter.getByRole('button', { name: /Miru Lab Plex/i }).click();
		await expect(plexCard).toBeVisible();
		await expect(jfCard).toHaveCount(0);

		await serverFilter.getByRole('button', { name: 'All Servers' }).click();
		await expect(plexCard).toBeVisible();
		await expect(jfCard).toBeVisible();

		// Terminate Jellyfin active stream via UI sheet and verify backend calls /Message + /Playing/Stop
		await jfCard.getByRole('button', { name: 'Terminate' }).click();
		const dialog = page.getByRole('dialog');
		await expect(dialog.getByText('Terminate Active Stream')).toBeVisible();
		await dialog.getByPlaceholder(/Optional message shown/i).fill('Please lower Jellyfin bitrate');
		await dialog.getByRole('button', { name: 'Terminate Stream' }).click();
		await expect(dialog).not.toBeVisible();

		await expect(page.getByRole('heading', { name: 'Active Streams (1)' })).toBeVisible({ timeout: 6_000 });
		await expect(jfCard).toHaveCount(0);
		expect(mockJellyfin.getTerminatedSessions()).toEqual([
			{ sessionId: 'ms-jf-1', message: 'Please lower Jellyfin bitrate' }
		]);

		// Stop Plex stream too so both plays are recorded in history for the next test
		mockPlex.setActiveSessions([]);
		mockPlex.pushPlayingNotification(plexSession.sessionKey, plexSession.ratingKey, 'stopped', 2_000_000);
		await expect(page.getByRole('heading', { name: 'Active Streams (0)' })).toBeVisible({ timeout: 6_000 });
	});

	test('filters History, Libraries (with Jellyfin MediaDetailsModal), and Users across both servers', async ({ page }) => {
		await loginViaUi(page, miru.baseUrl, E2E_ADMIN_USERNAME, E2E_ADMIN_PASSWORD);
		const nav = page.getByRole('navigation', { name: 'Primary navigation' });

		// 1. History server filtering
		await nav.getByRole('link', { name: 'History' }).click();
		await expect(page).toHaveURL(`${miru.baseUrl}/history`);
		await expect(page.locator('table tbody')).toContainText('Spirited Away');
		await expect(page.locator('table tbody')).toContainText('Arrival');

		const historyFilter = page.getByRole('group', { name: 'Filter by media server' });
		await historyFilter.getByRole('button', { name: /Studio Jellyfin/i }).click();
		await expect(page.locator('table tbody')).toContainText('Arrival');
		await expect(page.locator('table tbody')).not.toContainText('Spirited Away');

		await historyFilter.getByRole('button', { name: /Miru Lab Plex/i }).click();
		await expect(page.locator('table tbody')).toContainText('Spirited Away');
		await expect(page.locator('table tbody')).not.toContainText('Arrival');

		// 2. Libraries server filtering + Jellyfin MediaDetailsModal
		await nav.getByRole('link', { name: 'Libraries' }).click();
		await expect(page).toHaveURL(`${miru.baseUrl}/libraries`);
		const librarySections = page.getByRole('region', { name: 'Library sections' });
		await expect(librarySections.getByRole('link', { name: /Jellyfin Movies/i })).toBeVisible();
		await expect(page.getByText('Movies', { exact: true }).first()).toBeVisible();

		const libFilter = page.getByRole('group', { name: 'Filter by media server' });
		await libFilter.getByRole('button', { name: /Studio Jellyfin/i }).click();
		await expect(librarySections.getByRole('link', { name: /Jellyfin Movies/i })).toBeVisible();
		await expect(librarySections.getByRole('link', { name: /Jellyfin Series/i })).toBeVisible();
		await expect(page.getByText('TV Shows', { exact: true })).toHaveCount(0);

		await librarySections.getByRole('link', { name: /Jellyfin Movies/i }).click();
		await expect(page.getByRole('button', { name: /Arrival/i }).first()).toBeVisible();
		await page.getByRole('button', { name: /Arrival/i }).first().click();
		const detailsDialog = page.getByRole('dialog');
		await expect(detailsDialog).toBeVisible();
		await expect(detailsDialog).toContainText('Arrival');
		await expect(detailsDialog).toContainText('Denis Villeneuve');
		await expect(detailsDialog).toContainText('JELLYFIN');
		await page.keyboard.press('Escape');

		// Return to Libraries overview and verify Jellyfin Episode media details modal
		await page.locator('main').getByRole('link', { name: 'Libraries' }).click();
		await expect(page).toHaveURL(`${miru.baseUrl}/libraries`);
		await libFilter.getByRole('button', { name: /Studio Jellyfin/i }).click();
		await librarySections.getByRole('link', { name: /Jellyfin Series/i }).click();
		await expect(page.getByRole('button', { name: /Dulcinea/i }).first()).toBeVisible();
		await page.getByRole('button', { name: /Dulcinea/i }).first().click();
		await expect(detailsDialog).toBeVisible();
		await expect(detailsDialog).toContainText('Dulcinea');
		await expect(detailsDialog).toContainText('The Expanse');
		await page.keyboard.press('Escape');

		// 3. Users server filtering (both Plex alice and Jellyfin alice present and disambiguated)
		await nav.getByRole('link', { name: 'Users' }).click();
		await expect(page).toHaveURL(`${miru.baseUrl}/users`);
		await expect(page.getByTestId('user-card').filter({ hasText: /diana/i })).toBeVisible();
		await expect(page.getByTestId('user-card').filter({ hasText: /@alice/i })).toHaveCount(2);

		const usersFilter = page.getByRole('group', { name: 'Filter by media server' });
		await usersFilter.getByRole('button', { name: /Studio Jellyfin/i }).click();
		await expect(page.getByTestId('user-card').filter({ hasText: /diana/i })).toBeVisible();
		await expect(page.getByTestId('user-card').filter({ hasText: /@alice/i })).toHaveCount(1);
		await expect(page.getByTestId('user-card').filter({ hasText: /Bob Viewer/i })).toHaveCount(0);
	});

	test('shows dual-server WS readiness in Admin and enforces RBAC disambiguation for identically named Plex & Jellyfin users', async ({
		page,
		browser
	}) => {
		const adminCookie = await miru.apiLogin(E2E_ADMIN_USERNAME, E2E_ADMIN_PASSWORD);
		const users = await miru.apiGetUsers(adminCookie);
		const jfAlice = users.find((u) => u.username === 'alice' && u.serverType === 'jellyfin');
		const plexAlice = users.find((u) => u.username === 'alice' && u.serverType === 'plex');
		expect(jfAlice).toBeTruthy();
		expect(plexAlice).toBeTruthy();
		expect(jfAlice!.id).not.toBe(plexAlice!.id);

		await loginViaUi(page, miru.baseUrl, E2E_ADMIN_USERNAME, E2E_ADMIN_PASSWORD);
		const nav = page.getByRole('navigation', { name: 'Primary navigation' });
		await nav.getByRole('link', { name: 'Admin' }).click();
		await expect(page).toHaveURL(`${miru.baseUrl}/admin`);

		// Verify both Plex and Jellyfin cards appear with Live updates and Managed by config
		const serversSection = page.locator('section').filter({ hasText: 'Media Servers & Readiness' });
		const plexCard = serversSection.locator('> div > div').filter({ hasText: 'Miru Lab Plex' });
		const jfCard = serversSection.locator('> div > div').filter({ hasText: 'Studio Jellyfin' });
		await expect(plexCard).toContainText('Plex');
		await expect(plexCard).toContainText('Managed by config');
		await expect(plexCard).toContainText('Live updates');
		await expect(jfCard).toContainText('Jellyfin');
		await expect(jfCard).toContainText('Managed by config');
		await expect(jfCard).toContainText('Live updates');

		// Create scoped USER linked ONLY to Jellyfin's alice (leaving Plex's alice unlinked)
		await miru.apiCreateAccount(adminCookie, {
			username: 'jf_only_alice',
			password: SCOPED_USER_PASSWORD,
			role: 'USER',
			linkedMediaUserIds: [jfAlice!.id]
		});

		await nav.getByRole('link', { name: 'Users' }).click();
		await expect(page).toHaveURL(`${miru.baseUrl}/users`);
		const jfOnlyCard = page.getByTestId('user-card').filter({ hasText: '@jf_only_alice' });
		await expect(jfOnlyCard).toBeVisible();
		await jfOnlyCard.getByRole('button', { name: /Manage/ }).click();
		const linkDialog = page.getByRole('dialog');
		await linkDialog
			.getByRole('tablist', { name: 'Manage account sections' })
			.getByRole('tab', { name: /Media Links/i })
			.click();
		await expect(linkDialog).toContainText('JELLYFIN');
		await expect(linkDialog).toContainText('PLEX');
		await page.keyboard.press('Escape');
		await expect(linkDialog).not.toBeVisible();

		// Verify jf_only_alice sees ONLY Jellyfin history ("Arrival"), Jellyfin libraries, and Studio Jellyfin server status — never Miru Lab Plex
		const scopedCtx = await browser.newContext();
		try {
			const scopedPage = await scopedCtx.newPage();
			await loginViaUi(scopedPage, miru.baseUrl, 'jf_only_alice', SCOPED_USER_PASSWORD);
			const scopedNav = scopedPage.getByRole('navigation', { name: 'Primary navigation' });

			const scopedServersResp = await scopedPage.request.get(`${miru.baseUrl}/api/v1/servers`);
			expect(scopedServersResp.status()).toBe(200);
			const scopedServersBody = (await scopedServersResp.json()) as {
				servers: Array<{ id: string; name: string; serverType: string }>;
			};
			expect(scopedServersBody.servers).toHaveLength(1);
			expect(scopedServersBody.servers[0].name).toBe('Studio Jellyfin');
			expect(scopedServersBody.servers[0].serverType).toBe('jellyfin');

			await expect(scopedPage.getByTestId('sidebar-server-status')).toHaveCount(0);
			await expect(scopedPage.getByTestId('live-connection-status')).toContainText('Studio Jellyfin');
			await expect(scopedPage.getByTestId('live-connection-status')).not.toContainText('Miru Lab Plex');
			await expect(scopedPage.getByRole('group', { name: 'Filter by media server' })).toHaveCount(0);

			await scopedNav.getByRole('link', { name: 'History' }).click();
			await expect(scopedPage.getByRole('group', { name: 'Filter by media server' })).toHaveCount(0);
			await expect(scopedPage.locator('table thead th', { hasText: /^User$/i })).toHaveCount(0);
			await expect(scopedPage.locator('table tbody')).toContainText('Arrival');
			await expect(scopedPage.locator('table tbody')).not.toContainText('Spirited Away');

			await scopedNav.getByRole('link', { name: 'Libraries' }).click();
			await expect(scopedPage.getByRole('group', { name: 'Filter by media server' })).toHaveCount(0);
			await expect(scopedPage.getByRole('link', { name: /Jellyfin Movies/i })).toBeVisible();
			await expect(scopedPage.getByText('TV Shows', { exact: true })).toHaveCount(0);
			await expect(scopedPage.getByText(/Proxied via/)).toHaveCount(0);
		} finally {
			await scopedCtx.close();
		}
	});

	test('keeps merged multi-server user profile mounted without loading flashes across server and range switches', async ({
		page
	}) => {
		await loginViaUi(page, miru.baseUrl, E2E_ADMIN_USERNAME, E2E_ADMIN_PASSWORD);

		const usersResp = await page.request.get(`${miru.baseUrl}/api/v1/users?merged=false`);
		expect(usersResp.status()).toBe(200);
		const unmerged = ((await usersResp.json()) as {
			users: Array<{ id: string; username: string; serverType?: string | null }>;
		}).users;
		const jfAlice = unmerged.find((u) => u.username === 'alice' && u.serverType === 'jellyfin');
		const plexAlice = unmerged.find((u) => u.username === 'alice' && u.serverType === 'plex');
		expect(jfAlice).toBeTruthy();
		expect(plexAlice).toBeTruthy();

		const accountsResp = await page.request.get(`${miru.baseUrl}/api/v1/admin/accounts`);
		expect(accountsResp.status()).toBe(200);
		const accounts = ((await accountsResp.json()) as {
			accounts: Array<{ id: string; username: string }>;
		}).accounts;
		const aliceAccount = accounts.find((a) => a.username === 'jf_only_alice');
		expect(aliceAccount).toBeTruthy();

		const linkResp = await page.request.put(`${miru.baseUrl}/api/v1/admin/accounts/${aliceAccount!.id}/media-users`, {
			data: { linkedMediaUserIds: [jfAlice!.id, plexAlice!.id] }
		});
		expect(linkResp.status()).toBe(200);

		await page.goto(`${miru.baseUrl}/users/${aliceAccount!.id}`);
		await expect(page.getByText(/Linked across 2 servers/)).toBeVisible();
		await expect(page.getByRole('heading', { name: 'Plays Per Day (30d)' })).toBeVisible();
		await expect(page.getByRole('heading', { name: 'Year in Review' })).toBeVisible();
		await expect(page.getByText(/Loading .* Year in Review/)).toHaveCount(0);

		// Add a realistic 60ms delay to profile/stats/wrapped fetches so any intermediate loading flash would render
		await page.route('**/api/v1/users/**', async (route) => {
			await new Promise((r) => setTimeout(r, 60));
			await route.continue();
		});
		await page.route('**/api/v1/stats/wrapped/**', async (route) => {
			await new Promise((r) => setTimeout(r, 60));
			await route.continue();
		});

		// Observe main for any loading-placeholder flash or heading unmount/remount
		await page.evaluate(() => {
			const main = document.querySelector('main')!;
			const w = window as unknown as {
				__initialProfileHeading?: Element | null;
				__profileLoadingFlashes?: string[];
				__profileObserver?: MutationObserver;
			};
			w.__initialProfileHeading = main.querySelector('h1');
			w.__profileLoadingFlashes = [];
			const observer = new MutationObserver(() => {
				const text = main.textContent ?? '';
				if (/Loading user profile|Loading .* Year in Review/.test(text)) {
					w.__profileLoadingFlashes!.push(text.slice(0, 120));
				}
			});
			observer.observe(main, { childList: true, subtree: true, characterData: true });
			w.__profileObserver = observer;
		});

		const serverFilter = page.getByRole('group', { name: 'Filter by media server' });
		const rangeGroup = page.getByRole('radiogroup', { name: 'Time range' });
		const recentPlaysSection = page.locator('section').filter({
			has: page.getByRole('heading', { name: 'Recent Plays' })
		});

		// Switch servers on a merged account (server-scoped detail.user.id differs from route accountId)
		await serverFilter.getByRole('button', { name: /Studio Jellyfin/i }).click();
		await expect(recentPlaysSection).toContainText('Arrival');
		await expect(recentPlaysSection).not.toContainText('Spirited Away');

		await serverFilter.getByRole('button', { name: /Miru Lab Plex/i }).click();
		await expect(recentPlaysSection).toContainText('Spirited Away');
		await expect(recentPlaysSection).not.toContainText('Arrival');

		await serverFilter.getByRole('button', { name: 'All Servers' }).click();
		await expect(recentPlaysSection).toContainText('Spirited Away');
		await expect(recentPlaysSection).toContainText('Arrival');

		// Switch ranges across 7d, 90d, all, 30d
		await rangeGroup.getByRole('radio', { name: '90d' }).click();
		await expect(page.getByRole('heading', { name: 'Plays Per Day (90d)' })).toBeVisible();

		await rangeGroup.getByRole('radio', { name: 'all' }).click();
		await expect(page.getByRole('heading', { name: 'Plays Per Month (all)' })).toBeVisible();

		await rangeGroup.getByRole('radio', { name: '7d' }).click();
		await expect(page.getByRole('heading', { name: 'Plays Per Day (7d)' })).toBeVisible();

		await rangeGroup.getByRole('radio', { name: '30d' }).click();
		await expect(page.getByRole('heading', { name: 'Plays Per Day (30d)' })).toBeVisible();

		const result = await page.evaluate(() => {
			const w = window as unknown as {
				__initialProfileHeading?: Element | null;
				__profileLoadingFlashes?: string[];
				__profileObserver?: MutationObserver;
			};
			w.__profileObserver?.disconnect();
			const currentHeading = document.querySelector('main h1');
			return {
				loadingFlashes: w.__profileLoadingFlashes ?? [],
				headingPreserved: Boolean(w.__initialProfileHeading) && currentHeading === w.__initialProfileHeading
			};
		});

		expect(result.loadingFlashes).toEqual([]);
		expect(result.headingPreserved).toBe(true);
	});

	// Runs last: it stops the mock Jellyfin server to simulate an outage
	test('shows per-server status in the sidebar and mobile header, and marks only the server that goes down as Offline', async ({
		page
	}) => {
		test.setTimeout(120_000);
		await loginViaUi(page, miru.baseUrl, E2E_ADMIN_USERNAME, E2E_ADMIN_PASSWORD);

		const sidebar = page.getByTestId('sidebar-server-status');
		const plexRow = sidebar.locator('li').filter({ hasText: 'Miru Lab Plex' });
		const jfRow = sidebar.locator('li').filter({ hasText: 'Studio Jellyfin' });
		await expect(plexRow).toHaveAttribute('data-status', 'live');
		await expect(jfRow).toHaveAttribute('data-status', 'live');
		await expect(plexRow.locator('[data-server-glyph="plex"]')).toBeVisible();
		await expect(jfRow.locator('[data-server-glyph="jellyfin"]')).toBeVisible();
		await expect(plexRow).toContainText('(Plex)');
		await expect(jfRow).toContainText('(Jellyfin)');
		await expect(sidebar).toContainText('Live updates');
		await expect(page.getByText(/\d+\/\d+ Servers/)).toHaveCount(0);

		const jellyfinPort = mockJellyfin.port;
		const jellyfinApiKey = mockJellyfin.apiKey;
		const jellyfinMachineId = mockJellyfin.machineId;
		await mockJellyfin.stop();

		// Consecutive reconcile failures (3-failure reachability hysteresis + backoff) + SSE server_status
		// push should flip Jellyfin to Offline automatically without refreshing or visibilitychange.
		await expect(jfRow).toHaveAttribute('data-status', 'offline', { timeout: 25_000 });
		await expect(jfRow).toContainText('Offline');
		await expect(plexRow).toHaveAttribute('data-status', 'live');
		await expect(sidebar.getByTestId('live-connection-status')).toHaveAttribute('data-status', 'connected');

		await page.setViewportSize({ width: 375, height: 800 });
		const mobileTrigger = page.getByRole('button', { name: /Media server status:/ });
		await expect(mobileTrigger).toHaveAttribute(
			'aria-label',
			'1/2 up. Media server status: Miru Lab Plex Live, Studio Jellyfin Offline'
		);
		await mobileTrigger.click();
		const popoverList = page.getByRole('dialog').getByRole('list', { name: 'Media server status' });
		await expect(popoverList.locator('li[data-status="offline"]')).toContainText('Studio Jellyfin');
		await expect(popoverList.locator('li[data-status="live"]')).toContainText('Miru Lab Plex');

		// Restart Jellyfin on the same port and verify the sidebar recovers to Live automatically via SSE
		await page.keyboard.press('Escape');
		await page.setViewportSize({ width: 1280, height: 800 });
		mockJellyfin = await startMockJellyfinServer({
			port: jellyfinPort,
			apiKey: jellyfinApiKey,
			serverName: 'Studio Jellyfin',
			machineId: jellyfinMachineId
		});
		await expect(jfRow).toHaveAttribute('data-status', 'live', { timeout: 25_000 });
		await expect(jfRow).toContainText('Live');
		await expect(plexRow).toHaveAttribute('data-status', 'live');
	});
});
