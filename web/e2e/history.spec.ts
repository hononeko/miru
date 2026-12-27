import AxeBuilder from '@axe-core/playwright';
import { expect, test } from '@playwright/test';
import { startMockPlexServer, type MockPlexServer } from './helpers/mock-plex';
import {
	E2E_ADMIN_PASSWORD,
	E2E_ADMIN_USERNAME,
	loginViaUi,
	startMiruServer,
	type MiruServer
} from './helpers/miru-server';
import { createTautulliFixture, type TautulliFixture } from './helpers/tautulli-fixture';

test.describe('Playback History filtering, search, pagination, sorting & detail drawer', () => {
	let mockPlex: MockPlexServer;
	let miru: MiruServer;
	let fixture: TautulliFixture;

	test.beforeAll(async () => {
		mockPlex = await startMockPlexServer();
		miru = await startMiruServer({ mockPlex });
		fixture = createTautulliFixture();

		const cookie = await miru.apiLogin(E2E_ADMIN_USERNAME, E2E_ADMIN_PASSWORD);
		await miru.waitForUsers(cookie, 2);
		await miru.apiImportTautulli(cookie, fixture.filePath, false);
	});

	test.afterAll(async () => {
		fixture?.cleanup();
		await miru?.stop();
		await mockPlex?.stop();
	});

	test('paginates, searches, filters, sorts, opens play detail drawer and media details modal', async ({ page }) => {
		await loginViaUi(page, miru.baseUrl, E2E_ADMIN_USERNAME, E2E_ADMIN_PASSWORD);
		await page.getByRole('navigation', { name: 'Primary navigation' }).getByRole('link', { name: 'History' }).click();
		await expect(page).toHaveURL(`${miru.baseUrl}/history`);

		// Initial 30 plays paginated across 2 pages (25 + 5)
		await expect(page.getByTestId('playback-log-count')).toContainText('30 plays');
		await expect(page.getByText('Page 1 of 2 · 30 total')).toBeVisible();
		const desktopRows = page.locator('table tbody tr');
		await expect(desktopRows).toHaveCount(25);

		// Pagination Next -> Page 2 (5 rows) -> Prev -> Page 1
		await page.getByRole('button', { name: 'Next' }).click();
		await expect(page.getByText('Page 2 of 2 · 30 total')).toBeVisible();
		await expect(desktopRows).toHaveCount(5);
		await expect(page.getByRole('button', { name: 'Next' })).toBeDisabled();

		await page.getByRole('button', { name: 'Prev' }).click();
		await expect(page.getByText('Page 1 of 2 · 30 total')).toBeVisible();
		await expect(desktopRows).toHaveCount(25);

		// Direct page navigation: numbered page buttons (Go to page input only appears when totalPages > 7)
		const paginationNav = page.getByRole('navigation', { name: 'History pagination' });
		await paginationNav.getByRole('button', { name: 'Page 2' }).click();
		await expect(page.getByText('Page 2 of 2 · 30 total')).toBeVisible();
		await expect(page.getByRole('button', { name: 'Page 2' })).toHaveAttribute('aria-current', 'page');
		await expect(page.getByLabel('Go to page')).toHaveCount(0);

		await paginationNav.getByRole('button', { name: 'Page 1' }).click();
		await expect(page.getByText('Page 1 of 2 · 30 total')).toBeVisible();
		await expect(page.getByRole('button', { name: 'Page 1' })).toHaveAttribute('aria-current', 'page');

		// Jump to date calendar opens cleanly without crashing (F2)
		await page.getByRole('button', { name: 'Open calendar' }).click();
		await expect(page.getByRole('grid', { name: 'Calendar dates' })).toBeVisible();
		await page.keyboard.press('Escape');
		await expect(page.getByRole('grid', { name: 'Calendar dates' })).toBeHidden();

		// Jump to date: 100 days ago falls after the 26 newest plays (<= 55d old), landing on Page 2
		const toLocalIsoDate = (date: Date) =>
			`${date.getFullYear()}-${String(date.getMonth() + 1).padStart(2, '0')}-${String(date.getDate()).padStart(2, '0')}`;
		const hundredDaysAgo = new Date(Date.now() - 100 * 86_400_000);
		const jumpDateInput = page.getByLabel('Jump to date');
		await jumpDateInput.focus();
		await jumpDateInput.fill(toLocalIsoDate(hundredDaysAgo));
		await expect(page.getByText('Page 2 of 2 · 30 total')).toBeVisible();
		await expect(page.getByTestId('history-jump-status')).toContainText('page 2');
		await expect(jumpDateInput).toBeFocused();
		await expect(page.getByRole('button', { name: 'Clear filters' })).toBeVisible();

		// Clear filters clears Jump to date, dismisses jump status, and returns to Page 1
		await page.getByRole('button', { name: 'Clear filters' }).click();
		await expect(page.getByText('Page 1 of 2 · 30 total')).toBeVisible();
		await expect(jumpDateInput).toHaveValue('');
		await expect(page.getByTestId('history-jump-status')).toHaveCount(0);
		await expect(page.getByRole('button', { name: 'Clear filters' })).toHaveCount(0);

		// Jump back to today -> lands on Page 1
		await jumpDateInput.fill(toLocalIsoDate(new Date()));
		await expect(page.getByText('Page 1 of 2 · 30 total')).toBeVisible();
		await expect(page.getByTestId('history-jump-status')).toContainText('page 1');
		await page.getByRole('button', { name: 'Clear filters' }).click();
		await expect(jumpDateInput).toHaveValue('');

		// Keyboard shortcut `/` focuses search from outside inputs, but types `/` when already inside an input
		await page.getByTestId('page-header').click();
		const searchInput = page.getByLabel('Search playback history');
		await expect(searchInput).not.toBeFocused();
		await page.keyboard.press('/');
		await expect(searchInput).toBeFocused();
		await page.keyboard.type('/');
		await expect(searchInput).toHaveValue('/');
		await page.getByRole('button', { name: 'Clear search' }).click();
		await expect(searchInput).toHaveValue('');

		// Search filter
		await page.getByLabel('Search playback history').fill('Spirited');
		await expect(page.getByTestId('playback-log-count')).toContainText('6 plays');
		await expect(desktopRows).toHaveCount(6);
		await expect(desktopRows.first()).toContainText('Spirited Away');

		// Clear search button sits inside the search bar, on its right side, and clears the search
		const searchBox = (await page.getByLabel('Search playback history').boundingBox())!;
		const clearSearchBox = (await page.getByRole('button', { name: 'Clear search' }).boundingBox())!;
		expect(clearSearchBox.x).toBeGreaterThan(searchBox.x + searchBox.width / 2);
		expect(clearSearchBox.x + clearSearchBox.width).toBeLessThanOrEqual(searchBox.x + searchBox.width);
		expect(clearSearchBox.y).toBeGreaterThanOrEqual(searchBox.y);
		expect(clearSearchBox.y + clearSearchBox.height).toBeLessThanOrEqual(searchBox.y + searchBox.height);
		await page.getByRole('button', { name: 'Clear search' }).click();
		await expect(page.getByLabel('Search playback history')).toHaveValue('');
		await expect(page.getByTestId('playback-log-count')).toContainText('30 plays');
		await expect(page.getByRole('button', { name: 'Clear search' })).toHaveCount(0);

		// Clear search appears as soon as anything is typed, even a search that matches everything
		await page.getByLabel('Search playback history').fill('   ');
		await page.getByRole('button', { name: 'Clear search' }).click();
		await expect(page.getByLabel('Search playback history')).toHaveValue('');
		await expect(page.getByRole('button', { name: 'Clear search' })).toHaveCount(0);

		// Searchable facet (>8 options: Transcode Cause) selects cleanly on mouse click without double-toggling (F1)
		await page.getByLabel('Add filter').click();
		await page.getByRole('menuitem', { name: 'Transcode Cause' }).click();
		const burnInOption = page.getByRole('option', { name: 'Subtitle Burn-in' });
		await burnInOption.click();
		await expect(burnInOption).toHaveAttribute('aria-selected', 'true');
		await page.keyboard.press('Escape');
		await expect(page.getByRole('button', { name: 'Filter by transcode cause' })).toContainText('Subtitle Burn-in');
		await page.getByTestId('history-quick-filters').getByRole('button', { name: 'Clear filters' }).click();
		await expect(page.getByTestId('playback-log-count')).toContainText('30 plays');

		// Filter by User via interactive facet menu (Bob Viewer has 13 plays)
		await page.getByLabel('Add filter').click();
		await page.getByRole('menuitem', { name: 'User' }).click();
		await page.getByRole('option', { name: 'Bob Viewer' }).click();
		await page.keyboard.press('Escape');
		await expect(page.getByTestId('playback-log-count')).toContainText('13 plays');
		await expect(desktopRows).toHaveCount(13);

		// Combine with Media Type filter (Bob has 4 episodes: 2 Good News + 2 Half Loop)
		await page.getByLabel('Add filter').click();
		await page.getByRole('menuitem', { name: 'Media Type' }).click();
		await page.getByRole('option', { name: 'Episodes' }).click();
		await page.keyboard.press('Escape');
		await expect(page.getByTestId('playback-log-count')).toContainText('4 plays');
		await expect(desktopRows).toHaveCount(4);

		// Combine with Stream Decision filter (all 4 episodes are transcodes; Direct Play gives 0)
		await page.getByLabel('Add filter').click();
		await page.getByRole('menuitem', { name: 'Stream Decision' }).click();
		await page.getByRole('option', { name: 'Direct Play' }).click();
		await expect(page.locator('table').getByText('No plays match these filters')).toBeVisible();

		// Multi-select: add Transcode alongside Direct Play (OR within facet -> 4 plays, +1 badge)
		await page.getByRole('option', { name: 'Transcode', exact: true }).click();
		await page.keyboard.press('Escape');
		await expect(page.getByLabel('Filter by stream decision')).toContainText('+1');
		await expect(page.getByTestId('playback-log-count')).toContainText('4 plays');

		// Clear all filters
		await page.getByRole('button', { name: 'Clear filters' }).click();
		await expect(page.getByTestId('playback-log-count')).toContainText('30 plays');

		// Column headers sort by one column at a time; clicking the active one flips its direction
		const header = (name: string) => page.getByRole('columnheader', { name, exact: true });
		const sortedColumns = page.locator('th[aria-sort="ascending"], th[aria-sort="descending"]');
		await expect(header('When')).toHaveAttribute('aria-sort', 'descending');

		await header('Duration').getByRole('button').click();
		await expect(header('Duration')).toHaveAttribute('aria-sort', 'descending');
		await expect(header('When')).toHaveAttribute('aria-sort', 'none');
		await expect(sortedColumns).toHaveCount(1);

		await page.getByRole('button', { name: 'Next' }).click();
		await expect(page.getByText('Page 2 of 2 · 30 total')).toBeVisible();
		await header('Media').getByRole('button').click();
		await expect(page.getByText('Page 1 of 2 · 30 total')).toBeVisible();
		await expect(header('Media')).toHaveAttribute('aria-sort', 'ascending');
		await expect(sortedColumns).toHaveCount(1);
		await expect(desktopRows.first()).toContainText('Akira');

		await header('Media').getByRole('button').click();
		await expect(header('Media')).toHaveAttribute('aria-sort', 'descending');
		await expect(desktopRows.first()).toContainText('Spirited Away');

		await header('Media').getByRole('button').click();
		await expect(header('Media')).toHaveAttribute('aria-sort', 'ascending');
		await expect(desktopRows.first()).toContainText('Akira');

		// Clear filters resets the filters and leaves the sorted column alone
		await page.getByLabel('Add filter').click();
		await page.getByRole('menuitem', { name: 'Media Type' }).click();
		await page.getByRole('option', { name: 'Movies' }).click();
		await page.keyboard.press('Escape');
		await page.getByRole('button', { name: 'Clear filters' }).click();
		await expect(page.getByTestId('playback-log-count')).toContainText('30 plays');
		await expect(header('Media')).toHaveAttribute('aria-sort', 'ascending');

		// Search-bar key:value shorthand promotes into structured multi-select pills
		const historySearch = page.getByLabel('Search playback history');
		await historySearch.fill('decision:direct_play,transcode ');
		await expect(historySearch).toHaveValue('');
		await expect(page.getByLabel('Filter by stream decision')).toContainText('+1');
		await page.getByRole('button', { name: 'Clear filters' }).click();
		await expect(page.getByTestId('playback-log-count')).toContainText('30 plays');

		// A slow response for an earlier sort is aborted or ignored and never replaces the rows of the current one
		await page.route(/\/api\/v1\/history\?.*sortBy=title&sortDir=desc/, async (route) => {
			await new Promise((resolve) => setTimeout(resolve, 1_000));
			await route.continue().catch(() => {});
		});
		const slowSettled = Promise.race([
			page.waitForEvent('requestfailed', (req) => /sortBy=title&sortDir=desc/.test(req.url())),
			page.waitForResponse(/sortBy=title&sortDir=desc/)
		]);
		const currentSortResponse = page.waitForResponse(/sortBy=title&sortDir=asc/);
		await header('Media').getByRole('button').click();
		await header('Media').getByRole('button').click();
		await expect(header('Media')).toHaveAttribute('aria-sort', 'ascending');
		await Promise.all([slowSettled, currentSortResponse]);
		await page.waitForTimeout(200);
		await expect(desktopRows.first()).toContainText('Akira');
		await page.unrouteAll();

		// Open Play Detail Drawer by clicking the first row (non-title cell)
		await desktopRows.first().locator('td').first().click();
		const sheetDialog = page.getByRole('dialog');
		await expect(sheetDialog.getByRole('heading', { name: 'Play Details' })).toBeVisible();
		await expect(sheetDialog).toContainText('Akira');
		await expect(sheetDialog).toContainText(/Direct Stream/i);
		await page.keyboard.press('Escape');
		await expect(sheetDialog).not.toBeVisible();

		// Open Media Details Modal by clicking the media title button inside the row
		await desktopRows.first().getByRole('button', { name: 'Akira', exact: true }).click();
		const mediaDialog = page.locator('[role="dialog"].media-details-dialog');
		await expect(mediaDialog).toBeVisible();
		await expect(mediaDialog).toBeFocused();
		await expect(mediaDialog.getByRole('button', { name: 'Close media details' })).toHaveCount(0);
		await expect(mediaDialog.getByRole('button', { name: 'Close' })).not.toBeFocused();
		await expect(mediaDialog.getByRole('heading', { name: 'Akira' })).toBeVisible();
		await expect(mediaDialog).toContainText('Katsuhiro Otomo');
		await expect(mediaDialog).toContainText('Miru Play Summary');

		// Recent Plays section inside Media Details modal with expandable inline detail & WCAG 2.2 AA check
		const recentPlaysSection = mediaDialog.getByTestId('media-details-recent-plays');
		await expect(recentPlaysSection).toBeVisible();
		await expect(recentPlaysSection).toContainText('Recent Plays');
		const firstRecentRow = recentPlaysSection.locator('li > button[aria-expanded]').first();
		await expect(firstRecentRow).toHaveAttribute('aria-expanded', 'false');
		await firstRecentRow.click();
		await expect(firstRecentRow).toHaveAttribute('aria-expanded', 'true');
		await expect(recentPlaysSection).toContainText('Stream');
		await expect(recentPlaysSection).toContainText('Player & Network');
		await expect(recentPlaysSection).toContainText('Session Timing');

		const axeResults = await new AxeBuilder({ page })
			.include('[role="dialog"].media-details-dialog')
			.withTags(['wcag2a', 'wcag2aa', 'wcag21a', 'wcag21aa', 'wcag22aa'])
			.analyze();
		expect(axeResults.violations).toEqual([]);

		await mediaDialog.getByRole('button', { name: 'Close', exact: true }).click();
		await expect(mediaDialog).not.toBeVisible();
	});
});

