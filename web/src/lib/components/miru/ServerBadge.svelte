<script lang="ts">
	import Tag from '$components/ui/Tag.svelte';
	import { formatDisambiguatedServerName } from '$lib/serverLabels';
	import { serversStore } from '$stores/servers.svelte';
	import { cn } from '$lib/utils';

	type Props = {
		serverId?: string | null;
		serverType?: string | null;
		serverName?: string | null;
		compact?: boolean;
		wrap?: boolean;
		class?: string;
	};

	let {
		serverId = null,
		serverType = null,
		serverName = null,
		compact = false,
		wrap = false,
		class: className = ''
	}: Props = $props();

	const resolvedServer = $derived(serversStore.byId(serverId));
	const resolvedType = $derived((serverType ?? resolvedServer?.serverType ?? '').trim().toLowerCase());
	const resolvedRawName = $derived((serverName ?? resolvedServer?.name ?? '').trim());
	const resolvedName = $derived.by(() => {
		if (!resolvedRawName) return '';
		if (!resolvedServer) return resolvedRawName;
		if (resolvedRawName === resolvedServer.name.trim()) {
			return serversStore.disambiguatedNamesById.get(resolvedServer.id) ?? resolvedRawName;
		}
		return formatDisambiguatedServerName(
			{ id: resolvedServer.id, slug: resolvedServer.slug, name: resolvedRawName },
			serversStore.servers
		);
	});
	const isDisconnected = $derived(resolvedServer !== null && !resolvedServer.configured);

	const typeLabel = $derived(resolvedType ? resolvedType.toUpperCase() : 'MEDIA');
	const badgeLabel = $derived.by(() => {
		const base = resolvedName && !compact ? `${typeLabel} · ${resolvedName}` : typeLabel;
		return isDisconnected ? `${base} · Disconnected` : base;
	});
</script>

{#if resolvedType || resolvedName}
	<!-- Servers are equal peers: neutral chip with a distinct type glyph, never action orange or status colour -->
	<Tag
		tone="neutral"
		class={cn('max-w-full min-w-0', wrap && 'whitespace-normal', className)}
	>
		{#if resolvedType === 'plex'}
			<svg
				viewBox="0 0 16 16"
				aria-hidden="true"
				data-server-glyph="plex"
				class="h-3 w-3 shrink-0 text-fg-secondary"
			>
				<path d="M5 2.5h3.2L12.5 8l-4.3 5.5H5L9.3 8 5 2.5Z" fill="currentColor" />
			</svg>
		{:else if resolvedType === 'jellyfin'}
			<svg
				viewBox="0 0 16 16"
				aria-hidden="true"
				data-server-glyph="jellyfin"
				class="h-3 w-3 shrink-0 text-fg-secondary"
			>
				<path
					d="M8 2.2c-1.5 0-5.4 7.1-4.7 8.6.7 1.5 8.7 1.5 9.4 0 .7-1.5-3.2-8.6-4.7-8.6Zm0 3.3c.7 0 2.5 3.3 2.2 4-.3.7-4.1.7-4.4 0-.3-.7 1.5-4 2.2-4Z"
					fill="currentColor"
					fill-rule="evenodd"
				/>
			</svg>
		{:else}
			<svg
				viewBox="0 0 16 16"
				aria-hidden="true"
				data-server-glyph="generic"
				class="h-3 w-3 shrink-0 text-fg-secondary"
			>
				<rect x="2.5" y="3" width="11" height="4" rx="1" fill="none" stroke="currentColor" stroke-width="1.5" />
				<rect x="2.5" y="9" width="11" height="4" rx="1" fill="none" stroke="currentColor" stroke-width="1.5" />
			</svg>
		{/if}
		<span class={wrap ? 'min-w-0 break-words' : 'min-w-0 truncate'} title={wrap ? undefined : badgeLabel}>
			{badgeLabel}
		</span>
	</Tag>
{/if}
