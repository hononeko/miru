<script lang="ts">
	import { tick } from 'svelte';
	import X from '@lucide/svelte/icons/x';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type {
		AccountResponse,
		MiruRole,
		UpdateAccountRequest,
		UpdateUserTrackingResponse,
		UserSummaryDto
	} from '$api/types';
	import Button from '$components/ui/Button.svelte';
	import ConfirmDialog from '$components/ui/ConfirmDialog.svelte';
	import SegmentedControl, { type SegmentOption } from '$components/ui/SegmentedControl.svelte';
	import Sheet, { type SheetCloseReason } from '$components/ui/Sheet.svelte';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import IgnoreTrackingConfirmDialog from './IgnoreTrackingConfirmDialog.svelte';
	import ManageAccountActionsTab from './ManageAccountActionsTab.svelte';
	import ManageAccountLinksTab from './ManageAccountLinksTab.svelte';
	import ManageAccountProfileTab from './ManageAccountProfileTab.svelte';
	import ManageAccountSecurityTab from './ManageAccountSecurityTab.svelte';
	import ProxiedImage from './ProxiedImage.svelte';
	import {
		accountLabel,
		deleteAccountDescription,
		deleteAccountGuardReason,
		disableToggleGuardReason,
		formatAccountUpdateNotice,
		formatAuthProviderLabel,
		isNoAuthAccount,
		isUnclaimedAccount,
		roleChangeGuardReason,
		roleChoice,
		sameIdSet,
		suggestUsernameFromMediaUser
	} from '$lib/accounts';
	import { modalBanner } from '$lib/motion';
	import { invalidateMiruQueries, queryKeys } from '$lib/query/createMiruQuery.svelte';
	import { formatTrackingToggleNotice, sortByServerOrder } from '$lib/trackingIgnore';
	import { authStore } from '$stores/auth.svelte';
	import { serversStore } from '$stores/servers.svelte';
	import { streamsStore } from '$stores/streams.svelte';
	import { shouldAutoFocusInput, validatePassword } from '$lib/utils';

	type ManageTab = 'profile' | 'links' | 'security' | 'actions';

	type Props = {
		open: boolean;
		account: AccountResponse | null;
		accounts: ReadonlyArray<AccountResponse>;
		/** Unmerged per-server media users (`GET /api/v1/users?merged=false`). */
		mediaUsers: ReadonlyArray<UserSummaryDto>;
		emailLinkingEnabled?: boolean;
		/** Optional media user ID to pre-select when opening to link a viewer to this account. */
		preselectMediaUserId?: string | null;
		/** Optional initial tab when opening without a preselected media user. */
		initialTab?: ManageTab;
		/** When true, opens directly to Media Links and hides the tab strip and account/security controls. */
		linksOnly?: boolean;
		/** Called whenever the account changes (profile, role, links, status, or password). */
		onupdated?: (updated: AccountResponse, notice: string) => void | Promise<void>;
		/** Called after the account is permanently deleted. */
		ondeleted?: (deleted: AccountResponse, notice: string) => void | Promise<void>;
		/** Called after a linked media user's live tracking ignore flag changes immediately. */
		ontrackingchanged?: (result: UpdateUserTrackingResponse, notice: string) => void | Promise<void>;
	};

	let {
		open = $bindable(false),
		account,
		accounts,
		mediaUsers,
		emailLinkingEnabled = false,
		preselectMediaUserId = null,
		initialTab = 'profile',
		linksOnly = false,
		onupdated,
		ondeleted,
		ontrackingchanged
	}: Props = $props();

	let target = $state<AccountResponse | null>(null);
	let activeTab = $state<ManageTab>('profile');
	let tabTransitionClass = $state('');
	let bannerTransitionCount = $state(0);
	let manageRole = $state<MiruRole | 'AUTO'>('USER');
	let manageDisabled = $state(false);
	let manageSelfLinkLocked = $state(false);
	let managePassword = $state('');
	let showManagePassword = $state(false);
	let manageDisplayName = $state('');
	let manageImportServerId = $state('');
	let selectedMediaUserIds = $state<string[]>([]);
	let submitting = $state(false);
	let linkModeSubmitting = $state(false);
	let avatarBusy = $state(false);
	let removeAvatarOpen = $state(false);
	let profileSavedInSession = $state(false);
	let profileNotice = $state<string | null>(null);
	let formError = $state<string | null>(null);
	let invalidField = $state<'password' | 'adminConfirm' | null>(null);
	let confirmAdminPromotion = $state(false);
	let confirmDiscardOpen = $state(false);
	let confirmEmailLinkingOpen = $state(false);
	let deleteConfirmOpen = $state(false);
	let mergeConfirmOpen = $state(false);
	let trackingConfirmOpen = $state(false);
	let trackingConfirmTarget = $state<UserSummaryDto | null>(null);
	let trackingTriggerEl = $state<HTMLButtonElement | null>(null);
	let trackingBusyUserId = $state<string | null>(null);
	let trackingOverrides = $state<Record<string, boolean>>({});
	let dialogContentEl: HTMLDivElement | null = $state(null);
	let displayNameInputEl: HTMLInputElement | undefined = $state();
	let deleteTriggerEl: HTMLButtonElement | null = $state(null);
	let mergeTriggerEl: HTMLButtonElement | null = $state(null);
	let passwordInputEl: HTMLInputElement | undefined = $state();
	let adminConfirmCheckboxEl: HTMLInputElement | null = $state(null);
	let keepEditingBtnEl: HTMLButtonElement | null = $state(null);
	let bodyScrollEl: HTMLDivElement | undefined = $state();
	let actionsTabRef: { handleActivate: () => Promise<void> } | undefined = $state();
	let lastFocusedBeforeDiscard: HTMLElement | null = null;
	let initializedForKey: string | null = null;

	// Unclaimed profile activation & merge state
	let activateExpanded = $state(false);
	let activateUsername = $state('');
	let activatePassword = $state('');
	let showActivatePassword = $state(false);
	let activateEmail = $state('');
	let activateRole = $state<MiruRole>('USER');
	let activating = $state(false);
	let activateError = $state<string | null>(null);
	let activateInvalidField = $state<'username' | 'email' | 'password' | null>(null);

	let mergeExpanded = $state(false);
	let mergeTargetId = $state('');
	let mergeReplaceConflicts = $state(false);
	let mergeError = $state<string | null>(null);

	const isUnclaimed = $derived(isUnclaimedAccount(target));
	const isNoAuth = $derived(isNoAuthAccount(target));
	const hideSecurityTab = $derived(isNoAuth || authStore.authMode === 'none');
	const targetLabel = $derived(target ? accountLabel(target) : '');
	const realAccounts = $derived(
		accounts.filter((a) => !isUnclaimedAccount(a) && a.id !== target?.id)
	);
	const anyBusy = $derived(
		submitting || avatarBusy || linkModeSubmitting || activating || trackingBusyUserId !== null
	);

	const profileDirty = $derived(
		target ? manageDisplayName.trim() !== (target.displayName ?? '') : false
	);
	const linksChanged = $derived(
		target ? !sameIdSet(selectedMediaUserIds, target.linkedMediaUserIds) : false
	);
	const securityDirty = $derived.by(() => {
		if (!target || isUnclaimed || hideSecurityTab) return false;
		const canToggleSelfLinkLock = target.role !== 'ADMIN';
		return (
			manageRole !== roleChoice(target) ||
			manageDisabled !== target.disabled ||
			(canToggleSelfLinkLock && manageSelfLinkLocked !== Boolean(target.selfLinkLocked)) ||
			managePassword.length > 0
		);
	});
	const isPromotingToAdmin = $derived(
		!linksOnly &&
			target !== null &&
			!isUnclaimed &&
			!hideSecurityTab &&
			target.role !== 'ADMIN' &&
			manageRole === 'ADMIN'
	);
	const hasUnsavedDraftChanges = $derived(
		linksOnly ? linksChanged : profileDirty || linksChanged || securityDirty
	);

	const tabOptions = $derived<ReadonlyArray<SegmentOption<ManageTab>>>(
		isUnclaimed
			? [
					{ value: 'profile', label: 'Profile', dot: profileDirty, dotLabel: '(unsaved changes)' },
					{
						value: 'links',
						label: `Media Links (${selectedMediaUserIds.length})`,
						dot: linksChanged,
						dotLabel: '(unsaved changes)'
					},
					{ value: 'actions', label: 'Account & Danger' }
				]
			: hideSecurityTab
				? [
						{ value: 'profile', label: 'Profile', dot: profileDirty, dotLabel: '(unsaved changes)' },
						{
							value: 'links',
							label: `Media Links (${selectedMediaUserIds.length})`,
							dot: linksChanged,
							dotLabel: '(unsaved changes)'
						}
					]
				: [
						{ value: 'profile', label: 'Profile', dot: profileDirty, dotLabel: '(unsaved changes)' },
						{
							value: 'links',
							label: `Media Links (${selectedMediaUserIds.length})`,
							dot: linksChanged,
							dotLabel: '(unsaved changes)'
						},
						{
							value: 'security',
							label: 'Access & Security',
							dot: securityDirty,
							dotLabel: '(unsaved changes)'
						}
					]
	);

	const sheetTitle = $derived.by(() => {
		if (!target) return 'Manage Account';
		if (linksOnly) return 'Manage Media Links';
		if (isUnclaimed) return `Manage Unclaimed Profile · ${targetLabel}`;
		if (isNoAuth) return `Manage Admin Profile · ${targetLabel}`;
		return `Manage Account · ${target.displayName || target.username}`;
	});

	const sheetDescription = $derived.by(() => {
		if (linksOnly) return 'Choose the media-server profiles linked to your Miru account.';
		if (isUnclaimed) {
			return 'Links media-server users across servers without Miru sign-in. Activate or merge into a real account later.';
		}
		if (hideSecurityTab) return 'Update display name, avatar, and linked media-server profiles.';
		return 'Update profile, linked media-server users, Miru role, and account security';
	});

	const selectedMergeTarget = $derived(realAccounts.find((a) => a.id === mergeTargetId) ?? null);
	const selectedMergeTargetLabel = $derived(
		selectedMergeTarget
			? isNoAuthAccount(selectedMergeTarget)
				? accountLabel(selectedMergeTarget)
				: selectedMergeTarget.displayName || `@${selectedMergeTarget.username}`
			: ''
	);
	const mergeConflictingServerNames = $derived.by(() => {
		if (!target || !selectedMergeTarget) return [];
		const sourceServers = new Set(
			target.linkedMediaUserIds
				.map((id) => mediaUsers.find((mu) => mu.id === id)?.serverId)
				.filter((s): s is string => Boolean(s))
		);
		const names: string[] = [];
		for (const targetMuId of selectedMergeTarget.linkedMediaUserIds) {
			const mu = mediaUsers.find((m) => m.id === targetMuId);
			if (mu && sourceServers.has(mu.serverId) && !target.linkedMediaUserIds.includes(targetMuId)) {
				const label = mu.serverName || mu.serverId;
				if (!names.includes(label)) names.push(label);
			}
		}
		return names;
	});

	const mergeConfirmDescription = $derived.by(() => {
		if (!target || !selectedMergeTarget) return '';
		const conflictNote =
			mergeConflictingServerNames.length > 0
				? ` Existing links on ${mergeConflictingServerNames.join(', ')} will be replaced.`
				: '';
		return `Moves all linked media-server profiles from '${targetLabel}' into '${selectedMergeTargetLabel}' and permanently removes this unclaimed profile.${conflictNote} '${selectedMergeTargetLabel}' keeps its own display name and avatar.`;
	});

	function hasLegacyServerConflict(ids: ReadonlyArray<string>): boolean {
		const seen = new Set<string>();
		for (const id of ids) {
			const serverId = mediaUsers.find((m) => m.id === id)?.serverId;
			if (!serverId) continue;
			if (seen.has(serverId)) return true;
			seen.add(serverId);
		}
		return false;
	}

	function seedFromAccount(acc: AccountResponse, preselectId: string | null) {
		target = acc;
		manageRole = roleChoice(acc);
		manageDisabled = acc.disabled;
		manageSelfLinkLocked = Boolean(acc.selfLinkLocked);
		managePassword = '';
		showManagePassword = false;
		manageDisplayName = acc.displayName ?? '';
		const initialIds = [...acc.linkedMediaUserIds];
		let nextSelectedIds: string[];
		if (preselectId && !initialIds.includes(preselectId)) {
			const serverId = mediaUsers.find((mu) => mu.id === preselectId)?.serverId;
			const filtered = initialIds.filter(
				(x) => serverId === undefined || mediaUsers.find((mu) => mu.id === x)?.serverId !== serverId
			);
			nextSelectedIds = [...filtered, preselectId];
		} else {
			nextSelectedIds = initialIds;
		}
		selectedMediaUserIds = nextSelectedIds;
		const canUseInitialTab =
			initialTab === 'profile' ||
			initialTab === 'links' ||
			(initialTab === 'actions' && isUnclaimedAccount(acc)) ||
			(initialTab === 'security' &&
				!isUnclaimedAccount(acc) &&
				!isNoAuthAccount(acc) &&
				authStore.authMode !== 'none');
		activeTab =
			linksOnly || preselectId || hasLegacyServerConflict(nextSelectedIds)
				? 'links'
				: canUseInitialTab
					? initialTab
					: 'profile';

		const linked = mediaUsers.filter((mu) => acc.linkedMediaUserIds.includes(mu.id));
		manageImportServerId = linked[0]?.serverId ?? '';
		profileSavedInSession = false;
		profileNotice = null;
		formError = null;
		invalidField = null;
		confirmAdminPromotion = false;
		confirmDiscardOpen = false;
		confirmEmailLinkingOpen = false;
		mergeConfirmOpen = false;
		trackingConfirmOpen = false;
		trackingConfirmTarget = null;
		trackingTriggerEl = null;
		trackingBusyUserId = null;
		trackingOverrides = {};
		lastFocusedBeforeDiscard = null;
		activateExpanded = false;
		activateUsername = suggestUsernameFromMediaUser(acc.displayName ?? '');
		activatePassword = '';
		showActivatePassword = false;
		activateEmail = '';
		activateRole = 'USER';
		activateError = null;
		activateInvalidField = null;
		mergeExpanded = false;
		const firstReal = accounts.find((a) => !isUnclaimedAccount(a) && a.id !== acc.id);
		mergeTargetId = firstReal?.id ?? '';
		mergeReplaceConflicts = false;
		mergeError = null;
		tabTransitionClass = '';
		bannerTransitionCount = 0;
		removeAvatarOpen = false;
	}

	function onBannerTransitionStart() {
		bannerTransitionCount += 1;
	}

	function onBannerTransitionEnd() {
		bannerTransitionCount = Math.max(0, bannerTransitionCount - 1);
	}

	function selectTab(next: ManageTab) {
		if (next === activeTab) return;
		const prevIdx = tabOptions.findIndex((o) => o.value === activeTab);
		const nextIdx = tabOptions.findIndex((o) => o.value === next);
		tabTransitionClass =
			nextIdx > prevIdx ? 'animate-step-from-right' : 'animate-step-from-left';
		activeTab = next;
		if (bodyScrollEl) bodyScrollEl.scrollTop = 0;
	}

	$effect(() => {
		if (open && account) {
			const key = `${account.id}:${preselectMediaUserId ?? ''}`;
			if (initializedForKey !== key) {
				initializedForKey = key;
				seedFromAccount(account, preselectMediaUserId);
			}
		} else if (!open) {
			initializedForKey = null;
		}
	});

	const linkedMediaUsers = $derived.by(() => {
		const current = target;
		if (!current) return [];
		return sortByServerOrder(
			mediaUsers.filter((mu) => current.linkedMediaUserIds.includes(mu.id)),
			serversStore.servers.map((s) => s.id)
		);
	});

	$effect(() => {
		if (
			linkedMediaUsers.length > 0 &&
			!linkedMediaUsers.some((mu) => mu.serverId === manageImportServerId)
		) {
			manageImportServerId = linkedMediaUsers[0].serverId;
		} else if (linkedMediaUsers.length === 0) {
			manageImportServerId = '';
		}
	});

	const conflictingLinkUsers = $derived.by(() => {
		const byServer = new Map<string, UserSummaryDto[]>();
		for (const id of selectedMediaUserIds) {
			const mu = mediaUsers.find((m) => m.id === id);
			if (!mu) continue;
			byServer.set(mu.serverId, [...(byServer.get(mu.serverId) ?? []), mu]);
		}
		return [...byServer.values()].filter((users) => users.length > 1);
	});

	const mediaUserOwnerById = $derived.by(() => {
		const owners = new Map<string, AccountResponse>();
		for (const acc of accounts) {
			if (acc.id === target?.id) continue;
			for (const muId of acc.linkedMediaUserIds) {
				owners.set(muId, acc);
			}
		}
		return owners;
	});

	const reassignedMediaUsers = $derived.by(() => {
		const current = target;
		if (!current) return [];
		const alreadyLinked = new Set(current.linkedMediaUserIds);
		const list: Array<{ user: UserSummaryDto; owner: AccountResponse }> = [];
		for (const id of selectedMediaUserIds) {
			if (alreadyLinked.has(id)) continue;
			const owner = mediaUserOwnerById.get(id);
			const user = mediaUsers.find((m) => m.id === id);
			if (owner && user) {
				list.push({ user, owner });
			}
		}
		return list;
	});

	const roleGuard = $derived(
		roleChangeGuardReason(target, accounts, authStore.principal?.accountId)
	);
	const disableGuard = $derived(
		target ? disableToggleGuardReason(target, accounts, authStore.principal?.accountId) : null
	);
	const deleteGuard = $derived(
		deleteAccountGuardReason(target, accounts, authStore.principal?.accountId)
	);

	function resetTransientOnClose() {
		formError = null;
		invalidField = null;
		confirmAdminPromotion = false;
		activateError = null;
		activateInvalidField = null;
		mergeError = null;
		confirmDiscardOpen = false;
		confirmEmailLinkingOpen = false;
		mergeConfirmOpen = false;
		trackingConfirmOpen = false;
		trackingConfirmTarget = null;
		trackingTriggerEl = null;
		lastFocusedBeforeDiscard = null;
		managePassword = '';
		showManagePassword = false;
		activatePassword = '';
		showActivatePassword = false;
		tabTransitionClass = '';
		bannerTransitionCount = 0;
		removeAvatarOpen = false;
	}

	async function openDiscardConfirm() {
		if (!confirmDiscardOpen) {
			lastFocusedBeforeDiscard =
				document.activeElement instanceof HTMLElement ? document.activeElement : null;
			confirmDiscardOpen = true;
		}
		await tick();
		keepEditingBtnEl?.focus();
	}

	async function dismissDiscardConfirm() {
		confirmDiscardOpen = false;
		await tick();
		if (
			lastFocusedBeforeDiscard &&
			lastFocusedBeforeDiscard.isConnected &&
			dialogContentEl?.contains(lastFocusedBeforeDiscard)
		) {
			lastFocusedBeforeDiscard.focus();
		} else if (activeTab === 'profile' && displayNameInputEl) {
			displayNameInputEl.focus();
		} else {
			dialogContentEl?.focus({ preventScroll: true });
		}
		lastFocusedBeforeDiscard = null;
	}

	function requestClose() {
		if (anyBusy) return;
		if (hasUnsavedDraftChanges) {
			void openDiscardConfirm();
			return;
		}
		open = false;
		resetTransientOnClose();
	}

	function handleBeforeClose(reason: SheetCloseReason): boolean {
		if (anyBusy) return false;
		if (reason === 'escape' && confirmDiscardOpen) {
			void dismissDiscardConfirm();
			return false;
		}
		if (reason === 'outside' && confirmDiscardOpen) {
			keepEditingBtnEl?.focus();
			return false;
		}
		if (hasUnsavedDraftChanges) {
			void openDiscardConfirm();
			return false;
		}
		return true;
	}

	function handleDialogOpenChange(next: boolean) {
		if (next) {
			open = true;
			return;
		}
		open = false;
		resetTransientOnClose();
	}

	function handleDialogKeydown(e: KeyboardEvent) {
		if (
			(e.metaKey || e.ctrlKey) &&
			e.key === 'Enter' &&
			!deleteConfirmOpen &&
			!mergeConfirmOpen &&
			!confirmDiscardOpen &&
			!removeAvatarOpen &&
			!trackingConfirmOpen
		) {
			if (activeTab === 'actions' && isUnclaimed) {
				if (activateExpanded && !activating) {
					e.preventDefault();
					void actionsTabRef?.handleActivate();
					return;
				}
				if (
					mergeExpanded &&
					mergeTargetId &&
					(mergeConflictingServerNames.length === 0 || mergeReplaceConflicts)
				) {
					e.preventDefault();
					mergeConfirmOpen = true;
					return;
				}
				if (!hasUnsavedDraftChanges) return;
			}
			if (!hasUnsavedDraftChanges || conflictingLinkUsers.length > 0) return;
			const formEl = (e.currentTarget as HTMLElement | null)?.querySelector('form');
			if (formEl) {
				e.preventDefault();
				formEl.requestSubmit();
			}
		}
	}

	function toggleMediaUser(id: string) {
		confirmEmailLinkingOpen = false;
		if (selectedMediaUserIds.includes(id)) {
			selectedMediaUserIds = selectedMediaUserIds.filter((x) => x !== id);
			return;
		}
		const serverId = mediaUsers.find((mu) => mu.id === id)?.serverId;
		const onOtherServers = selectedMediaUserIds.filter(
			(x) => serverId === undefined || mediaUsers.find((mu) => mu.id === x)?.serverId !== serverId
		);
		selectedMediaUserIds = [...onOtherServers, id];
	}

	async function syncSelfPrincipalIfNeeded(accountId: string) {
		if (accountId === authStore.principal?.accountId) {
			await authStore.refreshPrincipal();
			await invalidateMiruQueries(queryKeys.selfLinkOptions());
		}
	}

	async function applyLiveAccountUpdate(
		updated: AccountResponse,
		notice: string,
		inlineNotice?: string
	) {
		// Preserve any unsaved Display Name edit the admin is currently drafting
		const displayNameWasClean = manageDisplayName.trim() === (target?.displayName ?? '');
		target = updated;
		if (displayNameWasClean) {
			manageDisplayName = updated.displayName ?? '';
		}
		if (inlineNotice) {
			profileSavedInSession = true;
			profileNotice = inlineNotice;
		}
		await syncSelfPrincipalIfNeeded(updated.id);
		await onupdated?.(updated, notice);
	}

	async function handleSave(e: SubmitEvent) {
		e.preventDefault();
		if (!target || submitting || conflictingLinkUsers.length > 0) return;
		formError = null;
		invalidField = null;
		confirmDiscardOpen = false;

		const patchBody: UpdateAccountRequest = {};
		if (!linksOnly) {
			if (!isUnclaimed && !hideSecurityTab) {
				if (manageRole !== roleChoice(target)) {
					if (manageRole === 'AUTO') patchBody.roleMode = 'AUTO';
					else patchBody.role = manageRole;
				}
				if (manageDisabled !== target.disabled) {
					patchBody.disabled = manageDisabled;
				}
				if (target.role !== 'ADMIN' && manageSelfLinkLocked !== Boolean(target.selfLinkLocked)) {
					patchBody.selfLinkLocked = manageSelfLinkLocked;
				}
			}
			const trimmedDisplayName = manageDisplayName.trim();
			const existingDisplayName = target.displayName ?? '';
			if (trimmedDisplayName !== existingDisplayName) {
				if (trimmedDisplayName.length > 0) {
					patchBody.displayName = trimmedDisplayName;
				} else if (existingDisplayName.length > 0) {
					patchBody.clearDisplayName = true;
				}
			}
			if (!isUnclaimed && !hideSecurityTab && managePassword.length > 0) {
				const pwdError = validatePassword(managePassword);
				if (pwdError) {
					formError = pwdError;
					invalidField = 'password';
					activeTab = 'security';
					await tick();
					passwordInputEl?.focus();
					return;
				}
				patchBody.password = managePassword;
			}
		}

		if (isPromotingToAdmin && !confirmAdminPromotion) {
			formError = 'Confirm the Admin role warning in Access & Security before saving.';
			invalidField = 'adminConfirm';
			activeTab = 'security';
			await tick();
			adminConfirmCheckboxEl?.focus();
			return;
		}

		const hasCoreChanges = Object.keys(patchBody).length > 0;
		const hasLinkChanges = linksChanged;
		const didResetPassword = Boolean(patchBody.password);
		const didChangeDisplayName = Boolean(patchBody.displayName || patchBody.clearDisplayName);

		if (!hasCoreChanges && !hasLinkChanges) {
			if (profileSavedInSession) {
				open = false;
				resetTransientOnClose();
			}
			return;
		}

		submitting = true;
		try {
			const before = target;
			let latest = target;
			if (hasCoreChanges) {
				latest = unwrap(
					await api.PATCH('/api/v1/admin/accounts/{id}', {
						params: { path: { id: latest.id } },
						body: patchBody
					})
				);
			}
			if (hasLinkChanges) {
				latest = unwrap(
					await api.PUT('/api/v1/admin/accounts/{id}/media-users', {
						params: { path: { id: latest.id } },
						body: { linkedMediaUserIds: selectedMediaUserIds }
					})
				);
			}
			target = latest;
			managePassword = '';
			await syncSelfPrincipalIfNeeded(latest.id);
			const updatedNotice = linksOnly
				? latest.linkedMediaUserIds.length > 0
					? `Linked ${latest.linkedMediaUserIds.length} ${latest.linkedMediaUserIds.length === 1 ? 'media server profile' : 'media server profiles'}.`
					: 'Removed all media server links.'
				: formatAccountUpdateNotice(before, latest, {
						passwordReset: didResetPassword,
						linksChanged: hasLinkChanges,
						displayNameChanged: didChangeDisplayName
					});
			await onupdated?.(latest, updatedNotice);
			open = false;
			resetTransientOnClose();
		} catch (err) {
			formError = err instanceof MiruApiError ? err.detail : 'Failed to update account';
		} finally {
			submitting = false;
		}
	}

	async function handleUseEmailLinking() {
		if (!target || linkModeSubmitting || submitting) return;
		linkModeSubmitting = true;
		formError = null;
		try {
			const updated = unwrap(
				await api.PUT('/api/v1/admin/accounts/{id}/media-user-link-mode', {
					params: { path: { id: target.id } },
					body: { mode: 'AUTO' }
				})
			);
			selectedMediaUserIds = [...updated.linkedMediaUserIds];
			await applyLiveAccountUpdate(
				updated,
				`Switched '${updated.username}' to automatic email linking.`,
				'Switched to automatic email linking.'
			);
		} catch (err) {
			formError = err instanceof MiruApiError ? err.detail : 'Failed to switch to email linking';
		} finally {
			linkModeSubmitting = false;
		}
	}

	async function handleActivated(activated: AccountResponse) {
		target = activated;
		await onupdated?.(activated, `Activated '${activated.username}' as a local account.`);
		open = false;
		resetTransientOnClose();
	}

	async function handleConfirmMerge(): Promise<string | null> {
		const current = target;
		if (!current || !isUnclaimedAccount(current) || !mergeTargetId) return null;
		mergeError = null;
		try {
			const merged = unwrap(
				await api.POST('/api/v1/admin/accounts/{id}/merge', {
					params: { path: { id: current.id } },
					body: {
						targetAccountId: mergeTargetId,
						replaceConflictingServerLinks: mergeReplaceConflicts
					}
				})
			);
			mergeConfirmOpen = false;
			mergeExpanded = false;
			await syncSelfPrincipalIfNeeded(merged.id);
			await onupdated?.(
				merged,
				`Merged '${accountLabel(current)}' into '${merged.displayName || merged.username}'.`
			);
			open = false;
			resetTransientOnClose();
			return null;
		} catch (err) {
			return err instanceof MiruApiError ? err.detail : 'Failed to merge unclaimed profile';
		}
	}

	async function applyTrackingUpdate(
		mediaUser: UserSummaryDto,
		trackingIgnored: boolean
	): Promise<string | null> {
		trackingBusyUserId = mediaUser.id;
		formError = null;
		profileNotice = null;
		try {
			const res = unwrap(
				await api.PUT('/api/v1/users/{id}/tracking', {
					params: { path: { id: mediaUser.id } },
					body: { trackingIgnored }
				})
			);
			trackingOverrides = { ...trackingOverrides, [mediaUser.id]: res.trackingIgnored };
			const notice = formatTrackingToggleNotice({
				label: mediaUser.displayName || mediaUser.username,
				serverName: mediaUser.serverName,
				trackingIgnored: res.trackingIgnored,
				discardedStreamCount: res.discardedStreamCount
			});
			profileSavedInSession = true;
			profileNotice = notice;
			if (ontrackingchanged) {
				await ontrackingchanged(res, notice);
			} else {
				await invalidateMiruQueries('users:', 'user:', 'admin:console', 'admin:guardrails');
				if (res.discardedStreamCount > 0 && !streamsStore.isLive) {
					void streamsStore.refresh().catch(() => {});
				}
			}
			return null;
		} catch (err) {
			const message = err instanceof MiruApiError ? err.detail : 'Failed to update tracking setting';
			if (!trackingIgnored) {
				formError = message;
			}
			return message;
		} finally {
			trackingBusyUserId = null;
		}
	}

	function handleRequestToggleTracking(
		mediaUser: UserSummaryDto,
		nextIgnored: boolean,
		triggerEl: HTMLButtonElement | null
	) {
		if (trackingBusyUserId !== null || submitting) return;
		if (nextIgnored) {
			trackingConfirmTarget = mediaUser;
			trackingTriggerEl = triggerEl;
			trackingConfirmOpen = true;
			return;
		}
		void applyTrackingUpdate(mediaUser, false);
	}

	async function handleConfirmIgnoreTracking(): Promise<string | null> {
		const mu = trackingConfirmTarget;
		if (!mu) return null;
		return applyTrackingUpdate(mu, true);
	}

	const trackingConfirmActiveStreamCount = $derived.by(() => {
		const mu = trackingConfirmTarget;
		if (!mu) return 0;
		if (streamsStore.isLive) {
			return streamsStore.streams.filter((s) => s.user.id === mu.id).length;
		}
		return mu.activeStreamCount ?? 0;
	});

	async function handleConfirmDelete(): Promise<string | null> {
		const current = target;
		if (!current) return null;
		try {
			const res = await api.DELETE('/api/v1/admin/accounts/{id}', {
				params: { path: { id: current.id } }
			});
			if (res.error) throw new MiruApiError(res.response.status, res.error);
		} catch (err) {
			return err instanceof MiruApiError ? err.detail : 'Failed to delete account';
		}
		deleteConfirmOpen = false;
		open = false;
		resetTransientOnClose();
		const deleteNotice = isUnclaimedAccount(current)
			? `Deleted unclaimed profile '${accountLabel(current)}'.`
			: `Deleted account '${current.username}'.`;
		await ondeleted?.(current, deleteNotice);
		return null;
	}
