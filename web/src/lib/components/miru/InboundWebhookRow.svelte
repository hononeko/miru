<script lang="ts">
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import Check from '@lucide/svelte/icons/check';
	import Copy from '@lucide/svelte/icons/copy';
	import KeyRound from '@lucide/svelte/icons/key-round';
	import Lock from '@lucide/svelte/icons/lock';
	import Pencil from '@lucide/svelte/icons/pencil';
	import type { InboundWebhookEndpointDto } from '$api/types';
	import ActionMenu, { type ActionMenuItem } from '$components/ui/ActionMenu.svelte';
	import Button from '$components/ui/Button.svelte';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import Timestamp from '$components/ui/Timestamp.svelte';
	import { formatDisambiguatedServerName } from '$lib/serverLabels';
	import { cn } from '$lib/utils';
	import {
		composeInboundReceiverUrl,
		formatInboundAuthBadge,
		formatInboundClassifierLabel,
		formatInboundEventLabel,
		formatInboundSourceLabel,
		INBOUND_TOPIC_LABELS,
		splitCompactInboundReceiverUrl
	} from './inboundWebhookCatalog';
	import type { ScopeableServer } from './webhookCatalog';

	type Props = {
		endpoint: InboundWebhookEndpointDto;
		servers?: ReadonlyArray<ScopeableServer>;
		encryptionKeyConfigured: boolean;
		confirmPulse?: number;
		copied: boolean;
		toggling?: boolean;
		menuItems: ActionMenuItem[];
		menuTriggerRef?: HTMLButtonElement | null;
		onCopyUrl: () => void;
		onEdit: () => void;
	};

	let {
		endpoint,
		servers = [],
		encryptionKeyConfigured,
		confirmPulse = 0,
		copied,
		toggling = false,
		menuItems,
		menuTriggerRef = $bindable<HTMLButtonElement | null | undefined>(),
		onCopyUrl,
		onEdit
	}: Props = $props();

	const fullReceiverUrl = $derived(
		composeInboundReceiverUrl(endpoint.receiverPath, endpoint.receiverBaseUrl ?? undefined)
	);
	const compactMobileUrlParts = $derived(splitCompactInboundReceiverUrl(fullReceiverUrl));

	function handleCopyUrlSelection(event: ClipboardEvent) {
		if (!event.clipboardData) return;
		event.preventDefault();
		event.clipboardData.setData('text/plain', fullReceiverUrl);
	}
	const authBadge = $derived(formatInboundAuthBadge(endpoint));
	const sourceLabel = $derived.by(() => {
		if (endpoint.sourceInstanceId && servers.length > 0) {
			const matched = servers.find((srv) => srv.id === endpoint.sourceInstanceId);
			if (matched) {
				return `Source: ${formatDisambiguatedServerName(matched, servers)}`;
			}
		}
		return formatInboundSourceLabel(endpoint.sourceType, endpoint.sourceInstanceId);
	});
	const showClassifierTag = $derived(
		endpoint.classifierKey !== 'generic' &&
			(!endpoint.sourceType ||
				endpoint.sourceType.toLowerCase() !== endpoint.classifierKey.toLowerCase())
	);
	const formattedLastEvent = $derived(formatInboundEventLabel(endpoint.lastEventLabel));
	const hmacKeyMissing = $derived(
		endpoint.authMode === 'hmac_sha256' && !encryptionKeyConfigured
	);
</script>

