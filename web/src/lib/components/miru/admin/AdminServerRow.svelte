<script lang="ts" module>
	import type { AdminServerStatusDto, PlexCredentialSource } from '$api/types';

	export function isEnvManagedServer(server: AdminServerStatusDto): boolean {
		return server.envManaged || server.credentialSource === 'ENV_OVERRIDE';
	}
</script>

<script lang="ts">
	import Check from '@lucide/svelte/icons/check';
	import Copy from '@lucide/svelte/icons/copy';
	import FolderCog from '@lucide/svelte/icons/folder-cog';
	import Link2 from '@lucide/svelte/icons/link-2';
	import Pencil from '@lucide/svelte/icons/pencil';
	import Plug from '@lucide/svelte/icons/plug';
	import Trash2 from '@lucide/svelte/icons/trash-2';
	import Unplug from '@lucide/svelte/icons/unplug';
	import type { MediaServerProviderDescriptorDto } from '$api/types';
	import ServerBadge from '$components/miru/ServerBadge.svelte';
	import ActionMenu, { type ActionMenuItem } from '$components/ui/ActionMenu.svelte';
	import Button from '$components/ui/Button.svelte';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import { formatCount } from '$lib/format/numbers';
	import {
		getProviderConnectLabel,
		isBuiltInProvider,
		normalizeProviderType
	} from '$lib/providers/registry';
	import { cn } from '$lib/utils';

	type Props = {
		server: AdminServerStatusDto;
		availableProviders: ReadonlyArray<MediaServerProviderDescriptorDto>;
		encryptionKeyConfigured: boolean;
		atServerLimit: boolean;
		maxServers: number;
		copiedTautulliServerId: string | null;
		onCopyTautulliBasePath: (server: AdminServerStatusDto) => void;
		onReconnect: (server: AdminServerStatusDto) => void;
		onManageLibraries: (server: AdminServerStatusDto) => void;
		onOpenIntegrations?: (server: AdminServerStatusDto) => void;
		onEdit: (server: AdminServerStatusDto) => void;
		onDisconnect: (server: AdminServerStatusDto) => void;
		onRemove: (server: AdminServerStatusDto) => void;
	};

	let {
		server: srv,
		availableProviders,
		encryptionKeyConfigured,
		atServerLimit,
		maxServers,
		copiedTautulliServerId,
		onCopyTautulliBasePath,
		onReconnect,
		onManageLibraries,
		onOpenIntegrations,
		onEdit,
		onDisconnect,
		onRemove
	}: Props = $props();

	function canReconnectServer(target: AdminServerStatusDto): boolean {
		const type = normalizeProviderType(target.serverType);
		if (isBuiltInProvider(type)) return true;
		return availableProviders.some((p) => normalizeProviderType(p.serverType) === type);
	}

	function credentialSourceLabel(source: PlexCredentialSource): string {
		switch (source) {
			case 'ENV_OVERRIDE':
				return 'Env-managed';
			case 'STORED_ENCRYPTED':
				return 'Encrypted';
			case 'NOT_CONFIGURED':
				return 'Not configured';
		}
	}

	function websocketReadinessBadge(target: AdminServerStatusDto): {
		tone: 'success' | 'warning' | 'danger' | 'accent' | 'neutral';
		label: string;
	} | null {
		if (!target.configured) return null;
		if (target.capabilities?.supportsRealtime === false) {
			return { tone: 'neutral', label: 'Polling only' };
		}
		if (!target.websocketEnabled) return { tone: 'neutral', label: 'Polling only' };
		const st = target.websocketState.toUpperCase();
		if (st === 'CONNECTED') return { tone: 'success', label: 'Live updates' };
		if (st === 'CONNECTING' || st === 'RECONNECTING') {
			const isInitialOrHealthyHandshake =
				(!target.reachable && target.lastCheckedAtMs == null) ||
				(target.reachable && st === 'CONNECTING');
			return {
				tone: isInitialOrHealthyHandshake ? 'accent' : 'warning',
				label: st === 'CONNECTING' ? 'Connecting live' : 'Reconnecting live'
			};
		}
		if (st === 'BACKOFF') return { tone: 'danger', label: 'Retry paused' };
		return { tone: 'neutral', label: 'Live paused' };
	}

	function serverConnectionBadge(target: AdminServerStatusDto): {
		tone: 'success' | 'warning' | 'accent' | 'neutral';
		label: string;
	} {
		if (target.reachable) return { tone: 'success', label: 'Connected' };
		if (target.configured && target.lastCheckedAtMs == null) {
			return { tone: 'accent', label: 'Checking…' };
		}
		if (target.configured) return { tone: 'warning', label: 'Unreachable' };
		if (target.id !== null && target.id !== undefined) {
			return { tone: 'neutral', label: 'Disconnected' };
		}
		return { tone: 'neutral', label: 'Not configured' };
	}

	function serverConnectingState(target: AdminServerStatusDto): {
		label: string;
		ariaLabel: string;
		barTone: 'accent' | 'warning';
	} | null {
		if (!target.configured) return null;
		if (!target.reachable && target.lastCheckedAtMs == null) {
			return {
				label: target.statusMessage?.trim() || 'Checking connectivity…',
				ariaLabel: `Checking connection to ${target.name}`,
				barTone: 'accent'
			};
		}
		const ws = target.websocketState.toUpperCase();
		if (
			target.capabilities?.supportsRealtime !== false &&
			target.websocketEnabled &&
			(ws === 'CONNECTING' || ws === 'RECONNECTING')
		) {
			return {
				label: target.reachable
					? 'Connecting live updates…'
					: target.statusMessage?.trim() || 'Attempting to reconnect…',
				ariaLabel: target.reachable
					? `Connecting live updates for ${target.name}`
					: `Reconnecting to ${target.name}`,
				barTone: target.reachable ? 'accent' : 'warning'
			};
		}
		return null;
	}

	const wsBadge = $derived(websocketReadinessBadge(srv));
	const connBadge = $derived(serverConnectionBadge(srv));
	const mergeHealthyBadges = $derived(
		connBadge.tone === 'success' && wsBadge?.tone === 'success'
	);
	const connectingState = $derived(serverConnectingState(srv));
	const envManaged = $derived(isEnvManagedServer(srv));
	const reconnectable = $derived(canReconnectServer(srv));
	const showInlineRemove = $derived(
		!envManaged && !srv.configured && !reconnectable && Boolean(srv.canRemove && srv.id)
	);
	const reconnectBlockedByLimit = $derived(!srv.configured && atServerLimit);
	const tautulliCopyKey = $derived(srv.id ?? srv.slug ?? srv.name);
	const reconnectLabel = $derived(
		getProviderConnectLabel(srv.serverType, srv.configured, availableProviders)
	);

	const overflowItems = $derived.by((): ActionMenuItem[] => {
		if (!srv.id) return [];
		const items: ActionMenuItem[] = [];
		if (srv.capabilities?.supportsLibraries !== false) {
			items.push({
				id: 'manage-libraries',
				label: 'Manage libraries…',
				icon: FolderCog,
				opensDialog: true,
				onselect: () => onManageLibraries(srv)
			});
		}
		if (
			onOpenIntegrations &&
			srv.configured &&
			(srv.capabilities?.supportsMediaRequests || srv.capabilities?.supportsReportedIssues)
		) {
			items.push({
				id: 'integrations',
				label: 'Integrations & webhook…',
				icon: Plug,
				onselect: () => onOpenIntegrations(srv)
			});
		}
		if (envManaged) return items;
		items.push({
			id: 'edit-server',
			label: 'Edit server',
			icon: Pencil,
			separatorBefore: items.length > 0,
			opensDialog: true,
			onselect: () => onEdit(srv)
		});
		if (srv.canDisconnect) {
			items.push({
				id: 'disconnect',
				label: 'Disconnect',
				icon: Unplug,
				separatorBefore: true,
				opensDialog: true,
				onselect: () => onDisconnect(srv)
			});
		}
		if (srv.canRemove && !showInlineRemove) {
			items.push({
				id: 'remove',
				label: 'Remove',
				icon: Trash2,
				tone: 'danger',
				separatorBefore: true,
				opensDialog: true,
				onselect: () => onRemove(srv)
			});
		}
		return items;
	});
