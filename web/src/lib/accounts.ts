import type { AccountResponse, MiruRole } from '$api/types';

type AccountProviderLike = { authProvider?: string | null };
type AccountLabelLike = AccountProviderLike & {
	displayName?: string | null;
	username: string;
};

export function isUnclaimedAccount(acc: AccountProviderLike | null | undefined): boolean {
	return acc?.authProvider?.toUpperCase() === 'UNCLAIMED';
}

export function isNoAuthAccount(acc: AccountProviderLike | null | undefined): boolean {
	return acc?.authProvider?.toUpperCase() === 'NONE';
}

export function accountLabel(acc: AccountLabelLike): string {
	if (isUnclaimedAccount(acc)) {
		return acc.displayName?.trim() || 'Unclaimed profile';
	}
	if (isNoAuthAccount(acc)) {
		return acc.displayName?.trim() || 'Admin';
	}
	return acc.displayName?.trim() || acc.username;
}

export function countActiveAdmins(accounts: ReadonlyArray<AccountResponse>): number {
	return accounts.filter((a) => !isUnclaimedAccount(a) && a.role === 'ADMIN' && !a.disabled).length;
}

export function isSelfAccount(
	acc: AccountResponse | null,
	principalAccountId: string | null | undefined
): boolean {
	return acc !== null && Boolean(principalAccountId) && acc.id === principalAccountId;
}

export function isLastActiveAdmin(
	acc: AccountResponse | null,
	accounts: ReadonlyArray<AccountResponse>
): boolean {
	return acc !== null && acc.role === 'ADMIN' && !acc.disabled && countActiveAdmins(accounts) <= 1;
}

export function disableToggleGuardReason(
	acc: AccountResponse,
	accounts: ReadonlyArray<AccountResponse>,
	principalAccountId: string | null | undefined
): string | null {
	if (isSelfAccount(acc, principalAccountId)) return 'Cannot disable your own account';
	if (!acc.disabled && isLastActiveAdmin(acc, accounts)) {
		return 'Cannot disable the last active admin account';
	}
	return null;
}

export function roleChangeGuardReason(
	acc: AccountResponse | null,
	accounts: ReadonlyArray<AccountResponse>,
	principalAccountId: string | null | undefined
): string | null {
	if (!acc) return null;
	if (isSelfAccount(acc, principalAccountId)) return 'Cannot demote your own account';
	if (isLastActiveAdmin(acc, accounts)) return 'Cannot demote the last active admin account';
	return null;
}

export function deleteAccountGuardReason(
	acc: AccountResponse | null,
	accounts: ReadonlyArray<AccountResponse>,
	principalAccountId: string | null | undefined
): string | null {
	if (!acc) return null;
	if (isSelfAccount(acc, principalAccountId)) return 'Cannot delete your own account';
	if (isLastActiveAdmin(acc, accounts)) return 'Cannot delete the last active admin account';
	return null;
}

export function deleteAccountDescription(acc: AccountResponse): string {
	if (isUnclaimedAccount(acc)) {
		return 'Unlinks these media servers into separate viewers. Playback history is kept.';
	}
	return `Permanently deletes ${acc.username}'s login, active sessions, and API keys. Their synced playback history stays intact.${
		acc.authProvider === 'OIDC' ? ' They can sign in with SSO again, as a new account.' : ''
	}`;
}

export function roleChoice(acc: AccountResponse): MiruRole | 'AUTO' {
	return acc.authProvider === 'OIDC' && acc.roleMode === 'AUTO' ? 'AUTO' : acc.role;
}

export function sameIdSet(a: ReadonlyArray<string>, b: ReadonlyArray<string>): boolean {
	if (a.length !== b.length) return false;
	const setA = new Set(a);
	return b.every((id) => setA.has(id));
}

const USERNAME_REGEX = /^[A-Za-z0-9._-]+$/;
const SIMPLE_EMAIL_REGEX = /^[^\s@]+@[^\s@]+\.[^\s@]+$/;
export const MIN_USERNAME_LENGTH = 3;
export const MAX_USERNAME_LENGTH = 64;
export const USERNAME_FORMAT_HINT = '3–64 characters: letters, numbers, ".", "_", or "-"';

export function formatAuthProviderLabel(authProvider: string | null | undefined): string {
	switch (authProvider?.toUpperCase()) {
		case 'LOCAL':
			return 'Local';
		case 'OIDC':
			return 'SSO';
		case 'NONE':
			return 'No-auth';
		case 'UNCLAIMED':
			return 'Unclaimed';
		default:
			return authProvider?.trim() || 'Unknown';
	}
}