<div class="flex flex-col gap-3 px-4 py-3.5 lg:flex-row lg:items-start lg:justify-between">
	<div class="min-w-0 flex-1">
		<div class="flex min-w-0 flex-wrap items-center gap-1.5">
			<h3 class="min-w-0 break-words font-heading text-sm font-semibold text-fg-primary [overflow-wrap:anywhere]">
				{endpoint.name}
			</h3>
			<span
				aria-busy={toggling || undefined}
				class={cn('inline-flex items-center', toggling && 'opacity-60 transition-opacity')}
			>
				<StatusBadge tone={endpoint.enabled ? 'success' : 'neutral'} {confirmPulse}>
					{toggling ? (endpoint.enabled ? 'Disabling…' : 'Enabling…') : endpoint.enabled ? 'Enabled' : 'Disabled'}
				</StatusBadge>
			</span>
			<Tag tone="neutral" class="max-w-full min-w-0">
				{#if endpoint.authMode === 'hmac_sha256'}
					<Lock class="h-3 w-3 shrink-0" aria-hidden="true" />
				{:else}
					<KeyRound class="h-3 w-3 shrink-0" aria-hidden="true" />
				{/if}
				<span class="truncate" title={authBadge}>{authBadge}</span>
			</Tag>
			{#if endpoint.externalWebhookId}
				<Tag tone="primary">Auto-configured</Tag>
			{/if}
			{#if hmacKeyMissing}
				<Tag tone="warning">
					<AlertTriangle class="h-3 w-3 shrink-0" aria-hidden="true" />
					Key missing
				</Tag>
			{/if}
		</div>

		<div class="mt-2 flex max-w-3xl items-center gap-2 rounded-xl bg-elevated/55 p-1.5 pl-3">
			<code
				title={fullReceiverUrl}
				oncopy={handleCopyUrlSelection}
				class="block min-w-0 flex-1 overflow-hidden font-mono text-xs text-fg-secondary"
			>
				<span class="sr-only select-all sm:not-sr-only sm:block sm:truncate">{fullReceiverUrl}</span>
				<span aria-hidden="true" class="inline-flex w-full min-w-0 items-center select-none sm:hidden">
					{#if compactMobileUrlParts.tail}
						<span class="min-w-0 truncate">{compactMobileUrlParts.prefix}</span><span class="shrink-0">{compactMobileUrlParts.tail}</span>
					{:else}
						<span class="min-w-0 truncate">{compactMobileUrlParts.prefix}</span>
					{/if}
				</span>
			</code>
			<Button
				type="button"
				variant="outline"
				size="sm"
				aria-label={copied ? `Copied URL for ${endpoint.name}` : `Copy URL for ${endpoint.name}`}
				onclick={onCopyUrl}
				class="min-h-11 shrink-0 rounded-md bg-surface sm:h-7 sm:min-h-7 sm:px-2"
			>
				{#if copied}
					<Check class="h-3 w-3 text-success" aria-hidden="true" />
					<span class="text-success">Copied</span>
				{:else}
					<Copy class="h-3 w-3" aria-hidden="true" />
					<span>Copy URL</span>
				{/if}
			</Button>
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
				{#if formattedLastEvent}
					<span aria-hidden="true">·</span>
					<span class="break-words text-fg-secondary">Last event: {formattedLastEvent}</span>
				{/if}
			{:else}
				<span>Never received</span>
			{/if}
			{#if showClassifierTag}
				<span aria-hidden="true">·</span>
				<span>Classifier: <span class="text-fg-secondary">{formatInboundClassifierLabel(endpoint.classifierKey)}</span></span>
			{/if}
			{#if sourceLabel}
				<span aria-hidden="true">·</span>
				<span class="break-words text-fg-secondary">{sourceLabel}</span>
			{/if}
		</p>

		{#if hmacKeyMissing}
			<p class="mt-1.5 flex items-center gap-1.5 text-xs text-warning text-pretty">
				<AlertTriangle class="h-3.5 w-3.5 shrink-0" aria-hidden="true" />
				<span>
					HMAC deliveries return HTTP 401 until
					<code class="font-mono text-fg-primary">MIRU_ENCRYPTION_KEY</code> is configured.
				</span>
			</p>
		{/if}
	</div>

	<div class="flex shrink-0 items-center gap-1.5">
		<Button variant="outline" size="sm" onclick={onEdit} class="min-h-11 sm:min-h-8">
			<Pencil class="h-3.5 w-3.5" aria-hidden="true" />
			Edit
		</Button>
		<ActionMenu
			label={`More actions for ${endpoint.name}`}
			items={menuItems}
			bind:triggerRef={menuTriggerRef}
			class="h-11 w-11 sm:h-8 sm:w-8"
		/>
	</div>
</div>
