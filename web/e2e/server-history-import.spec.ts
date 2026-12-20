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

test.describe('Native Media Server history import (ADR-004)', () => {
	let mockPlex: MockPlexServer;
	let mockJellyfin: MockJellyfinServer;
	let miru: MiruServer;

	test.beforeAll(async () => {
		const nowSec = Math.floor(Date.now() / 1000);
		mockPlex = await startMockPlexServer({ serverName: 'Home Plex' });
		mockPlex.setPlaybackHistory([
			{
				historyKey: '/status/sessions/history/all?key=1',
				ratingKey: '101',
				type: 'movie',
				title: 'Spirited Away',
				year: 2001,
				viewedAtSec: nowSec - 7_200,
				accountId: '1',
				deviceId: 'dev-appletv',
				librarySectionId: '1'
			},
			{
				historyKey: '/status/sessions/history/all?key=2',
				ratingKey: '102',
				type: 'movie',
				title: 'Akira',
				year: 1988,
				viewedAtSec: nowSec - 14_400,
				accountId: '1002',
				deviceId: 'dev-appletv',
				librarySectionId: '1'
			}
		]);

		mockJellyfin = await startMockJellyfinServer({ serverName: 'Studio Jellyfin' });
		mockJellyfin.setPlayedHistory([
			{
				userId: 'jf-u-alice',
				itemId: 'jf-m1',
				lastPlayedDateIso: new Date((nowSec - 10_800) * 1000).toISOString(),
				playCount: 1
			},
			{
				userId: 'jf-u-diana',
				itemId: 'jf-ep1',
				lastPlayedDateIso: new Date((nowSec - 21_600) * 1000).toISOString(),
				playCount: 1
			}
		]);

		miru = await startMiruServer({ mockPlex, mockJellyfin });
		await Promise.all([mockPlex.waitForWsClient(), mockJellyfin.waitForWsClient()]);

		const rawCookie = await miru.apiLogin(E2E_ADMIN_USERNAME, E2E_ADMIN_PASSWORD);
		await miru.waitForUsers(rawCookie, 4);
		await miru.waitForLibraries(rawCookie, 4);
	});

	test.afterAll(async () => {
		await miru?.stop();
		await mockJellyfin?.stop();
		await mockPlex?.stop();
	});

	test('hands off from /history empty state, runs Plex & Jellyfin preflight -> dry-run -> commit, and keeps mobile layout overflow-free', async ({
		page
	}) => {
		await loginViaUi(page, miru.baseUrl, E2E_ADMIN_USERNAME, E2E_ADMIN_PASSWORD);

		// 1. Admin 0-play empty state on /history shows Import Past History handoff CTA
		await page.goto(`${miru.baseUrl}/history`);
		const importCta = page.getByRole('link', { name: 'Import Past History' });
		await expect(importCta).toBeVisible();
		await importCta.click();

		// 2. Lands directly on Admin -> Import -> Media Server
		await expect(page).toHaveURL(/\/admin\?section=import&source=server/);
		const panel = page.locator('section').filter({ hasText: 'Import from Media Server' });
		await expect(panel).toBeVisible();

		// Ensure Home Plex is selected and preflight completes
		const serverSelect = panel.locator('#server-history-select');
		await expect(serverSelect).toBeVisible();
		if (!(await serverSelect.textContent())?.includes('Home Plex')) {
			await serverSelect.click();
			await page.getByRole('option', { name: /Home Plex/ }).click();
		}

		await expect(panel.getByText('Per-play log')).toBeVisible({ timeout: 15_000 });

		// Run inline Deep Sync if libraries aren't deep-synced yet
		const deepSyncBtn = panel.getByRole('button', { name: /Run Deep Sync/i });
		if (await deepSyncBtn.isVisible()) {
			await deepSyncBtn.click();
		}
		await expect(panel.getByText('Libraries synced')).toBeVisible({ timeout: 20_000 });

		// 3. Dry-run preview for Plex
		await panel.getByRole('button', { name: 'Preview Dry Run' }).click();
		await expect(panel.getByText('Dry-run preview')).toBeVisible({ timeout: 20_000 });
		await expect(panel.getByText('Already Imported').first()).toBeVisible();
		await expect(panel.getByText('Matched Existing').first()).toBeVisible();

		// 4. Commit Plex import & follow View History handoff
		await panel.getByRole('button', { name: 'Import History' }).click();
		await expect(panel.getByText('Import complete')).toBeVisible({ timeout: 20_000 });
		const viewHistoryLink = panel.getByRole('link', { name: /View History/i });
		await expect(viewHistoryLink).toBeVisible();
		await viewHistoryLink.click();

		await expect(page).toHaveURL(/\/history\?serverId=/);
		await expect(page.getByText('Spirited Away').first()).toBeVisible({ timeout: 15_000 });
		await expect(page.getByText('Akira').first()).toBeVisible();

		// 5. Switch to Studio Jellyfin (LAST_PLAYED_ONLY), dry-run, commit, then verify idempotent zero-change dry run
		await page.goto(`${miru.baseUrl}/admin?section=import&source=server`);
		await expect(panel).toBeVisible();
		await serverSelect.click();
		await page.getByRole('option', { name: /Studio Jellyfin/ }).click();

		await expect(panel.getByText('Latest play only')).toBeVisible({ timeout: 15_000 });
		await panel.getByRole('button', { name: 'Preview Dry Run' }).click();
		await expect(panel.getByText('Dry-run preview')).toBeVisible({ timeout: 20_000 });

		await panel.getByRole('button', { name: 'Import History' }).click();
		await expect(panel.getByText('Import complete')).toBeVisible({ timeout: 20_000 });

		// Re-running dry-run should detect all plays already imported and disable Import History
		await panel.getByRole('button', { name: 'Preview Dry Run' }).click();
		await expect(panel.getByText(/nothing new to import/i)).toBeVisible({ timeout: 20_000 });
		await expect(panel.getByRole('button', { name: 'Import History' })).toBeDisabled();

		// 6. Verify 375px mobile viewport has zero horizontal overflow on Media Server import panel
		await page.setViewportSize({ width: 375, height: 812 });
		await expect(panel).toBeVisible();
		const hasOverflow = await page.evaluate(
			() => document.documentElement.scrollWidth > document.documentElement.clientWidth
		);
		expect(hasOverflow).toBe(false);
	});
});
