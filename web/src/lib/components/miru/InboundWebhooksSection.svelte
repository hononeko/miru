<script lang="ts" module>
	const loadInboundWebhookComposerModal = () => import('./InboundWebhookComposerModal.svelte');
</script>

<script lang="ts">
	import { onDestroy, tick } from 'svelte';
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import ArrowDownLeft from '@lucide/svelte/icons/arrow-down-left';
	import CheckCircle2 from '@lucide/svelte/icons/check-circle-2';
	import Plus from '@lucide/svelte/icons/plus';
	import Power from '@lucide/svelte/icons/power';
	import RefreshCw from '@lucide/svelte/icons/refresh-cw';
	import Trash2 from '@lucide/svelte/icons/trash-2';
	import X from '@lucide/svelte/icons/x';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type {
		CreateInboundWebhookEndpointResponse,
		InboundWebhookEndpointDto,
		InboundWebhookListResponse
	} from '$api/types';
	import type { ActionMenuItem } from '$components/ui/ActionMenu.svelte';
	import Button from '$components/ui/Button.svelte';
	import ConfirmDialog from '$components/ui/ConfirmDialog.svelte';
	import ConfirmPopover from '$components/ui/ConfirmPopover.svelte';
	import EmptyState from '$components/ui/EmptyState.svelte';
	import LazyLoadFallback from '$components/ui/LazyLoadFallback.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import { createBadgePulseTracker } from '$lib/badgePulse.svelte';
	import { createClipboardFeedback } from '$lib/clipboard.svelte';
	import { createLazyComponent } from '$lib/lazyComponent.svelte';
	import { modalBanner } from '$lib/motion';
	import {
		createMiruQuery,
		invalidateMiruQueries,
		queryKeys
	} from '$lib/query/createMiruQuery.svelte';
	import { cn } from '$lib/utils';
	import { capabilitiesStore } from '$stores/capabilities.svelte';
	import InboundWebhookReceiptsCard from './InboundWebhookReceiptsCard.svelte';
	import InboundWebhookRow from './InboundWebhookRow.svelte';
	import InboundWebhookSecretBanner from './InboundWebhookSecretBanner.svelte';
	import {
		composeInboundReceiverUrl,
		type InboundWebhookComposerPreset
	} from './inboundWebhookCatalog';
	import type { ScopeableServer } from './webhookCatalog';

	type Props = {
		active?: boolean;
		servers?: ReadonlyArray<ScopeableServer>;
		onEndpointsCountChange?: (count: number) => void;
		onOpenIntegrations?: () => void;
		pendingPresetClassifier?: string | null;
		pendingPreset?: InboundWebhookComposerPreset | null;
		onConsumedPreset?: () => void;
	};

	let {
		active = true,
		servers = [],
		onEndpointsCountChange,
		onOpenIntegrations,
		pendingPresetClassifier = null,
		pendingPreset = null,
		onConsumedPreset
	}: Props = $props();

	const VISIBILITY_REFRESH_COOLDOWN_MS = 5_000;
	let lastVisibilityRefreshMs = 0;

	const badgePulses = createBadgePulseTracker();
	const clipboard = createClipboardFeedback<string>();
	const composerModal = createLazyComponent(loadInboundWebhookComposerModal);

	let mutationError = $state<string | null>(null);
	let saveNotice = $state<string | null>(null);
	let saveNoticeTimer: ReturnType<typeof setTimeout> | null = null;
	let addWebhookBtnEl = $state<HTMLButtonElement | null>(null);
	let receiptsCardRef = $state<InboundWebhookReceiptsCard | null>(null);
	let secretBannerRef = $state<InboundWebhookSecretBanner | null>(null);

	// Row action states
	let togglingId = $state<string | null>(null);
	let menuTriggerRefs = $state<Record<string, HTMLButtonElement | null>>({});

	// Create / Edit modal state
	let composerOpen = $state(false);
	let editingEndpoint = $state<InboundWebhookEndpointDto | null>(null);
	let composerInitialPreset = $state<InboundWebhookComposerPreset | null>(null);

	// Persistent inline one-time secret banner (immune to accidental Escape/backdrop/swipe dismissal)
	let secretRevealSeq = 0;
	let revealedSecret = $state<{
		revealId: number;
		endpoint: InboundWebhookEndpointDto;
		secret: string;
		mode: 'created' | 'rotated';
		userSuppliedSecret: boolean;
		returnFocusId: string | null;
	} | null>(null);
	let revealedSecretCopied = $state(false);
	const uncopiedSecretName = $derived(
		revealedSecret && !revealedSecret.userSuppliedSecret && !revealedSecretCopied
			? revealedSecret.endpoint.name
			: null
	);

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
	let deleteReturnFocusEl = $state<HTMLButtonElement | null>(null);

	const deleteTitleId = $derived(`confirm-delete-inbound-webhook-${deleteTarget?.id ?? 'none'}`);

	const endpointsQuery = createMiruQuery<InboundWebhookListResponse>(() => ({
		key: queryKeys.adminInboundWebhooks(),
		fallbackError: 'Could not load inbound webhooks.',
		fetcher: (signal) => api.GET('/api/v1/admin/webhooks/inbound', { signal }).then(unwrap)
	}));

	const endpoints = $derived(endpointsQuery.data?.endpoints ?? []);
	const encryptionKeyConfigured = $derived(endpointsQuery.data?.encryptionKeyConfigured ?? true);
	const availableClassifiers = $derived(endpointsQuery.data?.availableClassifiers ?? ['generic']);
	const loading = $derived(endpointsQuery.loading);
	const refreshing = $derived(endpointsQuery.refreshing);
	const hasLoaded = $derived(endpointsQuery.hasLoaded);
	const initialLoadError = $derived(endpointsQuery.error && !hasLoaded ? endpointsQuery.error : null);
	const panelError = $derived(
		mutationError ?? clipboard.error ?? (hasLoaded ? endpointsQuery.error : null)
	);

	$effect(() => {
		if (composerOpen) {
			void composerModal.load();
		}
	});

	$effect(() => {
		if (hasLoaded) {
			onEndpointsCountChange?.(endpoints.length);
		}
	});

	$effect(() => {
		const effectivePreset: InboundWebhookComposerPreset | null =
			pendingPreset ??
			(pendingPresetClassifier ? { presetClassifier: pendingPresetClassifier } : null);
		if (!effectivePreset || !active || !hasLoaded) return;
		onConsumedPreset?.();
		clearTransientErrors();
		editingEndpoint = null;
		composerInitialPreset = effectivePreset;
		composerOpen = true;
	});

	function updateEndpointsList(
		updater: (current: InboundWebhookEndpointDto[]) => InboundWebhookEndpointDto[]
	) {
		endpointsQuery.setData((prev) => ({
			endpoints: updater(prev?.endpoints ?? []),
			encryptionKeyConfigured: prev?.encryptionKeyConfigured ?? true,
			availableClassifiers: prev?.availableClassifiers ?? ['generic']
		}));
	}

	function clearTransientErrors() {
		mutationError = null;
		clipboard.clear();
	}

	async function dismissPanelError() {
		clearTransientErrors();
		await tick();
		if (addWebhookBtnEl && addWebhookBtnEl.isConnected) {
			addWebhookBtnEl.focus();
		}
	}

	function showNotice(message: string) {
		saveNotice = message;
		if (saveNoticeTimer !== null) clearTimeout(saveNoticeTimer);
		saveNoticeTimer = setTimeout(() => {
			saveNotice = null;
			saveNoticeTimer = null;
		}, 5000);
	}

	function openCreateModal() {
		clearTransientErrors();
		editingEndpoint = null;
		composerInitialPreset = null;
		composerOpen = true;
	}

	function openEditModal(endpoint: InboundWebhookEndpointDto) {
		clearTransientErrors();
		editingEndpoint = endpoint;
		composerInitialPreset = null;
		composerOpen = true;
	}

	function openRotateConfirm(endpoint: InboundWebhookEndpointDto) {
		clearTransientErrors();
		rotateTarget = endpoint;
		rotateReturnFocusEl = menuTriggerRefs[endpoint.id] ?? null;
		rotateOpen = true;
	}

	function openDeleteConfirm(endpoint: InboundWebhookEndpointDto) {
		clearTransientErrors();
		deleteTarget = endpoint;
		deleteTriggerEl = menuTriggerRefs[endpoint.id] ?? null;
		deleteReturnFocusEl = deleteTriggerEl;
		deleteError = null;
		deleteOpen = true;
	}

	function handleDeleteOpenChange(next: boolean) {
		if (deleteBusy) return;
		deleteOpen = next;
		deleteError = null;
	}

	function handleEndpointCreated(
		created: CreateInboundWebhookEndpointResponse,
		meta?: { userSuppliedSecret?: boolean }
	) {
		updateEndpointsList((list) => [...list, created.endpoint]);
		const userSuppliedSecret = meta?.userSuppliedSecret === true;
		revealedSecretCopied = userSuppliedSecret;
		revealedSecret = {
			revealId: ++secretRevealSeq,
			endpoint: created.endpoint,
			secret: created.secret,
			mode: 'created',
			userSuppliedSecret,
			returnFocusId: created.endpoint.id
		};
		if (created.endpoint.enabled) {
			badgePulses.trigger(`inbound:${created.endpoint.id}`);
		}
	}

	function invalidateServerWebhookStatus(endpoint: Pick<InboundWebhookEndpointDto, 'sourceType'>) {
		const sourceType = endpoint.sourceType?.trim().toLowerCase();
		if (!sourceType) return;
		if (sourceType === 'seerr') {
			if (capabilitiesStore.seerrIntegrationEnabled) {
				void invalidateMiruQueries('admin:integrations:seerr:inbound-webhook');
			}
		} else {
			void invalidateMiruQueries(
				'admin:integrations:servers:inbound-webhook:',
				'admin:integrations:servers:companion-plugin:'
			);
		}
	}

	function handleEndpointUpdated(updated: InboundWebhookEndpointDto) {
		updateEndpointsList((list) => list.map((ep) => (ep.id === updated.id ? updated : ep)));
		invalidateServerWebhookStatus(updated);
		showNotice(`Saved changes to “${updated.name}”.`);
		if (updated.enabled) {
			badgePulses.trigger(`inbound:${updated.id}`);
		}
	}

	async function handleDismissSecretBanner() {
		const prev = revealedSecret;
		revealedSecret = null;
		revealedSecretCopied = false;
		await tick();
		const targetEl =
			(prev?.returnFocusId ? menuTriggerRefs[prev.returnFocusId] : null) ?? addWebhookBtnEl;
		if (targetEl && targetEl.isConnected) {
			targetEl.focus();
		}
	}

	async function handleToggleEnabled(endpoint: InboundWebhookEndpointDto) {
		if (togglingId === endpoint.id) return;
		togglingId = endpoint.id;
		clearTransientErrors();
		try {
			const updated = unwrap(
				await api.PATCH('/api/v1/admin/webhooks/inbound/{id}', {
					params: { path: { id: endpoint.id } },
					body: { enabled: !endpoint.enabled }
				})
			);
			updateEndpointsList((list) => list.map((ep) => (ep.id === updated.id ? updated : ep)));
			invalidateServerWebhookStatus(updated);
			if (updated.enabled) {
				badgePulses.trigger(`inbound:${updated.id}`);
			}
			showNotice(
				`${updated.enabled ? 'Enabled' : 'Disabled'} inbound webhook “${updated.name}”.`
			);
		} catch (err) {
			mutationError =
				err instanceof MiruApiError ? err.detail : 'Could not update inbound webhook state.';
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
			updateEndpointsList((list) =>
				list.map((ep) => (ep.id === rotated.endpoint.id ? rotated.endpoint : ep))
			);
			invalidateServerWebhookStatus(rotated.endpoint);
			revealedSecretCopied = false;
			revealedSecret = {
				revealId: ++secretRevealSeq,
				endpoint: rotated.endpoint,
				secret: rotated.secret,
				mode: 'rotated',
				userSuppliedSecret: false,
				returnFocusId: rotated.endpoint.id
			};
			return null;
		} catch (err) {
			return err instanceof MiruApiError ? err.detail : 'Could not rotate webhook secret.';
		}
	}

	function resolveSurvivingFocusTarget(deletingId: string): HTMLButtonElement | null {
		const idx = endpoints.findIndex((ep) => ep.id === deletingId);
		if (idx >= 0) {
			const neighbor = endpoints[idx + 1] ?? endpoints[idx - 1];
			if (neighbor) {
				const neighborEl = menuTriggerRefs[neighbor.id];
				if (neighborEl && neighborEl.isConnected) return neighborEl;
			}
		}
		return addWebhookBtnEl;
	}

	async function confirmDeleteEndpoint() {
		if (deleteBusy || !deleteTarget) return;
		deleteBusy = true;
		deleteError = null;
		const id = deleteTarget.id;
		const name = deleteTarget.name;
		const deletedTarget = deleteTarget;
		const nextFocusEl = resolveSurvivingFocusTarget(id);
		try {
			const res = await api.DELETE('/api/v1/admin/webhooks/inbound/{id}', {
				params: { path: { id } }
			});
			if (res.error) throw new MiruApiError(res.response.status, res.error);
			deleteReturnFocusEl = nextFocusEl;
			if (revealedSecret?.endpoint.id === id) {
				revealedSecret = null;
				revealedSecretCopied = false;
			}
			updateEndpointsList((list) => list.filter((ep) => ep.id !== id));
			invalidateServerWebhookStatus(deletedTarget);
			receiptsCardRef?.refresh({ resetEndpointFilterId: id, animate: false });
			showNotice(`Deleted inbound webhook “${name}”.`);
			deleteOpen = false;
			await tick();
			if (nextFocusEl && nextFocusEl.isConnected) {
				nextFocusEl.focus();
			}
		} catch (err) {
			deleteError =
				err instanceof MiruApiError ? err.detail : 'Could not delete inbound webhook.';
		} finally {
			deleteBusy = false;
		}
	}

	function copyReceiverUrl(endpoint: InboundWebhookEndpointDto) {
		mutationError = null;
		const url = composeInboundReceiverUrl(
			endpoint.receiverPath,
			endpoint.receiverBaseUrl ?? undefined
		);
		void clipboard.copy(
			endpoint.id,
			url,
			`Copied receiver URL for ${endpoint.name}.`,
			`Could not copy the receiver URL for “${endpoint.name}” — select and copy it manually.`
		);
	}

	function endpointMenuItems(endpoint: InboundWebhookEndpointDto): ActionMenuItem[] {
		const rotateBlocked = endpoint.authMode === 'hmac_sha256' && !encryptionKeyConfigured;
		return [
			{
				id: 'rotate',
				label: 'Rotate Secret',
				icon: RefreshCw,
				disabled: rotateBlocked,
				title: rotateBlocked
					? 'Set MIRU_ENCRYPTION_KEY (>= 32 chars) to rotate HMAC-SHA256 secrets.'
					: undefined,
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

	function handleRefreshEndpoints() {
		void endpointsQuery.refetch();
	}

	function handleVisibilityChange() {
		if (!active || document.visibilityState !== 'visible' || !hasLoaded) return;
		const now = Date.now();
		if (now - lastVisibilityRefreshMs < VISIBILITY_REFRESH_COOLDOWN_MS) return;
		lastVisibilityRefreshMs = now;
		void endpointsQuery.refetch();
		receiptsCardRef?.refresh({ animate: true });
	}

	onDestroy(() => {
		if (saveNoticeTimer !== null) clearTimeout(saveNoticeTimer);
		clipboard.dispose();
	});
</script>

<svelte:document onvisibilitychange={handleVisibilityChange} />

<div class="flex flex-col gap-5">
	<section class="overflow-hidden rounded-xl border border-border bg-surface shadow-xs dark:shadow-none">
		<div class="flex flex-col gap-3 border-b border-border px-4 py-3.5 sm:flex-row sm:items-start sm:justify-between sm:gap-6">
			<div class="min-w-0 flex-1">
				<div class="flex items-center gap-2">
					<ArrowDownLeft class="h-4 w-4 shrink-0 text-fg-secondary" aria-hidden="true" />
					<h2 class="font-heading text-sm font-semibold text-fg-primary">Inbound Webhooks</h2>
					{#if hasLoaded}
						<Tag tone="neutral" mono>{endpoints.length}</Tag>
					{/if}
				</div>
				<p class="mt-0.5 text-xs text-fg-muted text-pretty">
					{#if capabilitiesStore.seerrIntegrationEnabled}
						Accept authenticated push webhooks from Silo, Seerr, or external automations to trigger immediate syncs instead of waiting for scheduled polls.
					{:else}
						Accept authenticated push webhooks from Silo or external automations to trigger immediate syncs instead of waiting for scheduled polls.
					{/if}
				</p>
			</div>
			{#if !(hasLoaded && endpoints.length === 0 && !revealedSecret)}
				<Button
					bind:ref={addWebhookBtnEl}
					variant={revealedSecret ? 'outline' : 'primary'}
					size="sm"
					onclick={openCreateModal}
					class="min-h-11 shrink-0 self-start sm:min-h-8"
				>
					<Plus class="h-3.5 w-3.5" aria-hidden="true" />
					Add Inbound Webhook
				</Button>
			{/if}
		</div>

		<span role="status" aria-live="polite" class="sr-only">
			{clipboard.announcement}
		</span>

		{#if revealedSecret}
			{#key revealedSecret.revealId}
				<InboundWebhookSecretBanner
					bind:this={secretBannerRef}
					endpoint={revealedSecret.endpoint}
					secret={revealedSecret.secret}
					mode={revealedSecret.mode}
					userSuppliedSecret={revealedSecret.userSuppliedSecret}
					onCopiedSecretChange={(copied) => {
						revealedSecretCopied = copied;
					}}
					onDismiss={() => void handleDismissSecretBanner()}
				/>
			{/key}
		{/if}

		{#if panelError}
			<div
				transition:modalBanner={{ duration: 220, slideY: 0 }}
				role="alert"
				class="flex items-start justify-between gap-2.5 border-b border-border bg-danger-soft px-4 py-2.5 text-xs text-danger"
			>
				<span class="min-w-0 flex-1 text-pretty">{panelError}</span>
				{#if mutationError || clipboard.error}
					<button
						type="button"
						aria-label="Dismiss error"
						onclick={() => void dismissPanelError()}
						class="-m-2 inline-flex h-11 w-11 shrink-0 cursor-pointer items-center justify-center rounded-md text-danger transition-colors hover:bg-danger/10 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:-m-1 sm:h-7 sm:w-7"
					>
						<X class="h-3.5 w-3.5" aria-hidden="true" />
					</button>
				{/if}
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
						Bearer Token and Custom Header webhooks work normally (stored as SHA-256 hashes), but set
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
		{:else if initialLoadError}
			<div class="p-4">
				<EmptyState
					compact
					icon={AlertTriangle}
					title="Couldn’t load inbound webhooks"
					description={initialLoadError}
					action={{
						label: 'Retry',
						onclick: () => void endpointsQuery.refetch()
					}}
				/>
			</div>
		{:else if endpoints.length === 0}
			<div class="p-4">
				<EmptyState
					compact
					title="No inbound webhooks yet"
					description={capabilitiesStore.seerrIntegrationEnabled
						? 'Create a receiver URL so Silo, Seerr, or external scripts can notify Miru as soon as requests, issues, or libraries change.'
						: 'Create a receiver URL so Silo or external scripts can notify Miru as soon as requests, issues, or libraries change.'}
					action={{
						label: 'Add Inbound Webhook',
						onclick: openCreateModal
					}}
				/>
			</div>
		{:else}
			<div class={cn('divide-y divide-border transition-opacity duration-150', refreshing && 'opacity-65')}>
				{#each endpoints as endpoint (endpoint.id)}
					<InboundWebhookRow
						{endpoint}
						{servers}
						{encryptionKeyConfigured}
						confirmPulse={badgePulses.get(`inbound:${endpoint.id}`)}
						copied={clipboard.copiedKey === endpoint.id}
						toggling={togglingId === endpoint.id}
						menuItems={endpointMenuItems(endpoint)}
						bind:menuTriggerRef={menuTriggerRefs[endpoint.id]}
						onCopyUrl={() => copyReceiverUrl(endpoint)}
						onEdit={() => openEditModal(endpoint)}
					/>
				{/each}
			</div>
		{/if}
	</section>

	<InboundWebhookReceiptsCard
		bind:this={receiptsCardRef}
		{endpoints}
		onRefreshEndpoints={handleRefreshEndpoints}
	/>
</div>

{#if composerModal.Component}
	{@const InboundWebhookComposerModal = composerModal.Component}
	<InboundWebhookComposerModal
		bind:open={composerOpen}
		{editingEndpoint}
		initialClassifier={composerInitialPreset?.presetClassifier ?? null}
		initialHmacScheme={composerInitialPreset?.presetHmacScheme ?? null}
		initialTopics={composerInitialPreset?.presetTopics ?? null}
		{encryptionKeyConfigured}
		{availableClassifiers}
		uncopiedSecretWebhookName={uncopiedSecretName}
		{onOpenIntegrations}
		onOpenChange={(next) => {
			composerOpen = next;
			if (!next) composerInitialPreset = null;
		}}
		onCreated={handleEndpointCreated}
		onUpdated={handleEndpointUpdated}
		onCreatedCloseAutoFocus={() => secretBannerRef?.focusPrimary()}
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

<ConfirmDialog
	bind:open={rotateOpen}
	onOpenChange={(next) => {
		rotateOpen = next;
	}}
	id={`rotate-inbound-webhook-${rotateTarget?.id ?? 'none'}`}
	tone="warning"
	title={`Rotate secret for “${rotateTarget?.name ?? ''}”?`}
	target={rotateTarget ? `${rotateTarget.secretPrefix}…` : null}
	confirmLabel={uncopiedSecretName ? 'Replace secret & rotate' : 'Rotate secret'}
	busyLabel="Rotating…"
	returnFocusTo={rotateReturnFocusEl}
	skipReturnFocusOnConfirm
	onConfirmCloseAutoFocus={() => secretBannerRef?.focusPrimary()}
	onconfirm={handleConfirmRotate}
>
	{#snippet details()}
		<div class="flex flex-col gap-2.5 text-xs">
			<p class="text-fg-secondary text-pretty">
				A new secret will be generated and shown in an inline banner above the list. Any sender using the current secret will immediately receive HTTP 401 until updated.
			</p>
			{#if rotateTarget?.externalWebhookId}
				<div
					role="note"
					class="flex flex-col gap-2 rounded-lg border border-warning/40 bg-warning-soft px-3 py-2 text-fg-secondary"
				>
					<div class="flex items-start gap-2">
						<AlertTriangle class="mt-0.5 h-3.5 w-3.5 shrink-0 text-warning" aria-hidden="true" />
						<p class="text-pretty">
							<span class="font-heading font-semibold text-warning">Managed by Integrations:</span>
							rotating here only updates Miru’s local secret and breaks upstream delivery. Use
							<span class="font-heading font-semibold text-fg-primary">Admin → Integrations</span>
							to rotate or re-pair both sides together.
						</p>
					</div>
					{#if onOpenIntegrations}
						<div class="pl-5">
							<Button
								type="button"
								variant="outline"
								size="sm"
								onclick={() => {
									rotateOpen = false;
									onOpenIntegrations();
								}}
								class="min-h-11 bg-surface sm:min-h-7"
							>
								Open Integrations
							</Button>
						</div>
					{/if}
				</div>
			{/if}
			{#if uncopiedSecretName}
				<div
					role="alert"
					class="flex items-start gap-2 rounded-lg border border-warning/40 bg-warning-soft px-3 py-2 text-fg-secondary"
				>
					<AlertTriangle class="mt-0.5 h-3.5 w-3.5 shrink-0 text-warning" aria-hidden="true" />
					<p class="text-pretty">
						<span class="font-heading font-semibold text-warning">
							Uncopied secret for “{uncopiedSecretName}” will be lost.
						</span>
						Rotating now replaces the open secret banner permanently.
					</p>
				</div>
			{/if}
		</div>
	{/snippet}
</ConfirmDialog>

<ConfirmPopover
	bind:open={() => deleteOpen, handleDeleteOpenChange}
	onOpenChange={handleDeleteOpenChange}
	customAnchor={deleteTriggerEl}
	returnFocusTo={deleteReturnFocusEl}
	titleId={deleteTitleId}
	title={`Delete inbound webhook “${deleteTarget?.name ?? ''}”?`}
	description={deleteTarget?.externalWebhookId
		? `Removes this receiver URL and its receipt history from Miru, leaving the remote configuration active on the upstream server. To remove both sides together, use Admin → Integrations.`
		: `Miru stops accepting requests at this receiver URL and deletes its receipt history. Any sender calling “${deleteTarget?.name ?? ''}” will receive HTTP 401 immediately. This can’t be undone.`}
	confirmLabel="Delete webhook"
	busyLabel="Deleting…"
	busy={deleteBusy}
	error={deleteError}
	holdToConfirm
	onconfirm={() => void confirmDeleteEndpoint()}
/>
