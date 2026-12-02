<script lang="ts">
	import Search from '@lucide/svelte/icons/search';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type { AccountResponse, UserSummaryDto } from '$api/types';
	import Button from '$components/ui/Button.svelte';
	import Sheet from '$components/ui/Sheet.svelte';
	import ServerBadge from './ServerBadge.svelte';
	import { serversStore } from '$stores/servers.svelte';
	import { modalBanner } from '$lib/motion';
	import { cn } from '$lib/utils';

	type Props = {
		open: boolean;
		accounts: ReadonlyArray<AccountResponse>;
		/** Unmerged per-server media users (`GET /api/v1/users?merged=false`). */
		mediaUsers: ReadonlyArray<UserSummaryDto>;
		/** Optional media user to pre-select when opened from a viewer row. */
		initialLinkedMediaUser?: UserSummaryDto | null;
		oncreated?: (account: AccountResponse) => void | Promise<void>;
	};

	let {
		open = $bindable(false),
		accounts,
		mediaUsers,
		initialLinkedMediaUser = null,
		oncreated
	}: Props = $props();

	let displayName = $state('');
	let selectedMediaUserIds = $state<string[]>([]);
	let search = $state('');
	let submitting = $state(false);
	let error = $state<string | null>(null);
	let wasOpen = false;

	/** Set of media user IDs already owned by any account or unclaimed profile. */
	const claimedMediaUserIds = $derived.by(() => {
		const ids = new Set<string>();
		for (const acc of accounts) {
			for (const muId of acc.linkedMediaUserIds) {
				ids.add(muId);
			}
		}
		return ids;
	});

	/** Only unlinked media users can be added to a new unclaimed profile. */
	const availableMediaUsers = $derived.by(() =>
		mediaUsers.filter((mu) => !claimedMediaUserIds.has(mu.id))
	);

	const hasMultipleServers = $derived(
		serversStore.hasMultipleServers || new Set(mediaUsers.map((mu) => mu.serverId)).size > 1
	);

	/** Map of serverId -> selected media user ID for one-per-server conflict detection. */
	const selectedByServerId = $derived.by(() => {
		const map = new Map<string, string>();
		for (const id of selectedMediaUserIds) {
			const mu = availableMediaUsers.find((m) => m.id === id);
			if (mu) map.set(mu.serverId, mu.id);
		}
		return map;
	});

	const filteredMediaUsers = $derived.by(() => {
		const q = search.trim().toLowerCase();
		if (!q) return availableMediaUsers;
		return availableMediaUsers.filter((mu) => {
			const haystack = `${mu.displayName ?? ''} ${mu.username} ${mu.externalUserId} ${mu.serverName ?? ''} ${mu.serverType ?? ''}`.toLowerCase();
			return haystack.includes(q);
		});
	});

	$effect(() => {
		if (open && !wasOpen) {
			wasOpen = true;
			error = null;
			search = '';
			if (initialLinkedMediaUser) {
				displayName = initialLinkedMediaUser.displayName || initialLinkedMediaUser.username;
				const preselectId = initialLinkedMediaUser.linkedProfiles?.[0]?.userId ?? initialLinkedMediaUser.id;
				selectedMediaUserIds = claimedMediaUserIds.has(preselectId) ? [] : [preselectId];
			} else {
				displayName = '';
				selectedMediaUserIds = [];
			}
		} else if (!open && wasOpen) {
			wasOpen = false;
			error = null;
		}
	});

	function toggleMediaUser(id: string) {
		if (selectedMediaUserIds.includes(id)) {
			selectedMediaUserIds = selectedMediaUserIds.filter((x) => x !== id);
			return;
		}
		const mu = availableMediaUsers.find((m) => m.id === id);
		if (!mu) return;
		const existingOnServer = selectedByServerId.get(mu.serverId);
		if (existingOnServer && existingOnServer !== id) return;
		selectedMediaUserIds = [...selectedMediaUserIds, id];
	}

	async function handleSubmit(e: SubmitEvent) {
		e.preventDefault();
		if (submitting) return;
		error = null;

		const trimmedName = displayName.trim();
		if (!trimmedName) {
			error = 'Enter a display name for this unclaimed profile.';
			return;
		}
		if (selectedMediaUserIds.length === 0) {
			error = 'Select at least one media user to link.';
			return;
		}

		submitting = true;
		try {
			const created = unwrap(
				await api.POST('/api/v1/admin/accounts/unclaimed', {
					body: {
						displayName: trimmedName,
						linkedMediaUserIds: selectedMediaUserIds
					}
				})
			);
			open = false;
			displayName = '';
			selectedMediaUserIds = [];
			search = '';
			await oncreated?.(created);
		} catch (err) {
			error = err instanceof MiruApiError ? err.detail : 'Failed to create unclaimed profile';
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
	title="Create Unclaimed Profile"
	description="Link media users across servers under one shared name and avatar without creating a Miru sign-in"
>
	<form onsubmit={handleSubmit} class="flex flex-col gap-4">
		{#if error}
			<div
				transition:modalBanner={{ duration: 220 }}
				role="alert"
				class="rounded-lg border border-danger/50 bg-danger-soft px-3 py-2 text-xs text-danger"
			>
				{error}
			</div>
		{/if}

		<label class="flex flex-col gap-1">
			<span class="font-heading text-xs font-semibold text-fg-primary">Display Name</span>
			<input
				type="text"
				required
				maxlength={100}
				placeholder="e.g. Alex"
				bind:value={displayName}
				class="rounded-lg border border-input-border bg-canvas px-3 py-2 text-sm text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
			/>
			<span class="text-xs text-fg-muted">
				Shown everywhere in Miru for the linked media users. Can be changed or merged into a real account later.
			</span>
		</label>

		<div class="flex flex-col gap-2.5 rounded-xl bg-elevated p-3.5">
			<div class="flex items-center justify-between gap-2">
				<span class="font-heading text-xs font-semibold text-fg-primary">
					Unlinked Media Users
				</span>
				<span class="font-mono text-xs text-fg-muted tabular-nums">
					{selectedMediaUserIds.length} selected
				</span>
			</div>

			<p class="text-xs text-fg-muted">
				Pick one or more unlinked media users (at most one per server). Other users on a server you already picked are disabled until you uncheck the first one.
			</p>

			{#if availableMediaUsers.length === 0}
				<p class="rounded-lg bg-surface px-3 py-2.5 text-xs text-fg-muted">
					All synced media users are already linked to an account or unclaimed profile.
				</p>
			{:else}
				{#if availableMediaUsers.length > 6}
					<div class="relative">
						<Search class="pointer-events-none absolute left-2.5 top-1/2 h-3.5 w-3.5 -translate-y-1/2 text-fg-muted" />
						<input
							type="search"
							bind:value={search}
							placeholder="Filter unlinked media users…"
							aria-label="Filter unlinked media users"
							class="h-8 w-full rounded-lg border border-input-border bg-canvas pr-3 pl-8 text-xs text-fg-primary placeholder:text-fg-muted focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
						/>
					</div>
				{/if}

				<div class="flex max-h-64 flex-col gap-1.5 overflow-y-auto pr-0.5">
					{#each filteredMediaUsers as mu (mu.id)}
						{@const checked = selectedMediaUserIds.includes(mu.id)}
						{@const serverConflict = !checked && selectedByServerId.has(mu.serverId)}
						<label
							class={cn(
								'flex items-center justify-between gap-2 rounded-lg bg-surface px-3 py-2 text-xs transition-colors motion-reduce:transition-none',
								serverConflict
									? 'cursor-not-allowed opacity-55'
									: 'cursor-pointer hover:bg-subtle/60'
							)}
						>
							<span class="flex min-w-0 flex-col gap-0.5">
								<span class="flex flex-wrap items-center gap-1.5 font-heading font-semibold text-fg-primary">
									<span class="truncate">{mu.displayName || mu.username}</span>
									<span class="font-mono font-normal text-fg-muted">(#{mu.externalUserId})</span>
									{#if mu.serverType || mu.serverName || hasMultipleServers}
										<ServerBadge
											serverId={mu.serverId}
											serverType={mu.serverType}
											serverName={mu.serverName}
										/>
									{/if}
								</span>
								{#if serverConflict}
									<span class="text-xs text-fg-muted">
										Already selected another user on this server
									</span>
								{/if}
							</span>
							<input
								type="checkbox"
								{checked}
								disabled={serverConflict}
								onchange={() => toggleMediaUser(mu.id)}
								class="h-4 w-4 shrink-0 accent-cyan disabled:cursor-not-allowed"
							/>
						</label>
					{:else}
						<p class="py-2 text-center text-xs text-fg-muted">No matching media users.</p>
					{/each}
				</div>
			{/if}
		</div>

		<Button
			type="submit"
			variant="primary"
			size="lg"
			disabled={submitting || availableMediaUsers.length === 0 || selectedMediaUserIds.length === 0 || !displayName.trim()}
			class="mt-1 w-full"
		>
			{submitting ? 'Creating…' : 'Create Unclaimed Profile'}
		</Button>
	</form>
</Sheet>