</script>

<Sheet
	{open}
	onOpenChange={handleDialogOpenChange}
	onBeforeClose={handleBeforeClose}
	busy={anyBusy}
	ignoreOutsideAndEscape={deleteConfirmOpen || mergeConfirmOpen || removeAvatarOpen || trackingConfirmOpen}
	desktopLayout="center"
	smoothBodyResize={bannerTransitionCount === 0}
	title={sheetTitle}
	titleClass="leading-snug sm:truncate"
	description={sheetDescription}
	descriptionClass="hidden sm:block"
	contentClass="md:h-auto md:w-[min(760px,calc(100vw-2rem))]"
	bodyClass="overflow-x-hidden"
	footerClass="flex-col py-3 sm:flex-row sm:items-center sm:justify-between"
	onsubmit={handleSave}
	novalidate
	onkeydown={handleDialogKeydown}
	onOpenAutoFocus={(e) => {
		if (!shouldAutoFocusInput()) {
			e.preventDefault();
			dialogContentEl?.focus({ preventScroll: true });
			return;
		}
		if (activeTab === 'profile' && displayNameInputEl) {
			e.preventDefault();
			displayNameInputEl.focus();
			return;
		}
		e.preventDefault();
		dialogContentEl?.focus({ preventScroll: true });
	}}
	bind:contentRef={dialogContentEl}
	bind:bodyScrollRef={bodyScrollEl}
