import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { api } from '$api/client';
import type { AccountResponse, UserSummaryDto } from '$api/types';
import { testPassword, testWeakPassword } from '$testing/testCredentials';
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
	totalWatchDurationSec: 300,
	trackingIgnored: false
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

		const fixturePwd = testPassword();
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

	it('dismisses confirmDiscardOpen on second Escape and moves focus between Keep editing and previous control (F15)', async () => {
		render(CreateAccountSheet, {
			props: {
				open: true
			}
		});

		const dialog = screen.getByRole('dialog', { name: 'Create Local Account' });
		expect(dialog.querySelector('[data-sheet-drag-handle]')).toBeTruthy();

		const usernameInput = screen.getByLabelText(/Username/i) as HTMLInputElement;
		usernameInput.focus();
		await fireEvent.input(usernameInput, { target: { value: 'draft_user' } });

		// First Escape opens discard banner and moves focus to "Keep editing"
		await fireEvent.keyDown(usernameInput, { key: 'Escape' });
		const keepEditing = await screen.findByRole('button', { name: 'Keep editing' });
		await waitFor(() => expect(document.activeElement).toBe(keepEditing));

		// Second Escape dismisses discard banner back to editing and restores focus
		await fireEvent.keyDown(keepEditing, { key: 'Escape' });
		await waitFor(() => expect(screen.queryByRole('button', { name: 'Keep editing' })).toBeNull());
		await waitFor(() => expect(document.activeElement).toBe(usernameInput));
	});

	it('validates username format, email, and password with hint and focus on first invalid field (F22)', async () => {
		const postSpy = vi.spyOn(api, 'POST');
		render(CreateAccountSheet, {
			props: {
				open: true
			}
		});

		const usernameInput = screen.getByLabelText(/Username/i) as HTMLInputElement;
		const emailInput = screen.getByLabelText(/Email/i) as HTMLInputElement;
		const passwordInput = screen.getByLabelText('Password') as HTMLInputElement;

		expect(usernameInput.getAttribute('aria-describedby')).toContain('create-account-username-hint');
		expect(screen.getByText(/3–64 characters/)).toBeTruthy();

		// Too-short username focuses username input
		await fireEvent.input(usernameInput, { target: { value: 'ab' } });
		await fireEvent.click(screen.getByRole('button', { name: 'Create Account' }));
		expect(screen.getByRole('alert').textContent).toContain('3–64 characters');
		expect(usernameInput.getAttribute('aria-invalid')).toBe('true');
		expect(document.activeElement).toBe(usernameInput);

		// Invalid email focuses email input
		await fireEvent.input(usernameInput, { target: { value: 'valid_user' } });
		await fireEvent.input(emailInput, { target: { value: 'not-an-email' } });
		await fireEvent.click(screen.getByRole('button', { name: 'Create Account' }));
		expect(screen.getByRole('alert').textContent).toContain('valid email');
		expect(emailInput.getAttribute('aria-invalid')).toBe('true');
		expect(document.activeElement).toBe(emailInput);

		// Weak password focuses password input
		await fireEvent.input(emailInput, { target: { value: 'valid@example.com' } });
		await fireEvent.input(passwordInput, { target: { value: testWeakPassword() } });
		await fireEvent.click(screen.getByRole('button', { name: 'Create Account' }));
		expect(passwordInput.getAttribute('aria-invalid')).toBe('true');
		expect(document.activeElement).toBe(passwordInput);
		expect(postSpy).not.toHaveBeenCalled();
	});

	it('offers collapsible Link media-server user picker for USER role and links on submit while preserving F4 partial-error handling (F17)', async () => {
		const postSpy = vi.spyOn(api, 'POST').mockResolvedValue({
			data: createdAccount,
			response: new Response(null, { status: 201 })
		} as never);
		const putSpy = vi.spyOn(api, 'PUT').mockResolvedValue({
			data: { ...createdAccount, linkedMediaUserIds: [mediaUser.id] },
			response: new Response(null, { status: 200 })
		} as never);
		const oncreated = vi.fn();

		render(CreateAccountSheet, {
			props: {
				open: true,
				accounts: [],
				mediaUsers: [mediaUser],
				oncreated
			}
		});

		const pickerToggle = screen.getByRole('button', { name: /Link media-server user/i });
		expect(pickerToggle.getAttribute('aria-expanded')).toBe('false');

		// Switching role to Admin hides the optional media-user picker
		await fireEvent.click(screen.getByRole('radio', { name: 'Admin' }));
		expect(screen.queryByRole('button', { name: /Link media-server user/i })).toBeNull();

		// Switching back to User reveals it again
		await fireEvent.click(screen.getByRole('radio', { name: 'User' }));
		const reopenedToggle = screen.getByRole('button', { name: /Link media-server user/i });
		await fireEvent.click(reopenedToggle);
		expect(reopenedToggle.getAttribute('aria-expanded')).toBe('true');

		const mediaBtn = screen.getByRole('button', { name: /Alex P/ });
		await fireEvent.click(mediaBtn);

		await fireEvent.input(screen.getByLabelText(/Username/i), { target: { value: 'alex_plex' } });
		await fireEvent.input(screen.getByLabelText('Password'), {
			target: { value: testPassword() }
		});
		await fireEvent.click(screen.getByRole('button', { name: 'Create Account' }));

		await waitFor(() => {
			expect(postSpy).toHaveBeenCalledTimes(1);
			expect(putSpy).toHaveBeenCalledWith('/api/v1/admin/accounts/{id}/media-users', {
				params: { path: { id: 'acc-alex' } },
				body: { linkedMediaUserIds: ['mu-alex-plex'] }
			});
			expect(oncreated).toHaveBeenCalledWith(
				expect.objectContaining({ id: 'acc-alex', linkedMediaUserIds: ['mu-alex-plex'] }),
				'Alex P',
				undefined
			);
		});
	});
});
