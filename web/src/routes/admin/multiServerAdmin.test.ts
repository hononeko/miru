import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';
import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';
import { api } from '$api/client';
import type { AdminServerStatusDto, MediaServerProviderDescriptorDto } from '$api/types';
import { clearRouteCache } from '$lib/routeCache';
import { authStore } from '$stores/auth.svelte';
import { serversStore } from '$stores/servers.svelte';
import AdminPage from './+page.svelte';

beforeAll(async () => {
	await Promise.all([
		import('$components/miru/admin/AdminServersPanel.svelte'),
		import('$components/miru/AddServerModal.svelte'),
		import('$components/miru/admin/AdminImportRouterPanel.svelte'),
		import('$components/miru/TautulliImportPanel.svelte')
	]);
}, 30_000);

vi.mock('$app/navigation', () => ({
	goto: vi.fn(),
	pushState: vi.fn(),
	replaceState: vi.fn((url: string | URL) => {
		window.history.replaceState(null, '', url);
	})
}));

function makeServer(overrides: Partial<AdminServerStatusDto> = {}): AdminServerStatusDto {
	return {
		id: 'srv-plex-1',
		slug: 'plex-main',
		name: 'Home Plex',
		serverType: 'plex',
		configured: true,
		credentialSource: 'STORED_ENCRYPTED',
		envManaged: false,
		envKey: null,
		machineId: 'mach-plex-1',
		baseUrl: 'http://plex-1.local:32400',
		externalUrl: null,
		pollIntervalSeconds: 10,
		reachable: true,
		websocketEnabled: true,
		websocketState: 'CONNECTED',
		statusMessage: null,
		lastCheckedAtMs: 1_700_000_000_000,
		canDisconnect: true,
		canRemove: false,
		dataSummary: { plays: 12, users: 3, libraries: 2 },
		tautulliBasePath: '/tautulli/plex-main',
		...overrides
	};
}

function setupAdminHarness(options: {
	servers: AdminServerStatusDto[];
	availableProviders?: MediaServerProviderDescriptorDto[];
	maxServers?: number;
	activeCount?: number;
	encryptionKeyConfigured?: boolean;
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
	clearRouteCache();

	let currentServers = [...options.servers];
	const maxServers = options.maxServers ?? 10;
	const encryptionKeyConfigured = options.encryptionKeyConfigured ?? true;

	const getSpy = vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
		if (url === '/api/v1/admin/api-keys') {
			return { data: { apiKeys: [] }, response: new Response(null, { status: 200 }) };
		}
		if (url === '/healthz') {
			return { data: { status: 'ok', service: 'miru', version: '2.0.0' }, response: new Response(null, { status: 200 }) };
		}
		if (url === '/readyz') {
			return { data: { status: 'ready', checks: {} }, response: new Response(null, { status: 200 }) };
		}
		if (url === '/api/v1/admin/system/update') {
			return { data: { currentVersion: '2.0.0', updateAvailable: false }, response: new Response(null, { status: 200 }) };
		}
		if (url === '/api/v1/admin/servers') {
			const activeCount = options.activeCount ?? currentServers.filter((s) => s.configured).length;
			return {
				data: {
					servers: currentServers,
					...(options.availableProviders ? { availableProviders: options.availableProviders } : {}),
					maxServers,
					activeCount,
					encryptionKeyConfigured
				},
				response: new Response(null, { status: 200 })
			};
		}
		if (url === '/api/v1/servers') {
			return {
				data: {
					servers: currentServers
						.filter((s) => Boolean(s.id))
						.map((s) => ({
							id: s.id!,
							slug: s.slug ?? null,
							name: s.name,
							serverType: s.serverType,
							configured: s.configured,
							reachable: s.reachable,
							websocketEnabled: s.websocketEnabled,
							websocketState: s.websocketState,
							externalUrl: s.externalUrl ?? null
						}))
				},
				response: new Response(null, { status: 200 })
			};
		}
		if (url === '/api/v1/streams') {
			return { data: { streams: [] }, response: new Response(null, { status: 200 }) };
		}
		if (url === '/api/v1/admin/guardrails') {
			return { data: { rules: [] }, response: new Response(null, { status: 200 }) };
		}
		if (url === '/api/v1/admin/guardrails/audit') {
			return { data: { items: [], totalCount: 0, limit: 20, offset: 0 }, response: new Response(null, { status: 200 }) };
		}
		return { data: {}, response: new Response(null, { status: 200 }) };
	}) as never);

	return {
		getSpy,
		setServers(next: AdminServerStatusDto[]) {
			currentServers = [...next];
		}
	};
}

