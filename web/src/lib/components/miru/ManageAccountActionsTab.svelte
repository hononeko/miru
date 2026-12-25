<script lang="ts">
	import Eye from '@lucide/svelte/icons/eye';
	import EyeOff from '@lucide/svelte/icons/eye-off';
	import GitMerge from '@lucide/svelte/icons/git-merge';
	import Trash2 from '@lucide/svelte/icons/trash-2';
	import UserCheck from '@lucide/svelte/icons/user-check';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type { AccountResponse, MiruRole } from '$api/types';
	import Button, { buttonVariants } from '$components/ui/Button.svelte';
	import Checkbox from '$components/ui/Checkbox.svelte';
	import SegmentedControl from '$components/ui/SegmentedControl.svelte';
	import Select from '$components/ui/Select.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import PasswordStrengthChecklist from './PasswordStrengthChecklist.svelte';
	import {
		USERNAME_FORMAT_HINT,
		accountLabel,
		formatAuthProviderLabel,
		isNoAuthAccount,
		isUnclaimedAccount,
		validateAccountEmail,
		validateAccountUsername
	} from '$lib/accounts';
	import { modalBanner } from '$lib/motion';
	import { authStore } from '$stores/auth.svelte';
	import { cn, validatePassword } from '$lib/utils';

	type Props = {
		target: AccountResponse;
		realAccounts: ReadonlyArray<AccountResponse>;
		mergeConflictingServerNames: ReadonlyArray<string>;
		hasUnsavedDraftChanges: boolean;
		submitting: boolean;
		deleteGuard: string | null;
		tabTransitionClass: string;
		activateExpanded: boolean;
		activateUsername: string;
		activatePassword: string;
		showActivatePassword: boolean;
		activateEmail: string;
		activateRole: MiruRole;
		activating: boolean;
		activateError: string | null;
		activateInvalidField: 'username' | 'email' | 'password' | null;
		mergeExpanded: boolean;
		mergeTargetId: string;
		mergeReplaceConflicts: boolean;
		mergeError: string | null;
		mergeTriggerRef?: HTMLButtonElement | null;
		deleteTriggerRef?: HTMLButtonElement | null;
		onActivated: (activated: AccountResponse) => Promise<void>;
		onRequestMerge: () => void;
		onRequestDelete: () => void;
		onBannerTransitionStart: () => void;
		onBannerTransitionEnd: () => void;
	};

	let {
		target,
		realAccounts,
		mergeConflictingServerNames,
		hasUnsavedDraftChanges,
		submitting,
		deleteGuard,
		tabTransitionClass,
		activateExpanded = $bindable(false),
		activateUsername = $bindable(''),
		activatePassword = $bindable(''),
		showActivatePassword = $bindable(false),
		activateEmail = $bindable(''),
		activateRole = $bindable<MiruRole>('USER'),
		activating = $bindable(false),
		activateError = $bindable<string | null>(null),
		activateInvalidField = $bindable<'username' | 'email' | 'password' | null>(null),
		mergeExpanded = $bindable(false),
		mergeTargetId = $bindable(''),
		mergeReplaceConflicts = $bindable(false),
		mergeError = $bindable<string | null>(null),
		mergeTriggerRef = $bindable<HTMLButtonElement | null>(null),
		deleteTriggerRef = $bindable<HTMLButtonElement | null>(null),
		onActivated,
		onRequestMerge,
		onRequestDelete,
		onBannerTransitionStart,
		onBannerTransitionEnd
	}: Props = $props();

	let activateUsernameInputEl: HTMLInputElement | undefined = $state();
	let activateEmailInputEl: HTMLInputElement | undefined = $state();
	let activatePasswordInputEl: HTMLInputElement | undefined = $state();

	export async function handleActivate() {
		if (!isUnclaimedAccount(target) || activating || submitting) return;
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
					params: { path: { id: target.id } },
					body: {
						username: trimmedUser,
						password: activatePassword,
						email: activateEmail.trim() || null,
						role: activateRole
					}
				})
			);
			activatePassword = '';
			activateExpanded = false;
			await onActivated(activated);
		} catch (err) {
			activateError =
				err instanceof MiruApiError ? err.detail : 'Failed to activate unclaimed profile';
		} finally {
			activating = false;
		}
	}

	function handleActivateKeydown(e: KeyboardEvent) {
		if (e.key === 'Enter' && !e.metaKey && !e.ctrlKey && !e.shiftKey && !e.altKey) {
			e.preventDefault();
			e.stopPropagation();
			void handleActivate();
		}
	}
</script>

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
								bind:this={mergeTriggerRef}
								disabled={!mergeTargetId ||
									(mergeConflictingServerNames.length > 0 && !mergeReplaceConflicts)}
								onclick={() => {
									if (hasUnsavedDraftChanges) {
										mergeError =
											'Save or discard your pending profile/link changes before merging.';
										return;
									}
									onRequestMerge();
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
			bind:this={deleteTriggerRef}
			onclick={onRequestDelete}
			class={cn(buttonVariants({ variant: 'destructive', size: 'sm' }), 'shrink-0')}
		>
			<Trash2 class="h-3.5 w-3.5" />
			Delete
		</button>
	</section>
</div>
