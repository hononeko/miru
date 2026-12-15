<script lang="ts">
	import { tick } from 'svelte';
	import Eye from '@lucide/svelte/icons/eye';
	import EyeOff from '@lucide/svelte/icons/eye-off';
	import LogOut from '@lucide/svelte/icons/log-out';
	import { api, MiruApiError } from '$api/client';
	import Button from '$components/ui/Button.svelte';
	import SignOutConfirmation from '$components/miru/SignOutConfirmation.svelte';
	import { smoothResize } from '$lib/actions/smoothResize';
	import { cn, validatePassword } from '$lib/utils';
	import { authStore } from '$stores/auth.svelte';

	type Props = {
		dirtySections?: ReadonlyArray<string>;
		hasDirtyChanges?: boolean;
	};

	let {
		dirtySections = [],
		hasDirtyChanges = $bindable(false)
	}: Props = $props();

	const signOutTitleId = 'settings-sign-out-title';

	let currentPassword = $state('');
	let newPassword = $state('');
	let confirmNewPassword = $state('');
	let showCurrentPassword = $state(false);
	let showNewPassword = $state(false);
	let showConfirmPassword = $state(false);
	let passwordSubmitting = $state(false);
	let passwordError = $state<string | null>(null);
	let invalidField = $state<'current' | 'new' | 'confirm' | null>(null);
	let passwordSuccess = $state<string | null>(null);

	let currentInputEl: HTMLInputElement | undefined = $state();
	let newInputEl: HTMLInputElement | undefined = $state();
	let confirmInputEl: HTMLInputElement | undefined = $state();

	let confirmingSignOut = $state(false);
	let signOutBarEl: HTMLDivElement | undefined = $state();
	let signOutSectionEl: HTMLDivElement | undefined = $state();

	const canChangePassword = $derived(
		authStore.authenticated &&
			authStore.localEnabled &&
			authStore.principal?.authSource !== 'API_KEY' &&
			authStore.principal?.authProvider === 'LOCAL'
	);

	const isSsoAccount = $derived(
		authStore.authenticated &&
			authStore.authMode !== 'none' &&
			authStore.principal?.authSource !== 'API_KEY' &&
			authStore.principal?.authProvider === 'OIDC'
	);

	const canSignOut = $derived(authStore.authMode !== 'none' && authStore.authenticated);
	const ssoProviderName = $derived(authStore.oidcDisplayName?.trim() || 'SSO');

	const hasPasswordInput = $derived(
		Boolean(currentPassword || newPassword || confirmNewPassword)
	);
	const canSubmitPassword = $derived(
		Boolean(currentPassword && newPassword && confirmNewPassword) && !passwordSubmitting
	);

	const allDirtySections = $derived([
		...dirtySections,
		...(hasPasswordInput ? ['Change Password'] : [])
	]);

	const signOutDirtyDescription = $derived.by(() => {
		if (allDirtySections.length === 0) return undefined;
		if (allDirtySections.length === 1) {
			return `Your unsaved changes in ${allDirtySections[0]} will be lost.`;
		}
		const head = allDirtySections.slice(0, -1).join(', ');
		const tail = allDirtySections[allDirtySections.length - 1];
		return `Your unsaved changes in ${head} and ${tail} will be lost.`;
	});

	$effect(() => {
		hasDirtyChanges = hasPasswordInput;
	});

	function clearPasswordFieldError(field: 'current' | 'new' | 'confirm') {
		if (invalidField === field) {
			invalidField = null;
			passwordError = null;
		}
		passwordSuccess = null;
	}

	async function handleChangePassword(e: SubmitEvent) {
		e.preventDefault();
		if (passwordSubmitting) return;
		passwordError = null;
		invalidField = null;
		passwordSuccess = null;
		if (!currentPassword) {
			passwordError = 'Current password is required.';
			invalidField = 'current';
			currentInputEl?.focus();
			return;
		}
		const validationMsg = validatePassword(newPassword);
		if (validationMsg) {
			passwordError = validationMsg;
			invalidField = 'new';
			newInputEl?.focus();
			return;
		}
		if (newPassword !== confirmNewPassword) {
			passwordError = 'New passwords do not match.';
			invalidField = 'confirm';
			confirmInputEl?.focus();
			return;
		}
		passwordSubmitting = true;
		try {
			const res = await api.POST('/api/v1/auth/me/password', {
				body: {
					currentPassword,
					newPassword
				}
			});
			if (res.error) {
				throw new MiruApiError(res.response.status, res.error);
			}
			currentPassword = '';
			newPassword = '';
			confirmNewPassword = '';
			showCurrentPassword = false;
			showNewPassword = false;
			showConfirmPassword = false;
			passwordSuccess = 'Password updated. Other active sessions have been signed out.';
		} catch (err) {
			passwordError = err instanceof MiruApiError ? err.detail : 'Failed to update password';
		} finally {
			passwordSubmitting = false;
		}
	}

	async function askToSignOut() {
		confirmingSignOut = true;
		await tick();
		signOutBarEl?.querySelector('button')?.focus();
	}

	async function cancelSignOut() {
		if (!confirmingSignOut || authStore.loggingOut) return;
		confirmingSignOut = false;
		await tick();
		signOutSectionEl?.querySelector<HTMLElement>('[data-sign-out]')?.focus();
	}

	function handleSignOutBarKeydown(e: KeyboardEvent) {
		if (e.key === 'Escape' && confirmingSignOut) {
			e.preventDefault();
			void cancelSignOut();
		}
	}
