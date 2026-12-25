import { expect, test, type Page } from '@playwright/test';
import { startMockPlexServer, type MockPlexServer } from './helpers/mock-plex';
import {
	E2E_ADMIN_PASSWORD,
	E2E_ADMIN_USERNAME,
	loginViaUi,
	startMiruServer,
	type MiruServer
} from './helpers/miru-server';

test.describe('Theme toggle persistence across reload and fresh sign-in', () => {
	let mockPlex: MockPlexServer;
	let miru: MiruServer;

	test.beforeAll(async () => {
		mockPlex = await startMockPlexServer();
		miru = await startMiruServer({ mockPlex });
	});

	test.afterAll(async () => {
		await miru?.stop();
		await mockPlex?.stop();
	});

	test('persists sidebar theme toggle to account preferences across reloads and new sessions', async ({ browser }) => {
		const context = await browser.newContext({ colorScheme: 'dark' });
		const page = await context.newPage();

		try {
			await loginViaUi(page, miru.baseUrl, E2E_ADMIN_USERNAME, E2E_ADMIN_PASSWORD);

			// Default account preference is 'system' -> follows emulated dark OS scheme
			await expect(page.locator('html')).toHaveClass(/\bdark\b/);

			// Toggle via sidebar button -> switches to light and persists via PUT /api/v1/auth/me/preferences
			const toggleSave = page.waitForResponse(
				(resp) => resp.url().includes('/api/v1/auth/me/preferences') && resp.request().method() === 'PUT' && resp.ok()
			);
			await page.locator('aside').first().getByRole('button', { name: 'Toggle color theme' }).click();
			await toggleSave;
			await expect(page.locator('html')).not.toHaveClass(/\bdark\b/);

			// Reload keeps light mode
			await page.reload();
			await expect(page.getByRole('heading', { name: 'Live Activity' })).toBeVisible();
			await expect(page.locator('html')).not.toHaveClass(/\bdark\b/);

			// Navigate to /settings via sidebar Settings link -> Light is selected under Mode
			await page.locator('aside').first().getByRole('link', { name: 'Settings' }).click();
			await expect(page).toHaveURL(/\/settings(?:$|\?|#)/);
			await expect(page.getByRole('heading', { name: 'Appearance & Motion' })).toBeVisible();
			const colorThemeGroup = page.getByRole('radiogroup', { name: 'Mode' });
			await expect(colorThemeGroup.getByRole('radio', { name: 'Light' })).toBeChecked();
			await page.getByRole('link', { name: 'Profile' }).first().click();
			await expect(page).toHaveURL(/\/profile(?:$|\?|#)/);
		} finally {
			await context.close();
		}

		// Fresh browser context (empty localStorage, still dark OS scheme) -> server preference wins
		const freshContext = await browser.newContext({ colorScheme: 'dark' });
		const freshPage = await freshContext.newPage();

		try {
			await loginViaUi(freshPage, miru.baseUrl, E2E_ADMIN_USERNAME, E2E_ADMIN_PASSWORD);
			await expect(freshPage.locator('html')).not.toHaveClass(/\bdark\b/);

			// Change to Dark via /settings (instant-save Appearance & Motion) and verify reload keeps dark
			await freshPage.locator('aside').first().getByRole('link', { name: 'Settings' }).click();
			await expect(freshPage.getByRole('heading', { name: 'Appearance & Motion' })).toBeVisible();
			const saveDark = freshPage.waitForResponse(
				(resp) => resp.url().includes('/api/v1/auth/me/preferences') && resp.request().method() === 'PUT' && resp.ok()
			);
			await freshPage.getByRole('radiogroup', { name: 'Mode' }).getByRole('radio', { name: 'Dark' }).click();
			await saveDark;
			await expect(freshPage.locator('html')).toHaveClass(/\bdark\b/);

			await freshPage.reload();
			await expect(freshPage.getByRole('heading', { name: 'Appearance & Motion' })).toBeVisible();
			await expect(freshPage.getByRole('radiogroup', { name: 'Mode' }).getByRole('radio', { name: 'Dark' })).toBeChecked();
			await expect(freshPage.locator('html')).toHaveClass(/\bdark\b/);
		} finally {
			await freshContext.close();
		}
	});

	test('persists Color palette across reloads, fresh sign-in, and retains device-local palette on /login after sign-out', async ({
		browser
	}) => {
		const context = await browser.newContext({ colorScheme: 'light' });
		const page = await context.newPage();

		try {
			await loginViaUi(page, miru.baseUrl, E2E_ADMIN_USERNAME, E2E_ADMIN_PASSWORD);
			await page.locator('aside').first().getByRole('link', { name: 'Settings' }).click();
			await expect(page.getByRole('heading', { name: 'Appearance & Motion' })).toBeVisible();

			// Pick Dark mode (under light OS scheme) to confirm @custom-variant dark follows .dark
			const saveDark = page.waitForResponse(
				(resp) => resp.url().includes('/api/v1/auth/me/preferences') && resp.request().method() === 'PUT' && resp.ok()
			);
			await page.getByRole('radiogroup', { name: 'Mode' }).getByRole('radio', { name: 'Dark' }).click();
			await saveDark;
			await expect(page.locator('html')).toHaveClass(/\bdark\b/);

			// Pick OLED Cobalt via the Color palette radiogroup
			const saveCobalt = page.waitForResponse(
				(resp) => resp.url().includes('/api/v1/auth/me/preferences') && resp.request().method() === 'PUT' && resp.ok()
			);
			await page.locator('[data-palette-option="oled-cobalt"]').click();
			await saveCobalt;
			await expect(page.locator('html')).toHaveAttribute('data-palette', 'oled-cobalt');

			// Reload keeps OLED Cobalt with zero flash
			await page.reload();
			await expect(page.locator('html')).toHaveAttribute('data-palette', 'oled-cobalt');
			await expect(page.locator('html')).toHaveClass(/\bdark\b/);

			// Sign out -> /login retains the device's last-used OLED Cobalt + dark mode
			await page.getByRole('tab', { name: 'Security' }).click();
			await page.getByRole('tabpanel', { name: 'Security' }).getByRole('button', { name: 'Sign out' }).click();
			await page.getByRole('group', { name: 'Sign out of Miru?' }).getByRole('button', { name: 'Sign out' }).click();
			await expect(page).toHaveURL(/\/login/);
			await expect(page.locator('html')).toHaveAttribute('data-palette', 'oled-cobalt');
			await expect(page.locator('html')).toHaveClass(/\bdark\b/);
		} finally {
			await context.close();
		}

		// Fresh browser context (empty localStorage) -> server preference loads OLED Cobalt on sign-in
		const freshContext = await browser.newContext({ colorScheme: 'light' });
		const freshPage = await freshContext.newPage();

		try {
			await loginViaUi(freshPage, miru.baseUrl, E2E_ADMIN_USERNAME, E2E_ADMIN_PASSWORD);
			await expect(freshPage.locator('html')).toHaveAttribute('data-palette', 'oled-cobalt');

			// Reset back to Hononeko default via Settings "Reset to default"
			await freshPage.locator('aside').first().getByRole('link', { name: 'Settings' }).click();
			const saveReset = freshPage.waitForResponse(
				(resp) => resp.url().includes('/api/v1/auth/me/preferences') && resp.request().method() === 'PUT' && resp.ok()
			);
			await freshPage.getByRole('button', { name: 'Reset to default' }).click();
			await saveReset;
			await expect(freshPage.locator('html')).not.toHaveAttribute('data-palette');
		} finally {
			await freshContext.close();
		}
	});

	test('honors in-app Reduced and Full motion preferences for Tailwind motion-reduce utilities and modals', async ({
		browser
	}) => {
		async function readSettingsTransitions(targetPage: Page) {
			return targetPage.evaluate(() => ({
				indicatorTransition: getComputedStyle(
					document.querySelector('[aria-label="Animations"] [data-testid="segmented-indicator"]') as HTMLElement
				).transitionProperty,
				saveBtnTransition: getComputedStyle(
					document.querySelector('button[type="submit"]') as HTMLElement
				).transitionProperty
			}));
		}

		async function readAdminModalAnimation(targetPage: Page) {
			await targetPage.goto(`${miru.baseUrl}/admin`);
			await targetPage.getByRole('button', { name: 'Add Server' }).click();
			const dialog = targetPage.getByRole('dialog', { name: 'Add Media Server' });
			await expect(dialog).toBeVisible();
			const dialogAnimation = await dialog.evaluate((el) => getComputedStyle(el).animationName);
			await dialog.getByRole('button', { name: 'Cancel' }).click();
			await expect(dialog).toBeHidden();
			return dialogAnimation;
		}

		const normalContext = await browser.newContext({ colorScheme: 'dark', reducedMotion: 'no-preference' });
		const page = await normalContext.newPage();

		try {
			await loginViaUi(page, miru.baseUrl, E2E_ADMIN_USERNAME, E2E_ADMIN_PASSWORD);
			await page.locator('aside').first().getByRole('link', { name: 'Settings' }).click();
			await expect(page.getByRole('heading', { name: 'Appearance & Motion' })).toBeVisible();

			// Under normal motion, controls and modals animate
			await expect
				.poll(() => readSettingsTransitions(page))
				.toMatchObject({
					indicatorTransition: 'left, right, top, height, background-color, border-color',
					saveBtnTransition: expect.not.stringMatching(/^none$/)
				});
			expect(await readAdminModalAnimation(page)).not.toMatch(/^none$/);

			// Switch to Reduced on /settings -> instant-saves and disables Tailwind motion-reduce transitions and modal animation
			await page.locator('aside').first().getByRole('link', { name: 'Settings' }).click();
			await expect(page.getByRole('heading', { name: 'Appearance & Motion' })).toBeVisible();
			const saveReduced = page.waitForResponse(
				(resp) => resp.url().includes('/api/v1/auth/me/preferences') && resp.request().method() === 'PUT' && resp.ok()
			);
			await page.getByRole('radiogroup', { name: 'Animations' }).getByRole('radio', { name: 'Reduced' }).click();
			await expect(page.locator('html')).toHaveAttribute('data-motion', 'reduced');
			await saveReduced;

			// Reload and verify data-motion="reduced" persists and suppresses both modal and motion-reduce:* CSS
			await page.reload();
			await expect(page.getByRole('heading', { name: 'Appearance & Motion' })).toBeVisible();
			await expect(page.locator('html')).toHaveAttribute('data-motion', 'reduced');

			await expect
				.poll(() => readSettingsTransitions(page))
				.toEqual({
					indicatorTransition: 'none',
					saveBtnTransition: 'none'
				});
			expect(await readAdminModalAnimation(page)).toBe('none');
		} finally {
			await normalContext.close();
		}

		// Emulate OS reduced motion and confirm Full override re-enables modal & Tailwind transitions
		const reducedOsContext = await browser.newContext({ colorScheme: 'dark', reducedMotion: 'reduce' });
		const reducedOsPage = await reducedOsContext.newPage();

		try {
			await loginViaUi(reducedOsPage, miru.baseUrl, E2E_ADMIN_USERNAME, E2E_ADMIN_PASSWORD);
			await reducedOsPage.locator('aside').first().getByRole('link', { name: 'Settings' }).click();
			await expect(reducedOsPage.getByRole('heading', { name: 'Appearance & Motion' })).toBeVisible();

			const saveFull = reducedOsPage.waitForResponse(
				(resp) => resp.url().includes('/api/v1/auth/me/preferences') && resp.request().method() === 'PUT' && resp.ok()
			);
			await reducedOsPage.getByRole('radiogroup', { name: 'Animations' }).getByRole('radio', { name: 'Full' }).click();
			await expect(reducedOsPage.locator('html')).toHaveAttribute('data-motion', 'full');
			await saveFull;

			await expect
				.poll(() => readSettingsTransitions(reducedOsPage))
				.toMatchObject({
					indicatorTransition: 'left, right, top, height, background-color, border-color',
					saveBtnTransition: expect.not.stringMatching(/^none$/)
				});
			expect(await readAdminModalAnimation(reducedOsPage)).not.toMatch(/^none$/);

			// Restore default 'system' preference
			await reducedOsPage.locator('aside').first().getByRole('link', { name: 'Settings' }).click();
			await expect(reducedOsPage.getByRole('heading', { name: 'Appearance & Motion' })).toBeVisible();
			const saveSystem = reducedOsPage.waitForResponse(
				(resp) => resp.url().includes('/api/v1/auth/me/preferences') && resp.request().method() === 'PUT' && resp.ok()
			);
			await reducedOsPage
				.getByRole('radiogroup', { name: 'Animations' })
				.getByRole('radio', { name: 'System', exact: true })
				.click();
			await saveSystem;
		} finally {
			await reducedOsContext.close();
		}
	});
});
