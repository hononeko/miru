import fs from 'node:fs/promises';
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

const VIEWER_PASSWORD = 'RequestsViewer123!';

test.describe('Unified media requests queue, triage, analytics & RBAC', () => {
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

	test('admin configures Seerr, auto-syncs baseline requests, triages inline and via detail sheet, and toggles per-integration requests flag', async ({
		page
	}) => {
		test.setTimeout(90_000);
		await loginViaUi(page, miru.baseUrl, E2E_ADMIN_USERNAME, E2E_ADMIN_PASSWORD);

		// 1. Configure Seerr in Admin -> Integrations and verify Test + Save triggers automatic baseline sync
		await page.goto(`${miru.baseUrl}/admin#integrations`);
		const seerrPanel = page.getByTestId('seerr-integration-panel');
		await expect(seerrPanel).toBeVisible();
		await expect(seerrPanel.getByTestId('seerr-integration-toggle')).toHaveAttribute('aria-expanded', 'false');
		await seerrPanel.getByTestId('seerr-integration-toggle').click();
		await expect(seerrPanel.getByTestId('seerr-integration-toggle')).toHaveAttribute('aria-expanded', 'true');

		await seerrPanel.getByLabel('Base URL').fill(mockSeerr.baseUrl);
		await seerrPanel.getByLabel('API Key').fill(mockSeerr.apiKey);
		await seerrPanel.getByLabel('External URL (optional)').fill('https://seerr.example.test');
		await seerrPanel.getByRole('switch', { name: /Show.*Open in Seerr.*links to non-admin viewers/i }).click();

		await seerrPanel.getByRole('button', { name: 'Test Connection' }).click();
		await expect(seerrPanel.getByTestId('seerr-test-result')).toContainText('Connected to Seerr v3.3.0');

		await seerrPanel.getByRole('button', { name: 'Save Settings' }).click();
		await expect(page.getByText('Seerr settings saved')).toBeVisible();

		// 1b. One-click Seerr Instant Sync Webhook auto-config -> live Bearer TEST_NOTIFICATION round-trip -> rotate -> remove
		const seerrWebhookSection = seerrPanel.getByTestId('seerr-inbound-webhook-section');
		await expect(seerrWebhookSection).toBeVisible();
		await seerrWebhookSection.getByRole('button', { name: 'Auto-configure in Seerr' }).click();
		await expect(seerrWebhookSection.getByTestId('seerr-webhook-test-result')).toContainText(
			'Test notification delivered from Seerr'
		);
		await expect(seerrWebhookSection).toContainText('Auto-configured');
		await expect(seerrWebhookSection).toContainText('Bearer');
		await expect(seerrWebhookSection).toContainText('Seerr test ping');

		await seerrWebhookSection.getByRole('button', { name: 'Remove' }).click();
		await page.getByRole('button', { name: 'Remove webhook', exact: true }).click();
		await expect(seerrWebhookSection.getByTestId('seerr-webhook-autoconfig-form')).toBeVisible();

		// Wait for the automatic baseline sync triggered by saveConfig(enabled=true) to populate cache
		await expect
			.poll(
				async () => {
					const res = await fetch(`${miru.baseUrl}/api/v1/admin/requests/summary`, {
						headers: { Cookie: adminCookie }
					});
					if (!res.ok) return 0;
					const json = (await res.json()) as { total: number };
					return json.total;
				},
				{ timeout: 15_000 }
			)
			.toBe(5);

		// 2. Navigate to /requests via sidebar link (with pending count badge)
		await page.goto(`${miru.baseUrl}/requests`);
		await expect(page.getByRole('heading', { name: 'Requests' })).toBeVisible();
		const primaryNav = page.getByRole('navigation', { name: 'Primary navigation' });
		await expect(primaryNav.getByRole('link', { name: /Requests/i })).toContainText('3');

		// Pending tab shows all 3 pending un-added movies resolved via Seerr metadata fallback
		await expect(page.getByRole('button', { name: 'Dune: Part Two', exact: true })).toBeVisible();
		await expect(page.getByRole('button', { name: 'Past Lives', exact: true })).toBeVisible();
		await expect(page.getByRole('button', { name: 'Arrival', exact: true })).toBeVisible();

		// 3. Search filters by title and clears cleanly
		const searchInput = page.getByRole('searchbox', { name: 'Search requests by title or requester' });
		await searchInput.fill('Dune');
		await expect(page.getByRole('button', { name: 'Dune: Part Two', exact: true })).toBeVisible();
		await expect(page.getByRole('button', { name: 'Past Lives', exact: true })).toHaveCount(0);
		await page.getByRole('button', { name: 'Clear search' }).click();
		await expect(page.getByTestId('request-row-card')).toHaveCount(3);
		await expect(page.getByRole('button', { name: 'Past Lives', exact: true })).toBeVisible();

		// 4. Inline Approve with 3s Undo -> cancel undo first, then approve for real
		const duneRow = page.getByTestId('request-row-card').filter({ hasText: 'Dune: Part Two' });
		await expect(duneRow).toHaveCount(1);
		await duneRow.getByRole('button', { name: 'Approve', exact: true }).click();
		await expect(duneRow.getByTestId('request-approve-pending')).toBeVisible();
		await duneRow.getByRole('button', { name: 'Undo', exact: true }).click();
		await expect(duneRow.getByRole('button', { name: 'Approve', exact: true })).toBeVisible();

		await duneRow.getByRole('button', { name: 'Approve', exact: true }).click();
		await expect(page.getByTestId('request-row-card').filter({ hasText: 'Dune: Part Two' })).toHaveCount(0, {
			timeout: 10_000
		});

		// 5. Inline Decline with confirmation popover
		const pastLivesRow = page.getByTestId('request-row-card').filter({ hasText: 'Past Lives' });
		await pastLivesRow.getByRole('button', { name: 'Decline', exact: true }).click();
		await page.getByRole('button', { name: 'Decline request', exact: true }).click();
		await expect(page.getByTestId('request-row-card').filter({ hasText: 'Past Lives' })).toHaveCount(0, {
			timeout: 10_000
		});

		// 6. Open Detail Sheet (?request=<id>) for Arrival and Cancel Seerr request -> closes cleanly with no 404
		const arrivalRow = page.getByTestId('request-row-card').filter({ hasText: 'Arrival' });
		await arrivalRow.getByRole('button', { name: 'Arrival', exact: true }).click();
		await expect(page).toHaveURL(/\/requests\?.*request=/);
		const detailBody = page.getByTestId('request-detail-sheet-body');
		await expect(detailBody).toBeVisible();
		await expect(detailBody.getByRole('link', { name: 'Open in Seerr' })).toHaveAttribute(
			'href',
			'https://seerr.example.test/movie/329865'
		);

		await detailBody.getByRole('button', { name: 'Cancel', exact: true }).click();
		await page.getByRole('button', { name: 'Cancel request', exact: true }).click();

		// Sheet closes cleanly, URL loses ?request=, and Arrival is gone without a 404 alert
		await expect(detailBody).toHaveCount(0);
		await expect(page).not.toHaveURL(/[?&]request=/);
		await expect(page.getByText('No approvals waiting')).toBeVisible();

		// 7. Retry Failed TV request (Andor) -> moves to In Progress
		await page.getByRole('button', { name: 'View 1 failed' }).click();
		const andorRow = page.getByTestId('request-row-card').filter({ hasText: 'Andor' });
		await expect(andorRow).toBeVisible();
		await expect(andorRow).toContainText('Seasons 1–2');
		await andorRow.getByRole('button', { name: 'Retry', exact: true }).click();
		await expect(page.getByText('No failed requests')).toBeVisible();

		// In Progress tab now contains both Dune: Part Two and Andor
		await page.getByRole('tab', { name: /In Progress/i }).click();
		await expect(page.getByTestId('request-row-card')).toHaveCount(2);
		await expect(page.getByRole('button', { name: 'Dune: Part Two', exact: true })).toBeVisible();
		await expect(page.getByRole('button', { name: 'Andor', exact: true })).toBeVisible();

		// Done tab contains Akira (available in Plex library -> View in Library -> MediaDetailsModal -> View in Requests) and declined Past Lives
		await page.getByRole('tab', { name: /Done/i }).click();
		await expect(page.getByTestId('request-row-card')).toHaveCount(2);
		await expect(page.getByRole('button', { name: 'Akira', exact: true })).toBeVisible();
		await expect(page.getByRole('button', { name: 'Past Lives', exact: true })).toBeVisible();

		await page.getByRole('button', { name: 'Akira', exact: true }).click();
		await expect(page).toHaveURL(/\/requests\?.*request=/);
		const akiraRequestId = new URL(page.url()).searchParams.get('request');
		expect(akiraRequestId).toBeTruthy();
		const akiraSheetBody = page.getByTestId('request-detail-sheet-body');
		await akiraSheetBody.getByRole('button', { name: 'View in Library' }).click();

		const akiraDialog = page.locator('[role="dialog"].media-details-dialog');
		await expect(akiraDialog).toBeVisible();
		const viewInRequestsLink = akiraDialog
			.getByTestId('media-details-seerr-provenance')
			.getByRole('link', { name: 'View in Requests' });
		await expect(viewInRequestsLink).toHaveAttribute(
			'href',
			`/requests?request=${encodeURIComponent(akiraRequestId!)}`
		);
		await viewInRequestsLink.click();
		await expect(akiraDialog).toHaveCount(0);
		await expect(page).toHaveURL(new RegExp(`/requests\\?request=${akiraRequestId!.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')}$`));
		await expect(page.getByTestId('request-detail-sheet-body')).toBeVisible();
		await page.keyboard.press('Escape');
		await expect(page.getByTestId('request-detail-sheet-body')).toHaveCount(0);

		// 8. Toggle Enable requests off in Admin -> Integrations -> verify /requests hides Seerr requests & sidebar link disappears
		await page.goto(`${miru.baseUrl}/admin#integrations`);
		await page.getByTestId('seerr-integration-toggle').click();
		await expect(page.getByRole('switch', { name: /Allow inline triage actions/i })).toHaveCount(0);
		const requestsSwitch = page.getByRole('switch', { name: /Enable requests/i });
		await expect(requestsSwitch).toHaveAttribute('aria-checked', 'true');
		await requestsSwitch.click();
		await expect(requestsSwitch).toHaveAttribute('aria-checked', 'false');
		await page.getByRole('button', { name: 'Save Settings' }).click();
		await expect(page.getByText('Seerr settings saved')).toBeVisible();

		await page.goto(`${miru.baseUrl}/requests?view=in_progress`);
		await expect(page.getByText('No active request sources')).toBeVisible();
		await expect(
			page.getByRole('navigation', { name: 'Primary navigation' }).getByRole('link', { name: /Requests/i })
		).toHaveCount(0);

		// Re-enable requests so state stays clean for subsequent test
		await page.goto(`${miru.baseUrl}/admin#integrations`);
		await page.getByTestId('seerr-integration-toggle').click();
		await page.getByRole('switch', { name: /Enable requests/i }).click();
		await page.getByRole('button', { name: 'Save Settings' }).click();
		await expect(page.getByText('Seerr settings saved')).toBeVisible();
		await expect
			.poll(
				async () => {
					const res = await fetch(`${miru.baseUrl}/api/v1/admin/requests/summary`, {
						headers: { Cookie: adminCookie }
					});
					if (!res.ok) return false;
					const json = (await res.json()) as { hasSources: boolean };
					return json.hasSources;
				},
				{ timeout: 15_000 }
			)
			.toBe(true);
	});

	test('surfaces Request Funnel, Zombie Requests CSV export, and enforces non-admin RBAC on /requests, /profile, and MediaDetailsModal', async ({
		browser
	}) => {
		// Ensure Seerr is configured & synced even when this test runs standalone
		const cfgRes = await fetch(`${miru.baseUrl}/api/v1/admin/integrations/seerr`, {
			headers: { Cookie: adminCookie }
		});
		const cfg = (await cfgRes.json()) as { configured?: boolean; cachedRequestCount?: number };
		if (!cfg.configured) {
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
		}
		if (!cfg.cachedRequestCount) {
			await expect
				.poll(
					async () => {
						const res = await fetch(`${miru.baseUrl}/api/v1/admin/requests/summary`, {
							headers: { Cookie: adminCookie }
						});
						if (!res.ok) return 0;
						const json = (await res.json()) as { total: number };
						return json.total;
					},
					{ timeout: 15_000 }
				)
				.toBeGreaterThan(0);
		}

		// 1. Admin inspects Libraries -> Request Funnel & Zombie Requests CSV
		const adminCtx = await browser.newContext();
		const adminPage = await adminCtx.newPage();
		try {
			await loginViaUi(adminPage, miru.baseUrl, E2E_ADMIN_USERNAME, E2E_ADMIN_PASSWORD);
			await adminPage.goto(`${miru.baseUrl}/libraries?tab=request-funnel`);
			await expect(adminPage.getByTestId('request-funnel-panel')).toBeVisible();
			await adminPage.getByRole('radiogroup', { name: 'Funnel date range' }).getByRole('radio', { name: 'All' }).click();
			await expect(adminPage.getByRole('region', { name: 'Request funnel summary' })).toBeVisible();
			await expect(adminPage.getByText('Requester Follow-Through')).toBeVisible();

			// Drill from Request Funnel requester row into /requests pre-filtered by requesterId, then clear chip
			const bobFunnelRow = adminPage.getByRole('row').filter({ hasText: /bob/i });
			await bobFunnelRow.getByRole('link', { name: /View .*requests/i }).click();
			await expect(adminPage).toHaveURL(/\/requests\?view=all&requesterId=.+/);
			const requesterChip = adminPage.getByTestId('requests-requester-filter-chip');
			await expect(requesterChip).toBeVisible();
			await expect(requesterChip).toContainText(/bob/i);
			await expect(adminPage.getByRole('button', { name: 'Akira', exact: true })).toBeVisible();
			await expect(adminPage.getByRole('button', { name: 'Dune: Part Two', exact: true })).toHaveCount(0);

			await requesterChip.getByRole('button', { name: /Clear requester filter/i }).click();
			await expect(requesterChip).toHaveCount(0);
			await expect(adminPage).not.toHaveURL(/[?&](requesterId|requesterName)=/);
			await expect(adminPage.getByRole('button', { name: 'Dune: Part Two', exact: true })).toBeVisible();

			// Return to Zombie Requests tab for CSV export check
			await adminPage.goto(`${miru.baseUrl}/libraries?tab=request-funnel`);
			await expect(adminPage.getByTestId('request-funnel-panel')).toBeVisible();
			await adminPage.getByRole('tab', { name: 'Zombie Requests' }).click();
			await expect(adminPage.getByTestId('zombie-requests-panel')).toBeVisible();
			await expect(adminPage.getByRole('heading', { name: 'Unwatched Requests' })).toBeVisible();
			await expect(adminPage.getByRole('button', { name: 'Akira' })).toBeVisible();

			const [download] = await Promise.all([
				adminPage.waitForEvent('download'),
				adminPage.getByRole('button', { name: 'Export CSV' }).click()
			]);
			const csvPath = await download.path();
			expect(csvPath).toBeTruthy();
			const csvContent = await fs.readFile(csvPath!, 'utf8');
			const [header, firstRow] = csvContent.trimEnd().split('\r\n');
			expect(header).toContain('Total Plays,Requester Plays,Source,Request ID,Rating Key');
			expect(firstRow).toContain('Akira');
			expect(firstRow).toContain(',Seerr,1005,102');
		} finally {
			await adminCtx.close();
		}

		// 2. Non-admin linked viewer (bob_viewer) sees zero admin queue access, own requests on /profile, and self provenance in MediaDetailsModal
		const viewerCtx = await browser.newContext();
		const viewerPage = await viewerCtx.newPage();
		try {
			await loginViaUi(viewerPage, miru.baseUrl, 'bob_viewer', VIEWER_PASSWORD);

			const nav = viewerPage.getByRole('navigation', { name: 'Primary navigation' });
			await expect(nav.getByRole('link', { name: /Requests/i })).toHaveCount(0);

			// Direct API access is denied with 403
			const apiStatus = await viewerPage.evaluate(async () => {
				const res = await fetch('/api/v1/admin/requests');
				return res.status;
			});
			expect(apiStatus).toBe(403);

			// Direct /requests navigation renders Admin access required
			await viewerPage.goto(`${miru.baseUrl}/requests`);
			await expect(viewerPage.getByText('Admin access required')).toBeVisible();

			// Profile shows bob's personal requests card with Akira waiting to watch
			await viewerPage.goto(`${miru.baseUrl}/profile`);
			await expect(viewerPage.getByRole('heading', { name: 'Your Requests' })).toBeVisible();
			const waitingAkira = viewerPage.getByRole('button', { name: /Akira/i });
			await expect(waitingAkira).toBeVisible();

			// Clicking Akira opens MediaDetailsModal with viewer-scoped provenance and enabled viewer Seerr link
			await waitingAkira.click();
			const dialog = viewerPage.locator('[role="dialog"].media-details-dialog');
			await expect(dialog).toBeVisible();
			const provenance = dialog.getByTestId('media-details-seerr-provenance');
			await expect(provenance).toContainText('Requested by you');
			await expect(provenance.getByRole('link', { name: 'Open in Seerr' })).toHaveAttribute(
				'href',
				'https://seerr.example.test/movie/149'
			);
		} finally {
			await viewerCtx.close();
		}
	});
});