describe('Admin multi-server management (MRU-62)', () => {
	const originalClipboard = Object.getOwnPropertyDescriptor(navigator, 'clipboard');

	beforeEach(() => {
		clearRouteCache();
	});

	afterEach(() => {
		vi.restoreAllMocks();
		vi.unstubAllGlobals();
		if (originalClipboard) {
			Object.defineProperty(navigator, 'clipboard', originalClipboard);
		}
		cleanup();
		authStore.principal = null;
		serversStore.reset();
		clearRouteCache();
		window.history.replaceState(null, '', '/admin');
	});

	it('adds a second Plex server via OAuth with already-connected servers disabled and custom slug sent', async () => {
		const plex1 = makeServer({
			id: 'srv-plex-1',
			slug: 'plex-main',
			name: 'Home Plex',
			machineId: 'mach-plex-1'
		});
		const harness = setupAdminHarness({ servers: [plex1] });
		const baseGet = harness.getSpy.getMockImplementation()!;

		vi.spyOn(api, 'POST').mockImplementation((async (url: string, opts?: { body?: Record<string, unknown> }) => {
			if (url === '/api/v1/admin/plex/oauth/start') {
				return {
					data: { pinId: 505, authUrl: 'https://app.plex.tv/auth#?pin=505', expiresAtMs: Date.now() + 60_000 },
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/admin/plex/oauth/libraries') {
				return {
					data: {
						pinId: 505,
						machineId: 'mach-plex-2',
						serverName: 'Cinema 4K Plex',
						baseUrl: 'http://192.168.1.99:32400',
						supportsLibraries: true,
						librariesFetchUnavailable: false,
						libraries: [{ sectionKey: '1', title: '4K Movies', sectionType: 'movie', itemCount: 40 }],
						existingExcludedSectionKeys: []
					},
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/admin/plex/oauth/select') {
				const plex2 = makeServer({
					id: 'srv-plex-2',
					slug: String(opts?.body?.slug ?? 'plex-4k'),
					name: 'Cinema 4K Plex',
					machineId: 'mach-plex-2',
					baseUrl: 'http://192.168.1.99:32400',
					tautulliBasePath: `/tautulli/${opts?.body?.slug ?? 'plex-4k'}`
				});
				harness.setServers([plex1, plex2]);
				return {
					data: {
						serverId: 'srv-plex-2',
						slug: plex2.slug,
						saved: true,
						hotReloaded: true,
						serverName: 'Cinema 4K Plex',
						machineId: 'mach-plex-2',
						baseUrl: 'http://192.168.1.99:32400',
						credentialSource: 'STORED_ENCRYPTED'
					},
					response: new Response(null, { status: 200 })
				};
			}
			return { data: {}, response: new Response(null, { status: 200 }) };
		}) as never);

		harness.getSpy.mockImplementation((async (url: string, ...rest: unknown[]) => {
			if (url === '/api/v1/admin/plex/oauth/poll/{pinId}') {
				return {
					data: { pinId: 505, status: 'AUTHORIZED', expiresAtMs: Date.now() + 60_000 },
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/admin/plex/oauth/servers') {
				return {
					data: {
						pinId: 505,
						servers: [
							{
								name: 'Home Plex',
								machineId: 'mach-plex-1',
								productVersion: '1.41.0',
								platform: 'Linux',
								owned: true,
								presence: true,
								connections: [{ uri: 'http://plex-1.local:32400', protocol: 'http', local: true, relay: false, ipv6: false }]
							},
							{
								name: 'Cinema 4K Plex',
								machineId: 'mach-plex-2',
								productVersion: '1.41.2',
								platform: 'Linux',
								owned: true,
								presence: true,
								connections: [{ uri: 'http://192.168.1.99:32400', protocol: 'http', local: true, relay: false, ipv6: false }]
							}
						]
					},
					response: new Response(null, { status: 200 })
				};
			}
			return (baseGet as (...args: unknown[]) => unknown)(url, ...rest);
		}) as never);

		render(AdminPage);
		await waitFor(() => expect(screen.getByText('Home Plex')).toBeTruthy());

		await fireEvent.click(screen.getByRole('button', { name: 'Add Server' }));
		const dialog = await waitFor(() => screen.getByRole('dialog'));
		await fireEvent.click(within(dialog).getByRole('button', { name: 'Continue' }));

		// Wait for OAuth poll -> server picker
		await waitFor(() => expect(within(dialog).getByText('1. Select Plex Server')).toBeTruthy(), { timeout: 3_500 });

		// Already-connected Plex server is greyed out and disabled; second server is auto-selected
		const alreadyConnectedBtn = within(dialog).getByRole('button', { name: /Home Plex/i }) as HTMLButtonElement;
		expect(alreadyConnectedBtn.disabled).toBe(true);
		expect(within(alreadyConnectedBtn).getByText('Already connected')).toBeTruthy();

		const slugInput = within(dialog).getByLabelText(/Custom Slug/i) as HTMLInputElement;
		await fireEvent.input(slugInput, { target: { value: 'plex-4k' } });

		await fireEvent.click(within(dialog).getByRole('button', { name: 'Continue to Libraries' }));
		await waitFor(() => expect(within(dialog).getByText('4K Movies')).toBeTruthy());
		await fireEvent.click(within(dialog).getByRole('button', { name: 'Save & Connect Server' }));
		await waitFor(() => expect(within(dialog).getByText('Cinema 4K Plex Connected')).toBeTruthy());
		expect(serversStore.servers).toHaveLength(2);

		await fireEvent.click(within(dialog).getByRole('button', { name: 'Done' }));
		await waitFor(() => expect(screen.getByText('Cinema 4K Plex')).toBeTruthy());
		expect(screen.getByText('2/10 active')).toBeTruthy();
	});

	it('connects a Jellyfin server manually via POST /api/v1/admin/servers/connect and surfaces 409 limit errors cleanly', async () => {
		const plex1 = makeServer();
		const harness = setupAdminHarness({ servers: [plex1], maxServers: 3 });

		let failWith409 = true;
		const postSpy = vi.spyOn(api, 'POST').mockImplementation((async (url: string, opts?: { body?: Record<string, unknown> }) => {
			if (url === '/api/v1/admin/servers/probe') {
				if (failWith409) {
					failWith409 = false;
					return {
						error: {
							type: 'about:blank',
							title: 'Conflict',
							status: 409,
							detail: 'Maximum number of monitored media servers (3) reached.'
						},
						response: new Response(null, { status: 409 })
					};
				}
				return {
					data: {
						serverName: String(opts?.body?.name ?? 'Studio Jellyfin'),
						serverType: 'jellyfin',
						machineId: 'mach-jf-manual',
						baseUrl: String(opts?.body?.baseUrl),
						supportsLibraries: true,
						librariesFetchUnavailable: false,
						libraries: [{ sectionKey: 'jf-1', title: 'Movies', sectionType: 'movie', itemCount: 55 }],
						existingExcludedSectionKeys: []
					},
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/admin/servers/connect') {
				const jf = makeServer({
					id: 'srv-jf-manual',
					slug: String(opts?.body?.slug ?? 'jellyfin-4k'),
					name: String(opts?.body?.name ?? 'Studio Jellyfin'),
					serverType: 'jellyfin',
					machineId: 'mach-jf-manual',
					baseUrl: String(opts?.body?.baseUrl),
					externalUrl: (opts?.body?.externalUrl as string | undefined) ?? null,
					tautulliBasePath: null
				});
				harness.setServers([plex1, jf]);
				return {
					data: {
						serverId: jf.id,
						slug: jf.slug,
						serverName: jf.name,
						serverType: 'jellyfin',
						machineId: jf.machineId,
						baseUrl: jf.baseUrl,
						externalUrl: jf.externalUrl,
						hotReloaded: true,
						reachable: true
					},
					response: new Response(null, { status: 200 })
				};
			}
			return { data: {}, response: new Response(null, { status: 200 }) };
		}) as never);

		render(AdminPage);
		await waitFor(() => expect(screen.getByText('Home Plex')).toBeTruthy());
		await fireEvent.click(screen.getByRole('button', { name: 'Add Server' }));

		const dialog = await waitFor(() => screen.getByRole('dialog'));
		await fireEvent.click(within(dialog).getByRole('radio', { name: /Jellyfin/i }));
		await fireEvent.click(within(dialog).getByRole('radio', { name: /Manual API Key Connect/i }));
		await fireEvent.click(within(dialog).getByRole('button', { name: 'Continue' }));

		await waitFor(() => expect(within(dialog).getByLabelText(/Jellyfin Server URL/i)).toBeTruthy());
		await fireEvent.input(within(dialog).getByLabelText(/Jellyfin Server URL/i), {
			target: { value: 'http://10.0.0.50:8096' }
		});
		await fireEvent.input(within(dialog).getByLabelText(/Jellyfin API Key/i), {
			target: { value: 'jf-secret-key-999' }
		});
		await fireEvent.input(within(dialog).getByLabelText(/Custom Slug/i), {
			target: { value: 'jellyfin-4k' }
		});
		await fireEvent.input(within(dialog).getByLabelText(/Display Name/i), {
			target: { value: 'Studio 4K' }
		});
		await fireEvent.input(within(dialog).getByLabelText(/External URL/i), {
			target: { value: 'https://jf4k.example.com' }
		});

		// First attempt hits 409 limit error during probe -> surfaced inline in modal alert banner
		await fireEvent.click(within(dialog).getByRole('button', { name: 'Continue to Libraries' }));
		await waitFor(() => {
			expect(within(dialog).getByRole('alert').textContent).toContain('Maximum number of monitored media servers');
		});

		// Second attempt probes libraries and saves
		await fireEvent.click(within(dialog).getByRole('button', { name: 'Continue to Libraries' }));
		await waitFor(() => expect(within(dialog).getByText('Movies')).toBeTruthy());
		await fireEvent.click(within(dialog).getByRole('button', { name: 'Save & Connect Server' }));
		await waitFor(() => expect(within(dialog).getByText('Studio 4K Connected')).toBeTruthy());

		expect(postSpy).toHaveBeenLastCalledWith('/api/v1/admin/servers/connect', {
			body: {
				serverType: 'jellyfin',
				baseUrl: 'http://10.0.0.50:8096',
				token: 'jf-secret-key-999',
				slug: 'jellyfin-4k',
				name: 'Studio 4K',
				externalUrl: 'https://jf4k.example.com',
				excludedSectionKeys: []
			}
		});
		expect(serversStore.servers.some((s) => s.id === 'srv-jf-manual')).toBe(true);
	});

	it('disables Add server with clear explanation at maxServers limit and enforces env-managed read-only state', async () => {
		const envPlex = makeServer({
			id: 'srv-env',
			slug: 'plex-env',
			name: 'Env Plex',
			credentialSource: 'ENV_OVERRIDE',
			envManaged: true,
			envKey: 'PLEX_MAIN',
			canDisconnect: false,
			canRemove: false,
			tautulliBasePath: '/tautulli/plex-env'
		});
		const storedJf = makeServer({
			id: 'srv-jf',
			slug: 'jf-main',
			name: 'Main Jellyfin',
			serverType: 'jellyfin',
			tautulliBasePath: null
		});
		const disconnectedPlex = makeServer({
			id: 'srv-disc',
			slug: 'plex-old',
			name: 'Old Plex',
			configured: false,
			reachable: false,
			credentialSource: 'NOT_CONFIGURED',
			canDisconnect: false,
			canRemove: true,
			tautulliBasePath: '/tautulli/plex-old'
		});

		setupAdminHarness({
			servers: [envPlex, storedJf, disconnectedPlex],
			maxServers: 2,
			activeCount: 2
		});

		render(AdminPage);
		await waitFor(() => expect(screen.getByTestId('server-limit-banner')).toBeTruthy());

		expect(screen.getByTestId('server-limit-banner').textContent).toContain('Miru monitors up to 2 servers');
		expect((screen.getByRole('button', { name: 'Add Server' }) as HTMLButtonElement).disabled).toBe(true);

		// Env-managed server shows a single Env-managed badge (no redundant Environment pill), has no Reconnect,
		// and its overflow menu only exposes Manage libraries… (no Edit/Disconnect/Remove)
		const envRow = screen.getAllByTestId('admin-server-row')[0];
		expect(within(envRow).getByText('Env-managed · PLEX_MAIN')).toBeTruthy();
		expect(within(envRow).queryByText('Environment')).toBeNull();
		expect(within(envRow).queryByRole('button', { name: /Reconnect/i })).toBeNull();
		await fireEvent.click(within(envRow).getByRole('button', { name: /More actions/i }));
		const envMenu = await waitFor(() => screen.getByRole('menu'));
		expect(within(envMenu).getByRole('menuitem', { name: /Manage libraries/i })).toBeTruthy();
		expect(within(envMenu).queryByRole('menuitem', { name: 'Edit server' })).toBeNull();
		expect(within(envMenu).queryByRole('menuitem', { name: 'Disconnect' })).toBeNull();
		expect(within(envMenu).queryByRole('menuitem', { name: 'Remove' })).toBeNull();
		await fireEvent.keyDown(envMenu, { key: 'Escape' });

		// Active stored server can still Reconnect (updates in place), while disconnected server is blocked at limit
		const activeJfRow = screen.getAllByTestId('admin-server-row')[1];
		expect((within(activeJfRow).getByRole('button', { name: 'Reconnect Jellyfin' }) as HTMLButtonElement).disabled).toBe(false);
		const discRow = screen.getAllByTestId('admin-server-row')[2];
		expect((within(discRow).getByRole('button', { name: 'Connect Plex' }) as HTMLButtonElement).disabled).toBe(true);
	});

	it('omits the redundant UI-add encryption-key note when pure-declarative servers are already at maxServers', async () => {
		const envPlex = makeServer({
			id: 'srv-env-1',
			slug: 'plex-env',
			name: 'Env Plex',
			credentialSource: 'ENV_OVERRIDE',
			envManaged: true,
			envKey: 'PLEX_MAIN',
			canDisconnect: false,
			canRemove: false
		});
		const envJf = makeServer({
			id: 'srv-env-2',
			slug: 'jf-env',
			name: 'Env Jellyfin',
			serverType: 'jellyfin',
			credentialSource: 'ENV_OVERRIDE',
			envManaged: true,
			envKey: 'JF_MAIN',
			canDisconnect: false,
			canRemove: false
		});

		setupAdminHarness({
			servers: [envPlex, envJf],
			maxServers: 2,
			activeCount: 2,
			encryptionKeyConfigured: false
		});

		render(AdminPage);
		await waitFor(() => expect(screen.getByTestId('server-limit-banner')).toBeTruthy());

		expect(screen.getByTestId('env-managed-servers-banner')).toBeTruthy();
		expect(screen.queryByTestId('encryption-key-note')).toBeNull();
		expect(screen.queryByTestId('encryption-key-banner')).toBeNull();
	});

	it('displays persistent slug and copyable tautulliBasePath, validates slug inline, and updates slug via Edit server', async () => {
		const writeText = vi.fn().mockResolvedValue(undefined);
		Object.defineProperty(navigator, 'clipboard', { configurable: true, value: { writeText } });

		const plex1 = makeServer({ id: 'srv-1', slug: 'plex-main', name: 'Main Plex', tautulliBasePath: '/tautulli/plex-main' });
		const plex2 = makeServer({ id: 'srv-2', slug: 'plex-4k', name: '4K Plex', tautulliBasePath: '/tautulli/plex-4k' });
		const jf = makeServer({ id: 'srv-3', slug: 'jf-main', name: 'Studio Jellyfin', serverType: 'jellyfin', tautulliBasePath: null });
		const harness = setupAdminHarness({ servers: [plex1, plex2, jf] });

		const patchSpy = vi.spyOn(api, 'PATCH').mockImplementation((async (url: string, opts?: { body?: { slug?: string; externalUrl?: string | null } }) => {
			if (url === '/api/v1/admin/servers/{id}') {
				const nextSlug = opts?.body?.slug ?? plex1.slug!;
				const updated: AdminServerStatusDto = {
					...plex1,
					slug: nextSlug,
					externalUrl: opts?.body?.externalUrl ?? plex1.externalUrl,
					tautulliBasePath: `/tautulli/${nextSlug}`
				};
				harness.setServers([updated, plex2, jf]);
				return { data: updated, response: new Response(null, { status: 200 }) };
			}
			return { data: {}, response: new Response(null, { status: 200 }) };
		}) as never);

		render(AdminPage);
		await waitFor(() => expect(screen.getByText('/tautulli/plex-main')).toBeTruthy());

		// Jellyfin row does NOT show Tautulli base path
		const rows = screen.getAllByTestId('admin-server-row');
		expect(within(rows[2]).queryByTestId('server-tautulli-base-path')).toBeNull();

		// Copy Tautulli base path for Main Plex
		await fireEvent.click(screen.getByRole('button', { name: 'Copy Tautulli base path for Main Plex' }));
		await waitFor(() => expect(writeText).toHaveBeenCalledWith('/tautulli/plex-main'));
		expect(within(rows[0]).getByText('Copied')).toBeTruthy();

		// Open Edit server modal and test inline validation (reserved + sibling duplicate)
		await fireEvent.click(screen.getByRole('button', { name: 'More actions for Main Plex' }));
		const menu = await waitFor(() => screen.getByRole('menu'));
		await fireEvent.click(within(menu).getByRole('menuitem', { name: 'Edit server' }));

		const dialog = await waitFor(() => screen.getByRole('dialog'));
		const slugInput = within(dialog).getByLabelText(/Server Slug/i) as HTMLInputElement;
		const saveBtn = within(dialog).getByRole('button', { name: 'Save Changes' }) as HTMLButtonElement;

		await fireEvent.input(slugInput, { target: { value: 'tautulli' } });
		expect(within(dialog).getByText(/reserved/i)).toBeTruthy();
		expect(saveBtn.disabled).toBe(true);

		await fireEvent.input(slugInput, { target: { value: 'plex-4k' } });
		expect(within(dialog).getByText(/already used/i)).toBeTruthy();
		expect(saveBtn.disabled).toBe(true);

		await fireEvent.input(slugInput, { target: { value: 'cinema-primary' } });
		expect(saveBtn.disabled).toBe(false);
		expect(within(dialog).getByText('/tautulli/cinema-primary')).toBeTruthy();

		await fireEvent.click(saveBtn);
		await waitFor(() => {
			expect(patchSpy).toHaveBeenCalledWith('/api/v1/admin/servers/{id}', {
				params: { path: { id: 'srv-1' } },
				body: { externalUrl: null, slug: 'cinema-primary' }
			});
			expect(screen.getByText('/tautulli/cinema-primary')).toBeTruthy();
		});
	});

	it('renames a UI-managed server from the Edit Server modal, validates blank/control-char names, and refreshes servers', async () => {
		const plex1 = makeServer({ id: 'srv-1', slug: 'plex-main', name: 'Main Plex' });
		const harness = setupAdminHarness({ servers: [plex1] });

		const patchSpy = vi.spyOn(api, 'PATCH').mockImplementation((async (
			url: string,
			opts?: { body?: { name?: string; slug?: string; externalUrl?: string | null } }
		) => {
			if (url === '/api/v1/admin/servers/{id}') {
				const updated: AdminServerStatusDto = {
					...plex1,
					name: opts?.body?.name ?? plex1.name,
					slug: opts?.body?.slug ?? plex1.slug,
					externalUrl: opts?.body?.externalUrl ?? plex1.externalUrl
				};
				harness.setServers([updated]);
				return { data: updated, response: new Response(null, { status: 200 }) };
			}
			return { data: {}, response: new Response(null, { status: 200 }) };
		}) as never);

		render(AdminPage);
		await waitFor(() => expect(screen.getByText('Main Plex')).toBeTruthy());

		await fireEvent.click(screen.getByRole('button', { name: 'More actions for Main Plex' }));
		const menu = await waitFor(() => screen.getByRole('menu'));
		await fireEvent.click(within(menu).getByRole('menuitem', { name: 'Edit server' }));

		const dialog = await waitFor(() => screen.getByRole('dialog'));
		const nameInput = within(dialog).getByLabelText(/Server Name/i) as HTMLInputElement;
		const saveBtn = within(dialog).getByRole('button', { name: 'Save Changes' }) as HTMLButtonElement;

		expect(nameInput.value).toBe('Main Plex');

		// Blank name disables Save Changes
		await fireEvent.input(nameInput, { target: { value: '   ' } });
		expect(within(dialog).getByText(/Server name is required/i)).toBeTruthy();
		expect(saveBtn.disabled).toBe(true);

		// Control character disables Save Changes
		await fireEvent.input(nameInput, { target: { value: 'Bad\u0007Name' } });
		expect(within(dialog).getByText(/cannot contain control characters/i)).toBeTruthy();
		expect(saveBtn.disabled).toBe(true);

		// Valid trimmed name submits PATCH with name and refreshes server list
		await fireEvent.input(nameInput, { target: { value: '  Living Room Plex  ' } });
		expect(saveBtn.disabled).toBe(false);

		await fireEvent.click(saveBtn);
		await waitFor(() => {
			expect(patchSpy).toHaveBeenCalledWith('/api/v1/admin/servers/{id}', {
				params: { path: { id: 'srv-1' } },
				body: { name: 'Living Room Plex', externalUrl: null }
			});
			expect(screen.getByText('Living Room Plex')).toBeTruthy();
			expect(serversStore.servers.find((s) => s.id === 'srv-1')?.name).toBe('Living Room Plex');
		});
	});

	it('renders a Target Plex Server selector on the Import tab when multiple Plex servers exist and passes serverId', async () => {
		const plex1 = makeServer({ id: 'srv-plex-1', slug: 'plex-living', name: 'Media Server' });
		const plex2 = makeServer({ id: 'srv-plex-2', slug: 'plex-studio', name: 'Media Server' });
		const harness = setupAdminHarness({ servers: [plex1, plex2] });
		const baseGet = harness.getSpy.getMockImplementation()!;

		let runRequestBody: Record<string, unknown> | null = null;
		vi.spyOn(api, 'POST').mockImplementation((async (path: string, opts?: { body?: Record<string, unknown> }) => {
			if (path === '/api/v1/admin/imports/tautulli/uploads') {
				return {
					data: {
						uploadId: 'up-multi',
						maxChunkBytes: 8 * 1024 * 1024,
						maxUncompressedBytes: 1024 * 1024 * 1024,
						expiresAtMs: Date.now() + 60_000
					},
					response: new Response(null, { status: 201 })
				};
			}
			if (path === '/api/v1/admin/imports/tautulli/uploads/{uploadId}/finalize') {
				return {
					data: { uploadId: 'up-multi', ready: true, uncompressedBytes: 16 },
					response: new Response(null, { status: 200 })
				};
			}
			if (path === '/api/v1/admin/imports/tautulli/uploads/{uploadId}/run') {
				runRequestBody = (opts?.body ?? {}) as Record<string, unknown>;
				return {
					data: {
						jobId: 'job-multi',
						status: 'RUNNING',
						dryRun: true,
						serverId: runRequestBody.serverId,
						startedAtMs: Date.now(),
						progress: {
							phase: 'OPENING',
							rowsRead: 0,
							historyImported: 0,
							historySkippedDuplicate: 0,
							malformedRows: 0
						},
						report: null,
						error: null
					},
					response: new Response(null, { status: 202 })
				};
			}
			return { data: {}, response: new Response(null, { status: 200 }) };
		}) as never);

		harness.getSpy.mockImplementation((async (path: string, ...rest: unknown[]) => {
			if (path === '/api/v1/admin/imports/tautulli/jobs/{jobId}') {
				return {
					data: {
						jobId: 'job-multi',
						status: 'COMPLETED',
						dryRun: true,
						serverId: runRequestBody?.serverId,
						startedAtMs: Date.now(),
						finishedAtMs: Date.now(),
						progress: {
							phase: 'DONE',
							rowsRead: 10,
							historyImported: 10,
							historySkippedDuplicate: 0,
							malformedRows: 0
						},
						report: {
							dryRun: true,
							serverId: String(runRequestBody?.serverId ?? ''),
							usersDiscovered: 2,
							usersUpserted: 0,
							historyRowsRead: 10,
							historyImported: 10,
							historySkippedDuplicate: 0,
							malformedRows: 0,
							warnings: []
						},
						error: null
					},
					response: new Response(null, { status: 200 })
				};
			}
			return (baseGet as (...args: unknown[]) => unknown)(path, ...rest);
		}) as never);

		const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
			const url = typeof input === 'string' ? input : input.toString();
			if (url.includes('/chunks/') && init?.method === 'PUT') {
				return new Response(
					JSON.stringify({ uploadId: 'up-multi', chunkIndex: 0, receivedBytes: 16 }),
					{ status: 200, headers: { 'Content-Type': 'application/json' } }
				);
			}
			return new Response(null, { status: 204 });
		});
		vi.stubGlobal('fetch', fetchMock);
		vi.stubGlobal('CompressionStream', undefined);

		window.history.replaceState(null, '', '/admin?section=import&source=tautulli');
		render(AdminPage);

		await waitFor(() => expect(screen.getByText('Target Plex Server')).toBeTruthy());

		// Open the Select dropdown and pick the second disambiguated Plex server
		const trigger = document.getElementById('tautulli-target-server') as HTMLButtonElement;
		expect(trigger.textContent).toContain('Media Server (plex-living)');
		await fireEvent.click(trigger);

		const secondOption = await waitFor(() => screen.getByRole('option', { name: 'Media Server (plex-studio)' }));
		await fireEvent.pointerUp(secondOption);
		expect(trigger.textContent).toContain('Media Server (plex-studio)');

		// Select a valid SQLite file and trigger Dry Run Preview
		const fileInput = document.querySelector('input[type="file"]') as HTMLInputElement;
		const fakeDb = new File(['SQLite format 3\0'], 'tautulli.db', { type: 'application/x-sqlite3' });
		await fireEvent.change(fileInput, { target: { files: [fakeDb] } });

		await fireEvent.click(screen.getByRole('button', { name: 'Dry Run Preview' }));
		await waitFor(() => expect(screen.getByText('Dry-run preview')).toBeTruthy());

		expect(runRequestBody).toEqual({
			dryRun: true,
			serverId: 'srv-plex-2',
			upgradeSparsePlays: true,
			deduplicateExistingPlays: true
		});
		expect(screen.getByText('Server: Media Server (plex-studio)')).toBeTruthy();
	});

	it('allows adding a Silo server via AddServerModal API key flow', async () => {
		const harness = setupAdminHarness({ servers: [] });
		let connectBody: Record<string, unknown> | null = null;
		vi.spyOn(api, 'POST').mockImplementation((async (url: string, opts?: { body?: Record<string, unknown> }) => {
			if (url === '/api/v1/admin/servers/probe') {
				return {
					data: {
						serverName: 'Home Silo',
						serverType: 'silo',
						machineId: 'silo-uuid-1',
						baseUrl: 'http://silo.local:8080',
						supportsLibraries: true,
						librariesFetchUnavailable: false,
						libraries: [{ sectionKey: 'lib-1', title: 'Movies', sectionType: 'movie', itemCount: 25 }],
						existingExcludedSectionKeys: []
					},
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/admin/servers/connect') {
				connectBody = opts?.body ?? null;
				const created = makeServer({
					id: 'srv-silo-1',
					slug: 'silo-home',
					name: 'Home Silo',
					serverType: 'silo',
					baseUrl: 'http://silo.local:8080',
					tautulliBasePath: null
				});
				harness.setServers([created]);
				return {
					data: {
						serverId: created.id,
						slug: created.slug,
						serverName: created.name,
						serverType: 'silo',
						machineId: 'silo-uuid-1',
						baseUrl: created.baseUrl,
						externalUrl: null,
						hotReloaded: true,
						reachable: true
					},
					response: new Response(null, { status: 200 })
				};
			}
			return { data: {}, response: new Response(null, { status: 200 }) };
		}) as never);

		render(AdminPage);
		await waitFor(() => expect(screen.getByText('No media servers connected yet')).toBeTruthy());
		await fireEvent.click(screen.getByRole('button', { name: 'Add Server' }));

		const dialog = await waitFor(() => screen.getByRole('dialog'));
		await fireEvent.click(within(dialog).getByRole('radio', { name: /^Silo/i }));
		await fireEvent.click(within(dialog).getByRole('button', { name: 'Continue' }));
		expect(within(dialog).getByText('Connect Silo')).toBeTruthy();

		const urlInput = within(dialog).getByLabelText(/Silo Server URL/i) as HTMLInputElement;
		const keyInput = within(dialog).getByLabelText(/Silo API Key/i) as HTMLInputElement;
		await fireEvent.input(urlInput, { target: { value: 'http://silo.local:8080' } });
		await fireEvent.input(keyInput, { target: { value: 'sa_test_silo_key' } });

		await fireEvent.click(within(dialog).getByRole('button', { name: 'Continue to Libraries' }));
		await waitFor(() => expect(within(dialog).getByText('Movies')).toBeTruthy());
		await fireEvent.click(within(dialog).getByRole('button', { name: 'Save & Connect Server' }));
		await waitFor(() => expect(connectBody).not.toBeNull());
		expect(connectBody).toMatchObject({
			serverType: 'silo',
			baseUrl: 'http://silo.local:8080',
			token: 'sa_test_silo_key'
		});
	});

	it('renders System Status immediately while /api/v1/admin/servers is still pending', async () => {
		const harness = setupAdminHarness({ servers: [] });
		let resolveServers!: (value: unknown) => void;
		const pendingServers = new Promise((resolve) => {
			resolveServers = resolve;
		});

		const baseImpl = harness.getSpy.getMockImplementation() as (url: string, opts?: unknown) => unknown;
		harness.getSpy.mockImplementation(((url: string, opts?: unknown) => {
			if (url === '/api/v1/admin/servers') {
				return pendingServers;
			}
			return baseImpl(url, opts);
		}) as never);

		render(AdminPage);

		// System Status and per-row loading skeletons render without waiting on /api/v1/admin/servers
		await waitFor(() => expect(screen.getByText('System Status')).toBeTruthy());
		expect(screen.getByText('v2.0.0')).toBeTruthy();
		expect(screen.getByTestId('admin-servers-skeleton')).toBeTruthy();
		expect(screen.getAllByTestId('admin-server-skeleton-row')).toHaveLength(2);
		expect(screen.getByText('Checking media server connections…')).toBeTruthy();
		expect((screen.getByRole('button', { name: 'Add Server' }) as HTMLButtonElement).disabled).toBe(true);

		resolveServers({
			data: {
				servers: [makeServer({ id: 'srv-1', name: 'Home Plex' })],
				maxServers: 10,
				activeCount: 1,
				encryptionKeyConfigured: true
			},
			response: new Response(null, { status: 200 })
		});

		await waitFor(() => expect(screen.getByText('Home Plex')).toBeTruthy());
		expect(screen.queryByTestId('admin-servers-skeleton')).toBeNull();
		expect(screen.queryByTestId('server-connecting-indicator')).toBeNull();
		expect((screen.getByRole('button', { name: 'Add Server' }) as HTMLButtonElement).disabled).toBe(false);
	});

	it('surfaces an inline error with Retry when /api/v1/admin/servers fails and recovers on retry', async () => {
		const harness = setupAdminHarness({
			servers: [makeServer({ id: 'srv-1', name: 'Home Plex' })]
		});
		let shouldFail = true;
		const baseImpl = harness.getSpy.getMockImplementation() as (url: string, opts?: unknown) => unknown;
		harness.getSpy.mockImplementation(((url: string, opts?: unknown) => {
			if (url === '/api/v1/admin/servers' && shouldFail) {
				shouldFail = false;
				return Promise.resolve({
					error: {
						type: 'about:blank',
						title: 'Service Unavailable',
						status: 503,
						detail: 'Server status registry temporarily unavailable.'
					},
					response: new Response(null, { status: 503 })
				});
			}
			return baseImpl(url, opts);
		}) as never);

		render(AdminPage);

		const errorBox = await waitFor(() => screen.getByTestId('admin-servers-error'));
		expect(errorBox.getAttribute('role')).toBe('alert');
		expect(errorBox.textContent).toContain('Server status registry temporarily unavailable.');
		expect((screen.getByRole('button', { name: 'Add Server' }) as HTMLButtonElement).disabled).toBe(true);

		await fireEvent.click(within(errorBox).getByRole('button', { name: 'Retry' }));
		await waitFor(() => expect(screen.getByText('Home Plex')).toBeTruthy());
		expect(screen.queryByTestId('admin-servers-error')).toBeNull();
		expect((screen.getByRole('button', { name: 'Add Server' }) as HTMLButtonElement).disabled).toBe(false);
	});

	it('shows per-server progress bar while checking or reconnecting and clears when SSE marks it connected', async () => {
		const healthyServer = makeServer({
			id: 'srv-plex-1',
			slug: 'plex-home',
			name: 'Home Plex',
			serverType: 'plex',
			reachable: true,
			websocketState: 'CONNECTED'
		});
		const checkingServer = makeServer({
			id: 'srv-silo-1',
			slug: 'silo-home',
			name: 'Home Silo',
			serverType: 'silo',
			reachable: false,
			lastCheckedAtMs: null,
			statusMessage: 'Checking connectivity…',
			websocketState: 'CONNECTING',
			tautulliBasePath: null
		});
		const reconnectingServer = makeServer({
			id: 'srv-jf-1',
			slug: 'jf-studio',
			name: 'Studio Jellyfin',
			serverType: 'jellyfin',
			reachable: false,
			lastCheckedAtMs: 1_700_000_000_000,
			statusMessage: 'Jellyfin health check timed out',
			websocketState: 'RECONNECTING',
			tautulliBasePath: null
		});
		const harness = setupAdminHarness({ servers: [healthyServer, checkingServer, reconnectingServer] });

		render(AdminPage);

		await waitFor(() => expect(screen.getByText('Home Silo')).toBeTruthy());
		const rows = screen.getAllByTestId('admin-server-row');
		const plexRow = rows.find((row) => row.getAttribute('data-server-id') === 'srv-plex-1')!;
		const siloRow = rows.find((row) => row.getAttribute('data-server-id') === 'srv-silo-1')!;
		const jfRow = rows.find((row) => row.getAttribute('data-server-id') === 'srv-jf-1')!;

		// Healthy row stays calm with no progress bar
		expect(within(plexRow).queryByRole('progressbar')).toBeNull();

		// Initial checking row harmonizes Checking… + Connecting live in calm accent tone
		expect(within(siloRow).getByText('Checking…')).toBeTruthy();
		expect(within(siloRow).getByText('Connecting live').className).toContain('bg-accent-soft');
		expect(within(siloRow).getByText('Checking connectivity…')).toBeTruthy();
		expect(
			within(siloRow).getByRole('progressbar', { name: 'Checking connection to Home Silo' })
		).toBeTruthy();

		// Previously checked unreachable server uses warning tone for Reconnecting live
		expect(within(jfRow).getByText('Unreachable')).toBeTruthy();
		expect(within(jfRow).getByText('Reconnecting live').className).toContain('bg-warning-soft');
		expect(
			within(jfRow).getByRole('progressbar', { name: 'Reconnecting to Studio Jellyfin' })
		).toBeTruthy();

		// Simulate background probe finishing on backend and pushing live SSE update to serversStore
		harness.setServers([
			healthyServer,
			makeServer({
				id: 'srv-silo-1',
				slug: 'silo-home',
				name: 'Home Silo',
				serverType: 'silo',
				reachable: true,
				lastCheckedAtMs: 1_700_000_005_000,
				statusMessage: null,
				websocketState: 'CONNECTED',
				tautulliBasePath: null
			}),
			reconnectingServer
		]);
		serversStore.applyServers([
			{
				id: 'srv-plex-1',
				slug: 'plex-home',
				name: 'Home Plex',
				serverType: 'plex',
				configured: true,
				reachable: true,
				websocketEnabled: true,
				websocketState: 'CONNECTED',
				externalUrl: null
			},
			{
				id: 'srv-silo-1',
				slug: 'silo-home',
				name: 'Home Silo',
				serverType: 'silo',
				configured: true,
				reachable: true,
				websocketEnabled: true,
				websocketState: 'CONNECTED',
				externalUrl: null
			},
			{
				id: 'srv-jf-1',
				slug: 'jf-studio',
				name: 'Studio Jellyfin',
				serverType: 'jellyfin',
				configured: true,
				reachable: false,
				websocketEnabled: true,
				websocketState: 'RECONNECTING',
				externalUrl: null
			}
		]);

		await waitFor(() => expect(within(siloRow).getByText('Connected')).toBeTruthy());
		expect(within(siloRow).queryByText('Checking…')).toBeNull();
		expect(within(siloRow).queryByRole('progressbar')).toBeNull();
	});

	it('renders quiet excluded-library indicator and opens ExcludedLibrariesModal from row link and env-managed menu', async () => {
		const envPlex = makeServer({
			id: 'srv-env',
			name: 'Env Plex',
			credentialSource: 'ENV_OVERRIDE',
			envKey: 'PLEX_MAIN',
			excludedLibraryCount: 2
		});
		const harness = setupAdminHarness({ servers: [envPlex] });

		const getSpy = vi.spyOn(api, 'GET');
		const originalGet = getSpy.getMockImplementation() as ((url: string, opts?: unknown) => unknown) | undefined;
		getSpy.mockImplementation(((url: string, opts?: unknown) => {
			if (url === '/api/v1/admin/servers/{id}/libraries') {
				return Promise.resolve({
					data: {
						serverId: 'srv-env',
						serverName: 'Env Plex',
						serverType: 'plex',
						liveFetchUnavailable: false,
						libraries: [
							{
								sectionKey: '1',
								title: 'Movies',
								sectionType: 'movie',
								itemCount: 100,
								childCount: 0,
								leafCount: 100,
								totalSizeBytes: 100_000_000_000,
								lastSyncedAtMs: 1_700_000_000_000,
								synced: true,
								excluded: false,
								activeStreamCount: 0
							},
							{
								sectionKey: '2',
								title: 'Home Videos',
								sectionType: 'photo',
								itemCount: 10,
								childCount: 0,
								leafCount: 10,
								totalSizeBytes: 5_000_000,
								lastSyncedAtMs: 1_700_000_000_000,
								synced: true,
								excluded: true,
								activeStreamCount: 0
							}
						]
					},
					response: new Response(null, { status: 200 })
				});
			}
			return originalGet?.(url, opts);
		}) as never);

		vi.spyOn(api, 'PUT').mockResolvedValue({
			data: {
				serverId: 'srv-env',
				serverName: 'Env Plex',
				serverType: 'plex',
				liveFetchUnavailable: false,
				libraries: [
					{
						sectionKey: '1',
						title: 'Movies',
						sectionType: 'movie',
						itemCount: 100,
						childCount: 0,
						leafCount: 100,
						totalSizeBytes: 100_000_000_000,
						lastSyncedAtMs: 1_700_000_000_000,
						synced: true,
						excluded: false,
						activeStreamCount: 0
					},
					{
						sectionKey: '2',
						title: 'Home Videos',
						sectionType: 'photo',
						itemCount: 10,
						childCount: 0,
						leafCount: 10,
						totalSizeBytes: 5_000_000,
						lastSyncedAtMs: 1_700_000_000_000,
						synced: true,
						excluded: false,
						activeStreamCount: 0
					}
				],
				discardedStreamCount: 0,
				reEnabledSectionKeys: ['2']
			},
			response: new Response(null, { status: 200 })
		} as never);

		render(AdminPage);
		const row = (await screen.findAllByTestId('admin-server-row'))[0];
		expect(within(row).getByText('2 libraries excluded')).toBeTruthy();

		// Clicking the quiet Manage button opens ExcludedLibrariesModal
		await fireEvent.click(within(row).getByRole('button', { name: 'Manage' }));
		await screen.findByRole('heading', { name: 'Libraries · Env Plex' });

		// Re-enabling updates server row and prints catch-up sync notice
		harness.setServers([makeServer({ ...envPlex, excludedLibraryCount: 0 })]);
		await fireEvent.click(screen.getByRole('button', { name: 'Monitor all' }));
		await fireEvent.click(screen.getByRole('button', { name: 'Save changes' }));

		await waitFor(() => {
			expect(screen.getByRole('status').textContent).toContain('syncing re-enabled Home Videos in background');
		});
	});

	it('renders Reconnect action for enabled music servers and a single empty-state Add Server CTA', async () => {
		const navidromeDescriptor: MediaServerProviderDescriptorDto = {
			serverType: 'navidrome',
			displayName: 'Navidrome',
			category: 'MUSIC',
			sortOrder: 10,
			authMethods: ['USERNAME_PASSWORD', 'TOKEN'],
			capabilities: {
				supportsLibraries: false,
				supportsLibraryAccess: false,
				supportsUserRoster: true,
				supportsTermination: false,
				supportsRealtime: true,
				supportsDeepLinks: true,
				supportsMediaChildren: true,
				supportsMediaDetails: true,
				supportsPlaybackProgress: true,
				supportsUserIdentity: true,
				supportsMediaRequests: false,
				supportsReportedIssues: false,
				supportedMediaTypes: ['artist', 'album', 'track'],
				historyExportMode: 'NONE'
			}
		};

		// 1. Empty state renders a single primary "Add Server" button that opens all enabled providers
		setupAdminHarness({
			servers: [],
			availableProviders: [navidromeDescriptor]
		});
		const firstRender = render(AdminPage);
		await waitFor(() => expect(screen.getByText('No media servers connected yet')).toBeTruthy());
		const addBtns = screen.getAllByRole('button', { name: 'Add Server' });
		expect(addBtns).toHaveLength(1);
		expect(screen.queryByRole('button', { name: /Connect (with )?Plex|Connect Jellyfin|Connect Silo|Other Servers/ })).toBeNull();
		await fireEvent.click(addBtns[0]);
		const addDialog = await waitFor(() => screen.getByRole('dialog'));
		expect(within(addDialog).getByRole('heading', { name: 'Add Media Server' })).toBeTruthy();
		expect(within(addDialog).getByRole('radio', { name: /^Navidrome/i })).toBeTruthy();
		firstRender.unmount();

		// 2. Existing Navidrome row renders "Reconnect Navidrome" and opens its reconnect modal
		const navidromeServer = makeServer({
			id: 'srv-navi-1',
			slug: 'navidrome-home',
			name: 'Home Navidrome',
			serverType: 'navidrome',
			baseUrl: 'http://192.168.1.50:4533',
			authMethod: 'USERNAME_PASSWORD',
			authUsername: 'alice',
			tautulliBasePath: null
		});
		setupAdminHarness({
			servers: [navidromeServer],
			availableProviders: [navidromeDescriptor]
		});

		render(AdminPage);
		const reconnectBtn = await waitFor(() => screen.getByRole('button', { name: 'Reconnect Navidrome' }));
		await fireEvent.click(reconnectBtn);
		const reconnectDialog = await waitFor(() => screen.getByRole('dialog'));
		expect(within(reconnectDialog).getByRole('heading', { name: 'Reconnect Navidrome' })).toBeTruthy();
		expect((within(reconnectDialog).getByLabelText(/^Username$/i) as HTMLInputElement).value).toBe('alice');
	});

	it('hides LibraryBundlesPanel when fewer than two servers support libraries (e.g. 1 Plex + 1 Dispatcharr)', async () => {
		const plex = makeServer({
			id: 'srv-plex',
			slug: 'home-plex',
			name: 'Home Plex',
			serverType: 'plex',
			capabilities: {
				supportsLibraries: true,
				supportsLibraryAccess: true,
				supportsUserRoster: true,
				supportsTermination: true,
				supportsRealtime: true,
				supportsDeepLinks: true,
				supportsMediaChildren: true,
				supportsMediaDetails: true,
				supportsPlaybackProgress: true,
				supportsUserIdentity: true,
				supportsMediaRequests: false,
				supportsReportedIssues: false,
				supportedMediaTypes: ['movie', 'episode'],
				historyExportMode: 'PER_PLAY_LOG'
			}
		});
		const dispatcharr = makeServer({
			id: 'srv-disp',
			slug: 'dispatcharr',
			name: 'Dispatcharr',
			serverType: 'dispatcharr',
			capabilities: {
				supportsLibraries: false,
				supportsLibraryAccess: false,
				supportsUserRoster: false,
				supportsTermination: false,
				supportsRealtime: false,
				supportsDeepLinks: false,
				supportsMediaChildren: false,
				supportsMediaDetails: false,
				supportsPlaybackProgress: false,
				supportsUserIdentity: false,
				supportsMediaRequests: false,
				supportsReportedIssues: false,
				supportedMediaTypes: ['live_tv'],
				historyExportMode: 'NONE'
			}
		});

		setupAdminHarness({ servers: [plex, dispatcharr] });
		render(AdminPage);
		await waitFor(() => expect(screen.getAllByTestId('admin-server-row')).toHaveLength(2));
		expect(screen.queryByTestId('library-bundles-panel')).toBeNull();
	});

	it('toggles allowSelfLinking in AdminServerEditModal, renders Self-linking badge, and shows dismissible selfLinkingWarning', async () => {
		const jf = makeServer({
			id: 'srv-jf',
			slug: 'studio-jf',
			name: 'Studio Jellyfin',
			serverType: 'jellyfin',
			allowSelfLinking: false,
			supportsSelfLinking: true,
			tautulliBasePath: null
		});
		const envPlex = makeServer({
			id: 'srv-env-plex',
			slug: 'env-plex',
			name: 'Env Plex',
			serverType: 'plex',
			envManaged: true,
			envKey: 'MAIN',
			credentialSource: 'ENV_OVERRIDE',
			allowSelfLinking: true,
			supportsSelfLinking: true
		});
		const navidrome = makeServer({
			id: 'srv-navi',
			slug: 'music-navi',
			name: 'Music Navidrome',
			serverType: 'navidrome',
			allowSelfLinking: false,
			supportsSelfLinking: false,
			tautulliBasePath: null
		});

		const harness = setupAdminHarness({ servers: [jf, envPlex, navidrome] });
		const patchSpy = vi.spyOn(api, 'PATCH').mockImplementation((async (_url: string, opts: { body: Record<string, unknown> }) => {
			const updated = {
				...jf,
				allowSelfLinking: Boolean(opts.body.allowSelfLinking),
				selfLinkingWarning:
					'Quick Connect is currently disabled on this Jellyfin server. Enable it in Jellyfin Dashboard.'
			};
			harness.setServers([updated, envPlex, navidrome]);
			return { data: updated, response: new Response(null, { status: 200 }) };
		}) as never);

		render(AdminPage);
		const rows = await screen.findAllByTestId('admin-server-row');
		expect(rows).toHaveLength(3);
		// Env-managed server opted into self-linking displays the Self-linking tag
		expect(within(rows[1]).getByText('Self-linking')).toBeTruthy();
		expect(within(rows[0]).queryByText('Self-linking')).toBeNull();

		// Navidrome (supportsSelfLinking: false) does NOT show the self-linking switch in Edit Server modal
		await fireEvent.click(within(rows[2]).getByRole('button', { name: 'More actions for Music Navidrome' }));
		await fireEvent.click(await screen.findByRole('menuitem', { name: 'Edit server' }));
		expect(screen.queryByRole('switch', { name: 'Allow users to link their own accounts' })).toBeNull();
		await fireEvent.click(screen.getByRole('button', { name: 'Cancel' }));

		// Jellyfin (supportsSelfLinking: true) shows the switch, sends allowSelfLinking: true, and displays dismissible warning
		await fireEvent.click(within(rows[0]).getByRole('button', { name: 'More actions for Studio Jellyfin' }));
		await fireEvent.click(await screen.findByRole('menuitem', { name: 'Edit server' }));
		const toggle = await screen.findByRole('switch', { name: 'Allow users to link their own accounts' });
		expect(toggle.getAttribute('aria-checked')).toBe('false');
		await fireEvent.click(toggle);
		await fireEvent.click(screen.getByRole('button', { name: 'Save Changes' }));

		await waitFor(() => {
			expect(patchSpy).toHaveBeenCalledWith('/api/v1/admin/servers/{id}', {
				params: { path: { id: 'srv-jf' } },
				body: expect.objectContaining({ allowSelfLinking: true })
			});
			const warningBanner = screen.getByTestId('self-linking-warning-banner');
			expect(warningBanner.getAttribute('role')).toBe('alert');
			expect(warningBanner.textContent).toContain(
				'Quick Connect is currently disabled on this Jellyfin server.'
			);
		});

		await fireEvent.click(screen.getByRole('button', { name: 'Dismiss self-linking warning' }));
		await waitFor(() => {
			expect(screen.queryByTestId('self-linking-warning-banner')).toBeNull();
		});
	});

	it('preserves unsaved allowSelfLinking toggle when clicking Clear URL in AdminServerEditModal', async () => {
		const jf = makeServer({
			id: 'srv-jf-url',
			slug: 'studio-jf',
			name: 'Studio Jellyfin',
			serverType: 'jellyfin',
			externalUrl: 'https://jf.example.com',
			allowSelfLinking: false,
			supportsSelfLinking: true,
			tautulliBasePath: null
		});

		const harness = setupAdminHarness({ servers: [jf] });
		const patchSpy = vi.spyOn(api, 'PATCH').mockImplementation((async (_url: string, opts: { body: Record<string, unknown> }) => {
			const updated = {
				...jf,
				externalUrl: (opts.body.externalUrl as string | null | undefined) ?? null,
				allowSelfLinking: Boolean(opts.body.allowSelfLinking)
			};
			harness.setServers([updated]);
			return { data: updated, response: new Response(null, { status: 200 }) };
		}) as never);

		render(AdminPage);
		const row = (await screen.findAllByTestId('admin-server-row'))[0];
		await fireEvent.click(within(row).getByRole('button', { name: 'More actions for Studio Jellyfin' }));
		await fireEvent.click(await screen.findByRole('menuitem', { name: 'Edit server' }));

		const toggle = await screen.findByRole('switch', { name: 'Allow users to link their own accounts' });
		await fireEvent.click(toggle);
		await fireEvent.click(screen.getByRole('button', { name: 'Clear URL' }));

		await waitFor(() => {
			expect(patchSpy).toHaveBeenCalledWith('/api/v1/admin/servers/{id}', {
				params: { path: { id: 'srv-jf-url' } },
				body: { externalUrl: null, allowSelfLinking: true }
			});
		});
	});

	it('renders Silo Device Login self-linking toggle, Silo helper copy, and selfLinkingWarning banner', async () => {
		const silo = makeServer({
			id: 'srv-silo-sl',
			slug: 'vault-silo',
			name: 'Vault Silo',
			serverType: 'silo',
			allowSelfLinking: false,
			supportsSelfLinking: true,
			tautulliBasePath: null
		});

		const harness = setupAdminHarness({ servers: [silo] });
		const patchSpy = vi.spyOn(api, 'PATCH').mockImplementation((async (_url: string, opts: { body: Record<string, unknown> }) => {
			const updated = {
				...silo,
				allowSelfLinking: Boolean(opts.body.allowSelfLinking),
				selfLinkingWarning:
					'Device Login is currently disabled or unavailable on this Silo server. Enable Device Login in Silo so viewers can link their accounts.'
			};
			harness.setServers([updated]);
			return { data: updated, response: new Response(null, { status: 200 }) };
		}) as never);

		render(AdminPage);
		const row = (await screen.findAllByTestId('admin-server-row'))[0];
		await fireEvent.click(within(row).getByRole('button', { name: 'More actions for Vault Silo' }));
		await fireEvent.click(await screen.findByRole('menuitem', { name: 'Edit server' }));

		const dialog = screen.getByRole('dialog');
		const toggle = await within(dialog).findByRole('switch', {
			name: 'Allow users to link their own accounts'
		});
		expect(toggle.getAttribute('aria-describedby')).toBe('edit-server-self-linking-desc');
		expect(dialog.textContent).toContain('requires Device Login enabled in Silo');
		expect(dialog.textContent).toContain('PIN-protected household profiles');
		expect(dialog.textContent).toContain('only an admin can change or remove links');
		expect(within(dialog).queryByTestId('edit-server-manual-code-hint')).toBeNull();

		// Toggling on with blank External URL reveals contextual manual-code hint; filling External URL hides it
		await fireEvent.click(toggle);
		expect(within(dialog).getByTestId('edit-server-manual-code-hint').textContent).toContain(
			'Without an External URL, viewers will enter the verification code manually'
		);
		const extUrlInput = within(dialog).getByLabelText(/External URL/i);
		await fireEvent.input(extUrlInput, { target: { value: 'https://silo.example.com' } });
		expect(within(dialog).queryByTestId('edit-server-manual-code-hint')).toBeNull();
		await fireEvent.input(extUrlInput, { target: { value: '' } });
		expect(within(dialog).getByTestId('edit-server-manual-code-hint')).toBeTruthy();

		await fireEvent.click(within(dialog).getByRole('button', { name: 'Save Changes' }));

		await waitFor(() => {
			expect(patchSpy).toHaveBeenCalledWith('/api/v1/admin/servers/{id}', {
				params: { path: { id: 'srv-silo-sl' } },
				body: expect.objectContaining({ allowSelfLinking: true })
			});
			const warningBanner = screen.getByTestId('self-linking-warning-banner');
			expect(warningBanner.textContent).toContain('Device Login is currently disabled or unavailable on this Silo server.');
		});
	});
});
