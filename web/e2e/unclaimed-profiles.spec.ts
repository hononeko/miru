import AxeBuilder from '@axe-core/playwright';
import { expect, test, type Page } from '@playwright/test';
import { startMockJellyfinServer, type MockJellyfinServer } from './helpers/mock-jellyfin';
import { startMockPlexServer, type MockPlexServer } from './helpers/mock-plex';
import {
	E2E_ADMIN_PASSWORD,
	E2E_ADMIN_USERNAME,
	loginViaUi,
	startMiruServer,
	type MiruServer
} from './helpers/miru-server';

async function assertWcagAA(page: Page, contextLabel: string) {
	await page.evaluate(async () => {
		await new Promise((resolve) => requestAnimationFrame(() => requestAnimationFrame(resolve)));
		await Promise.all(document.getAnimations().map((animation) => animation.finished.catch(() => {})));
	});
	const results = await new AxeBuilder({ page })
		.withTags(['wcag2a', 'wcag2aa', 'wcag21a', 'wcag21aa', 'wcag22aa'])
		.analyze();
	expect(results.violations, `WCAG 2.2 AA violations (${contextLabel})`).toEqual([]);
}

test.describe.serial('Unclaimed profiles E2E (cross-server linking, activate, merge, WCAG 2.2 AA)', () => {
	let mockPlex: MockPlexServer;
	let mockJellyfin: MockJellyfinServer;
	let miru: MiruServer;

	test.beforeAll(async () => {
		mockPlex = await startMockPlexServer({ serverName: 'Miru Lab Plex' });
		mockJellyfin = await startMockJellyfinServer({ serverName: 'Studio Jellyfin' });
		miru = await startMiruServer({ mockPlex, mockJellyfin });

		await Promise.all([mockPlex.waitForWsClient(), mockJellyfin.waitForWsClient()]);
		const adminCookie = await miru.apiLogin(E2E_ADMIN_USERNAME, E2E_ADMIN_PASSWORD);
		await miru.waitForUsers(adminCookie, 4);
	});

	test.afterAll(async () => {
		await miru?.stop();
		await mockJellyfin?.stop();
		await mockPlex?.stop();
	});

	test('create cross-server unclaimed profile, verify WCAG 2.2 AA (light/dark/mobile), activate, and merge', async ({
		page
	}) => {
		await page.emulateMedia({ reducedMotion: 'reduce' });
		await loginViaUi(page, miru.baseUrl, E2E_ADMIN_USERNAME, E2E_ADMIN_PASSWORD);
		await page.goto(`${miru.baseUrl}/users`);

		// Open Create Unclaimed Profile sheet from /users header
		await page.getByRole('button', { name: 'Create Unclaimed Profile' }).click();
		await expect(page.getByRole('heading', { name: 'Create Unclaimed Profile' })).toBeVisible();

		await page.getByPlaceholder('e.g. Alex').fill('Unified Bob');
		// Pick one Plex user and one Jellyfin user (first server group's first card, then second server group's first card)
		const serverGroups = page.locator('[role="dialog"] [role="group"]');
		await serverGroups.nth(0).locator('button[aria-pressed]').first().click();
		if ((await serverGroups.count()) > 1) {
			await serverGroups.nth(1).locator('button[aria-pressed]').first().click();
		}
		await page.locator('[role="dialog"]').getByRole('button', { name: 'Create Unclaimed Profile' }).click();
		await expect(page.getByRole('dialog')).toBeHidden();

		// Unified viewer card renders with neutral Unclaimed tag, never Disabled or synthetic username
		const unifiedCard = page.getByTestId('user-card').filter({ hasText: 'Unified Bob' }).first();
		await expect(unifiedCard).toBeVisible();
		await expect(unifiedCard.getByText('Unclaimed')).toBeVisible();
		await expect(unifiedCard.getByText('Disabled')).toHaveCount(0);
		await expect(unifiedCard).not.toContainText('unclaimed-');

		// Light mode WCAG 2.2 AA check on /users
		await page.emulateMedia({ colorScheme: 'light' });
		await assertWcagAA(page, 'users light mode with unclaimed profile');

		// Dark mode WCAG 2.2 AA check
		await page.emulateMedia({ colorScheme: 'dark' });
		await assertWcagAA(page, 'users dark mode with unclaimed profile');

		// Open Manage Unclaimed Profile sheet & check mobile 390x844 WCAG 2.2 AA
		await page.setViewportSize({ width: 390, height: 844 });
		await unifiedCard.getByRole('button', { name: /Manage/ }).click();
		const dialog = page.getByRole('dialog');
		await expect(dialog.getByRole('heading', { name: 'Manage Unclaimed Profile' })).toBeVisible();
		await expect(dialog.getByText('Account Role')).toHaveCount(0);
		await expect(dialog.getByText('Disable Account')).toHaveCount(0);
		await assertWcagAA(page, 'manage unclaimed profile mobile 390x844 dark');
		await page.emulateMedia({ colorScheme: 'light' });
		await assertWcagAA(page, 'manage unclaimed profile mobile 390x844 light');

		// Restore desktop viewport, switch to Promote & Danger tab, and Activate as Local Account
		await page.setViewportSize({ width: 1280, height: 800 });
		await dialog
			.getByRole('tablist', { name: 'Manage account sections' })
			.getByRole('tab', { name: 'Promote & Danger' })
			.click();
		await dialog.getByRole('button', { name: 'Activate' }).click();
		await dialog.locator('input[autocomplete="username"]').fill('unified_bob');
		await dialog.locator('input[autocomplete="new-password"]').fill('UnifiedBobPass123!');
		await dialog.getByRole('button', { name: 'Activate as Local Account' }).click();
		await expect(dialog).toBeHidden();

		const activatedCard = page.getByTestId('user-card').filter({ hasText: 'Unified Bob' }).first();
		await expect(activatedCard.getByText('Unclaimed')).toHaveCount(0);
		await expect(activatedCard.getByText('@unified_bob')).toBeVisible();

		// Create a second Unclaimed profile and Merge it into unified_bob
		await page.getByRole('button', { name: 'Create Unclaimed Profile' }).click();
		await page.getByPlaceholder('e.g. Alex').fill('Merge Me');
		await page.locator('[role="dialog"] button[aria-pressed="false"]:not(:disabled)').first().click();
		await page.locator('[role="dialog"]').getByRole('button', { name: 'Create Unclaimed Profile' }).click();

		const mergeCard = page.getByTestId('user-card').filter({ hasText: 'Merge Me' }).first();
		await expect(mergeCard).toBeVisible();
		await mergeCard.getByRole('button', { name: /Manage/ }).click();
		const mergeDialog = page.getByRole('dialog', { name: /Manage Unclaimed Profile/i });
		await mergeDialog
			.getByRole('tablist', { name: 'Manage account sections' })
			.getByRole('tab', { name: 'Promote & Danger' })
			.click();
		await mergeDialog.getByRole('button', { name: 'Merge' }).click();
		await mergeDialog.getByLabel('Target Account').click();
		await page.getByRole('option', { name: 'Unified Bob (@unified_bob) (LOCAL)' }).click();
		const conflictBox = mergeDialog.locator('input[type="checkbox"]').last();
		if (await conflictBox.isVisible()) {
			const isConflict = await mergeDialog.getByText(/Replace target account's existing link/).isVisible();
			if (isConflict) {
				await conflictBox.check();
			}
		}
		await mergeDialog.getByRole('button', { name: 'Merge into Account' }).click();
		const mergeConfirm = page.getByRole('dialog', { name: /Merge 'Merge Me' into/i });
		await expect(mergeConfirm).toBeVisible();
		// Reduced motion is emulated above, so Tier-2 confirmation falls back to classic Cancel / Confirm
		await mergeConfirm.getByRole('button', { name: 'Merge into account', exact: true }).click();
		await expect(mergeDialog).toBeHidden();
		await expect(page.getByTestId('user-card').filter({ hasText: 'Merge Me' })).toHaveCount(0);
	});
});
