<script lang="ts">
	import { tick } from 'svelte';
	import { Dialog } from 'bits-ui';
	import ChevronDown from '@lucide/svelte/icons/chevron-down';
	import Eye from '@lucide/svelte/icons/eye';
	import EyeOff from '@lucide/svelte/icons/eye-off';
	import Link2 from '@lucide/svelte/icons/link-2';
	import X from '@lucide/svelte/icons/x';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type { AccountResponse, MiruRole, UserSummaryDto } from '$api/types';
	import Button from '$components/ui/Button.svelte';
	import OverlayScrollbar from '$components/ui/OverlayScrollbar.svelte';
	import SegmentedControl, { type SegmentOption } from '$components/ui/SegmentedControl.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import MediaUserPicker from './MediaUserPicker.svelte';
	import PasswordStrengthChecklist from './PasswordStrengthChecklist.svelte';
	import ProxiedImage from './ProxiedImage.svelte';
	import ServerBadge from './ServerBadge.svelte';
	import {
		USERNAME_FORMAT_HINT,
		suggestUsernameFromMediaUser,
		validateAccountEmail,
		validateAccountUsername
	} from '$lib/accounts';
	import { sheetDrag } from '$lib/actions/sheetDrag';
	import { modalBanner } from '$lib/motion';
	import { cn, shouldAutoFocusInput, validatePassword } from '$lib/utils';

	type Props = {
		open: boolean;
		/** Optional media user to pre-fill and link immediately after the account is created. */
		initialLinkedMediaUser?: UserSummaryDto | null;
		/** Optional existing accounts used to show ownership indicators in the collapsible media-user picker. */
		accounts?: ReadonlyArray<AccountResponse>;
		/** Optional unmerged media-server users (`GET /api/v1/users?merged=false`) for inline linking when creating a USER account from `/users`. */
		mediaUsers?: ReadonlyArray<UserSummaryDto>;
		oncreated?: (
			account: AccountResponse,
			linkedLabel?: string,
			linkError?: string
		) => void | Promise<void>;
	};

	let {
		open = $bindable(false),
		initialLinkedMediaUser = null,
		accounts = [],
		mediaUsers = [],
		oncreated
	}: Props = $props();

	const ROLE_OPTIONS: ReadonlyArray<SegmentOption<MiruRole>> = [
		{ value: 'USER', label: 'User' },
		{ value: 'ADMIN', label: 'Admin' }
	];

	let username = $state('');
	let displayName = $state('');
	let email = $state('');
	let password = $state('');
	let showPassword = $state(false);
	let role = $state<MiruRole>('USER');
	let submitting = $state(false);
	let error = $state<string | null>(null);
	let invalidField = $state<'username' | 'email' | 'password' | null>(null);
	let confirmDiscardOpen = $state(false);
	let initialUsername = $state('');
	let initialDisplayName = $state('');
	let linkPickerOpen = $state(false);
	let selectedMediaUserIds = $state<string[]>([]);
	let bodyScrollEl: HTMLDivElement | undefined = $state();
	let dialogContentEl: HTMLDivElement | null = $state(null);
	let overlayEl: HTMLDivElement | null = $state(null);
	let usernameInputEl: HTMLInputElement | undefined = $state();
	let emailInputEl: HTMLInputElement | undefined = $state();
	let passwordInputEl: HTMLInputElement | undefined = $state();
	let keepEditingBtnEl: HTMLButtonElement | null = $state(null);
	let lastFocusedBeforeDiscard: HTMLElement | null = null;
	let wasOpen = false;

	const showOptionalLinkPicker = $derived(
		!initialLinkedMediaUser && role === 'USER' && mediaUsers.length > 0
	);

	const mediaUserOwnerById = $derived.by(() => {
		const owners = new Map<string, AccountResponse>();
		for (const acc of accounts) {
			for (const muId of acc.linkedMediaUserIds) {
				owners.set(muId, acc);
			}
		}
		return owners;
	});

	const hasUnsavedChanges = $derived(
		username.trim() !== initialUsername ||
			displayName.trim() !== initialDisplayName ||
			email.trim().length > 0 ||
			password.length > 0 ||
			role !== 'USER' ||
			selectedMediaUserIds.length > 0
	);

	$effect(() => {
		if (!dialogContentEl) return;
		const drag = sheetDrag(dialogContentEl, {
			getOverlay: () => overlayEl,
			onDismiss: () => requestClose()
		});
		return () => drag.destroy();
	});

	$effect(() => {
		if (open && !wasOpen) {
			wasOpen = true;
			error = null;
			invalidField = null;
			confirmDiscardOpen = false;
			lastFocusedBeforeDiscard = null;
			password = '';
			showPassword = false;
			role = 'USER';
			email = '';
			linkPickerOpen = false;
			selectedMediaUserIds = [];
			if (initialLinkedMediaUser) {
				username = suggestUsernameFromMediaUser(initialLinkedMediaUser.username);
				displayName = initialLinkedMediaUser.hasCustomDisplayName
					? (initialLinkedMediaUser.displayName ?? '')
					: '';
			} else {
				username = '';
				displayName = '';
			}
			initialUsername = username.trim();
			initialDisplayName = displayName.trim();
		} else if (!open && wasOpen) {
			wasOpen = false;
			error = null;
			invalidField = null;
			confirmDiscardOpen = false;
			lastFocusedBeforeDiscard = null;
			showPassword = false;
			linkPickerOpen = false;
			selectedMediaUserIds = [];
		}
	});

	function closeImmediate() {
		open = false;
		error = null;
		invalidField = null;
		confirmDiscardOpen = false;
		lastFocusedBeforeDiscard = null;
		password = '';
		showPassword = false;
		linkPickerOpen = false;
		selectedMediaUserIds = [];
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
		} else {
			usernameInputEl?.focus() ?? dialogContentEl?.focus({ preventScroll: true });
		}
		lastFocusedBeforeDiscard = null;
	}

	function requestClose() {
		if (submitting) return;
		if (hasUnsavedChanges) {
			void openDiscardConfirm();
			return;
		}
		closeImmediate();
	}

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

	function handleOpenChange(v: boolean) {
		if (v) {
			open = true;
			return;
		}
		requestClose();
	}

	function handleDialogKeydown(e: KeyboardEvent) {
		if ((e.metaKey || e.ctrlKey) && e.key === 'Enter' && !confirmDiscardOpen) {
			const formEl = (e.currentTarget as HTMLElement | null)?.querySelector('form');
			if (formEl) {
				e.preventDefault();
				formEl.requestSubmit();
			}
		}
	}

	async function handleSubmit(e: SubmitEvent) {
		e.preventDefault();
		if (submitting) return;
		error = null;
		invalidField = null;
		confirmDiscardOpen = false;

		const trimmedUsername = username.trim();
		const usernameError = validateAccountUsername(trimmedUsername);
		if (usernameError) {
			error = usernameError;
			invalidField = 'username';
			usernameInputEl?.focus();
			return;
		}

		const emailError = validateAccountEmail(email);
		if (emailError) {
			error = emailError;
			invalidField = 'email';
			emailInputEl?.focus();
			return;
		}

		const passwordError = validatePassword(password);
		if (passwordError) {
			error = passwordError;
			invalidField = 'password';
			passwordInputEl?.focus();
			return;
		}

		submitting = true;
		try {
			let created = unwrap(
				await api.POST('/api/v1/admin/accounts', {
					body: {
						username: trimmedUsername,
						password,
						email: email.trim() || null,
						displayName: displayName.trim() || null,
						role
					}
				})
			);

			let linkedLabel: string | undefined;
			let linkError: string | undefined;
			const linkIds = initialLinkedMediaUser
				? initialLinkedMediaUser.linkedProfiles && initialLinkedMediaUser.linkedProfiles.length > 0
					? initialLinkedMediaUser.linkedProfiles.map((p) => p.userId)
					: [initialLinkedMediaUser.id]
				: role === 'USER'
					? selectedMediaUserIds
					: [];

			if (linkIds.length > 0) {
				try {
					created = unwrap(
						await api.PUT('/api/v1/admin/accounts/{id}/media-users', {
							params: { path: { id: created.id } },
							body: { linkedMediaUserIds: linkIds }
						})
					);
					if (initialLinkedMediaUser) {
						linkedLabel = initialLinkedMediaUser.displayName || initialLinkedMediaUser.username;
					} else if (linkIds.length === 1) {
						const matched = mediaUsers.find((mu) => mu.id === linkIds[0]);
						linkedLabel = matched ? matched.displayName || matched.username : '1 media-server user';
					} else {
						linkedLabel = `${linkIds.length} media-server users`;
					}
				} catch (err) {
					// Account was already created; surface the link error so the admin can finish linking in Manage Account instead of hitting duplicate username on retry
					linkedLabel = undefined;
					linkError =
						err instanceof MiruApiError
							? err.detail
							: 'Failed to link media-server user automatically.';
				}
			}

			open = false;
			username = '';
			displayName = '';
			email = '';
			password = '';
			showPassword = false;
			role = 'USER';
			linkPickerOpen = false;
			selectedMediaUserIds = [];
			await oncreated?.(created, linkedLabel, linkError);
		} catch (err) {
			error = err instanceof MiruApiError ? err.detail : 'Failed to create account';
		} finally {
			submitting = false;
		}
	}
