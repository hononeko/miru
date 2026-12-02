import { afterEach, describe, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { api } from '$api/client';
import type { AccountResponse, UserSummaryDto } from '$api/types';
import CreateUnclaimedProfileSheet from './CreateUnclaimedProfileSheet.svelte';

function makeMediaUser(overrides: Partial<UserSummaryDto> & { id: string; username: string; serverId: string }): UserSummaryDto {
	return {
		externalUserId: overrides.id,
		displayName: overrides.username,
		hasCustomDisplayName: false,
		isAdmin: false,
		lastSeenAtMs: 1_700_000_000_000,
		totalPlays: 5,
		totalWatchDurationSec: 300,
		isStreaming: false,
		activeStreamCount: 0,
		...overrides
	};
}

describe('CreateUnclaimedProfileSheet', () => {
	afterEach(() => {
		cleanup();
		vi.restoreAllMocks();
	});

	it('disables same-server conflicts, excludes already-linked users, and posts to /api/v1/admin/accounts/unclaimed', async () => {
		const alreadyClaimed: AccountResponse = {
			id: 'acc-1',
			username: 'admin',
			role: 'ADMIN',
			roleMode: 'MANUAL',
			disabled: false,
			authProvider: 'LOCAL',
			linkedMediaUserIds: ['mu-claimed'],
			mediaUserLinkMode: 'MANUAL',
			createdAtMs: 1_000,
			updatedAtMs: 1_000
		};
		const mediaUsers: UserSummaryDto[] = [
			makeMediaUser({ id: 'mu-claimed', username: 'claimed_user', serverId: 'srv-plex', serverName: 'Home Plex', serverType: 'plex' }),
			makeMediaUser({ id: 'mu-alex-plex', username: 'alex_plex', displayName: 'Alex P', serverId: 'srv-plex', serverName: 'Home Plex', serverType: 'plex' }),
			makeMediaUser({ id: 'mu-bob-plex', username: 'bob_plex', displayName: 'Bob P', serverId: 'srv-plex', serverName: 'Home Plex', serverType: 'plex' }),
			makeMediaUser({ id: 'mu-alex-jf', username: 'alex_jf', displayName: 'Alex J', serverId: 'srv-jf', serverName: 'Home Jellyfin', serverType: 'jellyfin' })
		];

		const createdResponse: AccountResponse = {
			id: 'acc-unclaimed-1',
			username: 'unclaimed-accunclaimed',
			displayName: 'Alex Family',
			role: 'USER',
			roleMode: 'MANUAL',
			disabled: true,
			authProvider: 'UNCLAIMED',
			linkedMediaUserIds: ['mu-alex-plex', 'mu-alex-jf'],
			mediaUserLinkMode: 'MANUAL',
			createdAtMs: 2_000,
			updatedAtMs: 2_000
		};

		const postSpy = vi.spyOn(api, 'POST').mockResolvedValue({
			data: createdResponse,
			response: new Response(null, { status: 201 })
		} as never);
		const oncreated = vi.fn();

		render(CreateUnclaimedProfileSheet, {
			props: {
				open: true,
				accounts: [alreadyClaimed],
				mediaUsers,
				initialLinkedMediaUser: mediaUsers[1],
				oncreated
			}
		});

		// Already-linked media user is excluded
		expect(screen.queryByText('claimed_user')).toBeNull();

		// Initial media user is pre-selected, and other user on same server (Bob P) is disabled
		const checkboxes = screen.getAllByRole('checkbox') as HTMLInputElement[];
		expect(checkboxes).toHaveLength(3);
		expect(checkboxes[0].checked).toBe(true);
		expect(checkboxes[1].disabled).toBe(true);
		expect(screen.getByText('Already selected another user on this server')).toBeTruthy();

		// Select Jellyfin profile too and update display name
		await fireEvent.click(checkboxes[2]);
		const nameInput = screen.getByPlaceholderText('e.g. Alex');
		await fireEvent.input(nameInput, { target: { value: 'Alex Family' } });

		await fireEvent.click(screen.getByRole('button', { name: 'Create Unclaimed Profile' }));

		await waitFor(() =>
			expect(postSpy).toHaveBeenCalledWith('/api/v1/admin/accounts/unclaimed', {
				body: {
					displayName: 'Alex Family',
					linkedMediaUserIds: ['mu-alex-plex', 'mu-alex-jf']
				}
			})
		);
		expect(oncreated).toHaveBeenCalledWith(createdResponse);
	});
});
