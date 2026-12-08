import { cleanup, fireEvent, render, screen, within } from '@testing-library/svelte';
import { tick } from 'svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api } from '$api/client';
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
			expect.objectContaining({ body: { baseUrl: 'http://192.168.1.50:8096' } })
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

		// Select Silo (which forces manual API key connect)
		await fireEvent.click(siloRadio);
		expect(siloRadio.getAttribute('aria-checked')).toBe('true');

		// Switch to Jellyfin — should restore Quick Connect rather than staying stuck on manual
		const methodGroup = screen.getByRole('radiogroup', { name: 'Connection method' });
		await fireEvent.click(jellyfinRadio);
		expect(within(methodGroup).getByRole('radio', { name: /Quick Connect/i }).getAttribute('aria-checked')).toBe('true');

		// ArrowLeft moves from Jellyfin back to Plex and restores Plex OAuth
		await fireEvent.keyDown(jellyfinRadio, { key: 'ArrowLeft' });
		expect(plexRadio.getAttribute('aria-checked')).toBe('true');
		expect(within(methodGroup).getByRole('radio', { name: /Plex OAuth/i }).getAttribute('aria-checked')).toBe('true');
	});

	it('uses Silo terminology in manual connect submission notice and hot-reload confirmation', async () => {
		const onConnected = vi.fn();
		vi.spyOn(api, 'POST').mockResolvedValue({
			data: {
				serverId: 'srv-silo-1',
				slug: 'silo-home',
				serverName: 'Home Silo',
				serverType: 'silo',
				machineId: 'silo-1',
				baseUrl: 'http://silo.local:8080',
				externalUrl: null,
				hotReloaded: true,
				reachable: true
			},
			error: undefined,
			response: new Response()
		} as ReturnType<typeof api.POST>);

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
			target: { value: 'sa_secret_key' }
		});
		await fireEvent.click(screen.getByRole('button', { name: /Connect Server/i }));

		await Promise.resolve();
		await Promise.resolve();
		await tick();

		expect(onConnected).toHaveBeenCalledWith("Connected Silo server 'Home Silo' (silo-home).");
		expect(screen.getByText('Miru hot-reloaded the live Silo pipeline without restarting.')).toBeTruthy();
	});
});
