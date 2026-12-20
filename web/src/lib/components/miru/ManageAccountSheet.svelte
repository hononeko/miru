<script lang="ts">
	import { tick } from 'svelte';
	import { Dialog, Popover } from 'bits-ui';
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import Download from '@lucide/svelte/icons/download';
	import Eye from '@lucide/svelte/icons/eye';
	import EyeOff from '@lucide/svelte/icons/eye-off';
	import GitMerge from '@lucide/svelte/icons/git-merge';
	import Info from '@lucide/svelte/icons/info';
	import Trash2 from '@lucide/svelte/icons/trash-2';
	import Upload from '@lucide/svelte/icons/upload';
	import UserCheck from '@lucide/svelte/icons/user-check';
	import X from '@lucide/svelte/icons/x';
	import { api, MiruApiError, unwrap, uploadBinaryAvatar, validateAvatarFile } from '$api/client';
	import type {
		AccountResponse,
		MiruRole,
		UpdateAccountRequest,
		UserSummaryDto
	} from '$api/types';
	import Button, { buttonVariants } from '$components/ui/Button.svelte';
	import Checkbox from '$components/ui/Checkbox.svelte';
	import Confirmation from '$components/ui/Confirmation.svelte';
	import ConfirmDialog from '$components/ui/ConfirmDialog.svelte';
	import OverlayScrollbar from '$components/ui/OverlayScrollbar.svelte';
	import SegmentedControl, { type SegmentOption } from '$components/ui/SegmentedControl.svelte';
	import Select from '$components/ui/Select.svelte';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Switch from '$components/ui/Switch.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import MediaUserPicker from './MediaUserPicker.svelte';
	import PasswordStrengthChecklist from './PasswordStrengthChecklist.svelte';
	import ProxiedImage from './ProxiedImage.svelte';
	import {
		USERNAME_FORMAT_HINT,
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
		suggestUsernameFromMediaUser,
		validateAccountEmail,
		validateAccountUsername
	} from '$lib/accounts';
	import { sheetDrag } from '$lib/actions/sheetDrag';
	import { smoothResize } from '$lib/actions/smoothResize';
	import { optimizeAvatarFile, validateAvatarSourceFile } from '$lib/avatarUpload';
	import { modalBanner } from '$lib/motion';
	import { authStore } from '$stores/auth.svelte';
	import { cn, shouldAutoFocusInput, validatePassword } from '$lib/utils';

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
		ondeleted
	}: Props = $props();

	let target = $state<AccountResponse | null>(null);
	let activeTab = $state<ManageTab>('profile');
	let tabTransitionClass = $state('');
	let bannerTransitionCount = $state(0);
	let manageRole = $state<MiruRole | 'AUTO'>('USER');
	let manageDisabled = $state(false);
	let managePassword = $state('');
	let showManagePassword = $state(false);
	let manageDisplayName = $state('');
	let manageImportServerId = $state('');
	let selectedMediaUserIds = $state<string[]>([]);
	let submitting = $state(false);
	let linkModeSubmitting = $state(false);
	let avatarBusy = $state(false);
	let avatarDragOver = $state(false);
	let removeAvatarOpen = $state(false);
	let removeAvatarError = $state<string | null>(null);
	let profileSavedInSession = $state(false);
	let profileNotice = $state<string | null>(null);
	let formError = $state<string | null>(null);
	let invalidField = $state<'password' | 'adminConfirm' | null>(null);
	let confirmAdminPromotion = $state(false);
	let confirmDiscardOpen = $state(false);
	let confirmEmailLinkingOpen = $state(false);
	let deleteConfirmOpen = $state(false);
	let mergeConfirmOpen = $state(false);
	let dialogContentEl: HTMLDivElement | null = $state(null);
	let overlayEl: HTMLDivElement | null = $state(null);
	let removeAvatarPopoverEl: HTMLDivElement | null = $state(null);
	let displayNameInputEl: HTMLInputElement | undefined = $state();
	let deleteTriggerEl: HTMLButtonElement | null = $state(null);
	let mergeTriggerEl: HTMLButtonElement | null = $state(null);
	let passwordInputEl: HTMLInputElement | undefined = $state();
	let adminConfirmCheckboxEl: HTMLInputElement | null = $state(null);
	let keepEditingBtnEl: HTMLButtonElement | null = $state(null);
	let bodyScrollEl: HTMLDivElement | undefined = $state();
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
	let activateUsernameInputEl: HTMLInputElement | undefined = $state();
	let activateEmailInputEl: HTMLInputElement | undefined = $state();
	let activatePasswordInputEl: HTMLInputElement | undefined = $state();

	$effect(() => {
		if (!dialogContentEl) return;
		const drag = sheetDrag(dialogContentEl, {
			getOverlay: () => overlayEl,
			onDismiss: () => requestClose()
		});
		return () => drag.destroy();
	});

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
		submitting || avatarBusy || linkModeSubmitting || activating
	);

	const profileDirty = $derived(
		target ? manageDisplayName.trim() !== (target.displayName ?? '') : false
	);
	const linksChanged = $derived(
		target ? !sameIdSet(selectedMediaUserIds, target.linkedMediaUserIds) : false
	);
	const securityDirty = $derived.by(() => {
		if (!target || isUnclaimed || hideSecurityTab) return false;
		return (
			manageRole !== roleChoice(target) ||
			manageDisabled !== target.disabled ||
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

	const selectedMergeTarget = $derived(
		realAccounts.find((a) => a.id === mergeTargetId) ?? null
	);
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
			(initialTab === 'security' && !isUnclaimedAccount(acc) && !isNoAuthAccount(acc) && authStore.authMode !== 'none');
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
		avatarDragOver = false;
		removeAvatarOpen = false;
		removeAvatarError = null;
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
			nextIdx > prevIdx ? 'animate-slide-from-right' : 'animate-slide-from-left';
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
		return mediaUsers.filter((mu) => current.linkedMediaUserIds.includes(mu.id));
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

	/** Media users picked together on one server, which saving would refuse; only links made before this rule. */
	const conflictingLinkUsers = $derived.by(() => {
		const byServer = new Map<string, UserSummaryDto[]>();
		for (const id of selectedMediaUserIds) {
			const mu = mediaUsers.find((m) => m.id === id);
			if (!mu) continue;
			byServer.set(mu.serverId, [...(byServer.get(mu.serverId) ?? []), mu]);
		}
		return [...byServer.values()].filter((users) => users.length > 1);
	});

	/** Map of mediaUserId -> another account that currently owns it (helps clarify server links). */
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

	/** Newly selected media users currently owned by another Miru account or unclaimed profile. */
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
		lastFocusedBeforeDiscard = null;
		managePassword = '';
		showManagePassword = false;
		activatePassword = '';
		showActivatePassword = false;
		tabTransitionClass = '';
		bannerTransitionCount = 0;
		avatarDragOver = false;
		removeAvatarOpen = false;
		removeAvatarError = null;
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

	function handleDialogOpenChange(next: boolean) {
		if (next) {
			open = true;
			return;
		}
		requestClose();
	}

	function handleActivateKeydown(e: KeyboardEvent) {
		if (e.key === 'Enter' && !e.metaKey && !e.ctrlKey && !e.shiftKey && !e.altKey) {
			e.preventDefault();
			e.stopPropagation();
			void handleActivate();
		}
	}

	function handleDialogKeydown(e: KeyboardEvent) {
		if (
			(e.metaKey || e.ctrlKey) &&
			e.key === 'Enter' &&
			!deleteConfirmOpen &&
			!mergeConfirmOpen &&
			!confirmDiscardOpen &&
			!removeAvatarOpen
		) {
			if (activeTab === 'actions' && isUnclaimed) {
				if (activateExpanded && !activating) {
					e.preventDefault();
					void handleActivate();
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

	async function uploadAvatarFile(file: File) {
		const current = target;
		if (!current || avatarBusy) return;
		formError = null;
		const sourceValidationMsg = validateAvatarSourceFile(file);
		if (sourceValidationMsg) {
			formError = sourceValidationMsg;
			return;
		}
		avatarBusy = true;
		try {
			const preparedFile = await optimizeAvatarFile(file);
			const validationMsg = validateAvatarFile(preparedFile);
			if (validationMsg) {
				formError = validationMsg;
				return;
			}
			const updated = await uploadBinaryAvatar<AccountResponse>(
				`/api/v1/admin/accounts/${encodeURIComponent(current.id)}/avatar`,
				preparedFile
			);
			await applyLiveAccountUpdate(
				updated,
				`Updated avatar for '${updated.username}'.`,
				'Avatar uploaded and saved.'
			);
		} catch (err) {
			formError = err instanceof MiruApiError ? err.detail : 'Failed to upload avatar';
		} finally {
			avatarBusy = false;
		}
	}

	function handleAvatarFileSelected(e: Event) {
		const input = e.currentTarget as HTMLInputElement;
		const file = input.files?.[0];
		input.value = '';
		if (!file) return;
		void uploadAvatarFile(file);
	}

	function handleAvatarDragOver(e: DragEvent) {
		if (avatarBusy) return;
		e.preventDefault();
		avatarDragOver = true;
	}

	function handleAvatarDragLeave(e: DragEvent) {
		if (
			e.currentTarget instanceof HTMLElement &&
			e.relatedTarget instanceof Node &&
			e.currentTarget.contains(e.relatedTarget)
		) {
			return;
		}
		avatarDragOver = false;
	}

	function handleAvatarDrop(e: DragEvent) {
		e.preventDefault();
		avatarDragOver = false;
		if (avatarBusy) return;
		const file = e.dataTransfer?.files?.[0];
		if (!file) return;
		void uploadAvatarFile(file);
	}

	function handleRemoveAvatarOpenChange(next: boolean) {
		if (avatarBusy) return;
		removeAvatarOpen = next;
		removeAvatarError = null;
	}

	async function handleRemoveAvatar() {
		const current = target;
		if (!current || avatarBusy) return;
		formError = null;
		removeAvatarError = null;
		avatarBusy = true;
		try {
			const updated = unwrap(
				await api.DELETE('/api/v1/admin/accounts/{id}/avatar', {
					params: { path: { id: current.id } }
				})
			);
			removeAvatarOpen = false;
			await applyLiveAccountUpdate(
				updated,
				`Removed custom avatar for '${updated.username}'.`,
				'Custom avatar removed and saved.'
			);
		} catch (err) {
			removeAvatarError = err instanceof MiruApiError ? err.detail : 'Failed to remove avatar';
		} finally {
			avatarBusy = false;
		}
	}

	async function handleImportAvatar() {
		const current = target;
		if (!current || !manageImportServerId || avatarBusy || submitting) return;
		formError = null;
		avatarBusy = true;
		try {
			const updated = unwrap(
				await api.PATCH('/api/v1/admin/accounts/{id}', {
					params: { path: { id: current.id } },
					body: { importAvatarFromServerId: manageImportServerId }
				})
			);
			const server = linkedMediaUsers.find((mu) => mu.serverId === manageImportServerId);
			const from = server?.serverName || manageImportServerId;
			await applyLiveAccountUpdate(
				updated,
				`Imported the avatar from the server for '${updated.username}'.`,
				`Avatar imported from ${from} and saved.`
			);
		} catch (err) {
			formError =
				err instanceof MiruApiError ? err.detail : 'Failed to import the avatar from the server';
		} finally {
			avatarBusy = false;
		}
	}

	async function handleActivate() {
		const current = target;
		if (!current || !isUnclaimedAccount(current) || activating || submitting) return;
		activateError = null;
		activateInvalidField = null;
		if (hasUnsavedDraftChanges) {
			activateError = 'Save or discard your pending profile/link changes before activating.';
			return;
		}
		const trimmedUser = activateUsername.trim();
		const usernameError = validateAccountUsername(trimmedUser);
		if (usernameError) {
			activateError = usernameError;
			activateInvalidField = 'username';
			activateUsernameInputEl?.focus();
			return;
		}
		const emailError = validateAccountEmail(activateEmail);
		if (emailError) {
			activateError = emailError;
			activateInvalidField = 'email';
			activateEmailInputEl?.focus();
			return;
		}
		const pwdError = validatePassword(activatePassword);
		if (pwdError) {
			activateError = pwdError;
			activateInvalidField = 'password';
			activatePasswordInputEl?.focus();
			return;
		}
		activating = true;
		try {
			const activated = unwrap(
				await api.POST('/api/v1/admin/accounts/{id}/activate', {
					params: { path: { id: current.id } },
					body: {
						username: trimmedUser,
						password: activatePassword,
						email: activateEmail.trim() || null,
						role: activateRole
					}
				})
			);
			target = activated;
			activatePassword = '';
			activateExpanded = false;
			await onupdated?.(activated, `Activated '${activated.username}' as a local account.`);
			open = false;
			resetTransientOnClose();
		} catch (err) {
			activateError =
				err instanceof MiruApiError ? err.detail : 'Failed to activate unclaimed profile';
		} finally {
			activating = false;
		}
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

<Dialog.Root {open} onOpenChange={handleDialogOpenChange}>
	<Dialog.Portal>
		<Dialog.Overlay
			bind:ref={overlayEl}
			class="miru-modal-backdrop fixed inset-0 z-50 data-[state=open]:animate-fade-in data-[state=closed]:animate-sheet-overlay-out md:data-[state=closed]:animate-fade-out"
		/>
		<Dialog.Content
			bind:ref={dialogContentEl}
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
			onEscapeKeydown={(e) => {
				if (deleteConfirmOpen || mergeConfirmOpen || removeAvatarOpen) return;
				if (confirmDiscardOpen) {
					e.preventDefault();
					void dismissDiscardConfirm();
					return;
				}
				if (anyBusy || hasUnsavedDraftChanges) {
					e.preventDefault();
					requestClose();
				}
			}}
			onInteractOutside={(e) => {
				if (deleteConfirmOpen || mergeConfirmOpen || removeAvatarOpen) return;
				if (anyBusy || hasUnsavedDraftChanges || confirmDiscardOpen) {
					e.preventDefault();
					if (confirmDiscardOpen) {
						keepEditingBtnEl?.focus();
					} else {
						requestClose();
					}
				}
			}}
			class="fixed inset-x-0 bottom-0 z-50 flex max-h-[92dvh] flex-col overflow-hidden rounded-t-2xl border-t border-border-strong bg-surface shadow-2xl focus:outline-none data-[state=open]:animate-sheet-up data-[state=closed]:animate-sheet-down md:inset-auto md:top-1/2 md:left-1/2 md:h-auto md:max-h-[88dvh] md:w-[min(760px,calc(100vw-2rem))] md:-translate-x-1/2 md:-translate-y-1/2 md:rounded-2xl md:border md:data-[state=open]:animate-fade-in md:data-[state=closed]:animate-fade-out safe-pb"
		>
			<div
				data-sheet-drag-handle
				class="flex shrink-0 cursor-grab touch-none justify-center pt-2.5 pb-1 active:cursor-grabbing md:hidden"
			>
				<div class="h-1 w-10 rounded-full bg-border-strong"></div>
			</div>
			{#if target}
				<form onsubmit={handleSave} novalidate class="flex min-h-0 flex-1 flex-col md:flex-auto">
					<!-- Fixed Header -->
					<div class="shrink-0 border-b border-border px-5 pt-2 pb-3.5 md:pt-4">
						<div class="flex items-start justify-between gap-3">
							<div class="flex min-w-0 flex-1 items-start gap-3">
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
								<div class="min-w-0 flex-1">
									<Dialog.Title
										class="font-heading text-base leading-snug font-semibold text-fg-primary sm:truncate"
									>
										{linksOnly
											? 'Manage Media Links'
											: isUnclaimed
												? `Manage Unclaimed Profile · ${targetLabel}`
												: isNoAuth
													? `Manage Admin Profile · ${targetLabel}`
													: `Manage Account · ${target.displayName || target.username}`}
									</Dialog.Title>
									<Dialog.Description class="mt-0.5 hidden text-xs text-fg-secondary sm:block">
										{linksOnly
											? 'Choose the media-server profiles linked to your Miru account.'
											: isUnclaimed
												? 'Links media-server users across servers without Miru sign-in. Activate or merge into a real account later.'
												: hideSecurityTab
													? 'Update display name, avatar, and linked media-server profiles.'
													: 'Update profile, linked media-server users, Miru role, and account security'}
									</Dialog.Description>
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
										{/if}
									</div>
								</div>
							</div>

							<button
								type="button"
								aria-label="Close panel"
								onclick={requestClose}
								class="-mt-1 -mr-1 inline-flex h-11 w-11 shrink-0 cursor-pointer items-center justify-center rounded-lg text-fg-muted transition-[background-color,color,transform,translate,scale] duration-150 hover:bg-elevated hover:text-fg-primary active:scale-90 motion-reduce:active:scale-100 md:h-9 md:w-9 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
							>
								<X class="h-4 w-4" />
							</button>
						</div>

						{#if !linksOnly}
							<div class="mt-3">
								<SegmentedControl
									role="tablist"
									idPrefix="manage-account"
									options={tabOptions}
									value={activeTab}
									onchange={selectTab}
									label="Manage account sections"
								/>
							</div>
						{/if}
					</div>

					<!-- Unsaved Changes Discard Guard -->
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

					<!-- Error & Live-Save Notices -->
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
						<p
							transition:modalBanner={{ duration: 220 }}
							onintrostart={onBannerTransitionStart}
							onintroend={onBannerTransitionEnd}
							onoutrostart={onBannerTransitionStart}
							onoutroend={onBannerTransitionEnd}
							role="status"
							class="shrink-0 border-b border-success/40 bg-success-soft px-5 py-2.5 text-xs text-success"
						>
							{profileNotice}
						</p>
					{/if}

					<!-- Single Scrollable Workspace (Zero Nested Scrollbars, Single Aligned Spine) -->
					<div
						use:smoothResize={{ duration: 240, enabled: bannerTransitionCount === 0 }}
						class="relative flex min-h-0 flex-1 flex-col md:flex-auto"
					>
						<div
							bind:this={bodyScrollEl}
							class="miru-overlay-scroll min-h-0 flex-1 overflow-x-hidden overflow-y-auto px-5 py-4"
						>
							{#if activeTab === 'profile'}
								<div
									role="tabpanel"
									id="manage-account-panel-profile"
									aria-labelledby="manage-account-tab-profile"
									class={cn('flex flex-col gap-4', tabTransitionClass)}
								>
									<!-- Display Name -->
									<section class="flex flex-col gap-2 rounded-xl bg-elevated p-4">
										<label
											for="manage-account-display-name"
											class="font-heading text-xs font-semibold text-fg-primary"
										>
											Display Name
										</label>
										<div class="flex items-center gap-2">
											<input
												id="manage-account-display-name"
												bind:this={displayNameInputEl}
												type="text"
												maxlength={100}
												placeholder={isUnclaimed ? 'Shared viewer name' : isNoAuth ? 'Admin' : target.username}
												bind:value={manageDisplayName}
												class="min-w-0 flex-1 rounded-lg border border-input-border bg-canvas px-3 py-2 text-sm text-fg-primary placeholder:text-fg-muted focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
											/>
											{#if manageDisplayName.trim().length > 0}
												<Button
													type="button"
													variant="ghost"
													size="sm"
													onclick={() => (manageDisplayName = '')}
												>
													Clear
												</Button>
											{/if}
										</div>
										<p class="text-xs text-fg-muted text-pretty">
											Shown for this person everywhere in Miru. Leave blank to follow their media-server name.
										</p>
									</section>

									<!-- Avatar (saves immediately) -->
									<section class="flex flex-col gap-3 rounded-xl bg-elevated p-4">
										<div class="flex flex-wrap items-center justify-between gap-2">
											<span class="font-heading text-xs font-semibold text-fg-primary">Avatar</span>
											<Tag tone="neutral">Saves immediately</Tag>
										</div>
										<div
											role="group"
											aria-label="Account Avatar"
											ondragover={handleAvatarDragOver}
											ondragleave={handleAvatarDragLeave}
											ondrop={handleAvatarDrop}
											class={cn(
												'flex flex-col items-center gap-2.5 rounded-xl border border-dashed px-4 py-5 text-center transition-colors motion-reduce:transition-none',
												avatarDragOver
													? 'border-accent bg-accent-soft/40'
													: 'border-border-strong bg-canvas'
											)}
										>
											<Upload class="h-5 w-5 text-fg-muted" aria-hidden="true" />
											<div class="flex flex-wrap items-center justify-center gap-2">
												<label
													class={cn(
														buttonVariants({ variant: 'outline', size: 'sm' }),
														'focus-within:outline-2 focus-within:outline-offset-2 focus-within:outline-focus-ring',
														avatarBusy && 'pointer-events-none opacity-50'
													)}
												>
													<input
														type="file"
														accept="image/png,image/jpeg,image/webp"
														aria-label="Upload Account Avatar"
														disabled={avatarBusy}
														onchange={handleAvatarFileSelected}
														class="sr-only"
													/>
													{avatarBusy ? 'Uploading…' : 'Choose image'}
												</label>
												{#if target.hasCustomAvatar}
													<Popover.Root
														bind:open={() => removeAvatarOpen, handleRemoveAvatarOpenChange}
													>
														<Popover.Trigger>
															{#snippet child({ props })}
																<Button
																	{...props}
																	type="button"
																	variant="destructive"
																	size="sm"
																	disabled={avatarBusy}
																>
																	<Trash2 class="h-3.5 w-3.5" aria-hidden="true" />
																	Remove custom avatar
																</Button>
															{/snippet}
														</Popover.Trigger>
														<Popover.Portal>
															<Popover.Content
																bind:ref={removeAvatarPopoverEl}
																side="bottom"
																align="center"
																sideOffset={8}
																collisionPadding={12}
																aria-labelledby="manage-account-remove-avatar-title"
																aria-describedby="manage-account-remove-avatar-title-description"
																onOpenAutoFocus={(e) => {
																	const cancelBtn =
																		removeAvatarPopoverEl?.querySelector<HTMLButtonElement>(
																			'[data-confirm-cancel]'
																		);
																	if (cancelBtn) {
																		e.preventDefault();
																		cancelBtn.focus();
																	}
																}}
																class="miru-popover z-[60] w-68 max-w-[calc(100vw-1.5rem)] rounded-2xl border border-border-strong bg-surface p-3 text-fg-primary shadow-xl outline-none"
															>
																<Popover.Arrow class="text-surface" width={10} height={5} />
																<Confirmation
																	titleId="manage-account-remove-avatar-title"
																	title="Remove custom avatar?"
																	description="Removes the saved custom avatar and reverts to initials."
																	confirmLabel="Remove"
																	busyLabel="Removing…"
																	busy={avatarBusy}
																	error={removeAvatarError}
																	oncancel={() => handleRemoveAvatarOpenChange(false)}
																	onconfirm={() => void handleRemoveAvatar()}
																/>
															</Popover.Content>
														</Popover.Portal>
													</Popover.Root>
												{/if}
											</div>
											<p class="text-xs text-fg-muted">
												{#if avatarDragOver}
													Drop image to upload as the new avatar.
												{:else}
													PNG, JPEG, or WebP · up to 512 KiB (larger images are resized automatically)
												{/if}
											</p>
										</div>

										{#if linkedMediaUsers.length > 0}
											<div class="flex flex-col gap-2 border-t border-border pt-3">
												<label
													for="manage-account-import-server"
													class="font-heading text-xs font-semibold text-fg-primary"
												>
													Import avatar from server
												</label>
												<div class="flex flex-col items-stretch gap-2 sm:flex-row sm:items-center">
													<Select
														id="manage-account-import-server"
														ariaLabel="Import avatar from server"
														size="md"
														openUpOnMobile
														disabled={avatarBusy}
														options={linkedMediaUsers.map((mu) => ({
															value: mu.serverId,
															label: `${mu.serverName || mu.serverId} (${mu.displayName || mu.username})`
														}))}
														bind:value={manageImportServerId}
														class="min-w-0 text-xs font-normal sm:flex-1"
													/>
													<Button
														type="button"
														variant="outline"
														size="sm"
														disabled={avatarBusy || !manageImportServerId}
														onclick={() => void handleImportAvatar()}
														class="shrink-0"
													>
														<Download class="h-3.5 w-3.5" />
														Import Avatar
													</Button>
												</div>
											</div>
										{/if}
									</section>
								</div>
							{:else if activeTab === 'links'}
								<div
									role={linksOnly ? undefined : 'tabpanel'}
									id="manage-account-panel-links"
									aria-labelledby={linksOnly ? undefined : 'manage-account-tab-links'}
									class={cn('flex flex-col gap-3.5', tabTransitionClass)}
								>
									{#if preselectMediaUserId && linksChanged}
										{@const preselected = mediaUsers.find((mu) => mu.id === preselectMediaUserId)}
										{#if preselected}
											<div
												class="flex items-start gap-2.5 animate-fade-in rounded-xl border border-accent/35 bg-accent-soft/50 px-3.5 py-2.5 text-xs text-fg-primary"
											>
												<Info aria-hidden="true" class="mt-0.5 h-3.5 w-3.5 shrink-0 text-accent-hi" />
												<p class="text-pretty">
													Pre-selected <strong>{preselected.displayName || preselected.username}</strong> — click <strong>{isUnclaimed ? 'Save Profile Changes' : 'Save Account Changes'}</strong> below to confirm the link.
												</p>
											</div>
										{/if}
									{/if}

									{#if target.authProvider === 'OIDC' && target.role !== 'ADMIN'}
										{#if !emailLinkingEnabled}
											<div
												class="flex items-start gap-2.5 rounded-xl bg-elevated px-3.5 py-3 text-xs text-fg-secondary"
											>
												<Info aria-hidden="true" class="mt-0.5 h-3.5 w-3.5 shrink-0 text-fg-muted" />
												<p class="text-pretty">
													Automatic email linking is currently disabled, so SSO sign-in never changes these links.
												</p>
											</div>
										{:else if target.mediaUserLinkMode === 'AUTO'}
											<div
												class="flex items-start gap-2.5 rounded-xl bg-elevated px-3.5 py-3 text-xs text-fg-secondary"
											>
												<Info aria-hidden="true" class="mt-0.5 h-3.5 w-3.5 shrink-0 text-fg-muted" />
												<p class="text-pretty">
													Linked by email: matches media-server users with the same verified email on sign-in and hourly sync.
													{#if target.emailVerified === false}
														Identity provider has not verified this email, so no email links apply.
													{:else if target.emailVerified == null}
														Email is checked at next SSO sign-in.
													{/if}
													Saving a selection below switches to manual linking.
												</p>
											</div>
										{:else}
											<div class="flex flex-col gap-2.5 rounded-xl bg-elevated px-3.5 py-3">
												<div class="flex flex-col items-start gap-2.5 sm:flex-row sm:items-center sm:justify-between">
													<div class="flex min-w-0 flex-1 items-start gap-2.5">
														<Info aria-hidden="true" class="mt-0.5 h-3.5 w-3.5 shrink-0 text-fg-muted" />
														<div class="min-w-0 flex-1">
															<div class="mb-1 flex flex-wrap items-center gap-1.5">
																<span class="font-heading text-xs font-semibold text-fg-primary">
																	Manual linking
																</span>
																<Tag tone="neutral">Applies immediately</Tag>
															</div>
															<p class="text-xs text-fg-secondary text-pretty">
																Miru keeps these links as selected. Switching to email linking relinks right away if verified at last SSO sign-in.
																{#if target.emailVerified === false}
																	Email is unverified, so switching will clear current links.
																{/if}
															</p>
														</div>
													</div>
													<Button
														type="button"
														variant="outline"
														size="sm"
														disabled={linkModeSubmitting || submitting}
														onclick={() => {
															if (linksChanged) {
																confirmEmailLinkingOpen = true;
															} else {
																void handleUseEmailLinking();
															}
														}}
														class="shrink-0"
													>
														{linkModeSubmitting ? 'Switching…' : 'Link by email instead'}
													</Button>
												</div>
												{#if confirmEmailLinkingOpen && linksChanged}
													<div
														role="alert"
														class="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-warning/40 bg-warning-soft px-3 py-2 text-xs text-warning"
													>
														<span class="min-w-0 flex-1 font-medium text-pretty">
															Switching to email linking immediately discards your unsaved manual link picks.
														</span>
														<div class="flex shrink-0 items-center gap-2">
															<Button
																type="button"
																variant="ghost"
																size="sm"
																disabled={linkModeSubmitting}
																onclick={() => (confirmEmailLinkingOpen = false)}
															>
																Keep manual picks
															</Button>
															<Button
																type="button"
																variant="outline"
																size="sm"
																disabled={linkModeSubmitting}
																onclick={() => {
																	confirmEmailLinkingOpen = false;
																	void handleUseEmailLinking();
																}}
															>
																Switch to email linking
															</Button>
														</div>
													</div>
												{/if}
											</div>
										{/if}
									{/if}

									{#if conflictingLinkUsers.length > 0}
										<div
											role="alert"
											class="flex items-start gap-2.5 rounded-xl border border-warning/40 bg-warning-soft px-3.5 py-2.5 text-xs text-warning"
										>
											<AlertTriangle aria-hidden="true" class="mt-0.5 h-3.5 w-3.5 shrink-0" />
											<span class="text-pretty">
												Linked to more than one user on the same server:
												{conflictingLinkUsers
													.map((users) => users.map((mu) => mu.displayName || mu.username).join(' and '))
													.join('; ')}. Keep one per server to save.
											</span>
										</div>
									{/if}

									<div class="flex flex-col">
										{#if reassignedMediaUsers.length > 0}
											<div
												role="status"
												transition:modalBanner={{ duration: 180 }}
												onintrostart={onBannerTransitionStart}
												onintroend={onBannerTransitionEnd}
												onoutrostart={onBannerTransitionStart}
												onoutroend={onBannerTransitionEnd}
												class="pb-3.5"
											>
												<div
													class="flex items-start gap-2.5 rounded-xl border border-warning/40 bg-warning-soft px-3.5 py-2.5 text-xs text-warning"
												>
													<AlertTriangle aria-hidden="true" class="mt-0.5 h-3.5 w-3.5 shrink-0" />
													<span class="text-pretty">
														Saving will reassign
														{reassignedMediaUsers
															.map(
																({ user, owner }) =>
																	`${user.displayName || user.username} from ${isUnclaimedAccount(owner) || isNoAuthAccount(owner) ? accountLabel(owner) : `@${owner.username}`}`
															)
															.join(', ')} to {targetLabel}.
													</span>
												</div>
											</div>
										{/if}

										<div class="flex items-start justify-between gap-3">
											<p class="min-w-0 flex-1 text-xs text-fg-muted text-pretty">
												One user per server — selecting another replaces the current pick.
											</p>
											<span class="shrink-0 text-xs text-fg-muted">
												<span class="font-mono font-medium text-fg-secondary tabular-nums">{selectedMediaUserIds.length}</span>
												selected
											</span>
										</div>
									</div>

									<MediaUserPicker
										{mediaUsers}
										selectedIds={selectedMediaUserIds}
										ontoggle={toggleMediaUser}
										ownerById={mediaUserOwnerById}
									/>
								</div>
							{:else if activeTab === 'security' && !isUnclaimed && !hideSecurityTab}
								<div
									role="tabpanel"
									id="manage-account-panel-security"
									aria-labelledby="manage-account-tab-security"
									class={cn('flex flex-col gap-4', tabTransitionClass)}
								>
									<!-- Account Role -->
									<section class="flex flex-col gap-2 rounded-xl bg-elevated p-4">
										<div class="flex flex-wrap items-center justify-between gap-2">
											<span class="font-heading text-xs font-semibold text-fg-primary">
												Account Role
											</span>
											{#if target.authProvider === 'OIDC'}
												<Tag tone="neutral">
													{target.roleMode === 'MANUAL'
														? 'Role set manually'
														: 'Role from SSO groups'}
												</Tag>
											{/if}
										</div>
										<SegmentedControl
											options={target.authProvider === 'OIDC'
												? [
														{ value: 'AUTO' as const, label: 'SSO groups', disabled: roleGuard !== null },
														{ value: 'USER' as const, label: 'User', disabled: roleGuard !== null },
														{ value: 'ADMIN' as const, label: 'Admin', disabled: roleGuard !== null }
													]
												: [
														{ value: 'USER' as const, label: 'User', disabled: roleGuard !== null },
														{ value: 'ADMIN' as const, label: 'Admin', disabled: roleGuard !== null }
													]}
											value={manageRole}
											onchange={(role) => {
												manageRole = role;
												if (role !== 'ADMIN') {
													confirmAdminPromotion = false;
													if (invalidField === 'adminConfirm') invalidField = null;
												}
											}}
											label="Account role"
											fullWidth
										/>
										{#if roleGuard}
											<span class="text-xs text-fg-muted">{roleGuard}.</span>
										{:else if target.authProvider === 'OIDC'}
											<span class="text-xs text-fg-muted text-pretty">
												{manageRole === 'AUTO'
													? `Updated automatically from SSO groups on every sign-in${target.roleMode === 'AUTO' ? ` (currently ${target.role === 'ADMIN' ? 'Admin' : 'User'})` : ''}.`
													: 'Fixed manually and kept across SSO sign-ins. Sign-in still requires membership in an allowed SSO group.'}
											</span>
										{:else}
											<span class="text-xs text-fg-muted">
												{manageRole === 'ADMIN'
													? 'Full administrative access.'
													: 'Scoped to linked media-server users.'}
											</span>
										{/if}
										{#if isPromotingToAdmin}
											<div
												role="alert"
												class={cn(
													'mt-1 flex flex-col gap-2 rounded-lg border px-3 py-2.5 text-xs',
													invalidField === 'adminConfirm'
														? 'border-danger bg-danger-soft text-danger'
														: 'border-warning/40 bg-warning-soft text-warning'
												)}
											>
												<div class="flex items-start gap-2">
													<AlertTriangle aria-hidden="true" class="mt-0.5 h-3.5 w-3.5 shrink-0" />
													<p class="text-pretty">
														Promoting <strong>@{target.username}</strong> to Admin grants full access to all servers, settings, API keys, webhooks, and user accounts.
													</p>
												</div>
												<label class="flex min-h-11 cursor-pointer items-center gap-2.5 md:min-h-8">
													<Checkbox
														bind:ref={adminConfirmCheckboxEl}
														bind:checked={confirmAdminPromotion}
														aria-invalid={invalidField === 'adminConfirm' ? 'true' : undefined}
														aria-describedby={invalidField === 'adminConfirm'
															? 'manage-account-error'
															: undefined}
														onchange={() => {
															if (invalidField === 'adminConfirm') invalidField = null;
														}}
													/>
													<span class="font-medium text-pretty">
														I understand — grant full Admin access to @{target.username}
													</span>
												</label>
											</div>
										{/if}
									</section>

									<!-- Disable Account -->
									<section class="flex items-center justify-between gap-3 rounded-xl bg-elevated px-4 py-3">
										<div class="min-w-0">
											<p
												id="manage-account-disabled-label"
												class="font-heading text-xs font-semibold text-fg-primary"
											>
												Disable Account
											</p>
											<p class="mt-0.5 text-xs text-fg-muted text-pretty">
												{disableGuard ??
													'Blocks sign-in and revokes active browser sessions once saved.'}
											</p>
										</div>
										<div class="flex min-h-11 shrink-0 items-center">
											<Switch
												size="md"
												tone="danger"
												bind:checked={manageDisabled}
												disabled={disableGuard !== null && !manageDisabled}
												aria-labelledby="manage-account-disabled-label"
											/>
										</div>
									</section>

									<!-- Reset Password -->
									{#if target.authProvider === 'LOCAL'}
										<section class="flex flex-col gap-1.5 rounded-xl bg-elevated p-4">
											<label for="manage-account-reset-password" class="font-heading text-xs font-semibold text-fg-primary">
												Reset Password (optional)
											</label>
											<div class="relative">
												<input
													id="manage-account-reset-password"
													bind:this={passwordInputEl}
													type={showManagePassword ? 'text' : 'password'}
													autocomplete="new-password"
													placeholder="Leave blank to keep current password"
													aria-invalid={invalidField === 'password' ? 'true' : undefined}
													aria-describedby={invalidField === 'password'
														? 'manage-account-error manage-account-reset-password-rules'
														: 'manage-account-reset-password-rules'}
													bind:value={managePassword}
													oninput={() => {
														if (invalidField === 'password') invalidField = null;
													}}
													class={cn(
														'min-h-11 w-full rounded-lg border bg-canvas py-2 pr-12 pl-3 text-sm text-fg-primary placeholder:text-fg-muted focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring sm:min-h-0 sm:pr-10',
														managePassword.length > 0 && 'font-mono',
														invalidField === 'password' ? 'border-danger' : 'border-input-border'
													)}
												/>
												<button
													type="button"
													aria-label={showManagePassword ? 'Hide password' : 'Show password'}
													onclick={() => (showManagePassword = !showManagePassword)}
													class="absolute top-1/2 right-0 inline-flex h-11 w-11 -translate-y-1/2 cursor-pointer items-center justify-center rounded-md text-fg-muted transition-colors hover:bg-elevated hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:right-1 sm:h-8 sm:w-8"
												>
													<span aria-hidden="true" class="miru-icon-swap h-4 w-4">
														<span class="miru-icon-swap-layer" data-active={showManagePassword ? 'true' : 'false'}>
															<EyeOff class="h-4 w-4" />
														</span>
														<span class="miru-icon-swap-layer" data-active={!showManagePassword ? 'true' : 'false'}>
															<Eye class="h-4 w-4" />
														</span>
													</span>
												</button>
											</div>
											<PasswordStrengthChecklist
												id="manage-account-reset-password-rules"
												password={managePassword}
												hintSuffix="Revokes active sessions once saved."
											/>
										</section>
									{:else}
										<div class="flex items-start gap-2 rounded-xl border border-border bg-canvas/60 px-3.5 py-2.5 text-xs text-fg-muted">
											<Info aria-hidden="true" class="mt-0.5 h-3.5 w-3.5 shrink-0 text-fg-muted" />
											<span>
												Password resets are unavailable for {formatAuthProviderLabel(target.authProvider)} accounts; credentials are managed by the identity provider.
											</span>
										</div>
									{/if}

									<!-- Danger Zone -->
									<section
										class="flex flex-wrap items-center justify-between gap-3 rounded-xl border border-danger/35 bg-danger-soft/45 p-4"
									>
										<div class="min-w-0 flex-1">
											<p class="font-heading text-xs font-semibold text-fg-primary">
												Delete Account
											</p>
											<p class="mt-0.5 text-xs text-fg-muted text-pretty">
												{deleteGuard ??
													'Removes this Miru login; synced playback history stays intact.'}
											</p>
										</div>
										<button
											type="button"
											disabled={deleteGuard !== null || submitting}
											bind:this={deleteTriggerEl}
											onclick={() => (deleteConfirmOpen = true)}
											class={cn(buttonVariants({ variant: 'destructive', size: 'sm' }), 'shrink-0')}
										>
											<Trash2 class="h-3.5 w-3.5" />
											Delete
										</button>
									</section>
								</div>
							{:else if activeTab === 'actions' && isUnclaimed}
								<div
									role="tabpanel"
									id="manage-account-panel-actions"
									aria-labelledby="manage-account-tab-actions"
									class={cn('flex flex-col gap-4', tabTransitionClass)}
								>
									{#if authStore.localEnabled}
										<section class="rounded-xl bg-elevated p-4">
											<div class="flex items-start justify-between gap-3">
												<div class="min-w-0">
													<div class="flex flex-wrap items-center gap-1.5">
														<p class="font-heading text-xs font-semibold text-fg-primary">
															Activate as Local Account
														</p>
														<Tag tone="neutral">Immediate action</Tag>
													</div>
													<p class="mt-0.5 text-xs text-fg-muted text-pretty">
														Assign a username and password to turn this profile into a Miru login. Linked media-server profiles, display name, avatar, and stats stay intact.
													</p>
												</div>
												{#if !activateExpanded}
													<Button
														type="button"
														variant="outline"
														size="sm"
														onclick={() => {
															activateExpanded = true;
															activateError = null;
														}}
														class="shrink-0"
													>
														<UserCheck class="h-3.5 w-3.5" />
														Activate
													</Button>
												{/if}
											</div>

											{#if activateExpanded}
												<div class="animate-panel-in pt-3">
														<div class="flex flex-col gap-3 border-t border-border pt-3">
															<div class="flex flex-col">
																{#if activateError}
																	<div
																		id="manage-account-activate-error"
																		transition:modalBanner={{ duration: 200 }}
																		onintrostart={onBannerTransitionStart}
																		onintroend={onBannerTransitionEnd}
																		onoutrostart={onBannerTransitionStart}
																		onoutroend={onBannerTransitionEnd}
																		role="alert"
																		class="pb-3"
																	>
																		<div class="rounded-lg border border-danger/50 bg-danger-soft px-3 py-2 text-xs text-danger">
																			{activateError}
																		</div>
																	</div>
																{/if}
																<div class="grid grid-cols-1 gap-3 sm:grid-cols-2">
																<div class="flex flex-col gap-1">
																	<label for="manage-account-activate-username" class="font-heading text-xs font-semibold text-fg-primary">
																		Username
																	</label>
																	<input
																		id="manage-account-activate-username"
																		bind:this={activateUsernameInputEl}
																		type="text"
																		minlength={3}
																		maxlength={64}
																		autocomplete="username"
																		placeholder="e.g. alex"
																		aria-invalid={activateInvalidField === 'username' ? 'true' : undefined}
																		aria-describedby={activateInvalidField === 'username'
																			? 'manage-account-activate-error manage-account-activate-username-hint'
																			: 'manage-account-activate-username-hint'}
																		bind:value={activateUsername}
																		oninput={() => {
																			if (activateInvalidField === 'username') activateInvalidField = null;
																		}}
																		onkeydown={handleActivateKeydown}
																		class={cn(
																			'rounded-lg border bg-canvas px-3 py-2 text-sm text-fg-primary placeholder:text-fg-muted focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring',
																			activateInvalidField === 'username' ? 'border-danger' : 'border-input-border'
																		)}
																	/>
																	<span id="manage-account-activate-username-hint" class="text-xs text-fg-muted">
																		{USERNAME_FORMAT_HINT}
																	</span>
																</div>
																<label class="flex flex-col gap-1">
																	<span class="font-heading text-xs font-semibold text-fg-primary">
																		Email (optional)
																	</span>
																	<input
																		bind:this={activateEmailInputEl}
																		type="email"
																		placeholder="name@example.com"
																		aria-invalid={activateInvalidField === 'email' ? 'true' : undefined}
																		aria-describedby={activateInvalidField === 'email'
																			? 'manage-account-activate-error'
																			: undefined}
																		bind:value={activateEmail}
																		oninput={() => {
																			if (activateInvalidField === 'email') activateInvalidField = null;
																		}}
																		onkeydown={handleActivateKeydown}
																		class={cn(
																			'rounded-lg border bg-canvas px-3 py-2 text-sm text-fg-primary placeholder:text-fg-muted focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring',
																			activateInvalidField === 'email' ? 'border-danger' : 'border-input-border'
																		)}
																	/>
																</label>
																</div>
															</div>
															<div class="flex flex-col gap-1">
																<label for="manage-account-activate-password" class="font-heading text-xs font-semibold text-fg-primary">
																	Password
																</label>
																<div class="relative">
																	<input
																		id="manage-account-activate-password"
																		bind:this={activatePasswordInputEl}
																		type={showActivatePassword ? 'text' : 'password'}
																		autocomplete="new-password"
																		placeholder="At least 12 characters"
																		aria-invalid={activateInvalidField === 'password' ? 'true' : undefined}
																		aria-describedby={activateInvalidField === 'password'
																			? 'manage-account-activate-error manage-account-activate-password-rules'
																			: 'manage-account-activate-password-rules'}
																		bind:value={activatePassword}
																		oninput={() => {
																			if (activateInvalidField === 'password') activateInvalidField = null;
																		}}
																		onkeydown={handleActivateKeydown}
																		class={cn(
																			'min-h-11 w-full rounded-lg border bg-canvas py-2 pr-12 pl-3 text-sm text-fg-primary placeholder:text-fg-muted focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring sm:min-h-0 sm:pr-10',
																			activatePassword.length > 0 && 'font-mono',
																			activateInvalidField === 'password' ? 'border-danger' : 'border-input-border'
																		)}
																	/>
																	<button
																		type="button"
																		aria-label={showActivatePassword ? 'Hide password' : 'Show password'}
																		onclick={() => (showActivatePassword = !showActivatePassword)}
																		class="absolute top-1/2 right-0 inline-flex h-11 w-11 -translate-y-1/2 cursor-pointer items-center justify-center rounded-md text-fg-muted transition-colors hover:bg-elevated hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:right-1 sm:h-8 sm:w-8"
																	>
																		<span aria-hidden="true" class="miru-icon-swap h-4 w-4">
																			<span class="miru-icon-swap-layer" data-active={showActivatePassword ? 'true' : 'false'}>
																				<EyeOff class="h-4 w-4" />
																			</span>
																			<span class="miru-icon-swap-layer" data-active={!showActivatePassword ? 'true' : 'false'}>
																				<Eye class="h-4 w-4" />
																			</span>
																		</span>
																	</button>
																</div>
																<PasswordStrengthChecklist
																	id="manage-account-activate-password-rules"
																	password={activatePassword}
																/>
															</div>
															<div class="flex flex-col gap-1.5">
																<span class="font-heading text-xs font-semibold text-fg-primary">
																	Role
																</span>
																<SegmentedControl
																	options={[
																		{ value: 'USER' as const, label: 'User' },
																		{ value: 'ADMIN' as const, label: 'Admin' }
																	]}
																	value={activateRole}
																	onchange={(next) => (activateRole = next)}
																	label="Activated account role"
																	fullWidth
																/>
															</div>
															<div class="flex flex-wrap items-center gap-2 pt-1">
																<Button
																	type="button"
																	variant="primary"
																	size="sm"
																	disabled={activating}
																	onclick={() => void handleActivate()}
																	class="min-h-11 sm:min-h-8"
																>
																	<UserCheck class="h-3.5 w-3.5" />
																	{activating ? 'Activating…' : 'Activate as Local Account'}
																</Button>
																<Button
																	type="button"
																	variant="ghost"
																	size="sm"
																	disabled={activating}
																	onclick={() => {
																		activateExpanded = false;
																		activateError = null;
																		activateInvalidField = null;
																	}}
																	class="min-h-11 sm:min-h-8"
																>
																	Cancel
																</Button>
															</div>
														</div>
													</div>
												{/if}
										</section>
									{/if}

									{#if realAccounts.length > 0}
										<section class="rounded-xl bg-elevated p-4">
											<div class="flex items-start justify-between gap-3">
												<div class="min-w-0">
													<div class="flex flex-wrap items-center gap-1.5">
														<p class="font-heading text-xs font-semibold text-fg-primary">
															Merge into Account
														</p>
														<Tag tone="neutral">Immediate action</Tag>
													</div>
													<p class="mt-0.5 text-xs text-fg-muted text-pretty">
														Moves all linked media-server profiles to the chosen account and removes this unclaimed profile.
													</p>
												</div>
												{#if !mergeExpanded}
													<Button
														type="button"
														variant="outline"
														size="sm"
														onclick={() => {
															mergeExpanded = true;
															mergeError = null;
														}}
														class="shrink-0"
													>
														<GitMerge class="h-3.5 w-3.5" />
														Merge
													</Button>
												{/if}
											</div>

											{#if mergeExpanded}
												<div class="animate-panel-in pt-3">
														<div class="flex flex-col gap-3 border-t border-border pt-3">
															<div class="flex flex-col">
																{#if mergeError}
																	<div
																		transition:modalBanner={{ duration: 200 }}
																		onintrostart={onBannerTransitionStart}
																		onintroend={onBannerTransitionEnd}
																		onoutrostart={onBannerTransitionStart}
																		onoutroend={onBannerTransitionEnd}
																		role="alert"
																		class="pb-3"
																	>
																		<div class="rounded-lg border border-danger/50 bg-danger-soft px-3 py-2 text-xs text-danger">
																			{mergeError}
																		</div>
																	</div>
																{/if}
																<div class="flex flex-col gap-1">
																	<label
																		for="manage-account-merge-target"
																		class="font-heading text-xs font-semibold text-fg-primary"
																	>
																		Target Account
																	</label>
																	<Select
																		id="manage-account-merge-target"
																		ariaLabel="Target Account"
																		size="md"
																		openUpOnMobile
																		options={realAccounts.map((acc) => ({
																			value: acc.id,
																			label: isNoAuthAccount(acc)
																				? `${accountLabel(acc)} (No-auth)`
																				: `${acc.displayName ? `${acc.displayName} (@${acc.username})` : `@${acc.username}`} (${formatAuthProviderLabel(acc.authProvider)})`
																		}))}
																		bind:value={mergeTargetId}
																		onchange={() => {
																			mergeReplaceConflicts = false;
																			mergeError = null;
																		}}
																		class="text-xs font-normal"
																	/>
																</div>
															</div>
															{#if mergeConflictingServerNames.length > 0 || mergeError}
																<label
																	class="flex min-h-11 cursor-pointer items-center gap-2.5 rounded-lg bg-warning-soft px-3 py-2 text-xs text-warning md:min-h-9"
																>
																	<Checkbox bind:checked={mergeReplaceConflicts} />
																	<span>
																		{#if mergeConflictingServerNames.length > 0}
																			Replace target account's existing link on {mergeConflictingServerNames.join(', ')}
																		{:else}
																			Replace target account's existing links on conflicting servers
																		{/if}
																	</span>
																</label>
															{/if}
															<div class="flex flex-wrap items-center gap-2 pt-1">
																<button
																	type="button"
																	bind:this={mergeTriggerEl}
																	disabled={!mergeTargetId ||
																		(mergeConflictingServerNames.length > 0 &&
																			!mergeReplaceConflicts)}
																	onclick={() => {
																		if (hasUnsavedDraftChanges) {
																			mergeError =
																				'Save or discard your pending profile/link changes before merging.';
																			return;
																		}
																		mergeConfirmOpen = true;
																	}}
																	class={buttonVariants({ variant: 'destructive', size: 'sm' })}
																>
																	<GitMerge class="h-3.5 w-3.5" />
																	Merge into Account
																</button>
																<Button
																	type="button"
																	variant="ghost"
																	size="sm"
																	onclick={() => {
																		mergeExpanded = false;
																		mergeError = null;
																	}}
																>
																	Cancel
																</Button>
															</div>
														</div>
													</div>
												{/if}
										</section>
									{/if}

									<!-- Danger Zone (Unclaimed) -->
									<section
										class="flex flex-wrap items-center justify-between gap-3 rounded-xl border border-danger/35 bg-danger-soft/45 p-4"
									>
										<div class="min-w-0 flex-1">
											<p class="font-heading text-xs font-semibold text-fg-primary">
												Delete Unclaimed Profile
											</p>
											<p class="mt-0.5 text-xs text-fg-muted text-pretty">
												Unlinks these media-server profiles into separate viewers. Playback history is kept.
											</p>
										</div>
										<button
											type="button"
											disabled={deleteGuard !== null || submitting}
											bind:this={deleteTriggerEl}
											onclick={() => (deleteConfirmOpen = true)}
											class={cn(buttonVariants({ variant: 'destructive', size: 'sm' }), 'shrink-0')}
										>
											<Trash2 class="h-3.5 w-3.5" />
											Delete
										</button>
									</section>
								</div>
							{/if}
						</div>
						<OverlayScrollbar target={bodyScrollEl} />
					</div>

					<!-- Fixed Footer -->
					<div
						class="flex shrink-0 flex-col gap-2 border-t border-border bg-surface px-5 py-3 sm:flex-row sm:items-center sm:justify-between"
					>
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
					</div>
				</form>
			{/if}
		</Dialog.Content>
	</Dialog.Portal>
</Dialog.Root>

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
