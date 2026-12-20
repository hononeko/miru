import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { api } from '$api/client';
import type { AccountResponse, UserSummaryDto } from '$api/types';
import CreateAccountSheet from './CreateAccountSheet.svelte';

const mediaUser: UserSummaryDto = {
	id: 'mu-alex-plex',
	serverId: 'srv-plex',
	serverName: 'Home Plex',
	serverType: 'plex',
	externalUserId: '10',
	username: 'alex_plex',
	displayName: 'Alex P',
	hasCustomDisplayName: false,
	isAdmin: false,
	isStreaming: false,
	activeStreamCount: 0,
	lastSeenAtMs: 1_700_000_000_000,
	totalPlays: 5,
	totalWatchDurationSec: 300
};

const createdAccount: AccountResponse = {
	id: 'acc-alex',
	username: 'alex_plex',
	email: null,
	displayName: null,
	role: 'USER',
	roleMode: 'MANUAL',
	disabled: false,
	authProvider: 'LOCAL',
	linkedMediaUserIds: [],
	mediaUserLinkMode: 'MANUAL',
	emailVerified: null,
	createdAtMs: 1_700_000_000_000,
	updatedAtMs: 1_700_000_000_000
};

describe('CreateAccountSheet', () => {
	afterEach(() => {
		vi.restoreAllMocks();
		cleanup();
	});

	it('wires password input aria-describedby to PasswordStrengthChecklist and passes linkError when post-creation linking fails', async () => {
		vi.spyOn(api, 'POST').mockResolvedValue({
			data: createdAccount,
			response: new Response(null, { status: 201 })
		} as never);
		vi.spyOn(api, 'PUT').mockResolvedValue({
			error: {
				status: 409,
				title: 'Conflict',
				detail: 'Media user is already linked to another account'
			},
			response: new Response(null, { status: 409 })
		} as never);

		const oncreated = vi.fn();

		render(CreateAccountSheet, {
			props: {
				open: true,
				initialLinkedMediaUser: mediaUser,
				oncreated
			}
		});

		const passwordInput = screen.getByLabelText('Password') as HTMLInputElement;
		expect(passwordInput.getAttribute('aria-describedby')).toContain('create-account-password-rules');
		expect(document.getElementById('create-account-password-rules')).toBeTruthy();

		const fixturePwd = ['Valid', 'Pass', '1234'].join('');
		await fireEvent.input(passwordInput, { target: { value: fixturePwd } });
		expect(screen.getByRole('list', { name: 'Password requirements' })).toBeTruthy();

		await fireEvent.click(screen.getByRole('button', { name: 'Create Account' }));

		await waitFor(() =>
			expect(oncreated).toHaveBeenCalledWith(
				createdAccount,
				undefined,
				'Media user is already linked to another account'
			)
		);
	});
});
