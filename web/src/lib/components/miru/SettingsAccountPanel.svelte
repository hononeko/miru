<script lang="ts" module>
	const loadManageAccountSheet = () => import('$components/miru/ManageAccountSheet.svelte');
</script>

<script lang="ts">
	import { tick, untrack } from 'svelte';
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import Camera from '@lucide/svelte/icons/camera';
	import Check from '@lucide/svelte/icons/check';
	import EyeOff from '@lucide/svelte/icons/eye-off';
	import Link2 from '@lucide/svelte/icons/link-2';
	import Lock from '@lucide/svelte/icons/lock';
	import RefreshCw from '@lucide/svelte/icons/refresh-cw';
	import Trash2 from '@lucide/svelte/icons/trash-2';
	import Upload from '@lucide/svelte/icons/upload';
	import X from '@lucide/svelte/icons/x';
	import { api, MiruApiError, unwrap, uploadBinaryAvatar, validateAvatarFile } from '$api/client';
	import type {
		AccountResponse,
		ConfirmSelfLinkResponse,
		PrincipalResponse,
		SelfLinkOptionsResponse,
		UpdateUserTrackingResponse,
		UserSummaryDto
	} from '$api/types';
	import Button, { buttonVariants } from '$components/ui/Button.svelte';
	import ConfirmDestructiveButton from '$components/ui/ConfirmDestructiveButton.svelte';
	import LazyLoadFallback from '$components/ui/LazyLoadFallback.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import ProxiedImage from '$components/miru/ProxiedImage.svelte';
	import SelfLinkMediaServerModal from '$components/miru/SelfLinkMediaServerModal.svelte';
	import ServerBadge from '$components/miru/ServerBadge.svelte';
	import { accountLabel, isNoAuthAccount } from '$lib/accounts';
	import { optimizeAvatarFile, validateAvatarSourceFile } from '$lib/avatarUpload';
	import { smoothResize } from '$lib/actions/smoothResize';
	import { createLazyComponent } from '$lib/lazyComponent.svelte';
	import {
		createMiruQuery,
		invalidateMiruQueries,
		queryKeys
	} from '$lib/query/createMiruQuery.svelte';
	import { ROUTE_CACHE_TTL_MS } from '$lib/routeCache';
	import {
		canUseSelfServiceLinking,
		formatLinkSourceLabel,
		formatSelfLinkFlowLabel,
		linkSourceTagTone
	} from '$lib/selfLinking';
	import { cn } from '$lib/utils';
	import { sortByServerOrder } from '$lib/trackingIgnore';
	import { authStore } from '$stores/auth.svelte';
	import { capabilitiesStore } from '$stores/capabilities.svelte';
	import { serversStore } from '$stores/servers.svelte';
	import { streamsStore } from '$stores/streams.svelte';

	type Props = {
		active?: boolean;
		hasDirtyChanges?: boolean;
	};

	let { active = true, hasDirtyChanges = $bindable(false) }: Props = $props();

	/** The account's own display name, which the field edits; a name taken from a linked server is only its placeholder. */
	function ownDisplayName(principal: PrincipalResponse | null | undefined): string {
		return principal?.hasCustomDisplayName ? (principal.displayName ?? '') : '';
	}

	function principalSyncKey(p: PrincipalResponse | null): string {
		return `${p?.accountId ?? ''}:${p?.hasCustomDisplayName ? (p.displayName ?? '') : ''}`;
	}

	let profileDisplayName = $state(ownDisplayName(authStore.principal));
	let displayNameDirty = $state(false);
	let savingDisplayName = $state(false);
	let displayNameError = $state<string | null>(null);
	let displayNameSuccess = $state<string | null>(null);

	let avatarPanelOpen = $state(false);
	let avatarDragOver = $state(false);
	let avatarBusy = $state(false);
	let avatarError = $state<string | null>(null);
	let avatarSuccess = $state<string | null>(null);
	let avatarTriggerEl: HTMLButtonElement | null = $state(null);
	let avatarDropzoneEl: HTMLDivElement | undefined = $state();
	let avatarFileInputEl: HTMLInputElement | undefined = $state();
	let displayNameFormEl: HTMLFormElement | undefined = $state();

	// Admin self-service media links sheet state
	let mediaLinksSheetOpen = $state(false);
	const manageAccountSheet = createLazyComponent(loadManageAccountSheet);
	let mediaLinksLoading = $state(false);
	let mediaLinksError = $state<string | null>(null);
	let mediaLinksAccount = $state.raw<AccountResponse | null>(null);
	let mediaLinksAccounts = $state.raw<AccountResponse[]>([]);
	let mediaLinksUsers = $state.raw<UserSummaryDto[]>([]);
	let mediaLinksEmailLinkingEnabled = $state(false);

	// Viewer passwordless self-service media linking state
	let selfLinkModalOpen = $state(false);
	let selfLinkInitialServerId = $state<string | null>(null);
	let selfLinkNotice = $state<string | null>(null);

	$effect(() => {
		if (mediaLinksSheetOpen) {
			void manageAccountSheet.load();
		}
	});

	const principalDisplayLabel = $derived(
		authStore.principal ? accountLabel(authStore.principal) : 'Guest'
	);
	const isNoAuthPrincipal = $derived(isNoAuthAccount(authStore.principal));
	const savedOwnDisplayName = $derived(ownDisplayName(authStore.principal));
	const hasDisplayNameChange = $derived(profileDisplayName.trim() !== savedOwnDisplayName.trim());
	const willClearCustomDisplayName = $derived(
		Boolean(authStore.principal?.hasCustomDisplayName) && !profileDisplayName.trim()
	);
	const linkedCount = $derived(authStore.principal?.linkedMediaUserIds?.length ?? 0);
	const linkedMediaUsers = $derived(
		sortByServerOrder(
			authStore.principal?.linkedMediaUsers ?? [],
			serversStore.servers.map((s) => s.id)
		)
	);

	const canQuerySelfLinkOptions = $derived(
		active && !authStore.isAdmin && canUseSelfServiceLinking(authStore)
	);

	const selfLinkOptionsQuery = createMiruQuery<SelfLinkOptionsResponse>(() => ({
		key: queryKeys.selfLinkOptions(),
		enabled: canQuerySelfLinkOptions,
		allowUnlinked: true,
		cache: false,
		fallbackError: 'Couldn’t load available media servers for self-service linking.',
		fetcher: (signal) =>
			api.GET('/api/v1/auth/me/media-links/options', { signal }).then(unwrap)
	}));

	const selfLinkOptionsLoading = $derived(
		canQuerySelfLinkOptions && selfLinkOptionsQuery.loading && !selfLinkOptionsQuery.hasLoaded
	);
	const selfLinkLocked = $derived(Boolean(selfLinkOptionsQuery.data?.selfLinkLocked));
	const selfLinkServers = $derived(
		!selfLinkLocked && Array.isArray(selfLinkOptionsQuery.data?.servers)
			? selfLinkOptionsQuery.data.servers
			: []
	);
	const showSelfLinkLockedNotice = $derived(
		!authStore.isAdmin &&
			selfLinkLocked &&
			(linkedCount === 0 ||
				!serversStore.loaded ||
				serversStore.configuredServers.length > linkedCount)
	);

	function openSelfLinkModal(serverId: string) {
		selfLinkNotice = null;
		selfLinkInitialServerId = serverId;
		selfLinkModalOpen = true;
	}

	function handleSelfLinked(result: ConfirmSelfLinkResponse, serverName: string | null) {
		const srvName =
			serverName ??
			selfLinkServers.find((s) => s.serverId === result.serverId)?.serverName ??
			serversStore.byId(result.serverId)?.name ??
			'your media server';
		selfLinkNotice = `Linked ${result.displayName || result.username} on ${srvName}.`;
	}

	const adminMediaUsersQuery = createMiruQuery<UserSummaryDto[]>(() => ({
		key: queryKeys.usersUnmerged(),
		enabled: active && authStore.isAdmin && linkedMediaUsers.length > 0,
		staleTimeMs: ROUTE_CACHE_TTL_MS,
		fallbackError: 'Failed to load media server tracking state',
		fetcher: async (signal) => {
			const res = unwrap(
				await api.GET('/api/v1/users', {
					params: { query: { merged: false, includeStats: false } },
					signal
				})
			);
			return Array.isArray(res.users) ? res.users : [];
		}
	}));

	const trackingIgnoredByUserId = $derived.by(() => {
		const map = new Map<string, boolean>();
		for (const mu of adminMediaUsersQuery.data ?? []) {
			map.set(mu.id, Boolean(mu.trackingIgnored));
		}
		for (const mu of mediaLinksUsers) {
			map.set(mu.id, Boolean(mu.trackingIgnored));
		}
		return map;
	});

	$effect(() => {
		hasDirtyChanges = authStore.authenticated && hasDisplayNameChange;
	});

	let lastPrincipalKey = untrack(() => principalSyncKey(authStore.principal));
	$effect(() => {
		const p = authStore.principal;
		const key = principalSyncKey(p);
		if (key !== lastPrincipalKey) {
			lastPrincipalKey = key;
			if (!displayNameDirty) {
				profileDisplayName = ownDisplayName(p);
			}
		}
	});

	async function openAvatarPanel() {
		avatarPanelOpen = true;
		avatarError = null;
		avatarSuccess = null;
		await tick();
		avatarDropzoneEl?.focus();
	}

	async function closeAvatarPanel(restoreFocus = true) {
		avatarPanelOpen = false;
		avatarDragOver = false;
		if (restoreFocus) {
			await tick();
			avatarTriggerEl?.focus();
		}
	}

	function handleAvatarDropzoneKeydown(e: KeyboardEvent) {
		if (e.key === 'Escape' && avatarPanelOpen && !avatarBusy) {
			if (document.querySelector('[role="dialog"]')) return;
			e.preventDefault();
			void closeAvatarPanel(true);
		}
	}

	function handleAccountWindowKeydown(e: KeyboardEvent) {
		if ((e.metaKey || e.ctrlKey) && e.key.toLowerCase() === 's') {
			if (
				displayNameFormEl &&
				!displayNameFormEl.closest('[hidden]') &&
				hasDisplayNameChange &&
				!savingDisplayName
			) {
				e.preventDefault();
				displayNameFormEl.requestSubmit();
			}
			return;
		}
		if (e.key !== 'Escape' || !avatarPanelOpen || avatarBusy || e.defaultPrevented) return;
		if (document.querySelector('[role="dialog"]')) return;
		e.preventDefault();
		void closeAvatarPanel(true);
	}

	function handleAvatarDropzoneClick(e: MouseEvent) {
		if (avatarBusy) return;
		const target = e.target as HTMLElement | null;
		if (target?.closest('button, label, input, a')) return;
		avatarFileInputEl?.click();
	}

	async function uploadAvatarFile(file: File) {
		avatarError = null;
		avatarSuccess = null;
		const sourceValidationMsg = validateAvatarSourceFile(file);
		if (sourceValidationMsg) {
			avatarError = sourceValidationMsg;
			return;
		}
		avatarBusy = true;
		try {
			const preparedFile = await optimizeAvatarFile(file);
			const validationMsg = validateAvatarFile(preparedFile);
			if (validationMsg) {
				avatarError = validationMsg;
				return;
			}
			const updated = await uploadBinaryAvatar<PrincipalResponse>('/api/v1/auth/me/avatar', preparedFile);
			authStore.setPrincipal(updated);
			void invalidateMiruQueries('users:', 'user:', 'history:users:');
			avatarSuccess = 'Avatar updated.';
			await closeAvatarPanel(true);
		} catch (err) {
			avatarError =
				err instanceof MiruApiError
					? err.detail
					: err instanceof Error
						? err.message
						: 'Failed to upload avatar';
		} finally {
			avatarBusy = false;
		}
	}

	function handleAvatarFileSelected(e: Event) {
		const input = e.currentTarget as HTMLInputElement;
		const file = input.files?.[0];
		if (!file) return;
		input.value = '';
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

	async function handleRemoveAvatar(): Promise<string | null> {
		if (avatarBusy || !authStore.principal?.hasCustomAvatar) return null;
		avatarError = null;
		avatarSuccess = null;
		avatarBusy = true;
		try {
			const updated = unwrap(await api.DELETE('/api/v1/auth/me/avatar'));
			authStore.setPrincipal(updated);
			void invalidateMiruQueries('users:', 'user:', 'history:users:');
			avatarSuccess = 'Custom avatar removed.';
			await closeAvatarPanel(true);
			return null;
		} catch (err) {
			const msg =
				err instanceof MiruApiError
					? err.detail
					: err instanceof Error
						? err.message
						: 'Failed to remove avatar';
			avatarError = msg;
			return msg;
		} finally {
			avatarBusy = false;
		}
	}

	function resetDisplayNameDraft() {
		profileDisplayName = savedOwnDisplayName;
		displayNameDirty = false;
		displayNameError = null;
		displayNameSuccess = null;
	}

	async function handleSaveDisplayName(e: SubmitEvent) {
		e.preventDefault();
		if (!authStore.authenticated || savingDisplayName) return;
		const trimmed = profileDisplayName.trim();
		const hadCustom = Boolean(authStore.principal?.hasCustomDisplayName);
		const currentSaved = savedOwnDisplayName.trim();

		if (trimmed === currentSaved) return;

		displayNameError = null;
		displayNameSuccess = null;
		savingDisplayName = true;
		try {
			if (!trimmed && hadCustom) {
				const updated = unwrap(
					await api.PATCH('/api/v1/auth/me/profile', {
						body: { clearDisplayName: true }
					})
				);
				authStore.setPrincipal(updated);
				void invalidateMiruQueries('users:', 'user:', 'history:users:');
				profileDisplayName = ownDisplayName(updated);
				displayNameDirty = false;
				displayNameSuccess = 'Custom display name cleared.';
			} else if (trimmed) {
				const updated = unwrap(
					await api.PATCH('/api/v1/auth/me/profile', {
						body: { displayName: trimmed }
					})
				);
				authStore.setPrincipal(updated);
				void invalidateMiruQueries('users:', 'user:', 'history:users:');
				profileDisplayName = ownDisplayName(updated);
				displayNameDirty = false;
				displayNameSuccess = 'Display name updated.';
			}
		} catch (err) {
			displayNameError =
				err instanceof MiruApiError
					? err.detail
					: err instanceof Error
						? err.message
						: 'Failed to update display name';
		} finally {
			savingDisplayName = false;
		}
	}

	async function handleClearDisplayName() {
		if (savingDisplayName) return;
		displayNameError = null;
		displayNameSuccess = null;

		if (!authStore.principal?.hasCustomDisplayName) {
			profileDisplayName = '';
			displayNameDirty = false;
			return;
		}

		savingDisplayName = true;
		try {
			const updated = unwrap(
				await api.PATCH('/api/v1/auth/me/profile', {
					body: { clearDisplayName: true }
				})
			);
			authStore.setPrincipal(updated);
			void invalidateMiruQueries('users:', 'user:', 'history:users:');
			profileDisplayName = ownDisplayName(updated);
			displayNameDirty = false;
			displayNameSuccess = 'Custom display name cleared.';
		} catch (err) {
			displayNameError =
				err instanceof MiruApiError
					? err.detail
					: err instanceof Error
						? err.message
						: 'Failed to clear display name';
		} finally {
			savingDisplayName = false;
		}
	}

	async function openManageMediaLinks() {
		const principal = authStore.principal;
		if (!principal || !authStore.isAdmin || mediaLinksLoading) return;
		mediaLinksLoading = true;
		mediaLinksError = null;
		try {
			const [accRes, usersRes, sheetComponent] = await Promise.all([
				api.GET('/api/v1/admin/accounts'),
				api.GET('/api/v1/users', { params: { query: { merged: false, includeStats: false } } }),
				manageAccountSheet.retry()
			]);
			if (!sheetComponent) {
				mediaLinksError = manageAccountSheet.error ?? 'Failed to load account manager.';
				return;
			}
			const accData = unwrap(accRes);
			const usersData = unwrap(usersRes);
			const selfAccount = accData.accounts.find((a) => a.id === principal.accountId) ?? null;
			if (!selfAccount) {
				mediaLinksError = 'Unable to load your admin account details.';
				return;
			}
			mediaLinksAccounts = accData.accounts;
			mediaLinksEmailLinkingEnabled = accData.emailLinkingEnabled ?? false;
			mediaLinksUsers = usersData.users;
			mediaLinksAccount = selfAccount;
			mediaLinksSheetOpen = true;
		} catch (err) {
			mediaLinksError = err instanceof MiruApiError ? err.detail : 'Failed to load media server users';
		} finally {
			mediaLinksLoading = false;
		}
	}

	async function handleMediaLinksUpdated(updated: AccountResponse) {
		mediaLinksAccount = updated;
		mediaLinksAccounts = mediaLinksAccounts.map((a) => (a.id === updated.id ? updated : a));
		await authStore.refreshPrincipal();
		await invalidateMiruQueries(
			queryKeys.selfLinkOptions(),
			'users:',
			'user:',
			'history:users:',
			'wrapped:',
			'highlights:',
			'stats:request-funnel-me:'
		);
	}

	async function handleMediaLinksTrackingChanged(result: UpdateUserTrackingResponse) {
		mediaLinksUsers = mediaLinksUsers.map((mu) =>
			mu.id === result.userId ? { ...mu, trackingIgnored: result.trackingIgnored } : mu
		);
		if (adminMediaUsersQuery.data) {
			adminMediaUsersQuery.setData(
				adminMediaUsersQuery.data.map((mu) =>
					mu.id === result.userId ? { ...mu, trackingIgnored: result.trackingIgnored } : mu
				)
			);
		}
		await invalidateMiruQueries('users:', 'user:', 'admin:console', 'admin:guardrails');
		if (result.discardedStreamCount > 0 && !streamsStore.isLive) {
			void streamsStore.refresh().catch(() => {});
		}
	}
</script>

<svelte:window onkeydown={handleAccountWindowKeydown} />

{#if authStore.principal}
	<div class="@container">
		<div class="grid grid-cols-1 gap-5 @4xl:grid-cols-12 @4xl:items-start">
			<section
				aria-labelledby="settings-identity-heading"
				class="flex min-w-0 flex-col gap-4 rounded-xl border border-border bg-surface p-4 shadow-xs sm:p-5 @4xl:col-span-7 dark:shadow-none"
			>
			<div class="flex flex-col gap-1">
				<h2 id="settings-identity-heading" class="font-heading text-base font-semibold text-fg-primary text-balance">
					Identity &amp; Account
				</h2>
				<p class="text-xs text-fg-secondary text-pretty">
					Update your profile photo and how your name appears across Miru.
				</p>
			</div>

			<!-- Calm resting identity row + expandable avatar dropzone grouped so no phantom flex gap appears when closed -->
			<div class="flex flex-col">
				<div class="flex min-w-0 flex-wrap items-center justify-between gap-3">
					<div class="flex min-w-0 flex-1 basis-[210px] items-center gap-3.5">
						<ProxiedImage
							src={authStore.principal.avatarUrl}
							alt={principalDisplayLabel}
							fallbackLabel={principalDisplayLabel}
							variant="avatar"
							width={56}
							height={56}
							eager
							class="h-14 w-14 shrink-0 text-base"
						/>

						<div class="flex min-w-0 flex-1 flex-col gap-1">
							<p class="truncate font-heading text-sm font-semibold text-fg-primary">
								{principalDisplayLabel}
							</p>
							<div class="flex min-w-0 flex-wrap items-center gap-x-2.5 gap-y-1 text-xs text-fg-secondary">
								{#if authStore.principal.role === 'ADMIN'}
									<Tag tone="primary">Admin</Tag>
								{/if}
								{#if isNoAuthPrincipal}
									<span class="whitespace-nowrap">Authentication disabled</span>
								{:else}
									<span class="whitespace-nowrap font-medium text-fg-secondary">
										@{authStore.principal.username}
									</span>
									<span class="whitespace-nowrap text-fg-muted">
										{authStore.authMode === 'none'
											? 'Auth disabled'
											: authStore.principal.authProvider === 'OIDC'
												? 'SSO'
												: 'Local'}
									</span>
									{#if authStore.principal.email}
										<span class="min-w-0 break-all text-fg-muted">{authStore.principal.email}</span>
									{/if}
								{/if}
							</div>
						</div>
					</div>

					<Button
						bind:ref={avatarTriggerEl}
						type="button"
						variant="outline"
						size="sm"
						class="min-h-11 shrink-0 sm:min-h-8"
						aria-expanded={avatarPanelOpen}
						aria-controls="settings-avatar-dropzone"
						onclick={() => {
							if (avatarPanelOpen) {
								void closeAvatarPanel(false);
							} else {
								void openAvatarPanel();
							}
						}}
					>
						{#if avatarPanelOpen}
							<X class="h-3.5 w-3.5" aria-hidden="true" />
							Close
						{:else}
							<Camera class="h-3.5 w-3.5" aria-hidden="true" />
							Change photo
						{/if}
					</Button>
				</div>

				<!-- Expandable Avatar Dropzone -->
				<div use:smoothResize={{ duration: 200 }}>
					{#if avatarPanelOpen}
						<!-- svelte-ignore a11y_no_noninteractive_element_interactions -->
						<!-- svelte-ignore a11y_click_events_have_key_events -->
						<div
							bind:this={avatarDropzoneEl}
							id="settings-avatar-dropzone"
							role="group"
							tabindex="-1"
							aria-label="Profile Avatar"
							onclick={handleAvatarDropzoneClick}
							ondragover={handleAvatarDragOver}
							ondragleave={handleAvatarDragLeave}
							ondrop={handleAvatarDrop}
							onkeydown={handleAvatarDropzoneKeydown}
							class={cn(
								'mt-4 flex flex-col items-center gap-2.5 rounded-xl border border-dashed px-4 py-5 text-center transition-colors outline-none focus-visible:ring-2 focus-visible:ring-focus-ring motion-reduce:transition-none',
								!avatarBusy && 'cursor-pointer',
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
										'min-h-11 focus-within:outline-2 focus-within:outline-offset-2 focus-within:outline-focus-ring sm:min-h-8',
										avatarBusy && 'pointer-events-none opacity-50'
									)}
								>
									<input
										bind:this={avatarFileInputEl}
										type="file"
										accept="image/png,image/jpeg,image/webp"
										aria-label="Upload Avatar"
										disabled={avatarBusy}
										onchange={handleAvatarFileSelected}
										class="sr-only"
									/>
									{avatarBusy ? 'Uploading…' : 'Choose image'}
								</label>
								<span class="text-xs text-fg-secondary">or drag and drop here</span>
							</div>
							<p class="text-xs text-fg-muted text-pretty">
								{#if avatarDragOver}
									Drop image to upload as your new avatar.
								{:else}
									PNG, JPEG, or WebP · up to 512 KiB (larger images are resized automatically)
								{/if}
							</p>
							{#if authStore.principal.hasCustomAvatar}
								<div class="flex flex-wrap items-center justify-center gap-2 pt-0.5">
									<ConfirmDestructiveButton
										id="settings-remove-avatar"
										title="Remove custom photo?"
										description="Your profile will revert to your media server avatar or initials."
										confirmLabel="Remove photo"
										busyLabel="Removing…"
										holdToConfirm={false}
										disabled={avatarBusy}
										onconfirm={handleRemoveAvatar}
									>
										<Trash2 class="h-3.5 w-3.5" aria-hidden="true" />
										Remove photo
									</ConfirmDestructiveButton>
								</div>
							{/if}
						</div>
					{/if}
				</div>
			</div>

			{#if avatarError}
				<div role="alert" class="rounded-lg border border-danger/50 bg-danger-soft px-3.5 py-2.5 text-xs text-danger">
					{avatarError}
				</div>
			{/if}
			<div aria-live="polite" aria-atomic="true" class={avatarSuccess ? undefined : 'sr-only'}>
				{#if avatarSuccess}
					<div role="status" class="animate-fade-in rounded-lg border border-success/50 bg-success-soft px-3.5 py-2.5 text-xs text-success">
						{avatarSuccess}
					</div>
				{/if}
			</div>

			<!-- Display Name Form -->
			<form
				bind:this={displayNameFormEl}
				onsubmit={handleSaveDisplayName}
				class="flex flex-col gap-2.5 border-t border-border pt-4"
			>
				<label for="settings-display-name" class="font-heading text-xs font-semibold text-fg-primary">
					Display name
				</label>
				<div class="flex flex-col gap-2 sm:flex-row sm:items-center">
					<input
						id="settings-display-name"
						type="text"
						maxlength={100}
						placeholder={authStore.principal.displayName || (isNoAuthPrincipal ? 'Admin' : authStore.principal.username) || 'Display name'}
						bind:value={profileDisplayName}
						oninput={() => {
							displayNameDirty = true;
							displayNameError = null;
							displayNameSuccess = null;
						}}
						class="min-h-11 w-full min-w-0 rounded-lg border border-input-border bg-canvas px-3 py-2 text-sm text-fg-primary placeholder:text-fg-muted focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:min-h-9 sm:flex-1"
					/>
					<div class="flex flex-wrap items-center gap-2 sm:shrink-0">
						<Button
							type="submit"
							variant={hasDisplayNameChange ? 'primary' : 'secondary'}
							size="md"
							class="min-h-11 sm:min-h-9"
							disabled={savingDisplayName || !hasDisplayNameChange}
						>
							{#if savingDisplayName}
								{willClearCustomDisplayName ? 'Clearing…' : 'Saving…'}
							{:else if willClearCustomDisplayName}
								Use server name
							{:else}
								Save
							{/if}
						</Button>
						{#if hasDisplayNameChange}
							<Button
								type="button"
								variant="ghost"
								size="md"
								class="min-h-11 sm:min-h-9"
								disabled={savingDisplayName}
								onclick={resetDisplayNameDraft}
							>
								Discard
							</Button>
						{:else if authStore.principal.hasCustomDisplayName}
							<Button
								type="button"
								variant="ghost"
								size="md"
								class="min-h-11 sm:min-h-9"
								disabled={savingDisplayName}
								onclick={() => void handleClearDisplayName()}
							>
								Use server name
							</Button>
						{/if}
					</div>
				</div>
				{#if authStore.principal.hasCustomDisplayName}
					<p class="text-xs text-fg-muted text-pretty">
						Custom name shown across Miru instead of your media server name.
					</p>
				{:else if authStore.principal.displayName && authStore.principal.displayName !== authStore.principal.username}
					<p class="text-xs text-fg-muted text-pretty">
						Inherited from your media server ({authStore.principal.displayName}). Enter a name to override.
					</p>
				{:else if isNoAuthPrincipal}
					<p class="text-xs text-fg-muted text-pretty">
						Enter a display name to show across Miru instead of the default Admin label.
					</p>
				{:else}
					<p class="text-xs text-fg-muted text-pretty">
						Enter a display name to show across Miru instead of your username.
					</p>
				{/if}
				{#if displayNameError}
					<div role="alert" class="rounded-lg border border-danger/50 bg-danger-soft px-3.5 py-2.5 text-xs text-danger">
						{displayNameError}
					</div>
				{/if}
				<div aria-live="polite" aria-atomic="true" class={displayNameSuccess ? undefined : 'sr-only'}>
					{#if displayNameSuccess}
						<div role="status" class="animate-fade-in rounded-lg border border-success/50 bg-success-soft px-3.5 py-2.5 text-xs text-success">
							{displayNameSuccess}
						</div>
					{/if}
				</div>
			</form>
		</section>

		<!-- Media Server Links -->
		<section
			aria-labelledby="settings-media-links-heading"
			class="flex min-w-0 flex-col gap-3 rounded-xl border border-border bg-surface p-4 shadow-xs sm:p-5 @4xl:col-span-5 dark:shadow-none"
		>
			<div class="flex flex-wrap items-start justify-between gap-3">
				<div class="flex min-w-0 flex-1 basis-[220px] flex-col gap-1">
					<h2 id="settings-media-links-heading" class="font-heading text-base font-semibold text-fg-primary text-balance">
						Media Server Links
					</h2>
					<p class="text-xs text-fg-secondary text-pretty">
						{#if linkedCount > 0}
							Linked to {linkedCount} {linkedCount === 1 ? 'media server profile' : 'media server profiles'} powering your personal history, stats, highlights{capabilitiesStore.mediaRequestsEnabled && (capabilitiesStore.seerrIntegrationEnabled || serversStore.hasMediaRequestServer) ? ', requests,' : ''} and Year in Review.
						{:else if authStore.isAdmin}
							Link your media server profile to power your personal history, stats, highlights{capabilitiesStore.mediaRequestsEnabled && (capabilitiesStore.seerrIntegrationEnabled || serversStore.hasMediaRequestServer) ? ', requests,' : ''} and Year in Review.
						{:else if selfLinkServers.length > 0}
							Verify and link a media server profile below to power your personal history, stats, highlights{capabilitiesStore.mediaRequestsEnabled && (capabilitiesStore.seerrIntegrationEnabled || serversStore.hasMediaRequestServer) ? ', requests,' : ''} and Year in Review.
						{:else}
							Your account is not linked to a media server profile yet. Ask a server administrator to link your profile.
						{/if}
					</p>
				</div>
				{#if authStore.isAdmin}
					<Button
						type="button"
						variant="outline"
						size="sm"
						class="min-h-11 shrink-0 sm:min-h-8"
						disabled={mediaLinksLoading}
						onclick={() => void openManageMediaLinks()}
					>
						<Link2 class="h-3.5 w-3.5" aria-hidden="true" />
						{mediaLinksLoading ? 'Loading…' : 'Manage media links'}
					</Button>
				{/if}
			</div>

			<div aria-live="polite" aria-atomic="true" class={selfLinkNotice ? undefined : 'sr-only'}>
				{#if selfLinkNotice}
					<div
						role="status"
						class="animate-fade-in flex items-center justify-between gap-2 rounded-lg border border-success/40 bg-success-soft px-3.5 py-2.5 text-xs text-success"
					>
						<div class="flex min-w-0 items-center gap-2">
							<Check class="h-3.5 w-3.5 shrink-0" aria-hidden="true" />
							<span class="min-w-0 text-pretty">{selfLinkNotice}</span>
						</div>
						<button
							type="button"
							aria-label="Dismiss notice"
							onclick={() => (selfLinkNotice = null)}
							class="inline-flex h-11 w-11 shrink-0 cursor-pointer items-center justify-center rounded text-success/80 hover:text-success focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring sm:h-7 sm:w-7"
						>
							<X class="h-3.5 w-3.5" aria-hidden="true" />
						</button>
					</div>
				{/if}
			</div>

			{#if linkedMediaUsers.length > 0}
				<ul aria-label="Linked media server profiles" class="flex flex-col gap-2">
					{#each linkedMediaUsers as profile (profile.id)}
						{@const isTrackingOff = authStore.isAdmin && Boolean(trackingIgnoredByUserId.get(profile.id))}
						{@const sourceLabel = formatLinkSourceLabel(profile.linkSource)}
						<li class="flex flex-col gap-1.5 rounded-lg bg-elevated px-3.5 py-2.5">
							<div class="flex min-w-0 flex-wrap items-center justify-between gap-2">
								<ServerBadge serverId={profile.serverId} />
								{#if sourceLabel}
									<Tag tone={linkSourceTagTone(profile.linkSource)}>{sourceLabel}</Tag>
								{/if}
							</div>
							<div class="flex min-w-0 flex-wrap items-center justify-between gap-x-2.5 gap-y-1 text-xs">
								<div class="flex min-w-0 items-center gap-1.5">
									<span class="truncate font-heading font-semibold text-fg-primary">
										{profile.displayName || profile.username}
									</span>
									{#if profile.displayName && profile.displayName !== profile.username}
										<span class="truncate text-fg-muted">@{profile.username}</span>
									{/if}
								</div>
								{#if isTrackingOff}
									<StatusBadge tone="warning" class="shrink-0">
										{#snippet indicator()}
											<EyeOff class="h-3 w-3 shrink-0" aria-hidden="true" />
										{/snippet}
										Tracking off
									</StatusBadge>
								{/if}
							</div>
						</li>
					{/each}
				</ul>
				{#if !authStore.isAdmin}
					<p class="text-xs text-fg-muted text-pretty">
						Need to change or remove a link? Contact your server administrator.
					</p>
				{/if}
			{/if}

			{#if selfLinkOptionsLoading}
				<div
					role="status"
					aria-busy="true"
					class={cn('flex flex-col gap-2', linkedMediaUsers.length > 0 && 'border-t border-border pt-3.5')}
				>
					<span class="sr-only">Checking available media servers…</span>
					<Skeleton tone="muted" class="h-3.5 w-32" />
					<Skeleton rounded="lg" class="h-12 w-full" />
				</div>
			{:else if !authStore.isAdmin && selfLinkOptionsQuery.error && !selfLinkOptionsQuery.data}
				<div
					role="alert"
					class={cn(
						'flex flex-wrap items-center justify-between gap-2 rounded-lg border border-danger/40 bg-danger-soft px-3.5 py-2.5 text-xs text-danger',
						linkedMediaUsers.length > 0 && 'mt-0.5'
					)}
				>
					<div class="flex min-w-0 items-center gap-2">
						<AlertTriangle class="h-3.5 w-3.5 shrink-0" aria-hidden="true" />
						<span class="text-pretty">{selfLinkOptionsQuery.error}</span>
					</div>
					<Button
						type="button"
						variant="outline"
						size="sm"
						class="min-h-11 shrink-0 sm:min-h-7"
						onclick={() => void selfLinkOptionsQuery.refetch()}
					>
						<RefreshCw class="h-3 w-3" aria-hidden="true" />
						Retry
					</Button>
				</div>
			{:else if selfLinkServers.length > 0}
				<div
					data-testid="settings-self-link-options"
					class={cn('flex flex-col gap-2.5', linkedMediaUsers.length > 0 && 'border-t border-border pt-3.5')}
				>
					<h3 class="font-heading text-xs font-semibold text-fg-primary">
						{linkedCount > 0 ? 'Link another media server' : 'Available to link'}
					</h3>
					<ul aria-label="Media servers available to link" class="flex flex-col gap-2">
						{#each selfLinkServers as srv (srv.serverId)}
							<li class="flex flex-wrap items-center justify-between gap-2.5 rounded-lg bg-elevated px-3.5 py-2.5">
								<div class="flex min-w-0 flex-1 flex-col gap-1">
									<ServerBadge
										serverId={srv.serverId}
										serverType={srv.serverType}
										serverName={srv.serverName}
									/>
									<span class="text-xs text-fg-muted">
										Verify with {formatSelfLinkFlowLabel(srv.flowType)}
									</span>
								</div>
								<Button
									type="button"
									variant={selfLinkServers.length === 1 && linkedCount === 0
										? 'primary'
										: 'outline'}
									size="sm"
									aria-label={`Link account on ${srv.serverName}`}
									class="min-h-11 shrink-0 sm:min-h-8"
									onclick={() => openSelfLinkModal(srv.serverId)}
								>
									<Link2 class="h-3.5 w-3.5" aria-hidden="true" />
									Link account
								</Button>
							</li>
						{/each}
					</ul>
				</div>
			{:else if showSelfLinkLockedNotice}
				<div
					role="note"
					data-testid="settings-self-link-locked-notice"
					class="flex items-start gap-2 rounded-lg bg-elevated px-3.5 py-2.5 text-xs text-fg-secondary"
				>
					<Lock class="mt-0.5 h-3.5 w-3.5 shrink-0 text-fg-muted" aria-hidden="true" />
					<p class="text-pretty">
						Self-service account linking is locked for your account by an administrator.
					</p>
				</div>
			{/if}

			{#if mediaLinksError}
				<div role="alert" class="rounded-lg border border-danger/50 bg-danger-soft px-3.5 py-2.5 text-xs text-danger">
					{mediaLinksError}
				</div>
			{/if}
		</section>
		</div>
	</div>
{/if}

{#if !authStore.isAdmin && canUseSelfServiceLinking(authStore)}
	<SelfLinkMediaServerModal
		bind:open={selfLinkModalOpen}
		options={selfLinkServers}
		initialServerId={selfLinkInitialServerId}
		onlinked={handleSelfLinked}
	/>
{/if}

{#if authStore.isAdmin && manageAccountSheet.Component}
	{@const ManageAccountSheet = manageAccountSheet.Component}
	<ManageAccountSheet
		bind:open={mediaLinksSheetOpen}
		account={mediaLinksAccount}
		accounts={mediaLinksAccounts}
		mediaUsers={mediaLinksUsers}
		emailLinkingEnabled={mediaLinksEmailLinkingEnabled}
		initialTab="links"
		onupdated={handleMediaLinksUpdated}
		ontrackingchanged={handleMediaLinksTrackingChanged}
	/>
{:else if authStore.isAdmin && mediaLinksSheetOpen && manageAccountSheet.error}
	<LazyLoadFallback
		variant="floating"
		label="account manager"
		error={manageAccountSheet.error}
		onretry={() => void manageAccountSheet.retry()}
		ondismiss={() => {
			mediaLinksSheetOpen = false;
			manageAccountSheet.reset();
		}}
	/>
{/if}
