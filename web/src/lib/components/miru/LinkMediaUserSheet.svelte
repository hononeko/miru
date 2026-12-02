<script lang="ts">
	import Link2 from '@lucide/svelte/icons/link-2';
	import UserPlus from '@lucide/svelte/icons/user-plus';
	import Users from '@lucide/svelte/icons/users';
	import type { AccountResponse, UserSummaryDto } from '$api/types';
	import Button from '$components/ui/Button.svelte';
	import Sheet from '$components/ui/Sheet.svelte';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import ProxiedImage from './ProxiedImage.svelte';
	import ServerBadge from './ServerBadge.svelte';
	import { accountLabel, isUnclaimedAccount } from '$lib/accounts';
	import { authStore } from '$stores/auth.svelte';

	type Props = {
		open: boolean;
		mediaUser: UserSummaryDto | null;
		accounts: ReadonlyArray<AccountResponse>;
		/** Opens ManageAccountSheet for the selected existing account with this media user pre-selected. */
		onselectaccount: (account: AccountResponse, mediaUser: UserSummaryDto) => void;
		/** Opens CreateAccountSheet pre-linked to this media user. */
		oncreateaccount: (mediaUser: UserSummaryDto) => void;
		/** Opens CreateUnclaimedProfileSheet pre-linked to this media user. */
		oncreateunclaimed?: (mediaUser: UserSummaryDto) => void;
	};

	let {
		open = $bindable(false),
		mediaUser,
		accounts,
		onselectaccount,
		oncreateaccount,
		oncreateunclaimed
	}: Props = $props();

	const viewerName = $derived(mediaUser ? mediaUser.displayName || mediaUser.username : '');
</script>

<Sheet
	bind:open
	onOpenChange={(v) => {
		open = v;
	}}
	title={`Connect Account · ${viewerName}`}
	description="Link this media server viewer to an existing Miru login or create a new one"
>
	{#if mediaUser}
		<div class="flex flex-col gap-4">
			<div class="flex items-center justify-between gap-3 rounded-lg bg-elevated px-3.5 py-3">
				<div class="flex min-w-0 items-center gap-3">
					<ProxiedImage
						src={mediaUser.avatarUrl}
						alt={viewerName}
						fallbackLabel={viewerName}
						variant="avatar"
						class="h-9 w-9 shrink-0 text-xs"
					/>
					<div class="min-w-0">
						<p class="truncate font-heading text-sm font-semibold text-fg-primary">{viewerName}</p>
						<p class="truncate text-xs text-fg-muted">@{mediaUser.username}</p>
					</div>
				</div>
				{#if mediaUser.serverType || mediaUser.serverName}
					<ServerBadge
						serverId={mediaUser.serverId}
						serverType={mediaUser.serverType}
						serverName={mediaUser.serverName}
					/>
				{/if}
			</div>

			{#if authStore.localEnabled}
				<div class="flex flex-col gap-2 rounded-lg bg-elevated p-3.5">
					<div class="min-w-0">
						<p class="font-heading text-xs font-semibold text-fg-primary">Create a new Miru login</p>
						<p class="mt-0.5 text-xs text-fg-muted">
							Creates a local username and password account pre-linked to {viewerName}.
						</p>
					</div>
					<Button
						type="button"
						variant="primary"
						size="md"
						onclick={() => {
							open = false;
							oncreateaccount(mediaUser);
						}}
						class="w-full"
					>
						<UserPlus class="h-3.5 w-3.5" />
						Create Local Account for {viewerName}
					</Button>
				</div>
			{/if}

			{#if oncreateunclaimed}
				<div class="flex flex-col gap-2 rounded-lg bg-elevated p-3.5">
					<div class="min-w-0">
						<p class="font-heading text-xs font-semibold text-fg-primary">
							Group across servers without a login
						</p>
						<p class="mt-0.5 text-xs text-fg-muted">
							Creates an unclaimed profile pre-linked to {viewerName} so you can unify their profiles across Plex and Jellyfin.
						</p>
					</div>
					<Button
						type="button"
						variant={authStore.localEnabled ? 'outline' : 'primary'}
						size="md"
						onclick={() => {
							open = false;
							oncreateunclaimed(mediaUser);
						}}
						class="w-full"
					>
						<Users class="h-3.5 w-3.5" />
						Create Unclaimed Profile for {viewerName}
					</Button>
				</div>
			{/if}

			<div class="flex flex-col gap-2">
				<span class="font-heading text-xs font-semibold text-fg-primary">
					Link to an existing account or unclaimed profile
				</span>
				{#if accounts.length === 0}
					<p class="rounded-lg bg-elevated px-3.5 py-3 text-xs text-fg-muted">
						No Miru accounts or unclaimed profiles exist yet.
					</p>
				{:else}
					<div class="flex flex-col gap-1.5">
						{#each accounts as acc (acc.id)}
							{@const unclaimed = isUnclaimedAccount(acc)}
							{@const label = accountLabel(acc)}
							<button
								type="button"
								onclick={() => {
									open = false;
									onselectaccount(acc, mediaUser);
								}}
								class="group flex w-full cursor-pointer items-center justify-between gap-3 rounded-lg bg-elevated px-3.5 py-2.5 text-left transition-[background-color,transform] duration-150 ease-[var(--ease-out-quart)] hover:bg-subtle/70 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring active:scale-[0.99] motion-reduce:transition-none motion-reduce:active:scale-100"
							>
								<div class="flex min-w-0 items-center gap-2.5">
									<ProxiedImage
										src={acc.avatarUrl}
										alt={label}
										fallbackLabel={label}
										variant="avatar"
										class="h-8 w-8 shrink-0 text-xs"
									/>
									<div class="min-w-0">
										<p class="truncate font-heading text-xs font-semibold text-fg-primary transition-colors motion-reduce:transition-none group-hover:text-cyan-hi">
											{label}
										</p>
										<p class="truncate text-xs text-fg-muted">
											{#if unclaimed}
												No Miru sign-in · {acc.linkedMediaUserIds.length} {acc.linkedMediaUserIds.length === 1 ? 'server' : 'servers'}
											{:else}
												@{acc.username}{acc.email ? ` · ${acc.email}` : ''}
											{/if}
										</p>
									</div>
								</div>
								<div class="flex shrink-0 items-center gap-1.5">
									{#if unclaimed}
										<Tag tone="neutral">Unclaimed</Tag>
									{:else}
										{#if acc.disabled}
											<StatusBadge tone="danger">Disabled</StatusBadge>
										{/if}
										<Tag tone={acc.role === 'ADMIN' ? 'primary' : 'neutral'}>
											{acc.role === 'ADMIN' ? 'Admin' : 'User'}
										</Tag>
									{/if}
									<Link2 aria-hidden="true" class="h-3.5 w-3.5 text-fg-muted transition-colors motion-reduce:transition-none group-hover:text-cyan-hi" />
								</div>
							</button>
						{/each}
					</div>
				{/if}
			</div>
		</div>
	{/if}
</Sheet>
