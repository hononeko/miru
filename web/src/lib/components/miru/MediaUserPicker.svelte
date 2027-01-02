<script lang="ts">
	import ArrowRightLeft from '@lucide/svelte/icons/arrow-right-left';
	import Check from '@lucide/svelte/icons/check';
	import Link2 from '@lucide/svelte/icons/link-2';
	import Search from '@lucide/svelte/icons/search';
	import X from '@lucide/svelte/icons/x';
	import type { AccountResponse, MediaUserLinkSource, UserSummaryDto } from '$api/types';
	import Button from '$components/ui/Button.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import ProxiedImage from './ProxiedImage.svelte';
	import ServerBadge from './ServerBadge.svelte';
	import {
		accountLabel,
		formatExternalUserId,
		isNoAuthAccount,
		isUnclaimedAccount
	} from '$lib/accounts';
	import { formatLinkSourceLabel, linkSourceTagTone } from '$lib/selfLinking';
	import { cn } from '$lib/utils';
	import { authStore } from '$stores/auth.svelte';

	type ServerGroup = {
		serverId: string;
		serverName?: string | null;
		serverType?: string | null;
		users: UserSummaryDto[];
	};

	type Props = {
		mediaUsers: ReadonlyArray<UserSummaryDto>;
		selectedIds: ReadonlyArray<string>;
		ontoggle: (id: string) => void;
		/** Optional map of mediaUserId -> another account currently owning that media user. */
		ownerById?: ReadonlyMap<string, AccountResponse>;
		/** Optional map of mediaUserId -> provenance source for links currently owned by the target account. */
		linkSourceById?: Readonly<Record<string, MediaUserLinkSource>>;
		emptyMessage?: string;
		searchPlaceholder?: string;
		searchLabel?: string;
	};

	let {
		mediaUsers,
		selectedIds,
		ontoggle,
		ownerById,
		linkSourceById,
		emptyMessage = 'No media-server users synced yet.',
		searchPlaceholder = 'Filter media-server users…',
		searchLabel = 'Filter media-server users to link'
	}: Props = $props();

	let search = $state('');
	let selectionAnnouncement = $state('');

	const selectedSet = $derived(new Set(selectedIds));

	const selectedByServerId = $derived.by(() => {
		const map = new Map<string, UserSummaryDto[]>();
		for (const mu of mediaUsers) {
			if (!selectedSet.has(mu.id)) continue;
			const list = map.get(mu.serverId) ?? [];
			list.push(mu);
			map.set(mu.serverId, list);
		}
		return map;
	});

	const trimmedSearch = $derived(search.trim().toLowerCase());

	const filteredMediaUsers = $derived.by(() => {
		if (!trimmedSearch) return mediaUsers;
		return mediaUsers.filter((mu) => {
			const haystack =
				`${mu.displayName ?? ''} ${mu.username} ${mu.externalUserId} ${mu.serverName ?? ''} ${mu.serverType ?? ''}`.toLowerCase();
			return haystack.includes(trimmedSearch);
		});
	});

	const serverGroups = $derived.by<ServerGroup[]>(() => {
		const groups = new Map<string, ServerGroup>();
		for (const mu of filteredMediaUsers) {
			let group = groups.get(mu.serverId);
			if (!group) {
				group = {
					serverId: mu.serverId,
					serverName: mu.serverName,
					serverType: mu.serverType,
					users: []
				};
				groups.set(mu.serverId, group);
			}
			group.users.push(mu);
		}
		return [...groups.values()];
	});

	function handleToggle(mu: UserSummaryDto, group: ServerGroup) {
		const serverLabel = group.serverName || group.serverId;
		const userLabel = mu.displayName || mu.username;
		if (selectedSet.has(mu.id)) {
			selectionAnnouncement = `Deselected ${userLabel} on ${serverLabel}.`;
		} else {
			const previousOnServer = (selectedByServerId.get(group.serverId) ?? []).filter(
				(item) => item.id !== mu.id
			);
			if (previousOnServer.length > 0) {
				const prevNames = previousOnServer.map((item) => item.displayName || item.username).join(', ');
				selectionAnnouncement = `Selected ${userLabel} on ${serverLabel}, replacing ${prevNames}.`;
			} else {
				selectionAnnouncement = `Selected ${userLabel} on ${serverLabel}.`;
			}
		}
		ontoggle(mu.id);
	}

	function handleSearchKeydown(e: KeyboardEvent) {
		if (e.key === 'Enter') {
			e.preventDefault();
		}
	}
