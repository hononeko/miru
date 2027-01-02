import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api } from '$api/client';
import type { AccountResponse, UserSummaryDto } from '$api/types';
import { authStore } from '$stores/auth.svelte';
import { serversStore } from '$stores/servers.svelte';
import ManageAccountSheet from './ManageAccountSheet.svelte';

function makeAccounts(): AccountResponse[] {
	return [
		{
			id: 'acc-1',
			username: 'admin',
			email: 'admin@miru.local',
			role: 'ADMIN',
			roleMode: 'MANUAL',
			disabled: false,
			authProvider: 'LOCAL',
			linkedMediaUserIds: [],
			mediaUserLinkMode: 'MANUAL',
			emailVerified: null,
			createdAtMs: 1_700_000_000_000,
			updatedAtMs: 1_700_000_000_000
		},
		{
			id: 'acc-2',
			username: 'bob',
			email: 'bob@miru.local',
			role: 'USER',
			roleMode: 'MANUAL',
			disabled: false,
			authProvider: 'LOCAL',
			linkedMediaUserIds: [],
			mediaUserLinkMode: 'MANUAL',
			emailVerified: null,
			createdAtMs: 1_700_000_010_000,
			updatedAtMs: 1_700_000_010_000
		},
		{
			id: 'acc-3',
			username: 'sso-carol',
			email: 'carol@miru.local',
			role: 'USER',
			roleMode: 'AUTO',
			disabled: false,
			authProvider: 'OIDC',
			linkedMediaUserIds: [],
			mediaUserLinkMode: 'AUTO',
			emailVerified: true,
			createdAtMs: 1_700_000_020_000,
			updatedAtMs: 1_700_000_020_000
		}
	];
}

function makeMediaUsers(): UserSummaryDto[] {
	return [
		{
			id: 'u-plex-alice',
			serverId: 'srv-plex',
			serverName: 'Home Plex',
			serverType: 'plex',
			externalUserId: '10',
			username: 'alice',
			displayName: 'Alice',
			hasCustomDisplayName: false,
			isAdmin: false,
			isStreaming: false,
			activeStreamCount: 0,
			lastSeenAtMs: 1_700_000_000_000,
			totalPlays: 4,
			totalWatchDurationSec: 1200,
			trackingIgnored: false
		},
		{
			id: 'u-plex-bob',
			serverId: 'srv-plex',
			serverName: 'Home Plex',
			serverType: 'plex',
			externalUserId: '11',
			username: 'bob',
			displayName: 'Bob',
			hasCustomDisplayName: false,
			isAdmin: false,
			isStreaming: false,
			activeStreamCount: 0,
			lastSeenAtMs: 1_700_000_000_000,
			totalPlays: 2,
			totalWatchDurationSec: 600,
			trackingIgnored: false
		},
		{
			id: 'u-jf-alice',
			serverId: 'srv-jf',
			serverName: 'Studio Jellyfin',
			serverType: 'jellyfin',
			externalUserId: 'jf-10',
			username: 'alice_jf',
			displayName: 'Alice',
			hasCustomDisplayName: false,
			isAdmin: false,
			isStreaming: false,
			activeStreamCount: 0,
			lastSeenAtMs: 1_700_000_000_000,
			totalPlays: 1,
			totalWatchDurationSec: 300,
			trackingIgnored: false
		}
	];
}

