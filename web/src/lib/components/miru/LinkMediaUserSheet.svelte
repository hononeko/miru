<script lang="ts">
	import Link2 from '@lucide/svelte/icons/link-2';
	import UserPlus from '@lucide/svelte/icons/user-plus';
	import type { AccountResponse, UserSummaryDto } from '$api/types';
	import Button from '$components/ui/Button.svelte';
	import Sheet from '$components/ui/Sheet.svelte';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import ProxiedImage from './ProxiedImage.svelte';
	import ServerBadge from './ServerBadge.svelte';
	import { authStore } from '$stores/auth.svelte';

	type Props = {
		open: boolean;
		mediaUser: UserSummaryDto | null;
		accounts: ReadonlyArray<AccountResponse>;
		/** Opens ManageAccountSheet for the selected existing account with this media user pre-selected. */
		onselectaccount: (account: AccountResponse, mediaUser: UserSummaryDto) => void;
		/** Opens CreateAccountSheet pre-linked to this media user. */
		oncreateaccount: (mediaUser: UserSummaryDto) => void;
	};

	let {
		open = $bindable(false),
		mediaUser,
		accounts,
		onselectaccount,
		oncreateaccount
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
			<div class="flex items-center justify-between gap-3 rounded-xl border border-border bg-elevated px-3.5 py-3">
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
				<div class="flex flex-col gap-2 rounded-xl border border-border bg-surface p-3.5">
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

			<div class="flex flex-col gap-2">
				<span class="font-heading text-xs font-semibold uppercase tracking-wider text-fg-secondary">
					Link to an existing account
				</span>
				{#if accounts.length === 0}
					<p class="rounded-xl bg-elevated px-3.5 py-3 text-xs text-fg-muted">
						No Miru accounts exist yet.
					</p>
				{:else}
					<div class="flex flex-col gap-1.5">
						{#each accounts as acc (acc.id)}
							<button
								type="button"
								onclick={() => {
									open = false;
									onselectaccount(acc, mediaUser);
								}}
								class="group flex w-full cursor-pointer items-center justify-between gap-3 rounded-xl border border-border bg-elevated/70 px-3.5 py-2.5 text-left transition-[background-color,border-color,transform] duration-150 ease-[var(--ease-out-quart)] hover:border-cyan/60 hover:bg-subtle/60 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring active:scale-[0.99] motion-reduce:active:scale-100"
							>
								<div class="flex min-w-0 items-center gap-2.5">
									<ProxiedImage
										src={acc.avatarUrl}
										alt={acc.displayName || acc.username}
										fallbackLabel={acc.displayName || acc.username}
										variant="avatar"
										class="h-8 w-8 shrink-0 text-xs"
									/>
									<div class="min-w-0">
										<p class="truncate font-heading text-xs font-semibold text-fg-primary group-hover:text-cyan-hi">
											{acc.displayName || acc.username}
										</p>
										<p class="truncate text-xs text-fg-muted">
											@{acc.username}{acc.email ? ` · ${acc.email}` : ''}
										</p>
									</div>
								</div>
								<div class="flex shrink-0 items-center gap-1.5">
									{#if acc.disabled}
										<StatusBadge tone="danger">Disabled</StatusBadge>
									{/if}
									<Tag tone={acc.role === 'ADMIN' ? 'primary' : 'neutral'}>
										{acc.role === 'ADMIN' ? 'Admin' : 'User'}
									</Tag>
									<Link2 aria-hidden="true" class="h-3.5 w-3.5 text-fg-muted transition-colors group-hover:text-cyan-hi" />
								</div>
							</button>
						{/each}
					</div>
				{/if}
			</div>
		</div>
	{/if}
</Sheet>
