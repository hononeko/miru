import { expect, test, type Locator } from '@playwright/test';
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
		await expect(page.getByTestId('playback-log-count')).toContainText('30 plays');
		// The cards have no column headers, so sorting stays available as a menu
		await page.getByLabel('Sort by').click();
		await page.getByRole('option', { name: 'Sort: Media' }).click();
		await expect(page.getByRole('button', { name: 'Sorted ascending, switch to descending' })).toBeVisible();
		await expect(
			page.locator('#playback-log').getByRole('button', { name: 'Akira' }).filter({ visible: true }).first()
		).toBeVisible();

		await page.getByRole('button', { name: /^Details\b/ }).first().click();
		const sheetDialog = page.getByRole('dialog');
		await expect(sheetDialog.getByRole('heading', { name: 'Play Details' })).toBeVisible();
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
		await expect(page.getByRole('heading', { name: 'Admin', exact: true })).toBeVisible();
		// All Admin sections are reachable cleanly at phone width via the compact mobile section picker
		const adminSectionPicker = page.getByRole('combobox', { name: 'Admin sections' });
		await expect(adminSectionPicker).toBeVisible();
		await expect(adminSectionPicker).toContainText('Servers');

		await adminSectionPicker.click();
		for (const section of ['Servers', 'API Keys', 'Guardrails', 'Webhooks', 'Tasks', 'Import']) {
			await expect(page.getByRole('option', { name: section })).toBeVisible();
		}

		// Selecting Import switches cleanly to the Import section
		await page.getByRole('option', { name: 'Import' }).click();
		await expect(adminSectionPicker).toContainText('Import');
		await expect(page.getByRole('heading', { name: /Import/i }).first()).toBeVisible();

		// Selecting API Keys switches cleanly back to API Keys
		await adminSectionPicker.click();
		await page.getByRole('option', { name: 'API Keys' }).click();
		await expect(adminSectionPicker).toContainText('API Keys');
		await expect(page.getByRole('heading', { name: 'API Keys' })).toBeVisible();
		const hasHorizontalOverflow = await page.evaluate(
			() => document.documentElement.scrollWidth > document.documentElement.clientWidth
		);
		expect(hasHorizontalOverflow).toBe(false);

		await mobileNav.getByRole('link', { name: 'Live' }).click();
		await expect(page).toHaveURL(`${miru.baseUrl}/`);

		// Open mobile bottom-nav Profile link (standalone /profile page)
		const profileLink = mobileNav.getByRole('link', { name: 'Profile' });
		await expect(profileLink).toBeVisible();
		await expect(profileLink).toHaveAttribute('href', '/profile');
		await expect(mobileHeader.getByRole('button', { name: /Quick preferences|Open user preferences/ })).toHaveCount(0);
		await profileLink.click();

		await expect(page).toHaveURL(`${miru.baseUrl}/profile`);
		await expect(profileLink).toHaveAttribute('aria-current', 'page');
		await expect(profileLink).toHaveAttribute('data-active', 'true');
		const profileHeader = page.getByTestId('page-header');
		await expect(profileHeader).toContainText(`@${E2E_ADMIN_USERNAME}`);
		await expect(profileHeader).toContainText('Admin');
		await expect(profileHeader.getByRole('link', { name: 'Settings' })).toHaveAttribute('href', '/settings');
		const profileHasOverflow = await page.evaluate(
			() => document.documentElement.scrollWidth > document.documentElement.clientWidth
		);
		expect(profileHasOverflow).toBe(false);

		// Open Year in Review from the Manage sheet during Dec 1–Jan 7 while keeping the mobile operational header uncluttered
		await page.clock.setFixedTime(new Date('2026-12-15T12:00:00Z'));
		await page.reload();
		await expect(mobileHeader.getByTestId('mobile-header-wrapped-link')).toHaveCount(0);
		await manageBtn.click();
		const seasonalManageDialog = page.getByRole('dialog');
		await seasonalManageDialog.getByTestId('manage-sheet-wrapped-link').click();
		await expect(page).toHaveURL(new RegExp(`/wrapped(\\?year=\\d{4})?$`));
		await expect(page.getByRole('heading', { name: 'Year in Review' })).toBeVisible();
		await expect(mobileHeader.getByTestId('mobile-header-wrapped-link')).toHaveCount(0);
		await expect(profileLink).toHaveAttribute('data-active', 'true');
		const wrappedHasOverflow = await page.evaluate(
			() => document.documentElement.scrollWidth > document.documentElement.clientWidth
		);
		expect(wrappedHasOverflow).toBe(false);

		// Return to Profile page, open Settings, test instant-save Appearance & Motion, Display & Analytics persistence, and sign-out
		await profileLink.click();
		await expect(page).toHaveURL(`${miru.baseUrl}/profile`);
		await page.getByTestId('page-header').getByRole('link', { name: 'Settings' }).click();
		await expect(page).toHaveURL(`${miru.baseUrl}/settings`);
		await expect(page.getByRole('heading', { name: 'Settings', exact: true })).toBeVisible();
		await expect(profileLink).toHaveAttribute('data-active', 'true');
		await expect(page.getByTestId('page-header').getByRole('link', { name: 'Profile' })).toHaveAttribute(
			'href',
			'/profile'
		);
		const settingsHasOverflow = await page.evaluate(
			() => document.documentElement.scrollWidth > document.documentElement.clientWidth
		);
		expect(settingsHasOverflow).toBe(false);

		const appearanceSection = page.getByRole('region', { name: 'Appearance & Motion' });
		const prefsSection = page.getByRole('region', { name: 'Display & Analytics' });

		// Change Theme to Light in Appearance & Motion -> applies and saves immediately
		await appearanceSection.getByRole('radiogroup', { name: 'Mode' }).getByRole('radio', { name: 'Light' }).click();
		const appearanceToast = page.locator(
			'[data-testid="miru-toast"][data-toast-key="settings:preferences:appearance"]'
		);
		await expect(appearanceToast).toHaveAttribute('data-toast-variant', 'compact');
		await expect(appearanceToast).toContainText('Saved');
		await expect
			.poll(() => page.evaluate(() => document.documentElement.classList.contains('dark')))
			.toBe(false);

		// Update Time Format to 12-hour in Display & Analytics (instant-save) and verify both preferences persist across reload without clobbering
		await prefsSection.getByRole('radiogroup', { name: 'Time format' }).getByRole('radio', { name: '12-hour' }).click();
		const displayToast = page.locator(
			'[data-testid="miru-toast"][data-toast-key="settings:preferences:display"]'
		);
		await expect(displayToast).toHaveAttribute('data-toast-variant', 'compact');
		await expect(displayToast).toContainText('Saved');

		await page.reload();
		await expect(page.getByRole('heading', { name: 'Settings', exact: true })).toBeVisible();
		await expect
			.poll(() => page.evaluate(() => document.documentElement.classList.contains('dark')))
			.toBe(false);
		const reloadedAppearance = page.getByRole('region', { name: 'Appearance & Motion' });
		await expect(
			reloadedAppearance.getByRole('radiogroup', { name: 'Mode' }).getByRole('radio', { name: 'Light' })
		).toHaveAttribute('aria-checked', 'true');
		const reloadedPrefs = page.getByRole('region', { name: 'Display & Analytics' });
		await expect(
			reloadedPrefs.getByRole('radiogroup', { name: 'Time format' }).getByRole('radio', { name: '12-hour' })
		).toHaveAttribute('aria-checked', 'true');

		// Switch to Security tab and sign out from Security & Session section, which asks first
		await page.getByRole('tab', { name: 'Security' }).tap();
		const securitySection = page.getByRole('region', { name: 'Security & Session' });
		const signOut = securitySection.getByRole('button', { name: 'Sign Out' });
		const confirmation = securitySection.getByRole('group', { name: 'Sign out of Miru?' });
		await signOut.tap();
		await confirmation.getByRole('button', { name: 'Cancel' }).tap();
		await expect(confirmation).toBeHidden();
		await expect(page).toHaveURL(`${miru.baseUrl}/settings#security`);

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

		await expect(streamCard.getByTestId('stream-card-termination-status')).toContainText(
			'Termination sent — waiting for client check-in.'
		);
		await expect(page.getByRole('heading', { name: 'Active Streams (0)' })).toBeVisible();
		await expect(page.getByTestId('termination-completed-notice')).toContainText(
			'Stopped Alice Admin — Akira'
		);
		expect(mockPlex.getTerminatedSessions()).toEqual([
			{ sessionId: 'mob-plex-1', reason: 'Mobile maintenance stop' }
		]);
	});

	test('swipe-dismissing mobile bottom-sheet modals glides off-screen without snap-back, ghosting, or title flash', async ({
		page,
		browserName
	}) => {
		test.skip(browserName !== 'chromium', 'CDP touch swipe requires Chromium');
		await loginViaUi(page, miru.baseUrl, E2E_ADMIN_USERNAME, E2E_ADMIN_PASSWORD);

		type CloseFrameSample = {
			top: number;
			opacity: number;
			state: string | null;
			heading: string | null;
		};

		async function swipeDismissAndRecord(dialog: Locator, distanceY = 220) {
			const handle = dialog.locator('[data-sheet-drag-handle]');
			await expect(handle).toBeVisible();
			const openBox = (await dialog.boundingBox())!;
			const handleBox = (await handle.boundingBox())!;
			const start = {
				x: handleBox.x + handleBox.width / 2,
				y: handleBox.y + handleBox.height / 2
			};

			const cdp = await page.context().newCDPSession(page);
			await cdp.send('Input.dispatchTouchEvent', { type: 'touchStart', touchPoints: [start] });
			const steps = 8;
			for (let step = 1; step <= steps; step++) {
				await cdp.send('Input.dispatchTouchEvent', {
					type: 'touchMove',
					touchPoints: [{ x: start.x, y: start.y + (distanceY * step) / steps }]
				});
				await page.waitForTimeout(12);
			}

			// Measure the dragged resting position right before releasing, then start sampling every rAF through unmount.
			const releasedTop = await dialog.evaluate((el) => {
				const top = el.getBoundingClientRect().top;
				const samples: CloseFrameSample[] = [];
				(window as unknown as { __sheetCloseSamples: CloseFrameSample[] }).__sheetCloseSamples = samples;
				const sample = () => {
					if (!el.isConnected) return;
					samples.push({
						top: el.getBoundingClientRect().top,
						opacity: Number.parseFloat(getComputedStyle(el).opacity),
						state: el.getAttribute('data-state'),
						heading:
							el.querySelector('h1, h2, h3, [role="heading"]')?.textContent?.trim() ?? null
					});
					requestAnimationFrame(sample);
				};
				requestAnimationFrame(sample);
				return top;
			});

			expect(releasedTop).toBeGreaterThan(openBox.y + 100);
			await cdp.send('Input.dispatchTouchEvent', { type: 'touchEnd', touchPoints: [] });
			await cdp.detach();

			await expect(dialog).toHaveCount(0);
			const samples = await page.evaluate(
				() => (window as unknown as { __sheetCloseSamples: CloseFrameSample[] }).__sheetCloseSamples
			);
			return { openTop: openBox.y, releasedTop, samples };
		}

		// 1. Manage libraries modal (ExcludedLibrariesModal via Modal) — verifies no snap-back, no ghosting, and no title flash
		await page.goto(`${miru.baseUrl}/admin`);
		const serverRow = page.getByTestId('admin-server-row').first();
		await expect(serverRow).toBeVisible();
		await serverRow.getByRole('button', { name: /More actions/i }).click();
		await page.getByRole('menuitem', { name: 'Manage libraries…' }).click();

		const librariesDialog = page.getByRole('dialog');
		await expect(librariesDialog.getByRole('heading', { name: /Libraries · / })).toBeVisible();
		const expectedLibrariesTitle = (
			await librariesDialog.getByRole('heading', { name: /Libraries · / }).textContent()
		)?.trim();

		const librariesResult = await swipeDismissAndRecord(librariesDialog);
		expect(librariesResult.samples.length).toBeGreaterThan(0);
		for (const sample of librariesResult.samples) {
			expect(sample.top).toBeGreaterThanOrEqual(librariesResult.releasedTop - 1);
			expect(sample.opacity).toBe(1);
			expect(sample.heading).toBe(expectedLibrariesTitle);
		}

		// 2. New API Key modal (Modal) — verifies shared Modal primitive swipe-dismiss without snap-back or opacity ghosting
		await page.getByRole('combobox', { name: 'Admin sections' }).click();
		await page.getByRole('option', { name: 'API Keys' }).click();
		await page.getByRole('button', { name: 'New API Key' }).click();
		const apiKeyDialog = page.getByRole('dialog');
		await expect(apiKeyDialog.getByRole('heading', { name: 'Create API Key' })).toBeVisible();

		const apiKeyResult = await swipeDismissAndRecord(apiKeyDialog);
		expect(apiKeyResult.samples.length).toBeGreaterThan(0);
		for (const sample of apiKeyResult.samples) {
			expect(sample.top).toBeGreaterThanOrEqual(apiKeyResult.releasedTop - 1);
			expect(sample.opacity).toBe(1);
		}

		// 3. Play Details bottom sheet (Sheet primitive, shared with Server Picker) — verifies Sheet swipe-dismiss
		await page.goto(`${miru.baseUrl}/history`);
		await page.getByRole('button', { name: /^Details\b/ }).first().click();
		const playSheet = page.getByRole('dialog');
		await expect(playSheet.getByRole('heading', { name: 'Play Details' })).toBeVisible();

		const sheetResult = await swipeDismissAndRecord(playSheet);
		expect(sheetResult.samples.length).toBeGreaterThan(0);
		for (const sample of sheetResult.samples) {
			expect(sample.top).toBeGreaterThanOrEqual(sheetResult.releasedTop - 1);
			expect(sample.opacity).toBe(1);
		}

		// 4. Reduced motion preference dismisses cleanly without snapping back
		await page.evaluate(() => {
			document.documentElement.dataset.motion = 'reduced';
		});
		await page.getByRole('button', { name: /^Details\b/ }).first().click();
		const reducedSheet = page.getByRole('dialog');
		await expect(reducedSheet.getByRole('heading', { name: 'Play Details' })).toBeVisible();
		const reducedResult = await swipeDismissAndRecord(reducedSheet);
		for (const sample of reducedResult.samples) {
			expect(sample.top).toBeGreaterThanOrEqual(reducedResult.releasedTop - 1);
			expect(sample.opacity).toBe(1);
		}
	});

	test('renders Admin → Backups PostgreSQL and SQLite code cards without horizontal overflow or clipping on mobile', async ({
		page
	}) => {
		await loginViaUi(page, miru.baseUrl, E2E_ADMIN_USERNAME, E2E_ADMIN_PASSWORD);

		let mockBackupsPayload: Record<string, unknown> = {
			supported: true,
			dialect: 'sqlite',
			unsupportedReason: null,
			backupDir: '/var/lib/miru/persistent-storage/backups/production-instance',
			usableSpaceBytes: 10 * 1024 * 1024 * 1024,
			databaseSizeBytes: 12 * 1024 * 1024,
			totalBackupBytes: 2_097_152,
			backupInProgress: false,
			backups: [
				{
					id: 'miru-backup-20261214T120000Z-manual-abcd1234',
					filename: 'miru-backup-20261214T120000Z-manual-abcd1234.db.gz',
					trigger: 'manual',
					createdAtMs: 1_765_713_600_000,
					compressedSizeBytes: 2_097_152,
					uncompressedSizeBytes: 10_485_760,
					sha256: '0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef',
					uncompressedSha256: 'fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210',
					schemaVersion: '64',
					appVersion: '2.1.0',
					verified: true,
					verifiedAtMs: 1_765_713_601_000,
					note: 'Pre-upgrade snapshot',
					location: 'local',
					encrypted: false,
					s3Key: null,
					s3Error: null
				}
			],
			schedule: {
				enabled: true,
				cronExpression: '0 3 * * *',
				defaultCronExpression: '0 3 * * *',
				runOnStartup: false,
				defaultRunOnStartup: false,
				isRunning: false,
				nextRunAtMs: 1_765_767_600_000,
				lastRunAtMs: 1_765_681_200_000,
				lastStatus: 'SUCCEEDED',
				lastDurationMs: 420,
				lastSummary: 'Created miru-backup-20261214T030000Z-scheduled-aaaa1111.db.gz (2.0 MiB, verified)',
				lastError: null
			},
			retention: {
				retentionCount: 7,
				defaultRetentionCount: 7,
				retentionDays: 30,
				defaultRetentionDays: 30,
				countOverridden: false,
				daysOverridden: false
			},
			s3Enabled: false,
			s3DegradedReason: null
		};

		await page.route('**/api/v1/admin/backups', async (route) => {
			if (route.request().method() !== 'GET') {
				await route.continue();
				return;
			}
			await route.fulfill({
				status: 200,
				contentType: 'application/json',
				body: JSON.stringify(mockBackupsPayload)
			});
		});

		// 1. SQLite state at 375px narrow mobile width, including mobile inventory row + expanded offline restore snippet
		await page.setViewportSize({ width: 375, height: 812 });
		await page.goto(`${miru.baseUrl}/admin?section=backups`);
		await expect(page.getByRole('heading', { name: 'Database Backups' })).toBeVisible();

		const restoreSummary = page.getByText('Offline restore commands (Docker Compose)');
		await expect(restoreSummary).toBeVisible();
		await restoreSummary.click();

		const restoreCopyBtn = page.getByRole('button', { name: 'Copy offline restore commands' });
		await expect(restoreCopyBtn).toBeVisible();

		const sqliteLayout = await page.evaluate(() => {
			const viewportWidth = document.documentElement.clientWidth;
			const docOverflow = document.documentElement.scrollWidth > viewportWidth;
			const section = document.querySelector(
				'section[aria-label="Backup security and offline restore guidance"]'
			)!;
			const sectionRect = section.getBoundingClientRect();
			const copyBtn = section.querySelector('button[aria-label="Copy offline restore commands"]')!;
			const copyRect = copyBtn.getBoundingClientRect();
			const pre = section.querySelector('pre')!;
			const preRect = pre.getBoundingClientRect();
			return {
				viewportWidth,
				docOverflow,
				sectionRight: sectionRect.right,
				copyLeft: copyRect.left,
				copyRight: copyRect.right,
				preRight: preRect.right,
				preOverflowX: getComputedStyle(pre).overflowX
			};
		});

		expect(sqliteLayout.docOverflow).toBe(false);
		expect(sqliteLayout.sectionRight).toBeLessThanOrEqual(sqliteLayout.viewportWidth + 0.5);
		expect(sqliteLayout.copyRight).toBeLessThanOrEqual(sqliteLayout.sectionRight + 0.5);
		expect(sqliteLayout.copyRight).toBeLessThanOrEqual(sqliteLayout.viewportWidth + 0.5);
		expect(sqliteLayout.preRight).toBeLessThanOrEqual(sqliteLayout.sectionRight + 0.5);
		expect(sqliteLayout.preOverflowX).toBe('auto');

		// 2. PostgreSQL unsupported state at 375px narrow mobile width
		mockBackupsPayload = {
			supported: false,
			dialect: 'postgres',
			unsupportedReason: 'Built-in backups are only available for file-backed SQLite databases.',
			backupDir: null,
			usableSpaceBytes: null,
			databaseSizeBytes: null,
			totalBackupBytes: 0,
			backupInProgress: false,
			backups: [],
			schedule: null,
			retention: null,
			s3Enabled: false,
			s3DegradedReason: null
		};

		await page.getByRole('button', { name: 'Refresh backups' }).click();
		await expect(page.getByRole('heading', { name: 'Built-in Backups Unavailable (POSTGRES)' })).toBeVisible();

		const pgCopyBtn = page.getByRole('button', { name: 'Copy pg_dump command' });
		const cnpgCopyBtn = page.getByRole('button', { name: 'Copy CloudNativePG manifest' });
		await expect(pgCopyBtn).toBeVisible();
		await expect(cnpgCopyBtn).toBeVisible();

		const pgLayout = await page.evaluate(() => {
			const viewportWidth = document.documentElement.clientWidth;
			const docOverflow = document.documentElement.scrollWidth > viewportWidth;
			const section = document.querySelector('section[aria-labelledby="backups-heading"]')!;
			const sectionRect = section.getBoundingClientRect();

			const measureCard = (copyAriaLabel: string) => {
				const btn = section.querySelector(`button[aria-label="${copyAriaLabel}"]`)!;
				const card = btn.closest('div.rounded-lg')!;
				const pre = card.querySelector('pre')!;
				const cardRect = card.getBoundingClientRect();
				const btnRect = btn.getBoundingClientRect();
				const preRect = pre.getBoundingClientRect();
				return {
					cardLeft: cardRect.left,
					cardRight: cardRect.right,
					btnLeft: btnRect.left,
					btnRight: btnRect.right,
					preRight: preRect.right,
					preScrollWidth: pre.scrollWidth,
					preClientWidth: pre.clientWidth,
					preOverflowX: getComputedStyle(pre).overflowX
				};
			};

			return {
				viewportWidth,
				docOverflow,
				sectionLeft: sectionRect.left,
				sectionRight: sectionRect.right,
				pgDump: measureCard('Copy pg_dump command'),
				cnpg: measureCard('Copy CloudNativePG manifest')
			};
		});

		expect(pgLayout.docOverflow).toBe(false);
		expect(pgLayout.sectionRight).toBeLessThanOrEqual(pgLayout.viewportWidth + 0.5);

		for (const card of [pgLayout.pgDump, pgLayout.cnpg]) {
			expect(card.cardLeft).toBeGreaterThanOrEqual(pgLayout.sectionLeft);
			expect(card.cardRight).toBeLessThanOrEqual(pgLayout.sectionRight + 0.5);
			expect(card.cardRight).toBeLessThanOrEqual(pgLayout.viewportWidth + 0.5);
			expect(card.btnLeft).toBeGreaterThanOrEqual(card.cardLeft);
			expect(card.btnRight).toBeLessThanOrEqual(card.cardRight + 0.5);
			expect(card.btnRight).toBeLessThanOrEqual(pgLayout.viewportWidth + 0.5);
			expect(card.preRight).toBeLessThanOrEqual(card.cardRight + 0.5);
			expect(card.preOverflowX).toBe('auto');
		}
		// The long single-line pg_dump command scrolls inside its <pre> rather than stretching the card
		expect(pgLayout.pgDump.preScrollWidth).toBeGreaterThan(pgLayout.pgDump.preClientWidth);
	});
});
