import { cleanup, fireEvent, render, screen } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { PrincipalResponse, UserSummaryDto } from '$api/types';
import { authStore } from '$stores/auth.svelte';
import MediaUserPicker from './MediaUserPicker.svelte';

const adminPrincipal: PrincipalResponse = {
	accountId: 'acc-admin',
	username: 'admin',
	email: 'admin@miru.local',
	role: 'ADMIN',
	linkedMediaUserIds: [],
	linkedMediaUsers: [],
	authSource: 'SESSION_COOKIE',
	authProvider: 'LOCAL',
	displayName: 'Admin',
	hasCustomDisplayName: false,
	avatarUrl: null,
	hasCustomAvatar: false
};

describe('MediaUserPicker', () => {
	beforeEach(() => {
		authStore.loading = false;
		authStore.principal = null;
	});

	afterEach(() => {
		cleanup();
		authStore.principal = null;
	});

	it('renders an admin-only link to /admin#servers when no media-server users are synced yet', () => {
		authStore.principal = { ...adminPrincipal };
		render(MediaUserPicker, {
			props: {
				mediaUsers: [],
				selectedIds: [],
				ontoggle: vi.fn()
			}
		});

		expect(screen.getByText('No media-server users synced yet.')).toBeTruthy();
		const serversLink = screen.getByRole('link', { name: 'Go to Admin → Servers' });
		expect(serversLink.getAttribute('href')).toBe('/admin#servers');
	});

	it('omits the admin Servers link in the empty state for non-admin principals', () => {
		authStore.principal = { ...adminPrincipal, role: 'USER' };
		render(MediaUserPicker, {
			props: {
				mediaUsers: [],
				selectedIds: [],
				ontoggle: vi.fn()
			}
		});

		expect(screen.getByText('No media-server users synced yet.')).toBeTruthy();
		expect(screen.queryByRole('link', { name: 'Go to Admin → Servers' })).toBeNull();
	});

	it('announces same-server selection swaps politely via aria-live and shows single-select cue (F20)', async () => {
		const mediaUsers: UserSummaryDto[] = [
			{
				id: 'mu-1',
				serverId: 'srv-plex',
				serverName: 'Home Plex',
				serverType: 'plex',
				externalUserId: '10',
				username: 'alice_p',
				displayName: 'Alice',
				hasCustomDisplayName: false,
				isAdmin: false,
				isStreaming: false,
				activeStreamCount: 0,
				totalPlays: 1,
				totalWatchDurationSec: 60,
				trackingIgnored: false
			},
			{
				id: 'mu-2',
				serverId: 'srv-plex',
				serverName: 'Home Plex',
				serverType: 'plex',
				externalUserId: '20',
				username: 'bob_p',
				displayName: 'Bob',
				hasCustomDisplayName: false,
				isAdmin: false,
				isStreaming: false,
				activeStreamCount: 0,
				totalPlays: 1,
				totalWatchDurationSec: 60,
				trackingIgnored: false
			}
		];
		let selectedIds = ['mu-1'];
		const ontoggle = vi.fn((id: string) => {
			selectedIds = selectedIds.includes(id) ? [] : [id];
		});

		const { rerender } = render(MediaUserPicker, {
			props: {
				mediaUsers,
				selectedIds,
				ontoggle
			}
		});

		expect(screen.getByText('Pick up to one')).toBeTruthy();

		// Swapping from Alice to Bob announces replacement politely
		await fireEvent.click(screen.getByRole('button', { name: /Bob/ }));
		expect(ontoggle).toHaveBeenCalledWith('mu-2');
		const liveRegion = screen.getByRole('status');
		expect(liveRegion.getAttribute('aria-live')).toBe('polite');
		expect(liveRegion.textContent?.trim()).toBe('Selected Bob on Home Plex, replacing Alice.');

		await rerender({ mediaUsers, selectedIds: ['mu-2'], ontoggle });

		// Clicking Bob again announces deselection
		await fireEvent.click(screen.getByRole('button', { name: /Bob/ }));
		expect(liveRegion.textContent?.trim()).toBe('Deselected Bob on Home Plex.');
	});
});