</script>

<div class="flex flex-col gap-3">
	{#if mediaUsers.length === 0}
		<div
			class="flex flex-wrap items-center justify-between gap-2.5 rounded-xl bg-elevated px-4 py-3.5 text-xs text-fg-secondary"
		>
			<p>{emptyMessage}</p>
			{#if authStore.isAdmin}
				<a
					href="/admin#servers"
					class="inline-flex shrink-0 items-center gap-1 font-heading text-xs font-semibold text-primary-text underline-offset-4 hover:underline focus-visible:rounded focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
				>
					Go to Admin → Servers
				</a>
			{/if}
		</div>
	{:else}
		{#if mediaUsers.length > 6}
			<div class="relative">
				<Search
					aria-hidden="true"
					class="pointer-events-none absolute top-1/2 left-3 h-3.5 w-3.5 -translate-y-1/2 text-fg-muted"
				/>
				<input
					type="search"
					bind:value={search}
					onkeydown={handleSearchKeydown}
					placeholder={searchPlaceholder}
					aria-label={searchLabel}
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
			<span class="sr-only" aria-live="polite">
				{filteredMediaUsers.length} matching {filteredMediaUsers.length === 1
					? 'media-server user'
					: 'media-server users'}
			</span>
		{/if}

		{#if serverGroups.length === 0}
			<div class="flex flex-col items-center gap-2.5 rounded-xl bg-elevated px-4 py-6 text-center">
				<p class="text-xs text-fg-muted">
					No media-server users match “<span class="font-medium text-fg-secondary">{search.trim()}</span>”.
				</p>
				<Button type="button" variant="outline" size="sm" onclick={() => (search = '')}>
					Clear filter
				</Button>
			</div>
		{:else}
			<span class="sr-only" role="status" aria-live="polite" aria-atomic="true">
				{selectionAnnouncement}
			</span>
			<div class="flex flex-col gap-3">
				{#each serverGroups as group (group.serverId)}
					{@const pickedOnServer = selectedByServerId.get(group.serverId) ?? []}
					{@const pickedOwner =
						pickedOnServer.length === 1 ? ownerById?.get(pickedOnServer[0].id) : undefined}
					<section class="rounded-xl bg-elevated p-3.5">
						<div class="flex flex-wrap items-center justify-between gap-2">
							<div class="flex flex-wrap items-center gap-2">
								<ServerBadge
									serverId={group.serverId}
									serverType={group.serverType}
									serverName={group.serverName}
								/>
								{#if group.users.length > 1}
									<span class="text-xs text-fg-muted">Pick up to one</span>
								{/if}
							</div>
							<span class="text-xs text-fg-muted">
								{#if pickedOnServer.length === 0}
									None selected
								{:else if pickedOnServer.length === 1}
									{#if pickedOwner}
										<span class="font-medium text-warning"
											>{pickedOnServer[0].displayName || pickedOnServer[0].username} · reassigning</span
										>
									{:else}
										<span class="font-medium text-fg-primary"
											>{pickedOnServer[0].displayName || pickedOnServer[0].username}</span
										> selected
									{/if}
								{:else}
									<span class="font-mono tabular-nums text-warning"
										>{pickedOnServer.length} selected (conflict)</span
									>
								{/if}
							</span>
						</div>

						<div
							role="group"
							aria-label={`Media-server users on ${group.serverName || group.serverId}`}
							class="mt-2.5 grid grid-cols-1 gap-2 sm:grid-cols-2"
						>
							{#each group.users as mu (mu.id)}
								{@const selected = selectedSet.has(mu.id)}
								{@const otherOwner = ownerById?.get(mu.id)}
								{@const label = mu.displayName || mu.username}
								{@const showHandle =
									Boolean(mu.displayName) &&
									mu.username.toLowerCase() !== mu.displayName?.toLowerCase()}
								{@const shortExternalId = formatExternalUserId(mu.externalUserId)}
								{@const linkSource = selected && !otherOwner ? linkSourceById?.[mu.id] : undefined}
								{@const linkSourceLabel = formatLinkSourceLabel(linkSource)}
								{@const ownerName = otherOwner
									? isUnclaimedAccount(otherOwner) || isNoAuthAccount(otherOwner)
										? accountLabel(otherOwner)
										: `@${otherOwner.username}`
									: null}
								<button
									type="button"
									aria-pressed={selected}
									onclick={() => handleToggle(mu, group)}
									class={cn(
										'group flex min-h-12 w-full cursor-pointer items-center justify-between gap-2.5 rounded-lg border px-3 py-2.5 text-left transition-[background-color,border-color,box-shadow,color,transform,translate,scale] duration-150 ease-[var(--ease-out-quart)] active:scale-[0.99] motion-reduce:transition-none motion-reduce:active:scale-100 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring',
										selected
											? otherOwner
												? 'border-warning bg-surface text-fg-primary shadow-xs ring-1 ring-warning/30 dark:bg-warning-soft/45 dark:ring-warning/40'
												: 'border-accent bg-surface text-fg-primary shadow-xs ring-1 ring-accent/25 dark:bg-accent-soft dark:ring-accent/40'
											: 'border-border-strong/75 bg-transparent text-fg-secondary hover:border-border-strong hover:bg-surface/80 hover:text-fg-primary dark:border-border/90 dark:bg-surface/75 dark:hover:bg-surface'
									)}
								>
									<div class="flex min-w-0 flex-1 items-center gap-2.5">
										<ProxiedImage
											src={mu.avatarUrl}
											alt=""
											fallbackLabel={label}
											variant="avatar"
											width={32}
											height={32}
											class="h-8 w-8 shrink-0 border-border-strong bg-canvas/75 text-xs text-fg-secondary dark:border-border dark:bg-canvas/70 dark:text-fg-secondary"
										/>
										<div class="min-w-0 flex-1">
											<span
												class={cn(
													'block truncate font-heading text-xs font-semibold transition-colors',
													selected
														? 'text-fg-primary'
														: 'text-fg-primary/85 group-hover:text-fg-primary dark:text-fg-secondary dark:group-hover:text-fg-primary'
												)}
											>
												{label}
											</span>
											<span
												class="mt-0.5 block truncate text-xs text-fg-muted"
												title={`External ID: ${mu.externalUserId}`}
											>
												{#if showHandle}@{mu.username}{' · '}{/if}<span class="font-mono tabular-nums"
													>#{shortExternalId}</span
												>
											</span>
											{#if linkSourceLabel}
												<span class="mt-1 inline-flex">
													<Tag tone={linkSourceTagTone(linkSource)}>{linkSourceLabel}</Tag>
												</span>
											{/if}
											{#if ownerName}
												<span
													class={cn(
														'mt-1 flex items-center gap-1 text-xs',
														selected ? 'font-medium text-warning' : 'text-fg-secondary'
													)}
												>
													{#if selected}
														<ArrowRightLeft aria-hidden="true" class="h-3 w-3 shrink-0" />
														<span class="truncate">Reassigns from {ownerName}</span>
													{:else}
														<Link2 aria-hidden="true" class="h-3 w-3 shrink-0 text-fg-muted" />
														<span class="truncate">Linked to {ownerName}</span>
													{/if}
												</span>
											{/if}
										</div>
									</div>
									<Check
										aria-hidden="true"
										class={cn(
											'h-4 w-4 shrink-0 transition-[opacity,transform,translate,scale] duration-150 motion-reduce:transition-none',
											selected
												? otherOwner
													? 'scale-100 text-warning opacity-100'
													: 'scale-100 text-accent-hi opacity-100'
												: 'scale-75 text-accent-hi opacity-0'
										)}
									/>
								</button>
							{/each}
						</div>
					</section>
				{/each}
			</div>
		{/if}
	{/if}
</div>
