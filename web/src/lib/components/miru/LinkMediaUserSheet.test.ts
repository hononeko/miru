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
			activeStreamCount: 0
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

		expect(screen.getByRole('button', { name: /Create Local Account for Alex J/ })).toBeTruthy();
		const unclaimedBtn = screen.getByRole('button', { name: /Create Unclaimed Profile for Alex J/ });
		expect(unclaimedBtn).toBeTruthy();

		// Existing unclaimed row shows neutral Unclaimed tag, never Disabled, never synthetic username
		expect(screen.getByText('Alex Family')).toBeTruthy();
		expect(screen.getByText('Unclaimed')).toBeTruthy();
		expect(screen.queryByText('Disabled')).toBeNull();
		expect(document.body.textContent).not.toContain('unclaimed-1234567890ab');

		await fireEvent.click(unclaimedBtn);
		expect(oncreateunclaimed).toHaveBeenCalledWith(mediaUser);
	});
});
