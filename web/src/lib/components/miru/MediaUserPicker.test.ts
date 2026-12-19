import { cleanup, render, screen } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { PrincipalResponse } from '$api/types';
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
});
