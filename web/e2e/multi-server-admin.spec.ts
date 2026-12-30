import { expect, test } from '@playwright/test';
import { startMockJellyfinServer, type MockJellyfinServer } from './helpers/mock-jellyfin';
import { startMockPlexServer, type MockPlexServer } from './helpers/mock-plex';
import {
	E2E_ADMIN_PASSWORD,
	E2E_ADMIN_USERNAME,
	loginViaUi,
	startMiruServer,
	type MiruServer
} from './helpers/miru-server';
import { createTautulliFixture, type TautulliFixture } from './helpers/tautulli-fixture';

test.describe.serial('Multi-server Admin UI, slugs, server limit & disambiguation (MRU-62 + MRU-118)', () => {
	let mockPlex1: MockPlexServer;
	let mockPlex2: MockPlexServer;
	let mockJf1: MockJellyfinServer;
	let mockJf2: MockJellyfinServer;
	let miru: MiruServer;
	let fixture: TautulliFixture;

	test.beforeAll(async () => {
		// Two Plex servers with IDENTICAL display names ("Media Server") to test duplicate-name disambiguation!
		mockPlex1 = await startMockPlexServer({
			serverName: 'Media Server',
			machineId: 'e2e-multi-plex-1',
			token: 'e2e-plex-token-1',
			autoAuthorizeAfterPolls: 1
		});
		mockPlex2 = await startMockPlexServer({
			serverName: 'Media Server',
			machineId: 'e2e-multi-plex-2',
			token: 'e2e-plex-token-2'
		});
		mockPlex1.setAdditionalOAuthResources([
			{
				name: mockPlex2.serverName,
				machineId: mockPlex2.machineId,
				baseUrl: mockPlex2.baseUrl,
				port: mockPlex2.port,
				token: mockPlex2.token
			}
		]);
		mockJf1 = await startMockJellyfinServer({
			serverName: 'Studio Jellyfin',
			machineId: 'e2e-multi-jf-1',
			apiKey: 'e2e-jf-key-1'
		});
		mockJf2 = await startMockJellyfinServer({
			serverName: 'Backup Jellyfin',
			machineId: 'e2e-multi-jf-2',
			apiKey: 'e2e-jf-key-2'
		});
		fixture = createTautulliFixture();

		// Start with 1 env-managed Plex server (MEDIA_SERVER_PLEX_*), max 4 servers, and Tautulli compat API enabled
		miru = await startMiruServer({
			mockPlex: mockPlex1,
			extraEnv: {
				MIRU_MAX_MEDIA_SERVERS: '4',
				ENABLE_TAUTULLI_COMPAT_API: 'true'
			}
		});
		await mockPlex1.waitForWsClient();
	});

	test.afterAll(async () => {
		fixture?.cleanup();
		await miru?.stop();
		await mockJf2?.stop();
		await mockJf1?.stop();
		await mockPlex2?.stop();
		await mockPlex1?.stop();
	});

	test('adds 2nd Plex (OAuth) & 2 Jellyfin servers (Quick Connect + manual), enforces maxServers limit, edits slug, disambiguates duplicate names, imports targeting a chosen Plex server, and disconnects/removes independently', async ({
		page,
		context,
		request
	}) => {
		test.setTimeout(150_000);
		await context.route('https://app.plex.tv/**', (route) =>
			route.fulfill({
				status: 200,
				contentType: 'text/html',
				body: '<html><body>Mock Plex Auth Tab</body></html>'
			})
		);

		await loginViaUi(page, miru.baseUrl, E2E_ADMIN_USERNAME, E2E_ADMIN_PASSWORD);

		const nav = page.getByRole('navigation', { name: 'Primary navigation' });
		await nav.getByRole('link', { name: 'Admin' }).click();
		await expect(page).toHaveURL(`${miru.baseUrl}/admin`);

		const serversSection = page.locator('section').filter({ hasText: 'Media Servers & Readiness' });

		// 1. Env-managed Plex #1 displays Env-managed badge (no duplicate Environment pill), persistent slug, copyable /tautulli/<slug>, and only allows Manage libraries in overflow menu
		const envPlexRow = serversSection.getByTestId('admin-server-row').first();
		await expect(envPlexRow).toContainText('Media Server');
		await expect(envPlexRow).toContainText('Env-managed');
		await expect(envPlexRow).not.toContainText('Environment');
		await expect(envPlexRow.getByTestId('server-tautulli-base-path')).toHaveText('/tautulli/media-server');
		await envPlexRow.getByRole('button', { name: /More actions/i }).click();
		await expect(page.getByRole('menuitem', { name: 'Manage libraries…' })).toBeVisible();
		await expect(page.getByRole('menuitem', { name: 'Edit server' })).toHaveCount(0);
		await expect(page.getByRole('menuitem', { name: 'Disconnect' })).toHaveCount(0);
		await expect(page.getByRole('menuitem', { name: 'Remove' })).toHaveCount(0);
		await page.keyboard.press('Escape');
		await expect(serversSection).toContainText('1/4 active');

		// 2. Add 2nd Plex server via Plex OAuth — Plex #1 is greyed out as Already connected; set custom slug "plex-second"
		await serversSection.getByRole('button', { name: 'Add Server' }).click();
		const dialog = page.getByRole('dialog');
		await expect(dialog.getByRole('heading', { name: 'Add Media Server' })).toBeVisible();
		await dialog.getByRole('button', { name: 'Continue' }).click();

		await expect(dialog.getByText('1. Select Plex Server')).toBeVisible({ timeout: 15_000 });
		const alreadyConnectedBtn = dialog.locator('button[data-already-connected="true"]');
		await expect(alreadyConnectedBtn).toHaveCount(1);
		await expect(alreadyConnectedBtn).toBeDisabled();
		await expect(alreadyConnectedBtn).toContainText('Already connected');

		await dialog.getByLabel(/Custom Slug/i).fill('plex-second');
		await dialog.getByRole('button', { name: 'Continue to Libraries' }).click();
		await expect(dialog.getByRole('button', { name: 'Save & Connect Server' })).toBeVisible({ timeout: 15_000 });
		await dialog.getByRole('button', { name: 'Save & Connect Server' }).click();
		await expect(dialog.getByText('Media Server Connected')).toBeVisible({ timeout: 15_000 });
		await dialog.getByRole('button', { name: 'Done' }).click();
		await expect(dialog).not.toBeVisible();

		await mockPlex2.waitForWsClient(15_000);
		await expect(serversSection).toContainText('2/4 active');
		const plex2Row = serversSection.getByTestId('admin-server-row').filter({ hasText: 'plex-second' });
		await expect(plex2Row).toContainText('Connected');
		await expect(plex2Row.getByTestId('server-tautulli-base-path')).toHaveText('/tautulli/plex-second');

		// 3. Add 1st Jellyfin server via Quick Connect
		await serversSection.getByRole('button', { name: 'Add Server' }).click();
		await dialog.getByRole('radio', { name: /Jellyfin/i }).click();
		await dialog.getByRole('button', { name: 'Continue' }).click();
		await dialog.getByLabel('Jellyfin Server URL').fill(mockJf1.baseUrl);
		await dialog.getByRole('button', { name: 'Connect', exact: true }).click();
		await expect(dialog.getByTestId('jellyfin-qc-code')).toBeVisible();
		mockJf1.approveQuickConnect({ isAdministrator: true, userName: 'alice' });
		await expect(dialog.getByRole('button', { name: 'Save & Connect Server' })).toBeVisible({ timeout: 15_000 });
		await dialog.getByRole('button', { name: 'Save & Connect Server' }).click();
		await expect(dialog.getByText('Studio Jellyfin Connected')).toBeVisible({ timeout: 15_000 });
		await dialog.getByRole('button', { name: 'Done' }).click();
		await expect(dialog).not.toBeVisible();
		await mockJf1.waitForWsClient(15_000);
		await expect(serversSection).toContainText('3/4 active');

		// 4. Add 2nd Jellyfin server via Manual API Key Connect -> hits maxServers limit (4/4)
		await serversSection.getByRole('button', { name: 'Add Server' }).click();
		await dialog.getByRole('radio', { name: /Jellyfin/i }).click();
		await dialog.getByRole('radio', { name: /Manual API Key Connect/i }).click();
		await dialog.getByRole('button', { name: 'Continue' }).click();
		await dialog.getByLabel('Jellyfin Server URL').fill(mockJf2.baseUrl);
		await dialog.getByLabel('Jellyfin API Key').fill(mockJf2.apiKey);
		await dialog.getByLabel(/Custom Slug/i).fill('jf-backup');
		await dialog.getByRole('button', { name: 'Continue to Libraries' }).click();
		await expect(dialog.getByRole('button', { name: 'Save & Connect Server' })).toBeVisible({ timeout: 15_000 });
		await dialog.getByRole('button', { name: 'Save & Connect Server' }).click();
		await expect(dialog.getByText('Backup Jellyfin Connected')).toBeVisible({ timeout: 15_000 });
		await dialog.getByRole('button', { name: 'Done' }).click();
		await expect(dialog).not.toBeVisible();
		await mockJf2.waitForWsClient(15_000);

		// 5. Server limit reached (4/4): Add server disabled + explanation banner visible
		await expect(serversSection).toContainText('4/4 active');
		await expect(serversSection.getByTestId('server-limit-banner')).toContainText('Miru monitors up to 4 servers');
		await expect(serversSection.getByRole('button', { name: 'Add Server' })).toBeDisabled();

		// 6. Edit stored Plex #2's slug with inline validation, then verify updated /tautulli/{slug} responds live
		await plex2Row.getByRole('button', { name: 'More actions for Media Server' }).click();
		await page.getByRole('menuitem', { name: 'Edit server' }).click();
		await expect(dialog.getByRole('heading', { name: 'Edit Server · Media Server' })).toBeVisible();

		const slugInput = dialog.getByLabel('Server Slug');
		await slugInput.fill('tautulli');
		await expect(dialog).toContainText('reserved');
		await expect(dialog.getByRole('button', { name: 'Save Changes' })).toBeDisabled();

		await slugInput.fill('plex-cinema');
		await expect(dialog.getByRole('button', { name: 'Save Changes' })).toBeEnabled();
		await dialog.getByRole('button', { name: 'Save Changes' }).click();
		await expect(dialog).not.toBeVisible();

		const renamedPlex2Row = serversSection.getByTestId('admin-server-row').filter({ hasText: 'plex-cinema' });
		await expect(renamedPlex2Row.getByTestId('server-tautulli-base-path')).toHaveText('/tautulli/plex-cinema');

		// Verify MRU-118 per-server Tautulli API works at /tautulli/plex-cinema/api/v2 (and bare /api/v2 returns 404)
		const cookie = await miru.apiLogin(E2E_ADMIN_USERNAME, E2E_ADMIN_PASSWORD);
		const keyRes = await request.post(`${miru.baseUrl}/api/v1/admin/api-keys`, {
			headers: { Cookie: cookie },
			data: { name: 'e2e-tautulli', role: 'ADMIN' }
		});
		expect(keyRes.ok()).toBe(true);
		const { rawKey } = (await keyRes.json()) as { rawKey: string };

		const tautulliOk = await request.get(
			`${miru.baseUrl}/tautulli/plex-cinema/api/v2?cmd=status&apikey=${encodeURIComponent(rawKey)}`
		);
		expect(tautulliOk.status()).toBe(200);
		expect((await tautulliOk.json()).response.result).toBe('success');

		const legacyV2 = await request.get(`${miru.baseUrl}/api/v2?cmd=status&apikey=${encodeURIComponent(rawKey)}`);
		expect(legacyV2.status()).toBe(404);

		// 7. Duplicate-name disambiguation appears in Sidebar without page reload and on Live ServerFilterBar
		const sidebarStatus = page.getByTestId('sidebar-server-status');
		await expect(sidebarStatus).toContainText('(media-server)');
		await expect(sidebarStatus).toContainText('(plex-cinema)');
		await expect(sidebarStatus).toContainText('Studio Jellyfin');
		await expect(sidebarStatus).toContainText('Backup Jellyfin');

		await nav.getByRole('link', { name: 'Live' }).click();
		await expect(page).toHaveURL(`${miru.baseUrl}/`);
		// With 4 servers, desktop ServerFilterBar uses the popover picker
		await page.getByTestId('server-filter-trigger').click();
		await expect(page.getByRole('option', { name: /Media Server.*\(media-server\)/ })).toBeVisible();
		await expect(page.getByRole('option', { name: /Media Server.*\(plex-cinema\)/ })).toBeVisible();
		await page.keyboard.press('Escape');

		// 8. Tautulli Import tab shows Target Plex Server selector with both disambiguated Plex servers
		await nav.getByRole('link', { name: 'Admin' }).click();
		await page.getByRole('tab', { name: 'Import' }).click();
		await page.getByRole('tablist', { name: 'History import and cleanup' }).getByRole('tab', { name: 'Tautulli' }).click();
		const importSection = page.locator('section').filter({ hasText: 'Import from Tautulli' });
		await expect(importSection).toContainText('Target Plex Server');
		await importSection.locator('#tautulli-target-server').click();
		await page.getByRole('option', { name: 'Media Server (plex-cinema)' }).click();
		await importSection.locator('input[type="file"]').setInputFiles(fixture.filePath);
		await importSection.getByRole('button', { name: 'Dry Run Preview' }).click();
		await expect(importSection).toContainText('Dry-run preview', { timeout: 15_000 });
		await expect(importSection).toContainText('Server: Media Server (plex-cinema)');

		// 9. Independently Disconnect & Remove Backup Jellyfin without affecting Studio Jellyfin or Plex servers -> limit clears
		await page.getByRole('tab', { name: 'Servers' }).click();
		const jf2Row = serversSection.getByTestId('admin-server-row').filter({ hasText: 'Backup Jellyfin' });
		await jf2Row.getByRole('button', { name: 'More actions for Backup Jellyfin' }).click();
		await page.getByRole('menuitem', { name: 'Disconnect' }).click();
		await dialog.getByRole('button', { name: 'Disconnect Server' }).click();
		await expect(dialog).not.toBeVisible();

		await expect(serversSection).toContainText('3/4 active');
		await expect(serversSection.getByRole('button', { name: 'Add Server' })).toBeEnabled();
		await expect(serversSection.getByTestId('admin-server-row').filter({ hasText: 'Studio Jellyfin' })).toContainText(
			'Connected'
		);

		await jf2Row.getByRole('button', { name: 'More actions for Backup Jellyfin' }).click();
		await page.getByRole('menuitem', { name: 'Remove' }).click();
		await dialog.getByPlaceholder('Backup Jellyfin').fill('Backup Jellyfin');
		await dialog.getByRole('button', { name: 'Remove Server & Data' }).click();
		await expect(dialog).not.toBeVisible();

		await expect(serversSection.getByTestId('admin-server-row').filter({ hasText: 'Backup Jellyfin' })).toHaveCount(0);
		await expect(serversSection.getByTestId('admin-server-row').filter({ hasText: 'Studio Jellyfin' })).toHaveCount(1);
		await expect(serversSection.getByTestId('admin-server-row').filter({ hasText: 'plex-cinema' })).toHaveCount(1);
	});
});
