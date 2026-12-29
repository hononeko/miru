import AxeBuilder from '@axe-core/playwright';
import { expect, test } from '@playwright/test';
import { startMockPlexServer, type MockPlexServer } from './helpers/mock-plex';
import { startMockSeerrServer, type MockSeerrServer } from './helpers/mock-seerr';
import {
	E2E_ADMIN_PASSWORD,
	E2E_ADMIN_USERNAME,
	loginViaUi,
	startMiruServer,
	type MiruServer
} from './helpers/miru-server';

const VIEWER_PASSWORD = 'IssuesViewer123!';

test.describe('Reported media issues queue, detail drawer, MediaDetails card & RBAC', () => {
	let mockPlex: MockPlexServer;
	let mockSeerr: MockSeerrServer;
	let miru: MiruServer;
	let adminCookie: string;

	test.beforeAll(async () => {
		mockPlex = await startMockPlexServer({ serverName: 'Home Plex' });
		mockSeerr = await startMockSeerrServer();
		miru = await startMiruServer({
			mockPlex,
			extraEnv: {
				ENABLE_SEERR_INTEGRATION: 'true'
			}
		});

		adminCookie = await miru.apiLogin(E2E_ADMIN_USERNAME, E2E_ADMIN_PASSWORD);
		await miru.waitForLibrariesPopulated(adminCookie, 2, 2);
		const users = await miru.waitForUsers(adminCookie, 2);
		const bob = users.find((u) => u.username === 'bob');
		if (!bob) {
			throw new Error(`Expected bob in users list, got: ${JSON.stringify(users)}`);
		}
		await miru.apiTriggerLibrarySync(adminCookie, true);

		await miru.apiCreateAccount(adminCookie, {
			username: 'bob_viewer',
			password: VIEWER_PASSWORD,
			email: 'bob@example.test',
			role: 'USER',
			linkedMediaUserIds: [bob.id]
		});
	});

	test.afterAll(async () => {
		await miru?.stop();
		await mockSeerr?.stop();
		await mockPlex?.stop();
	});

	test('admin syncs Seerr issues, sees nav count badge, filters/searches, inspects detail sheet & MediaDetailsIssuesCard, and non-admin is blocked', async ({
		browser
	}) => {
		test.setTimeout(90_000);
		const adminCtx = await browser.newContext({ reducedMotion: 'reduce' });
		const page = await adminCtx.newPage();

		try {
			await loginViaUi(page, miru.baseUrl, E2E_ADMIN_USERNAME, E2E_ADMIN_PASSWORD);

			// 1. Configure Seerr in Admin -> Integrations
			const putRes = await fetch(`${miru.baseUrl}/api/v1/admin/integrations/seerr`, {
				method: 'PUT',
				headers: { 'Content-Type': 'application/json', Cookie: adminCookie },
				body: JSON.stringify({
					baseUrl: mockSeerr.baseUrl,
					apiKey: mockSeerr.apiKey,
					enabled: true,
					externalUrl: 'https://seerr.example.test',
					showExternalUrlToViewers: true,
					allowTriage: true
				})
			});
			expect(putRes.ok).toBe(true);

			// Trigger reported issues sync and wait until the 3 seeded issues (2 open, 1 resolved) appear
			const syncRes = await fetch(`${miru.baseUrl}/api/v1/admin/issues/sync`, {
				method: 'POST',
				headers: { Cookie: adminCookie }
			});
			expect(syncRes.ok).toBe(true);

			await expect
				.poll(
					async () => {
						const res = await fetch(`${miru.baseUrl}/api/v1/admin/issues/summary`, {
							headers: { Cookie: adminCookie }
						});
						if (!res.ok) return { openCount: 0, totalCount: 0 };
						return (await res.json()) as { openCount: number; totalCount: number };
					},
					{ timeout: 15_000 }
				)
				.toMatchObject({ openCount: 2, totalCount: 3 });

			// 2. Navigate to / and verify Issues nav link with open count badge (2)
			await page.goto(`${miru.baseUrl}/`);
			const primaryNav = page.getByRole('navigation', { name: 'Primary navigation' });
			const issuesNavLink = primaryNav.getByRole('link', { name: /Issues/i });
			await expect(issuesNavLink).toBeVisible();
			await expect(issuesNavLink).toHaveAttribute('href', '/issues');
			await expect(issuesNavLink).toContainText('2');

			// 3. Open /issues and inspect Open tab (Akira + unadded Movie #693134 fallback)
			await issuesNavLink.click();
			await expect(page).toHaveURL(/\/issues$/);
			await expect(page.getByRole('heading', { name: 'Issues' })).toBeVisible();
			await expect(page.getByTestId('issue-row-card')).toHaveCount(2);
			await expect(page.getByRole('button', { name: 'Akira', exact: true })).toBeVisible();
			await expect(page.getByRole('button', { name: 'Movie #693134', exact: true })).toBeVisible();

			// Verify WCAG 2.2 AA compliance on populated /issues
			const listAxe = await new AxeBuilder({ page })
				.withTags(['wcag2a', 'wcag2aa', 'wcag21a', 'wcag21aa', 'wcag22aa'])
				.analyze();
			expect(listAxe.violations).toEqual([]);

			// 4. Filter by search query and clear
			const searchInput = page.getByRole('searchbox', {
				name: 'Search issues by title, reporter, or summary'
			});
			await searchInput.fill('highway');
			await expect(page.getByTestId('issue-row-card')).toHaveCount(1);
			await expect(page.getByRole('button', { name: 'Akira', exact: true })).toBeVisible();
			await page.getByRole('button', { name: 'Clear search' }).click();
			await expect(page.getByTestId('issue-row-card')).toHaveCount(2);

			// 5. Switch to Resolved tab -> Spirited Away
			await page.getByRole('tab', { name: /Resolved/i }).click();
			await expect(page.getByTestId('issue-row-card')).toHaveCount(1);
			await expect(page.getByRole('button', { name: 'Spirited Away', exact: true })).toBeVisible();

			// Back to Open tab and open Akira detail sheet (?issue=<id>)
			await page.getByRole('tab', { name: /Open/i }).click();
			await page.getByRole('button', { name: 'Akira', exact: true }).click();
			await expect(page).toHaveURL(/\/issues\?.*issue=/);
			const akiraIssueId = new URL(page.url()).searchParams.get('issue');
			expect(akiraIssueId).toBeTruthy();

			const detailBody = page.getByTestId('issue-detail-sheet-body');
			await expect(detailBody).toBeVisible();
			await expect(detailBody.getByTestId('issue-activity-section')).toContainText(
				'Checking the SRT timing against the Blu-ray track.'
			);
			await expect(detailBody.getByRole('link', { name: /Open in Seerr/i })).toHaveAttribute(
				'href',
				'https://seerr.example.test/issues/2001'
			);
			await expect(detailBody.getByRole('link', { name: /Open in Seerr/i })).toHaveAttribute(
				'rel',
				'noopener noreferrer'
			);

			const sheetAxe = await new AxeBuilder({ page })
				.withTags(['wcag2a', 'wcag2aa', 'wcag21a', 'wcag21aa', 'wcag22aa'])
				.analyze();
			expect(sheetAxe.violations).toEqual([]);

			// 6. Click "View in Library" -> MediaDetailsModal shows MediaDetailsIssuesCard linking back to /issues?issue=<id>
			await detailBody.getByRole('button', { name: 'View in Library' }).click();
			const akiraDialog = page.locator('[role="dialog"].media-details-dialog');
			await expect(akiraDialog).toBeVisible();

			const issuesCard = akiraDialog.getByTestId('media-details-issues-card');
			await expect(issuesCard).toBeVisible();
			await expect(issuesCard).toContainText('1 open reported issue');
			await expect(issuesCard).toContainText('Subtitles');
			const viewIssueLink = issuesCard.getByRole('link', { name: /View issue/i });
			await expect(viewIssueLink).toHaveAttribute(
				'href',
				`/issues?issue=${encodeURIComponent(akiraIssueId!)}`
			);

			const modalAxe = await new AxeBuilder({ page })
				.withTags(['wcag2a', 'wcag2aa', 'wcag21a', 'wcag21aa', 'wcag22aa'])
				.analyze();
			expect(modalAxe.violations).toEqual([]);

			// Clicking "View issue" closes MediaDetailsModal and reopens IssueDetailSheet on /issues?issue=...
			await viewIssueLink.click();
			await expect(akiraDialog).toHaveCount(0);
			await expect(page).toHaveURL(
				new RegExp(`/issues\\?issue=${akiraIssueId!.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')}$`)
			);
			await expect(page.getByTestId('issue-detail-sheet-body')).toBeVisible();
			await page.keyboard.press('Escape');
			await expect(page.getByTestId('issue-detail-sheet-body')).toHaveCount(0);
		} finally {
			await adminCtx.close();
		}

		// 7. Non-admin viewer (bob_viewer) cannot see Issues nav link, is blocked on /issues, gets 403 on API, and sees no reportedIssues card
		const viewerCtx = await browser.newContext();
		const viewerPage = await viewerCtx.newPage();
		try {
			await loginViaUi(viewerPage, miru.baseUrl, 'bob_viewer', VIEWER_PASSWORD);
			const nav = viewerPage.getByRole('navigation', { name: 'Primary navigation' });
			await expect(nav.getByRole('link', { name: /Issues/i })).toHaveCount(0);

			const apiStatus = await viewerPage.evaluate(async () => {
				const res = await fetch('/api/v1/admin/issues');
				return res.status;
			});
			expect(apiStatus).toBe(403);

			const mediaHasReportedIssues = await viewerPage.evaluate(async () => {
				const res = await fetch('/api/v1/media/102');
				if (!res.ok) return null;
				const json = (await res.json()) as { reportedIssues?: unknown };
				return json.reportedIssues ?? null;
			});
			expect(mediaHasReportedIssues).toBeNull();

			await viewerPage.goto(`${miru.baseUrl}/issues`);
			await expect(viewerPage.getByText('Admin access required')).toBeVisible();
		} finally {
			await viewerCtx.close();
		}
	});
});
