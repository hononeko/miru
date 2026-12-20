import { expect, test } from '@playwright/test';
import { startMockPlexServer, type MockPlexServer } from './helpers/mock-plex';
import { startMiruServer, type MiruServer } from './helpers/miru-server';

test.describe('AUTH_MODE=none persisted admin account', () => {
	let mockPlex: MockPlexServer;
	let miru: MiruServer;

	test.beforeAll(async () => {
		mockPlex = await startMockPlexServer({ serverName: 'Home Plex' });
		miru = await startMiruServer({
			mockPlex,
			bootstrapAdmin: false,
			extraEnv: {
				AUTH_MODE: 'none',
				AUTH_ALLOW_LOCAL_LOGIN: 'false'
			}
		});
	});

	test.afterAll(async () => {
		await miru?.stop();
		await mockPlex?.stop();
	});

	test('supports profile display name, media links, preferences persistence, and API keys without login', async ({
		page
	}) => {
		// Wait for synced Plex users before opening Profile so the media-user picker is populated.
		await miru.waitForUsers('', 1);

		// Lands directly on Live Activity without login; never exposes the internal reserved username.
		await page.goto(`${miru.baseUrl}/`);
		await expect(page.getByRole('heading', { name: 'Live Activity' })).toBeVisible();
		const sidebar = page.locator('aside').first();
		await expect(sidebar).toContainText('Admin');
		await expect(sidebar).not.toContainText('__miru_noauth_admin__');
		await expect(sidebar.getByRole('button', { name: 'Sign Out' })).toHaveCount(0);

		// --- 1. /profile & /settings: Personal Hub + edit display name, link media user, persist preferences ---
		await page.goto(`${miru.baseUrl}/profile`);
		const profileHeader = page.getByTestId('page-header');
		await expect(profileHeader).toContainText('Admin');
		await expect(profileHeader).toContainText('No-auth admin');
		await expect(profileHeader).not.toContainText('__miru_noauth_admin__');
		await expect(page.getByRole('heading', { name: 'Link your media server profile' })).toBeVisible();

		// Navigate via header Settings CTA to /settings and open Account tab; Security tab is omitted in AUTH_MODE=none
		await profileHeader.getByRole('link', { name: 'Settings' }).click();
		await expect(page).toHaveURL(`${miru.baseUrl}/settings`);
		await expect(page.getByRole('tab', { name: 'Security' })).toHaveCount(0);
		await expect(page.getByRole('heading', { name: 'Security & Session' })).toHaveCount(0);
		await expect(page.getByRole('button', { name: 'Sign Out' })).toHaveCount(0);
		await page.getByRole('tab', { name: 'Account' }).click();

		const identitySection = page.getByRole('region', { name: 'Identity & Account' });
		await expect(identitySection).toBeVisible();
		await expect(identitySection).toContainText('Authentication disabled');
		await expect(identitySection).not.toContainText('__miru_noauth_admin__');

		// Update display name and verify persistence across reload
		const nameInput = identitySection.getByLabel('Display name');
		await nameInput.fill('Home Owner');
		const saveProfile = page.waitForResponse(
			(resp) => resp.url().includes('/api/v1/auth/me/profile') && resp.request().method() === 'PATCH' && resp.ok()
		);
		await identitySection.getByRole('button', { name: 'Save' }).click();
		await saveProfile;
		await expect(sidebar).toContainText('Home Owner');

		// Link a media user via "Manage Media Links" (opens ManageAccountSheet on Media Links tab with no Access & Security tab)
		await page.getByRole('button', { name: 'Manage Media Links' }).click();
		const manageDialog = page.getByRole('dialog');
		await expect(manageDialog.getByRole('heading', { name: 'Manage Admin Profile · Home Owner' })).toBeVisible();
		await expect(manageDialog.getByRole('tab', { name: /Access & Security/ })).toHaveCount(0);
		await expect(manageDialog.getByRole('tab', { name: /Media Links/ })).toHaveAttribute('aria-selected', 'true');

		// Select the first available synced Plex user and save
		const firstMediaUserButton = manageDialog.locator('button[aria-pressed="false"]').first();
		await expect(firstMediaUserButton).toBeVisible();
		await firstMediaUserButton.click();
		const saveLinks = page.waitForResponse(
			(resp) => resp.url().includes('/media-users') && resp.request().method() === 'PUT' && resp.ok()
		);
		await manageDialog.getByRole('button', { name: /Save (Account|Profile) Changes/ }).click();
		await saveLinks;
		await expect(manageDialog).toBeHidden();

		// Linked media server profile chip appears immediately in Media Server Links
		await expect(
			page.getByRole('region', { name: 'Media Server Links' }).getByRole('list', {
				name: 'Linked media server profiles'
			})
		).toContainText('Home Plex');

		// Switch to Preferences tab: personal highlights toggle unlocks once linked
		await page.getByRole('tab', { name: 'Preferences' }).click();
		await expect(page.getByRole('switch', { name: 'Show highlights on Live Activity' })).toBeVisible();
		await expect(page.locator('main').getByRole('link', { name: /Year in Review/ })).toHaveCount(0);

		// Deep-linking to #security in AUTH_MODE=none falls back to #preferences
		await page.goto(`${miru.baseUrl}/settings#security`);
		await expect(page.getByRole('tab', { name: 'Preferences' })).toHaveAttribute('aria-selected', 'true');
		await expect(page.getByRole('tab', { name: 'Security' })).toHaveCount(0);

		// Persist theme preference across reload
		const saveTheme = page.waitForResponse(
			(resp) => resp.url().includes('/api/v1/auth/me/preferences') && resp.request().method() === 'PUT' && resp.ok()
		);
		await sidebar.getByRole('button', { name: 'Toggle color theme' }).click();
		await saveTheme;
		const themeClassAfterToggle = await page.locator('html').getAttribute('class');

		await page.reload();
		await expect(page.getByRole('switch', { name: 'Show highlights on Live Activity' })).toBeVisible();
		expect(await page.locator('html').getAttribute('class')).toBe(themeClassAfterToggle);
		await page.getByRole('tab', { name: 'Account' }).click();
		await expect(page.getByRole('region', { name: 'Identity & Account' })).toContainText('Home Owner');

		// --- 2. /admin#api-keys: create and revoke an API key in AUTH_MODE=none ---
		await page.goto(`${miru.baseUrl}/admin#api-keys`);
		await page.getByRole('button', { name: 'New API Key' }).click();
		const keySheet = page.getByRole('dialog');
		await expect(keySheet.getByText('Create API Key')).toBeVisible();
		await expect(keySheet).toContainText('Authentication is disabled');
		await expect(keySheet).toContainText('AUTH_MODE=none');
		await keySheet.getByLabel('Key Name').fill('NoAuth Automation Key');
		await keySheet.getByRole('button', { name: 'Generate API Key' }).click();
		await expect(keySheet).toBeHidden();

		const keysSection = page.locator('section').filter({ has: page.getByRole('heading', { name: 'API Keys' }) });
		await expect(keysSection).toContainText("API key created — copy it now, it won't be shown again");
		const rawKey = (await keysSection.locator('p.break-all.font-mono').innerText()).trim();
		expect(rawKey.startsWith('miru_')).toBe(true);

		const keyRow = keysSection.locator('> div > div').filter({ hasText: 'NoAuth Automation Key' });
		await expect(keyRow).toContainText('Active');

		// --- 3. /users: no local Create Account button, persisted admin shown cleanly ---
		await page.goto(`${miru.baseUrl}/users`);
		await expect(page.getByRole('heading', { name: 'Home Owner' })).toBeVisible();
		await expect(page.getByRole('button', { name: 'Create Account' })).toHaveCount(0);
		await expect(page.getByRole('button', { name: 'Create Unclaimed Profile' })).toBeVisible();
		await expect(page.locator('body')).not.toContainText('__miru_noauth_admin__');
	});
});
