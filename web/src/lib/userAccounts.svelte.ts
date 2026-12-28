import { api, unwrap } from '$api/client';
import type { AccountResponse, UserSummaryDto } from '$api/types';
import { createLazyComponent } from '$lib/lazyComponent.svelte';
import { queryKeys, setMiruQueryData } from '$lib/query/createMiruQuery.svelte';

export type ManageTab = 'profile' | 'links' | 'security' | 'actions';

export interface ActionNotice {
	tone: 'success' | 'warning';
	message: string;
	finishLinking?: {
		account: AccountResponse;
		mediaUserId: string | null;
	};
	undoAction?: {
		label: string;
		onclick: (triggerEl: HTMLButtonElement) => void;
	};
}

export interface AccountsCacheSnapshot {
	accounts: AccountResponse[];
	emailLinkingEnabled: boolean;
	unmergedMediaUsers: UserSummaryDto[];
}

export const loadCreateAccountSheet = () => import('$components/miru/CreateAccountSheet.svelte');
export const loadCreateUnclaimedProfileSheet = () =>
	import('$components/miru/CreateUnclaimedProfileSheet.svelte');
export const loadManageAccountSheet = () => import('$components/miru/ManageAccountSheet.svelte');
export const loadLinkMediaUserSheet = () => import('$components/miru/LinkMediaUserSheet.svelte');
export const loadIgnoreTrackingConfirmDialog = () =>
	import('$components/miru/IgnoreTrackingConfirmDialog.svelte');

export async function fetchAccountsMetaSnapshot(
	signal?: AbortSignal
): Promise<AccountsCacheSnapshot> {
	const [accRes, unmergedRes] = await Promise.all([
		api.GET('/api/v1/admin/accounts', { signal }),
		api.GET('/api/v1/users', { params: { query: { merged: false, includeStats: false } }, signal })
	]);
	const accData = unwrap(accRes);
	const unmergedData = unwrap(unmergedRes);
	return {
		accounts: Array.isArray(accData.accounts) ? accData.accounts : [],
		emailLinkingEnabled: accData.emailLinkingEnabled ?? false,
		unmergedMediaUsers: Array.isArray(unmergedData.users) ? unmergedData.users : []
	};
}

export function upsertAccountInMetaCache(account: AccountResponse): void {
	setMiruQueryData<AccountsCacheSnapshot>(queryKeys.usersAccountsMeta(), (prev) => {
		if (!prev) return null;
		const exists = prev.accounts.some((a) => a.id === account.id);
		return {
			...prev,
			accounts: exists
				? prev.accounts.map((a) => (a.id === account.id ? account : a))
				: [...prev.accounts, account]
		};
	});
}

export function patchAccountInMetaCache(account: AccountResponse): void {
	setMiruQueryData<AccountsCacheSnapshot>(queryKeys.usersAccountsMeta(), (prev) =>
		prev
			? {
					...prev,
					accounts: prev.accounts.map((a) => (a.id === account.id ? account : a))
				}
			: null
	);
}

export function buildAccountCreatedNotice(
	created: AccountResponse,
	pendingMediaUser: UserSummaryDto | null,
	fallbackName: string,
	linkedLabel?: string,
	linkError?: string
): ActionNotice {
	if (linkError) {
		const targetName = pendingMediaUser
			? pendingMediaUser.displayName || pendingMediaUser.username
			: fallbackName;
		const pendingMediaUserId = pendingMediaUser
			? (pendingMediaUser.linkedProfiles?.[0]?.userId ?? pendingMediaUser.id)
			: null;
		return {
			tone: 'warning',
			message: `Created account '${created.username}', but linking to ${targetName} failed: ${linkError}`,
			finishLinking: {
				account: created,
				mediaUserId: pendingMediaUserId
			}
		};
	}
	return {
		tone: 'success',
		message: linkedLabel
			? `Created account '${created.username}' and linked it to ${linkedLabel}.`
			: `Created account '${created.username}'.`
	};
}

/** Shared lazy loaders for account/profile management sheets and tracking-ignore dialog. */
export function createUserManagementSheetLoaders() {
	return {
		createAccountSheet: createLazyComponent(loadCreateAccountSheet),
		createUnclaimedProfileSheet: createLazyComponent(loadCreateUnclaimedProfileSheet),
		manageAccountSheet: createLazyComponent(loadManageAccountSheet),
		linkMediaUserSheet: createLazyComponent(loadLinkMediaUserSheet),
		ignoreTrackingConfirmDialog: createLazyComponent(loadIgnoreTrackingConfirmDialog)
	};
}