</script>

<div
	data-testid="admin-server-row"
	data-server-id={srv.id ?? undefined}
	class="flex flex-col gap-3 px-4 py-3.5 sm:flex-row sm:items-center sm:justify-between"
>
	<div class="min-w-0 flex-1">
		<div class="flex flex-wrap items-center gap-1.5">
			<p class="font-heading text-sm font-semibold text-fg-primary">
				{srv.name}
			</p>
			<ServerBadge serverType={srv.serverType} compact />
			{#if mergeHealthyBadges && wsBadge}
				<StatusBadge tone="success">
					<span>{connBadge.label}</span>
					<span aria-hidden="true" class="opacity-60">·</span>
					<span>{wsBadge.label}</span>
				</StatusBadge>
			{:else}
				<StatusBadge tone={connBadge.tone}>
					{connBadge.label}
				</StatusBadge>
				{#if wsBadge}
					<StatusBadge tone={wsBadge.tone}>{wsBadge.label}</StatusBadge>
				{/if}
			{/if}
			{#if envManaged}
				<Tag tone="primary">
					{srv.envKey ? `Env-managed · ${srv.envKey}` : 'Env-managed'}
				</Tag>
			{/if}
			{#if srv.allowSelfLinking}
				<Tag tone="accent">Self-linking</Tag>
			{/if}
		</div>
		{#if srv.slug || !envManaged}
			<p class="mt-1 flex flex-wrap items-center gap-x-1.5 gap-y-0.5 text-xs text-fg-muted">
				{#if srv.slug}
					<span data-testid="server-slug" class="font-mono text-fg-secondary">{srv.slug}</span>
				{/if}
				{#if srv.slug && !envManaged}
					<span aria-hidden="true">·</span>
				{/if}
				{#if !envManaged}
					<span>{credentialSourceLabel(srv.credentialSource)}</span>
				{/if}
			</p>
		{/if}
		{#if srv.baseUrl}
			<p
				class="mt-1 truncate font-mono text-xs text-fg-muted"
				title={srv.machineId ? `${srv.baseUrl} · ID ${srv.machineId}` : srv.baseUrl}
			>
				{#if srv.externalUrl}
					<span class="font-sans font-medium text-fg-secondary">Internal:</span>
				{/if}
				{srv.baseUrl}
			</p>
			{#if srv.externalUrl}
				<p class="mt-0.5 truncate font-mono text-xs text-fg-muted" title={srv.externalUrl}>
					<span class="font-sans font-medium text-fg-secondary">External:</span>
					{srv.externalUrl}
				</p>
			{/if}
		{:else if srv.externalUrl}
			<p class="mt-1 truncate font-mono text-xs text-fg-muted" title={srv.externalUrl}>
				<span class="font-sans font-medium text-fg-secondary">External:</span>
				{srv.externalUrl}
			</p>
		{/if}
		{#if srv.tautulliBasePath}
			<div class="mt-1.5 flex flex-wrap items-center gap-1.5 text-xs text-fg-muted">
				<span class="font-sans font-medium text-fg-secondary">Tautulli base path:</span>
				<code
					data-testid="server-tautulli-base-path"
					class="rounded bg-elevated px-1.5 py-0.5 font-mono text-xs text-fg-primary"
				>
					{srv.tautulliBasePath}
				</code>
				<button
					type="button"
					onclick={() => onCopyTautulliBasePath(srv)}
					aria-label={`Copy Tautulli base path for ${srv.name}`}
					class="inline-flex min-h-6 cursor-pointer items-center gap-1 rounded-md border border-border px-2 py-0.5 font-heading text-xs font-medium text-fg-secondary transition-colors hover:border-border-strong hover:bg-elevated hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
				>
					<span aria-hidden="true" class="miru-icon-swap h-3 w-3">
						<span
							class="miru-icon-swap-layer"
							data-active={copiedTautulliServerId === tautulliCopyKey ? 'true' : 'false'}
						>
							<Check class="h-3 w-3 text-success" />
						</span>
						<span
							class="miru-icon-swap-layer"
							data-active={copiedTautulliServerId !== tautulliCopyKey ? 'true' : 'false'}
						>
							<Copy class="h-3 w-3" />
						</span>
					</span>
					<span class={copiedTautulliServerId === tautulliCopyKey ? 'text-success' : ''}>
						{copiedTautulliServerId === tautulliCopyKey ? 'Copied' : 'Copy'}
					</span>
				</button>
			</div>
		{/if}
		{#if srv.id && srv.capabilities?.supportsLibraries !== false && (srv.excludedLibraryCount ?? 0) > 0}
			<p class="mt-1 flex flex-wrap items-center gap-1.5 text-xs text-fg-secondary">
				<span class="font-mono tabular-nums">
					{formatCount(srv.excludedLibraryCount ?? 0, 'library excluded', 'libraries excluded')}
				</span>
				<span aria-hidden="true" class="text-fg-muted">·</span>
				<button
					type="button"
					onclick={() => onManageLibraries(srv)}
					class="cursor-pointer font-heading text-xs font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
				>
					Manage
				</button>
			</p>
		{/if}
		{#if connectingState}
			<div
				data-testid="server-connecting-indicator"
				class="mt-2.5 flex flex-col gap-1.5"
			>
				<p class="text-xs leading-snug text-pretty break-words text-fg-secondary">
					{connectingState.label}
				</p>
				<div
					role="progressbar"
					aria-label={connectingState.ariaLabel}
					class="relative h-1.5 w-full max-w-xs overflow-hidden rounded-full bg-elevated ring-1 ring-inset ring-border/70"
				>
					<div
						class={cn(
							'h-full w-2/5 rounded-full animate-indeterminate motion-reduce:w-full motion-reduce:opacity-65',
							connectingState.barTone === 'warning' ? 'bg-warning' : 'bg-accent'
						)}
					></div>
				</div>
			</div>
		{:else if srv.statusMessage && !srv.reachable}
			<p class="mt-1.5 text-xs leading-snug text-pretty break-words text-fg-secondary">
				{srv.statusMessage}
			</p>
		{/if}
	</div>
	{#if !envManaged || overflowItems.length > 0}
		<div class="flex shrink-0 items-center gap-1.5">
			{#if !envManaged && reconnectable}
				<Button
					variant={srv.configured ? 'outline' : 'secondary'}
					size="sm"
					disabled={!encryptionKeyConfigured || reconnectBlockedByLimit}
					title={!encryptionKeyConfigured
						? 'MIRU_ENCRYPTION_KEY must be configured (>= 32 characters)'
						: reconnectBlockedByLimit
							? `Miru monitors up to ${maxServers} servers`
							: undefined}
					onclick={() => onReconnect(srv)}
				>
					<Link2 class="h-3.5 w-3.5" />
					{reconnectLabel}
				</Button>
			{:else if !envManaged && srv.canRemove && srv.id}
				<Button
					variant="destructive"
					size="sm"
					onclick={() => onRemove(srv)}
				>
					<Trash2 class="h-3.5 w-3.5" />
					Remove
				</Button>
			{/if}
			{#if overflowItems.length > 0}
				<ActionMenu
					label={`More actions for ${srv.name}`}
					items={overflowItems}
				/>
			{/if}
		</div>
	{/if}
</div>