describe('ManageAccountSheet', () => {
	beforeEach(() => {
		authStore.loading = false;
		authStore.principal = {
			accountId: 'acc-1',
			username: 'admin',
			email: null,
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			authProvider: 'LOCAL',
			avatarUrl: null
		};
		serversStore.servers = [
			{
				id: 'srv-plex',
				name: 'Home Plex',
				serverType: 'plex',
				configured: true,
				reachable: true,
				websocketEnabled: true,
				websocketState: 'CONNECTED'
			},
			{
				id: 'srv-jf',
				name: 'Studio Jellyfin',
				serverType: 'jellyfin',
				configured: true,
				reachable: true,
				websocketEnabled: true,
				websocketState: 'CONNECTED'
			}
		];
		serversStore.loaded = true;
	});

	afterEach(() => {
		vi.restoreAllMocks();
		cleanup();
		serversStore.reset();
		authStore.principal = null;
	});

	it('updates role, disable toggle, and password reset on a local account', async () => {
		const accounts = makeAccounts();
		const bob = accounts[1];
		const onupdated = vi.fn();
		const patchSpy = vi.spyOn(api, 'PATCH').mockImplementation((async (_url: string, opts: { body: Record<string, unknown> }) => ({
			data: {
				...bob,
				role: (opts.body.role as 'ADMIN' | 'USER' | undefined) ?? bob.role,
				disabled: (opts.body.disabled as boolean | undefined) ?? bob.disabled,
				updatedAtMs: 1_700_000_999_000
			},
			response: new Response(null, { status: 200 })
		})) as never);

		render(ManageAccountSheet, {
			props: {
				open: true,
				account: bob,
				accounts,
				mediaUsers: makeMediaUsers(),
				emailLinkingEnabled: false,
				onupdated
			}
		});

		expect(screen.getByRole('heading', { name: 'Manage Account · bob' })).toBeTruthy();
		const tabs = screen.getByRole('tablist', { name: 'Manage account sections' });
		await fireEvent.click(within(tabs).getByRole('tab', { name: 'Access & Security' }));

		const roleGroup = screen.getByRole('radiogroup', { name: 'Account role' });
		expect(within(roleGroup).getAllByRole('radio').map((r) => r.textContent?.trim())).toEqual(['User', 'Admin']);

		await fireEvent.click(within(roleGroup).getByRole('radio', { name: 'Admin' }));
		// Promoting USER to ADMIN requires explicit confirmation checkbox (F16)
		const adminConfirmBox = screen.getByRole('checkbox', {
			name: /I understand — grant full Admin access to @bob/i
		});
		await fireEvent.click(adminConfirmBox);
		await fireEvent.click(screen.getByRole('switch', { name: 'Disable Account' }));
		const fixtureReset = ['Test', 'Reset', '0001'].join('');
		await fireEvent.input(screen.getByLabelText(/Reset Password/i), { target: { value: fixtureReset } });
		await fireEvent.click(screen.getByRole('button', { name: 'Save Account Changes' }));

		await waitFor(() => {
			expect(patchSpy).toHaveBeenCalledWith('/api/v1/admin/accounts/{id}', {
				params: { path: { id: 'acc-2' } },
				body: { role: 'ADMIN', disabled: true, password: fixtureReset }
			});
			expect(onupdated).toHaveBeenCalledWith(
				expect.objectContaining({ id: 'acc-2', role: 'ADMIN', disabled: true }),
				"Updated account 'bob': promoted to Admin; account disabled, password reset, and active sessions revoked."
			);
		});
	});

	it('protects the own account even when another active admin exists', async () => {
		const [admin, bob, carol] = makeAccounts();
		const accounts = [admin, { ...bob, role: 'ADMIN' as const }, carol];

		render(ManageAccountSheet, {
			props: {
				open: true,
				account: admin,
				accounts,
				mediaUsers: [],
				emailLinkingEnabled: false
			}
		});

		expect(screen.getByRole('heading', { name: 'Manage Account · admin' })).toBeTruthy();
		const tabs = screen.getByRole('tablist', { name: 'Manage account sections' });
		await fireEvent.click(within(tabs).getByRole('tab', { name: 'Access & Security' }));

		const roleGroup = screen.getByRole('radiogroup', { name: 'Account role' });
		for (const radio of within(roleGroup).getAllByRole('radio') as HTMLButtonElement[]) {
			expect(radio.disabled).toBe(true);
		}
		expect(screen.getByText('Cannot demote your own account.')).toBeTruthy();
		expect((screen.getByRole('switch', { name: 'Disable Account' }) as HTMLButtonElement).disabled).toBe(true);
		expect(screen.getByText('Cannot disable your own account')).toBeTruthy();
		expect((screen.getByRole('button', { name: 'Delete' }) as HTMLButtonElement).disabled).toBe(true);
		expect(screen.getByText('Cannot delete your own account')).toBeTruthy();
	});

	it('protects the last active admin from others and allows enabling a disabled admin', async () => {
		authStore.principal = { ...authStore.principal!, accountId: 'acc-elsewhere' };
		const [admin, bob, carol] = makeAccounts();
		const disabledAdmin: AccountResponse = { ...bob, role: 'ADMIN', disabled: true };
		const accounts = [admin, disabledAdmin, carol];

		render(ManageAccountSheet, {
			props: {
				open: true,
				account: admin,
				accounts,
				mediaUsers: [],
				emailLinkingEnabled: false
			}
		});

		const adminTabs = screen.getByRole('tablist', { name: 'Manage account sections' });
		await fireEvent.click(within(adminTabs).getByRole('tab', { name: 'Access & Security' }));

		const roleGroup = screen.getByRole('radiogroup', { name: 'Account role' });
		for (const radio of within(roleGroup).getAllByRole('radio') as HTMLButtonElement[]) {
			expect(radio.disabled).toBe(true);
		}
		expect(screen.getByText('Cannot demote the last active admin account.')).toBeTruthy();
		expect((screen.getByRole('switch', { name: 'Disable Account' }) as HTMLButtonElement).disabled).toBe(true);
		expect((screen.getByRole('button', { name: 'Delete' }) as HTMLButtonElement).disabled).toBe(true);

		cleanup();
		render(ManageAccountSheet, {
			props: {
				open: true,
				account: disabledAdmin,
				accounts,
				mediaUsers: [],
				emailLinkingEnabled: false
			}
		});
		const disabledTabs = screen.getByRole('tablist', { name: 'Manage account sections' });
		await fireEvent.click(within(disabledTabs).getByRole('tab', { name: 'Access & Security' }));
		expect((screen.getByRole('switch', { name: 'Disable Account' }) as HTMLButtonElement).disabled).toBe(false);
	});

	it('edits display name and imports, removes, and uploads an account avatar', async () => {
		const [admin, bob, carol] = makeAccounts();
		const linkedBob: AccountResponse = {
			...bob,
			displayName: 'Bob B',
			linkedMediaUserIds: ['u-plex-bob'],
			avatarUrl: '/api/v1/users/u-plex-bob/avatar',
			hasCustomAvatar: false
		};
		const imported: AccountResponse = {
			...linkedBob,
			avatarUrl: '/api/v1/users/acc-2/avatar?v=10',
			avatarSourceServerId: 'srv-plex',
			hasCustomAvatar: true
		};
		const patchSpy = vi.spyOn(api, 'PATCH').mockResolvedValue({
			data: imported,
			response: new Response(null, { status: 200 })
		} as never);
		const onupdated = vi.fn();

		render(ManageAccountSheet, {
			props: {
				open: true,
				account: linkedBob,
				accounts: [admin, linkedBob, carol],
				mediaUsers: makeMediaUsers(),
				emailLinkingEnabled: false,
				onupdated
			}
		});

		expect((screen.getByLabelText('Display Name') as HTMLInputElement).value).toBe('Bob B');
		expect(screen.queryByRole('button', { name: 'Remove custom avatar' })).toBeNull();

		const serverSelect = screen.getByLabelText('Import avatar from server');
		expect(serverSelect.textContent?.trim()).toBe('Home Plex (Bob)');
		await fireEvent.click(serverSelect);
		const serverOptions = await screen.findAllByRole('option');
		expect(serverOptions.map((o) => o.textContent?.trim())).toEqual(['Home Plex (Bob)']);
		await fireEvent.pointerUp(serverOptions[0]);

		await fireEvent.click(screen.getByRole('button', { name: 'Import Avatar' }));
		await waitFor(() => {
			expect(patchSpy).toHaveBeenCalledWith('/api/v1/admin/accounts/{id}', {
				params: { path: { id: 'acc-2' } },
				body: { importAvatarFromServerId: 'srv-plex' }
			});
			expect(screen.getByText('Avatar imported from Home Plex and saved.')).toBeTruthy();
			expect((screen.getByRole('button', { name: 'Remove custom avatar' }) as HTMLButtonElement).disabled).toBe(false);
		});

		const deleteSpy = vi.spyOn(api, 'DELETE').mockResolvedValueOnce({
			data: { ...imported, avatarUrl: null, avatarSourceServerId: null, hasCustomAvatar: false },
			response: new Response(null, { status: 200 })
		} as never);
		await fireEvent.click(screen.getByRole('button', { name: 'Remove custom avatar' }));
		expect(deleteSpy).not.toHaveBeenCalled();
		await waitFor(() => expect(screen.getByText('Remove custom avatar?')).toBeTruthy());
		await fireEvent.click(screen.getByRole('button', { name: 'Remove' }));
		await waitFor(() => {
			expect(deleteSpy).toHaveBeenCalledWith('/api/v1/admin/accounts/{id}/avatar', { params: { path: { id: 'acc-2' } } });
			expect(screen.queryByRole('button', { name: 'Remove custom avatar' })).toBeNull();
		});

		const fetchMock = vi.fn(
			async () => new Response(JSON.stringify(imported), { status: 200, headers: { 'Content-Type': 'application/json' } })
		);
		vi.stubGlobal('fetch', fetchMock);
		await waitFor(() => expect(screen.getByText('Choose image')).toBeTruthy());
		const png = new File([new Uint8Array([0x89, 0x50, 0x4e, 0x47])], 'bob.png', { type: 'image/png' });
		await fireEvent.change(screen.getByLabelText('Upload Account Avatar'), { target: { files: [png] } });
		await waitFor(() => expect(screen.getByRole('button', { name: 'Remove custom avatar' })).toBeTruthy());
		expect(fetchMock).toHaveBeenCalledWith(
			'/api/v1/admin/accounts/acc-2/avatar',
			expect.objectContaining({ method: 'PUT', headers: { 'Content-Type': 'image/png' }, body: png })
		);

		await waitFor(() => expect(screen.getByText('Choose image')).toBeTruthy());
		const dropzone = screen.getByRole('group', { name: 'Account Avatar' });
		await fireEvent.dragOver(dropzone);
		expect(screen.getByText('Drop image to upload as the new avatar.')).toBeTruthy();
		await fireEvent.drop(dropzone, { dataTransfer: { files: [png] } });
		await waitFor(() => expect(fetchMock).toHaveBeenCalledTimes(2));
		vi.unstubAllGlobals();

		// Clearing display name sends clearDisplayName: true
		await fireEvent.input(screen.getByLabelText('Display Name'), { target: { value: '   ' } });
		await fireEvent.click(screen.getByRole('button', { name: 'Save Account Changes' }));
		await waitFor(() => {
			expect(patchSpy).toHaveBeenLastCalledWith('/api/v1/admin/accounts/{id}', {
				params: { path: { id: 'acc-2' } },
				body: { clearDisplayName: true }
			});
		});
	});

	it('disables Save when unmodified, preserves dirty Display Name across avatar import, and shows Done after live-only edits', async () => {
		const [admin, bob, carol] = makeAccounts();
		const linkedBob: AccountResponse = {
			...bob,
			linkedMediaUserIds: ['u-plex-bob'],
			hasCustomAvatar: false
		};
		const patchSpy = vi.spyOn(api, 'PATCH').mockResolvedValue({
			data: { ...linkedBob, hasCustomAvatar: true },
			response: new Response(null, { status: 200 })
		} as never);

		const view = render(ManageAccountSheet, {
			props: {
				open: true,
				account: linkedBob,
				accounts: [admin, linkedBob, carol],
				mediaUsers: makeMediaUsers(),
				emailLinkingEnabled: false
			}
		});

		// Without any change, Save is cleanly disabled (no scolding error banner)
		const saveBtn = screen.getByRole('button', { name: 'Save Account Changes' }) as HTMLButtonElement;
		expect(saveBtn.disabled).toBe(true);

		// Draft Display Name edit survives an immediate Avatar import
		const displayNameInput = screen.getByLabelText('Display Name') as HTMLInputElement;
		await fireEvent.input(displayNameInput, { target: { value: 'Bob Unsaved' } });
		expect(saveBtn.disabled).toBe(false);

		await fireEvent.click(screen.getByRole('button', { name: 'Import Avatar' }));
		await waitFor(() => expect(screen.getByText('Avatar imported from Home Plex and saved.')).toBeTruthy());
		expect(displayNameInput.value).toBe('Bob Unsaved');

		// Clearing the draft back to clean switches footer CTA to Done and closes with no extra PATCH
		await fireEvent.input(displayNameInput, { target: { value: '' } });
		const callsAfterImport = patchSpy.mock.calls.length;
		const doneBtn = screen.getByRole('button', { name: 'Done' });
		await fireEvent.click(doneBtn);
		await waitFor(() => expect(screen.queryByRole('heading', { name: 'Manage Account · bob' })).toBeNull());
		expect(patchSpy.mock.calls.length).toBe(callsAfterImport);
		view.unmount();
	});

	it('manages SSO roleMode (SSO groups vs manual) and OIDC email linking mode', async () => {
		const [admin, bob, initialCarol] = makeAccounts();
		let carol: AccountResponse = { ...initialCarol };
		const patchSpy = vi.spyOn(api, 'PATCH').mockImplementation((async (
			_url: string,
			opts: { body: { role?: 'ADMIN' | 'USER'; roleMode?: 'AUTO' | 'MANUAL' } }
		) => {
			carol = {
				...carol,
				role: opts.body.role ?? carol.role,
				roleMode: opts.body.roleMode ?? (opts.body.role ? 'MANUAL' : carol.roleMode)
			};
			return { data: carol, response: new Response(null, { status: 200 }) };
		}) as never);

		const { rerender } = render(ManageAccountSheet, {
			props: {
				open: true,
				account: carol,
				accounts: [admin, bob, carol],
				mediaUsers: makeMediaUsers(),
				emailLinkingEnabled: true
			}
		});

		expect(screen.getByText('SSO')).toBeTruthy();

		const tabs = screen.getByRole('tablist', { name: 'Manage account sections' });
		await fireEvent.click(within(tabs).getByRole('tab', { name: /Media Links/i }));
		expect(screen.getByText(/Linked by email:/)).toBeTruthy();

		await fireEvent.click(within(tabs).getByRole('tab', { name: 'Access & Security' }));
		expect(screen.getByText('Role from SSO groups')).toBeTruthy();
		expect(screen.getByText(/Password resets are unavailable for SSO accounts/i)).toBeTruthy();

		const roleGroup = screen.getByRole('radiogroup', { name: 'Account role' });
		expect(within(roleGroup).getByRole('radio', { name: 'SSO groups' }).getAttribute('aria-checked')).toBe('true');
		await fireEvent.click(within(roleGroup).getByRole('radio', { name: 'User' }));
		expect(screen.getByText(/Fixed manually and kept across SSO sign-ins/)).toBeTruthy();
		await fireEvent.click(screen.getByRole('button', { name: 'Save Account Changes' }));
		await waitFor(() => {
			expect(patchSpy).toHaveBeenCalledWith('/api/v1/admin/accounts/{id}', {
				params: { path: { id: 'acc-3' } },
				body: { role: 'USER' }
			});
		});

		// Re-open with manual role + manual media user link mode -> switch back to AUTO
		const manualCarol: AccountResponse = { ...carol, roleMode: 'MANUAL', mediaUserLinkMode: 'MANUAL' };
		const putSpy = vi.spyOn(api, 'PUT').mockResolvedValue({
			data: { ...manualCarol, mediaUserLinkMode: 'AUTO' },
			response: new Response(null, { status: 200 })
		} as never);

		await rerender({
			open: true,
			account: manualCarol,
			accounts: [admin, bob, manualCarol],
			mediaUsers: makeMediaUsers(),
			emailLinkingEnabled: true
		});

		const updatedTabs = screen.getByRole('tablist', { name: 'Manage account sections' });
		await fireEvent.click(within(updatedTabs).getByRole('tab', { name: 'Access & Security' }));
		expect(screen.getByText('Role set manually')).toBeTruthy();
		await fireEvent.click(within(updatedTabs).getByRole('tab', { name: /Media Links/i }));
		await fireEvent.click(screen.getByRole('button', { name: 'Link by email instead' }));
		await waitFor(() => {
			expect(putSpy).toHaveBeenCalledWith('/api/v1/admin/accounts/{id}/media-user-link-mode', {
				params: { path: { id: 'acc-3' } },
				body: { mode: 'AUTO' }
			});
		});

		await fireEvent.click(within(updatedTabs).getByRole('tab', { name: 'Access & Security' }));
		const updatedRoleGroup = screen.getByRole('radiogroup', { name: 'Account role' });
		await fireEvent.click(within(updatedRoleGroup).getByRole('radio', { name: 'SSO groups' }));
		await fireEvent.click(screen.getByRole('button', { name: 'Save Account Changes' }));
		await waitFor(() => {
			expect(patchSpy).toHaveBeenLastCalledWith('/api/v1/admin/accounts/{id}', {
				params: { path: { id: 'acc-3' } },
				body: { roleMode: 'AUTO' }
			});
		});
	});

	it('folds in Linked Media Users with one-per-server swap and blocks saving legacy multi-user conflicts', async () => {
		const [admin, bob, carol] = makeAccounts();
		const legacyBob: AccountResponse = { ...bob, linkedMediaUserIds: ['u-plex-alice', 'u-plex-bob'] };
		const putSpy = vi.spyOn(api, 'PUT').mockResolvedValue({
			data: { ...legacyBob, linkedMediaUserIds: ['u-plex-bob', 'u-jf-alice'] },
			response: new Response(null, { status: 200 })
		} as never);

		render(ManageAccountSheet, {
			props: {
				open: true,
				account: legacyBob,
				accounts: [admin, legacyBob, carol],
				mediaUsers: makeMediaUsers(),
				emailLinkingEnabled: false
			}
		});

		// Legacy multi-user conflict auto-opens the Media Links tab with zero checkboxes
		expect(screen.queryAllByRole('checkbox')).toHaveLength(0);
		const card = (externalId: string) =>
			screen
				.getAllByRole('button')
				.find((b) => b.hasAttribute('aria-pressed') && b.textContent?.includes(`#${externalId}`)) as HTMLButtonElement;
		const saveBtn = () => screen.getByRole('button', { name: 'Save Account Changes' }) as HTMLButtonElement;

		expect(screen.getAllByText('PLEX · Home Plex').length).toBeGreaterThanOrEqual(1);
		expect(screen.getAllByText('JELLYFIN · Studio Jellyfin').length).toBeGreaterThanOrEqual(1);
		expect(screen.getByRole('alert').textContent).toContain('Alice and Bob');
		expect(saveBtn().disabled).toBe(true);

		// Dropping Bob resolves the conflict
		await fireEvent.click(card('11'));
		await waitFor(() => expect(screen.queryByRole('alert')).toBeNull());
		expect(saveBtn().disabled).toBe(false);

		// Picking Bob replaces Alice on Home Plex, and picking Jellyfin Alice adds alongside
		await fireEvent.click(card('11'));
		expect(card('10').getAttribute('aria-pressed')).toBe('false');
		expect(card('11').getAttribute('aria-pressed')).toBe('true');
		await fireEvent.click(card('jf-10'));
		expect(card('11').getAttribute('aria-pressed')).toBe('true');
		expect(card('jf-10').getAttribute('aria-pressed')).toBe('true');

		await fireEvent.click(saveBtn());
		await waitFor(() => {
			expect(putSpy).toHaveBeenCalledWith('/api/v1/admin/accounts/{id}/media-users', {
				params: { path: { id: 'acc-2' } },
				body: { linkedMediaUserIds: ['u-plex-bob', 'u-jf-alice'] }
			});
		});
	});

	describe('deleting an account', () => {
		const confirmation = () => screen.queryByRole('dialog', { name: /^Delete account/ });
		const inConfirmation = (name: string) =>
			Array.from(confirmation()!.querySelectorAll('button')).find((b) => b.textContent?.trim() === name)!;

		it('asks first, focuses Cancel, restores focus on cancel, and differentiates SSO copy', async () => {
			const accounts = makeAccounts();
			const del = vi.spyOn(api, 'DELETE');

			const { rerender } = render(ManageAccountSheet, {
				props: {
					open: true,
					account: accounts[1],
					accounts,
					mediaUsers: [],
					emailLinkingEnabled: false
				}
			});

			const bobTabs = screen.getByRole('tablist', { name: 'Manage account sections' });
			await fireEvent.click(within(bobTabs).getByRole('tab', { name: 'Access & Security' }));

			const deleteTrigger = screen.getByRole('button', { name: 'Delete' });
			await fireEvent.click(deleteTrigger);
			await waitFor(() => expect(confirmation()).toBeTruthy());
			expect(confirmation()!.textContent).toContain("Delete account 'bob'?");
			expect(confirmation()!.textContent).not.toContain('SSO');
			await waitFor(() => expect(document.activeElement).toBe(inConfirmation('Cancel')));

			await fireEvent.click(inConfirmation('Cancel'));
			await waitFor(() => expect(confirmation()).toBeNull());
			await waitFor(() => expect(document.activeElement).toBe(deleteTrigger));

			// SSO copy mentions signing in again
			await rerender({
				open: true,
				account: accounts[2],
				accounts,
				mediaUsers: [],
				emailLinkingEnabled: false
			});
			const carolTabs = screen.getByRole('tablist', { name: 'Manage account sections' });
			await fireEvent.click(within(carolTabs).getByRole('tab', { name: 'Access & Security' }));
			await fireEvent.click(screen.getByRole('button', { name: 'Delete' }));
			await waitFor(() => expect(confirmation()).toBeTruthy());
			expect(confirmation()!.textContent).toContain('They can sign in with SSO again, as a new account.');
			await fireEvent.keyDown(document.activeElement!, { key: 'Escape' });
			await waitFor(() => expect(confirmation()).toBeNull());
			expect(del).not.toHaveBeenCalled();
		});

		it('deletes only once while in flight and reports errors inside the confirm dialog', async () => {
			const accounts = makeAccounts();
			let answer!: (value: unknown) => void;
			const del = vi.spyOn(api, 'DELETE').mockReturnValue(new Promise((resolve) => (answer = resolve)) as never);
			const ondeleted = vi.fn();

			render(ManageAccountSheet, {
				props: {
					open: true,
					account: accounts[1],
					accounts,
					mediaUsers: [],
					emailLinkingEnabled: false,
					ondeleted
				}
			});

			const tabs1 = screen.getByRole('tablist', { name: 'Manage account sections' });
			await fireEvent.click(within(tabs1).getByRole('tab', { name: 'Access & Security' }));
			await fireEvent.click(screen.getByRole('button', { name: 'Delete' }));
			await waitFor(() => expect(confirmation()).toBeTruthy());
			// Tier-2 hold button supports accessible click-twice fallback
			const holdDeleteBtn = inConfirmation('Hold to delete account');
			await fireEvent.click(holdDeleteBtn);
			expect(del).not.toHaveBeenCalled();
			await fireEvent.click(inConfirmation('Click again to delete account'));

			const pending = await waitFor(() => {
				const btn = inConfirmation('Deleting…');
				expect(btn.getAttribute('aria-disabled')).toBe('true');
				return btn;
			});

			await fireEvent.click(pending);
			await fireEvent.keyDown(document.activeElement ?? document.body, { key: 'Escape' });
			await new Promise((r) => setTimeout(r, 40));
			expect(confirmation()).toBeTruthy();

			answer({ response: new Response(null, { status: 204 }) });
			await waitFor(() => expect(ondeleted).toHaveBeenCalledWith(accounts[1], "Deleted account 'bob'."));
			expect(del).toHaveBeenCalledTimes(1);

			// Error path keeps confirmation open and clears error on retry
			cleanup();
			const refused = { status: 409, title: 'Conflict', type: 'about:blank', detail: 'Cannot delete the last remaining active admin account' };
			vi.spyOn(api, 'DELETE').mockResolvedValue({ error: refused, response: new Response(null, { status: 409 }) } as never);
			render(ManageAccountSheet, {
				props: {
					open: true,
					account: accounts[1],
					accounts,
					mediaUsers: [],
					emailLinkingEnabled: false
				}
			});
			const tabs2 = screen.getByRole('tablist', { name: 'Manage account sections' });
			await fireEvent.click(within(tabs2).getByRole('tab', { name: 'Access & Security' }));
			await fireEvent.click(screen.getByRole('button', { name: 'Delete' }));
			await waitFor(() => expect(confirmation()).toBeTruthy());
			await fireEvent.click(inConfirmation('Hold to delete account'));
			await fireEvent.click(inConfirmation('Click again to delete account'));
			await waitFor(() => expect(confirmation()!.querySelector('[role="alert"]')?.textContent).toBe(refused.detail));
			expect(inConfirmation('Hold to delete account').getAttribute('aria-disabled')).toBeNull();
		});
	});

	describe('unclaimed profile management', () => {
		const unclaimedProfile: AccountResponse = {
			id: 'acc-unclaimed-1',
			username: 'unclaimed-1234567890ab',
			displayName: 'Alex Family',
			role: 'USER',
			roleMode: 'MANUAL',
			disabled: true,
			authProvider: 'UNCLAIMED',
			linkedMediaUserIds: ['mu-alex-plex'],
			mediaUserLinkMode: 'MANUAL',
			createdAtMs: 1_000,
			updatedAtMs: 1_000
		};

		const realTargetAccount: AccountResponse = {
			id: 'acc-real-1',
			username: 'alex.sso',
			displayName: 'Alex SSO',
			role: 'USER',
			roleMode: 'AUTO',
			disabled: false,
			authProvider: 'OIDC',
			linkedMediaUserIds: ['mu-other-plex'],
			mediaUserLinkMode: 'AUTO',
			createdAtMs: 1_000,
			updatedAtMs: 1_000
		};

		const unclaimedMediaUsers: UserSummaryDto[] = [
			{
				id: 'mu-alex-plex',
				serverId: 'srv-plex',
				serverName: 'Home Plex',
				serverType: 'plex',
				externalUserId: '1',
				username: 'alex_plex',
				displayName: 'Alex P',
				hasCustomDisplayName: false,
				isAdmin: false,
				lastSeenAtMs: 1_000,
				totalPlays: 10,
				totalWatchDurationSec: 500,
				isStreaming: false,
				activeStreamCount: 0,
				trackingIgnored: false
			},
			{
				id: 'mu-other-plex',
				serverId: 'srv-plex',
				serverName: 'Home Plex',
				serverType: 'plex',
				externalUserId: '2',
				username: 'other_plex',
				displayName: 'Other P',
				hasCustomDisplayName: false,
				isAdmin: false,
				lastSeenAtMs: 1_000,
				totalPlays: 2,
				totalWatchDurationSec: 100,
				isStreaming: false,
				activeStreamCount: 0,
				trackingIgnored: false
			}
		];

		it('hides login-only controls, shows neutral Unclaimed tag, and supports Activate as Local Account and Merge into Account', async () => {
			authStore.localEnabled = true;
			const activatedResponse: AccountResponse = {
				...unclaimedProfile,
				username: 'alex_family',
				authProvider: 'LOCAL',
				disabled: false
			};
			const postSpy = vi.spyOn(api, 'POST').mockResolvedValue({
				data: activatedResponse,
				response: new Response(null, { status: 200 })
			} as never);
			const onupdated = vi.fn();

			render(ManageAccountSheet, {
				props: {
					open: true,
					account: unclaimedProfile,
					accounts: [unclaimedProfile, realTargetAccount],
					mediaUsers: unclaimedMediaUsers,
					emailLinkingEnabled: false,
					onupdated
				}
			});

			expect(screen.getByRole('heading', { name: 'Manage Unclaimed Profile · Alex Family' })).toBeTruthy();
			expect(screen.getByText('Unclaimed')).toBeTruthy();
			expect(screen.queryByText('Disabled')).toBeNull();
			expect(screen.queryByText('Account Role')).toBeNull();
			expect(screen.queryByText('Disable Account')).toBeNull();
			expect(document.body.textContent).not.toContain('unclaimed-1234567890ab');

			// Activate as Local Account (on Account & Danger tab)
			const unclaimedTabs = screen.getByRole('tablist', { name: 'Manage account sections' });
			await fireEvent.click(within(unclaimedTabs).getByRole('tab', { name: 'Account & Danger' }));

			const fixtureActivate = ['Test', 'Activate', '0001'].join('');
			await fireEvent.click(screen.getByRole('button', { name: 'Activate' }));
			const passwordInputs = document.querySelectorAll<HTMLInputElement>('input[type="password"]');
			expect(passwordInputs.length).toBe(1);
			await fireEvent.input(passwordInputs[0], { target: { value: fixtureActivate } });
			await fireEvent.click(screen.getByRole('button', { name: 'Activate as Local Account' }));

			await waitFor(() =>
				expect(postSpy).toHaveBeenCalledWith('/api/v1/admin/accounts/{id}/activate', {
					params: { path: { id: 'acc-unclaimed-1' } },
					body: {
						username: 'alex_family',
						password: fixtureActivate,
						email: null,
						role: 'USER'
					}
				})
			);
			expect(onupdated).toHaveBeenCalledWith(activatedResponse, "Activated 'alex_family' as a local account.");

			// Merge into Account with same-server conflict checkbox + ConfirmDialog
			cleanup();
			const mergedResponse: AccountResponse = {
				...realTargetAccount,
				linkedMediaUserIds: ['mu-alex-plex'],
				mediaUserLinkMode: 'MANUAL'
			};
			const mergeSpy = vi.spyOn(api, 'POST').mockResolvedValue({
				data: mergedResponse,
				response: new Response(null, { status: 200 })
			} as never);
			const onMergeUpdated = vi.fn();

			render(ManageAccountSheet, {
				props: {
					open: true,
					account: unclaimedProfile,
					accounts: [unclaimedProfile, realTargetAccount],
					mediaUsers: unclaimedMediaUsers,
					emailLinkingEnabled: false,
					onupdated: onMergeUpdated
				}
			});

			const mergeTabs = screen.getByRole('tablist', { name: 'Manage account sections' });
			await fireEvent.click(within(mergeTabs).getByRole('tab', { name: 'Account & Danger' }));
			await fireEvent.click(screen.getByRole('button', { name: 'Merge' }));
			const conflictCheckbox = screen.getByLabelText(/Replace target account's existing link on Home Plex/) as HTMLInputElement;
			const mergeSubmit = screen.getByRole('button', { name: 'Merge into Account' }) as HTMLButtonElement;
			expect(mergeSubmit.disabled).toBe(true);
			await fireEvent.click(conflictCheckbox);
			expect(mergeSubmit.disabled).toBe(false);
			await fireEvent.click(mergeSubmit);

			// Irreversible merge requires explicit Tier-2 confirmation (hold or click twice)
			const mergeConfirm = await waitFor(() =>
				screen.getByRole('dialog', { name: "Merge 'Alex Family' into 'Alex SSO'?" })
			);
			expect(mergeSpy).not.toHaveBeenCalledWith(
				'/api/v1/admin/accounts/{id}/merge',
				expect.anything()
			);
			await fireEvent.click(within(mergeConfirm).getByRole('button', { name: 'Hold to merge into account' }));
			expect(mergeSpy).not.toHaveBeenCalledWith('/api/v1/admin/accounts/{id}/merge', expect.anything());
			await fireEvent.click(within(mergeConfirm).getByRole('button', { name: 'Click again to merge into account' }));

			await waitFor(() =>
				expect(mergeSpy).toHaveBeenCalledWith('/api/v1/admin/accounts/{id}/merge', {
					params: { path: { id: 'acc-unclaimed-1' } },
					body: {
						targetAccountId: 'acc-real-1',
						replaceConflictingServerLinks: true
					}
				})
			);
			expect(onMergeUpdated).toHaveBeenCalledWith(
				mergedResponse,
				"Merged 'Alex Family' into 'Alex SSO'."
			);
		});
	});

	it('auto-opens Media Links when preselectMediaUserId is provided, warns on ownership reassignment, and prompts before discarding unsaved edits', async () => {
		const [admin, bob, carol] = makeAccounts();
		const adminWithAlice: AccountResponse = { ...admin, linkedMediaUserIds: ['u-plex-alice'] };

		render(ManageAccountSheet, {
			props: {
				open: true,
				account: bob,
				accounts: [adminWithAlice, bob, carol],
				mediaUsers: makeMediaUsers(),
				preselectMediaUserId: 'u-plex-bob',
				emailLinkingEnabled: false
			}
		});

		// Opens directly on Media Links tab with Bob pre-selected
		const tabs = screen.getByRole('tablist', { name: 'Manage account sections' });
		expect(within(tabs).getByRole('tab', { name: /Media Links/i }).getAttribute('aria-selected')).toBe('true');
		expect(screen.getByText(/Pre-selected/i)).toBeTruthy();

		// Selecting Alice (currently owned by @admin) shows an inline ownership reassignment warning
		const aliceCard = screen
			.getAllByRole('button')
			.find((b) => b.hasAttribute('aria-pressed') && b.textContent?.includes('#10')) as HTMLButtonElement;
		await fireEvent.click(aliceCard);
		await waitFor(() =>
			expect(screen.getByText(/Saving will reassign Alice from @admin to bob/i)).toBeTruthy()
		);

		// Closing while dirty shows the discard confirmation banner
		await fireEvent.click(screen.getByRole('button', { name: 'Cancel' }));
		await waitFor(() => expect(screen.getByText('Discard unsaved changes to this account?')).toBeTruthy());

		await fireEvent.click(screen.getByRole('button', { name: 'Keep editing' }));
		await waitFor(() => expect(screen.queryByText('Discard unsaved changes to this account?')).toBeNull());
		expect(screen.getByRole('heading', { name: 'Manage Account · bob' })).toBeTruthy();

		await fireEvent.click(screen.getByRole('button', { name: 'Cancel' }));
		await waitFor(() => expect(screen.getByText('Discard unsaved changes to this account?')).toBeTruthy());
		await fireEvent.click(screen.getByRole('button', { name: 'Discard' }));
		await waitFor(() => expect(screen.queryByRole('heading', { name: 'Manage Account · bob' })).toBeNull());
	});

	it('applies directional tab slide classes and resets body scroll position when switching tabs', async () => {
		const [admin, bob, carol] = makeAccounts();
		const unclaimed: AccountResponse = {
			id: 'acc-unclaimed-slide',
			username: 'unclaimed-slide',
			displayName: 'Alex Family',
			email: null,
			role: 'USER',
			roleMode: 'MANUAL',
			disabled: false,
			authProvider: 'UNCLAIMED',
			linkedMediaUserIds: ['u-plex-alice'],
			mediaUserLinkMode: 'MANUAL',
			emailVerified: null,
			avatarUrl: null,
			avatarSourceServerId: null,
			hasCustomAvatar: false,
			createdAtMs: 0,
			updatedAtMs: 0
		};

		render(ManageAccountSheet, {
			props: {
				open: true,
				account: unclaimed,
				accounts: [admin, bob, carol, unclaimed],
				mediaUsers: makeMediaUsers(),
				emailLinkingEnabled: false
			}
		});

		const initialPanel = screen.getByRole('tabpanel');
		expect(initialPanel.className).not.toContain('animate-step-from-right');
		expect(initialPanel.className).not.toContain('animate-step-from-left');

		const scrollContainer = initialPanel.parentElement as HTMLElement;
		scrollContainer.scrollTop = 120;

		const tabs = screen.getByRole('tablist', { name: 'Manage account sections' });
		await fireEvent.click(within(tabs).getByRole('tab', { name: /Media Links/i }));
		const linksPanel = screen.getByRole('tabpanel');
		expect(linksPanel.id).toBe('manage-account-panel-links');
		expect(linksPanel.className).toContain('animate-step-from-right');
		expect(scrollContainer.scrollTop).toBe(0);

		scrollContainer.scrollTop = 85;
		await fireEvent.click(within(tabs).getByRole('tab', { name: 'Account & Danger' }));
		const actionsPanel = screen.getByRole('tabpanel');
		expect(actionsPanel.id).toBe('manage-account-panel-actions');
		expect(actionsPanel.className).toContain('animate-step-from-right');
		expect(scrollContainer.scrollTop).toBe(0);

		await fireEvent.click(within(tabs).getByRole('tab', { name: 'Profile' }));
		const profilePanel = screen.getByRole('tabpanel');
		expect(profilePanel.id).toBe('manage-account-panel-profile');
		expect(profilePanel.className).toContain('animate-step-from-left');
	});

	it('keeps the header avatar non-interactive and focuses Display Name instead of Remove custom avatar on open (F2)', async () => {
		const [admin, bob, carol] = makeAccounts();
		const bobWithAvatar: AccountResponse = {
			...bob,
			avatarUrl: '/api/v1/users/acc-2/avatar?v=1',
			hasCustomAvatar: true
		};

		render(ManageAccountSheet, {
			props: {
				open: true,
				account: bobWithAvatar,
				accounts: [admin, bobWithAvatar, carol],
				mediaUsers: makeMediaUsers(),
				emailLinkingEnabled: false
			}
		});

		const displayNameInput = screen.getByLabelText('Display Name');
		const removeBtn = screen.getByRole('button', { name: 'Remove custom avatar' });
		// Remove custom avatar lives inside the Profile -> Avatar dropzone group, NOT the header
		expect(removeBtn.closest('[aria-label="Account Avatar"]')).toBeTruthy();
		expect(screen.queryByRole('button', { name: 'Remove Avatar' })).toBeNull();
		await waitFor(() => expect(document.activeElement).toBe(displayNameInput));
		expect(document.activeElement).not.toBe(removeBtn);
	});

	it('submits Activate as Local Account on Enter instead of submitting the outer form (F1) and hides batch-save footer when clean (F8)', async () => {
		authStore.localEnabled = true;
		const unclaimed: AccountResponse = {
			id: 'acc-unclaimed-enter',
			username: 'unclaimed-enter',
			displayName: 'Alex Family',
			email: null,
			role: 'USER',
			roleMode: 'MANUAL',
			disabled: true,
			authProvider: 'UNCLAIMED',
			linkedMediaUserIds: ['u-plex-alice'],
			mediaUserLinkMode: 'MANUAL',
			createdAtMs: 1_000,
			updatedAtMs: 1_000
		};
		const activatedResponse: AccountResponse = {
			...unclaimed,
			username: 'alex_family',
			authProvider: 'LOCAL',
			disabled: false
		};
		const postSpy = vi.spyOn(api, 'POST').mockResolvedValue({
			data: activatedResponse,
			response: new Response(null, { status: 200 })
		} as never);
		const patchSpy = vi.spyOn(api, 'PATCH');
		const onupdated = vi.fn();

		render(ManageAccountSheet, {
			props: {
				open: true,
				account: unclaimed,
				accounts: [...makeAccounts(), unclaimed],
				mediaUsers: makeMediaUsers(),
				emailLinkingEnabled: false,
				onupdated
			}
		});

		const tabs = screen.getByRole('tablist', { name: 'Manage account sections' });
		await fireEvent.click(within(tabs).getByRole('tab', { name: 'Account & Danger' }));

		// Clean state on Promote & Danger hides Save Profile Changes / Cancel and shows single Close button (F8)
		expect(screen.queryByRole('button', { name: 'Save Profile Changes' })).toBeNull();
		expect(screen.getByRole('button', { name: 'Close' })).toBeTruthy();
		expect(screen.getByText('Actions on this tab take effect immediately')).toBeTruthy();
		expect(screen.getAllByText('Immediate action').length).toBeGreaterThanOrEqual(1);

		await fireEvent.click(screen.getByRole('button', { name: 'Activate' }));
		const activatePasswordInput = screen.getByLabelText('Password') as HTMLInputElement;
		expect(activatePasswordInput.getAttribute('aria-describedby')).toContain(
			'manage-account-activate-password-rules'
		);

		const fixtureActivate = ['Test', 'Activate', '0001'].join('');
		await fireEvent.input(activatePasswordInput, { target: { value: fixtureActivate } });
		expect(screen.getByRole('list', { name: 'Password requirements' })).toBeTruthy();

		// Pressing Enter inside Activate Password calls handleActivate(), NOT outer PATCH
		await fireEvent.keyDown(activatePasswordInput, { key: 'Enter' });
		await waitFor(() =>
			expect(postSpy).toHaveBeenCalledWith('/api/v1/admin/accounts/{id}/activate', {
				params: { path: { id: 'acc-unclaimed-enter' } },
				body: {
					username: 'alex_family',
					password: fixtureActivate,
					email: null,
					role: 'USER'
				}
			})
		);
		expect(patchSpy).not.toHaveBeenCalled();
		expect(onupdated).toHaveBeenCalledWith(activatedResponse, "Activated 'alex_family' as a local account.");
	});

	it('confirms before Link by email instead overwrites unsaved manual link picks (F8)', async () => {
		const [admin, bob, carol] = makeAccounts();
		const manualCarol: AccountResponse = {
			...carol,
			mediaUserLinkMode: 'MANUAL',
			linkedMediaUserIds: []
		};
		const putSpy = vi.spyOn(api, 'PUT').mockResolvedValue({
			data: { ...manualCarol, mediaUserLinkMode: 'AUTO' },
			response: new Response(null, { status: 200 })
		} as never);

		render(ManageAccountSheet, {
			props: {
				open: true,
				account: manualCarol,
				accounts: [admin, bob, manualCarol],
				mediaUsers: makeMediaUsers(),
				emailLinkingEnabled: true
			}
		});

		const tabs = screen.getByRole('tablist', { name: 'Manage account sections' });
		await fireEvent.click(within(tabs).getByRole('tab', { name: /Media Links/i }));
		expect(screen.getByText('Applies immediately')).toBeTruthy();

		// Make an unsaved manual link pick
		const aliceCard = screen
			.getAllByRole('button')
			.find((b) => b.hasAttribute('aria-pressed') && b.textContent?.includes('#10')) as HTMLButtonElement;
		await fireEvent.click(aliceCard);

		// Clicking Link by email instead while dirty prompts first instead of overwriting immediately
		await fireEvent.click(screen.getByRole('button', { name: 'Link by email instead' }));
		expect(putSpy).not.toHaveBeenCalled();
		expect(
			screen.getByText(/Switching to email linking immediately discards your unsaved manual link picks/)
		).toBeTruthy();

		// Cancelling keeps manual picks
		await fireEvent.click(screen.getByRole('button', { name: 'Keep manual picks' }));
		expect(putSpy).not.toHaveBeenCalled();
		expect(aliceCard.getAttribute('aria-pressed')).toBe('true');

		// Confirming proceeds with switching to email linking
		await fireEvent.click(screen.getByRole('button', { name: 'Link by email instead' }));
		await fireEvent.click(screen.getByRole('button', { name: 'Switch to email linking' }));
		await waitFor(() =>
			expect(putSpy).toHaveBeenCalledWith('/api/v1/admin/accounts/{id}/media-user-link-mode', {
				params: { path: { id: 'acc-3' } },
				body: { mode: 'AUTO' }
			})
		);
	});

	it('uses SegmentedControl dot indicators instead of literal bullet characters on dirty tabs', async () => {
		const [admin, bob, carol] = makeAccounts();
		render(ManageAccountSheet, {
			props: {
				open: true,
				account: bob,
				accounts: [admin, bob, carol],
				mediaUsers: makeMediaUsers()
			}
		});

		const tabs = screen.getByRole('tablist', { name: 'Manage account sections' });
		const profileTab = within(tabs).getByRole('tab', { name: 'Profile' });
		expect(profileTab.textContent).not.toContain('•');

		const displayNameInput = screen.getByLabelText('Display Name');
		await fireEvent.input(displayNameInput, { target: { value: 'Bob Updated' } });

		const dirtyProfileTab = within(tabs).getByRole('tab', { name: 'Profile (unsaved changes)' });
		expect(dirtyProfileTab.textContent).not.toContain('•');
		expect(dirtyProfileTab.querySelector('[aria-hidden="true"]')).not.toBeNull();
	});

	it('dismisses confirmDiscardOpen on second Escape and moves focus between Keep editing and previous input (F15)', async () => {
		const [admin, bob, carol] = makeAccounts();
		render(ManageAccountSheet, {
			props: {
				open: true,
				account: bob,
				accounts: [admin, bob, carol],
				mediaUsers: makeMediaUsers()
			}
		});

		const dialog = screen.getByRole('dialog');
		expect(dialog.querySelector('[data-sheet-drag-handle]')).toBeTruthy();
		expect(dialog.className).toContain('max-h-[92dvh]');
		expect(dialog.className).not.toContain(' h-[92dvh] ');

		const displayNameInput = screen.getByLabelText('Display Name') as HTMLInputElement;
		displayNameInput.focus();
		await fireEvent.input(displayNameInput, { target: { value: 'Bob Unsaved' } });

		await fireEvent.keyDown(displayNameInput, { key: 'Escape' });
		const keepEditing = await screen.findByRole('button', { name: 'Keep editing' });
		await waitFor(() => expect(document.activeElement).toBe(keepEditing));

		await fireEvent.keyDown(keepEditing, { key: 'Escape' });
		await waitFor(() => expect(screen.queryByRole('button', { name: 'Keep editing' })).toBeNull());
		await waitFor(() => expect(document.activeElement).toBe(displayNameInput));
	});

	it('blocks Admin role escalation until inline confirmation is checked, formats provider/username tags cleanly, and validates Activate consistently (F16, F22, F26, F27)', async () => {
		authStore.localEnabled = true;
		const [admin, bob, carol] = makeAccounts();
		const patchSpy = vi.spyOn(api, 'PATCH');

		render(ManageAccountSheet, {
			props: {
				open: true,
				account: bob,
				accounts: [admin, bob, carol],
				mediaUsers: makeMediaUsers()
			}
		});

		// F26: @username tag has no font-mono and provider displays 'Local' (not 'LOCAL')
		const usernameTag = screen.getByText('@bob').closest('[data-badge="tag"]')!;
		expect(usernameTag.className).not.toContain('font-mono');
		expect(screen.getByText('Local')).toBeTruthy();
		expect(screen.queryByText('LOCAL')).toBeNull();

		const tabs = screen.getByRole('tablist', { name: 'Manage account sections' });
		await fireEvent.click(within(tabs).getByRole('tab', { name: 'Access & Security' }));
		await fireEvent.click(within(screen.getByRole('radiogroup', { name: 'Account role' })).getByRole('radio', { name: 'Admin' }));

		// Saving without confirming Admin warning blocks PATCH and focuses checkbox
		await fireEvent.click(screen.getByRole('button', { name: 'Save Account Changes' }));
		expect(patchSpy).not.toHaveBeenCalled();
		const adminConfirmBox = screen.getByRole('checkbox', {
			name: /I understand — grant full Admin access to @bob/i
		});
		await waitFor(() => expect(document.activeElement).toBe(adminConfirmBox));

		// Test Activate unified validation on an unclaimed profile (F22)
		cleanup();
		const unclaimed: AccountResponse = {
			id: 'acc-unclaimed-val',
			username: 'unclaimed-val',
			displayName: 'Alex Family',
			email: null,
			role: 'USER',
			roleMode: 'MANUAL',
			disabled: true,
			authProvider: 'UNCLAIMED',
			linkedMediaUserIds: ['u-plex-alice'],
			mediaUserLinkMode: 'MANUAL',
			createdAtMs: 1_000,
			updatedAtMs: 1_000
		};
		const postSpy = vi.spyOn(api, 'POST');
		render(ManageAccountSheet, {
			props: {
				open: true,
				account: unclaimed,
				accounts: [admin, bob, unclaimed],
				mediaUsers: makeMediaUsers()
			}
		});

		const uTabs = screen.getByRole('tablist', { name: 'Manage account sections' });
		await fireEvent.click(within(uTabs).getByRole('tab', { name: 'Account & Danger' }));
		await fireEvent.click(screen.getByRole('button', { name: 'Activate' }));

		const activateBtn = screen.getByRole('button', { name: 'Activate as Local Account' }) as HTMLButtonElement;
		expect(activateBtn.disabled).toBe(false);

		const uInput = screen.getByLabelText(/Username/i) as HTMLInputElement;
		const eInput = screen.getByLabelText(/Email/i) as HTMLInputElement;
		const pInput = screen.getByLabelText('Password') as HTMLInputElement;
		expect(uInput.getAttribute('aria-describedby')).toContain('manage-account-activate-username-hint');

		// Invalid username focuses username input with aria-invalid
		await fireEvent.input(uInput, { target: { value: 'a!' } });
		await fireEvent.click(activateBtn);
		expect(uInput.getAttribute('aria-invalid')).toBe('true');
		expect(document.activeElement).toBe(uInput);

		// Invalid email focuses email input
		await fireEvent.input(uInput, { target: { value: 'alex_ok' } });
		await fireEvent.input(eInput, { target: { value: 'bad-email' } });
		await fireEvent.click(activateBtn);
		expect(eInput.getAttribute('aria-invalid')).toBe('true');
		expect(document.activeElement).toBe(eInput);

		// Weak password focuses password input
		await fireEvent.input(eInput, { target: { value: 'alex@example.com' } });
		await fireEvent.input(pInput, { target: { value: 'weak' } });
		await fireEvent.click(activateBtn);
		expect(pInput.getAttribute('aria-invalid')).toBe('true');
		expect(document.activeElement).toBe(pInput);
		expect(postSpy).not.toHaveBeenCalled();
	});

	it('supports linksOnly mode for self-linking without tabs or account/security controls', async () => {
		const [admin, bob, carol] = makeAccounts();
		const onupdated = vi.fn();
		const patchSpy = vi.spyOn(api, 'PATCH');
		const putSpy = vi.spyOn(api, 'PUT').mockResolvedValue({
			data: {
				...admin,
				linkedMediaUserIds: ['u-plex-alice'],
				updatedAtMs: 1_700_000_999_000
			},
			response: new Response(null, { status: 200 })
		} as never);
		const refreshSpy = vi.spyOn(authStore, 'refreshPrincipal').mockResolvedValue(null);

		render(ManageAccountSheet, {
			props: {
				open: true,
				account: admin,
				accounts: [admin, bob, carol],
				mediaUsers: makeMediaUsers(),
				linksOnly: true,
				onupdated
			}
		});

		expect(screen.getByRole('heading', { name: 'Manage Media Links' })).toBeTruthy();
		expect(screen.queryByRole('tablist')).toBeNull();
		expect(screen.queryByRole('tabpanel')).toBeNull();
		expect(screen.queryByLabelText('Display Name')).toBeNull();
		expect(screen.queryByRole('switch', { name: 'Disable Account' })).toBeNull();

		const aliceCard = screen
			.getAllByRole('button')
			.find((b) => b.hasAttribute('aria-pressed') && b.textContent?.includes('#10')) as HTMLButtonElement;
		await fireEvent.click(aliceCard);

		const saveBtn = screen.getByRole('button', { name: 'Save media links' });
		await fireEvent.click(saveBtn);

		await waitFor(() => {
			expect(patchSpy).not.toHaveBeenCalled();
			expect(putSpy).toHaveBeenCalledWith('/api/v1/admin/accounts/{id}/media-users', {
				params: { path: { id: 'acc-1' } },
				body: { linkedMediaUserIds: ['u-plex-alice'] }
			});
			expect(refreshSpy).toHaveBeenCalledTimes(1);
			expect(onupdated).toHaveBeenCalledWith(
				expect.objectContaining({ id: 'acc-1', linkedMediaUserIds: ['u-plex-alice'] }),
				'Linked 1 media server profile.'
			);
		});
	});

	it('renders per-linked-profile immediate Live Tracking controls in Links tab and confirms before ignoring', async () => {
		const [admin, bob, carol] = makeAccounts();
		const linkedBob: AccountResponse = {
			...bob,
			linkedMediaUserIds: ['u-plex-alice', 'u-jf-alice']
		};
		const ontrackingchanged = vi.fn();
		vi.spyOn(api, 'GET').mockResolvedValue({
			data: { rules: [], trackingIgnoredUserCount: 0 },
			response: new Response(null, { status: 200 })
		} as never);
		const putSpy = vi.spyOn(api, 'PUT').mockImplementation((async (url: string, opts?: { body?: { trackingIgnored?: boolean } }) => {
			if (url === '/api/v1/users/{id}/tracking') {
				return {
					data: {
						userId: 'u-plex-alice',
						serverId: 'srv-plex',
						trackingIgnored: Boolean(opts?.body?.trackingIgnored),
						discardedStreamCount: 0
					},
					response: new Response(null, { status: 200 })
				};
			}
			return { data: {}, response: new Response(null, { status: 200 }) };
		}) as never);

		render(ManageAccountSheet, {
			props: {
				open: true,
				account: linkedBob,
				accounts: [admin, linkedBob, carol],
				mediaUsers: makeMediaUsers(),
				initialTab: 'links',
				ontrackingchanged
			}
		});

		const trackingSection = screen.getByTestId('manage-account-tracking-section');
		expect(trackingSection.textContent).toContain('Applies immediately');
		// Only linked profiles (u-plex-alice and u-jf-alice) appear — unlinked u-plex-bob does NOT
		expect(within(trackingSection).queryByText('@bob')).toBeNull();

		await fireEvent.click(
			within(trackingSection).getByRole('button', {
				name: 'Turn off tracking for Alice on Home Plex'
			})
		);
		await waitFor(() => {
			expect(screen.getByText(/Turn off tracking for Alice\?/)).toBeTruthy();
		});
		await fireEvent.click(screen.getByRole('button', { name: 'Turn off tracking' }));

		await waitFor(() => {
			expect(putSpy).toHaveBeenCalledWith('/api/v1/users/{id}/tracking', {
				params: { path: { id: 'u-plex-alice' } },
				body: { trackingIgnored: true }
			});
			expect(ontrackingchanged).toHaveBeenCalledTimes(1);
			const badge = within(trackingSection).getByText('Tracking off');
			expect(badge.closest('[data-badge="status"]')).toBeTruthy();
			expect(screen.getByRole('button', { name: 'Dismiss notice' })).toBeTruthy();
		});

		// Notice can be dismissed cleanly
		await fireEvent.click(screen.getByRole('button', { name: 'Dismiss notice' }));
		await waitFor(() => {
			expect(screen.queryByRole('button', { name: 'Dismiss notice' })).toBeNull();
		});

		// Resume applies immediately without confirmation modal
		await fireEvent.click(
			within(trackingSection).getByRole('button', {
				name: 'Resume tracking for Alice on Home Plex'
			})
		);
		await waitFor(() => {
			expect(putSpy).toHaveBeenCalledWith('/api/v1/users/{id}/tracking', {
				params: { path: { id: 'u-plex-alice' } },
				body: { trackingIgnored: false }
			});
			expect(within(trackingSection).queryByText('Tracking off')).toBeNull();
		});
	});

	it('preserves unsaved Profile draft and shows fail-safe guardrails warning when /api/v1/admin/guardrails fails', async () => {
		const [admin, bob, carol] = makeAccounts();
		const linkedBob: AccountResponse = {
			...bob,
			linkedMediaUserIds: ['u-plex-alice']
		};
		vi.spyOn(api, 'GET').mockResolvedValue({
			error: { status: 500, title: 'Internal Error', detail: 'DB unavailable' },
			response: new Response(null, { status: 500 })
		} as never);
		vi.spyOn(api, 'PUT').mockResolvedValue({
			data: {
				userId: 'u-plex-alice',
				serverId: 'srv-plex',
				trackingIgnored: true,
				discardedStreamCount: 0
			},
			response: new Response(null, { status: 200 })
		} as never);

		render(ManageAccountSheet, {
			props: {
				open: true,
				account: linkedBob,
				accounts: [admin, linkedBob, carol],
				mediaUsers: makeMediaUsers()
			}
		});

		// Edit Profile Display Name draft without saving
		const displayNameInput = screen.getByLabelText('Display Name') as HTMLInputElement;
		await fireEvent.input(displayNameInput, { target: { value: 'Bob Draft Name' } });

		// Switch to Links tab and open ignore confirmation while guardrails endpoint fails (500)
		const tabs = screen.getByRole('tablist', { name: 'Manage account sections' });
		await fireEvent.click(within(tabs).getByRole('tab', { name: /Media Links/i }));

		const trackingSection = screen.getByTestId('manage-account-tracking-section');
		await fireEvent.click(
			within(trackingSection).getByRole('button', {
				name: 'Turn off tracking for Alice on Home Plex'
			})
		);

		// Explicit guardrail-fetch failure notice renders alongside fail-safe bypass copy
		await waitFor(() => {
			expect(
				screen.getByText(/Could not check active guardrail rules — all active rules will still be bypassed\./)
			).toBeTruthy();
			expect(screen.getByText(/all stream guardrails will be bypassed/)).toBeTruthy();
		});

		await fireEvent.click(screen.getByRole('button', { name: 'Turn off tracking' }));
		await waitFor(() => {
			expect(within(trackingSection).getByText('Tracking off')).toBeTruthy();
		});

		// Switching back to Profile tab shows the unsaved Display Name draft is completely intact
		await fireEvent.click(within(tabs).getByRole('tab', { name: /Profile/i }));
		expect((screen.getByLabelText('Display Name') as HTMLInputElement).value).toBe('Bob Draft Name');
	});

	it('displays link provenance tags and saves Lock self-service linking toggle in Access & Security', async () => {
		const accounts = makeAccounts();
		const carol: AccountResponse = {
			...accounts[2],
			linkedMediaUserIds: ['u-plex-alice', 'u-jf-alice'],
			linkedMediaUserSources: {
				'u-plex-alice': 'AUTO_EMAIL',
				'u-jf-alice': 'SELF_VERIFIED'
			},
			selfLinkLocked: false
		};
		const onupdated = vi.fn();
		const patchSpy = vi.spyOn(api, 'PATCH').mockImplementation((async (_url: string, opts: { body: Record<string, unknown> }) => ({
			data: {
				...carol,
				selfLinkLocked: Boolean(opts.body.selfLinkLocked),
				updatedAtMs: 1_700_000_999_000
			},
			response: new Response(null, { status: 200 })
		})) as never);

		render(ManageAccountSheet, {
			props: {
				open: true,
				account: carol,
				accounts: [accounts[0], accounts[1], carol],
				mediaUsers: makeMediaUsers(),
				emailLinkingEnabled: true,
				onupdated
			}
		});

		const tabs = screen.getByRole('tablist', { name: 'Manage account sections' });
		await fireEvent.click(within(tabs).getByRole('tab', { name: /Media Links/i }));
		expect(screen.getAllByText('Linked by email')).toHaveLength(1);
		expect(screen.getAllByText('Self-linked')).toHaveLength(1);
		expect(screen.getByText(/Self-linked profiles stay intact during automatic email sync/i)).toBeTruthy();

		// Switch to Access & Security, toggle Lock self-service linking, and save
		await fireEvent.click(within(tabs).getByRole('tab', { name: 'Access & Security' }));
		const lockSwitch = screen.getByRole('switch', { name: 'Lock self-service linking' });
		expect(lockSwitch.getAttribute('aria-checked')).toBe('false');
		await fireEvent.click(lockSwitch);
		expect(lockSwitch.getAttribute('aria-checked')).toBe('true');

		await fireEvent.click(screen.getByRole('button', { name: 'Save Account Changes' }));
		await waitFor(() => {
			expect(patchSpy).toHaveBeenCalledWith('/api/v1/admin/accounts/{id}', {
				params: { path: { id: 'acc-3' } },
				body: { selfLinkLocked: true }
			});
			expect(onupdated).toHaveBeenCalledWith(
				expect.objectContaining({ selfLinkLocked: true }),
				expect.stringContaining('self-service linking locked')
			);
		});

		// Re-open locked user -> StatusBadge in header and calm inline note in Media Links tab
		cleanup();
		const lockedCarol: AccountResponse = { ...carol, selfLinkLocked: true };
		render(ManageAccountSheet, {
			props: {
				open: true,
				account: lockedCarol,
				accounts: [accounts[0], accounts[1], lockedCarol],
				mediaUsers: makeMediaUsers()
			}
		});
		expect(screen.getByText('Self-link locked').closest('[data-badge="status"]')).toBeTruthy();
		await fireEvent.click(
			within(screen.getByRole('tablist', { name: 'Manage account sections' })).getByRole('tab', {
				name: /Media Links/i
			})
		);
		expect(screen.getByTestId('manage-account-links-locked-note')).toBeTruthy();

		// ADMIN accounts hide Lock self-service linking in Access & Security
		cleanup();
		render(ManageAccountSheet, {
			props: {
				open: true,
				account: accounts[0],
				accounts,
				mediaUsers: makeMediaUsers()
			}
		});
		await fireEvent.click(
			within(screen.getByRole('tablist', { name: 'Manage account sections' })).getByRole('tab', {
				name: 'Access & Security'
			})
		);
		expect(screen.queryByRole('switch', { name: 'Lock self-service linking' })).toBeNull();
	});
});
