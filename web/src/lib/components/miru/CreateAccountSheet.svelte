<script lang="ts">
	import { api, MiruApiError, unwrap } from '$api/client';
	import type { AccountResponse, MiruRole, UserSummaryDto } from '$api/types';
	import Button from '$components/ui/Button.svelte';
	import SegmentedControl, { type SegmentOption } from '$components/ui/SegmentedControl.svelte';
	import Sheet from '$components/ui/Sheet.svelte';
	import ServerBadge from './ServerBadge.svelte';
	import { suggestUsernameFromMediaUser } from '$lib/accounts';
	import { modalBanner } from '$lib/motion';
	import { validatePassword } from '$lib/utils';

	type Props = {
		open: boolean;
		/** Optional media user to pre-fill and link immediately after the account is created. */
		initialLinkedMediaUser?: UserSummaryDto | null;
		oncreated?: (account: AccountResponse, linkedLabel?: string) => void | Promise<void>;
	};

	let { open = $bindable(false), initialLinkedMediaUser = null, oncreated }: Props = $props();

	const ROLE_OPTIONS: ReadonlyArray<SegmentOption<MiruRole>> = [
		{ value: 'USER', label: 'User' },
		{ value: 'ADMIN', label: 'Admin' }
	];

	let username = $state('');
	let displayName = $state('');
	let email = $state('');
	let password = $state('');
	let role = $state<MiruRole>('USER');
	let submitting = $state(false);
	let error = $state<string | null>(null);
	let wasOpen = false;

	$effect(() => {
		if (open && !wasOpen) {
			wasOpen = true;
			error = null;
			password = '';
			role = 'USER';
			email = '';
			if (initialLinkedMediaUser) {
				username = suggestUsernameFromMediaUser(initialLinkedMediaUser.username);
				displayName = initialLinkedMediaUser.hasCustomDisplayName
					? (initialLinkedMediaUser.displayName ?? '')
					: '';
			} else {
				username = '';
				displayName = '';
			}
		} else if (!open && wasOpen) {
			wasOpen = false;
			error = null;
		}
	});

	async function handleSubmit(e: SubmitEvent) {
		e.preventDefault();
		if (submitting) return;
		error = null;
		const passwordError = validatePassword(password);
		if (passwordError) {
			error = passwordError;
			return;
		}

		submitting = true;
		try {
			let created = unwrap(
				await api.POST('/api/v1/admin/accounts', {
					body: {
						username: username.trim(),
						password,
						email: email.trim() || null,
						displayName: displayName.trim() || null,
						role
					}
				})
			);

			let linkedLabel: string | undefined;
			if (initialLinkedMediaUser) {
				const linkIds =
					initialLinkedMediaUser.linkedProfiles && initialLinkedMediaUser.linkedProfiles.length > 0
						? initialLinkedMediaUser.linkedProfiles.map((p) => p.userId)
						: [initialLinkedMediaUser.id];
				created = unwrap(
					await api.PUT('/api/v1/admin/accounts/{id}/media-users', {
						params: { path: { id: created.id } },
						body: { linkedMediaUserIds: linkIds }
					})
				);
				linkedLabel = initialLinkedMediaUser.displayName || initialLinkedMediaUser.username;
			}

			open = false;
			username = '';
			displayName = '';
			email = '';
			password = '';
			role = 'USER';
			await oncreated?.(created, linkedLabel);
		} catch (err) {
			error = err instanceof MiruApiError ? err.detail : 'Failed to create account';
		} finally {
			submitting = false;
		}
	}
</script>

<Sheet
	bind:open
	onOpenChange={(v) => {
		if (submitting) return;
		open = v;
		if (!v) error = null;
	}}
	title="Create Local Account"
	description={initialLinkedMediaUser
		? `Create a Miru login and link it to ${initialLinkedMediaUser.displayName || initialLinkedMediaUser.username}`
		: 'Create a local username and password account for Miru'}
>
	<form onsubmit={handleSubmit} class="flex flex-col gap-3.5">
		{#if error}
			<div
				transition:modalBanner={{ duration: 220 }}
				role="alert"
				class="rounded-lg border border-danger/50 bg-danger-soft px-3 py-2 text-xs text-danger"
			>
				{error}
			</div>
		{/if}

		{#if initialLinkedMediaUser}
			<div class="flex flex-wrap items-center justify-between gap-2 rounded-lg bg-elevated px-3.5 py-2.5 text-xs">
				<span class="text-fg-secondary">
					Will link to <strong class="font-semibold text-fg-primary">{initialLinkedMediaUser.displayName || initialLinkedMediaUser.username}</strong>
				</span>
				{#if initialLinkedMediaUser.serverType || initialLinkedMediaUser.serverName}
					<ServerBadge
						serverId={initialLinkedMediaUser.serverId}
						serverType={initialLinkedMediaUser.serverType}
						serverName={initialLinkedMediaUser.serverName}
					/>
				{/if}
			</div>
		{/if}

		<label class="flex flex-col gap-1">
			<span class="font-heading text-xs font-semibold text-fg-primary">Username</span>
			<input
				type="text"
				required
				bind:value={username}
				class="rounded-lg border border-input-border bg-canvas px-3 py-2 text-sm text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
			/>
		</label>

		<label class="flex flex-col gap-1">
			<span class="font-heading text-xs font-semibold text-fg-primary">Display Name (optional)</span>
			<input
				type="text"
				maxlength={100}
				placeholder={initialLinkedMediaUser
					? initialLinkedMediaUser.displayName || initialLinkedMediaUser.username
					: 'Defaults to username'}
				bind:value={displayName}
				class="rounded-lg border border-input-border bg-canvas px-3 py-2 text-sm text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
			/>
		</label>

		<label class="flex flex-col gap-1">
			<span class="font-heading text-xs font-semibold text-fg-primary">Email (optional)</span>
			<input
				type="email"
				bind:value={email}
				class="rounded-lg border border-input-border bg-canvas px-3 py-2 text-sm text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
			/>
		</label>

		<label class="flex flex-col gap-1">
			<span class="font-heading text-xs font-semibold text-fg-primary">Password</span>
			<input
				type="password"
				required
				minlength={12}
				bind:value={password}
				class="rounded-lg border border-input-border bg-canvas px-3 py-2 font-mono text-sm text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
			/>
			<span class="text-xs text-fg-muted">
				At least 12 characters with 1 lowercase, 1 uppercase, and 1 digit
			</span>
		</label>

		<div class="flex flex-col gap-1.5">
			<span class="font-heading text-xs font-semibold text-fg-primary">Role</span>
			<SegmentedControl
				options={ROLE_OPTIONS}
				value={role}
				onchange={(next) => (role = next)}
				label="Account role"
				fullWidth
			/>
			<span class="text-xs text-fg-muted">
				{role === 'ADMIN' ? 'Full administrative access.' : 'Scoped to linked media users.'}
			</span>
		</div>

		<Button type="submit" variant="primary" size="lg" disabled={submitting} class="mt-2 w-full">
			{submitting ? 'Creating…' : 'Create Account'}
		</Button>
	</form>
</Sheet>
