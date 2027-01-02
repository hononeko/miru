<script lang="ts">
	import Trash2 from '@lucide/svelte/icons/trash-2';
	import Unplug from '@lucide/svelte/icons/unplug';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type {
		AdminServerStatusDto,
		DisconnectServerResponse,
		RemoveServerResponse
	} from '$api/types';
	import Button from '$components/ui/Button.svelte';
	import Modal from '$components/ui/Modal.svelte';
	import { modalBanner } from '$lib/motion';
	import { getProviderDisconnectNote } from '$lib/providers/registry';
	import { invalidateMiruQueries } from '$lib/query/createMiruQuery.svelte';
	import { clearRouteCache } from '$lib/routeCache';
	import { serversStore } from '$stores/servers.svelte';
	import { streamsStore } from '$stores/streams.svelte';

	type Props = {
		disconnectOpen: boolean;
		disconnectTarget: AdminServerStatusDto | null;
		onDisconnectOpenChange: (open: boolean) => void;
		onDisconnectClosed: () => void;
		removeOpen: boolean;
		removeTarget: AdminServerStatusDto | null;
		onRemoveOpenChange: (open: boolean) => void;
		onRemoveClosed: () => void;
		onCompleted: (notice: string) => void;
	};

	let {
		disconnectOpen,
		disconnectTarget,
		onDisconnectOpenChange,
		onDisconnectClosed,
		removeOpen,
		removeTarget,
		onRemoveOpenChange,
		onRemoveClosed,
		onCompleted
	}: Props = $props();

	let disconnectSubmitting = $state(false);
	let disconnectError = $state<string | null>(null);

	let removeConfirmName = $state('');
	let removeSubmitting = $state(false);
	let removeError = $state<string | null>(null);

	const canConfirmRemove = $derived(
		removeTarget !== null && removeConfirmName.trim() === removeTarget.name
	);

	async function handleConfirmDisconnect() {
		const target = disconnectTarget;
		const serverId = target?.id;
		if (!target || !serverId || disconnectSubmitting) return;
		disconnectSubmitting = true;
		disconnectError = null;
		try {
			const res: DisconnectServerResponse = unwrap(
				await api.POST('/api/v1/admin/servers/{id}/disconnect', {
					params: { path: { id: serverId } }
				})
			);
			const closedText =
				res.closedSessions > 0
					? ` Closed ${res.closedSessions} active stream${res.closedSessions === 1 ? '' : 's'} into history.`
					: '';
			const noticeText = res.revocationNotice ? ` ${res.revocationNotice}` : '';
			const notice = `Disconnected '${res.serverName}'. Playback history, users, and libraries are kept.${closedText}${noticeText}`;
			onDisconnectOpenChange(false);
			onCompleted(notice);
			clearRouteCache();
			await Promise.all([
				serversStore.refresh(true),
				streamsStore.refresh(),
				invalidateMiruQueries(
					'libraries:',
					'admin:console',
					'admin:guardrails',
					'admin:bundles',
					'admin:audit:',
					'admin:integrations:servers',
					'admin:requests:',
					'admin:issues:'
				)
			]);
		} catch (err) {
			disconnectError = err instanceof MiruApiError ? err.detail : 'Failed to disconnect server';
		} finally {
			disconnectSubmitting = false;
		}
	}

	async function handleConfirmRemove(e: SubmitEvent) {
		e.preventDefault();
		const target = removeTarget;
		const serverId = target?.id;
		if (!target || !serverId || removeSubmitting || removeConfirmName.trim() !== target.name) {
			return;
		}
		removeSubmitting = true;
		removeError = null;
		try {
			const res: RemoveServerResponse = unwrap(
				await api.DELETE('/api/v1/admin/servers/{id}', {
					params: { path: { id: serverId } }
				})
			);
			const notice =
				`Removed '${res.serverName}' and deleted ` +
				`${res.deletedPlays.toLocaleString()} plays, ` +
				`${res.deletedUsers.toLocaleString()} users, and ` +
				`${res.deletedLibraries.toLocaleString()} libraries.`;
			removeConfirmName = '';
			onRemoveOpenChange(false);
			onCompleted(notice);
			clearRouteCache();
			await Promise.all([
				serversStore.refresh(true),
				streamsStore.refresh(),
				invalidateMiruQueries(
					'libraries:',
					'admin:console',
					'admin:guardrails',
					'admin:bundles',
					'admin:audit:',
					'admin:integrations:servers',
					'admin:requests:',
					'admin:issues:'
				)
			]);
		} catch (err) {
			removeError = err instanceof MiruApiError ? err.detail : 'Failed to remove server';
		} finally {
			removeSubmitting = false;
		}
	}
</script>

<!-- Disconnect Server Confirmation Modal -->
<Modal
	open={disconnectOpen}
	onOpenChange={(v) => {
		if (disconnectSubmitting) return;
		onDisconnectOpenChange(v);
	}}
	onOpenChangeComplete={(v) => {
		if (!v && !disconnectOpen) {
			disconnectError = null;
			onDisconnectClosed();
		}
	}}
	size="sm"
	busy={disconnectSubmitting}
	title={`Disconnect · ${disconnectTarget?.name ?? ''}`}
	description="Stop live monitoring while keeping playback history, users, and libraries"
