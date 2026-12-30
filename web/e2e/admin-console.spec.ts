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

test.describe('Admin console: Plex PIN OAuth, Tautulli import, local accounts & API keys', () => {
	let mockPlex: MockPlexServer;
	let miru: MiruServer;
	let fixture: TautulliFixture;

	test.beforeAll(async () => {
		mockPlex = await startMockPlexServer({
			serverName: 'Miru Lab Plex',
			autoAuthorizeAfterPolls: 0
		});
		// Zero-config Plex mode (no static PLEX_URL/PLEX_TOKEN) so PIN OAuth saves & hot-reloads
		miru = await startMiruServer({
			mockPlex,
			connectStaticPlex: false
		});
		fixture = createTautulliFixture();
	});

	test.afterAll(async () => {
		fixture?.cleanup();
		await miru?.stop();
		await mockPlex?.stop();
	});

	test('completes Plex PIN OAuth wizard, Tautulli dry-run & import, account CRUD/linking, and API key lifecycle', async ({
		page,
		context,
		request
	}) => {
		// Prevent popup window.open('https://app.plex.tv/auth...') from making external network requests
		await context.route('https://app.plex.tv/**', (route) =>
			route.fulfill({
				status: 200,
				contentType: 'text/html',
				body: '<html><body>Mock Plex Auth Tab</body></html>'
			})
		);
		context.on('page', (popup) => {
			if (popup.url().startsWith('https://app.plex.tv/')) {
				void popup.close().catch(() => {});
			}
		});

		await loginViaUi(page, miru.baseUrl, E2E_ADMIN_USERNAME, E2E_ADMIN_PASSWORD);

		// Zero-config banner appears on / before Plex or Jellyfin is connected
		await expect(page.getByText('Connect your Media Server')).toBeVisible();
		await page.getByRole('link', { name: 'Connect in Admin' }).click();
		await expect(page).toHaveURL(`${miru.baseUrl}/admin`);
		await expect(page.getByRole('heading', { name: 'Admin', exact: true })).toBeVisible();

		// --- 1. Plex PIN OAuth Wizard ---
		const serversSection = page.locator('section').filter({ hasText: 'Media Servers & Readiness' });
		await expect(serversSection).toContainText('No media servers connected yet');
		await serversSection.getByRole('button', { name: 'Add Server' }).click();

		const dialog = page.getByRole('dialog');
		await expect(dialog.getByRole('heading', { name: 'Add Media Server' })).toBeVisible();
		await dialog.getByRole('button', { name: 'Continue' }).click();
		await expect(dialog.getByText('Connect Plex Media Server')).toBeVisible();
		await expect(dialog.getByText('Waiting for Plex authorization…')).toBeVisible();
		await expect(dialog.getByRole('link', { name: 'Open app.plex.tv Sign-In' })).toHaveAttribute(
			'href',
			/https:\/\/app\.plex\.tv\/auth#\?/
		);

		// Authorize the PIN now that the waiting state is verified -> wizard advances on next poll
		mockPlex.authorizePin();
		await expect(dialog.getByText('1. Select Plex Server')).toBeVisible();
		await expect(dialog).toContainText('Miru Lab Plex');
		await expect(dialog.getByText('2. Choose Connection URI')).toBeVisible();
		await expect(dialog).toContainText(mockPlex.baseUrl);

		await dialog.getByRole('button', { name: 'Continue to Libraries' }).click();
		await expect(dialog.getByRole('button', { name: 'Save & Connect Server' })).toBeVisible({ timeout: 15_000 });
		await dialog.getByRole('button', { name: 'Save & Connect Server' }).click();
		await expect(dialog.getByText('Miru Lab Plex Connected')).toBeVisible();
		await expect(dialog).toContainText('Live monitoring is active — no restart needed.');
		await dialog.getByRole('button', { name: 'Done' }).click();
		await expect(dialog).not.toBeVisible();

		const plexRow = serversSection.getByTestId('admin-server-row').filter({ hasText: 'Miru Lab Plex' });
		await expect(plexRow).toContainText('Connected');
		await expect(plexRow).toContainText('Encrypted');
		await expect(plexRow).toContainText('Miru Lab Plex');

		// --- 2. Tautulli Dry-Run & Import Flow ---
		await page.getByRole('tab', { name: 'Import' }).click();
		await expect(page).toHaveURL(/\/admin\?section=import/);
		await page.getByRole('tablist', { name: 'History import and cleanup' }).getByRole('tab', { name: 'Tautulli' }).click();
		const importSection = page.locator('section').filter({ hasText: 'Import from Tautulli' });
		await importSection.locator('input[type="file"]').setInputFiles(fixture.filePath);
		await expect(importSection).toContainText('tautulli.db');

		// Dry Run Preview
		await importSection.getByRole('button', { name: 'Dry Run Preview' }).click();
		await expect(importSection).toContainText('Dry-run preview');
		await expect(importSection.locator('div').filter({ hasText: /^Would Import\s*30$/ }).first()).toBeVisible();
		await expect(importSection.locator('div').filter({ hasText: /^Skipped Duplicates\s*0$/ }).first()).toBeVisible();

		// Real Import
		await importSection.getByRole('button', { name: 'Run Import' }).click();
		await expect(importSection).toContainText('Import complete');
		await expect(importSection.locator('div').filter({ hasText: /^Imported\s*30$/ }).first()).toBeVisible();
		await expect(importSection.locator('div').filter({ hasText: /^Skipped Duplicates\s*0$/ }).first()).toBeVisible();

		// Re-run Import (idempotent: all 30 skipped as duplicates)
		await importSection.getByRole('button', { name: 'Run Import' }).click();
		await expect(importSection.locator('div').filter({ hasText: /^Imported\s*0$/ }).first()).toBeVisible();
		await expect(importSection.locator('div').filter({ hasText: /^Skipped Duplicates\s*30$/ }).first()).toBeVisible();

		// --- 3. Local Account Creation, Media User Linking & Deletion (consolidated on /users) ---
		// Legacy /admin#accounts URL redirects cleanly to /users
		await page.goto(`${miru.baseUrl}/admin#accounts`);
		await expect(page).toHaveURL(`${miru.baseUrl}/users`);

		await page.getByRole('button', { name: 'Create Account' }).click();
		const createSheet = page.getByRole('dialog');
		await expect(createSheet.getByText('Create Local Account')).toBeVisible();

		// Password validation check inside Create Account sheet
		await createSheet.getByLabel('Username').fill('e2e_member');
		await createSheet.getByLabel('Email (optional)').fill('member@example.test');
		await createSheet.getByLabel('Password', { exact: true }).fill('alllowercaseonly');
		await createSheet.getByRole('button', { name: 'Create Account' }).click();
		await expect(createSheet.getByRole('alert')).toContainText(/uppercase|digit|character/i);

		// Valid password creates the account
		await createSheet.getByLabel('Password', { exact: true }).fill('MemberPass1234!');
		await createSheet.getByRole('radiogroup', { name: 'Account role' }).getByRole('radio', { name: 'User' }).click();
		await createSheet.getByRole('button', { name: 'Create Account' }).click();
		await expect(createSheet).not.toBeVisible();

		const memberUnlinkedCard = page.getByTestId('account-only-card').filter({ hasText: 'e2e_member' });
		await expect(memberUnlinkedCard).toBeVisible();
		await expect(memberUnlinkedCard).toContainText('Needs media server link');

		// Link Alice Admin media user to e2e_member inside the consolidated Manage Account modal
		await memberUnlinkedCard.getByRole('button', { name: /Manage/ }).click();
		const manageSheet = page.getByRole('dialog');
		await expect(manageSheet).toContainText('Manage Account · e2e_member');
		await manageSheet
			.getByRole('tablist', { name: 'Manage account sections' })
			.getByRole('tab', { name: /Media Links/i })
			.click();
		await manageSheet.locator('button[aria-pressed]').filter({ hasText: 'Alice Admin' }).click();
		await manageSheet.getByRole('button', { name: 'Save Account Changes' }).click();
		await expect(manageSheet).not.toBeVisible();

		// e2e_member is now merged into Alice Admin's unified user card with a Miru User badge
		const aliceLinkedCard = page.getByTestId('user-card').filter({ hasText: 'Alice Admin' });
		await expect(aliceLinkedCard).toContainText('@e2e_member');
		await expect(aliceLinkedCard).toContainText('User');

		// Delete e2e_member account from Manage Account modal (Access & Security tab), which asks first and restores focus on cancel
		await aliceLinkedCard.getByRole('button', { name: /Manage/ }).click();
		await expect(manageSheet).toContainText('Manage Account · e2e_member');
		await manageSheet
			.getByRole('tablist', { name: 'Manage account sections' })
			.getByRole('tab', { name: 'Access & Security' })
			.click();
		const deleteBtn = manageSheet.getByRole('button', { name: 'Delete' });
		const deleteConfirmation = page.getByRole('dialog', { name: "Delete account 'e2e_member'?" });
		await deleteBtn.click();
		await expect(deleteConfirmation.getByRole('button', { name: 'Cancel' })).toBeFocused();
		await deleteConfirmation.getByRole('button', { name: 'Cancel' }).click();
		await expect(deleteConfirmation).not.toBeVisible();
		await expect(deleteBtn).toBeFocused();
		await deleteBtn.click();
		await deleteConfirmation.getByRole('button', { name: 'Hold to delete account', exact: true }).click();
		await deleteConfirmation.getByRole('button', { name: 'Click again to delete account', exact: true }).click();
		await expect(page.getByText("Deleted account 'e2e_member'.")).toBeVisible();
		await expect(deleteConfirmation).not.toBeVisible();
		await expect(page.getByTestId('account-only-card').filter({ hasText: 'e2e_member' })).toHaveCount(0);

		// --- 4. API Key Creation (with Expiration Interval), Live Verification & Revocation ---
		await page.goto(`${miru.baseUrl}/admin#api-keys`);
		await expect(page).toHaveURL(`${miru.baseUrl}/admin#api-keys`);
		await page.getByRole('button', { name: 'New API Key' }).click();
		const keySheet = page.getByRole('dialog');
		await expect(keySheet.getByText('Create API Key')).toBeVisible();
		await keySheet.getByLabel('Key Name').fill('E2E Automation Key');
		await keySheet.getByRole('radiogroup', { name: 'API key role' }).getByRole('radio', { name: 'Admin' }).click();
		await keySheet.getByLabel('Expiration').click();
		await page.getByRole('option', { name: '30 days' }).click();
		await keySheet.getByRole('button', { name: 'Generate API Key' }).click();
		await expect(keySheet).not.toBeVisible();

		const keysSection = page.locator('section').filter({ has: page.getByRole('heading', { name: 'API Keys' }) });
		await expect(keysSection).toContainText("API key created — copy it now, it won't be shown again");
		const rawKey = (await keysSection.locator('p.break-all.font-mono').innerText()).trim();
		expect(rawKey.length).toBeGreaterThan(16);

		// Verify API key authenticates against backend
		const authOk = await request.get(`${miru.baseUrl}/api/v1/users`, {
			headers: { 'X-Api-Key': rawKey }
		});
		expect(authOk.status()).toBe(200);

		// Verify expiration countdown and revoke API key
		const keyRow = keysSection.locator('> div > div').filter({ hasText: 'E2E Automation Key' });
		await expect(keyRow).toContainText('Active');
		await expect(keyRow).toContainText('(in 30d)');
		// Revoking asks first: dismissing keeps the key, holding to confirm revokes it
		const revokeConfirmation = page.getByRole('dialog', { name: "Revoke API key 'E2E Automation Key'?" });
		await keyRow.getByRole('button', { name: 'Revoke API key E2E Automation Key' }).click();
		await expect(revokeConfirmation).toContainText('stops working at once');
		await page.keyboard.press('Escape');
		await expect(revokeConfirmation).toBeHidden();
		await expect(keyRow).toContainText('Active');
		await keyRow.getByRole('button', { name: 'Revoke API key E2E Automation Key' }).click();
		const holdRevoke = revokeConfirmation.getByRole('button', { name: 'Hold to revoke API key', exact: true });
		await holdRevoke.dispatchEvent('pointerdown', { button: 0, pointerType: 'mouse', pointerId: 1 });
		await expect(keyRow).toContainText('Revoked', { timeout: 5000 });

		// Revoked API key is immediately rejected
		const authRevoked = await request.get(`${miru.baseUrl}/api/v1/users`, {
			headers: { 'X-Api-Key': rawKey }
		});
		expect(authRevoked.status()).toBe(401);

		// --- 5. Stream Guardrails Configuration & Audit Log ---
		await page.getByRole('tab', { name: 'Guardrails' }).click();
		await expect(page).toHaveURL(`${miru.baseUrl}/admin#guardrails`);
		const guardrailsSection = page.locator('section').filter({ has: page.getByRole('heading', { name: 'Stream Guardrails' }) });
		await expect(guardrailsSection).toBeVisible();
		await expect(guardrailsSection).toContainText('4K Video Transcode');
		await expect(guardrailsSection).toContainText('Paused Stream Timeout');
		await expect(guardrailsSection).toContainText('Per-User Concurrent Stream Cap');
		await expect(guardrailsSection).toContainText('Disabled');

		await guardrailsSection.getByRole('button', { name: 'Configure' }).first().click();
		await expect(page.getByRole('dialog')).toHaveCount(0);
		const guardrailForm = guardrailsSection.getByRole('form', { name: 'Configure 4K Video Transcode' });
		await expect(guardrailForm).toBeVisible();
		await guardrailForm.getByRole('radiogroup', { name: 'Guardrail rule mode' }).getByRole('radio', { name: 'Dry-run warn' }).click();
		await guardrailForm.getByLabel(/Viewer Message/i).fill('Dry-run 4K notice');
		await guardrailForm.getByRole('button', { name: 'Save Rule' }).click();
		await expect(guardrailForm).toHaveCount(0);

		await expect(guardrailsSection).toContainText('Dry-run warn');
		await expect(guardrailsSection).toContainText('Dry-run 4K notice');

		// Reload preserves active #guardrails section
		await page.reload();
		await expect(page.getByRole('tab', { name: 'Guardrails' })).toHaveAttribute('aria-selected', 'true');
		await expect(guardrailsSection).toContainText('Dry-run warn');
		await expect(guardrailsSection).toContainText('Dry-run 4K notice');
	});
});
