<script lang="ts" module>
	const loadInboundWebhookComposerModal = () => import('./InboundWebhookComposerModal.svelte');
</script>

<script lang="ts">
	import { onDestroy } from 'svelte';
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import ArrowDownLeft from '@lucide/svelte/icons/arrow-down-left';
	import Check from '@lucide/svelte/icons/check';
	import CheckCircle2 from '@lucide/svelte/icons/check-circle-2';
	import Copy from '@lucide/svelte/icons/copy';
	import KeyRound from '@lucide/svelte/icons/key-round';
	import Lock from '@lucide/svelte/icons/lock';
	import Pencil from '@lucide/svelte/icons/pencil';
	import Plus from '@lucide/svelte/icons/plus';
	import Power from '@lucide/svelte/icons/power';
	import RefreshCw from '@lucide/svelte/icons/refresh-cw';
	import Trash2 from '@lucide/svelte/icons/trash-2';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type {
		CreateInboundWebhookEndpointResponse,
		InboundWebhookEndpointDto,
		InboundWebhookListResponse
	} from '$api/types';
	import ActionMenu, { type ActionMenuItem } from '$components/ui/ActionMenu.svelte';
	import Button from '$components/ui/Button.svelte';
	import ConfirmDialog from '$components/ui/ConfirmDialog.svelte';
	import ConfirmPopover from '$components/ui/ConfirmPopover.svelte';
	import EmptyState from '$components/ui/EmptyState.svelte';
	import LazyLoadFallback from '$components/ui/LazyLoadFallback.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import Timestamp from '$components/ui/Timestamp.svelte';
	import { createBadgePulseTracker } from '$lib/badgePulse.svelte';
	import { createLazyComponent } from '$lib/lazyComponent.svelte';
	import { modalBanner } from '$lib/motion';
	import { createMiruQuery, queryKeys } from '$lib/query/createMiruQuery.svelte';
	import { cn } from '$lib/utils';
	import InboundWebhookSecretModal from './InboundWebhookSecretModal.svelte';
	import {
		composeInboundReceiverUrl,
		formatInboundAuthBadge,
		formatInboundClassifierLabel,
		INBOUND_TOPIC_LABELS
	} from './inboundWebhookCatalog';

	const badgePulses = createBadgePulseTracker();
	const composerModal = createLazyComponent(loadInboundWebhookComposerModal);

	let mutationError = $state<string | null>(null);
	let saveNotice = $state<string | null>(null);
	let saveNoticeTimer: ReturnType<typeof setTimeout> | null = null;

	// Copy receiver URL feedback (live region outside buttons)
	let copiedUrlId = $state<string | null>(null);
	let copyAnnouncement = $state('');
	let copyError = $state<string | null>(null);
	let copyRepeatToggle = false;
	let copyTimer: ReturnType<typeof setTimeout> | null = null;

	// Row action states
	let togglingId = $state<string | null>(null);
	let menuTriggerRefs = $state<Record<string, HTMLButtonElement | null>>({});

	// Create / Edit modal state
	let composerOpen = $state(false);
	let editingEndpoint = $state<InboundWebhookEndpointDto | null>(null);

	// One-time secret reveal modal state (kept mounted until exit animation finishes to prevent blank-modal flash)
	let secretModalOpen = $state(false);
	let revealedSecret = $state<{
		endpoint: InboundWebhookEndpointDto;
		secret: string;
		mode: 'created' | 'rotated';
	} | null>(null);

	// Rotate confirmation dialog state
	let rotateTarget = $state<InboundWebhookEndpointDto | null>(null);
	let rotateOpen = $state(false);
	let rotateReturnFocusEl = $state<HTMLButtonElement | null>(null);

	// Delete confirmation popover state
	let deleteTarget = $state<InboundWebhookEndpointDto | null>(null);
	let deleteOpen = $state(false);
	let deleteBusy = $state(false);
	let deleteError = $state<string | null>(null);
	let deleteTriggerEl = $state<HTMLButtonElement | null>(null);

	const deleteTitleId = $derived(`confirm-delete-inbound-webhook-${deleteTarget?.id ?? 'none'}`);

	const endpointsQuery = createMiruQuery<InboundWebhookListResponse>(() => ({
		key: queryKeys.adminInboundWebhooks(),
		fallbackError: 'Failed to load inbound webhooks',
		fetcher: (signal) => api.GET('/api/v1/admin/webhooks/inbound', { signal }).then(unwrap)
	}));

	const endpoints = $derived(endpointsQuery.data?.endpoints ?? []);
	const encryptionKeyConfigured = $derived(endpointsQuery.data?.encryptionKeyConfigured ?? true);
	const availableClassifiers = $derived(endpointsQuery.data?.availableClassifiers ?? ['generic']);
	const loading = $derived(endpointsQuery.loading);
	const refreshing = $derived(endpointsQuery.refreshing);
	const hasLoaded = $derived(endpointsQuery.hasLoaded);
	const panelError = $derived(mutationError ?? copyError ?? endpointsQuery.error);

	$effect(() => {
		if (composerOpen) {
			void composerModal.load();
		}
	});

	function showNotice(message: string) {
		saveNotice = message;
		if (saveNoticeTimer !== null) clearTimeout(saveNoticeTimer);
		saveNoticeTimer = setTimeout(() => {
			saveNotice = null;
			saveNoticeTimer = null;
		}, 5000);
	}

	function openCreateModal() {
		mutationError = null;
		editingEndpoint = null;
		composerOpen = true;
	}

	function openEditModal(endpoint: InboundWebhookEndpointDto) {
		mutationError = null;
		editingEndpoint = endpoint;
		composerOpen = true;
	}

	function openRotateConfirm(endpoint: InboundWebhookEndpointDto) {
		mutationError = null;
		rotateTarget = endpoint;
		rotateReturnFocusEl = menuTriggerRefs[endpoint.id] ?? null;
		rotateOpen = true;
	}

	function openDeleteConfirm(endpoint: InboundWebhookEndpointDto) {
		mutationError = null;
		deleteTarget = endpoint;
		deleteTriggerEl = menuTriggerRefs[endpoint.id] ?? null;
		deleteError = null;
		deleteOpen = true;
	}

	function handleDeleteOpenChange(next: boolean) {
		if (deleteBusy) return;
		deleteOpen = next;
		deleteError = null;
	}

	function handleEndpointCreated(created: CreateInboundWebhookEndpointResponse) {
		endpointsQuery.setData((prev) => ({
			endpoints: [...(prev?.endpoints ?? []), created.endpoint],
			encryptionKeyConfigured: prev?.encryptionKeyConfigured ?? true,
			availableClassifiers: prev?.availableClassifiers ?? ['generic']
		}));
		revealedSecret = {
			endpoint: created.endpoint,
			secret: created.secret,
			mode: 'created'
		};
		secretModalOpen = true;
		showNotice(`Created inbound webhook '${created.endpoint.name}'.`);
		if (created.endpoint.enabled) {
			badgePulses.trigger(`inbound:${created.endpoint.id}`);
		}
	}

	function handleEndpointUpdated(updated: InboundWebhookEndpointDto) {
		endpointsQuery.setData((prev) => ({
			endpoints: (prev?.endpoints ?? []).map((ep) => (ep.id === updated.id ? updated : ep)),
			encryptionKeyConfigured: prev?.encryptionKeyConfigured ?? true,
			availableClassifiers: prev?.availableClassifiers ?? ['generic']
		}));
		showNotice(`Saved changes to '${updated.name}'.`);
		if (updated.enabled) {
			badgePulses.trigger(`inbound:${updated.id}`);
		}
	}

	async function handleToggleEnabled(endpoint: InboundWebhookEndpointDto) {
		if (togglingId === endpoint.id) return;
		togglingId = endpoint.id;
		mutationError = null;
		try {
			const updated = unwrap(
				await api.PATCH('/api/v1/admin/webhooks/inbound/{id}', {
					params: { path: { id: endpoint.id } },
					body: { enabled: !endpoint.enabled }
				})
			);
			endpointsQuery.setData((prev) => ({
				endpoints: (prev?.endpoints ?? []).map((ep) => (ep.id === updated.id ? updated : ep)),
				encryptionKeyConfigured: prev?.encryptionKeyConfigured ?? true,
				availableClassifiers: prev?.availableClassifiers ?? ['generic']
			}));
			if (updated.enabled) {
				badgePulses.trigger(`inbound:${updated.id}`);
			}
		} catch (err) {
			mutationError =
				err instanceof MiruApiError ? err.detail : 'Failed to toggle inbound webhook.';
		} finally {
			togglingId = null;
		}
	}

	async function handleConfirmRotate(): Promise<string | null> {
		const target = rotateTarget;
		if (!target) return null;
		try {
			const rotated = unwrap(
				await api.POST('/api/v1/admin/webhooks/inbound/{id}/rotate-secret', {
					params: { path: { id: target.id } }
				})
			);
			endpointsQuery.setData((prev) => ({
				endpoints: (prev?.endpoints ?? []).map((ep) =>
					ep.id === rotated.endpoint.id ? rotated.endpoint : ep
				),
				encryptionKeyConfigured: prev?.encryptionKeyConfigured ?? true,
				availableClassifiers: prev?.availableClassifiers ?? ['generic']
			}));
			revealedSecret = {
				endpoint: rotated.endpoint,
				secret: rotated.secret,
				mode: 'rotated'
			};
			secretModalOpen = true;
			showNotice(`Rotated secret for '${rotated.endpoint.name}'.`);
			return null;
		} catch (err) {
			return err instanceof MiruApiError ? err.detail : 'Failed to rotate webhook secret.';
		}
	}

	async function confirmDeleteEndpoint() {
		if (deleteBusy || !deleteTarget) return;
		deleteBusy = true;
		deleteError = null;
		const id = deleteTarget.id;
		const name = deleteTarget.name;
		try {
			const res = await api.DELETE('/api/v1/admin/webhooks/inbound/{id}', {
				params: { path: { id } }
			});
			if (res.error) throw new MiruApiError(res.response.status, res.error);
			endpointsQuery.setData((prev) => ({
				endpoints: (prev?.endpoints ?? []).filter((ep) => ep.id !== id),
				encryptionKeyConfigured: prev?.encryptionKeyConfigured ?? true,
				availableClassifiers: prev?.availableClassifiers ?? ['generic']
			}));
			showNotice(`Deleted inbound webhook '${name}'.`);
			deleteOpen = false;
		} catch (err) {
			deleteError =
				err instanceof MiruApiError ? err.detail : 'Failed to delete inbound webhook.';
		} finally {
			deleteBusy = false;
		}
	}

	async function copyReceiverUrl(endpoint: InboundWebhookEndpointDto) {
		const url = composeInboundReceiverUrl(endpoint.receiverPath);
		if (copyTimer !== null) {
			clearTimeout(copyTimer);
			copyTimer = null;
		}
		copyError = null;
		try {
			if (!navigator.clipboard?.writeText) {
				throw new Error('Clipboard API unavailable');
			}
			await navigator.clipboard.writeText(url);
			copyRepeatToggle = !copyRepeatToggle;
			copiedUrlId = endpoint.id;
			copyAnnouncement = `Copied receiver URL for ${endpoint.name}.${copyRepeatToggle ? '' : '\u00A0'}`;
			copyTimer = setTimeout(() => {
				copiedUrlId = null;
				copyAnnouncement = '';
				copyTimer = null;
			}, 2500);
		} catch {
			copiedUrlId = null;
			copyAnnouncement = '';
			copyError = `Could not copy the receiver URL for '${endpoint.name}' — select and copy it manually.`;
		}
	}

	function endpointMenuItems(endpoint: InboundWebhookEndpointDto): ActionMenuItem[] {
		return [
			{
				id: 'rotate',
				label: 'Rotate Secret',
				icon: RefreshCw,
				opensDialog: true,
				onselect: () => openRotateConfirm(endpoint)
			},
			{
				id: 'toggle',
				label: endpoint.enabled ? 'Disable' : 'Enable',
				icon: Power,
				disabled: togglingId === endpoint.id,
				onselect: () => void handleToggleEnabled(endpoint)
			},
			{
				id: 'delete',
				label: 'Delete',
				icon: Trash2,
				tone: 'danger',
				separatorBefore: true,
				opensDialog: true,
				onselect: () => openDeleteConfirm(endpoint)
			}
		];
	}

	onDestroy(() => {
		if (saveNoticeTimer !== null) clearTimeout(saveNoticeTimer);
		if (copyTimer !== null) clearTimeout(copyTimer);
	});
