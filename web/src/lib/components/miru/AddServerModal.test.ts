import { cleanup, render } from '@testing-library/svelte';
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
});
