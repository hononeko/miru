<script lang="ts">
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import Eye from '@lucide/svelte/icons/eye';
	import EyeOff from '@lucide/svelte/icons/eye-off';
	import Info from '@lucide/svelte/icons/info';
	import Trash2 from '@lucide/svelte/icons/trash-2';
	import type { AccountResponse, MiruRole } from '$api/types';
	import { buttonVariants } from '$components/ui/Button.svelte';
	import Checkbox from '$components/ui/Checkbox.svelte';
	import SegmentedControl from '$components/ui/SegmentedControl.svelte';
	import Switch from '$components/ui/Switch.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import PasswordStrengthChecklist from './PasswordStrengthChecklist.svelte';
	import { formatAuthProviderLabel } from '$lib/accounts';
	import { cn } from '$lib/utils';

	type Props = {
		target: AccountResponse;
		roleGuard: string | null;
		disableGuard: string | null;
		deleteGuard: string | null;
		isPromotingToAdmin: boolean;
		submitting: boolean;
		tabTransitionClass: string;
		manageRole: MiruRole | 'AUTO';
		manageDisabled: boolean;
		manageSelfLinkLocked: boolean;
		managePassword: string;
		showManagePassword: boolean;
		confirmAdminPromotion: boolean;
		invalidField: 'password' | 'adminConfirm' | null;
		passwordInputRef?: HTMLInputElement | undefined;
		adminConfirmCheckboxRef?: HTMLInputElement | null;
		deleteTriggerRef?: HTMLButtonElement | null;
		onRequestDelete: () => void;
	};

	let {
		target,
		roleGuard,
		disableGuard,
		deleteGuard,
		isPromotingToAdmin,
		submitting,
		tabTransitionClass,
		manageRole = $bindable<MiruRole | 'AUTO'>('USER'),
		manageDisabled = $bindable(false),
		manageSelfLinkLocked = $bindable(false),
		managePassword = $bindable(''),
		showManagePassword = $bindable(false),
		confirmAdminPromotion = $bindable(false),
		invalidField = $bindable<'password' | 'adminConfirm' | null>(null),
		passwordInputRef = $bindable<HTMLInputElement | undefined>(undefined),
		adminConfirmCheckboxRef = $bindable<HTMLInputElement | null>(null),
		deleteTriggerRef = $bindable<HTMLButtonElement | null>(null),
		onRequestDelete
	}: Props = $props();
</script>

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
						bind:ref={adminConfirmCheckboxRef}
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
			<p id="manage-account-disabled-desc" class="mt-0.5 text-xs text-fg-muted text-pretty">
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
				aria-describedby="manage-account-disabled-desc"
			/>
		</div>
	</section>

	<!-- Lock Self-Service Linking (non-admin login accounts only) -->
	{#if target.role !== 'ADMIN'}
		<section class="flex items-center justify-between gap-3 rounded-xl bg-elevated px-4 py-3">
			<div class="min-w-0">
				<p
					id="manage-account-self-link-locked-label"
					class="font-heading text-xs font-semibold text-fg-primary"
				>
					Lock self-service linking
				</p>
				<p id="manage-account-self-link-locked-desc" class="mt-0.5 text-xs text-fg-muted text-pretty">
					Prevents this user from self-linking media server profiles. Existing links are kept.
				</p>
			</div>
			<div class="flex min-h-11 shrink-0 items-center">
				<Switch
					size="md"
					bind:checked={manageSelfLinkLocked}
					disabled={submitting}
					aria-labelledby="manage-account-self-link-locked-label"
					aria-describedby="manage-account-self-link-locked-desc"
				/>
			</div>
		</section>
	{/if}

	<!-- Reset Password -->
	{#if target.authProvider === 'LOCAL'}
		<section class="flex flex-col gap-1.5 rounded-xl bg-elevated p-4">
			<label for="manage-account-reset-password" class="font-heading text-xs font-semibold text-fg-primary">
				Reset Password (optional)
			</label>
			<div class="relative">
				<input
					id="manage-account-reset-password"
					bind:this={passwordInputRef}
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
			bind:this={deleteTriggerRef}
			onclick={onRequestDelete}
			class={cn(buttonVariants({ variant: 'destructive', size: 'sm' }), 'min-h-11 shrink-0 sm:min-h-8')}
		>
			<Trash2 class="h-3.5 w-3.5" />
			Delete
		</button>
	</section>
</div>
