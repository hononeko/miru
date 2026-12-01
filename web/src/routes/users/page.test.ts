import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api } from '$api/client';
import type { UserSummaryDto } from '$api/types';
import { authStore } from '$stores/auth.svelte';
import { serversStore } from '$stores/servers.svelte';
import UsersPage from './+page.svelte';

vi.mock('$app/navigation', () => ({
	goto: vi.fn()
}));

function makeUser(username: string, isAdmin: boolean, activeStreamCount: number): UserSummaryDto {
	return {
		id: username,
		serverId: 'srv-1',
		externalUserId: username,
		username,
		hasCustomDisplayName: false,
		isAdmin,
		isStreaming: activeStreamCount > 0,
		activeStreamCount,
		lastSeenAtMs: 1_700_000_000_000,
		totalPlays: 1,
		totalWatchDurationSec: 60
	};
}

describe('Users page', () => {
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
	});

	afterEach(() => {
		vi.restoreAllMocks();
		cleanup();
		serversStore.reset();
		authStore.principal = null;
	});

	it('shows an Admin badge only for admins, with a separate LIVE badge while users stream', async () => {
		vi.spyOn(api, 'GET').mockResolvedValue({
			data: {
				users: [
					makeUser('live-admin', true, 2),
					makeUser('live-user', false, 1),
					makeUser('idle-admin', true, 0),
					makeUser('idle-user', false, 0)
				]
			},
			response: new Response(null, { status: 200 })
		} as never);

		render(UsersPage);
		await screen.findByRole('heading', { name: 'live-admin' });

		const badges = (username: string) => {
			const card = screen.getByRole('heading', { name: username }).closest('a')!;
			return Array.from(card.querySelectorAll('[data-badge]'), (b) => b.textContent?.trim());
		};
		expect(badges('live-admin')).toEqual(['Admin', 'Live · 2']);
		expect(badges('live-user')).toEqual(['Live · 1']);
		expect(badges('idle-admin')).toEqual(['Admin']);
		expect(badges('idle-user')).toEqual([]);
		// Admin is a neutral label tag, streaming is a status pill: they look different
		const adminCard = screen.getByRole('heading', { name: 'live-admin' }).closest('a')!;
		expect(adminCard.querySelector('[data-badge="tag"]')?.textContent?.trim()).toBe('Admin');
		expect(adminCard.querySelector('[data-badge="status"]')?.textContent?.trim()).toBe('Live · 2');
		expect(adminCard.querySelector('[data-badge="status"]')?.className).toContain('bg-success-soft');
	});

	it('focuses the user filter when `/` is pressed outside inputs and ignores `/` inside inputs', async () => {
		vi.spyOn(api, 'GET').mockResolvedValue({
			data: { users: [makeUser('alice', true, 0), makeUser('bob', false, 0)] },
			response: new Response(null, { status: 200 })
		} as never);

		render(UsersPage);
		await screen.findByRole('heading', { name: 'alice' });

		const filterInput = screen.getByRole('searchbox', { name: 'Filter users' }) as HTMLInputElement;
		expect(filterInput.getAttribute('aria-keyshortcuts')).toBe('/');

		await fireEvent.keyDown(window, { key: '/' });
		expect(document.activeElement).toBe(filterInput);

		const externalInput = document.createElement('input');
		document.body.appendChild(externalInput);
		externalInput.focus();
		await fireEvent.keyDown(externalInput, { key: '/' });
		expect(document.activeElement).toBe(externalInput);
		externalInput.remove();
	});

	it('keeps existing user cards rendered without flashing the loading placeholder when switching servers, and ignores stale responses', async () => {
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

		let resolvePlex!: (value: unknown) => void;
		let resolveJf!: (value: unknown) => void;
		const plexUser = { ...makeUser('plex-alice', false, 0), serverId: 'srv-plex' };
		const jfUser = { ...makeUser('jf-bob', false, 0), serverId: 'srv-jf' };

		const getSpy = vi.spyOn(api, 'GET').mockImplementation(((
			_url: string,
			opts?: { params?: { query?: { serverId?: string } } }
		) => {
			const sid = opts?.params?.query?.serverId;
			if (sid === 'srv-plex') {
				return new Promise((resolve) => {
					resolvePlex = resolve;
				});
			}
			if (sid === 'srv-jf') {
				return new Promise((resolve) => {
					resolveJf = resolve;
				});
			}
			return Promise.resolve({ data: { users: [plexUser, jfUser] }, response: new Response(null, { status: 200 }) });
		}) as never);

		render(UsersPage);
		await screen.findByRole('heading', { name: 'plex-alice' });

		// Clicking already-selected All Servers is a no-op
		await fireEvent.click(screen.getByRole('button', { name: 'All Servers' }));
		expect(getSpy).toHaveBeenCalledTimes(1);

		// Switching to Plex keeps existing cards visible instead of flashing "Loading media users…"
		await fireEvent.click(screen.getByRole('button', { name: /Home Plex/ }));
		expect(screen.queryByText('Loading media users…')).toBeNull();
		expect(screen.getByRole('heading', { name: 'plex-alice' })).toBeTruthy();

		// Switching to Jellyfin before Plex finishes drops the stale Plex response
		await fireEvent.click(screen.getByRole('button', { name: /Studio Jellyfin/ }));
		expect(screen.queryByText('Loading media users…')).toBeNull();

		resolveJf({ data: { users: [jfUser] }, response: new Response(null, { status: 200 }) });
		await waitFor(() => {
			expect(screen.queryByRole('heading', { name: 'plex-alice' })).toBeNull();
			expect(screen.getByRole('heading', { name: 'jf-bob' })).toBeTruthy();
		});

		// Late stale Plex response must not overwrite Jellyfin
		resolvePlex({ data: { users: [plexUser] }, response: new Response(null, { status: 200 }) });
		await Promise.resolve();
		expect(screen.queryByRole('heading', { name: 'plex-alice' })).toBeNull();
		expect(screen.getByRole('heading', { name: 'jf-bob' })).toBeTruthy();
	});

	it('renders cached users immediately on revisit without flashing loading state while revalidating', async () => {
		const getSpy = vi
			.spyOn(api, 'GET')
			.mockResolvedValueOnce({
				data: { users: [makeUser('alice', true, 0)] },
				response: new Response(null, { status: 200 })
			} as never);

		const first = render(UsersPage);
		await screen.findByRole('heading', { name: 'alice' });
		first.unmount();

		let resolveRevalidate!: (value: unknown) => void;
		getSpy.mockImplementationOnce(
			() =>
				new Promise((resolve) => {
					resolveRevalidate = resolve;
				}) as never
		);

		render(UsersPage);
		// Frame 0 on revisit: cached user renders immediately with zero loading placeholder
		expect(screen.getByRole('heading', { name: 'alice' })).toBeTruthy();
		expect(screen.queryByText('Loading media users…')).toBeNull();

		resolveRevalidate({
			data: { users: [makeUser('alice', true, 0), makeUser('bob', false, 1)] },
			response: new Response(null, { status: 200 })
		});
		await screen.findByRole('heading', { name: 'bob' });
		expect(getSpy).toHaveBeenCalledTimes(2);
	});
});
