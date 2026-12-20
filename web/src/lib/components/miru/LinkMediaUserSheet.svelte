<script lang="ts">
	import { Dialog } from 'bits-ui';
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import Link2 from '@lucide/svelte/icons/link-2';
	import Search from '@lucide/svelte/icons/search';
	import UserPlus from '@lucide/svelte/icons/user-plus';
	import Users from '@lucide/svelte/icons/users';
	import X from '@lucide/svelte/icons/x';
	import type { AccountResponse, UserSummaryDto } from '$api/types';
	import Button from '$components/ui/Button.svelte';
	import OverlayScrollbar from '$components/ui/OverlayScrollbar.svelte';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import ProxiedImage from './ProxiedImage.svelte';
	import ServerBadge from './ServerBadge.svelte';
	import { accountLabel, isNoAuthAccount, isUnclaimedAccount } from '$lib/accounts';
	import { sheetDrag } from '$lib/actions/sheetDrag';
	import { cn } from '$lib/utils';
	import { authStore } from '$stores/auth.svelte';

	type Props = {
		open: boolean;
		mediaUser: UserSummaryDto | null;
		accounts: ReadonlyArray<AccountResponse>;
		/** Optional unmerged media users so existing accounts with a link on the same server can be flagged. */
		mediaUsers?: ReadonlyArray<UserSummaryDto>;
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
		mediaUsers = [],
		onselectaccount,
		oncreateaccount,
		oncreateunclaimed
	}: Props = $props();

	let search = $state('');
	let bodyScrollEl: HTMLDivElement | undefined = $state();
	let dialogContentEl: HTMLDivElement | null = $state(null);
	let overlayEl: HTMLDivElement | null = $state(null);

	$effect(() => {
		if (!dialogContentEl) return;
		const drag = sheetDrag(dialogContentEl, {
			getOverlay: () => overlayEl,
			onDismiss: () => handleOpenChange(false)
		});
		return () => drag.destroy();
	});

	const viewerName = $derived(mediaUser ? mediaUser.displayName || mediaUser.username : '');

	const mediaUserServerById = $derived.by(() => {
		const map = new Map<string, string>();
		for (const mu of mediaUsers) {
			map.set(mu.id, mu.serverId);
		}
		return map;
	});

	function accountHasLinkOnSameServer(acc: AccountResponse): boolean {
		if (!mediaUser || mediaUsers.length === 0) return false;
		return acc.linkedMediaUserIds.some(
			(id) => id !== mediaUser.id && mediaUserServerById.get(id) === mediaUser.serverId
		);
	}

	const filteredAccounts = $derived.by(() => {
		const q = search.trim().toLowerCase();
		if (!q) return accounts;
		return accounts.filter((acc) => {
			const unclaimed = isUnclaimedAccount(acc);
			const haystack = unclaimed
				? `${accountLabel(acc)} unclaimed`.toLowerCase()
				: `${accountLabel(acc)} ${acc.username} ${acc.email ?? ''} ${acc.authProvider}`.toLowerCase();
			return haystack.includes(q);
		});
	});

	function handleOpenChange(v: boolean) {
		open = v;
		if (!v) search = '';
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
			class="fixed inset-x-0 bottom-0 z-50 flex max-h-[92dvh] flex-col overflow-hidden rounded-t-2xl border-t border-border-strong bg-surface shadow-2xl focus:outline-none data-[state=open]:animate-sheet-up data-[state=closed]:animate-sheet-down md:inset-auto md:top-1/2 md:left-1/2 md:max-h-[88dvh] md:w-[min(640px,calc(100vw-2rem))] md:-translate-x-1/2 md:-translate-y-1/2 md:rounded-2xl md:border md:data-[state=open]:animate-fade-in md:data-[state=closed]:animate-fade-out safe-pb"
		>
			<div
				data-sheet-drag-handle
				class="flex shrink-0 cursor-grab touch-none justify-center pt-2.5 pb-1 active:cursor-grabbing md:hidden"
			>
				<div class="h-1 w-10 rounded-full bg-border-strong"></div>
			</div>
			{#if mediaUser}
				<!-- Fixed Header -->
				<div class="shrink-0 border-b border-border px-5 pt-2 pb-3.5 md:pt-4">
					<div class="flex items-start justify-between gap-3">
						<div class="min-w-0 flex-1">
							<Dialog.Title class="truncate font-heading text-base font-semibold text-fg-primary">
								Connect Account · {viewerName}
							</Dialog.Title>
							<Dialog.Description class="mt-0.5 text-xs text-fg-secondary">
								Link this media-server user to an existing Miru login or create a new one
							</Dialog.Description>
						</div>
						<button
							type="button"
							aria-label="Close panel"
							onclick={() => handleOpenChange(false)}
							class="-mt-1 -mr-1 inline-flex h-11 w-11 shrink-0 cursor-pointer items-center justify-center rounded-lg text-fg-muted transition-[background-color,color,transform,translate,scale] duration-150 hover:bg-elevated hover:text-fg-primary active:scale-90 motion-reduce:active:scale-100 md:h-9 md:w-9 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
						>
							<X class="h-4 w-4" />
						</button>
					</div>
				</div>

				<!-- Single Scrollable Body -->
				<div class="relative flex min-h-0 flex-1 flex-col">
					<div
						bind:this={bodyScrollEl}
						class="miru-overlay-scroll min-h-0 flex-1 overflow-y-auto px-5 py-4"
					>
						<div class="flex flex-col gap-4">
							<!-- Viewer Hero -->
							<div
								class="flex flex-wrap items-center justify-between gap-3 rounded-xl bg-elevated px-3.5 py-3"
							>
								<div class="flex min-w-0 items-center gap-3">
									<ProxiedImage
										src={mediaUser.avatarUrl}
										alt=""
										fallbackLabel={viewerName}
										variant="avatar"
										width={40}
										height={40}
										class="h-10 w-10 shrink-0 text-sm"
									/>
									<div class="min-w-0">
										<p class="truncate font-heading text-sm font-semibold text-fg-primary">
											{viewerName}
										</p>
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

							<!-- Creation Paths -->
							{#if authStore.localEnabled || oncreateunclaimed}
								<div
									class="grid grid-cols-1 gap-3 {authStore.localEnabled && oncreateunclaimed ? 'sm:grid-cols-2' : ''}"
								>
									{#if authStore.localEnabled}
										<div class="flex flex-col justify-between gap-3 rounded-xl bg-elevated p-3.5">
											<div class="min-w-0">
												<p class="font-heading text-xs font-semibold text-fg-primary">
													Create a new Miru login
												</p>
												<p class="mt-0.5 text-xs text-fg-muted text-pretty">
													Creates a local username and password account pre-linked to {viewerName}.
												</p>
											</div>
											<Button
												type="button"
												variant="primary"
												size="sm"
												onclick={() => {
													open = false;
													oncreateaccount(mediaUser);
												}}
												class="min-h-11 w-full sm:min-h-8"
											>
												<UserPlus class="h-3.5 w-3.5" />
												Create Local Account
											</Button>
										</div>
									{/if}

									{#if oncreateunclaimed}
										<div class="flex flex-col justify-between gap-3 rounded-xl bg-elevated p-3.5">
											<div class="min-w-0">
												<p class="font-heading text-xs font-semibold text-fg-primary">
													Group across servers without a login
												</p>
												<p class="mt-0.5 text-xs text-fg-muted text-pretty">
													Creates an unclaimed profile pre-linked to {viewerName} so you can unify their profiles across your media servers.
												</p>
											</div>
											<Button
												type="button"
												variant={authStore.localEnabled ? 'outline' : 'primary'}
												size="sm"
												onclick={() => {
													open = false;
													oncreateunclaimed(mediaUser);
												}}
												class="min-h-11 w-full sm:min-h-8"
											>
												<Users class="h-3.5 w-3.5" />
												Create Unclaimed Profile
											</Button>
										</div>
									{/if}
								</div>
							{/if}

							<!-- Link to Existing Account -->
							<div class="flex flex-col gap-2.5 rounded-xl bg-elevated p-3.5">
								<div class="flex flex-wrap items-center justify-between gap-2">
									<span class="font-heading text-xs font-semibold text-fg-primary">
										Link to an existing account or unclaimed profile
									</span>
									<span class="text-xs text-fg-muted">
										<span class="font-mono tabular-nums">{accounts.length}</span>
										{accounts.length === 1 ? 'account' : 'accounts'}
									</span>
								</div>

								{#if accounts.length === 0}
									<p class="py-2 text-xs text-fg-muted">
										No Miru accounts or unclaimed profiles exist yet.
									</p>
								{:else}
									{#if accounts.length > 5}
										<div class="relative">
											<Search
												aria-hidden="true"
												class="pointer-events-none absolute top-1/2 left-3 h-3.5 w-3.5 -translate-y-1/2 text-fg-muted"
											/>
											<input
												type="search"
												bind:value={search}
												placeholder="Filter accounts…"
												aria-label="Filter existing accounts"
												class={cn(
													'h-11 w-full rounded-lg border border-input-border bg-canvas pl-8 text-xs text-fg-primary placeholder:text-fg-muted focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring sm:h-9 [&::-webkit-search-cancel-button]:hidden',
													search.length > 0 ? 'pr-11 sm:pr-9' : 'pr-3'
												)}
											/>
											{#if search.length > 0}
												<button
													type="button"
													aria-label="Clear search"
													onclick={() => (search = '')}
													class="absolute top-1/2 right-0 inline-flex h-11 w-11 -translate-y-1/2 cursor-pointer items-center justify-center rounded-md text-fg-muted transition-colors hover:bg-elevated hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:right-1 sm:h-8 sm:w-8"
												>
													<X aria-hidden="true" class="h-3.5 w-3.5" />
												</button>
											{/if}
										</div>
									{/if}

									<div class="flex flex-col gap-1.5">
										{#each filteredAccounts as acc (acc.id)}
											{@const unclaimed = isUnclaimedAccount(acc)}
											{@const label = accountLabel(acc)}
											{@const replacesOnServer = accountHasLinkOnSameServer(acc)}
											<button
												type="button"
												onclick={() => {
													open = false;
													onselectaccount(acc, mediaUser);
												}}
												class="group flex min-h-12 w-full cursor-pointer items-center justify-between gap-3 rounded-lg border border-border-strong/75 bg-transparent px-3 py-2 text-left transition-[background-color,border-color,transform,translate,scale] duration-150 ease-[var(--ease-out-quart)] hover:border-border-strong hover:bg-surface/80 active:scale-[0.99] motion-reduce:transition-none motion-reduce:active:scale-100 dark:border-border/90 dark:bg-surface/75 dark:hover:bg-surface focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
											>
												<div class="flex min-w-0 items-center gap-2.5">
													<ProxiedImage
														src={acc.avatarUrl}
														alt=""
														fallbackLabel={label}
														variant="avatar"
														width={32}
														height={32}
														class="h-8 w-8 shrink-0 border-border-strong bg-canvas/75 text-xs text-fg-secondary dark:border-border dark:bg-canvas/70 dark:text-fg-secondary"
													/>
													<div class="min-w-0">
														<p
															class="truncate font-heading text-xs font-semibold text-fg-primary transition-colors motion-reduce:transition-none group-hover:text-accent-hi"
														>
															{label}
														</p>
														<p class="truncate text-xs text-fg-muted">
															{#if unclaimed}
																No Miru sign-in · {acc.linkedMediaUserIds.length} {acc.linkedMediaUserIds.length === 1 ? 'server' : 'servers'}
															{:else if isNoAuthAccount(acc)}
																No-auth admin
															{:else}
																@{acc.username}{acc.email ? ` · ${acc.email}` : ''}
															{/if}
														</p>
														{#if replacesOnServer}
															<div class="mt-1">
																<Tag tone="warning" class="whitespace-normal leading-snug">
																	<AlertTriangle class="h-3 w-3 shrink-0" aria-hidden="true" />
																	Replaces {mediaUser.serverName || 'server'} link
																</Tag>
															</div>
														{/if}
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
													<Link2
														aria-hidden="true"
														class="h-3.5 w-3.5 text-fg-muted transition-colors motion-reduce:transition-none group-hover:text-accent-hi"
													/>
												</div>
											</button>
										{:else}
											<p class="py-3 text-center text-xs text-fg-muted">
												No matching accounts.
											</p>
										{/each}
									</div>
								{/if}
							</div>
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
						onclick={() => handleOpenChange(false)}
						class="min-h-11 sm:min-h-8"
					>
						Cancel
					</Button>
				</div>
			{/if}
		</Dialog.Content>
	</Dialog.Portal>
</Dialog.Root>