>
	{#snippet headerLeading()}
		{#if target}
			<ProxiedImage
				src={target.avatarUrl}
				alt=""
				fallbackLabel={targetLabel}
				variant="avatar"
				width={40}
				height={40}
				eager
				class="mt-0.5 h-10 w-10 shrink-0 text-sm"
			/>
		{/if}
	{/snippet}

	{#snippet headerMeta()}
		{#if target}
			<div class="mt-2 flex flex-wrap items-center gap-1.5">
				{#if isUnclaimed}
					<Tag tone="neutral">Unclaimed</Tag>
					<Tag tone="neutral">No Miru sign-in</Tag>
				{:else if isNoAuth}
					<Tag tone="primary">Miru Admin</Tag>
					<Tag tone="neutral">No-auth</Tag>
				{:else}
					<Tag tone="neutral">@{target.username}</Tag>
					<Tag tone={target.authProvider === 'OIDC' ? 'accent' : 'neutral'}>
						{formatAuthProviderLabel(target.authProvider)}
					</Tag>
					<Tag tone={target.role === 'ADMIN' ? 'primary' : 'neutral'}>
						{target.role === 'ADMIN' ? 'Miru Admin' : 'Miru User'}
					</Tag>
					{#if target.disabled}
						<StatusBadge tone="danger">Disabled</StatusBadge>
					{/if}
					{#if target.selfLinkLocked}
						<StatusBadge tone="warning">Self-link locked</StatusBadge>
					{/if}
				{/if}
			</div>
		{/if}
	{/snippet}

	{#snippet headerExtra()}
		{#if target && !linksOnly}
			<SegmentedControl
				role="tablist"
				idPrefix="manage-account"
				options={tabOptions}
				value={activeTab}
				onchange={selectTab}
				label="Manage account sections"
			/>
		{/if}
	{/snippet}

	{#snippet banner()}
		{#if confirmDiscardOpen}
			<div
				transition:modalBanner={{ duration: 200 }}
				onintrostart={onBannerTransitionStart}
				onintroend={onBannerTransitionEnd}
				onoutrostart={onBannerTransitionStart}
				onoutroend={onBannerTransitionEnd}
				role="alert"
				class="flex shrink-0 flex-wrap items-center justify-between gap-2 border-b border-warning/40 bg-warning-soft px-5 py-2.5 text-xs"
			>
				<span class="font-heading font-semibold text-warning">
					{linksOnly ? 'Discard unsaved media link changes?' : 'Discard unsaved changes to this account?'}
				</span>
				<div class="flex items-center gap-2">
					<Button
						bind:ref={keepEditingBtnEl}
						type="button"
						variant="ghost"
						size="sm"
						onclick={() => void dismissDiscardConfirm()}
						class="min-h-11 sm:min-h-8"
					>
						Keep editing
					</Button>
					<Button
						type="button"
						variant="destructive"
						size="sm"
						onclick={() => {
							confirmDiscardOpen = false;
							open = false;
							resetTransientOnClose();
						}}
						class="min-h-11 sm:min-h-8"
					>
						Discard
					</Button>
				</div>
			</div>
		{/if}

		{#if formError}
			<div
				id="manage-account-error"
				transition:modalBanner={{ duration: 220 }}
				onintrostart={onBannerTransitionStart}
				onintroend={onBannerTransitionEnd}
				onoutrostart={onBannerTransitionStart}
				onoutroend={onBannerTransitionEnd}
				role="alert"
				class="flex shrink-0 items-center justify-between gap-2 border-b border-danger/40 bg-danger-soft px-5 py-2.5 text-xs text-danger"
			>
				<span>{formError}</span>
				<button
					type="button"
					aria-label="Dismiss error"
					onclick={() => {
						formError = null;
						invalidField = null;
					}}
					class="-mr-2 inline-flex h-11 w-11 shrink-0 cursor-pointer items-center justify-center rounded-md text-danger/80 hover:bg-danger/10 hover:text-danger focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring sm:mr-0 sm:h-7 sm:w-7"
				>
					<X class="h-3.5 w-3.5" />
				</button>
			</div>
		{/if}

		{#if profileNotice}
			<div
				transition:modalBanner={{ duration: 220 }}
				onintrostart={onBannerTransitionStart}
				onintroend={onBannerTransitionEnd}
				onoutrostart={onBannerTransitionStart}
				onoutroend={onBannerTransitionEnd}
				role="status"
				class="flex shrink-0 items-center justify-between gap-2 border-b border-success/40 bg-success-soft px-5 py-2.5 text-xs text-success"
			>
				<span class="min-w-0 text-pretty">{profileNotice}</span>
				<button
					type="button"
					aria-label="Dismiss notice"
					onclick={() => {
						profileNotice = null;
					}}
					class="-mr-2 inline-flex h-11 w-11 shrink-0 cursor-pointer items-center justify-center rounded-md text-success/80 hover:bg-success/10 hover:text-success focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring sm:mr-0 sm:h-7 sm:w-7"
				>
					<X class="h-3.5 w-3.5" />
				</button>
			</div>
		{/if}
	{/snippet}

	{#if target}
		{#if activeTab === 'profile'}
			<ManageAccountProfileTab
				{target}
				{isUnclaimed}
				{isNoAuth}
				{linkedMediaUsers}
				{submitting}
				{tabTransitionClass}
				bind:manageDisplayName
				bind:manageImportServerId
				bind:avatarBusy
				bind:removeAvatarOpen
				bind:displayNameInputRef={displayNameInputEl}
				onAvatarSaved={applyLiveAccountUpdate}
				onError={(msg) => (formError = msg)}
			/>
		{:else if activeTab === 'links'}
			<ManageAccountLinksTab
				{target}
				{targetLabel}
				{isUnclaimed}
				{linksOnly}
				{emailLinkingEnabled}
				{preselectMediaUserId}
				{linksChanged}
				{linkedMediaUsers}
				{trackingOverrides}
				{trackingBusyUserId}
				{mediaUsers}
				{selectedMediaUserIds}
				{mediaUserOwnerById}
				{conflictingLinkUsers}
				{reassignedMediaUsers}
				{submitting}
				{linkModeSubmitting}
				bind:confirmEmailLinkingOpen
				{tabTransitionClass}
				onToggleMediaUser={toggleMediaUser}
				onToggleTracking={handleRequestToggleTracking}
				onUseEmailLinking={handleUseEmailLinking}
				{onBannerTransitionStart}
				{onBannerTransitionEnd}
			/>
		{:else if activeTab === 'security' && !isUnclaimed && !hideSecurityTab}
			<ManageAccountSecurityTab
				{target}
				{roleGuard}
				{disableGuard}
				{deleteGuard}
				{isPromotingToAdmin}
				{submitting}
				{tabTransitionClass}
				bind:manageRole
				bind:manageDisabled
				bind:manageSelfLinkLocked
				bind:managePassword
				bind:showManagePassword
				bind:confirmAdminPromotion
				bind:invalidField
				bind:passwordInputRef={passwordInputEl}
				bind:adminConfirmCheckboxRef={adminConfirmCheckboxEl}
				bind:deleteTriggerRef={deleteTriggerEl}
				onRequestDelete={() => (deleteConfirmOpen = true)}
			/>
		{:else if activeTab === 'actions' && isUnclaimed}
			<ManageAccountActionsTab
				bind:this={actionsTabRef}
				{target}
				{realAccounts}
				{mergeConflictingServerNames}
				{hasUnsavedDraftChanges}
				{submitting}
				{deleteGuard}
				{tabTransitionClass}
				bind:activateExpanded
				bind:activateUsername
				bind:activatePassword
				bind:showActivatePassword
				bind:activateEmail
				bind:activateRole
				bind:activating
				bind:activateError
				bind:activateInvalidField
				bind:mergeExpanded
				bind:mergeTargetId
				bind:mergeReplaceConflicts
				bind:mergeError
				bind:mergeTriggerRef={mergeTriggerEl}
				bind:deleteTriggerRef={deleteTriggerEl}
				onActivated={handleActivated}
				onRequestMerge={() => (mergeConfirmOpen = true)}
				onRequestDelete={() => (deleteConfirmOpen = true)}
				{onBannerTransitionStart}
				{onBannerTransitionEnd}
			/>
		{/if}
	{/if}

	{#snippet footer()}
		<span class="inline-flex items-center gap-1.5 text-xs text-fg-muted">
			{#if conflictingLinkUsers.length > 0}
				<span aria-hidden="true" class="h-1.5 w-1.5 shrink-0 rounded-full bg-warning"></span>
				<span class="text-warning">Resolve server link conflict to save</span>
			{:else if activeTab === 'actions' && isUnclaimed && !hasUnsavedDraftChanges}
				{#if profileSavedInSession}
					<span aria-hidden="true" class="h-1.5 w-1.5 shrink-0 rounded-full bg-success"></span>
					<span class="font-medium text-success">Changes saved</span>
				{:else}
					Actions on this tab take effect immediately
				{/if}
			{:else if activeTab === 'actions' && isUnclaimed && hasUnsavedDraftChanges}
				<span aria-hidden="true" class="h-1.5 w-1.5 shrink-0 rounded-full bg-primary"></span>
				<span class="font-medium text-fg-secondary">Unsaved profile or link changes</span>
			{:else if hasUnsavedDraftChanges}
				<span aria-hidden="true" class="h-1.5 w-1.5 shrink-0 rounded-full bg-primary"></span>
				<span class="font-medium text-fg-secondary">Unsaved changes</span>
			{:else if profileSavedInSession}
				<span aria-hidden="true" class="h-1.5 w-1.5 shrink-0 rounded-full bg-success"></span>
				<span class="font-medium text-success">Changes saved</span>
			{:else}
				No unsaved changes
			{/if}
		</span>

		<div class="flex items-center justify-end gap-2">
			{#if (activeTab === 'actions' && isUnclaimed && !hasUnsavedDraftChanges) || (profileSavedInSession && !hasUnsavedDraftChanges)}
				<Button
					type="button"
					variant="secondary"
					size="sm"
					disabled={anyBusy}
					onclick={() => {
						open = false;
						resetTransientOnClose();
					}}
					class="min-h-11 sm:min-h-8"
				>
					{profileSavedInSession ? 'Done' : 'Close'}
				</Button>
			{:else}
				<Button
					type="button"
					variant="ghost"
					size="sm"
					disabled={anyBusy}
					onclick={requestClose}
					class="min-h-11 sm:min-h-8"
				>
					Cancel
				</Button>
				<Button
					type="submit"
					variant="primary"
					size="sm"
					disabled={submitting || !hasUnsavedDraftChanges || conflictingLinkUsers.length > 0}
					class="min-h-11 sm:min-h-8"
				>
					{submitting
						? 'Saving…'
						: linksOnly
							? 'Save media links'
							: isUnclaimed
								? 'Save Profile Changes'
								: 'Save Account Changes'}
				</Button>
			{/if}
		</div>
	{/snippet}
</Sheet>

<ConfirmDialog
	bind:open={deleteConfirmOpen}
	onOpenChange={(next) => {
		deleteConfirmOpen = next;
	}}
	id={`delete-account-${target?.id ?? 'none'}`}
	title={isUnclaimed
		? `Delete unclaimed profile '${targetLabel}'?`
		: `Delete account '${target?.username ?? ''}'?`}
	description={target ? deleteAccountDescription(target) : ''}
	confirmLabel={isUnclaimed ? 'Delete unclaimed profile' : 'Delete account'}
	busyLabel="Deleting…"
	holdToConfirm
	onconfirm={handleConfirmDelete}
	returnFocusTo={deleteTriggerEl}
/>

<ConfirmDialog
	bind:open={mergeConfirmOpen}
	onOpenChange={(next) => {
		mergeConfirmOpen = next;
	}}
	id={`merge-account-${target?.id ?? 'none'}`}
	title={`Merge '${targetLabel}' into '${selectedMergeTargetLabel}'?`}
	description={mergeConfirmDescription}
	confirmLabel="Merge into account"
	busyLabel="Merging…"
	holdToConfirm
	onconfirm={handleConfirmMerge}
	returnFocusTo={mergeTriggerEl}
/>

<IgnoreTrackingConfirmDialog
	bind:open={trackingConfirmOpen}
	onOpenChange={(next) => {
		trackingConfirmOpen = next;
	}}
	id={`manage-account-ignore-${trackingConfirmTarget?.id ?? 'none'}`}
	targetName={trackingConfirmTarget
		? trackingConfirmTarget.displayName || trackingConfirmTarget.username
		: ''}
	serverId={trackingConfirmTarget?.serverId ?? null}
	serverType={trackingConfirmTarget?.serverType ?? null}
	serverName={trackingConfirmTarget?.serverName ?? null}
	activeStreamCount={trackingConfirmActiveStreamCount}
	onconfirm={handleConfirmIgnoreTracking}
	returnFocusTo={trackingTriggerEl}
/>
