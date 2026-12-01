import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api, MiruApiError } from '$api/client';
import type {
	AccountResponse,
	AdminServerStatusDto,
	ApiKeyResponse,
	GuardrailRuleDto,
	JellyfinConnectionStatus,
	SystemUpdateStatusResponse,
	TerminationAuditEntryDto
} from '$api/types';
import { authStore } from '$stores/auth.svelte';
import { serversStore } from '$stores/servers.svelte';
import AdminPage from './+page.svelte';

function makeRules(): GuardrailRuleDto[] {
	return [
		{
			ruleType: 'TRANSCODE_4K',
			mode: 'DISABLED',
			threshold: null,
			thresholdUnit: null,
			message: '4K video transcoding is disabled on this server.',
			defaultMessage: '4K video transcoding is disabled on this server.',
			isOverridden: false,
			updatedAtMs: null,
			updatedBy: null
		},
		{
			ruleType: 'PAUSED_TIMEOUT',
			mode: 'WARN',
			threshold: 30,
			thresholdUnit: 'minutes',
			message: 'Stream paused too long.',
			defaultMessage: 'Stream paused too long.',
			isOverridden: true,
			updatedAtMs: 1_700_000_000_000,
			updatedBy: 'admin'
		},
		{
			ruleType: 'CONCURRENT_STREAMS',
			mode: 'ENFORCE',
			threshold: 2,
			thresholdUnit: 'streams',
			message: 'Too many simultaneous streams.',
			defaultMessage: 'Too many simultaneous streams.',
			isOverridden: true,
			updatedAtMs: 1_700_000_000_000,
			updatedBy: 'admin'
		}
	];
}

function makeAuditEntries(): TerminationAuditEntryDto[] {
	return [
		{
			id: 'aud-1',
			createdAtMs: 1_700_000_100_000,
			serverId: 'srv-1',
			sessionId: 'plex-1',
			sessionKey: '10',
			source: 'MANUAL',
			action: 'TERMINATED',
			ruleType: null,
			actorAccountId: 'acc-1',
			actorName: 'admin',
			targetUserId: 'u-1',
			targetUsername: 'Bob Viewer',
			mediaRatingKey: '101',
			mediaTitle: 'Spirited Away',
			streamDecision: 'transcode',
			videoResolution: '4k',
			reason: 'Maintenance window',
			errorDetail: null
		},
		{
			id: 'aud-2',
			createdAtMs: 1_700_000_050_000,
			serverId: 'srv-1',
			sessionId: 'plex-2',
			sessionKey: '11',
			source: 'GUARDRAIL',
			action: 'WARNED',
			ruleType: 'PAUSED_TIMEOUT',
			actorAccountId: null,
			actorName: 'Guardrail: Paused Timeout',
			targetUserId: 'u-2',
			targetUsername: 'Alice Admin',
			mediaRatingKey: '102',
			mediaTitle: 'Akira',
			streamDecision: 'direct_play',
			videoResolution: '1080p',
			reason: 'Stream paused too long.',
			errorDetail: null
		}
	];
}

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

