<script lang="ts">
	import Download from '@lucide/svelte/icons/download';
	import Link2 from '@lucide/svelte/icons/link-2';
	import Search from '@lucide/svelte/icons/search';
	import Trash2 from '@lucide/svelte/icons/trash-2';
	import Upload from '@lucide/svelte/icons/upload';
	import { api, MiruApiError, unwrap, uploadBinaryAvatar, validateAvatarFile } from '$api/client';
	import type {
		AccountResponse,
		MiruRole,
		UpdateAccountRequest,
		UserSummaryDto
	} from '$api/types';
	import Button, { buttonVariants } from '$components/ui/Button.svelte';
	import ConfirmDialog from '$components/ui/ConfirmDialog.svelte';
	import SegmentedControl from '$components/ui/SegmentedControl.svelte';
	import Sheet from '$components/ui/Sheet.svelte';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import ProxiedImage from './ProxiedImage.svelte';
	import ServerBadge from './ServerBadge.svelte';
	import {
		deleteAccountDescription,
		deleteAccountGuardReason,
		disableToggleGuardReason,
		roleChangeGuardReason,
		roleChoice,
		sameIdSet
	} from '$lib/accounts';
	import { smoothResize } from '$lib/actions/smoothResize';
	import { authStore } from '$stores/auth.svelte';
	import { serversStore } from '$stores/servers.svelte';
	import { cn, validatePassword } from '$lib/utils';

	type Props = {
		open: boolean;
		account: AccountResponse | null;
		accounts: ReadonlyArray<AccountResponse>;
		/** Unmerged per-server media users (`GET /api/v1/users?merged=false`). */
		mediaUsers: ReadonlyArray<UserSummaryDto>;
		emailLinkingEnabled?: boolean;
		/** Optional media user ID to pre-select when opening to link a viewer to this account. */
		preselectMediaUserId?: string | null;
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
		onupdated,
		ondeleted
	}: Props = $props();

	let target = $state<AccountResponse | null>(null);
	let manageRole = $state<MiruRole | 'AUTO'>('USER');
	let manageDisabled = $state(false);
	let managePassword = $state('');
	let manageDisplayName = $state('');
	let manageImportServerId = $state('');
	let selectedMediaUserIds = $state<string[]>([]);
	let linkSearch = $state('');
	let submitting = $state(false);
	let linkModeSubmitting = $state(false);
	let avatarBusy = $state(false);
	let profileSavedInSession = $state(false);
	let profileNotice = $state<string | null>(null);
	let formError = $state<string | null>(null);
	let deleteConfirmOpen = $state(false);
	let deleteTriggerEl: HTMLButtonElement | null = $state(null);
	let initializedForKey: string | null = null;

	function seedFromAccount(acc: AccountResponse, preselectId: string | null) {
		target = acc;
		manageRole = roleChoice(acc);
		manageDisabled = acc.disabled;
		managePassword = '';
		manageDisplayName = acc.displayName ?? '';
		const initialIds = [...acc.linkedMediaUserIds];
		if (preselectId && !initialIds.includes(preselectId)) {
			const serverId = mediaUsers.find((mu) => mu.id === preselectId)?.serverId;
			const filtered = initialIds.filter(
				(x) => serverId === undefined || mediaUsers.find((mu) => mu.id === x)?.serverId !== serverId
			);
			selectedMediaUserIds = [...filtered, preselectId];
		} else {
			selectedMediaUserIds = initialIds;
		}
		const linked = mediaUsers.filter((mu) => acc.linkedMediaUserIds.includes(mu.id));
		manageImportServerId = linked[0]?.serverId ?? '';
		linkSearch = '';
		profileSavedInSession = false;
		profileNotice = null;
		formError = null;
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

	const hasMultipleServers = $derived(
		serversStore.hasMultipleServers || new Set(mediaUsers.map((mu) => mu.serverId)).size > 1
	);

	const linkedMediaUsers = $derived.by(() => {
		const current = target;
		if (!current) return [];
		return mediaUsers.filter((mu) => current.linkedMediaUserIds.includes(mu.id));
	});

	$effect(() => {
		if (linkedMediaUsers.length > 0 && !linkedMediaUsers.some((mu) => mu.serverId === manageImportServerId)) {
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

	const filteredMediaUsers = $derived.by(() => {
		const q = linkSearch.trim().toLowerCase();
		if (!q) return mediaUsers;
		return mediaUsers.filter((mu) => {
			const haystack = `${mu.displayName ?? ''} ${mu.username} ${mu.externalUserId} ${mu.serverName ?? ''} ${mu.serverType ?? ''}`.toLowerCase();
			return haystack.includes(q);
		});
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

	const linksChanged = $derived(
		target ? !sameIdSet(selectedMediaUserIds, target.linkedMediaUserIds) : false
	);

	function toggleMediaUser(id: string) {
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

	async function applyLiveAccountUpdate(updated: AccountResponse, notice: string, inlineNotice?: string) {
		target = updated;
		manageDisplayName = updated.displayName ?? '';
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

		const patchBody: UpdateAccountRequest = {};
		if (manageRole !== roleChoice(target)) {
			if (manageRole === 'AUTO') patchBody.roleMode = 'AUTO';
			else patchBody.role = manageRole;
		}
		if (manageDisabled !== target.disabled) {
			patchBody.disabled = manageDisabled;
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
		if (managePassword.length > 0) {
			const pwdError = validatePassword(managePassword);
			if (pwdError) {
				formError = pwdError;
				return;
			}
			patchBody.password = managePassword;
		}

		const hasCoreChanges = Object.keys(patchBody).length > 0;
		const hasLinkChanges = linksChanged;

		if (!hasCoreChanges && !hasLinkChanges) {
			if (profileSavedInSession) {
				open = false;
				return;
			}
			formError = 'Make at least one change before saving.';
			return;
		}

		submitting = true;
		try {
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
			await onupdated?.(latest, `Updated account '${latest.username}'.`);
			open = false;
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

	async function handleAvatarFileSelected(e: Event) {
		const current = target;
		const input = e.currentTarget as HTMLInputElement;
		const file = input.files?.[0];
		if (!current || !file) return;
		formError = null;
		const validationMsg = validateAvatarFile(file);
		if (validationMsg) {
			formError = validationMsg;
			input.value = '';
			return;
		}
		avatarBusy = true;
		try {
			const updated = await uploadBinaryAvatar<AccountResponse>(
				`/api/v1/admin/accounts/${encodeURIComponent(current.id)}/avatar`,
				file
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
			input.value = '';
		}
	}

	async function handleRemoveAvatar() {
		const current = target;
		if (!current || avatarBusy) return;
		formError = null;
		avatarBusy = true;
		try {
			const updated = unwrap(
				await api.DELETE('/api/v1/admin/accounts/{id}/avatar', {
					params: { path: { id: current.id } }
				})
			);
			await applyLiveAccountUpdate(
				updated,
				`Removed custom avatar for '${updated.username}'.`,
				'Custom avatar removed and saved.'
			);
		} catch (err) {
			formError = err instanceof MiruApiError ? err.detail : 'Failed to remove avatar';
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
			formError = err instanceof MiruApiError ? err.detail : 'Failed to import the avatar from the server';
		} finally {
			avatarBusy = false;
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
		await ondeleted?.(current, `Deleted account '${current.username}'.`);
		return null;
	}
</script>

<Sheet
	bind:open
	onOpenChange={(v) => {
		if (submitting || avatarBusy || linkModeSubmitting) return;
		open = v;
		if (!v) {
			formError = null;
			managePassword = '';
		}
	}}
	title={`Manage Account · ${target?.displayName || target?.username || ''}`}
	description="Update profile, Miru role, linked media server profiles, and account security"
>
	{#if target}
		<form onsubmit={handleSave} class="flex flex-col gap-4">
			{#if formError}
				<div role="alert" class="animate-fade-in rounded-lg border border-danger/50 bg-danger-soft px-3 py-2 text-xs text-danger">
					{formError}
				</div>
			{/if}

			{#if profileNotice}
				<p role="status" class="animate-fade-in rounded-lg border border-success/40 bg-success-soft px-3 py-2 text-xs text-success">
					{profileNotice}
				</p>
			{/if}

			<!-- Account Identity Summary -->
			<div class="flex flex-wrap items-center gap-1.5 border-b border-border pb-3">
				<Tag tone="neutral" mono>@{target.username}</Tag>
				<Tag tone={target.authProvider === 'OIDC' ? 'cyan' : 'neutral'}>
					{target.authProvider}
				</Tag>
				<Tag tone={target.role === 'ADMIN' ? 'primary' : 'neutral'}>
					{target.role === 'ADMIN' ? 'Miru Admin' : 'Miru User'}
				</Tag>
				{#if target.disabled}
					<StatusBadge tone="danger">Disabled</StatusBadge>
				{/if}
				{#if target.authProvider === 'OIDC'}
					<Tag tone="neutral">
						{target.roleMode === 'MANUAL' ? 'Role set manually' : 'Role from SSO groups'}
					</Tag>
				{/if}
				{#if target.role !== 'ADMIN' && target.authProvider === 'OIDC'}
					<Tag tone="neutral">
						{target.mediaUserLinkMode === 'MANUAL'
							? 'Linked manually'
							: emailLinkingEnabled
								? 'Linked by email'
								: 'Email linking off'}
					</Tag>
				{/if}
			</div>

			<!-- 1. Profile -->
			<div class="flex flex-col gap-2.5 rounded-xl bg-elevated p-3.5">
				<span class="font-heading text-xs font-semibold text-fg-primary">
					Profile
				</span>

				<div class="flex flex-col gap-1">
					<label for="manage-account-display-name" class="font-heading text-xs font-semibold text-fg-primary">
						Display Name
					</label>
					<div class="flex items-center gap-2">
						<input
							id="manage-account-display-name"
							type="text"
							maxlength={100}
							placeholder={target.username}
							bind:value={manageDisplayName}
							class="min-w-0 flex-1 rounded-lg border border-input-border bg-canvas px-3 py-2 text-sm text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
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
					<p class="text-xs text-fg-muted">
						Shown for this person everywhere in Miru. Leave blank to follow their media server name.
					</p>
				</div>

				<div class="flex flex-col gap-2 border-t border-border pt-2.5">
					<span class="font-heading text-xs font-semibold text-fg-primary">Avatar</span>
					<div class="flex flex-wrap items-center gap-3">
						<ProxiedImage
							src={target.avatarUrl}
							alt={target.displayName || target.username}
							fallbackLabel={target.displayName || target.username}
							variant="avatar"
							class="h-10 w-10 text-sm"
						/>
						<div class="flex flex-wrap items-center gap-2">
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
								<Upload class="h-3.5 w-3.5" aria-hidden="true" />
								Upload Avatar
							</label>
							{#if target.hasCustomAvatar}
								<Button
									type="button"
									variant="ghost"
									size="sm"
									disabled={avatarBusy}
									onclick={() => void handleRemoveAvatar()}
								>
									<Trash2 class="h-3.5 w-3.5" />
									Remove Avatar
								</Button>
							{/if}
						</div>
					</div>
					<p class="text-xs text-fg-muted">PNG, JPEG, or WebP up to 512 KiB.</p>
				</div>

				{#if linkedMediaUsers.length > 0}
					<div class="flex flex-col gap-2 border-t border-border pt-2.5">
						<label for="manage-account-import-server" class="font-heading text-xs font-semibold text-fg-primary">
							Import avatar from server
						</label>
						<select
							id="manage-account-import-server"
							value={manageImportServerId}
							onchange={(e) => {
								manageImportServerId = e.currentTarget.value;
							}}
							disabled={avatarBusy}
							class="rounded-lg border border-input-border bg-canvas px-3 py-2 text-xs text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
						>
							{#each linkedMediaUsers as mu (mu.id)}
								<option value={mu.serverId}>
									{mu.serverName || mu.serverId} ({mu.displayName || mu.username})
								</option>
							{/each}
						</select>
						<div class="flex flex-wrap items-center gap-2">
							<Button
								type="button"
								variant="outline"
								size="sm"
								disabled={avatarBusy || !manageImportServerId}
								onclick={() => void handleImportAvatar()}
							>
								<Download class="h-3.5 w-3.5" />
								Import Avatar
							</Button>
						</div>
					</div>
				{/if}
			</div>

			<!-- 2. Miru Role -->
			<div class="flex flex-col gap-1.5">
				<span class="font-heading text-xs font-semibold text-fg-primary">Account Role</span>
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
					onchange={(role) => (manageRole = role)}
					label="Account role"
					fullWidth
				/>
				{#if roleGuard}
					<span class="text-xs text-fg-muted">{roleGuard}.</span>
				{:else if target.authProvider === 'OIDC'}
					<span class="text-xs text-fg-muted">
						{manageRole === 'AUTO'
							? `Every SSO sign-in sets the role from the groups of the account${target.roleMode === 'AUTO' ? ` (currently ${target.role})` : ''}.`
							: 'SSO sign-in leaves this role as it is. It still takes one of the groups Miru accepts.'}
					</span>
				{:else}
					<span class="text-xs text-fg-muted">
						{manageRole === 'ADMIN' ? 'Full administrative access.' : 'Scoped to linked media server profiles.'}
					</span>
				{/if}
			</div>

			<!-- 3. Linked Media Server Profiles (folded directly into Manage Account) -->
			<div use:smoothResize={{ duration: 220 }} class="flex flex-col gap-2.5 rounded-xl bg-elevated p-3.5">
				<div class="flex items-center justify-between gap-2">
					<span class="inline-flex items-center gap-1.5 font-heading text-xs font-semibold text-fg-primary">
						<Link2 class="h-3.5 w-3.5" />
						Linked Media Users
					</span>
					<span class="font-mono text-xs text-fg-muted tabular-nums">
						{selectedMediaUserIds.length} selected{#if linksChanged} · unsaved{/if}
					</span>
				</div>

				{#if preselectMediaUserId && linksChanged}
					{@const preselected = mediaUsers.find((mu) => mu.id === preselectMediaUserId)}
					{#if preselected}
						<p class="animate-fade-in rounded-lg border border-cyan/35 bg-cyan-soft/50 px-3 py-2 text-xs text-fg-primary">
							Pre-selected <strong>{preselected.displayName || preselected.username}</strong> — click <strong>Save Account Changes</strong> below to confirm the link.
						</p>
					{/if}
				{/if}

				{#if target.authProvider === 'OIDC' && target.role !== 'ADMIN'}
					{#if !emailLinkingEnabled}
						<p class="rounded-lg bg-surface px-3 py-2 text-xs text-fg-secondary">
							Automatic email linking is currently disabled, so SSO sign-in never changes these links.
						</p>
					{:else if target.mediaUserLinkMode === 'AUTO'}
						<p class="rounded-lg bg-surface px-3 py-2 text-xs text-fg-secondary">
							Linked by email: matches media users with the same verified email on sign-in and hourly sync.
							{#if target.emailVerified === false}
								Identity provider has not verified this email, so no email links apply.
							{:else if target.emailVerified == null}
								Email is checked at next SSO sign-in.
							{/if}
							Saving a selection below switches to manual linking.
						</p>
					{:else}
						<div class="flex flex-col gap-2 rounded-lg bg-surface px-3 py-2.5">
							<p class="text-xs text-fg-secondary">
								Linked manually: Miru keeps these links as selected. Switching to email linking relinks right away if verified at last SSO sign-in.
								{#if target.emailVerified === false}
									Email is unverified, so switching will clear current links.
								{/if}
							</p>
							<Button
								type="button"
								variant="outline"
								size="sm"
								disabled={linkModeSubmitting || submitting}
								onclick={() => void handleUseEmailLinking()}
								class="self-start"
							>
								{linkModeSubmitting ? 'Switching…' : 'Link by email instead'}
							</Button>
						</div>
					{/if}
				{/if}

				{#if mediaUsers.length === 0}
					<p class="text-xs text-fg-muted">No media users synced yet.</p>
				{:else}
					<p class="text-xs text-fg-muted">
						At most one user per media server; selecting another user on the same server replaces the previous one.
					</p>

					{#if conflictingLinkUsers.length > 0}
						<div role="alert" class="rounded-lg bg-warning-soft px-3 py-2 text-xs text-warning">
							Linked to more than one user on the same server:
							{conflictingLinkUsers
								.map((users) => users.map((mu) => mu.displayName || mu.username).join(' and '))
								.join('; ')}. Keep one per server to save.
						</div>
					{/if}

					{#if mediaUsers.length > 6}
						<div class="relative">
							<Search class="pointer-events-none absolute left-2.5 top-1/2 h-3.5 w-3.5 -translate-y-1/2 text-fg-muted" />
							<input
								type="search"
								bind:value={linkSearch}
								placeholder="Filter media users…"
								aria-label="Filter media users to link"
								class="h-8 w-full rounded-lg border border-input-border bg-canvas pr-3 pl-8 text-xs text-fg-primary placeholder:text-fg-muted focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
							/>
						</div>
					{/if}

					<div class="flex max-h-56 flex-col gap-1.5 overflow-y-auto pr-0.5">
						{#each filteredMediaUsers as mu (mu.id)}
							{@const checked = selectedMediaUserIds.includes(mu.id)}
							{@const otherOwner = mediaUserOwnerById.get(mu.id)}
							<label class="flex cursor-pointer items-center justify-between gap-2 rounded-lg bg-surface px-3 py-2 text-xs transition-colors motion-reduce:transition-none hover:bg-subtle/60">
								<span class="flex min-w-0 flex-wrap items-center gap-1.5 font-heading font-semibold text-fg-primary">
									<span class="truncate">{mu.displayName || mu.username}</span>
									<span class="font-mono font-normal text-fg-muted">(#{mu.externalUserId})</span>
									{#if mu.serverType || mu.serverName || hasMultipleServers}
										<ServerBadge
											serverId={mu.serverId}
											serverType={mu.serverType}
											serverName={mu.serverName}
										/>
									{/if}
									{#if otherOwner}
										<span class="font-normal text-fg-muted">
											· linked to @{otherOwner.username}
										</span>
									{/if}
								</span>
								<input
									type="checkbox"
									{checked}
									onchange={() => toggleMediaUser(mu.id)}
									class="h-4 w-4 shrink-0 accent-cyan"
								/>
							</label>
						{:else}
							<p class="py-2 text-center text-xs text-fg-muted">No matching media users.</p>
						{/each}
					</div>
				{/if}
			</div>

			<!-- 4. Security & Status -->
			<div class="flex items-center justify-between gap-3 rounded-xl bg-elevated px-3.5 py-3">
				<div class="min-w-0">
					<p id="manage-account-disabled-label" class="text-xs font-semibold text-fg-primary">
						Disable Account
					</p>
					<p class="text-xs text-fg-muted">
						{disableGuard ?? 'Blocks sign-in and revokes all active browser sessions immediately.'}
					</p>
				</div>
				<button
					type="button"
					role="switch"
					aria-checked={manageDisabled}
					aria-labelledby="manage-account-disabled-label"
					disabled={disableGuard !== null && !manageDisabled}
					onclick={() => (manageDisabled = !manageDisabled)}
					class={`relative inline-flex h-6 w-11 shrink-0 cursor-pointer items-center rounded-full border transition-colors motion-reduce:transition-none focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring disabled:cursor-not-allowed disabled:opacity-50 ${
						manageDisabled ? 'border-danger bg-danger' : 'border-border-strong bg-subtle'
					}`}
				>
					<span
						class={`inline-block h-4 w-4 rounded-full shadow transition-transform duration-200 ease-[var(--ease-out-quart)] motion-reduce:transition-none ${
							manageDisabled ? 'translate-x-5.5 bg-danger-fg' : 'translate-x-1 bg-white'
						}`}
					></span>
				</button>
			</div>

			{#if target.authProvider === 'LOCAL'}
				<label class="flex flex-col gap-1">
					<span class="font-heading text-xs font-semibold text-fg-primary">Reset Password (optional)</span>
					<input
						type="password"
						autocomplete="new-password"
						placeholder="Leave blank to keep current password"
						bind:value={managePassword}
						class="rounded-lg border border-input-border bg-canvas px-3 py-2 font-mono text-sm text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
					/>
					<span class="text-xs text-fg-muted">
						At least 12 characters with 1 lowercase, 1 uppercase, and 1 digit. Revokes active sessions.
					</span>
				</label>
			{:else}
				<p class="rounded-lg bg-elevated px-3 py-2.5 text-xs text-fg-secondary">
					Password resets are unavailable for {target.authProvider} accounts; credentials are managed by the identity provider.
				</p>
			{/if}

			<Button
				type="submit"
				variant="primary"
				size="lg"
				disabled={submitting || conflictingLinkUsers.length > 0}
				class="mt-1 w-full"
			>
				{submitting ? 'Saving…' : 'Save Account Changes'}
			</Button>

			<!-- Danger Zone -->
			<div class="mt-1 flex items-center justify-between gap-3 border-t border-border pt-4">
				<div class="min-w-0">
					<p class="font-heading text-xs font-semibold text-fg-primary">Delete Account</p>
					<p class="text-xs text-fg-muted">
						{deleteGuard ?? 'Removes this Miru login; synced playback history stays intact.'}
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
			</div>
		</form>
	{/if}
</Sheet>

<ConfirmDialog
	bind:open={deleteConfirmOpen}
	onOpenChange={(next) => {
		deleteConfirmOpen = next;
	}}
	id={`delete-account-${target?.id ?? 'none'}`}
	title={`Delete account '${target?.username ?? ''}'?`}
	description={target ? deleteAccountDescription(target) : ''}
	confirmLabel="Delete Account"
	busyLabel="Deleting…"
	onconfirm={handleConfirmDelete}
	returnFocusTo={deleteTriggerEl}
/>
