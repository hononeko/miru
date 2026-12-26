<script lang="ts">
	import EyeOff from '@lucide/svelte/icons/eye-off';
	import ServerProviderGlyph from '$components/miru/ServerProviderGlyph.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import {
		getProviderBadgeLabel,
		hasDistinctProviderGlyph,
		normalizeProviderType
	} from '$lib/providers/core';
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
		/** Show a subtle trailing indicator when live tracking is turned off for this server profile */
		trackingOff?: boolean;
		class?: string;
	};

	let {
		serverId = null,
		serverType = null,
		serverName = null,
		compact = false,
		wrap = false,
		omitRedundantType = false,
		trackingOff = false,
		class: className = ''
	}: Props = $props();

	const resolvedServer = $derived(serversStore.byId(serverId));
	const resolvedType = $derived(normalizeProviderType(serverType ?? resolvedServer?.serverType));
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

	const typeLabel = $derived(getProviderBadgeLabel(resolvedType));
	const hasDistinctGlyph = $derived(hasDistinctProviderGlyph(resolvedType));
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
		<ServerProviderGlyph serverType={resolvedType} class="h-3 w-3 shrink-0 text-fg-secondary" />
		<span
			class={wrap ? 'min-w-0 break-words' : 'min-w-0 truncate'}
			title={trackingOff ? `${badgeLabel} · Tracking off` : wrap ? undefined : badgeLabel}
		>
			{badgeLabel}
		</span>
		{#if trackingOff}
			<EyeOff class="h-3 w-3 shrink-0 text-warning" aria-hidden="true" />
			<span class="sr-only">Tracking off</span>
		{/if}
	</Tag>
{/if}
