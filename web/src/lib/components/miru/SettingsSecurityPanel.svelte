<script lang="ts">
	import { tick } from 'svelte';
	import Check from '@lucide/svelte/icons/check';
	import Circle from '@lucide/svelte/icons/circle';
	import Eye from '@lucide/svelte/icons/eye';
	import EyeOff from '@lucide/svelte/icons/eye-off';
	import LogOut from '@lucide/svelte/icons/log-out';
	import { api, MiruApiError } from '$api/client';
	import Button from '$components/ui/Button.svelte';
	import SignOutConfirmation from '$components/miru/SignOutConfirmation.svelte';
	import { smoothResize } from '$lib/actions/smoothResize';
	import { formatUnsavedSignOutWarning } from '$lib/settingsDirty.svelte';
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

	let passwordFormEl: HTMLFormElement | undefined = $state();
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
	const hasCredentialsSection = $derived(canChangePassword || isSsoAccount);
	const hasSplitSecurityLayout = $derived(hasCredentialsSection && canSignOut);
	const ssoProviderName = $derived(authStore.oidcDisplayName?.trim() || 'SSO');

	const hasPasswordInput = $derived(
		Boolean(currentPassword || newPassword || confirmNewPassword)
	);
	const canSubmitPassword = $derived(
		Boolean(currentPassword && newPassword && confirmNewPassword) && !passwordSubmitting
	);

	const passwordRequirements = $derived([
		{ id: 'length', label: '12+ characters', met: newPassword.length >= 12 },
		{ id: 'lower', label: '1 lowercase', met: /[a-z]/.test(newPassword) },
		{ id: 'upper', label: '1 uppercase', met: /[A-Z]/.test(newPassword) },
		{ id: 'digit', label: '1 number', met: /[0-9]/.test(newPassword) }
	]);

	const liveConfirmMismatch = $derived(
		Boolean(confirmNewPassword) && newPassword !== confirmNewPassword
	);

	const allDirtySections = $derived([
		...dirtySections,
		...(hasPasswordInput ? ['Security (password)'] : [])
	]);

	const signOutDirtyDescription = $derived(formatUnsavedSignOutWarning(allDirtySections));

	function handleSecurityWindowKeydown(e: KeyboardEvent) {
		if ((e.metaKey || e.ctrlKey) && e.key.toLowerCase() === 's') {
			if (passwordFormEl && !passwordFormEl.closest('[hidden]') && canSubmitPassword) {
				e.preventDefault();
				passwordFormEl.requestSubmit();
			}
		}
	}

	$effect(() => {
		hasDirtyChanges = hasPasswordInput;
	});

	function clearPasswordFieldError(field: 'current' | 'new' | 'confirm') {
		if (invalidField === field) {
			invalidField = null;
			passwordError = null;
		} else if (invalidField === null && passwordError) {
			passwordError = null;
		}
		passwordSuccess = null;
	}

	function clearPasswordForm() {
		currentPassword = '';
		newPassword = '';
		confirmNewPassword = '';
		showCurrentPassword = false;
		showNewPassword = false;
		showConfirmPassword = false;
		passwordError = null;
		invalidField = null;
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
		if (!confirmNewPassword) {
			passwordError = 'Please confirm your new password.';
			invalidField = 'confirm';
			confirmInputEl?.focus();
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
			if (err instanceof MiruApiError && (err.status === 400 || err.status === 401)) {
				if (/new password/i.test(err.detail)) {
					invalidField = 'new';
					await tick();
					newInputEl?.focus();
				} else if (err.status === 401 || /current password/i.test(err.detail)) {
					invalidField = 'current';
					await tick();
					currentInputEl?.focus();
				} else {
					invalidField = null;
				}
			}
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

<svelte:window onkeydown={handleSecurityWindowKeydown} />

<div class="@container">
	<section
		aria-labelledby="settings-security-heading"
		class="flex min-w-0 flex-col gap-4 rounded-xl border border-border bg-surface p-4 shadow-xs sm:p-5 dark:shadow-none"
	>
		<div class="flex flex-col gap-1">
			<h2 id="settings-security-heading" class="font-heading text-base font-semibold text-fg-primary text-balance">
				Security &amp; Session
			</h2>
			<p class="text-xs text-fg-secondary text-pretty">
				Manage your sign-in credentials and active browser session.
			</p>
		</div>

		<div
			class={cn(
				'grid grid-cols-1 gap-5',
				hasSplitSecurityLayout && '@4xl:grid-cols-12 @4xl:items-start @4xl:gap-0'
			)}
		>
		{#if canChangePassword}
			<form
				bind:this={passwordFormEl}
				onsubmit={handleChangePassword}
				aria-label="Change password"
				class={cn(
					'flex min-w-0 flex-col gap-3',
					hasSplitSecurityLayout ? '@4xl:col-span-7 @4xl:pr-6' : 'max-w-2xl'
				)}
			>
				<div class="flex items-center justify-between gap-2">
					<h3 class="font-heading text-sm font-semibold text-fg-primary text-balance">
						Change password
					</h3>
					<span class="text-xs text-fg-muted">Local account</span>
				</div>

				{#if passwordError && invalidField === null}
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
						<label for="settings-current-password" class="font-heading text-xs font-semibold text-fg-primary">
							Current password
						</label>
						<div class="relative">
							<input
								bind:this={currentInputEl}
								id="settings-current-password"
								type={showCurrentPassword ? 'text' : 'password'}
								autocomplete="current-password"
								aria-invalid={invalidField === 'current' ? 'true' : undefined}
								aria-describedby={invalidField === 'current' && passwordError ? 'settings-current-password-error' : undefined}
								bind:value={currentPassword}
								oninput={() => clearPasswordFieldError('current')}
								class={cn(
									'min-h-11 w-full rounded-lg border bg-canvas py-2 pr-12 pl-3 font-mono text-sm text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:min-h-9 sm:pr-11',
									invalidField === 'current' ? 'border-danger' : 'border-input-border'
								)}
							/>
							<button
								type="button"
								aria-label={showCurrentPassword ? 'Hide current password' : 'Show current password'}
								aria-pressed={showCurrentPassword}
								onclick={() => (showCurrentPassword = !showCurrentPassword)}
								class="absolute top-1/2 right-1 inline-flex h-10 w-10 -translate-y-1/2 cursor-pointer items-center justify-center rounded-md text-fg-muted transition-colors hover:bg-elevated hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring sm:right-1.5 sm:h-8 sm:w-8"
							>
								<span aria-hidden="true" class="miru-icon-swap h-4 w-4">
									<span class="miru-icon-swap-layer" data-active={showCurrentPassword ? 'true' : 'false'}>
										<EyeOff class="h-4 w-4" />
									</span>
									<span class="miru-icon-swap-layer" data-active={!showCurrentPassword ? 'true' : 'false'}>
										<Eye class="h-4 w-4" />
									</span>
								</span>
							</button>
						</div>
						{#if invalidField === 'current' && passwordError}
							<p id="settings-current-password-error" role="alert" class="text-xs text-danger">
								{passwordError}
							</p>
						{/if}
					</div>
					<div class="grid grid-cols-1 gap-2.5 sm:grid-cols-2">
						<div class="flex flex-col gap-1">
							<label for="settings-new-password" class="font-heading text-xs font-semibold text-fg-primary">
								New password
							</label>
							<div class="relative">
								<input
									bind:this={newInputEl}
									id="settings-new-password"
									type={showNewPassword ? 'text' : 'password'}
									autocomplete="new-password"
									aria-invalid={invalidField === 'new' ? 'true' : undefined}
									aria-describedby={invalidField === 'new' && passwordError
										? 'settings-new-password-error settings-password-rules'
										: 'settings-password-rules'}
									bind:value={newPassword}
									oninput={() => clearPasswordFieldError('new')}
									class={cn(
										'min-h-11 w-full rounded-lg border bg-canvas py-2 pr-12 pl-3 font-mono text-sm text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:min-h-9 sm:pr-11',
										invalidField === 'new' ? 'border-danger' : 'border-input-border'
									)}
								/>
								<button
									type="button"
									aria-label={showNewPassword ? 'Hide new password' : 'Show new password'}
									aria-pressed={showNewPassword}
									onclick={() => (showNewPassword = !showNewPassword)}
									class="absolute top-1/2 right-1 inline-flex h-10 w-10 -translate-y-1/2 cursor-pointer items-center justify-center rounded-md text-fg-muted transition-colors hover:bg-elevated hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring sm:right-1.5 sm:h-8 sm:w-8"
								>
									<span aria-hidden="true" class="miru-icon-swap h-4 w-4">
										<span class="miru-icon-swap-layer" data-active={showNewPassword ? 'true' : 'false'}>
											<EyeOff class="h-4 w-4" />
										</span>
										<span class="miru-icon-swap-layer" data-active={!showNewPassword ? 'true' : 'false'}>
											<Eye class="h-4 w-4" />
										</span>
									</span>
								</button>
							</div>
							{#if invalidField === 'new' && passwordError}
								<p id="settings-new-password-error" role="alert" class="text-xs text-danger">
									{passwordError}
								</p>
							{/if}
							<ul
								id="settings-password-rules"
								aria-label="Password requirements"
								class="mt-0.5 flex flex-wrap gap-x-3 gap-y-1 text-xs"
							>
								{#each passwordRequirements as req (req.id)}
									<li
										class={cn(
											'inline-flex items-center gap-1',
											req.met ? 'text-success' : 'text-fg-muted'
										)}
									>
										{#if req.met}
											<Check class="h-3 w-3 shrink-0" aria-hidden="true" />
										{:else}
											<Circle class="h-2.5 w-2.5 shrink-0" aria-hidden="true" />
										{/if}
										<span class="sr-only">{req.met ? 'Met: ' : 'Not met: '}</span>
										<span>{req.label}</span>
									</li>
								{/each}
							</ul>
						</div>
						<div class="flex flex-col gap-1">
							<label for="settings-confirm-password" class="font-heading text-xs font-semibold text-fg-primary">
								Confirm new password
							</label>
							<div class="relative">
								<input
									bind:this={confirmInputEl}
									id="settings-confirm-password"
									type={showConfirmPassword ? 'text' : 'password'}
									autocomplete="new-password"
									aria-invalid={invalidField === 'confirm' || liveConfirmMismatch ? 'true' : undefined}
									aria-describedby={invalidField === 'confirm' && passwordError
										? 'settings-confirm-password-error'
										: liveConfirmMismatch
											? 'settings-confirm-password-mismatch'
											: undefined}
									bind:value={confirmNewPassword}
									oninput={() => clearPasswordFieldError('confirm')}
									class={cn(
										'min-h-11 w-full rounded-lg border bg-canvas py-2 pr-12 pl-3 font-mono text-sm text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:min-h-9 sm:pr-11',
										invalidField === 'confirm' || liveConfirmMismatch
											? 'border-danger'
											: 'border-input-border'
									)}
								/>
								<button
									type="button"
									aria-label={showConfirmPassword ? 'Hide confirm new password' : 'Show confirm new password'}
									aria-pressed={showConfirmPassword}
									onclick={() => (showConfirmPassword = !showConfirmPassword)}
									class="absolute top-1/2 right-1 inline-flex h-10 w-10 -translate-y-1/2 cursor-pointer items-center justify-center rounded-md text-fg-muted transition-colors hover:bg-elevated hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring sm:right-1.5 sm:h-8 sm:w-8"
								>
									<span aria-hidden="true" class="miru-icon-swap h-4 w-4">
										<span class="miru-icon-swap-layer" data-active={showConfirmPassword ? 'true' : 'false'}>
											<EyeOff class="h-4 w-4" />
										</span>
										<span class="miru-icon-swap-layer" data-active={!showConfirmPassword ? 'true' : 'false'}>
											<Eye class="h-4 w-4" />
										</span>
									</span>
								</button>
							</div>
							{#if invalidField === 'confirm' && passwordError}
								<p id="settings-confirm-password-error" role="alert" class="text-xs text-danger">
									{passwordError}
								</p>
							{:else if liveConfirmMismatch}
								<p id="settings-confirm-password-mismatch" role="status" aria-live="polite" class="text-xs text-danger">
									New passwords do not match.
								</p>
							{/if}
						</div>
					</div>
					<div class="flex flex-wrap items-center justify-between gap-2 pt-0.5">
						<p id="settings-password-hint" class="text-xs text-fg-muted text-pretty">
							Updating your password signs out other active sessions.
						</p>
						<div class="flex items-center gap-2">
							{#if hasPasswordInput}
								<Button
									type="button"
									variant="ghost"
									size="md"
									class="min-h-11 sm:min-h-9"
									disabled={passwordSubmitting}
									onclick={clearPasswordForm}
								>
									Clear
								</Button>
							{/if}
							<Button
								type="submit"
								variant={canSubmitPassword ? 'primary' : 'secondary'}
								size="md"
								class="min-h-11 sm:min-h-9"
								disabled={!canSubmitPassword}
							>
								{passwordSubmitting ? 'Updating…' : 'Update password'}
							</Button>
						</div>
					</div>
				</div>
			</form>
		{:else if isSsoAccount}
			{@const providerLabel = ssoProviderName === 'SSO' ? 'your SSO provider' : ssoProviderName}
			<div
				class={cn(
					'flex min-w-0 flex-col gap-2',
					hasSplitSecurityLayout ? '@4xl:col-span-7 @4xl:pr-6' : 'max-w-2xl'
				)}
			>
				<div class="flex items-center justify-between gap-2">
					<h3 class="font-heading text-sm font-semibold text-fg-primary text-balance">
						Sign-in method
					</h3>
					<span class="text-xs text-fg-muted">{ssoProviderName} account</span>
				</div>
				<p class="rounded-lg bg-elevated px-3.5 py-2.5 text-xs text-fg-secondary text-pretty">
					Signed in via {providerLabel}. Password and account credentials are managed by {providerLabel}.
				</p>
			</div>
		{/if}

		{#if canSignOut}
			<div
				bind:this={signOutSectionEl}
				class={cn(
					'flex min-w-0 flex-col',
					hasCredentialsSection && 'border-t border-border pt-4',
					hasSplitSecurityLayout &&
						'@4xl:col-span-5 @4xl:border-t-0 @4xl:border-l @4xl:border-border @4xl:pt-0 @4xl:pl-6'
				)}
			>
				<div class="flex flex-wrap items-center justify-between gap-3">
					<div class="min-w-0 flex-1 basis-[200px]">
						<h3 class="font-heading text-sm font-semibold text-fg-primary text-balance">Sign out</h3>
						<p class="text-xs text-fg-muted">
							{#if isSsoAccount}
								End your Miru session and sign out via {ssoProviderName === 'SSO'
									? 'your SSO provider'
									: ssoProviderName}.
							{:else}
								End your current Miru session on this browser.
							{/if}
						</p>
					</div>
					{#if !confirmingSignOut}
						<Button
							type="button"
							variant="destructive"
							size="sm"
							class="min-h-11 sm:min-h-8"
							data-sign-out
							onclick={() => void askToSignOut()}
						>
							<LogOut class="h-3.5 w-3.5" aria-hidden="true" />
							Sign out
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
								descriptionTone={signOutDirtyDescription ? 'warning' : 'default'}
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
		</div>
	</section>
</div>
