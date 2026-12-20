import AxeBuilder from '@axe-core/playwright';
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

const WCAG_TAGS = ['wcag2a', 'wcag2aa', 'wcag21a', 'wcag21aa', 'wcag22aa'];

test.describe('Collapsible sidebar across desktop and tablet viewports', () => {
	let mockPlex: MockPlexServer;
	let mockJellyfin: MockJellyfinServer;
	let miru: MiruServer;

	test.beforeAll(async () => {
		mockPlex = await startMockPlexServer({ serverName: 'Home Plex' });
		mockJellyfin = await startMockJellyfinServer({ serverName: 'Studio Jellyfin' });
		miru = await startMiruServer({ mockPlex, mockJellyfin });
		await Promise.all([mockPlex.waitForWsClient(), mockJellyfin.waitForWsClient()]);
	});

	test.afterAll(async () => {
		await miru?.stop();
		await mockJellyfin?.stop();
		await mockPlex?.stop();
	});

	test('desktop: collapses in-place to 68px, persists across reload, supports Ctrl+B, and exposes server status popover', async ({
		browser
	}) => {
		const context = await browser.newContext({
			viewport: { width: 1280, height: 800 },
			reducedMotion: 'reduce'
		});
		const page = await context.newPage();

		try {
			await loginViaUi(page, miru.baseUrl, E2E_ADMIN_USERNAME, E2E_ADMIN_PASSWORD);

			const sidebar = page.getByTestId('app-sidebar');
			const main = page.locator('main#main-content');
			await expect(sidebar).toHaveAttribute('data-collapsed', 'false');

			const expandedBox = await sidebar.boundingBox();
			const expandedMainBox = await main.boundingBox();
			expect(expandedBox?.width).toBeCloseTo(240, 0);

			// Collapse via header button
			await page.getByRole('button', { name: 'Collapse sidebar' }).click();
			await expect(sidebar).toHaveAttribute('data-collapsed', 'true');
			await expect(page.getByRole('button', { name: 'Expand sidebar' })).toBeFocused();

			const collapsedBox = await sidebar.boundingBox();
			const collapsedMainBox = await main.boundingBox();
			expect(collapsedBox?.width).toBeCloseTo(68, 0);
			expect(collapsedMainBox!.width).toBeGreaterThan(expandedMainBox!.width);

			// Collapsed server status button opens right-anchored popover with both servers + Live updates
			const statusTrigger = page.getByTestId('collapsed-server-status-trigger');
			await expect(statusTrigger).toContainText('2/2');
			await statusTrigger.click();
			const popover = page.getByTestId('collapsed-server-status-popover');
			await expect(popover).toBeVisible();
			await expect(popover).toContainText('Home Plex');
			await expect(popover).toContainText('Studio Jellyfin');
			await expect(popover).toContainText('Live updates');
			await page.keyboard.press('Escape');
			await expect(popover).not.toBeVisible();

			// Collapsed 68px rail also exposes 1-click Settings link
			const collapsedSettingsLink = sidebar.getByRole('link', { name: 'Settings' });
			await expect(collapsedSettingsLink).toHaveAttribute('href', '/settings');
			await collapsedSettingsLink.click();
			await expect(page).toHaveURL(`${miru.baseUrl}/settings`);
			await expect(page.getByRole('heading', { name: 'Settings', exact: true })).toBeVisible();
			await expect(collapsedSettingsLink).toHaveAttribute('aria-current', 'page');

			// Navigate back to Live Activity before reload check
			await page.getByRole('navigation', { name: 'Primary navigation' }).getByRole('link', { name: 'Live' }).click();
			await expect(page).toHaveURL(`${miru.baseUrl}/`);

			// Verify zero WCAG 2.2 AA violations in collapsed desktop state
			const collapsedA11y = await new AxeBuilder({ page }).withTags(WCAG_TAGS).analyze();
			expect(collapsedA11y.violations).toEqual([]);

			// Persists across full reload without flashing back to expanded
			await page.reload();
			await expect(page.getByRole('heading', { name: 'Live Activity' })).toBeVisible();
			await expect(sidebar).toHaveAttribute('data-collapsed', 'true');
			expect((await sidebar.boundingBox())?.width).toBeCloseTo(68, 0);
			const persistedAttr = await page.evaluate(() => document.documentElement.dataset.sidebarCollapsed);
			expect(persistedAttr).toBe('true');

			// Ctrl+B expands back to 240px and persists
			await page.keyboard.press('Control+b');
			await expect(sidebar).toHaveAttribute('data-collapsed', 'false');
			expect((await sidebar.boundingBox())?.width).toBeCloseTo(240, 0);
			expect(await page.evaluate(() => window.localStorage.getItem('miru-sidebar-collapsed'))).toBe('false');

			// Expanded sidebar links Settings to /settings (redundant mobile-only BackLink stays hidden on desktop) and profile card navigates to /profile
			const expandedSettingsLink = sidebar.getByRole('link', { name: 'Settings' });
			await expect(expandedSettingsLink).toHaveAttribute('href', '/settings');
			await expandedSettingsLink.click();
			await expect(page).toHaveURL(`${miru.baseUrl}/settings`);
			await expect(page.getByRole('heading', { name: 'Settings', exact: true })).toBeVisible();
			await expect(page.getByTestId('page-header').getByRole('link', { name: 'Profile' })).toBeHidden();
			await sidebar.locator('a[href="/profile"]').click();
			await expect(page).toHaveURL(`${miru.baseUrl}/profile`);
			await expect(page.getByTestId('page-header')).toContainText(`@${E2E_ADMIN_USERNAME}`);
		} finally {
			await context.close();
		}
	});

	test('tablet: defaults to 68px icon rail, expands as overlay drawer over main without changing desktop persistence', async ({
		browser
	}) => {
		const context = await browser.newContext({
			viewport: { width: 768, height: 1024 },
			reducedMotion: 'reduce'
		});
		const page = await context.newPage();

		try {
			await loginViaUi(page, miru.baseUrl, E2E_ADMIN_USERNAME, E2E_ADMIN_PASSWORD);
			await page.evaluate(() => window.localStorage.setItem('miru-sidebar-collapsed', 'false'));
			await page.reload();
			await expect(page.getByRole('heading', { name: 'Live Activity' })).toBeVisible();

			const sidebar = page.getByTestId('app-sidebar');
			const main = page.locator('main#main-content');

			// Starts as compact 68px rail even though desktop preference is expanded
			await expect(sidebar).toHaveAttribute('data-collapsed', 'true');
			await expect(sidebar).toHaveAttribute('data-overlay', 'false');
			expect((await sidebar.boundingBox())?.width).toBeCloseTo(68, 0);
			const railMainWidth = (await main.boundingBox())!.width;

			// Expanding opens 240px overlay drawer without squeezing main
			await page.getByRole('button', { name: 'Expand sidebar' }).click();
			await expect(sidebar).toHaveAttribute('data-collapsed', 'false');
			await expect(sidebar).toHaveAttribute('data-overlay', 'true');
			await expect(page.getByTestId('sidebar-backdrop')).toBeVisible();
			await expect(page.getByRole('button', { name: 'Collapse sidebar' })).toBeFocused();
			expect((await sidebar.boundingBox())?.width).toBeCloseTo(240, 0);
			expect((await main.boundingBox())!.width).toBeCloseTo(railMainWidth, 0);
			expect(await page.evaluate(() => window.localStorage.getItem('miru-sidebar-collapsed'))).toBe('false');

			// Zero WCAG 2.2 AA violations while tablet overlay drawer is open
			const overlayA11y = await new AxeBuilder({ page }).withTags(WCAG_TAGS).analyze();
			expect(overlayA11y.violations).toEqual([]);

			// Escape dismisses drawer and returns focus to expand button
			await page.keyboard.press('Escape');
			await expect(sidebar).toHaveAttribute('data-overlay', 'false');
			await expect(sidebar).toHaveAttribute('data-collapsed', 'true');
			await expect(page.getByRole('button', { name: 'Expand sidebar' })).toBeFocused();

			// Re-open via Ctrl+B and navigate via drawer link -> dismisses drawer
			await page.keyboard.press('Control+b');
			await expect(sidebar).toHaveAttribute('data-overlay', 'true');
			await page.getByRole('navigation', { name: 'Primary navigation' }).getByRole('link', { name: 'History' }).click();
			await expect(page).toHaveURL(`${miru.baseUrl}/history`);
			await expect(sidebar).toHaveAttribute('data-overlay', 'false');
			await expect(sidebar).toHaveAttribute('data-collapsed', 'true');

			// Re-open and click backdrop -> dismisses drawer
			await page.getByRole('button', { name: 'Expand sidebar' }).click();
			await expect(sidebar).toHaveAttribute('data-overlay', 'true');
			await page.getByTestId('sidebar-backdrop').click({ position: { x: 500, y: 400 } });
			await expect(sidebar).toHaveAttribute('data-overlay', 'false');

			// Desktop preference was never overwritten
			expect(await page.evaluate(() => window.localStorage.getItem('miru-sidebar-collapsed'))).toBe('false');
		} finally {
			await context.close();
		}
	});
});