describe('Admin console Stream Guardrails & Audit Log', () => {
	beforeEach(() => {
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

		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/admin/accounts') {
				return {
					data: { accounts: makeAccounts(), emailLinkingEnabled: false },
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/admin/api-keys') {
				return { data: { apiKeys: [] }, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/users') {
				return { data: { users: [] }, response: new Response(null, { status: 200 }) };
			}
			if (url === '/healthz') {
				return {
					data: { status: 'ok', service: 'miru', version: '1.2.3-test' },
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/readyz') {
				return { data: { status: 'ready', checks: {} }, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/admin/system/update') {
				return {
					data: { currentVersion: '1.6.0', updateAvailable: false },
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/admin/plex/status') {
				return {
					data: {
						configured: true,
						credentialSource: 'ENV_OVERRIDE',
						encryptionKeyConfigured: true,
						reachable: true
					},
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/admin/jellyfin/status') {
				return {
					data: {
						configured: false,
						credentialSource: 'NOT_CONFIGURED',
						encryptionKeyConfigured: true,
						reachable: false
					},
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/admin/guardrails') {
				return { data: { rules: makeRules() }, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/admin/guardrails/audit') {
				return {
					data: { items: makeAuditEntries(), totalCount: 2, limit: 20, offset: 0 },
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/admin/webhooks') {
				return {
					data: { targets: [], encryptionKeyConfigured: true },
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/admin/webhooks/deliveries') {
				return {
					data: { items: [], totalCount: 0, limit: 20, offset: 0 },
					response: new Response(null, { status: 200 })
				};
			}
			return { data: {}, response: new Response(null, { status: 200 }) };
		}) as never);
	});

	afterEach(() => {
		vi.restoreAllMocks();
		cleanup();
		authStore.principal = null;
		window.history.replaceState(null, '', '/admin');
	});

	async function openTab(name: string) {
		const tab = screen.getByRole('tab', { name });
		await fireEvent.click(tab);
		await waitFor(() => expect(tab.getAttribute('aria-selected')).toBe('true'));
	}

	async function openRowMenu(name: string): Promise<HTMLElement> {
		const trigger = screen.getByRole('button', { name: `More actions for ${name}` });
		await fireEvent.click(trigger);
		return await waitFor(() => screen.getByRole('menu'));
	}

	it('renders guardrail rules with mode badges and audit entries, and saves rule edits', async () => {
		const putSpy = vi.spyOn(api, 'PUT').mockResolvedValueOnce({
			data: {
				ruleType: 'TRANSCODE_4K',
				mode: 'WARN',
				threshold: null,
				thresholdUnit: null,
				message: 'Updated 4K dry-run warning',
				defaultMessage: '4K video transcoding is disabled on this server.',
				isOverridden: true,
				updatedAtMs: Date.now(),
				updatedBy: 'admin'
			},
			response: new Response(null, { status: 200 })
		} as never);

		render(AdminPage);

		await waitFor(() => {
			expect(screen.getByText('v1.2.3-test')).toBeTruthy();
		});

		await openTab('Guardrails');

		await waitFor(() => {
			expect(screen.getByText('4K Video Transcode')).toBeTruthy();
			expect(screen.getByText('Paused Stream Timeout')).toBeTruthy();
			expect(screen.getByText('Per-User Concurrent Stream Cap')).toBeTruthy();
		});

		// Audit log formats stream decisions cleanly without raw snake_case enum values
		expect(screen.getByText('4K · Transcode')).toBeTruthy();
		expect(screen.getByText('1080P · Direct Play')).toBeTruthy();
		expect(document.body.textContent).not.toMatch(/\b(direct_play|direct_stream|hw_transcode|sw_transcode)\b/);
		expect(screen.queryByText(/RBAC/)).toBeNull();
		expect(screen.queryByText(/\/readyz/)).toBeNull();
		expect(screen.queryByText(/IDEMPOTENT/)).toBeNull();

		expect(screen.getByText('Disabled')).toBeTruthy();
		expect(screen.getAllByText('Dry-run warn').length).toBeGreaterThanOrEqual(2);
		expect(screen.getByText('Enforce')).toBeTruthy();
		expect(screen.getByText('30m paused')).toBeTruthy();
		expect(screen.getByText('Max 2 streams / user')).toBeTruthy();

		expect(screen.getByText(/Maintenance window/)).toBeTruthy();
		expect(screen.getByText(/Guardrail: Paused Timeout/)).toBeTruthy();

		const configureButtons = screen.getAllByRole('button', { name: 'Configure' });
		await fireEvent.click(configureButtons[0]);

		await waitFor(() => {
			expect(screen.getByRole('heading', { name: 'Configure 4K Video Transcode' })).toBeTruthy();
		});

		const modeGroup = screen.getByRole('radiogroup', { name: 'Guardrail rule mode' });
		await fireEvent.click(within(modeGroup).getByRole('radio', { name: 'Dry-run warn' }));

		const messageArea = screen.getByLabelText(/Viewer Message/i) as HTMLTextAreaElement;
		await fireEvent.input(messageArea, { target: { value: 'Updated 4K dry-run warning' } });

		await fireEvent.click(screen.getByRole('button', { name: 'Save Guardrail Rule' }));

		await waitFor(() => {
			expect(putSpy).toHaveBeenCalledWith('/api/v1/admin/guardrails/{ruleType}', {
				params: { path: { ruleType: 'TRANSCODE_4K' } },
				body: {
					mode: 'WARN',
					threshold: null,
					message: 'Updated 4K dry-run warning'
				}
			});
			expect(screen.getByText(/Updated 4K dry-run warning/)).toBeTruthy();
		});
	});

	it('manages account disable toggle, role update, password reset, and enforces self/last-admin guards', async () => {
		const patchSpy = vi.spyOn(api, 'PATCH').mockImplementation((async (_url: string, opts: { params: { path: { id: string } }; body: Record<string, unknown> }) => {
			const base = makeAccounts().find((a) => a.id === opts.params.path.id)!;
			return {
				data: {
					...base,
					role: (opts.body.role as 'ADMIN' | 'USER' | undefined) ?? base.role,
					disabled: (opts.body.disabled as boolean | undefined) ?? base.disabled,
					updatedAtMs: 1_700_000_999_000
				},
				response: new Response(null, { status: 200 })
			};
		}) as never);

		render(AdminPage);
		await openTab('Accounts');

		await waitFor(() => {
			expect(screen.getByText('bob')).toBeTruthy();
			expect(screen.getByText('sso-carol')).toBeTruthy();
		});

		// Rows expose one visible primary action (Manage) plus overflow menu
		expect(screen.queryByRole('button', { name: 'Disable' })).toBeNull();
		expect(screen.queryByRole('button', { name: 'Link Users' })).toBeNull();

		// Self / last active admin Disable action is disabled inside overflow menu
		const adminMenu = await openRowMenu('admin');
		const adminDisableItem = within(adminMenu).getByRole('menuitem', { name: 'Disable' });
		expect(adminDisableItem.getAttribute('aria-disabled')).toBe('true');
		await fireEvent.keyDown(adminMenu, { key: 'Escape' });
		await waitFor(() => expect(screen.queryByRole('menu')).toBeNull());

		// Toggle Disable on bob via overflow menu
		const bobMenu = await openRowMenu('bob');
		const bobDisableItem = within(bobMenu).getByRole('menuitem', { name: 'Disable' });
		expect(bobDisableItem.getAttribute('aria-disabled')).toBe('false');
		await fireEvent.click(bobDisableItem);

		await waitFor(() => {
			expect(patchSpy).toHaveBeenCalledWith('/api/v1/admin/accounts/{id}', {
				params: { path: { id: 'acc-2' } },
				body: { disabled: true }
			});
			expect(screen.getByText('Disabled')).toBeTruthy();
			expect(screen.getByText(/Disabled account 'bob'/)).toBeTruthy();
		});

		const bobDisabledMenu = await openRowMenu('bob');
		expect(within(bobDisabledMenu).getByRole('menuitem', { name: 'Enable' })).toBeTruthy();
		await fireEvent.keyDown(bobDisabledMenu, { key: 'Escape' });
		await waitFor(() => expect(screen.queryByRole('menu')).toBeNull());

		// Open Manage sheet for bob (second Manage button)
		const manageButtons = screen.getAllByRole('button', { name: 'Manage' });
		await fireEvent.click(manageButtons[1]);

		await waitFor(() => {
			expect(screen.getByRole('heading', { name: 'Manage Account · bob' })).toBeTruthy();
		});

		const fixtureReset = ['Test', 'Reset', '0001'].join('');
		const roleGroup = screen.getByRole('radiogroup', { name: 'Account role' });
		await fireEvent.click(within(roleGroup).getByRole('radio', { name: 'Admin' }));
		const resetInput = screen.getByLabelText(/Reset Password/i) as HTMLInputElement;
		await fireEvent.input(resetInput, { target: { value: fixtureReset } });
		await fireEvent.click(screen.getByRole('button', { name: 'Save Account Changes' }));

		await waitFor(() => {
			expect(patchSpy).toHaveBeenCalledWith('/api/v1/admin/accounts/{id}', {
				params: { path: { id: 'acc-2' } },
				body: { role: 'ADMIN', password: fixtureReset }
			});
			expect(screen.getByText(/Updated account 'bob'/)).toBeTruthy();
		});

		// Opening Manage sheet for OIDC account shows IdP notice instead of password reset input
		await fireEvent.click(manageButtons[2]);
		await waitFor(() => {
			expect(screen.getByRole('heading', { name: 'Manage Account · sso-carol' })).toBeTruthy();
			expect(screen.getByText(/Password resets are unavailable for OIDC accounts/i)).toBeTruthy();
		});
	});

	function showAccounts(accounts: AccountResponse[]) {
		const others = vi.mocked(api.GET).getMockImplementation()!;
		vi.mocked(api.GET).mockImplementation(((url: string, ...rest: unknown[]) =>
			url === '/api/v1/admin/accounts'
				? Promise.resolve({ data: { accounts, emailLinkingEnabled: false }, response: new Response(null, { status: 200 }) })
				: (others as (...args: unknown[]) => unknown)(url, ...rest)) as never);
	}

	it('protects the own account although there is another active admin', async () => {
		const [admin, bob, carol] = makeAccounts();
		showAccounts([admin, { ...bob, role: 'ADMIN' }, carol]);
		render(AdminPage);
		await openTab('Accounts');
		await waitFor(() => expect(screen.getByText('bob')).toBeTruthy());

		const ownMenu = await openRowMenu('admin');
		const ownDisable = within(ownMenu).getByRole('menuitem', { name: 'Disable' });
		expect(ownDisable.getAttribute('aria-disabled')).toBe('true');
		expect(ownDisable.getAttribute('title')).toBe('Cannot disable your own account');
		await fireEvent.keyDown(ownMenu, { key: 'Escape' });
		await waitFor(() => expect(screen.queryByRole('menu')).toBeNull());

		const bobMenu = await openRowMenu('bob');
		const bobDisable = within(bobMenu).getByRole('menuitem', { name: 'Disable' });
		expect(bobDisable.getAttribute('aria-disabled')).toBe('false');
		expect(bobDisable.getAttribute('title')).toBeNull();
		await fireEvent.keyDown(bobMenu, { key: 'Escape' });
		await waitFor(() => expect(screen.queryByRole('menu')).toBeNull());

		await fireEvent.click(screen.getAllByRole('button', { name: 'Manage' })[0]);
		await waitFor(() => expect(screen.getByRole('heading', { name: 'Manage Account · admin' })).toBeTruthy());
		const ownRoleGroup = screen.getByRole('radiogroup', { name: 'Account role' });
		for (const radio of within(ownRoleGroup).getAllByRole('radio') as HTMLButtonElement[]) {
			expect(radio.disabled).toBe(true);
		}
		expect(screen.getByText('Cannot demote your own account.')).toBeTruthy();
		const disableSwitch = screen.getByRole('switch', { name: 'Disable Account' }) as HTMLButtonElement;
		expect(disableSwitch.disabled).toBe(true);
		expect(screen.getByText('Cannot disable your own account')).toBeTruthy();
	});

	it('protects the last active admin from others and lets a disabled admin be enabled', async () => {
		authStore.principal = { ...authStore.principal!, accountId: 'acc-elsewhere' };
		const [admin, bob, carol] = makeAccounts();
		showAccounts([admin, { ...bob, role: 'ADMIN', disabled: true }, carol]);
		render(AdminPage);
		await openTab('Accounts');
		await waitFor(() => expect(screen.getByText('bob')).toBeTruthy());

		const adminMenu = await openRowMenu('admin');
		const adminDisable = within(adminMenu).getByRole('menuitem', { name: 'Disable' });
		expect(adminDisable.getAttribute('aria-disabled')).toBe('true');
		expect(adminDisable.getAttribute('title')).toBe('Cannot disable the last active admin account');
		await fireEvent.keyDown(adminMenu, { key: 'Escape' });
		await waitFor(() => expect(screen.queryByRole('menu')).toBeNull());

		const bobMenu = await openRowMenu('bob');
		expect(within(bobMenu).getByRole('menuitem', { name: 'Enable' }).getAttribute('aria-disabled')).toBe('false');
		await fireEvent.keyDown(bobMenu, { key: 'Escape' });
		await waitFor(() => expect(screen.queryByRole('menu')).toBeNull());

		await fireEvent.click(screen.getAllByRole('button', { name: 'Manage' })[0]);
		await waitFor(() => expect(screen.getByRole('heading', { name: 'Manage Account · admin' })).toBeTruthy());
		const lastAdminRoleGroup = screen.getByRole('radiogroup', { name: 'Account role' });
		for (const radio of within(lastAdminRoleGroup).getAllByRole('radio') as HTMLButtonElement[]) {
			expect(radio.disabled).toBe(true);
		}
		expect(screen.getByText('Cannot demote the last active admin account.')).toBeTruthy();
	});

	it('shows account display names and avatars, and edits, imports, uploads, and clears an account profile', async () => {
		const [admin, bob, carol] = makeAccounts();
		const linkedBob: AccountResponse = {
			...bob,
			displayName: 'Bob B',
			linkedMediaUserIds: ['u-bob-plex'],
			avatarUrl: '/api/v1/users/u-bob-plex/avatar',
			hasCustomAvatar: false
		};
		showAccounts([admin, linkedBob, carol]);
		const others = vi.mocked(api.GET).getMockImplementation()!;
		vi.mocked(api.GET).mockImplementation(((url: string, ...rest: unknown[]) =>
			url === '/api/v1/users'
				? Promise.resolve({
						data: {
							users: [
								{
									id: 'u-bob-plex',
									serverId: 'srv-plex',
									serverName: 'Plex',
									externalUserId: 'ext-bob',
									username: 'bob',
									displayName: 'Bobby',
									isAdmin: false
								}
							]
						},
						response: new Response(null, { status: 200 })
					})
				: (others as (...args: unknown[]) => unknown)(url, ...rest)) as never);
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

		render(AdminPage);
		await openTab('Accounts');
		await waitFor(() => expect(screen.getByText('Bob B')).toBeTruthy());
		expect(screen.getByText(/@bob ·/)).toBeTruthy();

		await fireEvent.click(screen.getAllByRole('button', { name: 'Manage' })[1]);
		await waitFor(() => expect(screen.getByRole('heading', { name: 'Manage Account · bob' })).toBeTruthy());
		expect((screen.getByLabelText('Display Name') as HTMLInputElement).value).toBe('Bob B');
		expect(screen.queryByRole('button', { name: 'Remove Avatar' })).toBeNull();

		const serverSelect = screen.getByLabelText('Import avatar from server') as HTMLSelectElement;
		expect(Array.from(serverSelect.options, (o) => o.textContent?.trim())).toEqual(['Plex (Bobby)']);
		// Names are not imported: an account without one goes by its media users' names, which follow renames
		expect(screen.queryByRole('button', { name: 'Import Name' })).toBeNull();
		expect(screen.queryByRole('button', { name: 'Import Both' })).toBeNull();
		await fireEvent.click(screen.getByRole('button', { name: 'Import Avatar' }));
		await waitFor(() => {
			expect(patchSpy).toHaveBeenCalledWith('/api/v1/admin/accounts/{id}', {
				params: { path: { id: 'acc-2' } },
				body: { importAvatarFromServerId: 'srv-plex' }
			});
			expect((screen.getByLabelText('Display Name') as HTMLInputElement).value).toBe('Bob B');
			expect(screen.getByText('Avatar imported from Plex and saved.')).toBeTruthy();
		});

		const deleteSpy = vi.spyOn(api, 'DELETE').mockResolvedValueOnce({
			data: { ...imported, avatarUrl: '/api/v1/users/u-bob-plex/avatar', avatarSourceServerId: null, hasCustomAvatar: false },
			response: new Response(null, { status: 200 })
		} as never);
		await fireEvent.click(screen.getByRole('button', { name: 'Remove Avatar' }));
		await waitFor(() => {
			expect(deleteSpy).toHaveBeenCalledWith('/api/v1/admin/accounts/{id}/avatar', { params: { path: { id: 'acc-2' } } });
			expect(screen.queryByRole('button', { name: 'Remove Avatar' })).toBeNull();
		});

		const fetchMock = vi.fn(
			async () => new Response(JSON.stringify(imported), { status: 200, headers: { 'Content-Type': 'application/json' } })
		);
		vi.stubGlobal('fetch', fetchMock);
		const png = new File([new Uint8Array([0x89, 0x50, 0x4e, 0x47])], 'bob.png', { type: 'image/png' });
		await fireEvent.change(screen.getByLabelText('Upload Account Avatar'), { target: { files: [png] } });
		await waitFor(() => expect(screen.getByRole('button', { name: 'Remove Avatar' })).toBeTruthy());
		expect(fetchMock).toHaveBeenCalledWith(
			'/api/v1/admin/accounts/acc-2/avatar',
			expect.objectContaining({ method: 'PUT', headers: { 'Content-Type': 'image/png' }, body: png })
		);
		vi.unstubAllGlobals();

		// Emptying the field clears the account's own name on save
		await fireEvent.input(screen.getByLabelText('Display Name'), { target: { value: '  ' } });
		await fireEvent.click(screen.getByRole('button', { name: 'Save Account Changes' }));
		await waitFor(() =>
			expect(patchSpy).toHaveBeenLastCalledWith('/api/v1/admin/accounts/{id}', {
				params: { path: { id: 'acc-2' } },
				body: { clearDisplayName: true }
			})
		);
		await waitFor(() => expect(screen.queryByRole('heading', { name: 'Manage Account · bob' })).toBeNull());

		// An import saves on its own, so Save with nothing else changed just closes the sheet
		const openBob = async () => {
			await fireEvent.click(screen.getAllByRole('button', { name: 'Manage' })[1]);
			await waitFor(() => expect(screen.getByRole('heading', { name: 'Manage Account · bob' })).toBeTruthy());
		};
		await openBob();
		await fireEvent.click(screen.getByRole('button', { name: 'Import Avatar' }));
		await waitFor(() => expect(screen.getByText('Avatar imported from Plex and saved.')).toBeTruthy());
		const patchesBeforeSave = patchSpy.mock.calls.length;
		await fireEvent.click(screen.getByRole('button', { name: 'Save Account Changes' }));
		await waitFor(() => expect(screen.queryByRole('heading', { name: 'Manage Account · bob' })).toBeNull());
		expect(patchSpy.mock.calls.length).toBe(patchesBeforeSave);
		expect(screen.queryByText(/Make at least one change/)).toBeNull();

		// Without any change at all, Save still asks for one
		await openBob();
		expect(screen.queryByText(/imported from Plex and saved/)).toBeNull();
		await fireEvent.click(screen.getByRole('button', { name: 'Save Account Changes' }));
		expect(screen.getByText(/Make at least one change/)).toBeTruthy();
	});

	describe('deleting an account', () => {
		const confirmation = () => screen.queryByRole('dialog', { name: /^Delete account/ });
		const inConfirmation = (name: string) =>
			Array.from(confirmation()!.querySelectorAll('button')).find((b) => b.textContent?.trim() === name)!;

		async function openConfirmation(username: string) {
			await waitFor(() => expect(screen.getByText(username)).toBeTruthy());
			const menu = await openRowMenu(username);
			await fireEvent.click(within(menu).getByRole('menuitem', { name: 'Delete' }));
			await waitFor(() => expect(confirmation()).toBeTruthy());
		}

		it('asks first and keeps the account when cancelled', async () => {
			const del = vi.spyOn(api, 'DELETE');
			render(AdminPage);
			await openTab('Accounts');

			await openConfirmation('bob');
			expect(confirmation()!.textContent).toContain("Delete account 'bob'?");
			expect(confirmation()!.textContent).not.toContain('SSO');
			await waitFor(() => expect(document.activeElement).toBe(inConfirmation('Cancel')));
			await fireEvent.click(inConfirmation('Cancel'));
			await waitFor(() => expect(confirmation()).toBeNull());
			await waitFor(() =>
				expect(document.activeElement).toBe(screen.getByRole('button', { name: 'More actions for bob' }))
			);

			await openConfirmation('sso-carol');
			expect(confirmation()!.textContent).toContain("Delete account 'sso-carol'?");
			expect(confirmation()!.textContent).toContain('They can sign in with SSO again, as a new account.');
			await fireEvent.keyDown(document.activeElement!, { key: 'Escape' });
			await waitFor(() => expect(confirmation()).toBeNull());

			expect(del).not.toHaveBeenCalled();
			expect(screen.getByText('bob')).toBeTruthy();
			expect(screen.getByText('sso-carol')).toBeTruthy();
		});

		it('deletes only that account, once, when confirmed', async () => {
			let answer!: (value: unknown) => void;
			const del = vi.spyOn(api, 'DELETE').mockReturnValue(new Promise((resolve) => (answer = resolve)) as never);
			render(AdminPage);
			await openTab('Accounts');

			await openConfirmation('bob');
			await fireEvent.click(inConfirmation('Delete'));
			const pending = await waitFor(() => {
				const button = inConfirmation('Deleting…');
				expect(button.disabled).toBe(true);
				return button;
			});

			// Neither another press nor dismissing it does anything while the request is in flight
			pending.disabled = false;
			await fireEvent.click(pending);
			await fireEvent.keyDown(document.activeElement ?? document.body, { key: 'Escape' });
			await new Promise((resolve) => setTimeout(resolve, 50));
			expect(confirmation()).toBeTruthy();

			const [admin, , carol] = makeAccounts();
			showAccounts([admin, carol]);
			answer({ response: new Response(null, { status: 204 }) });
			await waitFor(() => expect(screen.getByText("Deleted account 'bob'.")).toBeTruthy());
			await waitFor(() => expect(screen.getByText('sso-carol')).toBeTruthy());
			await waitFor(() => expect(confirmation()).toBeNull());
			expect(screen.queryByText('bob')).toBeNull();
			expect(del).toHaveBeenCalledTimes(1);
			expect(del).toHaveBeenCalledWith('/api/v1/admin/accounts/{id}', { params: { path: { id: 'acc-2' } } });
		});

		it('says why an account cannot be deleted and can be tried again', async () => {
			const refused = { status: 409, title: 'Conflict', type: 'about:blank', detail: 'Cannot delete the last remaining active admin account' };
			const del = vi.spyOn(api, 'DELETE').mockResolvedValue({ error: refused, response: new Response(null, { status: 409 }) } as never);
			render(AdminPage);
			await openTab('Accounts');

			await openConfirmation('bob');
			await fireEvent.click(inConfirmation('Delete'));
			await waitFor(() => expect(confirmation()!.querySelector('[role="alert"]')?.textContent).toBe(refused.detail));
			await new Promise((resolve) => setTimeout(resolve, 50));
			expect(confirmation()).toBeTruthy();
			expect(inConfirmation('Delete').disabled).toBe(false);
			expect(screen.queryByText(/Deleted account/)).toBeNull();
			expect(screen.getByText('bob')).toBeTruthy();

			await fireEvent.click(inConfirmation('Cancel'));
			await waitFor(() => expect(confirmation()).toBeNull());
			await openConfirmation('bob');
			expect(confirmation()!.querySelector('[role="alert"]')).toBeNull();
			expect(del).toHaveBeenCalledTimes(1);
		});
	});

	it('sets the role of an SSO account and moves provider and role-source details into the Manage sheet', async () => {
		let carol = makeAccounts()[2];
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

		render(AdminPage);
		await openTab('Accounts');
		await waitFor(() => expect(screen.getByText('sso-carol')).toBeTruthy());
		// Trimmed row: secondary badges live in Manage sheet, not on the list row
		expect(screen.queryByText('Role set manually')).toBeNull();
		expect(screen.queryByText('OIDC')).toBeNull();

		async function openCarol(): Promise<HTMLElement> {
			await fireEvent.click(screen.getAllByRole('button', { name: 'Manage' })[2]);
			await waitFor(() => expect(screen.getByRole('heading', { name: 'Manage Account · sso-carol' })).toBeTruthy());
			return screen.getByRole('radiogroup', { name: 'Account role' });
		}
		async function save(body: object) {
			await fireEvent.click(screen.getByRole('button', { name: 'Save Account Changes' }));
			await waitFor(() =>
				expect(patchSpy).toHaveBeenLastCalledWith('/api/v1/admin/accounts/{id}', {
					params: { path: { id: 'acc-3' } },
					body
				})
			);
			await waitFor(() => expect(screen.queryByRole('heading', { name: 'Manage Account · sso-carol' })).toBeNull());
		}

		// Her role comes from her groups. Choosing that same role by hand keeps it whatever the groups say.
		let roleGroup = await openCarol();
		expect(screen.getByText('OIDC')).toBeTruthy();
		expect(screen.getByText('Role from SSO groups')).toBeTruthy();
		expect(within(roleGroup).getByRole('radio', { name: 'SSO groups' }).getAttribute('aria-checked')).toBe('true');
		expect(screen.getByText(/Every SSO sign-in sets the role.*currently USER/)).toBeTruthy();
		await fireEvent.click(within(roleGroup).getByRole('radio', { name: 'User' }));
		expect(screen.getByText(/SSO sign-in leaves this role as it is/)).toBeTruthy();
		await save({ role: 'USER' });
		// Row remains clean; Manage sheet shows the updated manual role badge
		expect(screen.queryByText('Role set manually')).toBeNull();

		roleGroup = await openCarol();
		expect(screen.getByText('Role set manually')).toBeTruthy();
		expect(within(roleGroup).getByRole('radio', { name: 'User' }).getAttribute('aria-checked')).toBe('true');
		await fireEvent.click(within(roleGroup).getByRole('radio', { name: 'SSO groups' }));
		await save({ roleMode: 'AUTO' });

		roleGroup = await openCarol();
		expect(screen.queryByText('Role set manually')).toBeNull();
		expect(screen.getByText('Role from SSO groups')).toBeTruthy();
	});

	it('offers SSO groups only for the role of SSO accounts', async () => {
		render(AdminPage);
		await openTab('Accounts');
		await waitFor(() => expect(screen.getByText('bob')).toBeTruthy());
		await fireEvent.click(screen.getAllByRole('button', { name: 'Manage' })[1]);
		await waitFor(() => expect(screen.getByRole('heading', { name: 'Manage Account · bob' })).toBeTruthy());

		const roleGroup = screen.getByRole('radiogroup', { name: 'Account role' });
		expect(within(roleGroup).getAllByRole('radio').map((radio) => radio.textContent?.trim())).toEqual(['User', 'Admin']);
	});

	describe('section navigation and URL synchronization', () => {
		it('initializes from URL hash or query param, updates hash on switch, and supports Arrow keys', async () => {
			window.history.replaceState(null, '', '/admin?section=guardrails');
			render(AdminPage);
			await waitFor(() => expect(screen.getByRole('heading', { name: 'Stream Guardrails' })).toBeTruthy());
			expect(screen.getByRole('tab', { name: 'Guardrails' }).getAttribute('aria-selected')).toBe('true');

			// ArrowRight moves to Webhooks and updates hash
			await fireEvent.keyDown(screen.getByRole('tab', { name: 'Guardrails' }), { key: 'ArrowRight' });
			await waitFor(() => {
				expect(screen.getByRole('tab', { name: 'Webhooks' }).getAttribute('aria-selected')).toBe('true');
				expect(window.location.hash).toBe('#webhooks');
			});

			// hashchange event syncs active section
			window.history.replaceState(null, '', '/admin#api-keys');
			await fireEvent(window, new HashChangeEvent('hashchange'));
			await waitFor(() => {
				expect(screen.getByRole('tab', { name: 'API Keys' }).getAttribute('aria-selected')).toBe('true');
				expect(screen.getByRole('heading', { name: 'API Keys' })).toBeTruthy();
			});
		});

		it('keeps WebhooksPanel mounted across tab switches without refetching or flashing its loader', async () => {
			const getSpy = vi.mocked(api.GET);
			const webhookCalls = () =>
				getSpy.mock.calls.filter((call) => (call as unknown[])[0] === '/api/v1/admin/webhooks').length;

			render(AdminPage);
			await waitFor(() => expect(screen.getByRole('heading', { name: 'Media Servers & Readiness' })).toBeTruthy());
			expect(webhookCalls()).toBe(0);

			await openTab('Webhooks');
			await waitFor(() => expect(screen.getByText('No webhooks yet')).toBeTruthy());
			expect(webhookCalls()).toBe(1);

			await openTab('Servers');
			expect(screen.getByRole('heading', { name: 'Media Servers & Readiness' })).toBeTruthy();

			await openTab('Webhooks');
			expect(screen.queryByText('Loading outbound webhooks…')).toBeNull();
			expect(screen.getByText('No webhooks yet')).toBeTruthy();
			expect(webhookCalls()).toBe(1);
		});

		it('keeps existing accounts rendered without flashing Loading accounts during post-mutation reloads', async () => {
			let resolveReloadAccounts!: (value: unknown) => void;
			let accountGets = 0;
			const baseImpl = vi.mocked(api.GET).getMockImplementation() as (
				url: string,
				opts?: unknown
			) => Promise<unknown>;
			vi.mocked(api.GET).mockImplementation(((url: string, opts?: unknown) => {
				if (url === '/api/v1/admin/accounts') {
					accountGets++;
					if (accountGets >= 2) {
						return new Promise((resolve) => {
							resolveReloadAccounts = resolve;
						});
					}
				}
				return baseImpl(url, opts);
			}) as never);
			vi.spyOn(api, 'PUT').mockResolvedValueOnce({
				data: makeAccounts()[1],
				response: new Response(null, { status: 200 })
			} as never);

			render(AdminPage);
			await openTab('Accounts');
			await waitFor(() => expect(screen.getByText('bob')).toBeTruthy());

			const menu = await openRowMenu('bob');
			await fireEvent.click(within(menu).getByRole('menuitem', { name: 'Link Users' }));
			const dialog = await waitFor(() => screen.getByRole('dialog'));
			await fireEvent.click(within(dialog).getByRole('button', { name: 'Save Linked Users' }));

			await waitFor(() => expect(accountGets).toBe(2));
			expect(screen.queryByText('Loading accounts…')).toBeNull();
			expect(screen.getByText('bob')).toBeTruthy();

			resolveReloadAccounts({
				data: {
					accounts: makeAccounts(),
					emailLinkingEnabled: false
				},
				response: new Response(null, { status: 200 })
			});
			await waitFor(() => expect(screen.getByText('bob')).toBeTruthy());
		});

		it('shows Loading API keys instead of flashing No API keys yet on initial direct navigation', async () => {
			let resolveKeys!: (value: unknown) => void;
			const baseImpl = vi.mocked(api.GET).getMockImplementation() as (
				url: string,
				opts?: unknown
			) => Promise<unknown>;
			vi.mocked(api.GET).mockImplementation(((url: string, opts?: unknown) => {
				if (url === '/api/v1/admin/api-keys') {
					return new Promise((resolve) => {
						resolveKeys = resolve;
					});
				}
				return baseImpl(url, opts);
			}) as never);

			window.history.replaceState(null, '', '/admin#api-keys');
			render(AdminPage);

			expect(screen.getByText('Loading API keys…')).toBeTruthy();
			expect(screen.queryByText('No API keys yet')).toBeNull();

			resolveKeys({ data: { apiKeys: [] }, response: new Response(null, { status: 200 }) });
			await waitFor(() => expect(screen.getByText('No API keys yet')).toBeTruthy());
		});
	});

	describe('Tautulli import size limit', () => {
		const importSection = () =>
			screen.getByRole('heading', { name: 'Data Import (Tautulli)' }).closest('section') as HTMLElement;

		/** A File whose reported size is [size] without allocating it. */
		const sizedFile = (size: number) => {
			const file = new File([new Uint8Array(8)], 'tautulli.db');
			Object.defineProperty(file, 'size', { value: size });
			return file;
		};

		const chooseFile = async (file: File) => {
			const input = importSection().querySelector('input[type="file"]') as HTMLInputElement;
			Object.defineProperty(input, 'files', { value: [file], configurable: true });
			await fireEvent.change(input);
		};

		const importButtons = () => [
			screen.getByRole('button', { name: /Dry Run Preview/ }) as HTMLButtonElement,
			screen.getByRole('button', { name: /Run Import/ }) as HTMLButtonElement
		];

		afterEach(() => {
			vi.unstubAllGlobals();
		});

		it('states the 1 GiB limit and refuses oversized, empty, or unsupported files without uploading', async () => {
			const fetchMock = vi.fn();
			vi.stubGlobal('fetch', fetchMock);
			render(AdminPage);
			await openTab('Import');
			await waitFor(() => expect(screen.getByRole('heading', { name: 'Data Import (Tautulli)' })).toBeTruthy());
			expect(importSection().textContent).toContain('max 1 GiB');

			await chooseFile(sizedFile(1200 * 1024 * 1024));

			const alert = await waitFor(() => within(importSection()).getByRole('alert'));
			expect(alert.textContent).toContain('1200.0 MiB');
			expect(alert.textContent).toContain('1 GiB');
			expect(alert.textContent).toContain('VACUUM');
			for (const button of importButtons()) {
				expect(button.disabled).toBe(true);
			}
			expect(fetchMock).not.toHaveBeenCalledWith(expect.stringContaining('/imports/tautulli'), expect.anything());

			await chooseFile(new File(['hello'], 'notes.txt'));
			const extAlert = await waitFor(() => within(importSection()).getByRole('alert'));
			expect(extAlert.textContent).toContain('Unsupported file type');

			await chooseFile(sizedFile(1024));
			await waitFor(() => expect(within(importSection()).queryByRole('alert')).toBeNull());
			for (const button of importButtons()) {
				expect(button.disabled).toBe(false);
			}
		});

		it('stages once for Dry Run Preview, reuses staged uploadId on Run Import, and exposes Large database tips', async () => {
			vi.stubGlobal('CompressionStream', undefined);
			let uploadCreates = 0;
			let chunkPuts = 0;
			let runCalls: Array<{ uploadId: string; dryRun: boolean }> = [];

			const mockReport = (dryRun: boolean) => ({
				dryRun,
				serverId: 'srv-1',
				usersDiscovered: 2,
				usersUpserted: dryRun ? 0 : 2,
				historyRowsRead: 10,
				historyImported: 10,
				historySkippedDuplicate: 0,
				malformedRows: 0,
				warnings: []
			});

			vi.stubGlobal(
				'fetch',
				vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
					const url = typeof input === 'string' ? input : input.toString();
					if (url === '/api/v1/admin/imports/tautulli/uploads' && init?.method === 'POST') {
						uploadCreates += 1;
						return new Response(
							JSON.stringify({
								uploadId: `up-${uploadCreates}`,
								maxChunkBytes: 8 * 1024 * 1024,
								maxUncompressedBytes: 1024 * 1024 * 1024,
								expiresAtMs: 999999
							}),
							{ status: 201 }
						);
					}
					if (url.includes('/chunks/') && init?.method === 'PUT') {
						chunkPuts += 1;
						return new Response(
							JSON.stringify({ uploadId: `up-${uploadCreates}`, chunkIndex: 0, receivedBytes: 1024 }),
							{ status: 200 }
						);
					}
					if (url.endsWith('/finalize') && init?.method === 'POST') {
						return new Response(
							JSON.stringify({ uploadId: `up-${uploadCreates}`, ready: true, uncompressedBytes: 1024 }),
							{ status: 200 }
						);
					}
					if (url.endsWith('/run') && init?.method === 'POST') {
						const uploadId = url.split('/')[7];
						const body = JSON.parse(String(init.body)) as { dryRun: boolean };
						runCalls.push({ uploadId, dryRun: body.dryRun });
						return new Response(
							JSON.stringify({
								jobId: `job-${runCalls.length}`,
								uploadId,
								dryRun: body.dryRun,
								status: 'RUNNING',
								progress: {
									phase: 'OPENING',
									rowsRead: 0,
									historyImported: 0,
									historySkippedDuplicate: 0,
									malformedRows: 0
								},
								startedAtMs: 100
							}),
							{ status: 202 }
						);
					}
					if (url.startsWith('/api/v1/admin/imports/tautulli/jobs/')) {
						const jobNum = Number(url.split('-').pop());
						const dryRun = runCalls[jobNum - 1]?.dryRun ?? false;
						return new Response(
							JSON.stringify({
								jobId: `job-${jobNum}`,
								uploadId: `up-${uploadCreates}`,
								dryRun,
								status: 'COMPLETED',
								progress: {
									phase: 'DONE',
									rowsRead: 10,
									historyImported: 10,
									historySkippedDuplicate: 0,
									malformedRows: 0
								},
								report: mockReport(dryRun),
								startedAtMs: 100,
								finishedAtMs: 120
							}),
							{ status: 200 }
						);
					}
					if (init?.method === 'DELETE') {
						return new Response(null, { status: 204 });
					}
					return new Response(JSON.stringify({}), { status: 200 });
				})
			);

			render(AdminPage);
			await openTab('Import');
			await waitFor(() => expect(screen.getByRole('heading', { name: 'Data Import (Tautulli)' })).toBeTruthy());

			// Large database tips collapsible helper + copy buttons
			const tipsToggle = within(importSection()).getByRole('button', { name: 'Large database tips' });
			const tipsPanel = document.getElementById('import-large-db-tips')!;
			expect(tipsToggle.getAttribute('aria-expanded')).toBe('false');
			expect(tipsPanel.getAttribute('data-open')).toBe('false');
			await fireEvent.click(tipsToggle);
			expect(tipsToggle.getAttribute('aria-expanded')).toBe('true');
			expect(tipsPanel.getAttribute('data-open')).toBe('true');
			expect(importSection().textContent).toContain('tautulli-slim.db');
			expect(importSection().textContent).toContain('miru import tautulli --file /path/to/tautulli.db');

			const writeText = vi.fn().mockResolvedValue(undefined);
			Object.defineProperty(navigator, 'clipboard', { configurable: true, value: { writeText } });
			await fireEvent.click(within(importSection()).getByRole('button', { name: /Copy SQLite command/ }));
			expect(writeText).toHaveBeenCalledWith(expect.stringContaining('session_history_metadata'));
			await fireEvent.click(within(importSection()).getByRole('button', { name: /Copy CLI command/ }));
			expect(writeText).toHaveBeenCalledWith('miru import tautulli --file /path/to/tautulli.db');
			await fireEvent.click(tipsToggle);
			expect(tipsToggle.getAttribute('aria-expanded')).toBe('false');
			expect(tipsPanel.getAttribute('data-open')).toBe('false');

			await chooseFile(sizedFile(1024));
			await fireEvent.click(importButtons()[0]);
			await waitFor(() => expect(importSection().textContent).toContain('Dry-run preview'));
			expect(uploadCreates).toBe(1);
			expect(chunkPuts).toBe(1);
			expect(importSection().textContent).toContain('Staged on server');

			// Run Import reuses staged uploadId without re-uploading!
			await fireEvent.click(importButtons()[1]);
			await waitFor(() => expect(importSection().textContent).toContain('Import complete'));
			expect(uploadCreates).toBe(1);
			expect(chunkPuts).toBe(1);
			expect(runCalls).toEqual([
				{ uploadId: 'up-1', dryRun: true },
				{ uploadId: 'up-1', dryRun: false }
			]);
			// After non-dry-run completion, staged flag is cleared so a re-run uploads fresh
			expect(importSection().textContent).not.toContain('Staged on server');
		});

		it('allows cancelling an in-progress chunked upload and cleans up the server staged upload', async () => {
			vi.stubGlobal('CompressionStream', undefined);
			let deleteCalledFor: string | null = null;
			let releaseChunkPut!: () => void;
			const chunkPutStarted = new Promise<void>((resolve) => {
				// resolved inside fetch mock when PUT /chunks/0 begins
				vi.stubGlobal(
					'fetch',
					vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
						const url = typeof input === 'string' ? input : input.toString();
						if (url.endsWith('/uploads') && init?.method === 'POST') {
							return new Response(
								JSON.stringify({
									uploadId: 'up-cancel',
									maxChunkBytes: 8 * 1024 * 1024,
									maxUncompressedBytes: 1024 * 1024 * 1024,
									expiresAtMs: 999999
								}),
								{ status: 201 }
							);
						}
						if (url.includes('/chunks/0') && init?.method === 'PUT') {
							resolve();
							await new Promise<void>((res, rej) => {
								releaseChunkPut = res;
								init.signal?.addEventListener('abort', () => {
									rej(new DOMException('Aborted', 'AbortError'));
								});
							});
							return new Response(
								JSON.stringify({ uploadId: 'up-cancel', chunkIndex: 0, receivedBytes: 1024 }),
								{ status: 200 }
							);
						}
						if (url.endsWith('/uploads/up-cancel') && init?.method === 'DELETE') {
							deleteCalledFor = 'up-cancel';
							return new Response(null, { status: 204 });
						}
						return new Response(JSON.stringify({}), { status: 200 });
					})
				);
			});

			render(AdminPage);
			await openTab('Import');
			await waitFor(() => expect(screen.getByRole('heading', { name: 'Data Import (Tautulli)' })).toBeTruthy());
			await chooseFile(sizedFile(1024));
			await fireEvent.click(importButtons()[0]);

			await chunkPutStarted;
			const cancelBtn = await waitFor(() => within(importSection()).getByRole('button', { name: /Cancel/ }));
			expect(within(importSection()).getByRole('progressbar')).toBeTruthy();
			await fireEvent.click(cancelBtn);

			await waitFor(() => expect(deleteCalledFor).toBe('up-cancel'));
			await waitFor(() => expect(importButtons()[0].disabled).toBe(false));
			expect(within(importSection()).queryByRole('alert')).toBeNull();
			releaseChunkPut?.();
		});

		it("shows the server's 413 explanation, and explains an upload the connection dropped", async () => {
			vi.stubGlobal('CompressionStream', undefined);
			const detail =
				'The Tautulli database upload exceeds the maximum upload size of 1024 MiB.';
			vi.stubGlobal(
				'fetch',
				vi.fn(
					async () =>
						new Response(JSON.stringify({ title: 'Payload Too Large', status: 413, detail }), {
							status: 413,
							headers: { 'Content-Type': 'application/problem+json' }
						})
				)
			);
			render(AdminPage);
			await openTab('Import');
			await waitFor(() => expect(screen.getByRole('heading', { name: 'Data Import (Tautulli)' })).toBeTruthy());
			await chooseFile(sizedFile(1024));
			await fireEvent.click(importButtons()[0]);
			await waitFor(() => expect(within(importSection()).getByRole('alert').textContent).toContain(detail));

			vi.stubGlobal(
				'fetch',
				vi.fn(async () => {
					throw new TypeError('Failed to fetch');
				})
			);
			await fireEvent.click(importButtons()[1]);
			await waitFor(() =>
				expect(within(importSection()).getByRole('alert').textContent).toContain('Upload failed before Miru responded')
			);
		});
	});
});

describe('Admin console Jellyfin Quick Connect wizard', () => {
	function setupJellyfinMocks(options: {
		jellyfinStatus: JellyfinConnectionStatus;
		adminServers?: AdminServerStatusDto[];
	}) {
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
		serversStore.reset();
		// The Jellyfin wizard must never open a tab by itself; a spy lets tests check that, and keeps a real one from opening
		if (!vi.isMockFunction(window.open)) vi.spyOn(window, 'open').mockReturnValue(null);
		let currentJellyfinStatus = options.jellyfinStatus;
		let currentAdminServers =
			options.adminServers ?? [
				{
					id: null,
					name: options.jellyfinStatus.serverName ?? 'Jellyfin',
					serverType: 'jellyfin',
					configured: options.jellyfinStatus.configured,
					credentialSource: options.jellyfinStatus.credentialSource,
					machineId: options.jellyfinStatus.machineId ?? null,
					baseUrl: options.jellyfinStatus.baseUrl ?? null,
					reachable: options.jellyfinStatus.reachable,
					websocketEnabled: true,
					websocketState: options.jellyfinStatus.configured ? 'CONNECTED' : 'DISCONNECTED',
					statusMessage: options.jellyfinStatus.statusMessage ?? null,
					canDisconnect: options.jellyfinStatus.configured && options.jellyfinStatus.credentialSource !== 'ENV_OVERRIDE',
					canRemove: false
				}
			];

		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/admin/accounts') {
				return { data: { accounts: makeAccounts(), emailLinkingEnabled: false }, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/admin/api-keys') return { data: { apiKeys: [] }, response: new Response(null, { status: 200 }) };
			if (url === '/api/v1/users') return { data: { users: [] }, response: new Response(null, { status: 200 }) };
			if (url === '/healthz') return { data: { status: 'ok', service: 'miru', version: '1.2.3' }, response: new Response(null, { status: 200 }) };
			if (url === '/readyz') return { data: { status: 'ready', checks: {} }, response: new Response(null, { status: 200 }) };
			if (url === '/api/v1/admin/system/update') {
				return { data: { currentVersion: '1.6.0', updateAvailable: false }, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/admin/plex/status') {
				return {
					data: { configured: false, credentialSource: 'NOT_CONFIGURED', encryptionKeyConfigured: currentJellyfinStatus.encryptionKeyConfigured, reachable: false },
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/admin/jellyfin/status') {
				return { data: currentJellyfinStatus, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/admin/servers') {
				return { data: { servers: currentAdminServers }, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/servers') {
				return {
					data: {
						servers: currentJellyfinStatus.configured
							? [
									{
										id: 'srv-jf-1',
										name: currentJellyfinStatus.serverName ?? 'Studio Jellyfin',
										serverType: 'jellyfin',
										configured: true,
										reachable: true,
										websocketEnabled: true,
										websocketState: 'CONNECTED'
									}
								]
							: []
					},
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/streams') return { data: { streams: [] }, response: new Response(null, { status: 200 }) };
			if (url === '/api/v1/admin/guardrails') return { data: { rules: makeRules() }, response: new Response(null, { status: 200 }) };
			if (url === '/api/v1/admin/guardrails/audit') {
				return { data: { items: [], totalCount: 0, limit: 20, offset: 0 }, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/admin/webhooks') {
				return { data: { targets: [], encryptionKeyConfigured: true }, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/admin/webhooks/deliveries') {
				return { data: { items: [], totalCount: 0, limit: 20, offset: 0 }, response: new Response(null, { status: 200 }) };
			}
			return { data: {}, response: new Response(null, { status: 200 }) };
		}) as never);

		return {
			setConnected(status: JellyfinConnectionStatus) {
				currentJellyfinStatus = status;
				currentAdminServers = [
					{
						id: 'srv-jf-1',
						name: status.serverName ?? 'Studio Jellyfin',
						serverType: 'jellyfin',
						configured: true,
						credentialSource: status.credentialSource,
						machineId: status.machineId ?? 'jf-1',
						baseUrl: status.baseUrl ?? 'http://jf.local:8096',
						reachable: status.reachable,
						websocketEnabled: true,
						websocketState: 'CONNECTED',
						statusMessage: status.statusMessage ?? null,
						canDisconnect: status.configured && status.credentialSource !== 'ENV_OVERRIDE',
						canRemove: false
					}
				];
			}
		};
	}

	afterEach(() => {
		vi.useRealTimers();
		vi.restoreAllMocks();
		cleanup();
		authStore.principal = null;
		serversStore.reset();
		window.history.replaceState(null, '', '/admin');
	});

	it('disables Connect Jellyfin button when MIRU_ENCRYPTION_KEY is missing and hides flow for ENV_OVERRIDE', async () => {
		setupJellyfinMocks({
			jellyfinStatus: {
				configured: false,
				credentialSource: 'NOT_CONFIGURED',
				encryptionKeyConfigured: false,
				reachable: false
			}
		});
		render(AdminPage);

		await waitFor(() => {
			expect(screen.getByText('MIRU_ENCRYPTION_KEY is not configured')).toBeTruthy();
		});
		const connectBtn = screen.getByRole('button', { name: 'Connect Jellyfin' }) as HTMLButtonElement;
		expect(connectBtn.disabled).toBe(true);

		cleanup();

		setupJellyfinMocks({
			jellyfinStatus: {
				configured: true,
				credentialSource: 'ENV_OVERRIDE',
				encryptionKeyConfigured: true,
				serverName: 'Env Jellyfin',
				baseUrl: 'http://env-jf.local:8096',
				reachable: true
			}
		});
		render(AdminPage);

		await waitFor(() => {
			expect(screen.getByText('Environment override active (JELLYFIN_URL / JELLYFIN_API_KEY)')).toBeTruthy();
		});
		expect(screen.queryByRole('button', { name: /Connect Jellyfin|Reconnect Jellyfin/ })).toBeNull();
		expect(screen.getByText('Env managed')).toBeTruthy();
	});

	it('shows error states for Quick Connect disabled, non-admin rejection, and expired code, then completes happy path and refreshes stores', async () => {
		const harness = setupJellyfinMocks({
			jellyfinStatus: {
				configured: false,
				credentialSource: 'NOT_CONFIGURED',
				encryptionKeyConfigured: true,
				reachable: false
			}
		});

		const postSpy = vi.spyOn(api, 'POST').mockImplementation((async (url: string) => {
			if (url === '/api/v1/admin/jellyfin/quick-connect') {
				return {
					error: {
						type: 'about:blank',
						title: 'Conflict',
						status: 409,
						detail: 'Quick Connect is disabled on this Jellyfin server. Enable it in Jellyfin Dashboard -> General -> Enable Quick Connect.'
					},
					response: new Response(null, { status: 409 })
				};
			}
			return { data: {}, response: new Response(null, { status: 200 }) };
		}) as never);

		render(AdminPage);

		await waitFor(() => expect(screen.getByRole('button', { name: 'Connect Jellyfin' })).toBeTruthy());
		await fireEvent.click(screen.getByRole('button', { name: 'Connect Jellyfin' }));

		await waitFor(() => expect(screen.getByRole('heading', { name: 'Connect Jellyfin Server' })).toBeTruthy());
		const urlInput = screen.getByLabelText(/Jellyfin Server URL/i) as HTMLInputElement;
		await fireEvent.input(urlInput, { target: { value: 'http://jf.local:8096' } });
		await fireEvent.click(screen.getByRole('button', { name: 'Connect' }));

		// Quick Connect disabled error shown inline
		await waitFor(() => {
			expect(screen.getByRole('alert').textContent).toContain('Jellyfin Dashboard -> General -> Enable Quick Connect');
		});

		// Next attempt succeeds, then poll returns NOT_ADMIN
		postSpy.mockResolvedValueOnce({
			data: {
				attemptId: 'att-1',
				code: '918273',
				serverName: 'Studio Jellyfin',
				serverVersion: '10.10.3',
				expiresAtMs: Date.now() + 600_000
			},
			response: new Response(null, { status: 200 })
		} as never);

		const originalGet = vi.mocked(api.GET).getMockImplementation()!;
		let pollStatus: 'NOT_ADMIN' | 'EXPIRED' | 'AUTHORIZED' = 'NOT_ADMIN';
		vi.mocked(api.GET).mockImplementation((async (url: string, ...rest: unknown[]) => {
			if (url === '/api/v1/admin/jellyfin/quick-connect/{attemptId}') {
				if (pollStatus === 'NOT_ADMIN') {
					return {
						data: {
							attemptId: 'att-1',
							status: 'NOT_ADMIN',
							expiresAtMs: Date.now() + 500_000,
							message: 'Quick Connect must be approved by a Jellyfin administrator account.'
						},
						response: new Response(null, { status: 200 })
					};
				}
				if (pollStatus === 'EXPIRED') {
					return {
						data: {
							attemptId: 'att-2',
							status: 'EXPIRED',
							expiresAtMs: Date.now() - 1000,
							message: 'Quick Connect code expired. Start again to generate a new code.'
						},
						response: new Response(null, { status: 200 })
					};
				}
				harness.setConnected({
					configured: true,
					credentialSource: 'STORED_ENCRYPTED',
					encryptionKeyConfigured: true,
					serverName: 'Studio Jellyfin',
					machineId: 'jf-1',
					baseUrl: 'http://jf.local:8096',
					version: '10.10.3',
					reachable: true
				});
				return {
					data: {
						attemptId: 'att-3',
						status: 'AUTHORIZED',
						expiresAtMs: Date.now() + 500_000,
						serverName: 'Studio Jellyfin',
						serverVersion: '10.10.3',
						machineId: 'jf-1',
						baseUrl: 'http://jf.local:8096',
						hotReloaded: true,
						envOverrideActive: false,
						credentialSource: 'STORED_ENCRYPTED'
					},
					response: new Response(null, { status: 200 })
				};
			}
			return (originalGet as (...args: unknown[]) => unknown)(url, ...rest);
		}) as never);

		await fireEvent.click(screen.getByRole('button', { name: 'Connect' }));
		await waitFor(() => {
			expect(screen.getByTestId('jellyfin-qc-code').textContent?.trim()).toBe('918273');
			expect(screen.getByText(/open your profile/i)).toBeTruthy();
		});

		// Wait for automatic poll (1.5s) -> NOT_ADMIN error state
		await waitFor(
			() => {
				expect(screen.getByText('Jellyfin Authorization Failed')).toBeTruthy();
				expect(screen.getByRole('alert').textContent).toContain('administrator');
			},
			{ timeout: 3_000 }
		);

		// Try again -> EXPIRED state
		await fireEvent.click(screen.getByRole('button', { name: 'Try Again' }));
		pollStatus = 'EXPIRED';
		postSpy.mockResolvedValueOnce({
			data: {
				attemptId: 'att-2',
				code: '555666',
				serverName: 'Studio Jellyfin',
				serverVersion: '10.10.3',
				expiresAtMs: Date.now() + 600_000
			},
			response: new Response(null, { status: 200 })
		} as never);
		await fireEvent.click(screen.getByRole('button', { name: 'Connect' }));
		await waitFor(() => expect(screen.getByTestId('jellyfin-qc-code').textContent?.trim()).toBe('555666'));
		await waitFor(
			() => {
				expect(screen.getByText('Quick Connect Code Expired')).toBeTruthy();
			},
			{ timeout: 3_000 }
		);

		// Retry -> AUTHORIZED state -> Done & serversStore refreshed
		pollStatus = 'AUTHORIZED';
		postSpy.mockResolvedValueOnce({
			data: {
				attemptId: 'att-3',
				code: '777888',
				serverName: 'Studio Jellyfin',
				serverVersion: '10.10.3',
				expiresAtMs: Date.now() + 600_000
			},
			response: new Response(null, { status: 200 })
		} as never);
		await fireEvent.click(screen.getByRole('button', { name: 'Try Again' }));
		await waitFor(() => expect(screen.getByTestId('jellyfin-qc-code').textContent?.trim()).toBe('777888'));
		await waitFor(
			() => {
				expect(screen.getByText('Studio Jellyfin Connected')).toBeTruthy();
				expect(screen.getByText(/Miru hot-reloaded the live Jellyfin pipeline/)).toBeTruthy();
			},
			{ timeout: 3_000 }
		);

		expect(serversStore.servers.some((s) => s.serverType === 'jellyfin' && s.configured)).toBe(true);
		await fireEvent.click(screen.getByRole('button', { name: 'Done' }));
		await waitFor(() => expect(screen.getByRole('button', { name: 'Reconnect Jellyfin' })).toBeTruthy());
	});

	describe('copying the code and opening Jellyfin', () => {
		const originalClipboard = Object.getOwnPropertyDescriptor(navigator, 'clipboard');
		let writeText: ReturnType<typeof vi.fn>;

		beforeEach(() => {
			// Exercise the writeText path; the ClipboardItem path is covered in clipboard.test.ts
			vi.stubGlobal('ClipboardItem', undefined);
			writeText = vi.fn().mockResolvedValue(undefined);
			Object.defineProperty(navigator, 'clipboard', { configurable: true, value: { writeText } });
		});

		afterEach(() => {
			vi.unstubAllGlobals();
			if (originalClipboard) Object.defineProperty(navigator, 'clipboard', originalClipboard);
			else delete (navigator as { clipboard?: Clipboard }).clipboard;
		});

		async function startWaiting(code = '918273') {
			setupJellyfinMocks({
				jellyfinStatus: {
					configured: false,
					credentialSource: 'NOT_CONFIGURED',
					encryptionKeyConfigured: true,
					reachable: false
				}
			});
			vi.spyOn(api, 'POST').mockResolvedValue({
				data: {
					attemptId: 'att-1',
					code,
					serverName: 'Studio Jellyfin',
					serverVersion: '10.11.11',
					expiresAtMs: Date.now() + 600_000
				},
				response: new Response(null, { status: 200 })
			} as never);
			const originalGet = vi.mocked(api.GET).getMockImplementation()!;
			vi.mocked(api.GET).mockImplementation((async (url: string, ...rest: unknown[]) => {
				if (url === '/api/v1/admin/jellyfin/quick-connect/{attemptId}') {
					return {
						data: { attemptId: 'att-1', status: 'PENDING', expiresAtMs: Date.now() + 500_000 },
						response: new Response(null, { status: 200 })
					};
				}
				return (originalGet as (...args: unknown[]) => unknown)(url, ...rest);
			}) as never);

			render(AdminPage);
			await waitFor(() => expect(screen.getByRole('button', { name: 'Connect Jellyfin' })).toBeTruthy());
			await fireEvent.click(screen.getByRole('button', { name: 'Connect Jellyfin' }));
			const urlInput = await waitFor(() => screen.getByLabelText(/Jellyfin Server URL/i) as HTMLInputElement);
			await fireEvent.input(urlInput, { target: { value: 'http://jf.local:8096/' } });
			await fireEvent.click(screen.getByRole('button', { name: 'Connect' }));
			await waitFor(() => expect(screen.getByTestId('jellyfin-qc-code').textContent?.trim()).toBe(code));
		}

		const quickConnectUrl = 'http://jf.local:8096/web/#/quickconnect?code=918273';

		it('copies the code and offers a link to Quick Connect with the code filled in, without opening it', async () => {
			await startWaiting();

			await waitFor(() => expect(writeText).toHaveBeenCalledWith('918273'));
			await waitFor(() => expect(screen.getByRole('button', { name: /Code Copied/ })).toBeTruthy());

			const link = screen.getByRole('link', { name: /Open Jellyfin Quick Connect/ });
			expect(link.getAttribute('href')).toBe(quickConnectUrl);
			expect(link.getAttribute('target')).toBe('_blank');
			expect(link.getAttribute('rel')).toBe('noopener noreferrer');

			// Nothing opens by itself, however long the admin waits
			await new Promise((resolve) => setTimeout(resolve, 2_500));
			expect(window.open).not.toHaveBeenCalled();
		});

		it('still shows the code and the link when the clipboard is refused', async () => {
			writeText.mockRejectedValue(new DOMException('Not allowed', 'NotAllowedError'));

			await startWaiting();

			await waitFor(() => expect(writeText).toHaveBeenCalled());
			expect(screen.getByRole('button', { name: /Copy Code/ })).toBeTruthy();
			expect(screen.queryByRole('button', { name: /Code Copied/ })).toBeNull();
			expect(screen.getByRole('link', { name: /Open Jellyfin Quick Connect/ }).getAttribute('href')).toBe(quickConnectUrl);
		});

		it('uses externalUrl over baseUrl for Quick Connect link and request payload when entered, falling back to baseUrl', async () => {
			setupJellyfinMocks({
				jellyfinStatus: {
					configured: false,
					credentialSource: 'NOT_CONFIGURED',
					encryptionKeyConfigured: true,
					reachable: false
				}
			});
			const postSpy = vi.spyOn(api, 'POST').mockResolvedValue({
				data: {
					attemptId: 'att-ext',
					code: '246810',
					serverName: 'Studio Jellyfin',
					serverVersion: '10.11.11',
					expiresAtMs: Date.now() + 600_000
				},
				response: new Response(null, { status: 200 })
			} as never);
			const originalGet = vi.mocked(api.GET).getMockImplementation()!;
			vi.mocked(api.GET).mockImplementation((async (url: string, ...rest: unknown[]) => {
				if (url === '/api/v1/admin/jellyfin/quick-connect/{attemptId}') {
					return {
						data: { attemptId: 'att-ext', status: 'PENDING', expiresAtMs: Date.now() + 500_000 },
						response: new Response(null, { status: 200 })
					};
				}
				return (originalGet as (...args: unknown[]) => unknown)(url, ...rest);
			}) as never);

			render(AdminPage);
			await waitFor(() => expect(screen.getByRole('button', { name: 'Connect Jellyfin' })).toBeTruthy());
			await fireEvent.click(screen.getByRole('button', { name: 'Connect Jellyfin' }));

			const urlInput = await waitFor(() => screen.getByLabelText(/Jellyfin Server URL/i) as HTMLInputElement);
			const extInput = screen.getByLabelText(/External URL/i) as HTMLInputElement;
			await fireEvent.input(urlInput, { target: { value: 'http://jellyfin.internal:8096' } });
			await fireEvent.input(extInput, { target: { value: 'https://media.example.com/jellyfin/' } });
			await fireEvent.click(screen.getByRole('button', { name: 'Connect' }));

			await waitFor(() => expect(screen.getByTestId('jellyfin-qc-code').textContent?.trim()).toBe('246810'));
			expect(postSpy).toHaveBeenCalledWith('/api/v1/admin/jellyfin/quick-connect', {
				body: {
					baseUrl: 'http://jellyfin.internal:8096',
					externalUrl: 'https://media.example.com/jellyfin/'
				}
			});

			const link = screen.getByRole('link', { name: /Open Jellyfin Quick Connect/ });
			expect(link.getAttribute('href')).toBe(
				'https://media.example.com/jellyfin/web/#/quickconnect?code=246810'
			);
			expect(screen.getByText('https://media.example.com/jellyfin/')).toBeTruthy();
			expect(window.open).not.toHaveBeenCalled();
		});
	});
});

describe('Admin console Server Disconnect & Remove flows', () => {
	afterEach(() => {
		vi.restoreAllMocks();
		cleanup();
		authStore.principal = null;
		serversStore.reset();
		window.history.replaceState(null, '', '/admin');
	});

	function setupMultiServerAdminMocks(initialServers: AdminServerStatusDto[]) {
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
		serversStore.reset();

		let serversState = [...initialServers];

		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/admin/accounts') {
				return { data: { accounts: makeAccounts(), emailLinkingEnabled: false }, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/admin/api-keys') return { data: { apiKeys: [] }, response: new Response(null, { status: 200 }) };
			if (url === '/api/v1/users') return { data: { users: [] }, response: new Response(null, { status: 200 }) };
			if (url === '/healthz') return { data: { status: 'ok', service: 'miru', version: '1.2.3' }, response: new Response(null, { status: 200 }) };
			if (url === '/readyz') return { data: { status: 'ready', checks: {} }, response: new Response(null, { status: 200 }) };
			if (url === '/api/v1/admin/system/update') {
				return { data: { currentVersion: '1.6.0', updateAvailable: false }, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/admin/plex/status') {
				return {
					data: { configured: true, credentialSource: 'ENV_OVERRIDE', encryptionKeyConfigured: true, reachable: true },
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/admin/jellyfin/status') {
				const jf = serversState.find((s) => s.serverType === 'jellyfin');
				return {
					data: {
						configured: jf?.configured ?? false,
						credentialSource: jf?.credentialSource ?? 'NOT_CONFIGURED',
						encryptionKeyConfigured: true,
						reachable: jf?.reachable ?? false
					},
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/admin/servers') return { data: { servers: serversState }, response: new Response(null, { status: 200 }) };
			if (url === '/api/v1/servers') {
				return {
					data: {
						servers: serversState
							.filter((s) => s.id)
							.map((s) => ({
								id: s.id!,
								name: s.name,
								serverType: s.serverType,
								configured: s.configured,
								reachable: s.reachable,
								websocketEnabled: s.websocketEnabled,
								websocketState: s.websocketState
							}))
					},
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/streams') {
				return {
					data: { streams: [], totalCount: 0, totalBandwidthKbps: 0, lanBandwidthKbps: 0, wanBandwidthKbps: 0 },
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/admin/guardrails') return { data: { rules: makeRules() }, response: new Response(null, { status: 200 }) };
			if (url === '/api/v1/admin/guardrails/audit') {
				return { data: { items: [], totalCount: 0, limit: 20, offset: 0 }, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/admin/webhooks') {
				return { data: { targets: [], encryptionKeyConfigured: true }, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/admin/webhooks/deliveries') {
				return { data: { items: [], totalCount: 0, limit: 20, offset: 0 }, response: new Response(null, { status: 200 }) };
			}
			return { data: {}, response: new Response(null, { status: 200 }) };
		}) as never);

		return {
			setServers(next: AdminServerStatusDto[]) {
				serversState = next;
			}
		};
	}

	it('disconnects a UI-configured server keeping history, shows revocation notice, and removes it only after typing exact name', async () => {
		const initial: AdminServerStatusDto[] = [
			{
				id: 'srv-plex-env',
				name: 'Env Plex',
				serverType: 'plex',
				configured: true,
				credentialSource: 'ENV_OVERRIDE',
				machineId: 'plex-mid',
				baseUrl: 'http://plex.local:32400',
				reachable: true,
				websocketEnabled: true,
				websocketState: 'CONNECTED',
				canDisconnect: false,
				canRemove: false,
				dataSummary: { plays: 10, users: 2, libraries: 2 }
			},
			{
				id: 'srv-jf-ui',
				name: 'Studio Jellyfin',
				serverType: 'jellyfin',
				configured: true,
				credentialSource: 'STORED_ENCRYPTED',
				machineId: 'jf-mid',
				baseUrl: 'http://jf.local:8096',
				reachable: true,
				websocketEnabled: true,
				websocketState: 'CONNECTED',
				canDisconnect: true,
				canRemove: false,
				dataSummary: { plays: 42, users: 3, libraries: 2 }
			}
		];

		const state = setupMultiServerAdminMocks(initial);
		const postSpy = vi.spyOn(api, 'POST').mockImplementation((async (url: string) => {
			if (url === '/api/v1/admin/servers/{id}/disconnect') {
				state.setServers([
					initial[0],
					{
						...initial[1],
						configured: false,
						credentialSource: 'NOT_CONFIGURED',
						reachable: false,
						websocketEnabled: false,
						websocketState: 'DISCONNECTED',
						canDisconnect: false,
						canRemove: true
					}
				]);
				return {
					data: {
						serverId: 'srv-jf-ui',
						serverName: 'Studio Jellyfin',
						serverType: 'jellyfin',
						disconnected: true,
						closedSessions: 1,
						credentialRevoked: false,
						revocationNotice:
							'Disconnected locally, but could not revoke the API key on Jellyfin. Delete the "Miru" key manually under Jellyfin Dashboard -> API Keys.'
					},
					response: new Response(null, { status: 200 })
				};
			}
			return { data: {}, response: new Response(null, { status: 200 }) };
		}) as never);

		const deleteSpy = vi.spyOn(api, 'DELETE').mockImplementation((async (url: string) => {
			if (url === '/api/v1/admin/servers/{id}') {
				state.setServers([initial[0]]);
				return {
					data: {
						serverId: 'srv-jf-ui',
						serverName: 'Studio Jellyfin',
						serverType: 'jellyfin',
						removed: true,
						deletedPlays: 42,
						deletedUsers: 3,
						deletedLibraries: 2
					},
					response: new Response(null, { status: 200 })
				};
			}
			return { data: {}, response: new Response(null, { status: 200 }) };
		}) as never);

		render(AdminPage);

		await waitFor(() => {
			expect(screen.getByText('Studio Jellyfin')).toBeTruthy();
			expect(screen.getByText('Env Plex')).toBeTruthy();
		});

		// Env-managed row shows Env managed and only allows Edit external URL (no Disconnect or Remove)
		expect(screen.getAllByText('Env managed').length).toBeGreaterThanOrEqual(1);
		await fireEvent.click(screen.getByRole('button', { name: 'More actions for Env Plex' }));
		const envMenu = await waitFor(() => screen.getByRole('menu'));
		expect(within(envMenu).getByRole('menuitem', { name: 'Edit external URL' })).toBeTruthy();
		expect(within(envMenu).queryByRole('menuitem', { name: 'Disconnect' })).toBeNull();
		expect(within(envMenu).queryByRole('menuitem', { name: 'Remove' })).toBeNull();
		await fireEvent.keyDown(envMenu, { key: 'Escape' });
		expect(screen.queryByRole('button', { name: 'Disconnect' })).toBeNull();
		expect(screen.queryByRole('button', { name: 'Remove' })).toBeNull();

		// 1. Open Disconnect confirmation sheet via overflow menu
		await fireEvent.click(screen.getByRole('button', { name: 'More actions for Studio Jellyfin' }));
		const connectedMenu = await waitFor(() => screen.getByRole('menu'));
		await fireEvent.click(within(connectedMenu).getByRole('menuitem', { name: 'Disconnect' }));
		await waitFor(() => {
			expect(screen.getByRole('heading', { name: 'Disconnect · Studio Jellyfin' })).toBeTruthy();
			expect(screen.getByText(/Playback history, users, and libraries are kept/i)).toBeTruthy();
		});

		await fireEvent.click(screen.getByRole('button', { name: 'Disconnect Server' }));

		await waitFor(() => {
			expect(postSpy).toHaveBeenCalledWith('/api/v1/admin/servers/{id}/disconnect', {
				params: { path: { id: 'srv-jf-ui' } }
			});
			expect(screen.getByRole('status').textContent).toContain('Playback history, users, and libraries are kept');
			expect(screen.getByRole('status').textContent).toContain('Jellyfin Dashboard -> API Keys');
			expect(screen.getByText('Disconnected')).toBeTruthy();
		});

		// Only 1 configured server remains in serversStore -> multi-server falls back
		expect(serversStore.hasMultipleServers).toBe(false);
		expect(serversStore.isDisconnected('srv-jf-ui')).toBe(true);

		// 2. Now Remove action is in the disconnected server's overflow menu; test typed confirmation
		await fireEvent.click(screen.getByRole('button', { name: 'More actions for Studio Jellyfin' }));
		const disconnectedMenu = await waitFor(() => screen.getByRole('menu'));
		await fireEvent.click(within(disconnectedMenu).getByRole('menuitem', { name: 'Remove' }));

		await waitFor(() => {
			expect(screen.getByRole('heading', { name: 'Remove Server & Data · Studio Jellyfin' })).toBeTruthy();
			expect(screen.getByText(/playback history plays/).textContent).toContain('42');
			expect(screen.getByText(/synced media users/).textContent).toContain('3');
		});

		const confirmRemoveBtn = screen.getByRole('button', { name: 'Remove Server & Data' }) as HTMLButtonElement;
		expect(confirmRemoveBtn.disabled).toBe(true);

		const nameInput = screen.getByPlaceholderText('Studio Jellyfin') as HTMLInputElement;
		await fireEvent.input(nameInput, { target: { value: 'Wrong Name' } });
		expect(confirmRemoveBtn.disabled).toBe(true);

		await fireEvent.input(nameInput, { target: { value: 'Studio Jellyfin' } });
		expect(confirmRemoveBtn.disabled).toBe(false);

		await fireEvent.click(confirmRemoveBtn);

		await waitFor(() => {
			expect(deleteSpy).toHaveBeenCalledWith('/api/v1/admin/servers/{id}', {
				params: { path: { id: 'srv-jf-ui' } }
			});
			expect(screen.getByRole('status').textContent).toContain("Removed 'Studio Jellyfin'");
			expect(screen.getByRole('status').textContent).toContain('42 plays');
		});
	});

	it('displays and edits externalUrl for both ENV MANAGED and UI-configured servers, handles validation errors, and clears it', async () => {
		const initial: AdminServerStatusDto[] = [
			{
				id: 'srv-plex-env',
				name: 'Env Plex',
				serverType: 'plex',
				configured: true,
				credentialSource: 'ENV_OVERRIDE',
				machineId: 'plex-mid',
				baseUrl: 'http://plex-internal:32400',
				externalUrl: 'https://app.plex.tv',
				reachable: true,
				websocketEnabled: true,
				websocketState: 'CONNECTED',
				canDisconnect: false,
				canRemove: false,
				dataSummary: { plays: 5, users: 1, libraries: 1 }
			},
			{
				id: 'srv-jf-env',
				name: 'Env Jellyfin',
				serverType: 'jellyfin',
				configured: true,
				credentialSource: 'ENV_OVERRIDE',
				machineId: 'jf-mid',
				baseUrl: 'http://jf-internal:8096',
				externalUrl: null,
				reachable: true,
				websocketEnabled: true,
				websocketState: 'CONNECTED',
				canDisconnect: false,
				canRemove: false,
				dataSummary: { plays: 3, users: 1, libraries: 1 }
			}
		];

		const state = setupMultiServerAdminMocks(initial);
		let rejectNext = false;
		const patchSpy = vi.spyOn(api, 'PATCH').mockImplementation((async (url: string, opts: { body?: { externalUrl?: string | null } }) => {
			if (url === '/api/v1/admin/servers/{id}') {
				if (rejectNext) {
					rejectNext = false;
					return {
						error: {
							type: 'about:blank',
							title: 'Bad Request',
							status: 400,
							detail: 'Invalid external URL: must use http:// or https://'
						},
						response: new Response(null, { status: 400 })
					};
				}
				const nextUrl = opts.body?.externalUrl ?? null;
				const updated: AdminServerStatusDto = { ...initial[1], externalUrl: nextUrl };
				state.setServers([initial[0], updated]);
				return { data: updated, response: new Response(null, { status: 200 }) };
			}
			return { data: {}, response: new Response(null, { status: 200 }) };
		}) as never);

		render(AdminPage);

		await waitFor(() => {
			expect(screen.getByText('Env Plex')).toBeTruthy();
			expect(screen.getByText('Env Jellyfin')).toBeTruthy();
		});

		// Env Plex displays both Internal: and External: URLs cleanly
		expect(screen.getByText(/http:\/\/plex-internal:32400/)).toBeTruthy();
		expect(screen.getByText('https://app.plex.tv')).toBeTruthy();
		expect(screen.getAllByText('Internal:').length).toBe(1);
		expect(screen.getAllByText('External:').length).toBe(1);

		// Env-managed Jellyfin has overflow menu with Edit external URL even though it has no Connect button
		await fireEvent.click(screen.getByRole('button', { name: 'More actions for Env Jellyfin' }));
		const jfMenu = await waitFor(() => screen.getByRole('menu'));
		await fireEvent.click(within(jfMenu).getByRole('menuitem', { name: 'Edit external URL' }));

		await waitFor(() => {
			expect(screen.getByRole('heading', { name: 'Edit External URL · Env Jellyfin' })).toBeTruthy();
		});

		// Validation error from backend stays inline in sheet
		rejectNext = true;
		const dialog = screen.getByRole('dialog');
		const extInput = within(dialog).getByLabelText(/External URL \(optional\)/i) as HTMLInputElement;
		await fireEvent.input(extInput, { target: { value: 'ftp://bad.example.com' } });
		await fireEvent.click(screen.getByRole('button', { name: 'Save External URL' }));

		await waitFor(() => {
			expect(screen.getByRole('alert').textContent).toContain('must use http:// or https://');
		});

		// Valid save persists and shows updated External: URL
		await fireEvent.input(extInput, { target: { value: 'https://media.example.com/jellyfin' } });
		await fireEvent.click(screen.getByRole('button', { name: 'Save External URL' }));

		await waitFor(() => {
			expect(patchSpy).toHaveBeenLastCalledWith('/api/v1/admin/servers/{id}', {
				params: { path: { id: 'srv-jf-env' } },
				body: { externalUrl: 'https://media.example.com/jellyfin' }
			});
			expect(screen.getByRole('status').textContent).toContain(
				"Updated external URL for 'Env Jellyfin' to https://media.example.com/jellyfin."
			);
			expect(screen.getByText('https://media.example.com/jellyfin')).toBeTruthy();
		});

		// Reopen and clear via Clear URL button
		await fireEvent.click(screen.getByRole('button', { name: 'More actions for Env Jellyfin' }));
		const jfMenu2 = await waitFor(() => screen.getByRole('menu'));
		await fireEvent.click(within(jfMenu2).getByRole('menuitem', { name: 'Edit external URL' }));

		await waitFor(() => expect(screen.getByRole('button', { name: 'Clear URL' })).toBeTruthy());
		await fireEvent.click(screen.getByRole('button', { name: 'Clear URL' }));

		await waitFor(() => {
			expect(patchSpy).toHaveBeenLastCalledWith('/api/v1/admin/servers/{id}', {
				params: { path: { id: 'srv-jf-env' } },
				body: { externalUrl: null }
			});
			expect(screen.getByRole('status').textContent).toContain("Cleared external URL for 'Env Jellyfin'.");
		});
	});

	it('sends optional externalUrl on Plex OAuth server selection', async () => {
		setupMultiServerAdminMocks([]);
		vi.spyOn(window, 'open').mockReturnValue(null);

		const originalGet = vi.mocked(api.GET).getMockImplementation()!;
		vi.mocked(api.GET).mockImplementation((async (url: string, ...rest: unknown[]) => {
			if (url === '/api/v1/admin/plex/status') {
				return {
					data: { configured: false, credentialSource: 'NOT_CONFIGURED', encryptionKeyConfigured: true, reachable: false },
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/admin/plex/oauth/poll/{pinId}') {
				return {
					data: { pinId: 101, status: 'AUTHORIZED', expiresAtMs: Date.now() + 60_000 },
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/admin/plex/oauth/servers') {
				return {
					data: {
						pinId: 101,
						servers: [
							{
								name: 'Home Plex',
								machineId: 'mach-plex-1',
								productVersion: '1.41.0',
								platform: 'Linux',
								owned: true,
								presence: true,
								connections: [{ uri: 'http://192.168.1.50:32400', protocol: 'http', local: true, relay: false, ipv6: false }]
							}
						]
					},
					response: new Response(null, { status: 200 })
				};
			}
			return (originalGet as (...args: unknown[]) => unknown)(url, ...rest);
		}) as never);

		const postSpy = vi.spyOn(api, 'POST').mockImplementation((async (url: string) => {
			if (url === '/api/v1/admin/plex/oauth/start') {
				return {
					data: { pinId: 101, authUrl: 'https://app.plex.tv/auth#?code=abc', expiresAtMs: Date.now() + 60_000 },
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/admin/plex/oauth/select') {
				return {
					data: {
						saved: true,
						hotReloaded: true,
						envOverrideActive: false,
						serverName: 'Home Plex',
						machineId: 'mach-plex-1',
						baseUrl: 'http://192.168.1.50:32400',
						credentialSource: 'STORED_ENCRYPTED'
					},
					response: new Response(null, { status: 200 })
				};
			}
			return { data: {}, response: new Response(null, { status: 200 }) };
		}) as never);

		const openSpy = vi.spyOn(window, 'open').mockReturnValue(null);
		render(AdminPage);
		await waitFor(() => expect(screen.getByRole('button', { name: 'Connect with Plex' })).toBeTruthy());
		await fireEvent.click(screen.getByRole('button', { name: 'Connect with Plex' }));

		await waitFor(() => expect(screen.getByText('1. Select Plex Server')).toBeTruthy(), { timeout: 4_000 });
		expect(openSpy).not.toHaveBeenCalled();

		const extInput = screen.getByLabelText(/External URL/i) as HTMLInputElement;
		await fireEvent.input(extInput, { target: { value: 'https://plex.example.com' } });
		await fireEvent.click(screen.getByRole('button', { name: 'Save & Connect Server' }));

		await waitFor(() => {
			expect(postSpy).toHaveBeenCalledWith('/api/v1/admin/plex/oauth/select', {
				body: {
					pinId: 101,
					machineId: 'mach-plex-1',
					connectionUri: 'http://192.168.1.50:32400',
					externalUrl: 'https://plex.example.com'
				}
			});
			expect(screen.getByText('Home Plex Saved')).toBeTruthy();
		});
	});
});

describe('Admin console API key revocation', () => {
	const activeKey = {
		id: 'key-1',
		accountId: 'acc-1',
		name: 'Grafana',
		keyPrefix: 'miru_ab12',
		role: 'ADMIN' as const,
		lastUsedAtMs: null,
		expiresAtMs: null,
		revokedAtMs: null,
		createdAtMs: Date.now() - 86_400_000
	};

	afterEach(() => {
		vi.restoreAllMocks();
		cleanup();
		authStore.principal = null;
		window.history.replaceState(null, '', '/admin');
	});

	function setupKeyMocks() {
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
		let keys: ApiKeyResponse[] = [{ ...activeKey }];
		const ok = (data: unknown) => ({ data, response: new Response(null, { status: 200 }) });
		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/admin/accounts') return ok({ accounts: makeAccounts(), emailLinkingEnabled: false });
			if (url === '/api/v1/admin/api-keys') return ok({ apiKeys: keys });
			if (url === '/api/v1/users') return ok({ users: [] });
			if (url === '/api/v1/admin/guardrails') return ok({ rules: makeRules() });
			if (url === '/api/v1/admin/guardrails/audit') return ok({ items: [], totalCount: 0, limit: 20, offset: 0 });
			if (url === '/api/v1/admin/webhooks') return ok({ targets: [], encryptionKeyConfigured: true });
			if (url === '/api/v1/admin/webhooks/deliveries') return ok({ items: [], totalCount: 0, limit: 20, offset: 0 });
			if (url === '/api/v1/admin/servers') return ok({ servers: [] });
			if (url === '/api/v1/admin/system/update') return ok({ currentVersion: '1.6.0', updateAvailable: false });
			return ok({});
		}) as never);
		const del = vi.spyOn(api, 'DELETE').mockImplementation((async () => {
			keys = keys.map((k) => ({ ...k, revokedAtMs: Date.now() }));
			return { data: undefined, response: new Response(null, { status: 204 }) };
		}) as never);
		return { del };
	}

	const trigger = () => screen.getByRole('button', { name: 'Revoke API key Grafana' });
	const confirmation = () => screen.queryByRole('dialog', { name: "Revoke API key 'Grafana'?" });
	const inConfirmation = (name: string) => within(confirmation()!).getByRole('button', { name });

	it('asks before revoking, says what stops working, and keeps the key when cancelled', async () => {
		const { del } = setupKeyMocks();
		render(AdminPage);
		await fireEvent.click(screen.getByRole('tab', { name: 'API Keys' }));

		await waitFor(() => expect(trigger()).toBeTruthy());
		await fireEvent.click(trigger());
		await waitFor(() => expect(confirmation()).toBeTruthy());
		expect(confirmation()!.textContent).toContain('Anything that signs in with this admin key stops working at once.');
		expect(confirmation()!.textContent).toContain('It has not been used yet.');
		expect(inConfirmation('Revoke').className).toContain('bg-danger-soft');

		await fireEvent.click(inConfirmation('Cancel'));
		await waitFor(() => expect(confirmation()).toBeNull());
		expect(del).not.toHaveBeenCalled();
		expect(trigger()).toBeTruthy();
	});

	it('revokes the key once confirmed', async () => {
		const { del } = setupKeyMocks();
		render(AdminPage);
		await fireEvent.click(screen.getByRole('tab', { name: 'API Keys' }));

		await waitFor(() => expect(trigger()).toBeTruthy());
		await fireEvent.click(trigger());
		await waitFor(() => expect(confirmation()).toBeTruthy());
		await fireEvent.click(inConfirmation('Revoke'));

		await waitFor(() => expect(confirmation()).toBeNull());
		expect(del).toHaveBeenCalledTimes(1);
		expect(del).toHaveBeenCalledWith('/api/v1/admin/api-keys/{id}', { params: { path: { id: 'key-1' } } });
		await waitFor(() => expect(screen.queryByRole('button', { name: 'Revoke API key Grafana' })).toBeNull());
		expect(screen.getByText('Revoked')).toBeTruthy();
	});
});

describe('Admin console System Status release update badge & sheet', () => {
	afterEach(() => {
		vi.restoreAllMocks();
		cleanup();
		authStore.principal = null;
		window.history.replaceState(null, '', '/admin');
	});

	function setupUpdateMocks(updatePayload: SystemUpdateStatusResponse) {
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
		const ok = (data: unknown) => ({ data, response: new Response(null, { status: 200 }) });
		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/admin/accounts') return ok({ accounts: makeAccounts(), emailLinkingEnabled: false });
			if (url === '/api/v1/admin/api-keys') return ok({ apiKeys: [] });
			if (url === '/api/v1/users') return ok({ users: [] });
			if (url === '/healthz') return ok({ status: 'ok', service: 'miru', version: '1.6.0' });
			if (url === '/readyz') return ok({ status: 'ready', checks: {} });
			if (url === '/api/v1/admin/system/update') return ok(updatePayload);
			if (url === '/api/v1/admin/plex/status') {
				return ok({ configured: false, credentialSource: 'NOT_CONFIGURED', encryptionKeyConfigured: true, reachable: false });
			}
			if (url === '/api/v1/admin/jellyfin/status') {
				return ok({ configured: false, credentialSource: 'NOT_CONFIGURED', encryptionKeyConfigured: true, reachable: false });
			}
			if (url === '/api/v1/admin/servers') return ok({ servers: [] });
			if (url === '/api/v1/admin/guardrails') return ok({ rules: makeRules() });
			if (url === '/api/v1/admin/guardrails/audit') return ok({ items: [], totalCount: 0, limit: 20, offset: 0 });
			if (url === '/api/v1/admin/webhooks') return ok({ targets: [], encryptionKeyConfigured: true });
			if (url === '/api/v1/admin/webhooks/deliveries') return ok({ items: [], totalCount: 0, limit: 20, offset: 0 });
			return ok({});
		}) as never);
	}

	it('does not render an update badge when up to date', async () => {
		setupUpdateMocks({ currentVersion: '1.6.0', updateAvailable: false });
		render(AdminPage);

		await waitFor(() => expect(screen.getByText('v1.6.0')).toBeTruthy());
		expect(screen.queryByRole('button', { name: /available/i })).toBeNull();
	});

	it('renders the update badge and opens formatted release notes sheet when clicked', async () => {
		setupUpdateMocks({
			currentVersion: '1.6.0',
			updateAvailable: true,
			checkedAtMs: Date.now(),
			latestRelease: {
				version: '1.7.0',
				tagName: 'v1.7.0',
				name: 'Miru v1.7.0',
				body: [
					'## Highlights',
					'- Added **release notifications** and `UPDATE_CHECK_ENABLED`',
					'- See [PR #99](https://github.com/hononeko/miru/pull/99)',
					'<details><summary>Digests</summary>',
					'sha256:abc123',
					'</details>'
				].join('\n'),
				htmlUrl: 'https://github.com/hononeko/miru/releases/tag/v1.7.0',
				publishedAtMs: Date.now() - 3_600_000
			}
		});

		render(AdminPage);

		const badgeBtn = await waitFor(() => screen.getByRole('button', { name: /v1\.7\.0 available/i }));
		expect(badgeBtn).toBeTruthy();

		await fireEvent.click(badgeBtn);

		const dialog = await waitFor(() => screen.getByRole('dialog'));
		expect(within(dialog).getByRole('heading', { name: 'Miru v1.7.0' })).toBeTruthy();
		expect(within(dialog).getByText(/Installed v1\.6\.0/)).toBeTruthy();
		expect(within(dialog).getByRole('heading', { name: 'Highlights' })).toBeTruthy();
		expect(within(dialog).getByText('release notifications')).toBeTruthy();
		expect(within(dialog).getByText('UPDATE_CHECK_ENABLED')).toBeTruthy();
		expect(within(dialog).queryByText(/sha256:abc123/)).toBeNull();

		const prLink = within(dialog).getByRole('link', { name: 'PR #99' }) as HTMLAnchorElement;
		expect(prLink.getAttribute('href')).toBe('https://github.com/hononeko/miru/pull/99');
		expect(prLink.getAttribute('target')).toBe('_blank');
		expect(prLink.getAttribute('rel')).toBe('noopener noreferrer');

		const ghLink = within(dialog).getByRole('link', { name: /View release on GitHub/i }) as HTMLAnchorElement;
		expect(ghLink.getAttribute('href')).toBe('https://github.com/hononeko/miru/releases/tag/v1.7.0');
		expect(ghLink.getAttribute('target')).toBe('_blank');
		expect(ghLink.getAttribute('rel')).toBe('noopener noreferrer');
	});
});
