import { expect, test } from '@playwright/test';
import { testPassword } from '../src/testing/testCredentials';
import { startMockJellyfinServer, type MockJellyfinServer } from './helpers/mock-jellyfin';
import { startMockPlexServer, type MockPlexServer } from './helpers/mock-plex';
import { startMockSiloServer, type MockSiloServer } from './helpers/mock-silo';
import {
	E2E_ADMIN_PASSWORD,
	E2E_ADMIN_USERNAME,
	loginViaUi,
	startMiruServer,
	type MiruServer
} from './helpers/miru-server';

const VIEWER_ONE_PASSWORD = testPassword({ seed: 'self-link-e2e-viewer-1' });
const VIEWER_TWO_PASSWORD = testPassword({ seed: 'self-link-e2e-viewer-2' });
const VIEWER_THREE_PASSWORD = testPassword({ seed: 'self-link-e2e-viewer-3' });

test.describe.serial('Self-service media account linking (Jellyfin, Silo, Plex, conflict & lock)', () => {
	let mockPlex: MockPlexServer;
	let mockSilo: MockSiloServer;
	let mockJellyfin: MockJellyfinServer;
	let miru: MiruServer;

	test.beforeAll(async () => {
		mockPlex = await startMockPlexServer({
			serverName: 'Miru Lab Plex',
			machineId: 'e2e-plex-self-link-001',
			autoAuthorizeAfterPolls: 0
		});
		mockSilo = await startMockSiloServer({
			serverName: 'Household Silo',
			serverId: 'e2e-silo-self-link-001'
		});
		mockJellyfin = await startMockJellyfinServer({
			serverName: 'Studio Jellyfin',
			machineId: 'e2e-jf-self-link-001'
		});

		miru = await startMiruServer({
			mockPlex,
			mockSilo,
			extraEnv: {
				MEDIA_SERVER_PLEX_ALLOW_SELF_LINKING: 'true',
				MEDIA_SERVER_SILO_ALLOW_SELF_LINKING: 'true',
				MEDIA_SERVER_SILO_EXTERNAL_URL: mockSilo.baseUrl
			}
		});

		const adminCookie = await miru.apiLogin(E2E_ADMIN_USERNAME, E2E_ADMIN_PASSWORD);

		// Connect Jellyfin as a DB-managed server (initially allowSelfLinking=false, externalUrl=null)
		// so Scenario 1 exercises the real Admin -> Servers -> Edit UI toggle, blank-URL hint, and badge.
		const connectRes = await fetch(`${miru.baseUrl}/api/v1/admin/servers/connect`, {
			method: 'POST',
			headers: {
				'Content-Type': 'application/json',
				Cookie: adminCookie
			},
			body: JSON.stringify({
				serverType: 'jellyfin',
				baseUrl: mockJellyfin.baseUrl,
				token: mockJellyfin.apiKey,
				name: 'Studio Jellyfin'
			})
		});
		if (!connectRes.ok) {
			throw new Error(`Failed to connect Jellyfin server: HTTP ${connectRes.status} ${await connectRes.text()}`);
		}

		// Wait until all 8 synced users across Plex (3), Silo (3), and Jellyfin (2) are persisted.
		const syncedUsers = await miru.waitForUsers(adminCookie, 8);
		const externalIds = new Set(syncedUsers.map((u) => u.externalUserId));
		for (const requiredId of ['jf-u-diana', 'silo-prof-maya', 'silo-prof-leo', 'silo-prof-dad', '1002']) {
			if (!externalIds.has(requiredId)) {
				throw new Error(`Expected synced media user '${requiredId}' in roster, got: ${[...externalIds].join(', ')}`);
			}
		}

		await miru.apiCreateAccount(adminCookie, {
			username: 'viewer_one',
			password: VIEWER_ONE_PASSWORD,
			email: 'viewer-one@example.test',
			role: 'USER',
			linkedMediaUserIds: []
		});
		await miru.apiCreateAccount(adminCookie, {
			username: 'viewer_two',
			password: VIEWER_TWO_PASSWORD,
			email: 'viewer-two@example.test',
			role: 'USER',
			linkedMediaUserIds: []
		});
		await miru.apiCreateAccount(adminCookie, {
			username: 'viewer_three',
			password: VIEWER_THREE_PASSWORD,
			email: 'viewer-three@example.test',
			role: 'USER',
			linkedMediaUserIds: []
		});
	});

	test.afterAll(async () => {
		await miru?.stop();
		await mockJellyfin?.stop();
		await mockSilo?.stop();
		await mockPlex?.stop();
	});

	test('admin enables Jellyfin self-linking in UI and unlinked viewer self-links via Jellyfin Quick Connect', async ({
		page,
		browser
	}) => {
		// 1. Admin enables self-linking for DB-connected Studio Jellyfin via Admin -> Servers -> Edit
		await loginViaUi(page, miru.baseUrl, E2E_ADMIN_USERNAME, E2E_ADMIN_PASSWORD);
		await page.getByRole('navigation', { name: 'Primary navigation' }).getByRole('link', { name: 'Admin' }).click();
		await expect(page).toHaveURL(`${miru.baseUrl}/admin`);

		const serversSection = page.locator('section').filter({ hasText: 'Media Servers & Readiness' });
		const jellyfinRow = serversSection.getByTestId('admin-server-row').filter({ hasText: 'Studio Jellyfin' });
		const siloRow = serversSection.getByTestId('admin-server-row').filter({ hasText: 'Household Silo' });
		const plexRow = serversSection.getByTestId('admin-server-row').filter({ hasText: 'Miru Lab Plex' });

		await expect(jellyfinRow).toBeVisible();
		await expect(jellyfinRow).not.toContainText('Self-linking');
		await expect(siloRow).toContainText('Self-linking');
		await expect(plexRow).toContainText('Self-linking');

		await jellyfinRow.getByRole('button', { name: 'More actions for Studio Jellyfin' }).click();
		await page.getByRole('menuitem', { name: 'Edit server' }).click();

		const editDialog = page.getByRole('dialog');
		await expect(editDialog.getByRole('heading', { name: 'Edit Server · Studio Jellyfin' })).toBeVisible();
		await expect(editDialog.getByTestId('edit-server-manual-code-hint')).toHaveCount(0);

		const selfLinkSwitch = editDialog.getByRole('switch', { name: 'Allow users to link their own accounts' });
		await selfLinkSwitch.click();
		await expect(selfLinkSwitch).toHaveAttribute('aria-checked', 'true');
		await expect(editDialog.getByTestId('edit-server-manual-code-hint')).toBeVisible();
		await expect(editDialog.getByTestId('edit-server-manual-code-hint')).toContainText(
			'Without an External URL, viewers will enter the verification code manually'
		);

		await editDialog.getByRole('button', { name: 'Save Changes' }).click();
		await expect(editDialog).not.toBeVisible();
		await expect(jellyfinRow).toContainText('Self-linking');
		await expect(serversSection.getByTestId('self-linking-warning-banner')).toHaveCount(0);

		// 2. Unlinked viewer_one logs in and self-links via Jellyfin Quick Connect from Live Activity
		const viewerContext = await browser.newContext();
		const viewerPage = await viewerContext.newPage();
		try {
			await loginViaUi(viewerPage, miru.baseUrl, 'viewer_one', VIEWER_ONE_PASSWORD);
			await expect(viewerPage.getByText('No media user linked to your account')).toBeVisible();

			const linkCta = viewerPage.getByRole('button', { name: 'Link a media server' });
			await expect(linkCta).toBeVisible();
			await linkCta.click();

			const dialog = viewerPage.getByRole('dialog');
			await expect(dialog.getByRole('heading', { name: 'Link a Media Server' })).toBeVisible();
			await dialog.getByRole('button', { name: /Studio Jellyfin/ }).click();

			const qcCode = dialog.getByTestId('self-link-qc-code');
			await expect(qcCode).toBeVisible();
			await expect(qcCode).toHaveText(/^\d{6}$/);
			await expect(dialog).toContainText('Miru (@viewer_one)');

			mockJellyfin.approveQuickConnect({ isAdministrator: false, userName: 'diana' });

			const confirmCard = dialog.getByTestId('self-link-confirm-card');
			await expect(confirmCard).toBeVisible();
			await expect(confirmCard).toContainText('Verified');
			await expect(confirmCard).toContainText('diana');
			await expect(confirmCard).toContainText('@viewer_one');
			await expect(confirmCard).toContainText('Only an administrator can change or remove links afterward.');

			await dialog.getByRole('button', { name: 'Confirm link' }).click();
			await expect(dialog).not.toBeVisible();

			// Toast appears and Live Activity unlocks without reload
			await expect(viewerPage.getByText('Media account linked')).toBeVisible();
			await expect(viewerPage.getByText(/Linked diana on Studio Jellyfin/)).toBeVisible();
			await expect(viewerPage.getByText('No media user linked to your account')).toHaveCount(0);
			await expect(viewerPage.getByRole('heading', { name: 'Live Activity' })).toBeVisible();

			// Ephemeral Quick Connect session was logged out and zero API keys were minted
			expect(mockJellyfin.getLogoutCount()).toBe(1);
			expect(mockJellyfin.getIssuedApiKeys()).toHaveLength(0);

			// Settings -> Account displays diana with Self-linked provenance badge
			await viewerPage.goto(`${miru.baseUrl}/settings`);
			await viewerPage.getByRole('tab', { name: 'Account' }).click();
			const linkedList = viewerPage.getByRole('list', { name: 'Linked media server profiles' });
			await expect(linkedList).toContainText('diana');
			await expect(linkedList).toContainText('Studio Jellyfin');
			await expect(linkedList).toContainText('Self-linked');
		} finally {
			await viewerContext.close();
		}
	});

	test('multi-server viewer links Silo Device Login from /profile with SHA-256 binding, OPENED status, multi-profile selection, and PIN exclusion notice', async ({
		page
	}) => {
		await loginViaUi(page, miru.baseUrl, 'viewer_one', VIEWER_ONE_PASSWORD);
		await page.goto(`${miru.baseUrl}/profile`);
		await expect(page).toHaveURL(`${miru.baseUrl}/profile`);

		const profileLinkedList = page.getByRole('list', { name: 'Linked media server profiles' });
		await expect(profileLinkedList).toContainText('diana');
		await expect(profileLinkedList).toContainText('Studio Jellyfin');

		const linkAnotherBtn = page.getByRole('button', { name: 'Link another server' });
		await expect(linkAnotherBtn).toBeVisible();
		await linkAnotherBtn.click();

		const dialog = page.getByRole('dialog');
		await expect(dialog.getByRole('heading', { name: 'Link a Media Server' })).toBeVisible();
		// Already linked on Jellyfin, so chooser offers Silo and Plex only
		await expect(dialog.getByRole('button', { name: /Studio Jellyfin/ })).toHaveCount(0);
		await dialog.getByRole('button', { name: /Household Silo/ }).click();

		const siloCode = dialog.getByTestId('self-link-silo-code');
		await expect(siloCode).toBeVisible();
		await expect(siloCode.locator('span > span')).toHaveText(['4821', '7730']);
		await expect(siloCode).toHaveAttribute('aria-label', 'Device login code: 4 8 2 1, 7 7 3 0');

		const openApprovalLink = dialog.getByRole('link', { name: /Open Silo approval page/ });
		await expect(openApprovalLink).toBeVisible();
		await expect(openApprovalLink).toHaveAttribute('href', `${mockSilo.baseUrl}/activate?code=48217730`);
		await expect(dialog.getByRole('button', { name: 'Copy approval link' })).toBeVisible();
		await expect(dialog.getByTestId('self-link-silo-origin')).toHaveText(mockSilo.baseUrl);
		await expect(dialog).toContainText('Miru (@viewer_one)');
		await expect(dialog).toContainText('Waiting for Silo approval…');
		expect(mockSilo.getLastStartDeviceName()).toBe('Miru (@viewer_one)');

		// Simulate viewer opening the Silo approval page -> live OPENED signal
		mockSilo.markDeviceLoginOpened();
		await expect(dialog).toContainText('Approval page opened — finish approving in Silo…');

		// Approve in Silo -> multi-profile selection (Maya, Leo) with PIN-protected Dad excluded
		mockSilo.approveDeviceLogin();

		const confirmCard = dialog.getByTestId('self-link-confirm-card');
		await expect(confirmCard).toBeVisible();
		await expect(confirmCard).toContainText('Verified');

		const mayaRadio = confirmCard.getByRole('radio', { name: /Maya/ });
		const leoRadio = confirmCard.getByRole('radio', { name: /Leo/ });
		await expect(mayaRadio).toBeVisible();
		await expect(leoRadio).toBeVisible();
		await expect(confirmCard.getByRole('radio', { name: /Dad/ })).toHaveCount(0);
		await expect(confirmCard).toContainText(
			'PIN-protected profiles were excluded from automatic linking. Ask an administrator if you need to link a PIN-protected profile.'
		);

		const confirmBtn = dialog.getByRole('button', { name: 'Confirm link' });
		await expect(confirmBtn).toBeDisabled();

		await mayaRadio.check();
		await expect(confirmBtn).toBeEnabled();
		await confirmBtn.click();
		await expect(dialog).not.toBeVisible();

		expect(mockSilo.getVerifiedBindingPollCount()).toBeGreaterThanOrEqual(2);
		expect(mockSilo.getLogoutCount()).toBe(1);

		await expect(page.getByRole('status')).toContainText('Linked Maya on Household Silo');
		await expect(profileLinkedList).toContainText('diana');
		await expect(profileLinkedList).toContainText('Maya');
		await expect(profileLinkedList).toContainText('Household Silo');
	});

	test('Plex PIN OAuth linking, generic conflict protection, admin Lock self-service linking, and zero secret leaks in logs', async ({
		page,
		browser
	}) => {
		// 1. viewer_two self-links Plex via PIN OAuth
		const viewerTwoContext = await browser.newContext();
		const viewerTwoPage = await viewerTwoContext.newPage();
		try {
			await loginViaUi(viewerTwoPage, miru.baseUrl, 'viewer_two', VIEWER_TWO_PASSWORD);
			await viewerTwoPage.getByRole('button', { name: 'Link a media server' }).click();

			const dialog = viewerTwoPage.getByRole('dialog');
			await dialog.getByRole('button', { name: /Miru Lab Plex/ }).click();

			const signInLink = dialog.getByRole('link', { name: 'Sign in with Plex' });
			await expect(signInLink).toBeVisible();
			await expect(signInLink).toHaveAttribute('href', /^https:\/\/app\.plex\.tv\/auth#\?/);
			await expect(dialog).toContainText('Plex Managed Home users');
			await expect(dialog).toContainText('Waiting for Plex authorization…');

			mockPlex.authorizePinAs({ id: 1002, username: 'bob', title: 'Bob Viewer' });

			const confirmCard = dialog.getByTestId('self-link-confirm-card');
			await expect(confirmCard).toBeVisible();
			await expect(confirmCard).toContainText('Verified');
			// MockPlex /accounts syncs Plex user 1002 with name 'bob' (verified by Plex.tv user ID 1002).
			await expect(confirmCard).toContainText(/\bbob\b/i);
			await expect(confirmCard).toContainText('@viewer_two');

			await dialog.getByRole('button', { name: 'Confirm link' }).click();
			await expect(dialog).not.toBeVisible();
			await expect(viewerTwoPage.getByText('No media user linked to your account')).toHaveCount(0);

			await viewerTwoPage.goto(`${miru.baseUrl}/profile`);
			await expect(
				viewerTwoPage.getByRole('list', { name: 'Linked media server profiles' })
			).toContainText(/\bbob\b/i);
		} finally {
			await viewerTwoContext.close();
		}

		// 2. viewer_three attempts to link diana (already owned by viewer_one) -> generic conflict, no owner leak
		const viewerThreeContext = await browser.newContext();
		const viewerThreePage = await viewerThreeContext.newPage();
		try {
			await loginViaUi(viewerThreePage, miru.baseUrl, 'viewer_three', VIEWER_THREE_PASSWORD);
			await viewerThreePage.getByRole('button', { name: 'Link a media server' }).click();

			const dialog = viewerThreePage.getByRole('dialog');
			await dialog.getByRole('button', { name: /Studio Jellyfin/ }).click();
			await expect(dialog.getByTestId('self-link-qc-code')).toBeVisible();

			mockJellyfin.approveQuickConnect({ isAdministrator: false, userName: 'diana' });

			await expect(dialog.getByText('Unable to link automatically')).toBeVisible();
			await expect(dialog.getByRole('alert')).toContainText(
				'This media profile cannot be linked automatically. Please contact an administrator for assistance.'
			);
			await expect(dialog).not.toContainText('viewer_one');
			expect(mockJellyfin.getLogoutCount()).toBe(2);

			await dialog.getByRole('button', { name: 'Close' }).click();
			await expect(dialog).not.toBeVisible();

			// 3. Admin locks self-service linking for viewer_three via Users -> Manage Account -> Access & Security
			await loginViaUi(page, miru.baseUrl, E2E_ADMIN_USERNAME, E2E_ADMIN_PASSWORD);
			await page.getByRole('navigation', { name: 'Primary navigation' }).getByRole('link', { name: 'Users' }).click();
			await expect(page).toHaveURL(`${miru.baseUrl}/users`);

			const viewerThreeCard = page.getByTestId('account-only-card').filter({ hasText: '@viewer_three' });
			await expect(viewerThreeCard).toBeVisible();
			await viewerThreeCard.getByRole('button', { name: /Manage/ }).click();

			const sheet = page.getByRole('dialog');
			await sheet.getByRole('tab', { name: 'Access & Security' }).click();
			const lockSwitch = sheet.getByRole('switch', { name: 'Lock self-service linking' });
			await lockSwitch.click();
			await expect(lockSwitch).toHaveAttribute('aria-checked', 'true');
			await sheet.getByRole('button', { name: 'Save Account Changes' }).click();
			await expect(sheet).not.toBeVisible();

			await expect(viewerThreeCard).toContainText('Self-link locked');

			// 4. viewer_three checks /profile and Settings -> Account and sees calm locked notices with no link buttons
			await viewerThreePage.goto(`${miru.baseUrl}/profile`);
			await expect(viewerThreePage.getByRole('heading', { name: 'Account not linked yet' })).toBeVisible();
			await expect(
				viewerThreePage.getByText(/Self-service account linking is locked for your account by an administrator/i)
			).toBeVisible();
			await expect(
				viewerThreePage.getByRole('button', { name: /Link a media server|Link another server/i })
			).toHaveCount(0);

			await viewerThreePage.goto(`${miru.baseUrl}/settings`);
			await viewerThreePage.getByRole('tab', { name: 'Account' }).click();
			const lockedNotice = viewerThreePage.getByTestId('settings-self-link-locked-notice');
			await expect(lockedNotice).toBeVisible();
			await expect(lockedNotice).toContainText(
				'Self-service account linking is locked for your account by an administrator.'
			);
			await expect(viewerThreePage.getByTestId('settings-self-link-options')).toHaveCount(0);
			await expect(viewerThreePage.getByRole('button', { name: /Link account/i })).toHaveCount(0);
		} finally {
			await viewerThreeContext.close();
		}

		// 5. Verify zero temporary tokens, device codes, or viewer tokens leaked into Miru server logs
		const siloTempTokens = mockSilo.getIssuedTempTokens();
		const siloDeviceCodes = mockSilo.getIssuedDeviceCodes();
		const plexViewerTokens = mockPlex.getIssuedViewerTokens();
		expect(siloTempTokens.length).toBeGreaterThan(0);
		expect(siloDeviceCodes.length).toBeGreaterThan(0);
		expect(plexViewerTokens.length).toBeGreaterThan(0);

		const allLogs = miru.logs.join('\n');
		for (const secret of [
			...siloTempTokens,
			...siloDeviceCodes,
			...plexViewerTokens,
			mockSilo.apiKey,
			mockJellyfin.apiKey,
			mockPlex.token
		]) {
			expect(allLogs).not.toContain(secret);
		}
	});
});
