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
		/** Omit redundant `PLEX · ` / `JELLYFIN · ` prefix when the type glyph is shown and the name already includes the server type */
		omitRedundantType?: boolean;
		class?: string;
	};

	let {
		serverId = null,
		serverType = null,
		serverName = null,
		compact = false,
		wrap = false,
		omitRedundantType = false,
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
	const hasDistinctGlyph = $derived(
		resolvedType === 'plex' ||
			resolvedType === 'jellyfin' ||
			resolvedType === 'silo' ||
			resolvedType === 'navidrome' ||
			resolvedType === 'opensubsonic' ||
			resolvedType === 'dispatcharr' ||
			resolvedType === 'nodecasttv'
	);
	const nameIncludesType = $derived.by(() => {
		if (!resolvedName || !resolvedType) return false;
		const escaped = resolvedType.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
		return new RegExp(`\\b${escaped}\\b`, 'i').test(resolvedName);
	});
	const badgeLabel = $derived.by(() => {
		const base =
			resolvedName && !compact
				? omitRedundantType && hasDistinctGlyph && nameIncludesType
					? resolvedName
					: `${typeLabel} · ${resolvedName}`
				: typeLabel;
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
		{:else if resolvedType === 'silo'}
			<svg
				viewBox="0 0 16 16"
				aria-hidden="true"
				data-server-glyph="silo"
				class="h-3 w-3 shrink-0 text-fg-secondary"
			>
				<path
					d="M8 2.2c2.9 0 5 1 5 2.3v7c0 1.3-2.1 2.3-5 2.3s-5-1-5-2.3v-7c0-1.3 2.1-2.3 5-2.3Zm0 1.4c-2.2 0-3.6.6-3.6.9s1.4.9 3.6.9 3.6-.6 3.6-.9-1.4-.9-3.6-.9Zm-3.6 3v1.6c.9.5 2.2.8 3.6.8s2.7-.3 3.6-.8V6.6c-.9.5-2.2.8-3.6.8s-2.7-.3-3.6-.8Zm0 3.2v1.7c0 .3 1.4.9 3.6.9s3.6-.6 3.6-.9V9.8c-.9.5-2.2.8-3.6.8s-2.7-.3-3.6-.8Z"
					fill="currentColor"
				/>
			</svg>
		{:else if resolvedType === 'navidrome'}
			<svg
				viewBox="0 0 16 16"
				aria-hidden="true"
				data-server-glyph="navidrome"
				class="h-3 w-3 shrink-0 text-fg-secondary"
			>
				<circle cx="8" cy="8" r="5.6" fill="none" stroke="currentColor" stroke-width="1.5" />
				<circle cx="8" cy="8" r="2.2" fill="none" stroke="currentColor" stroke-width="1.4" />
				<circle cx="8" cy="8" r="0.8" fill="currentColor" />
			</svg>
		{:else if resolvedType === 'opensubsonic'}
			<svg
				viewBox="0 0 16 16"
				aria-hidden="true"
				data-server-glyph="opensubsonic"
				class="h-3 w-3 shrink-0 text-fg-secondary"
			>
				<path
					d="M6.2 12.1a1.8 1.8 0 1 1-1.8-1.8c.3 0 .6.1.8.2V4.7l6.8-1.7v7.5a1.8 1.8 0 1 1-1.8-1.8c.3 0 .6.1.8.2V5.3L6.2 6.5v5.6Z"
					fill="currentColor"
				/>
			</svg>
		{:else if resolvedType === 'dispatcharr'}
			<svg
				viewBox="0 0 16 16"
				aria-hidden="true"
				data-server-glyph="dispatcharr"
				class="h-3 w-3 shrink-0 text-fg-secondary"
			>
				<path
					d="M5.2 2.4 8 5.2l2.8-2.8M3 5.5h10a1 1 0 0 1 1 1v6a1 1 0 0 1-1 1H3a1 1 0 0 1-1-1v-6a1 1 0 0 1 1-1Z"
					fill="none"
					stroke="currentColor"
					stroke-width="1.5"
					stroke-linecap="round"
					stroke-linejoin="round"
				/>
				<path d="M6.6 8.1 10 9.5l-3.4 1.4V8.1Z" fill="currentColor" />
			</svg>
		{:else if resolvedType === 'nodecasttv'}
			<svg
				viewBox="0 0 16 16"
				aria-hidden="true"
				data-server-glyph="nodecasttv"
				class="h-3 w-3 shrink-0 text-fg-secondary"
			>
				<path
					d="M3.2 12.8a1.2 1.2 0 1 0 0-2.4 1.2 1.2 0 0 0 0 2.4Zm0-4.4a4.4 4.4 0 0 1 4.4 4.4M3.2 4.8a8 8 0 0 1 8 8"
					fill="none"
					stroke="currentColor"
					stroke-width="1.5"
					stroke-linecap="round"
				/>
				<circle cx="3.2" cy="11.6" r="1.1" fill="currentColor" />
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
