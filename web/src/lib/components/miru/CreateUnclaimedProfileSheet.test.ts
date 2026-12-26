import { afterEach, describe, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { api } from '$api/client';
import { shouldAutoFocusInput } from '$lib/utils';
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
		trackingIgnored: false,
		...overrides
	};
}

describe('CreateUnclaimedProfileSheet', () => {
	afterEach(() => {
		cleanup();
		vi.restoreAllMocks();
	});

	it('swaps same-server picks on 1 click, excludes already-linked users, and posts to /api/v1/admin/accounts/unclaimed', async () => {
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

		// Initial media user is pre-selected as a whole-card button (zero checkboxes); clicking Bob P swaps the Plex pick in 1 click
		expect(screen.queryAllByRole('checkbox')).toHaveLength(0);
		const alexPlexCard = screen.getByRole('button', { name: /Alex P/i }) as HTMLButtonElement;
		const bobPlexCard = screen.getByRole('button', { name: /Bob P/i }) as HTMLButtonElement;
		const alexJfCard = screen.getByRole('button', { name: /Alex J/i }) as HTMLButtonElement;
		expect(alexPlexCard.getAttribute('aria-pressed')).toBe('true');
		expect(bobPlexCard.disabled).toBe(false);

		await fireEvent.click(bobPlexCard);
		expect(alexPlexCard.getAttribute('aria-pressed')).toBe('false');
		expect(bobPlexCard.getAttribute('aria-pressed')).toBe('true');

		// Swap back to Alex P and also select Jellyfin profile
		await fireEvent.click(alexPlexCard);
		expect(alexPlexCard.getAttribute('aria-pressed')).toBe('true');
		expect(bobPlexCard.getAttribute('aria-pressed')).toBe('false');

		await fireEvent.click(alexJfCard);
		expect(alexJfCard.getAttribute('aria-pressed')).toBe('true');
		const nameInput = screen.getByPlaceholderText('e.g. Alex');
		await fireEvent.input(nameInput, { target: { value: 'Alex Family' } });

		await fireEvent.click(screen.getByRole('button', { name: 'Create Viewer Profile' }));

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

	it('skips auto-focusing the display name input on coarse-pointer (touch) devices', async () => {
		const originalMatchMedia = window.matchMedia;
		window.matchMedia = vi.fn().mockImplementation((query: string) => ({
			matches: query === '(pointer: coarse)',
			media: query,
			onchange: null,
			addListener: vi.fn(),
			removeListener: vi.fn(),
			addEventListener: vi.fn(),
			removeEventListener: vi.fn(),
			dispatchEvent: vi.fn()
		}));

		try {
			expect(shouldAutoFocusInput()).toBe(false);
			render(CreateUnclaimedProfileSheet, {
				props: {
					open: true,
					accounts: [],
					mediaUsers: [
						makeMediaUser({
							id: 'mu-alex-plex',
							serverId: 'srv-plex',
							serverName: 'Home Plex',
							serverType: 'PLEX',
							username: 'alex',
							displayName: 'Alex P'
						})
					]
				}
			});

			const nameInput = screen.getByPlaceholderText('e.g. Alex');
			await waitFor(() => expect(screen.getByRole('dialog')).toBeTruthy());
			expect(document.activeElement).not.toBe(nameInput);
		} finally {
			window.matchMedia = originalMatchMedia;
		}
	});

	it('keeps Submit enabled, validates Display Name and media selection with focus and ARIA wiring (F22, F25)', async () => {
		const postSpy = vi.spyOn(api, 'POST');
		const mediaUsers = [
			makeMediaUser({
				id: 'mu-1',
				serverId: 'srv-plex',
				serverName: 'Home Plex',
				serverType: 'plex',
				username: 'alex_plex',
				displayName: 'Alex P'
			})
		];
		render(CreateUnclaimedProfileSheet, {
			props: {
				open: true,
				accounts: [],
				mediaUsers
			}
		});

		const dialog = screen.getByRole('dialog', { name: 'Create Viewer Profile' });
		expect(dialog.querySelector('[data-sheet-drag-handle]')).toBeTruthy();

		const submitBtn = screen.getByRole('button', { name: 'Create Viewer Profile' }) as HTMLButtonElement;
		expect(submitBtn.disabled).toBe(false);

		// Clicking Submit with empty Display Name shows error and focuses Display Name input
		await fireEvent.click(submitBtn);
		const nameInput = screen.getByLabelText('Display Name') as HTMLInputElement;
		expect(screen.getByRole('alert').textContent).toContain('Enter a display name');
		expect(nameInput.getAttribute('aria-invalid')).toBe('true');
		expect(nameInput.getAttribute('aria-describedby')).toContain('create-unclaimed-error');
		expect(document.activeElement).toBe(nameInput);

		// Filling Display Name without selecting a media user shows link error and focuses picker control
		await fireEvent.input(nameInput, { target: { value: 'Alex Family' } });
		await fireEvent.click(submitBtn);
		expect(screen.getByRole('alert').textContent).toContain('Select at least one media-server user');
		const mediaBtn = screen.getByRole('button', { name: /Alex P/ });
		await waitFor(() => expect(document.activeElement).toBe(mediaBtn));
		expect(postSpy).not.toHaveBeenCalled();
	});

	it('dismisses confirmDiscardOpen on second Escape and restores focus (F15)', async () => {
		const mediaUsers = [
			makeMediaUser({
				id: 'mu-1',
				serverId: 'srv-plex',
				serverName: 'Home Plex',
				serverType: 'plex',
				username: 'alex_plex',
				displayName: 'Alex P'
			})
		];
		render(CreateUnclaimedProfileSheet, {
			props: {
				open: true,
				accounts: [],
				mediaUsers
			}
		});

		const nameInput = screen.getByLabelText('Display Name') as HTMLInputElement;
		nameInput.focus();
		await fireEvent.input(nameInput, { target: { value: 'Draft Profile' } });

		await fireEvent.keyDown(nameInput, { key: 'Escape' });
		const keepEditing = await screen.findByRole('button', { name: 'Keep editing' });
		await waitFor(() => expect(document.activeElement).toBe(keepEditing));

		await fireEvent.keyDown(keepEditing, { key: 'Escape' });
		await waitFor(() => expect(screen.queryByRole('button', { name: 'Keep editing' })).toBeNull());
		await waitFor(() => expect(document.activeElement).toBe(nameInput));
	});
});
