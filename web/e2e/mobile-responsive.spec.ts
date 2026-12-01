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

test.use({
	viewport: { width: 390, height: 844 },
	hasTouch: true,
	isMobile: true
});

test.describe('Responsive mobile viewport: bottom navigation, compact cards & user preferences menu', () => {
	let mockPlex: MockPlexServer;
	let miru: MiruServer;
	let fixture: TautulliFixture;

	test.beforeAll(async () => {
		mockPlex = await startMockPlexServer();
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

	test('uses mobile bottom navigation, compact history cards, and mobile header user menu preferences/logout', async ({
		page
	}) => {
		await loginViaUi(page, miru.baseUrl, E2E_ADMIN_USERNAME, E2E_ADMIN_PASSWORD);

		const desktopNav = page.getByRole('navigation', { name: 'Primary navigation' });
		const mobileNav = page.getByRole('navigation', { name: 'Mobile navigation' });
		const mobileHeader = page.locator('header');

		await expect(desktopNav).toBeHidden();
		await expect(mobileNav).toBeVisible();
		await expect(mobileHeader).toBeVisible();

		// Verify bottom nav destinations work on mobile
		await mobileNav.getByRole('link', { name: 'History' }).click();
		await expect(page).toHaveURL(`${miru.baseUrl}/history`);
		await expect(mobileNav.getByRole('link', { name: 'History' })).toHaveAttribute('aria-current', 'page');

		// On mobile (< md), desktop table is hidden and compact cards + Details button are visible
		await expect(page.locator('table')).toBeHidden();
		await expect(page.getByTestId('page-header')).toContainText('30 plays');
		// The cards have no column headers, so sorting stays available as a menu
		await page.getByLabel('Sort by').selectOption('title');
		await expect(page.getByRole('button', { name: 'Sorted ascending, switch to descending' })).toBeVisible();
		await expect(
			page.locator('#playback-log').getByRole('button', { name: 'Akira' }).filter({ visible: true }).first()
		).toBeVisible();

		await page.getByRole('button', { name: 'Details', exact: true }).first().click();
		const sheetDialog = page.getByRole('dialog');
		await expect(sheetDialog.getByText('Play Details')).toBeVisible();
		await page.keyboard.press('Escape');
		await expect(sheetDialog).not.toBeVisible();

		// Mobile bottom nav keeps 5 slots (Live, History, Libraries, Manage, Profile) and folds Users + Admin into Manage sheet
		await expect(mobileNav.getByRole('link', { name: 'Users' })).toHaveCount(0);
		await expect(mobileNav.getByRole('link', { name: 'Admin' })).toHaveCount(0);
		await expect(mobileNav.getByRole('link', { name: 'Year in Review' })).toHaveCount(0);
		const manageBtn = mobileNav.getByRole('button', { name: 'Manage' });
		await expect(manageBtn).toBeVisible();

		await manageBtn.click();
		const manageDialog = page.getByRole('dialog');
		await expect(manageDialog.getByRole('heading', { name: 'Manage' })).toBeVisible();
		await manageDialog.getByRole('link', { name: /Users/ }).click();
		await expect(page).toHaveURL(`${miru.baseUrl}/users`);
		await expect(manageDialog).not.toBeVisible();
		await expect(page.getByRole('heading', { name: 'Users' })).toBeVisible();
		await expect(manageBtn).toHaveAttribute('data-active', 'true');
		const usersHasOverflow = await page.evaluate(
			() => document.documentElement.scrollWidth > document.documentElement.clientWidth
		);
		expect(usersHasOverflow).toBe(false);

		await mobileNav.getByRole('link', { name: 'Libraries' }).click();
		await expect(page).toHaveURL(`${miru.baseUrl}/libraries`);
		await expect(page.getByRole('heading', { name: 'Libraries' })).toBeVisible();
		await expect(manageBtn).toHaveAttribute('data-active', 'false');

		await manageBtn.click();
		await expect(manageDialog.getByRole('heading', { name: 'Manage' })).toBeVisible();
		await manageDialog.getByRole('link', { name: /Admin/ }).click();
		await expect(page).toHaveURL(`${miru.baseUrl}/admin`);
		await expect(manageDialog).not.toBeVisible();
		await expect(manageBtn).toHaveAttribute('data-active', 'true');
		await expect(page.getByRole('heading', { name: 'Admin & Access Control' })).toBeVisible();
		// All 5 Admin sections are reachable in one tap at phone width without horizontal overflow
		for (const section of ['Servers', 'API Keys', 'Guardrails', 'Webhooks', 'Import']) {
			await expect(page.getByRole('tab', { name: section })).toBeVisible();
		}
		await page.getByRole('tab', { name: 'API Keys' }).tap();
		await expect(page.getByRole('heading', { name: 'API Keys' })).toBeVisible();
		const hasHorizontalOverflow = await page.evaluate(
			() => document.documentElement.scrollWidth > document.documentElement.clientWidth
		);
		expect(hasHorizontalOverflow).toBe(false);

		await mobileNav.getByRole('link', { name: 'Live' }).click();
		await expect(page).toHaveURL(`${miru.baseUrl}/`);

		// Open mobile bottom-nav Profile item (user preferences sheet)
		const userMenuBtn = mobileNav.getByRole('button', { name: /Open user preferences/ });
		await expect(userMenuBtn).toBeVisible();
		await expect(userMenuBtn).toContainText('Profile');
		await expect(mobileHeader.getByRole('button', { name: /Open user preferences/ })).toHaveCount(0);
		await userMenuBtn.click();

		const prefsDialog = page.locator('dialog[aria-labelledby="user-preferences-title"]');
		await expect(prefsDialog).toBeVisible();
		await expect(prefsDialog.getByRole('heading', { name: E2E_ADMIN_USERNAME })).toBeVisible();
		await expect(prefsDialog).toContainText('Admin');

		// Open Year in Review directly from the Profile sheet on mobile without horizontal overflow
		const wrappedLink = prefsDialog.getByRole('link', { name: /Year in Review/ });
		await expect(wrappedLink).toBeVisible();
		await wrappedLink.click();
		await expect(prefsDialog).not.toBeVisible();
		await expect(page).toHaveURL(`${miru.baseUrl}/wrapped`);
		await expect(page.getByRole('heading', { name: 'Year in Review' })).toBeVisible();
		const wrappedHasOverflow = await page.evaluate(
			() => document.documentElement.scrollWidth > document.documentElement.clientWidth
		);
		expect(wrappedHasOverflow).toBe(false);

		// Re-open Profile sheet to test preferences and sign-out
		await userMenuBtn.click();
		await expect(prefsDialog).toBeVisible();

		// Update Theme to Light & Time Format to 12-hour, save, and verify persistence across reload
		await prefsDialog.getByRole('radiogroup', { name: 'Color theme' }).getByRole('radio', { name: 'Light' }).click();
		await prefsDialog.getByRole('radiogroup', { name: 'Time format' }).getByRole('radio', { name: '12-hour' }).click();
		await prefsDialog.getByRole('button', { name: 'Save Preferences' }).click();
		await expect(prefsDialog).not.toBeVisible();

		await expect
			.poll(() => page.evaluate(() => document.documentElement.classList.contains('dark')))
			.toBe(false);

		await page.reload();
		await mobileNav.getByRole('button', { name: /Open user preferences/ }).click();
		await expect(prefsDialog).toBeVisible();
		await expect(
			prefsDialog.getByRole('radiogroup', { name: 'Color theme' }).getByRole('radio', { name: 'Light' })
		).toHaveAttribute('aria-checked', 'true');
		await expect(
			prefsDialog.getByRole('radiogroup', { name: 'Time format' }).getByRole('radio', { name: '12-hour' })
		).toHaveAttribute('aria-checked', 'true');

		// Sign out from mobile user menu, which asks first
		const signOut = prefsDialog.getByRole('button', { name: 'Sign Out' });
		const confirmation = prefsDialog.getByRole('group', { name: 'Sign out of Miru?' });
		await signOut.tap();
		await confirmation.getByRole('button', { name: 'Cancel' }).tap();
		await expect(confirmation).toBeHidden();
		await expect(prefsDialog).toBeVisible();

		await signOut.tap();
		await confirmation.getByRole('button', { name: 'Sign Out' }).tap();
		await expect(page).toHaveURL(`${miru.baseUrl}/login`);
	});

	test('allows admin to terminate an active stream via bottom sheet on mobile viewport', async ({ page }) => {
		await loginViaUi(page, miru.baseUrl, E2E_ADMIN_USERNAME, E2E_ADMIN_PASSWORD);

		mockPlex.clearTerminatedSessions();
		const mobileSession: MockPlexSession = {
			sessionKey: 'mob-sess-1',
			sessionId: 'mob-plex-1',
			ratingKey: '102',
			type: 'movie',
			title: 'Akira',
			year: 1988,
			durationMs: 7_440_000,
			viewOffsetMs: 600_000,
			state: 'playing',
			user: { id: '1001', title: 'alice' },
			player: {
				machineIdentifier: 'ios-mobile',
				product: 'Plex for iOS',
				platform: 'iOS',
				device: 'iPhone',
				title: 'Alice iPhone',
				address: '192.168.1.99',
				local: true
			},
			bandwidthKbps: 12_400,
			location: 'lan',
			decision: 'direct_play',
			videoResolution: '1080',
			videoCodec: 'h264',
			audioCodec: 'dts'
		};

		mockPlex.setActiveSessions([mobileSession]);
		mockPlex.pushPlayingNotification(mobileSession.sessionKey, mobileSession.ratingKey, 'playing', mobileSession.viewOffsetMs);

		const streamCard = page.locator('article').filter({ hasText: 'Akira' });
		await expect(streamCard).toBeVisible();

		await streamCard.getByRole('button', { name: 'Terminate' }).click();
		const bottomSheet = page.getByRole('dialog');
		await expect(bottomSheet.getByText('Terminate Active Stream')).toBeVisible();

		await bottomSheet.getByPlaceholder(/Optional message shown/i).fill('Mobile maintenance stop');
		await bottomSheet.getByRole('button', { name: 'Terminate Stream' }).click();
		await expect(bottomSheet).not.toBeVisible();

		await expect(page.getByRole('status')).toContainText('Termination requested for Alice Admin — Akira');
		await expect(page.getByRole('heading', { name: 'Active Streams (0)' })).toBeVisible();
		expect(mockPlex.getTerminatedSessions()).toEqual([
			{ sessionId: 'mob-plex-1', reason: 'Mobile maintenance stop' }
		]);
	});
});
