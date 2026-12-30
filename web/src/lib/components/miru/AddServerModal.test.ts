import { cleanup, fireEvent, render, screen, within } from '@testing-library/svelte';
import { tick } from 'svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api } from '$api/client';
import { testJellyfinApiKey, testPassword, testSiloApiKey } from '$testing/testCredentials';
import AddServerModal from './AddServerModal.svelte';

describe('AddServerModal', () => {
	beforeEach(() => {
		vi.useFakeTimers();
	});

	afterEach(() => {
		vi.useRealTimers();
		vi.restoreAllMocks();
		cleanup();
	});

	it('does not leak Plex OAuth polling timers if the modal closes before oauth/start resolves', async () => {
		let resolveStart!: (value: unknown) => void;
		const startPromise = new Promise((resolve) => {
			resolveStart = resolve;
		});

		const postSpy = vi.spyOn(api, 'POST').mockImplementation((path: string) => {
			if (path === '/api/v1/admin/plex/oauth/start') {
				return startPromise as ReturnType<typeof api.POST>;
			}
			return Promise.resolve({ data: undefined, error: undefined, response: new Response() }) as ReturnType<
				typeof api.POST
			>;
		});
		const getSpy = vi.spyOn(api, 'GET').mockResolvedValue({
			data: { status: 'PENDING', expiresAtMs: Date.now() + 60_000 },
			error: undefined,
			response: new Response()
		} as ReturnType<typeof api.GET>);

		const rendered = render(AddServerModal, {
			props: {
				open: true,
				mode: { kind: 'add', initialProvider: 'plex', initialMethod: 'oauth' },
				existingServers: [],
				maxServers: 5,
				activeCount: 0,
				onOpenChange: vi.fn(),
				onConnected: vi.fn()
			}
		});

		await tick();
		expect(postSpy).toHaveBeenCalledWith('/api/v1/admin/plex/oauth/start');

		// Close modal while startPlexOAuth() is still awaiting POST /oauth/start
		await rendered.rerender({
			open: false,
			mode: { kind: 'add', initialProvider: 'plex', initialMethod: 'oauth' },
			existingServers: [],
			maxServers: 5,
			activeCount: 0,
			onOpenChange: vi.fn(),
			onConnected: vi.fn()
		});
		await tick();

		// Now resolve the stale oauth/start call
		resolveStart({
			data: {
				pinId: 777,
				authUrl: 'https://app.plex.tv/auth#?pin=777',
				expiresAtMs: Date.now() + 300_000
			},
			error: undefined,
			response: new Response()
		});
		await Promise.resolve();
		await Promise.resolve();
		await tick();

		// Advance timers well past the 2s poll interval — zero background polls should fire
		vi.advanceTimersByTime(10_000);
		await Promise.resolve();
		expect(getSpy).not.toHaveBeenCalled();
	});

	it('does not leak Jellyfin Quick Connect polling timers if the modal closes before quick-connect resolves', async () => {
		let resolveStart!: (value: unknown) => void;
		const startPromise = new Promise((resolve) => {
			resolveStart = resolve;
		});

		const postSpy = vi.spyOn(api, 'POST').mockImplementation((path: string) => {
			if (path === '/api/v1/admin/jellyfin/quick-connect') {
				return startPromise as ReturnType<typeof api.POST>;
			}
			return Promise.resolve({ data: undefined, error: undefined, response: new Response() }) as ReturnType<
				typeof api.POST
			>;
		});
		const getSpy = vi.spyOn(api, 'GET').mockResolvedValue({
			data: { status: 'PENDING', expiresAtMs: Date.now() + 60_000 },
			error: undefined,
			response: new Response()
		} as ReturnType<typeof api.GET>);

		const rendered = render(AddServerModal, {
			props: {
				open: true,
				mode: { kind: 'add', initialProvider: 'jellyfin', initialMethod: 'quick-connect' },
				existingServers: [],
				maxServers: 5,
				activeCount: 0,
				onOpenChange: vi.fn(),
				onConnected: vi.fn()
			}
		});

		await tick();
		const urlInput = screen.getByLabelText(/Jellyfin Server URL/i);
		await fireEvent.input(urlInput, { target: { value: 'http://192.168.1.50:8096' } });
		await fireEvent.click(screen.getByRole('button', { name: /Connect/i }));
		expect(postSpy).toHaveBeenCalledWith(
			'/api/v1/admin/jellyfin/quick-connect',
			expect.objectContaining({ body: { baseUrl: 'http://192.168.1.50:8096', deferSave: true } })
		);

		// Close modal while POST /quick-connect is still in flight
		await rendered.rerender({
			open: false,
			mode: { kind: 'add', initialProvider: 'jellyfin', initialMethod: 'quick-connect' },
			existingServers: [],
			maxServers: 5,
			activeCount: 0,
			onOpenChange: vi.fn(),
			onConnected: vi.fn()
		});
		await tick();

		resolveStart({
			data: {
				attemptId: 'att-1',
				code: '123456',
				serverName: 'Home Jellyfin',
				expiresAtMs: Date.now() + 300_000
			},
			error: undefined,
			response: new Response()
		});
		await Promise.resolve();
		await Promise.resolve();
		await tick();

		vi.advanceTimersByTime(10_000);
		await Promise.resolve();
		expect(getSpy).not.toHaveBeenCalled();
	});

	it('restores recommended connection method when switching away from Silo and supports keyboard radiogroup navigation', async () => {
		render(AddServerModal, {
			props: {
				open: true,
				mode: { kind: 'add' },
				existingServers: [],
				maxServers: 5,
				activeCount: 0,
				onOpenChange: vi.fn(),
				onConnected: vi.fn()
			}
		});

		await tick();
		const providerGroup = screen.getByRole('radiogroup', { name: 'Media server type' });
		const plexRadio = within(providerGroup).getByRole('radio', { name: /Plex/i });
		const jellyfinRadio = within(providerGroup).getByRole('radio', { name: /Jellyfin/i });
		const siloRadio = within(providerGroup).getByRole('radio', { name: /Silo/i });

		// Select Silo (single direct flow — omits redundant Connection method picker)
		await fireEvent.click(siloRadio);
		expect(siloRadio.getAttribute('aria-checked')).toBe('true');
		expect(screen.queryByRole('radiogroup', { name: 'Connection method' })).toBeNull();

		// Switch to Jellyfin — restores Connection method picker with Quick Connect selected
		await fireEvent.click(jellyfinRadio);
		const methodGroup = screen.getByRole('radiogroup', { name: 'Connection method' });
		expect(within(methodGroup).getByRole('radio', { name: /Quick Connect/i }).getAttribute('aria-checked')).toBe('true');

		// ArrowLeft moves from Jellyfin back to Plex and restores Plex OAuth
		await fireEvent.keyDown(jellyfinRadio, { key: 'ArrowLeft' });
		expect(plexRadio.getAttribute('aria-checked')).toBe('true');
		expect(within(methodGroup).getByRole('radio', { name: /Plex OAuth/i }).getAttribute('aria-checked')).toBe('true');
	});

	it('uses Silo terminology through pre-save library scan, exclusion selection, and hot-reload confirmation', async () => {
		const onConnected = vi.fn();
		const postSpy = vi.spyOn(api, 'POST').mockImplementation((path: string) => {
			if (path === '/api/v1/admin/servers/probe') {
				return Promise.resolve({
					data: {
						serverName: 'Home Silo',
						serverType: 'silo',
						machineId: 'silo-1',
						baseUrl: 'http://silo.local:8080',
						supportsLibraries: true,
						librariesFetchUnavailable: false,
						libraries: [
							{ sectionKey: 'lib-movies', title: 'Movies', sectionType: 'movie', itemCount: 90 },
							{ sectionKey: 'lib-test', title: 'Test Imports', sectionType: 'other', itemCount: 0 }
						],
						existingExcludedSectionKeys: []
					},
					error: undefined,
					response: new Response()
				}) as ReturnType<typeof api.POST>;
			}
			return Promise.resolve({
				data: {
					serverId: 'srv-silo-1',
					slug: 'silo-home',
					serverName: 'Home Silo',
					serverType: 'silo',
					machineId: 'silo-1',
					baseUrl: 'http://silo.local:8080',
					externalUrl: null,
					hotReloaded: true,
					reachable: true,
					excludedLibraryCount: 1
				},
				error: undefined,
				response: new Response()
			}) as ReturnType<typeof api.POST>;
		});

		render(AddServerModal, {
			props: {
				open: true,
				mode: { kind: 'add', initialProvider: 'silo', initialMethod: 'manual' },
				existingServers: [],
				maxServers: 5,
				activeCount: 0,
				onOpenChange: vi.fn(),
				onConnected
			}
		});

		await tick();
		await fireEvent.input(screen.getByLabelText(/Silo Server URL/i), {
			target: { value: 'http://silo.local:8080' }
		});
		await fireEvent.input(screen.getByLabelText(/Silo API Key/i), {
			target: { value: testSiloApiKey() }
		});
		await fireEvent.click(screen.getByRole('button', { name: /Continue to Libraries/i }));

		await Promise.resolve();
		await Promise.resolve();
		await tick();

		expect(postSpy).toHaveBeenCalledWith(
			'/api/v1/admin/servers/probe',
			expect.objectContaining({
				body: expect.objectContaining({ serverType: 'silo', baseUrl: 'http://silo.local:8080' })
			})
		);
		expect(screen.getByText('Test Imports')).toBeTruthy();

		// Exclude empty library before saving
		await fireEvent.click(screen.getByRole('button', { name: 'Exclude empty (1)' }));
		await fireEvent.click(screen.getByRole('button', { name: 'Save & Connect Server' }));

		await Promise.resolve();
		await Promise.resolve();
		await tick();

		expect(postSpy).toHaveBeenCalledWith(
			'/api/v1/admin/servers/connect',
			expect.objectContaining({
				body: expect.objectContaining({
					serverType: 'silo',
					excludedSectionKeys: ['lib-test']
				})
			})
		);
		expect(onConnected).toHaveBeenCalledWith("Connected Silo server 'Home Silo' (silo-home).");
		expect(screen.getByText('Live monitoring is active — no restart needed.')).toBeTruthy();
		expect(screen.getByText(/Monitoring 1 of 2 libraries · 1 excluded/i)).toBeTruthy();
	});

	it('probes Plex OAuth server libraries before saving and submits chosen exclusions to oauth/select', async () => {
		const onConnected = vi.fn();
		const postSpy = vi.spyOn(api, 'POST').mockImplementation((path: string) => {
			if (path === '/api/v1/admin/plex/oauth/start') {
				return Promise.resolve({
					data: { pinId: 42, authUrl: 'https://app.plex.tv/auth#?pin=42', expiresAtMs: Date.now() + 300_000 },
					error: undefined,
					response: new Response()
				}) as ReturnType<typeof api.POST>;
			}
			if (path === '/api/v1/admin/plex/oauth/libraries') {
				return Promise.resolve({
					data: {
						pinId: 42,
						machineId: 'plex-m1',
						serverName: 'Home Plex',
						baseUrl: 'http://192.168.1.10:32400',
						supportsLibraries: true,
						librariesFetchUnavailable: false,
						libraries: [
							{ sectionKey: '1', title: 'Movies', sectionType: 'movie', itemCount: 250 },
							{ sectionKey: '2', title: 'Home Videos', sectionType: 'photo', itemCount: 15 }
						],
						existingExcludedSectionKeys: ['2']
					},
					error: undefined,
					response: new Response()
				}) as ReturnType<typeof api.POST>;
			}
			return Promise.resolve({
				data: {
					serverId: 'srv-plex-1',
					slug: 'home-plex',
					saved: true,
					hotReloaded: true,
					serverName: 'Home Plex',
					machineId: 'plex-m1',
					baseUrl: 'http://192.168.1.10:32400',
					credentialSource: 'STORED_ENCRYPTED',
					excludedLibraryCount: 1
				},
				error: undefined,
				response: new Response()
			}) as ReturnType<typeof api.POST>;
		});
		vi.spyOn(api, 'GET').mockImplementation((path: string) => {
			if (path === '/api/v1/admin/plex/oauth/poll/{pinId}') {
				return Promise.resolve({
					data: { pinId: 42, status: 'AUTHORIZED', expiresAtMs: Date.now() + 300_000 },
					error: undefined,
					response: new Response()
				}) as ReturnType<typeof api.GET>;
			}
			return Promise.resolve({
				data: {
					pinId: 42,
					servers: [
						{
							name: 'Home Plex',
							machineId: 'plex-m1',
							productVersion: '1.41.0',
							platform: 'Linux',
							owned: true,
							presence: true,
							connections: [
								{ uri: 'http://192.168.1.10:32400', protocol: 'http', local: true, relay: false, ipv6: false }
							]
						}
					]
				},
				error: undefined,
				response: new Response()
			}) as ReturnType<typeof api.GET>;
		});

		render(AddServerModal, {
			props: {
				open: true,
				mode: { kind: 'add', initialProvider: 'plex', initialMethod: 'oauth' },
				existingServers: [],
				maxServers: 5,
				activeCount: 0,
				onOpenChange: vi.fn(),
				onConnected
			}
		});

		await Promise.resolve();
		await Promise.resolve();
		await tick();

		// Trigger first poll -> authorizes & discovers server
		vi.advanceTimersByTime(2000);
		await Promise.resolve();
		await Promise.resolve();
		await Promise.resolve();
		await tick();

		expect(screen.getByText('1. Select Plex Server')).toBeTruthy();
		await fireEvent.click(screen.getByRole('button', { name: 'Continue to Libraries' }));

		await Promise.resolve();
		await Promise.resolve();
		await tick();

		// Pre-populated existing exclusion ('2') should be unchecked by default
		const homeVideosSwitch = screen.getByRole('switch', { name: 'Monitor Home Videos on Home Plex' });
		expect(homeVideosSwitch.getAttribute('aria-checked')).toBe('false');

		await fireEvent.click(screen.getByRole('button', { name: 'Save & Connect Server' }));
		await Promise.resolve();
		await Promise.resolve();
		await tick();

		expect(postSpy).toHaveBeenCalledWith(
			'/api/v1/admin/plex/oauth/select',
			expect.objectContaining({
				body: expect.objectContaining({
					pinId: 42,
					machineId: 'plex-m1',
					excludedSectionKeys: ['2']
				})
			})
		);
		expect(onConnected).toHaveBeenCalledWith("Connected Plex server 'Home Plex' (home-plex).");
	});

	it('holds Jellyfin Quick Connect at LIBRARIES_READY, completes with exclusions, and cancels pending key on Change URL', async () => {
		const onConnected = vi.fn();
		const postSpy = vi.spyOn(api, 'POST').mockImplementation((path: string) => {
			if (path === '/api/v1/admin/jellyfin/quick-connect') {
				return Promise.resolve({
					data: {
						attemptId: 'att-jf-1',
						code: '654321',
						serverName: 'Studio Jellyfin',
						serverVersion: '10.10.3',
						expiresAtMs: Date.now() + 300_000
					},
					error: undefined,
					response: new Response()
				}) as ReturnType<typeof api.POST>;
			}
			if (path === '/api/v1/admin/jellyfin/quick-connect/{attemptId}/complete') {
				return Promise.resolve({
					data: {
						attemptId: 'att-jf-1',
						status: 'AUTHORIZED',
						expiresAtMs: Date.now() + 300_000,
						serverId: 'srv-jf-1',
						slug: 'studio-jellyfin',
						serverName: 'Studio Jellyfin',
						serverVersion: '10.10.3',
						machineId: 'jf-m1',
						baseUrl: 'http://192.168.1.50:8096',
						hotReloaded: true,
						credentialSource: 'STORED_ENCRYPTED',
						excludedLibraryCount: 1
					},
					error: undefined,
					response: new Response()
				}) as ReturnType<typeof api.POST>;
			}
			return Promise.resolve({ data: undefined, error: undefined, response: new Response() }) as ReturnType<
				typeof api.POST
			>;
		});
		vi.spyOn(api, 'GET').mockResolvedValue({
			data: {
				attemptId: 'att-jf-1',
				status: 'LIBRARIES_READY',
				expiresAtMs: Date.now() + 300_000,
				serverName: 'Studio Jellyfin',
				serverVersion: '10.10.3',
				machineId: 'jf-m1',
				baseUrl: 'http://192.168.1.50:8096',
				supportsLibraries: true,
				librariesFetchUnavailable: false,
				libraries: [
					{ sectionKey: 'jf-1', title: 'Movies', sectionType: 'movie', itemCount: 100 },
					{ sectionKey: 'jf-2', title: 'Private', sectionType: 'other', itemCount: 8 }
				],
				existingExcludedSectionKeys: []
			},
			error: undefined,
			response: new Response()
		} as ReturnType<typeof api.GET>);
		const deleteSpy = vi.spyOn(api, 'DELETE').mockResolvedValue({
			data: undefined,
			error: undefined,
			response: new Response(null, { status: 204 })
		} as ReturnType<typeof api.DELETE>);

		render(AddServerModal, {
			props: {
				open: true,
				mode: { kind: 'add', initialProvider: 'jellyfin', initialMethod: 'quick-connect' },
				existingServers: [],
				maxServers: 5,
				activeCount: 0,
				onOpenChange: vi.fn(),
				onConnected
			}
		});

		await tick();
		await fireEvent.input(screen.getByLabelText(/Jellyfin Server URL/i), {
			target: { value: 'http://192.168.1.50:8096' }
		});
		await fireEvent.click(screen.getByRole('button', { name: /^Connect$/i }));
		await Promise.resolve();
		await Promise.resolve();
		await tick();

		vi.advanceTimersByTime(1500);
		await Promise.resolve();
		await Promise.resolve();
		await tick();

		// LIBRARIES_READY renders Choose Libraries without calling onConnected yet
		expect(onConnected).not.toHaveBeenCalled();
		const privateSwitch = screen.getByRole('switch', { name: 'Monitor Private on Studio Jellyfin' });
		await fireEvent.click(privateSwitch);

		await fireEvent.click(screen.getByRole('button', { name: 'Save & Connect Server' }));
		await Promise.resolve();
		await Promise.resolve();
		await tick();

		expect(postSpy).toHaveBeenCalledWith(
			'/api/v1/admin/jellyfin/quick-connect/{attemptId}/complete',
			expect.objectContaining({
				params: { path: { attemptId: 'att-jf-1' } },
				body: { excludedSectionKeys: ['jf-2'] }
			})
		);
		expect(deleteSpy).not.toHaveBeenCalled();
		expect(onConnected).toHaveBeenCalledWith("Connected Jellyfin server 'Studio Jellyfin' (studio-jellyfin).");
	});

	it('cancels unconfirmed Jellyfin Quick Connect attempt via DELETE when user backs out from Choose Libraries', async () => {
		vi.spyOn(api, 'POST').mockResolvedValue({
			data: {
				attemptId: 'att-cancel-1',
				code: '999999',
				serverName: 'Studio Jellyfin',
				expiresAtMs: Date.now() + 300_000
			},
			error: undefined,
			response: new Response()
		} as ReturnType<typeof api.POST>);
		vi.spyOn(api, 'GET').mockResolvedValue({
			data: {
				attemptId: 'att-cancel-1',
				status: 'LIBRARIES_READY',
				expiresAtMs: Date.now() + 300_000,
				serverName: 'Studio Jellyfin',
				baseUrl: 'http://192.168.1.50:8096',
				supportsLibraries: true,
				librariesFetchUnavailable: false,
				libraries: [{ sectionKey: 'jf-1', title: 'Movies', sectionType: 'movie', itemCount: 10 }],
				existingExcludedSectionKeys: []
			},
			error: undefined,
			response: new Response()
		} as ReturnType<typeof api.GET>);
		const deleteSpy = vi.spyOn(api, 'DELETE').mockResolvedValue({
			data: undefined,
			error: undefined,
			response: new Response(null, { status: 204 })
		} as ReturnType<typeof api.DELETE>);

		render(AddServerModal, {
			props: {
				open: true,
				mode: { kind: 'add', initialProvider: 'jellyfin', initialMethod: 'quick-connect' },
				existingServers: [],
				maxServers: 5,
				activeCount: 0,
				onOpenChange: vi.fn(),
				onConnected: vi.fn()
			}
		});

		await tick();
		await fireEvent.input(screen.getByLabelText(/Jellyfin Server URL/i), {
			target: { value: 'http://192.168.1.50:8096' }
		});
		await fireEvent.click(screen.getByRole('button', { name: /^Connect$/i }));
		await Promise.resolve();
		await Promise.resolve();
		await tick();

		vi.advanceTimersByTime(1500);
		await Promise.resolve();
		await Promise.resolve();
		await tick();

		await fireEvent.click(screen.getByRole('button', { name: /Change URL/i }));
		expect(deleteSpy).toHaveBeenCalledWith('/api/v1/admin/jellyfin/quick-connect/{attemptId}', {
			params: { path: { attemptId: 'att-cancel-1' } }
		});
	});

	it('skips Choose Libraries when supportsLibraries is false and allows saving when scan is unavailable', async () => {
		const onConnected = vi.fn();
		const postSpy = vi.spyOn(api, 'POST').mockImplementation((path: string) => {
			if (path === '/api/v1/admin/servers/probe') {
				return Promise.resolve({
					data: {
						serverName: 'No-Lib Server',
						serverType: 'jellyfin',
						machineId: 'jf-nolib',
						baseUrl: 'http://jf.local:8096',
						supportsLibraries: false,
						librariesFetchUnavailable: false,
						libraries: [],
						existingExcludedSectionKeys: []
					},
					error: undefined,
					response: new Response()
				}) as ReturnType<typeof api.POST>;
			}
			return Promise.resolve({
				data: {
					serverId: 'srv-jf-nolib',
					slug: 'no-lib',
					serverName: 'No-Lib Server',
					serverType: 'jellyfin',
					machineId: 'jf-nolib',
					baseUrl: 'http://jf.local:8096',
					externalUrl: null,
					hotReloaded: true,
					reachable: true,
					excludedLibraryCount: 0
				},
				error: undefined,
				response: new Response()
			}) as ReturnType<typeof api.POST>;
		});

		render(AddServerModal, {
			props: {
				open: true,
				mode: { kind: 'add', initialProvider: 'jellyfin', initialMethod: 'manual' },
				existingServers: [],
				maxServers: 5,
				activeCount: 0,
				onOpenChange: vi.fn(),
				onConnected
			}
		});

		await tick();
		await fireEvent.input(screen.getByLabelText(/Jellyfin Server URL/i), {
			target: { value: 'http://jf.local:8096' }
		});
		await fireEvent.input(screen.getByLabelText(/Jellyfin API Key/i), {
			target: { value: testJellyfinApiKey() }
		});
		await fireEvent.click(screen.getByRole('button', { name: /Continue to Libraries/i }));

		await Promise.resolve();
		await Promise.resolve();
		await Promise.resolve();
		await tick();

		expect(postSpy).toHaveBeenCalledWith(
			'/api/v1/admin/servers/connect',
			expect.objectContaining({
				body: expect.not.objectContaining({ excludedSectionKeys: expect.anything() })
			})
		);
		expect(onConnected).toHaveBeenCalledWith("Connected Jellyfin server 'No-Lib Server' (no-lib).");
	});

	it('renders IPv6 Plex connection URIs with truncation, full title tooltip, and min-w-0 containment', async () => {
		vi.useFakeTimers();
		const ipv6Uri = 'https://[2001:0db8:85a3:0000:0000:8a2e:0370:7334]:32400';

		vi.spyOn(api, 'POST').mockImplementation((async (path: string) => {
			if (path === '/api/v1/admin/plex/oauth/start') {
				return {
					data: { pinId: 99, code: 'IP6A', authUrl: 'https://app.plex.tv/auth#?pin=99' },
					error: undefined,
					response: new Response()
				};
			}
			return { data: undefined, error: undefined, response: new Response() };
		}) as unknown as typeof api.POST);

		vi.spyOn(api, 'GET').mockImplementation((async (path: string) => {
			if (path === '/api/v1/admin/plex/oauth/poll/{pinId}') {
				return {
					data: { pinId: 99, status: 'AUTHORIZED', expiresAtMs: Date.now() + 300_000 },
					error: undefined,
					response: new Response()
				};
			}
			return {
				data: {
					pinId: 99,
					servers: [
						{
							name: 'IPv6 Plex',
							machineId: 'plex-v6',
							productVersion: '1.41.0',
							platform: 'Linux',
							owned: true,
							presence: true,
							connections: [{ uri: ipv6Uri, protocol: 'https', local: false, relay: false, ipv6: true }]
						}
					]
				},
				error: undefined,
				response: new Response()
			};
		}) as unknown as typeof api.GET);

		render(AddServerModal, {
			props: {
				open: true,
				mode: { kind: 'add', initialProvider: 'plex', initialMethod: 'oauth' },
				existingServers: [],
				maxServers: 5,
				activeCount: 0,
				onOpenChange: vi.fn(),
				onConnected: vi.fn()
			}
		});

		await Promise.resolve();
		await Promise.resolve();
		await tick();

		vi.advanceTimersByTime(2000);
		await Promise.resolve();
		await Promise.resolve();
		await Promise.resolve();
		await tick();

		const uriSpan = screen.getByText(ipv6Uri);
		expect(uriSpan.getAttribute('title')).toBe(ipv6Uri);
		expect(uriSpan.className).toContain('truncate');
		expect(uriSpan.parentElement?.className).toContain('min-w-0');
	});

	it('renders first-server history import handoff and invokes onOpenHistoryImport on click', async () => {
		vi.useRealTimers();
		const onOpenChange = vi.fn();
		const onOpenHistoryImport = vi.fn();
		vi.spyOn(api, 'POST').mockImplementation((path: string) => {
			if (path === '/api/v1/admin/servers/probe') {
				return Promise.resolve({
					data: {
						serverName: 'Home Silo',
						serverType: 'silo',
						machineId: 'silo-m1',
						baseUrl: 'http://192.168.1.40:8080',
						supportsLibraries: true,
						librariesFetchUnavailable: false,
						libraries: [{ sectionKey: 'lib-1', title: 'Movies', sectionType: 'movie', itemCount: 80 }],
						existingExcludedSectionKeys: []
					},
					error: undefined,
					response: new Response()
				}) as ReturnType<typeof api.POST>;
			}
			return Promise.resolve({
				data: {
					serverId: 'srv-silo-1',
					slug: 'silo-home',
					serverName: 'Home Silo',
					serverType: 'silo',
					baseUrl: 'http://192.168.1.40:8080',
					credentialSource: 'STORED_ENCRYPTED',
					hotReloaded: true,
					excludedLibraryCount: 0
				},
				error: undefined,
				response: new Response()
			}) as ReturnType<typeof api.POST>;
		});

		render(AddServerModal, {
			props: {
				open: true,
				mode: { kind: 'add', initialProvider: 'silo', initialMethod: 'manual' },
				existingServers: [],
				maxServers: 5,
				activeCount: 0,
				onOpenChange,
				onConnected: vi.fn(),
				onOpenHistoryImport
			}
		});

		await fireEvent.input(screen.getByLabelText(/Silo Server URL/i), {
			target: { value: 'http://192.168.1.40:8080' }
		});
		await fireEvent.input(screen.getByLabelText(/Silo API Key/i), {
			target: { value: testSiloApiKey() }
		});
		await fireEvent.click(screen.getByRole('button', { name: 'Continue to Libraries' }));
		await screen.findByRole('button', { name: 'Save & Connect Server' });
		await fireEvent.click(screen.getByRole('button', { name: 'Save & Connect Server' }));

		await screen.findByText('Home Silo Connected');
		expect(screen.getByText(/You can backfill past plays from Home Silo now/i)).toBeTruthy();

		const importLink = screen.getByRole('link', { name: 'Import Watch History' });
		expect(importLink.getAttribute('href')).toBe('/admin?section=import&source=server&server=silo-home');
		await fireEvent.click(importLink);
		expect(onOpenHistoryImport).toHaveBeenCalledWith('silo-home');
		expect(onOpenChange).toHaveBeenCalledWith(false);
	});

	it('renders multi-server migration ordering note when another server already exists and hides handoff on reconnect', async () => {
		vi.useRealTimers();
		const existingPlex = {
			id: 'srv-plex-1',
			slug: 'plex-home',
			name: 'Home Plex',
			serverType: 'plex',
			configured: true,
			reachable: true,
			baseUrl: 'http://192.168.1.10:32400',
			credentialSource: 'STORED_ENCRYPTED' as const,
			machineId: 'mach-1',
			websocketEnabled: true,
			websocketState: 'CONNECTED',
			envManaged: false,
			canDisconnect: true,
			canRemove: false
		};

		vi.spyOn(api, 'POST').mockImplementation((path: string) => {
			if (path === '/api/v1/admin/servers/probe') {
				return Promise.resolve({
					data: {
						serverName: 'Home Silo',
						serverType: 'silo',
						machineId: 'silo-m2',
						baseUrl: 'http://192.168.1.40:8080',
						supportsLibraries: true,
						librariesFetchUnavailable: false,
						libraries: [{ sectionKey: 'lib-1', title: 'Movies', sectionType: 'movie', itemCount: 80 }],
						existingExcludedSectionKeys: []
					},
					error: undefined,
					response: new Response()
				}) as ReturnType<typeof api.POST>;
			}
			return Promise.resolve({
				data: {
					serverId: 'srv-silo-2',
					slug: 'silo-2',
					serverName: 'Home Silo',
					serverType: 'silo',
					baseUrl: 'http://192.168.1.40:8080',
					credentialSource: 'STORED_ENCRYPTED',
					hotReloaded: true,
					excludedLibraryCount: 0
				},
				error: undefined,
				response: new Response()
			}) as ReturnType<typeof api.POST>;
		});

		render(AddServerModal, {
			props: {
				open: true,
				mode: { kind: 'add', initialProvider: 'silo', initialMethod: 'manual' },
				existingServers: [existingPlex],
				maxServers: 5,
				activeCount: 1,
				onOpenChange: vi.fn(),
				onConnected: vi.fn()
			}
		});

		await fireEvent.input(screen.getByLabelText(/Silo Server URL/i), {
			target: { value: 'http://192.168.1.40:8080' }
		});
		await fireEvent.input(screen.getByLabelText(/Silo API Key/i), {
			target: { value: testSiloApiKey() }
		});
		await fireEvent.click(screen.getByRole('button', { name: 'Continue to Libraries' }));
		await screen.findByRole('button', { name: 'Save & Connect Server' });
		await fireEvent.click(screen.getByRole('button', { name: 'Save & Connect Server' }));

		await screen.findByText('Home Silo Connected');
		expect(screen.getByText(/Migrating from an older server\?/i)).toBeTruthy();
		expect(screen.getByRole('link', { name: 'People' }).getAttribute('href')).toBe('/users');

		// Reconnecting an already-configured server omits the first-time history handoff
		cleanup();
		render(AddServerModal, {
			props: {
				open: true,
				mode: { kind: 'reconnect', server: { ...existingPlex, serverType: 'silo' } },
				existingServers: [existingPlex],
				maxServers: 5,
				activeCount: 1,
				onOpenChange: vi.fn(),
				onConnected: vi.fn()
			}
		});
		await fireEvent.input(screen.getByLabelText(/Silo API Key/i), {
			target: { value: testSiloApiKey() }
		});
		await fireEvent.click(screen.getByRole('button', { name: 'Continue to Libraries' }));
		await screen.findByRole('button', { name: 'Reconnect Server' });
		await fireEvent.click(screen.getByRole('button', { name: 'Reconnect Server' }));

		await screen.findByText('Home Silo Connected');
		expect(screen.queryByRole('link', { name: 'Import Watch History' })).toBeNull();
	});

	it('renders dynamic availableProviders grouped by category and supports USERNAME_PASSWORD onboarding', async () => {
		const postSpy = vi.spyOn(api, 'POST').mockImplementation((path) => {
			if (path === '/api/v1/admin/servers/probe') {
				return Promise.resolve({
					data: {
						serverName: 'Home Navidrome',
						serverType: 'navidrome',
						machineId: 'navi-mach-1',
						baseUrl: 'http://192.168.1.50:4533',
						supportsLibraries: false,
						librariesFetchUnavailable: false,
						libraries: [],
						existingExcludedSectionKeys: []
					},
					error: undefined,
					response: new Response()
				}) as ReturnType<typeof api.POST>;
			}
			return Promise.resolve({
				data: {
					serverId: 'srv-navi-1',
					slug: 'home-navidrome',
					serverName: 'Home Navidrome',
					serverType: 'navidrome',
					machineId: 'navi-mach-1',
					baseUrl: 'http://192.168.1.50:4533',
					externalUrl: null,
					hotReloaded: true,
					reachable: true,
					excludedLibraryCount: 0
				},
				error: undefined,
				response: new Response()
			}) as ReturnType<typeof api.POST>;
		});

		const baseCaps = {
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
			supportedMediaTypes: ['movie' as const],
			historyExportMode: 'NONE' as const
		};

		const onConnected = vi.fn();
		render(AddServerModal, {
			props: {
				open: true,
				mode: { kind: 'add' },
				existingServers: [],
				availableProviders: [
					{
						serverType: 'plex',
						displayName: 'Plex',
						category: 'VIDEO',
						sortOrder: 0,
						authMethods: ['TOKEN'],
						capabilities: baseCaps
					},
					{
						serverType: 'navidrome',
						displayName: 'Navidrome',
						category: 'MUSIC',
						sortOrder: 10,
						authMethods: ['USERNAME_PASSWORD', 'TOKEN'],
						capabilities: { ...baseCaps, supportsLibraries: false, supportedMediaTypes: ['artist', 'album', 'track'] }
					}
				],
				maxServers: 5,
				activeCount: 0,
				onOpenChange: vi.fn(),
				onConnected
			}
		});

		// Video and Music categories shown; Live TV hidden since no Live TV providers enabled
		expect(screen.getByText('Video')).toBeTruthy();
		expect(screen.getByText('Music')).toBeTruthy();
		expect(screen.queryByText('Live TV')).toBeNull();

		// Select Navidrome -> single direct flow so Step 0 omits duplicate Connection method picker;
		// the auth method choice lives once on Step 1 with Username & Password pre-selected.
		await fireEvent.click(screen.getByRole('radio', { name: /Navidrome/i }));
		expect(screen.queryByRole('radiogroup', { name: 'Connection method' })).toBeNull();

		await fireEvent.click(screen.getByRole('button', { name: 'Continue' }));

		// Title drops "Manually" for providers without an OAuth/Quick Connect flow,
		// and supportsLibraries=false shows a 2-step stepper and direct "Save & Connect Server" CTA.
		expect(screen.getByRole('heading', { name: 'Connect Navidrome' })).toBeTruthy();
		const stepList = screen.getByRole('list', { name: 'Navidrome connection steps' });
		expect(within(stepList).getByText('Credentials')).toBeTruthy();
		expect(within(stepList).getByText('Connected')).toBeTruthy();
		expect(within(stepList).queryByText('Choose Libraries')).toBeNull();

		// SegmentedControl auth toggle supports ArrowRight / ArrowLeft keyboard navigation
		const authGroup = screen.getByRole('radiogroup', { name: 'Authentication method' });
		const userPassRadio = within(authGroup).getByRole('radio', { name: /Username & Password/i });
		const tokenRadio = within(authGroup).getByRole('radio', { name: /API Key \/ Token/i });
		expect(userPassRadio.getAttribute('aria-checked')).toBe('true');
		await fireEvent.keyDown(userPassRadio, { key: 'ArrowRight' });
		expect(tokenRadio.getAttribute('aria-checked')).toBe('true');
		await fireEvent.keyDown(tokenRadio, { key: 'ArrowLeft' });
		expect(userPassRadio.getAttribute('aria-checked')).toBe('true');

		await fireEvent.input(screen.getByLabelText(/Navidrome Server URL/i), {
			target: { value: 'http://192.168.1.50:4533' }
		});
		await fireEvent.input(screen.getByLabelText(/^Username$/i), {
			target: { value: 'alice' }
		});
		const naviPassword = ` ${testPassword()} `;
		await fireEvent.input(screen.getByLabelText(/^Password$/i), {
			target: { value: naviPassword }
		});

		await fireEvent.click(screen.getByRole('button', { name: 'Save & Connect Server' }));

		await screen.findByText('Home Navidrome Connected');
		expect(screen.getByText('Live monitoring is active — no restart needed.')).toBeTruthy();
		// historyExportMode is NONE so Import Watch History CTA is hidden
		expect(screen.queryByRole('link', { name: 'Import Watch History' })).toBeNull();

		expect(postSpy).toHaveBeenCalledWith(
			'/api/v1/admin/servers/probe',
			expect.objectContaining({
				body: expect.objectContaining({
					serverType: 'navidrome',
					baseUrl: 'http://192.168.1.50:4533',
					authMethod: 'USERNAME_PASSWORD',
					username: 'alice',
					password: naviPassword
				})
			})
		);
		expect(postSpy).toHaveBeenCalledWith(
			'/api/v1/admin/servers/connect',
			expect.objectContaining({
				body: expect.objectContaining({
					serverType: 'navidrome',
					authMethod: 'USERNAME_PASSWORD',
					username: 'alice',
					password: naviPassword
				})
			})
		);
		expect(onConnected).toHaveBeenCalled();
	});

	it('uses provider-specific placeholders and non-credential URL autocomplete for OpenSubsonic and Navidrome', async () => {
		const baseCaps = {
			supportsLibraries: true,
			supportsLibraryAccess: true,
			supportsUserRoster: true,
			supportsTermination: false,
			supportsRealtime: false,
			supportsDeepLinks: false,
			supportsMediaChildren: true,
			supportsMediaDetails: true,
			supportsPlaybackProgress: false,
			supportsUserIdentity: true,
			supportsMediaRequests: false,
			supportsReportedIssues: false,
			supportedMediaTypes: ['artist' as const, 'album' as const, 'track' as const],
			historyExportMode: 'NONE' as const
		};

		const providers = [
			{
				serverType: 'navidrome' as const,
				displayName: 'Navidrome',
				category: 'MUSIC' as const,
				sortOrder: 10,
				authMethods: ['USERNAME_PASSWORD' as const, 'TOKEN' as const],
				capabilities: { ...baseCaps, supportsRealtime: true, supportsDeepLinks: true }
			},
			{
				serverType: 'opensubsonic' as const,
				displayName: 'OpenSubsonic',
				category: 'MUSIC' as const,
				sortOrder: 11,
				authMethods: ['TOKEN' as const, 'USERNAME_PASSWORD' as const],
				capabilities: baseCaps
			}
		];

		render(AddServerModal, {
			props: {
				open: true,
				mode: { kind: 'add' },
				existingServers: [],
				availableProviders: providers,
				maxServers: 5,
				activeCount: 0,
				onOpenChange: vi.fn(),
				onConnected: vi.fn()
			}
		});

		// OpenSubsonic defaults to TOKEN auth; its Server URL must declare autocomplete="url" and password-manager ignores
		// so browsers do not offer email/username autofill when followed by the password-masked API key input.
		const providerGroup = screen.getByRole('radiogroup', { name: 'Media server type' });
		await fireEvent.click(within(providerGroup).getByRole('radio', { name: /^OpenSubsonic/i }));
		await fireEvent.click(screen.getByRole('button', { name: 'Continue' }));

		const osUrlInput = screen.getByLabelText(/OpenSubsonic Server URL/i) as HTMLInputElement;
		const osSlugInput = screen.getByLabelText(/Custom Slug/i) as HTMLInputElement;
		const osExternalUrlInput = screen.getByLabelText(/External URL/i) as HTMLInputElement;
		const osTokenInput = screen.getByLabelText(/OpenSubsonic API Key/i) as HTMLInputElement;

		expect(osUrlInput.placeholder).toBe('http://192.168.1.50:4747');
		expect(osUrlInput.getAttribute('autocomplete')).toBe('url');
		expect(osUrlInput.getAttribute('name')).toBe('server-base-url');
		expect(osUrlInput.hasAttribute('data-1p-ignore')).toBe(true);
		expect(osUrlInput.getAttribute('data-lpignore')).toBe('true');
		expect(osUrlInput.getAttribute('data-bwignore')).toBe('true');
		expect(osTokenInput.getAttribute('autocomplete')).toBe('off');
		expect(osTokenInput.hasAttribute('data-1p-ignore')).toBe(true);
		expect(osSlugInput.placeholder).toBe('e.g. opensubsonic-home');
		expect(osExternalUrlInput.placeholder).toBe('https://opensubsonic.example.com');
		expect(osExternalUrlInput.getAttribute('autocomplete')).toBe('url');

		// Switch back and check Navidrome placeholders
		await fireEvent.click(screen.getByRole('button', { name: 'Back' }));
		const providerGroupAfterBack = screen.getByRole('radiogroup', { name: 'Media server type' });
		await fireEvent.click(within(providerGroupAfterBack).getByRole('radio', { name: /^Navidrome/i }));
		await fireEvent.click(screen.getByRole('button', { name: 'Continue' }));

		const naviUrlInput = screen.getByLabelText(/Navidrome Server URL/i) as HTMLInputElement;
		const naviSlugInput = screen.getByLabelText(/Custom Slug/i) as HTMLInputElement;
		const naviExternalUrlInput = screen.getByLabelText(/External URL/i) as HTMLInputElement;

		expect(naviUrlInput.placeholder).toBe('http://192.168.1.50:4533');
		expect(naviUrlInput.getAttribute('autocomplete')).toBe('url');
		expect(naviSlugInput.placeholder).toBe('e.g. navidrome-home');
		expect(naviExternalUrlInput.placeholder).toBe('https://navidrome.example.com');
	});

	it('smoothly animates dialog height across provider and step changes without losing observation on form switch', async () => {
		const observers: Array<{ cb: ResizeObserverCallback; targets: Set<Element> }> = [];
		const origRO = globalThis.ResizeObserver;
		const origAnimate = HTMLElement.prototype.animate;
		globalThis.ResizeObserver = class MockResizeObserver {
			private entry: { cb: ResizeObserverCallback; targets: Set<Element> };
			constructor(cb: ResizeObserverCallback) {
				this.entry = { cb, targets: new Set() };
				observers.push(this.entry);
			}
			observe(target: Element) {
				this.entry.targets.add(target);
			}
			unobserve(target: Element) {
				this.entry.targets.delete(target);
			}
			disconnect() {
				this.entry.targets.clear();
			}
		} as unknown as typeof ResizeObserver;
		const triggerResizeFor = (target: Element) => {
			for (const entry of observers) {
				if (entry.targets.has(target)) entry.cb([], {} as ResizeObserver);
			}
		};
		const animateMock = vi.fn(() => {
			const anim = {
				currentTime: 0,
				finished: Promise.resolve(),
				onfinish: null as (() => void) | null,
				oncancel: null as (() => void) | null,
				cancel() {}
			};
			return anim as unknown as Animation;
		});
		HTMLElement.prototype.animate = animateMock;

		try {
			render(AddServerModal, {
				props: {
					open: true,
					mode: { kind: 'add' },
					existingServers: [],
					maxServers: 5,
					activeCount: 0,
					onOpenChange: vi.fn(),
					onConnected: vi.fn()
				}
			});

			const dialog = screen.getByRole('dialog');
			expect(observers.some((o) => o.targets.has(dialog))).toBe(true);

			let currentHeight = 560;
			vi.spyOn(dialog, 'getBoundingClientRect').mockImplementation(
				() => ({ height: currentHeight, width: 620 }) as DOMRect
			);

			// Baseline height measurement records initial height without animating
			triggerResizeFor(dialog);
			expect(animateMock).not.toHaveBeenCalled();

			// Step into Silo connect flow (switches Modal onsubmit from undefined -> handler)
			await fireEvent.click(screen.getByRole('radio', { name: /Silo/i }));
			await fireEvent.click(screen.getByRole('button', { name: 'Continue' }));

			// Same dialog element stays observed so smooth expand/contract animates smoothly
			expect(observers.some((o) => o.targets.has(dialog))).toBe(true);
			currentHeight = 640;
			triggerResizeFor(dialog);
			expect(animateMock).toHaveBeenCalledWith(
				[{ height: '560px' }, { height: '640px' }],
				expect.objectContaining({ duration: 240, fill: 'both' })
			);
		} finally {
			globalThis.ResizeObserver = origRO;
			HTMLElement.prototype.animate = origAnimate;
		}
	});

	it('allows switching from Plex OAuth and Jellyfin Quick Connect to manual token/API key when reconnecting', async () => {
		const configuredPlex = {
			id: 'srv-plex-1',
			slug: 'plex-home',
			name: 'Home Plex',
			serverType: 'plex',
			configured: true,
			reachable: true,
			baseUrl: 'http://192.168.1.10:32400',
			externalUrl: 'https://plex.example.com',
			credentialSource: 'STORED_ENCRYPTED' as const,
			machineId: 'mach-1',
			websocketEnabled: true,
			websocketState: 'CONNECTED',
			envManaged: false,
			canDisconnect: true,
			canRemove: false
		};

		vi.spyOn(api, 'POST').mockImplementation((path: string) => {
			if (path === '/api/v1/admin/plex/oauth/start') {
				return Promise.resolve({
					data: {
						pinId: 77,
						authUrl: 'https://app.plex.tv/auth#!?code=ABCD',
						expiresAtMs: Date.now() + 300_000
					},
					error: undefined,
					response: new Response()
				}) as ReturnType<typeof api.POST>;
			}
			return Promise.resolve({ data: undefined, error: undefined, response: new Response() }) as ReturnType<
				typeof api.POST
			>;
		});
		const getSpy = vi.spyOn(api, 'GET').mockResolvedValue({
			data: { status: 'PENDING', expiresAtMs: Date.now() + 300_000 },
			error: undefined,
			response: new Response()
		} as ReturnType<typeof api.GET>);

		render(AddServerModal, {
			props: {
				open: true,
				mode: { kind: 'reconnect', server: configuredPlex },
				existingServers: [configuredPlex],
				maxServers: 5,
				activeCount: 1,
				onOpenChange: vi.fn(),
				onConnected: vi.fn()
			}
		});

		await vi.advanceTimersByTimeAsync(0);
		const useManualBtn = screen.getByRole('button', { name: 'Use manual token instead' });
		await fireEvent.click(useManualBtn);

		expect(screen.getByRole('heading', { name: 'Reconnect Plex with Token' })).toBeTruthy();
		expect((screen.getByLabelText(/Plex Server URL/i) as HTMLInputElement).value).toBe(
			'http://192.168.1.10:32400'
		);
		expect((screen.getByLabelText(/External URL/i) as HTMLInputElement).value).toBe(
			'https://plex.example.com'
		);
		expect(screen.queryByLabelText(/Custom Slug/i)).toBeNull();
		expect(screen.queryByLabelText(/Display Name/i)).toBeNull();

		// OAuth polling timers were stopped when switching to manual
		const pollCallsAfterSwitch = getSpy.mock.calls.length;
		await vi.advanceTimersByTimeAsync(6_000);
		expect(getSpy.mock.calls.length).toBe(pollCallsAfterSwitch);

		// Jellyfin reconnect also exposes "Use API key instead"
		cleanup();
		const configuredJellyfin = {
			...configuredPlex,
			id: 'srv-jf-1',
			slug: 'jf-home',
			name: 'Home Jellyfin',
			serverType: 'jellyfin',
			baseUrl: 'http://192.168.1.20:8096',
			externalUrl: 'https://jf.example.com'
		};
		render(AddServerModal, {
			props: {
				open: true,
				mode: { kind: 'reconnect', server: configuredJellyfin },
				existingServers: [configuredJellyfin],
				maxServers: 5,
				activeCount: 1,
				onOpenChange: vi.fn(),
				onConnected: vi.fn()
			}
		});

		await fireEvent.click(screen.getByRole('button', { name: 'Use API key instead' }));
		expect(screen.getByRole('heading', { name: 'Reconnect Jellyfin with API Key' })).toBeTruthy();
		expect((screen.getByLabelText(/Jellyfin Server URL/i) as HTMLInputElement).value).toBe(
			'http://192.168.1.20:8096'
		);
		expect(screen.getByLabelText(/Jellyfin API Key/i)).toBeTruthy();
		expect(screen.queryByLabelText(/Custom Slug/i)).toBeNull();
		expect(screen.queryByLabelText(/Display Name/i)).toBeNull();
	});

	it('hides slug/name overrides and onboarding handoff when reconnecting a disconnected server and detaches reconnect context on Back', async () => {
		vi.useRealTimers();
		const disconnectedSilo = {
			id: 'srv-silo-old',
			slug: 'silo-legacy',
			name: 'Legacy Silo',
			serverType: 'silo',
			configured: false,
			reachable: false,
			baseUrl: 'http://192.168.1.40:8080',
			externalUrl: null,
			credentialSource: 'NOT_CONFIGURED' as const,
			machineId: 'silo-m1',
			websocketEnabled: false,
			websocketState: 'DISCONNECTED',
			envManaged: false,
			canDisconnect: false,
			canRemove: true
		};

		vi.spyOn(api, 'POST').mockImplementation((path: string) => {
			if (path === '/api/v1/admin/servers/probe') {
				return Promise.resolve({
					data: {
						serverName: 'Legacy Silo',
						serverType: 'silo',
						machineId: 'silo-m1',
						baseUrl: 'http://192.168.1.40:8080',
						supportsLibraries: true,
						librariesFetchUnavailable: false,
						libraries: [{ sectionKey: 'lib-1', title: 'Movies', sectionType: 'movie', itemCount: 50 }],
						existingExcludedSectionKeys: []
					},
					error: undefined,
					response: new Response()
				}) as ReturnType<typeof api.POST>;
			}
			return Promise.resolve({
				data: {
					serverId: 'srv-silo-old',
					slug: 'silo-legacy',
					serverName: 'Legacy Silo',
					serverType: 'silo',
					baseUrl: 'http://192.168.1.40:8080',
					credentialSource: 'STORED_ENCRYPTED',
					hotReloaded: true,
					excludedLibraryCount: 0
				},
				error: undefined,
				response: new Response()
			}) as ReturnType<typeof api.POST>;
		});

		render(AddServerModal, {
			props: {
				open: true,
				mode: { kind: 'reconnect', server: disconnectedSilo },
				existingServers: [disconnectedSilo],
				maxServers: 5,
				activeCount: 0,
				onOpenChange: vi.fn(),
				onConnected: vi.fn()
			}
		});

		// 1. Disconnected server reconnect omits confusing blank slug/display-name inputs and first-run onboarding copy
		expect(screen.queryByLabelText(/Custom Slug/i)).toBeNull();
		expect(screen.queryByLabelText(/Display Name/i)).toBeNull();

		await fireEvent.input(screen.getByLabelText(/Silo API Key/i), {
			target: { value: testSiloApiKey() }
		});
		await fireEvent.click(screen.getByRole('button', { name: 'Continue to Libraries' }));
		await fireEvent.click(await screen.findByRole('button', { name: 'Save & Connect Server' }));
		await screen.findByText('Legacy Silo Connected');
		expect(screen.queryByRole('link', { name: 'Import Watch History' })).toBeNull();
		expect(screen.queryByText(/backfill past plays|Migrating from an older server/i)).toBeNull();

		// 2. Clicking Back detaches reconnectServer so adding a new server validates against ALL existing slugs
		cleanup();
		render(AddServerModal, {
			props: {
				open: true,
				mode: { kind: 'reconnect', server: disconnectedSilo },
				existingServers: [disconnectedSilo],
				maxServers: 5,
				activeCount: 0,
				onOpenChange: vi.fn(),
				onConnected: vi.fn()
			}
		});

		await fireEvent.click(screen.getByRole('button', { name: 'Back' }));
		expect(screen.getByRole('heading', { name: 'Add Media Server' })).toBeTruthy();

		await fireEvent.click(screen.getByRole('radio', { name: /Silo/i }));
		await fireEvent.click(screen.getByRole('button', { name: 'Continue' }));

		const slugInput = screen.getByLabelText(/Custom Slug/i) as HTMLInputElement;
		expect(screen.getByLabelText(/Display Name/i)).toBeTruthy();
		await fireEvent.input(slugInput, { target: { value: 'silo-legacy' } });
		expect(screen.getByRole('alert').textContent).toMatch(/already/i);
	});

	it('explains why an unscoped Silo admin key is needed in a tooltip and discloses scoped-key fallback on demand', async () => {
		vi.useRealTimers();
		render(AddServerModal, {
			props: {
				open: true,
				mode: { kind: 'add', initialProvider: 'silo', initialMethod: 'manual' },
				existingServers: [],
				maxServers: 5,
				activeCount: 0,
				onOpenChange: vi.fn(),
				onConnected: vi.fn()
			}
		});

		await tick();
		expect(
			screen.getByText('Connect directly using your Silo server URL and an admin API key')
		).toBeTruthy();

		const tokenInput = screen.getByLabelText(/Silo API Key/i);
		expect(tokenInput.getAttribute('aria-describedby')).toBe('manual-server-token-hint');
		const hint = document.getElementById('manual-server-token-hint');
		expect(hint?.textContent).toMatch(/unscoped admin key/i);
		expect(hint?.textContent).toMatch(/Admin → Sign-in & Security → API Keys/);

		// Tooltip briefly explains why an unscoped admin key is needed and auto-generated scoped key
		const infoTrigger = screen.getByRole('button', {
			name: 'Why an unscoped Silo admin key is needed'
		});
		expect(screen.queryByTestId('silo-api-key-tooltip')).toBeNull();
		await fireEvent.click(infoTrigger);
		const tooltip = await screen.findByTestId('silo-api-key-tooltip');
		const tooltipText = tooltip.textContent?.replace(/\s+/g, ' ').trim() ?? '';
		expect(tooltipText).toMatch(/unscoped admin key/i);
		expect(tooltipText).toMatch(/automatically generates a scoped/i);
		expect(tooltipText).toMatch(/admin:monitor:read/);
		expect(tooltipText).toMatch(/realtime WebSocket updates/i);

		const summary = screen.getByText('Using a scoped key instead?');
		const details = summary.closest('details') as HTMLDetailsElement;
		expect(details).toBeTruthy();
		expect(details.open).toBe(false);

		await fireEvent.click(summary);
		expect(details.open).toBe(true);
		expect(within(details).getByText(/Selected scopes/i)).toBeTruthy();
		expect(within(details).getByText(/admin:sessions:control/i)).toBeTruthy();
		expect(within(details).getByText(/without request triage/i)).toBeTruthy();
		expect(screen.queryByText(/Full-access unscoped keys are rejected/i)).toBeNull();
	});
});