</script>

<div class="flex flex-col gap-5">
	<section
		aria-labelledby="settings-security-heading"
		class="flex min-w-0 flex-col gap-4 rounded-xl border border-border bg-surface p-4 shadow-xs sm:p-5 dark:shadow-none"
	>
		<div class="flex flex-col gap-1">
			<h2 id="settings-security-heading" class="font-heading text-base font-semibold text-fg-primary">
				Security &amp; Session
			</h2>
			<p class="text-xs text-fg-secondary text-pretty">
				Manage your sign-in credentials and active browser session.
			</p>
		</div>

		{#if canChangePassword}
			<form onsubmit={handleChangePassword} aria-label="Change Password" class="flex flex-col gap-3">
				<div class="flex items-center justify-between gap-2">
					<span class="font-heading text-xs font-semibold text-fg-primary">
						Change Password
					</span>
					<span class="text-xs text-fg-muted">Local account</span>
				</div>

				{#if passwordError}
					<div
						id="settings-password-error"
						role="alert"
						class="rounded-lg border border-danger/50 bg-danger-soft px-3.5 py-2.5 text-xs text-danger"
					>
						{passwordError}
					</div>
				{/if}
				<div aria-live="polite" aria-atomic="true" class={passwordSuccess ? undefined : 'sr-only'}>
					{#if passwordSuccess}
						<div role="status" class="animate-fade-in rounded-lg border border-success/50 bg-success-soft px-3.5 py-2.5 text-xs text-success">
							{passwordSuccess}
						</div>
					{/if}
				</div>

				<div class="flex flex-col gap-2.5">
					<div class="flex flex-col gap-1">
						<label for="settings-current-password" class="text-xs font-medium text-fg-secondary">
							Current Password
						</label>
						<div class="relative">
							<input
								bind:this={currentInputEl}
								id="settings-current-password"
								type={showCurrentPassword ? 'text' : 'password'}
								autocomplete="current-password"
								aria-invalid={invalidField === 'current' ? 'true' : undefined}
								aria-describedby={invalidField === 'current' && passwordError ? 'settings-password-error' : undefined}
								bind:value={currentPassword}
								oninput={() => clearPasswordFieldError('current')}
								class="w-full rounded-lg border border-input-border bg-canvas py-2 pr-10 pl-3 font-mono text-sm text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
							/>
							<button
								type="button"
								aria-label={showCurrentPassword ? 'Hide current password' : 'Show current password'}
								aria-pressed={showCurrentPassword}
								onclick={() => (showCurrentPassword = !showCurrentPassword)}
								class="absolute top-1/2 right-1.5 inline-flex h-8 w-8 -translate-y-1/2 cursor-pointer items-center justify-center rounded-md text-fg-muted transition-colors hover:bg-elevated hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring"
							>
								{#if showCurrentPassword}
									<EyeOff class="h-4 w-4" aria-hidden="true" />
								{:else}
									<Eye class="h-4 w-4" aria-hidden="true" />
								{/if}
							</button>
						</div>
					</div>
					<div class="grid grid-cols-1 gap-2.5 sm:grid-cols-2">
						<div class="flex flex-col gap-1">
							<label for="settings-new-password" class="text-xs font-medium text-fg-secondary">
								New Password
							</label>
							<div class="relative">
								<input
									bind:this={newInputEl}
									id="settings-new-password"
									type={showNewPassword ? 'text' : 'password'}
									autocomplete="new-password"
									aria-invalid={invalidField === 'new' ? 'true' : undefined}
									aria-describedby={invalidField === 'new' && passwordError
										? 'settings-password-error settings-password-hint'
										: 'settings-password-hint'}
									bind:value={newPassword}
									oninput={() => clearPasswordFieldError('new')}
									class="w-full rounded-lg border border-input-border bg-canvas py-2 pr-10 pl-3 font-mono text-sm text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
								/>
								<button
									type="button"
									aria-label={showNewPassword ? 'Hide new password' : 'Show new password'}
									aria-pressed={showNewPassword}
									onclick={() => (showNewPassword = !showNewPassword)}
									class="absolute top-1/2 right-1.5 inline-flex h-8 w-8 -translate-y-1/2 cursor-pointer items-center justify-center rounded-md text-fg-muted transition-colors hover:bg-elevated hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring"
								>
									{#if showNewPassword}
										<EyeOff class="h-4 w-4" aria-hidden="true" />
									{:else}
										<Eye class="h-4 w-4" aria-hidden="true" />
									{/if}
								</button>
							</div>
						</div>
						<div class="flex flex-col gap-1">
							<label for="settings-confirm-password" class="text-xs font-medium text-fg-secondary">
								Confirm New Password
							</label>
							<div class="relative">
								<input
									bind:this={confirmInputEl}
									id="settings-confirm-password"
									type={showConfirmPassword ? 'text' : 'password'}
									autocomplete="new-password"
									aria-invalid={invalidField === 'confirm' ? 'true' : undefined}
									aria-describedby={invalidField === 'confirm' && passwordError ? 'settings-password-error' : undefined}
									bind:value={confirmNewPassword}
									oninput={() => clearPasswordFieldError('confirm')}
									class="w-full rounded-lg border border-input-border bg-canvas py-2 pr-10 pl-3 font-mono text-sm text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
								/>
								<button
									type="button"
									aria-label={showConfirmPassword ? 'Hide confirm new password' : 'Show confirm new password'}
									aria-pressed={showConfirmPassword}
									onclick={() => (showConfirmPassword = !showConfirmPassword)}
									class="absolute top-1/2 right-1.5 inline-flex h-8 w-8 -translate-y-1/2 cursor-pointer items-center justify-center rounded-md text-fg-muted transition-colors hover:bg-elevated hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring"
								>
									{#if showConfirmPassword}
										<EyeOff class="h-4 w-4" aria-hidden="true" />
									{:else}
										<Eye class="h-4 w-4" aria-hidden="true" />
									{/if}
								</button>
							</div>
						</div>
					</div>
					<div class="flex flex-wrap items-center justify-between gap-2 pt-0.5">
						<p id="settings-password-hint" class="text-xs text-fg-muted text-pretty">
							At least 12 characters with 1 lowercase, 1 uppercase, and 1 digit. Updating your password signs out other active sessions.
						</p>
						<Button type="submit" variant="primary" size="md" disabled={!canSubmitPassword}>
							{passwordSubmitting ? 'Updating…' : 'Update Password'}
						</Button>
					</div>
				</div>
			</form>
		{:else if isSsoAccount}
			<div class="flex flex-col gap-2">
				<div class="flex items-center justify-between gap-2">
					<span class="font-heading text-xs font-semibold text-fg-primary">
						Change Password
					</span>
					<span class="text-xs text-fg-muted">{ssoProviderName} account</span>
				</div>
				<p class="rounded-lg bg-elevated px-3.5 py-2.5 text-xs text-fg-secondary text-pretty">
					Password changes are unavailable for {ssoProviderName} accounts; credentials are managed by {ssoProviderName === 'SSO'
						? 'your SSO provider'
						: ssoProviderName}.
				</p>
			</div>
		{/if}

		{#if canSignOut}
			<div
				bind:this={signOutSectionEl}
				class={cn('flex flex-col', (canChangePassword || isSsoAccount) && 'border-t border-border pt-4')}
			>
				<div class="flex flex-wrap items-center justify-between gap-3">
					<div class="min-w-0">
						<p class="font-heading text-xs font-semibold text-fg-primary">Sign Out</p>
						<p class="text-xs text-fg-muted">End your current Miru session on this browser.</p>
					</div>
					{#if !confirmingSignOut}
						<Button
							type="button"
							variant="destructive"
							size="sm"
							data-sign-out
							onclick={() => void askToSignOut()}
						>
							<LogOut class="h-3.5 w-3.5" aria-hidden="true" />
							Sign Out
						</Button>
					{/if}
				</div>

				<div use:smoothResize={{ duration: 200 }}>
					{#if confirmingSignOut}
						<!-- svelte-ignore a11y_no_noninteractive_element_interactions -->
						<div
							bind:this={signOutBarEl}
							role="group"
							aria-labelledby={signOutTitleId}
							aria-describedby={signOutDirtyDescription ? `${signOutTitleId}-description` : undefined}
							onkeydown={handleSignOutBarKeydown}
							class="animate-fade-in mt-3 rounded-lg bg-elevated p-3.5"
						>
							<SignOutConfirmation
								titleId={signOutTitleId}
								description={signOutDirtyDescription}
								oncancel={() => void cancelSignOut()}
								onsignedout={() => {
									confirmingSignOut = false;
								}}
							/>
						</div>
					{/if}
				</div>
			</div>
		{/if}
	</section>
</div>
