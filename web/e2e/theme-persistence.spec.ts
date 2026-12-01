import { expect, test } from '@playwright/test';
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

			// Open Quick Preferences modal -> Light is selected, and link leads to /profile
			await page.locator('aside').first().getByRole('button', { name: 'Quick preferences' }).click();
			const prefsDialog = page.getByRole('dialog');
			await expect(prefsDialog.getByRole('heading', { name: 'Quick Preferences' })).toBeVisible();
			await expect(prefsDialog.getByRole('radio', { name: 'Light' })).toBeChecked();
			await prefsDialog.getByRole('button', { name: 'Cancel' }).click();
			await expect(prefsDialog).toBeHidden();
		} finally {
			await context.close();
		}

		// Fresh browser context (empty localStorage, still dark OS scheme) -> server preference wins
		const freshContext = await browser.newContext({ colorScheme: 'dark' });
		const freshPage = await freshContext.newPage();

		try {
			await loginViaUi(freshPage, miru.baseUrl, E2E_ADMIN_USERNAME, E2E_ADMIN_PASSWORD);
			await expect(freshPage.locator('html')).not.toHaveClass(/\bdark\b/);

			// Change to Dark via Quick Preferences modal and verify reload keeps dark
			await freshPage.locator('aside').first().getByRole('button', { name: 'Quick preferences' }).click();
			const prefsDialog = freshPage.getByRole('dialog');
			await prefsDialog.getByRole('radio', { name: 'Dark' }).click();
			await prefsDialog.getByRole('button', { name: 'Save Preferences' }).click();
			await expect(prefsDialog).toBeHidden();
			await expect(freshPage.locator('html')).toHaveClass(/\bdark\b/);

			await freshPage.reload();
			await expect(freshPage.getByRole('heading', { name: 'Live Activity' })).toBeVisible();
			await expect(freshPage.locator('html')).toHaveClass(/\bdark\b/);
		} finally {
			await freshContext.close();
		}
	});

	test('honors in-app Reduced and Full motion preferences for Tailwind motion-reduce utilities and modals', async ({
		browser
	}) => {
		const normalContext = await browser.newContext({ colorScheme: 'dark', reducedMotion: 'no-preference' });
		const page = await normalContext.newPage();

		try {
			await loginViaUi(page, miru.baseUrl, E2E_ADMIN_USERNAME, E2E_ADMIN_PASSWORD);
			await page.locator('aside').first().getByRole('button', { name: 'Quick preferences' }).click();
			const prefsDialog = page.getByRole('dialog');
			await expect(prefsDialog).toBeVisible();

			// Under normal motion, dialog and controls animate
			await expect
				.poll(() =>
					prefsDialog.evaluate((el) => ({
						dialogAnimation: getComputedStyle(el).animationName,
						indicatorTransition: getComputedStyle(
							el.querySelector('[data-testid="segmented-indicator"]') as HTMLElement
						).transitionProperty,
						saveBtnTransition: getComputedStyle(
							el.querySelector('button[type="submit"]') as HTMLElement
						).transitionProperty
					}))
				)
				.toMatchObject({
					dialogAnimation: expect.not.stringMatching(/^none$/),
					indicatorTransition: 'transform, width, height',
					saveBtnTransition: expect.not.stringMatching(/^none$/)
				});

			// Switch to Reduced -> data-motion="reduced" immediately disables Tailwind motion-reduce transitions and modal animation
			const saveReduced = page.waitForResponse(
				(resp) => resp.url().includes('/api/v1/auth/me/preferences') && resp.request().method() === 'PUT' && resp.ok()
			);
			await prefsDialog.getByRole('radio', { name: 'Reduced' }).click();
			await expect(page.locator('html')).toHaveAttribute('data-motion', 'reduced');
			await prefsDialog.getByRole('button', { name: 'Save Preferences' }).click();
			await saveReduced;
			await expect(prefsDialog).toBeHidden();

			// Reload and verify data-motion="reduced" persists and suppresses both modal and motion-reduce:* CSS
			await page.reload();
			await expect(page.getByRole('heading', { name: 'Live Activity' })).toBeVisible();
			await expect(page.locator('html')).toHaveAttribute('data-motion', 'reduced');

			await page.locator('aside').first().getByRole('button', { name: 'Quick preferences' }).click();
			await expect(prefsDialog).toBeVisible();
			await expect
				.poll(() =>
					prefsDialog.evaluate((el) => ({
						dialogAnimation: getComputedStyle(el).animationName,
						indicatorTransition: getComputedStyle(
							el.querySelector('[data-testid="segmented-indicator"]') as HTMLElement
						).transitionProperty,
						saveBtnTransition: getComputedStyle(
							el.querySelector('button[type="submit"]') as HTMLElement
						).transitionProperty
					}))
				)
				.toEqual({
					dialogAnimation: 'none',
					indicatorTransition: 'none',
					saveBtnTransition: 'none'
				});
		} finally {
			await normalContext.close();
		}

		// Emulate OS reduced motion and confirm Full override re-enables modal & Tailwind transitions
		const reducedOsContext = await browser.newContext({ colorScheme: 'dark', reducedMotion: 'reduce' });
		const reducedOsPage = await reducedOsContext.newPage();

		try {
			await loginViaUi(reducedOsPage, miru.baseUrl, E2E_ADMIN_USERNAME, E2E_ADMIN_PASSWORD);
			await reducedOsPage.locator('aside').first().getByRole('button', { name: 'Quick preferences' }).click();
			const prefsDialog = reducedOsPage.getByRole('dialog');
			await expect(prefsDialog).toBeVisible();

			const saveFull = reducedOsPage.waitForResponse(
				(resp) => resp.url().includes('/api/v1/auth/me/preferences') && resp.request().method() === 'PUT' && resp.ok()
			);
			await prefsDialog.getByRole('radio', { name: 'Full' }).click();
			await expect(reducedOsPage.locator('html')).toHaveAttribute('data-motion', 'full');
			await prefsDialog.getByRole('button', { name: 'Save Preferences' }).click();
			await saveFull;
			await expect(prefsDialog).toBeHidden();

			await reducedOsPage.locator('aside').first().getByRole('button', { name: 'Quick preferences' }).click();
			await expect(prefsDialog).toBeVisible();
			await expect
				.poll(() =>
					prefsDialog.evaluate((el) => ({
						dialogAnimation: getComputedStyle(el).animationName,
						indicatorTransition: getComputedStyle(
							el.querySelector('[data-testid="segmented-indicator"]') as HTMLElement
						).transitionProperty,
						saveBtnTransition: getComputedStyle(
							el.querySelector('button[type="submit"]') as HTMLElement
						).transitionProperty
					}))
				)
				.toMatchObject({
					dialogAnimation: expect.not.stringMatching(/^none$/),
					indicatorTransition: 'transform, width, height',
					saveBtnTransition: expect.not.stringMatching(/^none$/)
				});

			// Restore default 'system' preference
			const saveSystem = reducedOsPage.waitForResponse(
				(resp) => resp.url().includes('/api/v1/auth/me/preferences') && resp.request().method() === 'PUT' && resp.ok()
			);
			await prefsDialog.getByRole('radio', { name: 'System', exact: true }).last().click();
			await prefsDialog.getByRole('button', { name: 'Save Preferences' }).click();
			await saveSystem;
		} finally {
			await reducedOsContext.close();
		}
	});
});
