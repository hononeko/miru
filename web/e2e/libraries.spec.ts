import fs from 'node:fs/promises';
import { expect, test } from '@playwright/test';
import { startMockPlexServer, type MockPlexServer } from './helpers/mock-plex';
import {
	E2E_ADMIN_PASSWORD,
	E2E_ADMIN_USERNAME,
	loginViaUi,
	startMiruServer,
	type MiruServer
} from './helpers/miru-server';

const VIEWER_PASSWORD = 'LibraryViewer123!';

test.describe('Libraries browsing, admin-triggered deep sync & media details', () => {
	let mockPlex: MockPlexServer;
	let miru: MiruServer;
	let adminCookie: string;

	test.beforeAll(async () => {
		mockPlex = await startMockPlexServer({ includeEmptySection: true });
		miru = await startMiruServer({ mockPlex });

		adminCookie = await miru.apiLogin(E2E_ADMIN_USERNAME, E2E_ADMIN_PASSWORD);
		await miru.waitForLibrariesPopulated(adminCookie, 3, 2);
		const users = await miru.waitForUsers(adminCookie, 2);
		const bob = users.find((u) => u.username === 'bob');
		if (!bob) {
			throw new Error(`Expected bob in users list, got: ${JSON.stringify(users)}`);
		}
		await miru.apiTriggerLibrarySync(adminCookie, false);

		await miru.apiCreateAccount(adminCookie, {
			username: 'bob_viewer',
			password: VIEWER_PASSWORD,
			role: 'USER',
			linkedMediaUserIds: [bob.id]
		});
		await miru.apiCreateAccount(adminCookie, {
			username: 'unlinked_viewer',
			password: VIEWER_PASSWORD,
			role: 'USER',
			linkedMediaUserIds: []
		});
	});

	test.afterAll(async () => {
		await miru?.stop();
		await mockPlex?.stop();
	});

	test('admin triggers deep library sync, browses sections, and inspects media details', async ({ page }) => {
		await loginViaUi(page, miru.baseUrl, E2E_ADMIN_USERNAME, E2E_ADMIN_PASSWORD);
		await page.getByRole('navigation', { name: 'Primary navigation' }).getByRole('link', { name: 'Libraries' }).click();
		await expect(page).toHaveURL(`${miru.baseUrl}/libraries`);

		// Initial background deep scan populates non-empty sections automatically while Hide 0 B libraries hides empty sections by default
		const hideZeroSwitch = page.getByRole('switch', { name: 'Hide 0 B libraries' });
		await expect(hideZeroSwitch).toHaveAttribute('aria-checked', 'true');
		const sectionsRegion = page.getByRole('region', { name: 'Library sections' });
		await expect(sectionsRegion.getByRole('link', { name: /Movies/ })).toBeVisible();
		await expect(sectionsRegion.getByRole('link', { name: /TV Shows/ })).toContainText('1 season · 2 episodes');
		await expect(sectionsRegion.getByRole('link', { name: /Empty Photos/ })).toHaveCount(0);

		// Toggling Hide 0 B libraries off reveals 0 B sections, and toggling back on hides them again
		await hideZeroSwitch.click();
		await expect(hideZeroSwitch).toHaveAttribute('aria-checked', 'false');
		await expect(sectionsRegion.getByRole('link', { name: /Empty Photos/ })).toBeVisible();
		await hideZeroSwitch.click();
		await expect(hideZeroSwitch).toHaveAttribute('aria-checked', 'true');
		await expect(sectionsRegion.getByRole('link', { name: /Empty Photos/ })).toHaveCount(0);

		// Admin can still trigger an on-demand deep sync cleanly
		await page.getByRole('button', { name: 'Sync Libraries' }).click();
		await expect(page.getByText(/Synced 3 sections \(5 items\)/)).toBeVisible();
		await expect(sectionsRegion.getByRole('link', { name: /Movies/ })).toBeVisible();
		await expect(sectionsRegion.getByRole('link', { name: /TV Shows/ })).toContainText('1 season · 2 episodes');

		// Overview hero card, Storage ROI section & cross-library Recently Added populate after deep sync
		const overview = page.getByRole('region', { name: 'Library overview' });
		await expect(overview).toContainText('Total Storage');
		await expect(overview).toContainText('Storage Footprint');
		await expect(overview).not.toContainText('Click a segment to inspect');
		await expect(overview).toContainText('Storage Hygiene');

		const roiSection = page.getByRole('region', { name: 'Storage ROI' });
		await expect(roiSection).toBeVisible();
		await expect(roiSection).toContainText('Watch Efficiency');
		await expect(roiSection).toContainText('Video Quality Tiers');
		await expect(roiSection.getByRole('link', { name: 'Movies' })).toHaveAttribute('href', /\/libraries\/1\?.*tab=hygiene/);

		const crossLibraryRecent = page.getByRole('region', { name: 'Recently added across libraries' });
		await expect(crossLibraryRecent).toBeVisible();
		await expect(crossLibraryRecent.getByRole('button', { name: /Spirited Away/ })).toBeVisible();

		// 1-click Hygiene inspect link opens the largest stale section directly on its Hygiene tab with Section Storage ROI
		await overview.getByRole('link', { name: /Inspect/i }).click();
		await expect(page).toHaveURL(/\/libraries\/.+\?.*tab=hygiene/);
		await expect(page.getByRole('tab', { name: 'Hygiene & ROI' })).toHaveAttribute('aria-selected', 'true');
		await expect(page.getByRole('region', { name: 'Section storage ROI' })).toBeVisible();
		await page.locator('main').getByRole('link', { name: 'Libraries' }).click();
		await expect(page).toHaveURL(`${miru.baseUrl}/libraries`);

		// Open Movies section detail page -> breakdown, Growth History & Recently Added grid populated
		await sectionsRegion.getByRole('link', { name: /Movies/ }).click();
		await expect(page).toHaveURL(/\/libraries\/1/);
		await expect(page.getByRole('heading', { name: 'Movies · Technical Breakdown' })).toBeVisible();
		await expect(page.getByRole('heading', { name: 'Growth History' })).toBeVisible();
		await expect(page.getByText('No additions or removals recorded yet')).toBeVisible();
		await expect(page.getByRole('heading', { name: 'Recently Added · Movies' })).toBeVisible();
		await expect(page.getByRole('button', { name: /Spirited Away/ })).toBeVisible();
		await expect(page.getByRole('button', { name: /Akira/ })).toBeVisible();
		await expect(page.getByRole('button', { name: /Blade Runner 2049/ })).toBeVisible();

		// Open Movie Media Details modal from Recently Added poster
		await page.getByRole('button', { name: /Spirited Away/ }).click();
		const mediaDialog = page.locator('[role="dialog"].media-details-dialog');
		await expect(mediaDialog).toBeVisible();
		await expect(mediaDialog.getByRole('heading', { name: 'Spirited Away' })).toBeVisible();
		await expect(mediaDialog).toContainText('Hayao Miyazaki');
		await expect(mediaDialog).toContainText('Technical Specs');
		await mediaDialog.getByRole('button', { name: 'Close', exact: true }).click();
		await expect(mediaDialog).not.toBeVisible();

		// Return to Libraries overview, open TV Shows detail page, and verify grouped episode card + Media Details
		await page.locator('main').getByRole('link', { name: 'Libraries' }).click();
		await expect(page).toHaveURL(`${miru.baseUrl}/libraries`);
		await sectionsRegion.getByRole('link', { name: /TV Shows/ }).click();
		await expect(page).toHaveURL(/\/libraries\/2/);
		await expect(page.getByRole('heading', { name: 'TV Shows · Technical Breakdown' })).toBeVisible();
		const severanceGroup = page.getByRole('button', { name: /Severance.*2 new episodes/i });
		await expect(severanceGroup).toBeVisible();

		await severanceGroup.click();
		await expect(mediaDialog).toBeVisible();
		await expect(mediaDialog.getByTestId('media-details-series-context')).toBeVisible();
		await expect(mediaDialog.getByRole('button', { name: 'View Series' })).toBeVisible();
		await expect(mediaDialog).toContainText('Severance');
		await mediaDialog.getByRole('button', { name: 'Close', exact: true }).click();

		// Switch to Hygiene & ROI tab and verify threshold, sortable table, cards toggle, and CSV export
		await page.getByRole('tab', { name: 'Hygiene & ROI' }).click();
		await expect(page.getByText('Reclaimable Storage')).toBeVisible();
		await expect(page.getByRole('heading', { name: 'Stale & Unwatched Media · TV Shows' })).toBeVisible();
		await page.getByRole('radiogroup', { name: 'Unwatched threshold' }).getByRole('radio', { name: 'Never played' }).click();
		await page.getByRole('radiogroup', { name: 'Stale media sort' }).getByRole('radio', { name: 'Oldest first' }).click();
		await expect(page.getByRole('button', { name: /Half Loop/ })).toBeVisible();

		// Sortable table is default, hides the redundant Server column on a single-server section, and updates aria-sort
		const staleTable = page.locator('table');
		await expect(staleTable).toBeVisible();
		for (const headerName of ['Title', 'Size', 'Added', 'Last Played']) {
			await expect(staleTable.getByRole('columnheader', { name: headerName, exact: true })).toBeVisible();
		}
		await expect(staleTable.getByRole('columnheader', { name: 'Server', exact: true })).toHaveCount(0);
		const staleRows = staleTable.locator('tbody tr');
		await expect(staleRows).toHaveCount(2);
		const titleHeader = staleTable.getByRole('columnheader', { name: 'Title', exact: true });
		await titleHeader.getByRole('button').click();
		await expect(titleHeader).toHaveAttribute('aria-sort', 'ascending');
		await titleHeader.getByRole('button').click();
		await expect(titleHeader).toHaveAttribute('aria-sort', 'descending');

		// Switch between Cards and Table views
		const staleViewGroup = page.getByRole('radiogroup', { name: 'Stale media view' });
		await staleViewGroup.getByRole('radio', { name: 'Cards' }).click();
		await expect(staleTable).toHaveCount(0);
		await expect(page.getByRole('button', { name: /Half Loop/ })).toBeVisible();
		await staleViewGroup.getByRole('radio', { name: 'Table' }).click();
		await expect(staleTable).toBeVisible();

		// Export CSV downloads full filtered dataset with headers and server named per row
		const [download] = await Promise.all([
			page.waitForEvent('download'),
			page.getByRole('button', { name: 'Export CSV' }).click()
		]);
		expect(download.suggestedFilename()).toBe('miru-stale-tv-shows-never-played.csv');
		const csvPath = await download.path();
		expect(csvPath).toBeTruthy();
		const csvContent = await fs.readFile(csvPath!, 'utf8');
		expect(csvContent.split('\r\n')[0]).toBe(
			'Title,Series / Artist,Album,Year,Type,Server,Server Type,Size Bytes,Size,Resolution,Video Codec,Audio Codec,Added,Last Played,Play Count,Rating Key'
		);
		expect(csvContent).toContain('Half Loop,Severance');
		expect(csvContent).toContain('Miru Lab Plex');
	});

	test('non-admin USER sees only shared Plex libraries, handles unshared /403 routes, and updates on revocation', async ({ page }) => {
		await loginViaUi(page, miru.baseUrl, 'bob_viewer', VIEWER_PASSWORD);
		await page.getByRole('navigation', { name: 'Primary navigation' }).getByRole('link', { name: 'Libraries' }).click();
		await expect(page).toHaveURL(`${miru.baseUrl}/libraries`);

		// Bob has Movies (key 1) shared in mockPlex, not TV Shows (key 2)
		await expect(page.getByRole('link', { name: /Movies/ })).toBeVisible();
		await expect(page.getByRole('link', { name: /TV Shows/ })).toHaveCount(0);
		await expect(page.getByRole('button', { name: 'Sync Libraries' })).toHaveCount(0);
		const viewerOverview = page.getByRole('region', { name: 'Library overview' });
		await expect(viewerOverview).toContainText('Total Runtime');
		await expect(viewerOverview).not.toContainText('Storage Hygiene');
		await expect(page.getByRole('region', { name: 'Storage ROI' })).toHaveCount(0);
		const viewerRecent = page.getByRole('region', { name: 'Recently added across libraries' });
		await expect(viewerRecent.getByRole('button', { name: /Spirited Away/ })).toBeVisible();
		await expect(viewerRecent.getByRole('button', { name: /Severance/ })).toHaveCount(0);

		// Open Movies detail page: the hygiene & storage ROI reports are for admins only, in the UI and the API
		await page.getByRole('link', { name: /Movies/ }).click();
		await expect(page.getByRole('heading', { name: 'Movies · Technical Breakdown' })).toBeVisible();
		await expect(page.getByText('Hygiene & ROI')).toHaveCount(0);
		const staleReport = await page.request.get(`${miru.baseUrl}/api/v1/libraries/1/stale`);
		expect(staleReport.status()).toBe(403);
		const roiOverview = await page.request.get(`${miru.baseUrl}/api/v1/libraries/storage-roi`);
		expect(roiOverview.status()).toBe(403);
		const roiSection = await page.request.get(`${miru.baseUrl}/api/v1/libraries/1/storage-roi`);
		expect(roiSection.status()).toBe(403);

		// Direct navigation to unshared section shows access unavailable instead of crashing
		await page.goto(`${miru.baseUrl}/libraries/2`);
		await expect(page.getByText('Library access unavailable')).toBeVisible();

		// Media details and artwork allow shared section 1 (Movies 101) and forbid unshared section 2 (Episode 202)
		const allowedDetails = await page.request.get(`${miru.baseUrl}/api/v1/media/101`);
		expect(allowedDetails.status()).toBe(200);
		const allowedThumb = await page.request.get(`${miru.baseUrl}/api/v1/media/101/thumb`);
		expect(allowedThumb.status()).toBe(200);

		const forbiddenDetails = await page.request.get(`${miru.baseUrl}/api/v1/media/202`);
		expect(forbiddenDetails.status()).toBe(403);
		const forbiddenThumb = await page.request.get(`${miru.baseUrl}/api/v1/media/202/thumb`);
		expect(forbiddenThumb.status()).toBe(403);

		// Revoke Bob's shared access and trigger admin sync -> USER now sees empty shared-library state
		mockPlex.setSharedServers([]);
		await miru.apiTriggerLibrarySync(adminCookie, false);
		await page.goto(`${miru.baseUrl}/libraries`);
		await expect(page.getByText('No libraries shared with your account')).toBeVisible();
	});

	test('unlinked USER sees unlinked empty state on /libraries', async ({ page }) => {
		await loginViaUi(page, miru.baseUrl, 'unlinked_viewer', VIEWER_PASSWORD);
		await page.getByRole('navigation', { name: 'Primary navigation' }).getByRole('link', { name: 'Libraries' }).click();
		await expect(page).toHaveURL(`${miru.baseUrl}/libraries`);
		await expect(page.getByText('No media user linked to your account')).toBeVisible();
	});
});
