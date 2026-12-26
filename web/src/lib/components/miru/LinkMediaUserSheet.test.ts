import { afterEach, describe, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen } from '@testing-library/svelte';
import type { AccountResponse, UserSummaryDto } from '$api/types';
import { authStore } from '$stores/auth.svelte';
import LinkMediaUserSheet from './LinkMediaUserSheet.svelte';

describe('LinkMediaUserSheet', () => {
	afterEach(() => {
		cleanup();
		vi.restoreAllMocks();
	});

	it('offers Create Unclaimed Profile alongside Create Local Account and renders Unclaimed rows without Disabled badge or synthetic username', async () => {
		authStore.localEnabled = true;
		const mediaUser: UserSummaryDto = {
			id: 'mu-alex-jf',
			serverId: 'srv-jf',
			serverName: 'Home Jellyfin',
			serverType: 'jellyfin',
			externalUserId: 'jf-1',
			username: 'alex_jf',
			displayName: 'Alex J',
			hasCustomDisplayName: false,
			isAdmin: false,
			lastSeenAtMs: 1_700_000_000_000,
			totalPlays: 4,
			totalWatchDurationSec: 200,
			isStreaming: false,
			activeStreamCount: 0,
			trackingIgnored: false
		};
		const unclaimed: AccountResponse = {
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

		const onselectaccount = vi.fn();
		const oncreateaccount = vi.fn();
		const oncreateunclaimed = vi.fn();

		render(LinkMediaUserSheet, {
			props: {
				open: true,
				mediaUser,
				accounts: [unclaimed],
				onselectaccount,
				oncreateaccount,
				oncreateunclaimed
			}
		});

		expect(screen.getByRole('button', { name: 'Create Local Account' })).toBeTruthy();
		const unclaimedBtn = screen.getByRole('button', { name: 'Create Viewer Profile' });
		expect(unclaimedBtn).toBeTruthy();

		// Existing unclaimed row shows neutral Unclaimed tag, never Disabled, never synthetic username
		expect(screen.getByText('Alex Family')).toBeTruthy();
		expect(screen.getByText('Unclaimed')).toBeTruthy();
		expect(screen.queryByText('Disabled')).toBeNull();
		expect(document.body.textContent).not.toContain('unclaimed-1234567890ab');

		await fireEvent.click(unclaimedBtn);
		expect(oncreateunclaimed).toHaveBeenCalledWith(mediaUser);
	});

	it('renders the same-server overwrite warning on its own non-truncated warning Tag instead of inside truncated metadata', () => {
		authStore.localEnabled = true;
		const mediaUser: UserSummaryDto = {
			id: 'mu-alex-jf',
			serverId: 'srv-jf',
			serverName: 'Home Jellyfin',
			serverType: 'jellyfin',
			externalUserId: 'jf-1',
			username: 'alex_jf',
			displayName: 'Alexandria Verylongname',
			hasCustomDisplayName: false,
			isAdmin: false,
			lastSeenAtMs: 1_700_000_000_000,
			totalPlays: 4,
			totalWatchDurationSec: 200,
			isStreaming: false,
			activeStreamCount: 0,
			trackingIgnored: false
		};
		const existingMediaUserOnSameServer: UserSummaryDto = {
			...mediaUser,
			id: 'mu-other-jf',
			username: 'other_jf',
			displayName: 'Other JF'
		};
		const existingAccount: AccountResponse = {
			id: 'acc-alex',
			username: 'alex',
			email: 'alexandria.verylongemail@example.com',
			displayName: 'Alex',
			role: 'USER',
			roleMode: 'MANUAL',
			disabled: false,
			authProvider: 'LOCAL',
			linkedMediaUserIds: ['mu-other-jf'],
			mediaUserLinkMode: 'MANUAL',
			createdAtMs: 1_000,
			updatedAtMs: 1_000
		};

		render(LinkMediaUserSheet, {
			props: {
				open: true,
				mediaUser,
				accounts: [existingAccount],
				mediaUsers: [mediaUser, existingMediaUserOnSameServer],
				onselectaccount: vi.fn(),
				oncreateaccount: vi.fn(),
				oncreateunclaimed: vi.fn()
			}
		});

		const warningTag = screen.getByText('Replaces Home Jellyfin link').closest('[data-badge="tag"]');
		expect(warningTag).toBeTruthy();
		expect(warningTag?.className).toContain('bg-warning-soft');
		expect(warningTag?.className).toContain('whitespace-normal');
		expect(warningTag?.closest('p.truncate')).toBeNull();
	});
});
