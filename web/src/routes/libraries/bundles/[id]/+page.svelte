<script lang="ts">
	import { page } from '$app/state';
	import Layers from '@lucide/svelte/icons/layers';
	import Lock from '@lucide/svelte/icons/lock';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type { LibraryBundleDetailResponse, RecentMediaItemResponse } from '$api/types';
	import LibraryBundleDetail from '$components/miru/LibraryBundleDetail.svelte';
	import ServerBadge from '$components/miru/ServerBadge.svelte';
	import UnlinkedUserEmptyState from '$components/miru/UnlinkedUserEmptyState.svelte';
	import BackLink from '$components/ui/BackLink.svelte';
	import EmptyState from '$components/ui/EmptyState.svelte';
	import PageHeader from '$components/ui/PageHeader.svelte';
	import { createMiruQuery, queryKeys } from '$lib/query/createMiruQuery.svelte';
	import { authStore } from '$stores/auth.svelte';
	import { cn, formatBytes, formatCount } from '$lib/utils';

	interface BundleDetailSnapshot {
		bundle: LibraryBundleDetailResponse;
		recentItems: RecentMediaItemResponse[];
	}

	const bundleId = $derived(page.params.id ?? '');
	const requestedTab = $derived<'overview' | 'hygiene'>(
		page.url.searchParams.get('tab') === 'hygiene' ? 'hygiene' : 'overview'
	);

	const bundleQuery = createMiruQuery<BundleDetailSnapshot>(() => {
		const id = bundleId;
		return {
			key: id ? queryKeys.libraryBundle(id) : null,
			enabled: !authStore.isUnlinkedUser && Boolean(id),
			keepPreviousData: (prev, next) => prev === next,
			clearOnError: true,
			fallbackError: 'Failed to load library bundle',
			fetcher: async (signal) => {
				const [detailRes, recentRes] = await Promise.all([
					api.GET('/api/v1/libraries/bundles/{id}', {
						params: { path: { id } },
						signal
					}),
					api.GET('/api/v1/libraries/bundles/{id}/recent', {
						params: {
							path: { id },
							query: { limit: 12 }
						},
						signal
					})
				]);
				return {
					bundle: unwrap(detailRes),
					recentItems: unwrap(recentRes).items
				};
			}
		};
	});

	const bundle = $derived(bundleQuery.data?.bundle ?? null);
	const recentItems = $derived(bundleQuery.data?.recentItems ?? []);
	const loading = $derived(bundleQuery.loading);
	const refreshing = $derived(bundleQuery.refreshing);
	const error = $derived(bundleQuery.error);
	const accessDenied = $derived(
		bundleQuery.errorObject instanceof MiruApiError &&
			(bundleQuery.errorObject.status === 403 || bundleQuery.errorObject.status === 404)
	);

	const bundleSubtitle = $derived.by(() => {
		if (!bundle) return '';
		const parts: string[] = [];
		switch (bundle.sectionType.toLowerCase()) {
			case 'movie':
				parts.push(formatCount(bundle.itemCount, 'movie', 'movies'));
				break;
			case 'show':
				parts.push(formatCount(bundle.itemCount, 'show', 'shows'));
				if (bundle.leafCount > 0) parts.push(formatCount(bundle.leafCount, 'episode', 'episodes'));
				break;
			case 'artist':
				parts.push(formatCount(bundle.itemCount, 'artist', 'artists'));
				if (bundle.childCount > 0) parts.push(formatCount(bundle.childCount, 'album', 'albums'));
				if (bundle.leafCount > 0) parts.push(formatCount(bundle.leafCount, 'track', 'tracks'));
				break;
			default:
				parts.push(formatCount(bundle.itemCount, 'item', 'items'));
				break;
		}
		parts.push(`${formatBytes(bundle.totalSizeBytes)} deduplicated`);
		parts.push(`across ${formatCount(bundle.members.length, 'server', 'servers')}`);
		return parts.join(' · ');
	});

	function memberHref(serverId: string, sectionKey: string): string {
		const params = new URLSearchParams({ serverId });
		return `/libraries/${encodeURIComponent(sectionKey)}?${params.toString()}`;
	}
</script>

<svelte:head>
	<title>{bundle ? `${bundle.name} · Library Bundle · Miru` : 'Library Bundle · Miru'}</title>
</svelte:head>

<div class="flex flex-col gap-5">
	<BackLink href="/libraries" label="Libraries" />

	{#if authStore.isUnlinkedUser}
		<UnlinkedUserEmptyState context="shared libraries" />
	{:else if loading && !bundle}
		<div class="rounded-xl border border-border bg-surface p-10 text-center text-xs text-fg-muted shadow-xs dark:shadow-none">
			Loading library bundle…
		</div>
	{:else if accessDenied}
		<div role="alert">
			<EmptyState
				icon={Lock}
				title="Library bundle unavailable"
				description="This bundle does not exist, has fewer than two active servers, or is not shared with your account."
				action={{ label: 'Return to Libraries', href: '/libraries' }}
			/>
		</div>
	{:else if error}
		<div role="alert" class="rounded-xl border border-danger/50 bg-danger-soft px-4 py-3 text-xs text-danger">
			{error}
		</div>
	{:else if bundle}
		<div class={cn('flex flex-col gap-5 transition-opacity duration-150', refreshing && 'opacity-65')}>
			<PageHeader title={bundle.name} subtitle={bundleSubtitle}>
				{#snippet badges()}
					<div class="flex flex-wrap items-center gap-1.5">
						<span class="inline-flex h-7 w-7 items-center justify-center rounded-md bg-cyan-soft text-cyan-hi" aria-hidden="true">
							<Layers class="h-3.5 w-3.5" />
						</span>
						{#each bundle.members as member (`${member.serverId}:${member.sectionKey}`)}
							<a
								href={memberHref(member.serverId, member.sectionKey)}
								title={`Open ${member.title} on ${member.serverName ?? member.serverId}`}
								class="inline-flex min-h-9 items-center rounded-md px-1 transition-opacity hover:opacity-85 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
							>
								<ServerBadge
									serverId={member.serverId}
									serverName={member.serverName}
									serverType={member.serverType}
								/>
							</a>
						{/each}
					</div>
				{/snippet}
			</PageHeader>

			<LibraryBundleDetail {bundle} {recentItems} initialTab={requestedTab} />
		</div>
	{/if}
</div>