</script>

<Dialog.Root {open} onOpenChange={handleOpenChange}>
	<Dialog.Portal>
		<Dialog.Overlay
			bind:ref={overlayEl}
			class="miru-modal-backdrop fixed inset-0 z-50 data-[state=open]:animate-fade-in data-[state=closed]:animate-sheet-overlay-out md:data-[state=closed]:animate-fade-out"
		/>
		<Dialog.Content
			bind:ref={dialogContentEl}
			onkeydown={handleDialogKeydown}
			onEscapeKeydown={(e) => {
				if (confirmDiscardOpen) {
					e.preventDefault();
					void dismissDiscardConfirm();
					return;
				}
				if (submitting || hasUnsavedChanges) {
					e.preventDefault();
					requestClose();
				}
			}}
			onInteractOutside={(e) => {
				if (submitting || hasUnsavedChanges || confirmDiscardOpen) {
					e.preventDefault();
					if (confirmDiscardOpen) {
						keepEditingBtnEl?.focus();
					} else {
						requestClose();
					}
				}
			}}
			onOpenAutoFocus={(e) => {
				if (!shouldAutoFocusInput()) {
					e.preventDefault();
					dialogContentEl?.focus({ preventScroll: true });
					return;
				}
				if (usernameInputEl) {
					e.preventDefault();
					usernameInputEl.focus();
				}
			}}
			class="fixed inset-x-0 bottom-0 z-50 flex max-h-[92dvh] flex-col overflow-hidden rounded-t-2xl border-t border-border-strong bg-surface shadow-2xl focus:outline-none data-[state=open]:animate-sheet-up data-[state=closed]:animate-sheet-down md:inset-auto md:top-1/2 md:left-1/2 md:max-h-[88dvh] md:w-[min(560px,calc(100vw-2rem))] md:-translate-x-1/2 md:-translate-y-1/2 md:rounded-2xl md:border md:data-[state=open]:animate-fade-in md:data-[state=closed]:animate-fade-out safe-pb"
		>
			<div
				data-sheet-drag-handle
				class="flex shrink-0 cursor-grab touch-none justify-center pt-2.5 pb-1 active:cursor-grabbing md:hidden"
			>
				<div class="h-1 w-10 rounded-full bg-border-strong"></div>
			</div>
			<form onsubmit={handleSubmit} novalidate class="flex min-h-0 flex-1 flex-col">
				<!-- Fixed Header -->
				<div class="shrink-0 border-b border-border px-5 pt-2 pb-3.5 md:pt-4">
					<div class="flex items-start justify-between gap-3">
						<div class="min-w-0 flex-1">
							<Dialog.Title class="truncate font-heading text-base font-semibold text-fg-primary">
								Create Local Account
							</Dialog.Title>
							<Dialog.Description class="mt-0.5 text-xs text-fg-secondary">
								{initialLinkedMediaUser
									? `Create a Miru login and link it to ${initialLinkedMediaUser.displayName || initialLinkedMediaUser.username}`
									: 'Create a local username and password account for Miru'}
							</Dialog.Description>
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
				</div>

				{#if confirmDiscardOpen}
					<div
						transition:modalBanner={{ duration: 200 }}
						role="alert"
						class="flex shrink-0 flex-wrap items-center justify-between gap-2 border-b border-warning/40 bg-warning-soft px-5 py-2.5 text-xs"
					>
						<span class="font-heading font-semibold text-warning">
							Discard this new account draft?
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
								onclick={closeImmediate}
								class="min-h-11 sm:min-h-8"
							>
								Discard
							</Button>
						</div>
					</div>
				{/if}

				{#if error}
					<div
						id="create-account-error"
						transition:modalBanner={{ duration: 220 }}
						role="alert"
						class="shrink-0 border-b border-danger/40 bg-danger-soft px-5 py-2.5 text-xs text-danger"
					>
						{error}
					</div>
				{/if}

				<!-- Scrollable Body -->
				<div class="relative flex min-h-0 flex-1 flex-col">
					<div
						bind:this={bodyScrollEl}
						class="miru-overlay-scroll min-h-0 flex-1 overflow-y-auto px-5 py-4"
					>
						<div class="flex flex-col gap-3.5">
							{#if initialLinkedMediaUser}
								{@const linkedName =
									initialLinkedMediaUser.displayName || initialLinkedMediaUser.username}
								<div
									class="flex flex-wrap items-center justify-between gap-2.5 rounded-xl bg-elevated px-3.5 py-2.5 text-xs"
								>
									<div class="flex min-w-0 items-center gap-2.5">
										<ProxiedImage
											src={initialLinkedMediaUser.avatarUrl}
											alt=""
											fallbackLabel={linkedName}
											variant="avatar"
											width={32}
											height={32}
											class="h-8 w-8 shrink-0 text-xs"
										/>
										<span class="min-w-0 truncate text-fg-secondary">
											Will link to
											<strong class="font-semibold text-fg-primary">{linkedName}</strong>
										</span>
									</div>
									{#if initialLinkedMediaUser.serverType || initialLinkedMediaUser.serverName}
										<ServerBadge
											serverId={initialLinkedMediaUser.serverId}
											serverType={initialLinkedMediaUser.serverType}
											serverName={initialLinkedMediaUser.serverName}
										/>
									{/if}
								</div>
							{/if}

							<div class="grid grid-cols-1 gap-3.5 sm:grid-cols-2">
								<div class="flex flex-col gap-1">
									<label for="create-account-username" class="font-heading text-xs font-semibold text-fg-primary">
										Username
									</label>
									<input
										id="create-account-username"
										bind:this={usernameInputEl}
										type="text"
										required
										minlength={3}
										maxlength={64}
										autocomplete="username"
										aria-invalid={invalidField === 'username' ? 'true' : undefined}
										aria-describedby={invalidField === 'username'
											? 'create-account-error create-account-username-hint'
											: 'create-account-username-hint'}
										bind:value={username}
										oninput={() => {
											if (invalidField === 'username') invalidField = null;
										}}
										class={cn(
											'rounded-lg border bg-canvas px-3 py-2 text-sm text-fg-primary placeholder:text-fg-muted focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring',
											invalidField === 'username' ? 'border-danger' : 'border-input-border'
										)}
									/>
									<span id="create-account-username-hint" class="text-xs text-fg-muted">
										{USERNAME_FORMAT_HINT}
									</span>
								</div>

								<label class="flex flex-col gap-1">
									<span class="font-heading text-xs font-semibold text-fg-primary">
										Display Name (optional)
									</span>
									<input
										type="text"
										maxlength={100}
										placeholder={initialLinkedMediaUser
											? initialLinkedMediaUser.displayName || initialLinkedMediaUser.username
											: 'Defaults to username'}
										bind:value={displayName}
										class="rounded-lg border border-input-border bg-canvas px-3 py-2 text-sm text-fg-primary placeholder:text-fg-muted focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
									/>
								</label>
							</div>

							<label class="flex flex-col gap-1">
								<span class="font-heading text-xs font-semibold text-fg-primary">
									Email (optional)
								</span>
								<input
									bind:this={emailInputEl}
									type="email"
									autocomplete="email"
									aria-invalid={invalidField === 'email' ? 'true' : undefined}
									aria-describedby={invalidField === 'email' ? 'create-account-error' : undefined}
									bind:value={email}
									oninput={() => {
										if (invalidField === 'email') invalidField = null;
									}}
									class={cn(
										'rounded-lg border bg-canvas px-3 py-2 text-sm text-fg-primary placeholder:text-fg-muted focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring',
										invalidField === 'email' ? 'border-danger' : 'border-input-border'
									)}
								/>
							</label>

							<div class="flex flex-col gap-1.5">
								<label for="create-account-password" class="font-heading text-xs font-semibold text-fg-primary">
									Password
								</label>
								<div class="relative">
									<input
										id="create-account-password"
										bind:this={passwordInputEl}
										type={showPassword ? 'text' : 'password'}
										required
										minlength={12}
										autocomplete="new-password"
										aria-invalid={invalidField === 'password' ? 'true' : undefined}
										aria-describedby={invalidField === 'password'
											? 'create-account-error create-account-password-rules'
											: 'create-account-password-rules'}
										bind:value={password}
										oninput={() => {
											if (invalidField === 'password') invalidField = null;
										}}
										class={cn(
											'min-h-11 w-full rounded-lg border bg-canvas py-2 pr-12 pl-3 text-sm text-fg-primary placeholder:text-fg-muted focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring sm:min-h-0 sm:pr-10',
											password.length > 0 && 'font-mono',
											invalidField === 'password' ? 'border-danger' : 'border-input-border'
										)}
									/>
									<button
										type="button"
										aria-label={showPassword ? 'Hide password' : 'Show password'}
										onclick={() => (showPassword = !showPassword)}
										class="absolute top-1/2 right-0 inline-flex h-11 w-11 -translate-y-1/2 cursor-pointer items-center justify-center rounded-md text-fg-muted transition-colors hover:bg-elevated hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:right-1 sm:h-8 sm:w-8"
									>
										<span aria-hidden="true" class="miru-icon-swap h-4 w-4">
											<span class="miru-icon-swap-layer" data-active={showPassword ? 'true' : 'false'}>
												<EyeOff class="h-4 w-4" />
											</span>
											<span class="miru-icon-swap-layer" data-active={!showPassword ? 'true' : 'false'}>
												<Eye class="h-4 w-4" />
											</span>
										</span>
									</button>
								</div>
								<PasswordStrengthChecklist id="create-account-password-rules" {password} />
							</div>

							<div class="flex flex-col gap-2 rounded-xl bg-elevated p-3.5">
								<span class="font-heading text-xs font-semibold text-fg-primary">Role</span>
								<SegmentedControl
									options={ROLE_OPTIONS}
									value={role}
									onchange={(next) => (role = next)}
									label="Account role"
									fullWidth
								/>
								<span class="text-xs text-fg-muted">
									{role === 'ADMIN'
										? 'Full administrative access.'
										: 'Scoped to linked media-server users.'}
								</span>
							</div>

							{#if showOptionalLinkPicker}
								<div class="flex flex-col gap-2.5 rounded-xl bg-elevated p-3.5">
									<button
										type="button"
										aria-expanded={linkPickerOpen}
										aria-controls="create-account-link-picker"
										onclick={() => (linkPickerOpen = !linkPickerOpen)}
										class="flex min-h-11 w-full cursor-pointer items-center justify-between gap-2 rounded-lg text-left transition-colors hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:min-h-0"
									>
										<span class="flex min-w-0 items-center gap-2">
											<Link2 class="h-3.5 w-3.5 shrink-0 text-fg-muted" aria-hidden="true" />
											<span class="font-heading text-xs font-semibold text-fg-primary">
												Link media-server user
											</span>
											<Tag tone={selectedMediaUserIds.length > 0 ? 'primary' : 'neutral'}>
												{selectedMediaUserIds.length > 0
													? `${selectedMediaUserIds.length} selected`
													: 'Optional'}
											</Tag>
										</span>
										<ChevronDown
											aria-hidden="true"
											class={cn(
												'h-4 w-4 shrink-0 text-fg-muted transition-transform duration-150 motion-reduce:transition-none',
												linkPickerOpen && 'rotate-180'
											)}
										/>
									</button>
									<p class="text-xs text-fg-muted text-pretty">
										Link one media-server profile per server now so this viewer can see their playback stats on first sign-in.
									</p>
									{#if linkPickerOpen}
										<div id="create-account-link-picker" class="pt-1">
											<MediaUserPicker
												{mediaUsers}
												selectedIds={selectedMediaUserIds}
												ontoggle={toggleMediaUser}
												ownerById={mediaUserOwnerById}
											/>
										</div>
									{/if}
								</div>
							{/if}
						</div>
					</div>
					<OverlayScrollbar target={bodyScrollEl} />
				</div>

				<!-- Fixed Footer -->
				<div
					class="flex shrink-0 items-center justify-end gap-2 border-t border-border bg-surface px-5 py-3.5"
				>
					<Button
						type="button"
						variant="ghost"
						size="sm"
						disabled={submitting}
						onclick={requestClose}
						class="min-h-11 sm:min-h-8"
					>
						Cancel
					</Button>
					<Button
						type="submit"
						variant="primary"
						size="sm"
						disabled={submitting}
						class="min-h-11 sm:min-h-8"
					>
						{submitting ? 'Creating…' : 'Create Account'}
					</Button>
				</div>
			</form>
		</Dialog.Content>
	</Dialog.Portal>
</Dialog.Root>
