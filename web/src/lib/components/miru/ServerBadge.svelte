<script lang="ts">
	import Badge from '$components/ui/Badge.svelte';
	import { serversStore } from '$stores/servers.svelte';
	import { cn } from '$lib/utils';

	type Props = {
		serverId?: string | null;
		serverType?: string | null;
		serverName?: string | null;
		compact?: boolean;
		class?: string;
	};

	let {
		serverId = null,
		serverType = null,
		serverName = null,
		compact = false,
		class: className = ''
	}: Props = $props();

	const resolvedServer = $derived(serversStore.byId(serverId));
	const resolvedType = $derived((serverType ?? resolvedServer?.serverType ?? '').trim().toLowerCase());
	const resolvedName = $derived((serverName ?? resolvedServer?.name ?? '').trim());
	const isDisconnected = $derived(resolvedServer !== null && !resolvedServer.configured);

	const typeLabel = $derived(resolvedType ? resolvedType.toUpperCase() : 'MEDIA');
	const badgeLabel = $derived.by(() => {
		const base = resolvedName && !compact ? `${typeLabel} · ${resolvedName}` : typeLabel;
		return isDisconnected ? `${base} · Disconnected` : base;
	});
	const tone = $derived.by(() => {
		if (isDisconnected) return 'neutral' as const;
		if (resolvedType === 'jellyfin') return 'cyan' as const;
		if (resolvedType === 'plex') return 'primary' as const;
		return 'neutral' as const;
	});
</script>

{#if resolvedType || resolvedName}
	<!-- A long server name truncates inside the badge instead of pushing its neighbours out -->
	<Badge {tone} mono class={cn('max-w-full min-w-0', className)}>
		<span class="min-w-0 truncate" title={badgeLabel}>{badgeLabel}</span>
	</Badge>
{/if}