>
	{#snippet banner()}
		{#if disconnectError}
			<div
				transition:modalBanner={{ duration: 220 }}
				role="alert"
				class="shrink-0 border-b border-danger/35 bg-danger-soft px-5 py-2.5 text-xs text-danger"
			>
				{disconnectError}
			</div>
		{/if}
	{/snippet}

	{#if disconnectTarget}
		<div class="rounded-xl bg-elevated p-4 text-xs leading-relaxed text-fg-secondary">
			<p class="font-heading font-semibold text-fg-primary">What happens when you disconnect:</p>
			<ul class="mt-2 list-disc space-y-1.5 pl-4">
				<li>
					Miru stops live updates, polling, library/user sync, and guardrails for this server immediately.
				</li>
				<li>
					Any active streams close into playback history if they meet the minimum play duration.
				</li>
				<li>
					<strong class="text-fg-primary">Playback history, users, and libraries are kept</strong> and remain visible as disconnected. Reconnecting this server later continues its history.
				</li>
				<li>
					{getProviderDisconnectNote(disconnectTarget.serverType)}
				</li>
			</ul>
		</div>
	{/if}

	{#snippet footer()}
		<span></span>
		<div class="flex items-center gap-2">
			<Button
				type="button"
				variant="ghost"
				size="sm"
				disabled={disconnectSubmitting}
				onclick={() => onDisconnectOpenChange(false)}
			>
				Cancel
			</Button>
			<Button
				type="button"
				variant="destructive"
				size="sm"
				disabled={disconnectSubmitting}
				onclick={handleConfirmDisconnect}
			>
				<Unplug class="h-3.5 w-3.5" />
				{disconnectSubmitting ? 'Disconnecting…' : 'Disconnect Server'}
			</Button>
		</div>
	{/snippet}
</Modal>

<!-- Remove Disconnected Server Confirmation Modal -->
<Modal
	open={removeOpen}
	onOpenChange={(v) => {
		if (removeSubmitting) return;
		onRemoveOpenChange(v);
	}}
	onOpenChangeComplete={(v) => {
		if (!v && !removeOpen) {
			removeError = null;
			removeConfirmName = '';
			onRemoveClosed();
		}
	}}
	size="sm"
	busy={removeSubmitting}
	onsubmit={handleConfirmRemove}
	autoFocusSelector="#remove-server-confirm-input"
	title={`Remove Server & Data · ${removeTarget?.name ?? ''}`}
	description="Permanently delete this disconnected server and all of its stored history"
>
	{#snippet banner()}
		{#if removeError}
			<div
				transition:modalBanner={{ duration: 220 }}
				role="alert"
				class="shrink-0 border-b border-danger/35 bg-danger-soft px-5 py-2.5 text-xs text-danger"
			>
				{removeError}
			</div>
		{/if}
	{/snippet}

	{#if removeTarget}
		{@const summary = removeTarget.dataSummary}
		<div class="flex flex-col gap-4 text-xs text-fg-secondary">
			<div class="rounded-xl border border-danger/30 bg-danger-soft/75 p-4 leading-relaxed">
				<p class="font-heading font-semibold text-danger">
					This permanently deletes all data for {removeTarget.name}:
				</p>
				<ul class="mt-2 list-disc space-y-1 pl-4 text-fg-primary">
					<li>
						<strong class="font-mono tabular-nums">{(summary?.plays ?? 0).toLocaleString()}</strong> playback history plays
					</li>
					<li>
						<strong class="font-mono tabular-nums">{(summary?.users ?? 0).toLocaleString()}</strong> synced media users &amp; account links
					</li>
					<li>
						<strong class="font-mono tabular-nums">{(summary?.libraries ?? 0).toLocaleString()}</strong> library sections, snapshots, and cached items
					</li>
				</ul>
			</div>

			<label class="flex flex-col gap-1.5">
				<span class="font-heading text-xs font-semibold text-fg-primary">
					Type <code class="rounded bg-elevated px-1.5 py-0.5 font-mono text-danger">{removeTarget.name}</code> to confirm
				</span>
				<input
					id="remove-server-confirm-input"
					type="text"
					autocomplete="off"
					placeholder={removeTarget.name}
					bind:value={removeConfirmName}
					class="rounded-lg border border-input-border bg-canvas px-3 py-2 text-sm text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
				/>
			</label>
		</div>
	{/if}

	{#snippet footer()}
		<span></span>
		<div class="flex items-center gap-2">
			<Button
				type="button"
				variant="ghost"
				size="sm"
				disabled={removeSubmitting}
				onclick={() => onRemoveOpenChange(false)}
			>
				Cancel
			</Button>
			<Button
				type="submit"
				variant="destructive"
				size="sm"
				disabled={!canConfirmRemove || removeSubmitting}
			>
				<Trash2 class="h-3.5 w-3.5" />
				{removeSubmitting ? 'Removing…' : 'Remove Server & Data'}
			</Button>
		</div>
	{/snippet}
</Modal>