</script>

<section class="overflow-hidden rounded-xl border border-border bg-surface shadow-xs dark:shadow-none">
	<div class="flex flex-col gap-3 border-b border-border px-4 py-3.5 sm:flex-row sm:items-start sm:justify-between">
		<div class="min-w-0 flex-1">
			<div class="flex items-center gap-2">
				<ArrowDownLeft class="h-4 w-4 shrink-0 text-fg-secondary" aria-hidden="true" />
				<h2 class="font-heading text-sm font-semibold text-fg-primary">Inbound Webhooks</h2>
			</div>
			<p class="mt-0.5 text-xs text-fg-muted text-pretty">
				Accept authenticated push webhooks from Seerr or external automations to trigger debounced syncs immediately instead of waiting for scheduled polls.
			</p>
		</div>
		<div class="flex shrink-0 flex-wrap items-center gap-2 self-start">
			<Button
				variant="outline"
				size="sm"
				disabled={endpointsQuery.fetching}
				onclick={() => void endpointsQuery.refetch()}
			>
				<RefreshCw
					class={cn('h-3.5 w-3.5', endpointsQuery.fetching && 'animate-spin motion-reduce:animate-none')}
					aria-hidden="true"
				/>
				Refresh
			</Button>
			<Button variant="primary" size="sm" onclick={openCreateModal}>
				<Plus class="h-3.5 w-3.5" aria-hidden="true" />
				Add Inbound Endpoint
			</Button>
		</div>
	</div>

	<span role="status" aria-live="polite" class="sr-only">
		{copyAnnouncement}
	</span>

	{#if panelError}
		<div
			transition:modalBanner={{ duration: 220, slideY: 0 }}
			role="alert"
			class="border-b border-border bg-danger-soft px-4 py-2.5 text-xs text-danger"
		>
			{panelError}
		</div>
	{/if}

	{#if saveNotice}
		<div
			transition:modalBanner={{ duration: 220, slideY: 0 }}
			role="status"
			aria-live="polite"
			class="flex items-center gap-2 border-b border-border bg-success-soft px-4 py-2.5 text-xs text-success"
		>
			<CheckCircle2 class="h-3.5 w-3.5 shrink-0" aria-hidden="true" />
			<span class="font-heading font-semibold">{saveNotice}</span>
		</div>
	{/if}

	{#if !encryptionKeyConfigured}
		<div class="flex items-start gap-2.5 border-b border-border bg-warning-soft px-4 py-2.5 text-xs text-fg-secondary">
			<AlertTriangle class="mt-0.5 h-4 w-4 shrink-0 text-warning" aria-hidden="true" />
			<div>
				<p class="font-heading font-semibold text-warning">MIRU_ENCRYPTION_KEY is not configured</p>
				<p class="mt-0.5 text-xs text-pretty">
					Bearer Token and Custom Header endpoints work normally (stored as SHA-256 hashes), but set
					<code class="font-mono text-fg-primary">MIRU_ENCRYPTION_KEY</code> (&ge; 32 chars) to enable
					<code class="font-mono text-fg-primary">HMAC-SHA256</code> request signing.
				</p>
			</div>
		</div>
	{/if}

	{#if loading && !hasLoaded}
		<div role="status" aria-busy="true" class="divide-y divide-border">
			<span class="sr-only">Loading inbound webhooks…</span>
			{#each [0, 1] as idx (idx)}
				<div class="flex flex-wrap items-center justify-between gap-3 px-4 py-3.5">
					<div class="flex min-w-0 flex-1 flex-col gap-2">
						<div class="flex flex-wrap items-center gap-2">
							<Skeleton class="h-4 w-36" />
							<Skeleton rounded="full" class="h-5 w-16" />
							<Skeleton tone="muted" rounded="md" class="h-5 w-24" />
						</div>
						<Skeleton tone="muted" class="h-3.5 w-72 max-w-full" />
					</div>
					<div class="flex items-center gap-1.5">
						<Skeleton tone="muted" rounded="lg" class="h-8 w-20" />
						<Skeleton tone="muted" rounded="lg" class="h-8 w-8" />
					</div>
				</div>
			{/each}
		</div>
	{:else if endpoints.length === 0}
		<div class="p-4">
			<EmptyState
				compact
				title="No inbound webhooks yet"
				description="Create an inbound receiver URL so external tools or scripts can notify Miru the moment requests or issues change."
			/>
		</div>
	{:else}
		<div class={cn('divide-y divide-border transition-opacity duration-150', refreshing && 'opacity-65')}>
			{#each endpoints as endpoint (endpoint.id)}
				{@const fullReceiverUrl = composeInboundReceiverUrl(endpoint.receiverPath)}
				{@const isCopied = copiedUrlId === endpoint.id}
				<div class="flex flex-col gap-2.5 px-4 py-3.5 lg:flex-row lg:items-start lg:justify-between">
					<div class="min-w-0 flex-1">
						<div class="flex flex-wrap items-center gap-1.5">
							<h3 class="font-heading text-sm font-semibold text-fg-primary">{endpoint.name}</h3>
							<StatusBadge
								tone={endpoint.enabled ? 'success' : 'neutral'}
								confirmPulse={badgePulses.get(`inbound:${endpoint.id}`)}
							>
								{endpoint.enabled ? 'Enabled' : 'Disabled'}
							</StatusBadge>
							<Tag tone="neutral">
								{#if endpoint.authMode === 'hmac_sha256'}
									<Lock class="h-3 w-3" aria-hidden="true" />
								{:else}
									<KeyRound class="h-3 w-3" aria-hidden="true" />
								{/if}
								{formatInboundAuthBadge(endpoint)}
							</Tag>
							{#if endpoint.authMode === 'hmac_sha256' && !encryptionKeyConfigured}
								<span
									title="MIRU_ENCRYPTION_KEY is not configured; incoming HMAC deliveries will fail with 401 until it is set."
								>
									<Tag tone="warning">
										<AlertTriangle class="h-3 w-3" aria-hidden="true" />
										Key missing
									</Tag>
								</span>
							{/if}
							{#if endpoint.classifierKey !== 'generic'}
								<Tag tone="neutral">{formatInboundClassifierLabel(endpoint.classifierKey)}</Tag>
							{/if}
							{#if endpoint.sourceType}
								<Tag tone="neutral" mono>
									{endpoint.sourceType}{endpoint.sourceInstanceId ? `/${endpoint.sourceInstanceId}` : ''}
								</Tag>
							{/if}
						</div>

						<div class="mt-2 flex max-w-2xl items-center gap-2 rounded-lg bg-elevated/55 px-2.5 py-1.5">
							<code
								title={fullReceiverUrl}
								class="min-w-0 flex-1 truncate select-all font-mono text-xs text-fg-secondary"
							>
								{fullReceiverUrl}
							</code>
							<button
								type="button"
								aria-label={`Copy receiver URL for ${endpoint.name}`}
								onclick={() => void copyReceiverUrl(endpoint)}
								class="inline-flex min-h-10 shrink-0 cursor-pointer items-center gap-1 rounded-md border border-border bg-surface px-2.5 py-1 font-heading text-xs font-medium text-fg-secondary transition-colors hover:border-border-strong hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:min-h-7 sm:px-2 sm:py-0.5"
							>
								{#if isCopied}
									<Check class="h-3 w-3 text-success" aria-hidden="true" />
									<span class="text-success">Copied</span>
								{:else}
									<Copy class="h-3 w-3" aria-hidden="true" />
									<span>Copy URL</span>
								{/if}
							</button>
						</div>

						<div class="mt-2 flex flex-wrap items-center gap-1.5">
							{#each endpoint.allowedTopics as topic (topic)}
								<Tag tone="neutral">{INBOUND_TOPIC_LABELS[topic] ?? topic}</Tag>
							{/each}
						</div>

						<p class="mt-2 flex flex-wrap items-center gap-x-1.5 gap-y-0.5 text-xs text-fg-muted">
							<span>
								Secret <span class="font-mono text-fg-secondary">{endpoint.secretPrefix}…</span>
							</span>
							<span aria-hidden="true">·</span>
							{#if endpoint.lastReceivedAtMs}
								<span>
									Last received <Timestamp at={endpoint.lastReceivedAtMs} />
								</span>
								{#if endpoint.lastEventLabel}
									<span aria-hidden="true">·</span>
									<span class="font-mono text-fg-secondary">{endpoint.lastEventLabel}</span>
								{/if}
							{:else}
								<span>Never received</span>
							{/if}
						</p>
					</div>

					<div class="flex shrink-0 items-center gap-1.5">
						<Button variant="outline" size="sm" onclick={() => openEditModal(endpoint)}>
							<Pencil class="h-3.5 w-3.5" aria-hidden="true" />
							Edit
						</Button>
						<ActionMenu
							label={`More actions for ${endpoint.name}`}
							items={endpointMenuItems(endpoint)}
							bind:triggerRef={menuTriggerRefs[endpoint.id]}
						/>
					</div>
				</div>
			{/each}
		</div>
	{/if}
</section>

{#if composerModal.Component}
	{@const InboundWebhookComposerModal = composerModal.Component}
	<InboundWebhookComposerModal
		bind:open={composerOpen}
		{editingEndpoint}
		{encryptionKeyConfigured}
		{availableClassifiers}
		onOpenChange={(next) => {
			composerOpen = next;
		}}
		onCreated={handleEndpointCreated}
		onUpdated={handleEndpointUpdated}
	/>
{:else if composerOpen && composerModal.error}
	<LazyLoadFallback
		variant="floating"
		label="inbound webhook form"
		error={composerModal.error}
		onretry={() => void composerModal.retry()}
		ondismiss={() => {
			composerOpen = false;
			composerModal.reset();
		}}
	/>
{/if}

<InboundWebhookSecretModal
	open={secretModalOpen}
	endpoint={revealedSecret?.endpoint ?? null}
	secret={revealedSecret?.secret ?? null}
	mode={revealedSecret?.mode ?? 'created'}
	onClose={() => {
		secretModalOpen = false;
	}}
	onOpenChangeComplete={(next) => {
		if (!next) {
			revealedSecret = null;
		}
	}}
/>

<ConfirmDialog
	bind:open={rotateOpen}
	onOpenChange={(next) => {
		rotateOpen = next;
	}}
	id={`rotate-inbound-webhook-${rotateTarget?.id ?? 'none'}`}
	tone="warning"
	title={`Rotate secret for '${rotateTarget?.name ?? ''}'?`}
	target={rotateTarget ? `${rotateTarget.secretPrefix}…` : null}
	description="A new secret will be generated and revealed once. Any sender using the current secret will immediately receive 401 Unauthorized until updated."
	confirmLabel="Rotate secret"
	busyLabel="Rotating…"
	returnFocusTo={rotateReturnFocusEl}
	onconfirm={handleConfirmRotate}
/>

<ConfirmPopover
	bind:open={() => deleteOpen, handleDeleteOpenChange}
	onOpenChange={handleDeleteOpenChange}
	customAnchor={deleteTriggerEl}
	returnFocusTo={deleteTriggerEl}
	titleId={deleteTitleId}
	title={`Delete inbound webhook '${deleteTarget?.name ?? ''}'?`}
	description="Miru immediately stops accepting requests at this receiver URL. This can't be undone."
	confirmLabel="Delete endpoint"
	busyLabel="Deleting…"
	busy={deleteBusy}
	error={deleteError}
	holdToConfirm
	onconfirm={() => void confirmDeleteEndpoint()}
/>