export function formatExternalUserId(id: string): string {
	return id.length > 10 ? `${id.slice(0, 8)}…` : id;
}

export function validateAccountUsername(raw: string): string | null {
	const trimmed = raw.trim();
	if (!trimmed) {
		return 'Enter a username for this account.';
	}
	if (trimmed.length < MIN_USERNAME_LENGTH || trimmed.length > MAX_USERNAME_LENGTH) {
		return `Username must be ${MIN_USERNAME_LENGTH}–${MAX_USERNAME_LENGTH} characters.`;
	}
	if (!USERNAME_REGEX.test(trimmed)) {
		return 'Username may only contain letters, numbers, ".", "_", and "-".';
	}
	if (/^__miru_/i.test(trimmed)) {
		return 'Usernames starting with "__miru_" are reserved.';
	}
	return null;
}

export function validateAccountEmail(raw: string): string | null {
	const trimmed = raw.trim();
	if (!trimmed) return null;
	if (!SIMPLE_EMAIL_REGEX.test(trimmed)) {
		return 'Enter a valid email address or leave it blank.';
	}
	return null;
}

export function formatAccountUpdateNotice(
	before: AccountResponse,
	after: AccountResponse,
	options: {
		passwordReset?: boolean;
		linksChanged?: boolean;
		displayNameChanged?: boolean;
	} = {}
): string {
	if (isUnclaimedAccount(after)) {
		return `Updated unclaimed profile '${accountLabel(after)}'.`;
	}
	if (isNoAuthAccount(after)) {
		return `Updated admin profile '${accountLabel(after)}'.`;
	}

	const outcomes: string[] = [];
	const roleChanged = before.role !== after.role || before.roleMode !== after.roleMode;
	if (roleChanged) {
		if (after.roleMode === 'AUTO') {
			outcomes.push('role set to follow SSO groups');
		} else if (after.role === 'ADMIN') {
			outcomes.push('promoted to Admin');
		} else {
			outcomes.push('role changed to User');
		}
	}

	const becameDisabled = !before.disabled && after.disabled;
	const becameEnabled = before.disabled && !after.disabled;
	const selfLinkLockChanged = Boolean(before.selfLinkLocked) !== Boolean(after.selfLinkLocked);
	const passwordReset = Boolean(options.passwordReset);

	if (becameDisabled && passwordReset) {
		outcomes.push('account disabled, password reset, and active sessions revoked');
	} else if (becameDisabled) {
		outcomes.push('account disabled and active sessions revoked');
	} else {
		if (becameEnabled) {
			outcomes.push('account re-enabled');
		}
		if (passwordReset) {
			outcomes.push('password reset and active sessions revoked');
		}
	}
	if (selfLinkLockChanged) {
		outcomes.push(
			after.selfLinkLocked ? 'self-service linking locked' : 'self-service linking unlocked'
		);
	}

	if (outcomes.length > 0) {
		return `Updated account '${after.username}': ${outcomes.join('; ')}.`;
	}
	if (options.linksChanged && !options.displayNameChanged) {
		return `Updated media links for '${after.username}'.`;
	}
	if (options.displayNameChanged && !options.linksChanged) {
		return `Updated display name for '${after.username}'.`;
	}
	return `Updated account '${after.username}'.`;
}

/** Suggests a valid Miru username derived from a media-server username. */
export function suggestUsernameFromMediaUser(raw: string): string {
	const cleaned = raw
		.trim()
		.toLowerCase()
		.replace(/[^a-z0-9._-]+/g, '_')
		.replace(/^[._-]+|[._-]+$/g, '');
	return cleaned.length >= 3 ? cleaned.slice(0, 64) : '';
}

const PENDING_USERS_NOTICE_KEY = 'miru.users.pendingNotice';

/** Persists a one-shot status notice when redirecting back to `/users` (e.g. after deleting the active profile). */
export function setPendingUsersNotice(notice: string): void {
	const trimmed = notice.trim();
	if (!trimmed || typeof sessionStorage === 'undefined') return;
	try {
		sessionStorage.setItem(PENDING_USERS_NOTICE_KEY, trimmed);
	} catch {
		// Ignore storage unavailability
	}
}

/** Reads and clears any pending one-shot notice for `/users`. */
export function consumePendingUsersNotice(): string | null {
	if (typeof sessionStorage === 'undefined') return null;
	try {
		const raw = sessionStorage.getItem(PENDING_USERS_NOTICE_KEY);
		sessionStorage.removeItem(PENDING_USERS_NOTICE_KEY);
		return raw?.trim() || null;
	} catch {
		return null;
	}
}