test.describe('Music plays across Live, History, Codecs & Year in Review', () => {
	let mockPlex: MockPlexServer;
	let miru: MiruServer;
	let fixture: TautulliFixture;

	test.beforeAll(async () => {
		mockPlex = await startMockPlexServer({ includeMusicSection: true });
		miru = await startMiruServer({ mockPlex, extraEnv: { ENABLE_MUSIC: 'true' } });
		fixture = createTautulliFixture(undefined, { includeMusic: true });

		const cookie = await miru.apiLogin(E2E_ADMIN_USERNAME, E2E_ADMIN_PASSWORD);
		await miru.waitForLibrariesPopulated(cookie, 3, 3);
		await miru.waitForUsers(cookie, 2);
		await miru.apiImportTautulli(cookie, fixture.filePath, false);
	});

	test.afterAll(async () => {
		fixture?.cleanup();
		await miru?.stop();
		await mockPlex?.stop();
	});

	test('reports music honestly on Live Activity, History, Clients & Codecs, and Recap', async ({ page }) => {
		await loginViaUi(page, miru.baseUrl, E2E_ADMIN_USERNAME, E2E_ADMIN_PASSWORD);

		// 1. Live Activity omits music tracks from Recently Watched
		await expect(page.getByRole('heading', { name: 'Recently Watched' })).toBeVisible();
		await expect(page.getByRole('heading', { name: 'Recently Played' })).toHaveCount(0);
		await expect(page.getByRole('button', { name: /Feather/ })).toHaveCount(0);

		// 2. History page: Clients & Codecs (inside Analytics tab) excludes audio-only tracks from Video codecs and filters Music cleanly
		await page.getByRole('navigation', { name: 'Primary navigation' }).getByRole('link', { name: 'History' }).click();
		await expect(page).toHaveURL(`${miru.baseUrl}/history`);
		await expect(page.getByTestId('playback-log-count')).toContainText('34 plays');

		await page.getByRole('tab', { name: 'Analytics' }).click();
		const videoCodecsGroup = page.getByRole('group', { name: 'Video' });
		await expect(videoCodecsGroup).toBeVisible();
		await expect(videoCodecsGroup).not.toContainText('Unknown');
		const audioCodecsGroup = page.getByRole('group', { name: 'Audio' });
		await expect(audioCodecsGroup).toContainText('FLAC');

		await page.getByRole('tab', { name: 'Playback Log' }).click();
		await page.getByLabel('Add filter').click();
		await page.getByRole('menuitem', { name: 'Media Type' }).click();
		await page.getByRole('option', { name: 'Music' }).click();
		await expect(page.getByTestId('playback-log-count')).toContainText('4 plays');
		const desktopRows = page.locator('table tbody tr');
		await expect(desktopRows).toHaveCount(4);

		const featherRow = desktopRows.filter({ hasText: 'Feather' }).first();
		await expect(featherRow).toContainText('Nujabes · Modal Soul');
		await expect(featherRow).toContainText('Audio Transcode');
		await expect(featherRow).not.toContainText('SW Transcode');

		// 3. Play Detail Drawer uses Played wording and omits empty Video/Hardware Accel rows
		await featherRow.locator('td').first().click();
		const sheetDialog = page.getByRole('dialog');
		await expect(sheetDialog.getByRole('heading', { name: 'Play Details' })).toBeVisible();
		await expect(sheetDialog).toContainText('Played · 100%');
		await expect(sheetDialog).toContainText('Played / Paused');
		await expect(sheetDialog).not.toContainText('Watched ·');
		await expect(sheetDialog).not.toContainText('Hardware Accel');
		await page.keyboard.press('Escape');
		await expect(sheetDialog).not.toBeVisible();

		// 4. Media Details Modal uses Artist / Listen Time / Last played for music tracks
		await featherRow.getByRole('button', { name: 'Feather', exact: true }).click();
		const mediaDialog = page.locator('[role="dialog"].media-details-dialog');
		await expect(mediaDialog).toBeVisible();
		await expect(mediaDialog.getByRole('heading', { name: 'Feather' })).toBeVisible();
		await expect(mediaDialog).toContainText('Nujabes · Modal Soul · 2005');
		await expect(mediaDialog).toContainText('Artist');
		await expect(mediaDialog).toContainText('Listen Time');
		await expect(mediaDialog).toContainText('Last played');
		await expect(mediaDialog).not.toContainText('Director');
		await expect(mediaDialog).not.toContainText('Watch Time');
		await mediaDialog.getByRole('button', { name: 'Close', exact: true }).click();
		await expect(mediaDialog).not.toBeVisible();

		// 5. Year in Review separates music into Most Played Music and keeps it out of Most Rewatched
		const currentYear = new Date().getUTCFullYear();
		await page.clock.setFixedTime(new Date(`${currentYear}-12-15T12:00:00Z`));
		await page.goto(`${miru.baseUrl}/wrapped?year=${currentYear}`);
		const musicCard = page.getByRole('region', { name: 'Most Played Music' });
		await expect(musicCard).toBeVisible();
		await expect(musicCard).toContainText('Nujabes · Feather');
		await expect(musicCard).toContainText('2 listeners');
		await expect(musicCard).toContainText('3x');

		const rewatchedHeading = page.getByRole('heading', { name: 'Most Rewatched' });
		await expect(rewatchedHeading).toBeVisible();
		const rewatchedCard = rewatchedHeading.locator('..');
		await expect(rewatchedCard).not.toContainText('Feather');
		await expect(rewatchedCard).toContainText('Spirited Away');
	});
});
