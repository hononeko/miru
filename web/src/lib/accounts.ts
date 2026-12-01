import type { AccountResponse, MiruRole } from '$api/types';

export function countActiveAdmins(accounts: ReadonlyArray<AccountResponse>): number {
	return accounts.filter((a) => a.role === 'ADMIN' && !a.disabled).length;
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

/** Suggests a valid Miru username derived from a media-server username. */
export function suggestUsernameFromMediaUser(raw: string): string {
	const cleaned = raw
		.trim()
		.toLowerCase()
		.replace(/[^a-z0-9._-]+/g, '_')
		.replace(/^[._-]+|[._-]+$/g, '');
	return cleaned.length >= 3 ? cleaned.slice(0, 64) : '';
}
