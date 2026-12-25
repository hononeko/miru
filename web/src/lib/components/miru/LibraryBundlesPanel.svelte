<script lang="ts">
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import ArrowRight from '@lucide/svelte/icons/arrow-right';
	import Disc3 from '@lucide/svelte/icons/disc-3';
	import Film from '@lucide/svelte/icons/film';
	import Folder from '@lucide/svelte/icons/folder';
	import Image from '@lucide/svelte/icons/image';
	import Layers from '@lucide/svelte/icons/layers';
	import Plus from '@lucide/svelte/icons/plus';
	import Sparkles from '@lucide/svelte/icons/sparkles';
	import Tv from '@lucide/svelte/icons/tv';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type {
		AdminLibraryBundleDto,
		AdminServerStatusDto,
		LibraryBundleSuggestionDto
	} from '$api/types';
	import LibraryBundleModal from '$components/miru/LibraryBundleModal.svelte';
	import ServerBadge from '$components/miru/ServerBadge.svelte';
	import Button from '$components/ui/Button.svelte';
	import ConfirmDestructiveButton from '$components/ui/ConfirmDestructiveButton.svelte';
	import EmptyState from '$components/ui/EmptyState.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import { modalBanner } from '$lib/motion';
	import {
		createMiruQuery,
		invalidateMiruQueries,
		queryKeys
	} from '$lib/query/createMiruQuery.svelte';
	import { formatCount, pluralize } from '$lib/utils';

	type Props = {
		servers: AdminServerStatusDto[];
		highlighted?: boolean;
	};

	let { servers, highlighted = false }: Props = $props();

	let notice = $state<string | null>(null);
	let undoBundle = $state.raw<AdminLibraryBundleDto | null>(null);
	let actionError = $state<string | null>(null);
	let quickBundlingKey = $state<string | null>(null);
	let undoing = $state(false);

	let modalOpen = $state(false);
	let editingBundle = $state.raw<AdminLibraryBundleDto | null>(null);
	let prefillSuggestion = $state.raw<LibraryBundleSuggestionDto | null>(null);

	const bundlesQuery = createMiruQuery<AdminLibraryBundleDto[]>(() => ({
		key: queryKeys.adminLibraryBundles(),
		fallbackError: 'Failed to load library bundles',
		fetcher: (signal) =>
			api
				.GET('/api/v1/admin/library-bundles', { signal })
				.then(unwrap)
				.then((res) => res?.bundles ?? [])
	}));

	const suggestionsQuery = createMiruQuery<LibraryBundleSuggestionDto[]>(() => ({
		key: queryKeys.adminLibraryBundleSuggestions(),
		fallbackError: 'Failed to load library bundles',
		fetcher: (signal) =>
			api
				.GET('/api/v1/admin/library-bundles/suggestions', { signal })
				.then(unwrap)
				.then((res) => res?.suggestions ?? [])
	}));

	const bundles = $derived(bundlesQuery.data ?? []);
	const suggestions = $derived(suggestionsQuery.data ?? []);
	const loading = $derived(
		(bundlesQuery.loading && !bundlesQuery.hasLoaded) ||
			(suggestionsQuery.loading && !suggestionsQuery.hasLoaded)
	);
	const loadError = $derived(bundlesQuery.error ?? suggestionsQuery.error);

	const canCreate = $derived(
		servers.filter((s) => Boolean(s.id) && s.capabilities?.supportsLibraries !== false).length >= 2
	);

	function sectionIcon(sectionType: string) {
		switch (sectionType.toLowerCase()) {
			case 'movie':
				return Film;
			case 'show':
				return Tv;
			case 'artist':
				return Disc3;
			case 'photo':
				return Image;
			default:
				return Folder;
		}
	}

	function suggestionKey(s: LibraryBundleSuggestionDto): string {
		return `${s.sectionType}:${s.members.map((m) => `${m.serverId}:${m.sectionKey}`).join('|')}`;
	}

	function memberStatusNote(status: AdminLibraryBundleDto['members'][number]['status']): string | null {
		switch (status) {
			case 'EXCLUDED':
				return 'Excluded';
			case 'DISCONNECTED':
				return 'Disconnected';
			case 'MISSING':
				return 'Missing';
			default:
				return null;
		}
	}

	function openCreateModal() {
		editingBundle = null;
		prefillSuggestion = null;
		modalOpen = true;
	}

	function openEditModal(bundle: AdminLibraryBundleDto) {
		editingBundle = bundle;
		prefillSuggestion = null;
		modalOpen = true;
	}

	function openReviewSuggestion(suggestion: LibraryBundleSuggestionDto) {
		editingBundle = null;
		prefillSuggestion = suggestion;
		modalOpen = true;
	}

	async function quickAcceptSuggestion(suggestion: LibraryBundleSuggestionDto) {
		const key = suggestionKey(suggestion);
		quickBundlingKey = key;
		actionError = null;
		notice = null;
		undoBundle = null;
		try {
			const created = unwrap(
				await api.POST('/api/v1/admin/library-bundles', {
					body: {
						name: suggestion.suggestedName,
						members: suggestion.members.map((m) => ({
							serverId: m.serverId,
							sectionKey: m.sectionKey
						}))
					}
				})
			);
			undoBundle = created;
			notice = `Bundled '${created.name}' across ${formatCount(created.members.length, 'server', 'servers')}.`;
			await invalidateMiruQueries('libraries:', 'admin:bundles', 'admin:server-libraries:');
		} catch (err) {
			actionError = err instanceof MiruApiError ? err.detail : 'Failed to create library bundle';
		} finally {
			quickBundlingKey = null;
		}
	}

	async function undoLastBundle() {
		const target = undoBundle;
		if (!target || undoing) return;
		undoing = true;
		actionError = null;
		try {
			const res = await api.DELETE('/api/v1/admin/library-bundles/{id}', {
				params: { path: { id: target.id } }
			});
			if (res.error) {
				throw new MiruApiError(res.response.status, res.error);
			}
			undoBundle = null;
			notice = `Undid '${target.name}' bundle.`;
			await invalidateMiruQueries('libraries:', 'admin:bundles', 'admin:server-libraries:');
		} catch (err) {
			actionError = err instanceof MiruApiError ? err.detail : 'Failed to undo library bundle';
		} finally {
			undoing = false;
		}
	}

	async function handleDeleteBundle(bundle: AdminLibraryBundleDto): Promise<string | null> {
		actionError = null;
		notice = null;
		undoBundle = null;
		try {
			const res = await api.DELETE('/api/v1/admin/library-bundles/{id}', {
				params: { path: { id: bundle.id } }
			});
			if (res.error) {
				return res.error.detail ?? 'Failed to remove library bundle';
			}
			notice = `Removed '${bundle.name}' bundle.`;
			await invalidateMiruQueries('libraries:', 'admin:bundles', 'admin:server-libraries:');
			return null;
		} catch (err) {
			return err instanceof MiruApiError ? err.detail : 'Failed to remove library bundle';
		}
	}

	async function handleModalSaved(bundle: AdminLibraryBundleDto, mode: 'create' | 'edit') {
		actionError = null;
		undoBundle = mode === 'create' ? bundle : null;
		notice =
			mode === 'create'
				? `Created '${bundle.name}' bundle across ${formatCount(bundle.members.length, 'library', 'libraries')}.`
				: `Updated '${bundle.name}' bundle.`;
		await invalidateMiruQueries('libraries:', 'admin:bundles', 'admin:server-libraries:');
	}
</script>

<section
	id="library-bundles"
	data-testid="library-bundles-panel"
	class="overflow-hidden rounded-xl border {highlighted ? 'border-accent/60' : 'border-border'} bg-surface shadow-xs dark:shadow-none"
>
	<div class="flex flex-col gap-3 border-b border-border px-4 py-3.5 sm:flex-row sm:items-start sm:justify-between">
		<div class="min-w-0 flex-1">
			<div class="flex flex-wrap items-center gap-2">
				<Layers class="h-4 w-4 shrink-0 text-fg-secondary" aria-hidden="true" />
				<h2 class="font-heading text-sm font-semibold text-fg-primary">Library Bundles</h2>
				{#if bundles.length > 0}
					<Tag tone="neutral" mono>{bundles.length}</Tag>
				{/if}
			</div>
			<p class="mt-0.5 text-xs text-fg-muted text-pretty">
				Combine libraries that point to the same files across servers so Storage ROI, library size, stale media, and Recently Added count each title once.
			</p>
		</div>
		<Button
			variant="primary"
			size="sm"
			class="min-h-11 self-start shrink-0 md:min-h-0"
			disabled={!canCreate}
			onclick={openCreateModal}
			title={canCreate ? undefined : 'Connect at least two media servers to bundle libraries'}
		>
			<Plus class="h-3.5 w-3.5" aria-hidden="true" />
			New Bundle
		</Button>
	</div>

	{#if notice}
		<div
			transition:modalBanner={{ duration: 220, slideY: 0 }}
			role="status"
			class="flex flex-wrap items-center justify-between gap-2 border-b border-border bg-success-soft px-4 py-2.5 text-xs text-success"
		>
			<span class="min-w-0 break-words">{notice}</span>
			<div class="flex shrink-0 items-center gap-2">
				{#if undoBundle}
					<Button
						variant="outline"
						size="sm"
						class="min-h-11 md:min-h-0"
						disabled={undoing}
						onclick={undoLastBundle}
					>
						{undoing ? 'Undoing…' : 'Undo'}
					</Button>
					<a
						href="/libraries"
						class="inline-flex min-h-11 items-center gap-1 rounded-md px-2 py-1 font-heading text-xs font-semibold text-accent-hi transition-colors hover:bg-subtle focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring md:min-h-0"
					>
						View on Libraries
						<ArrowRight class="h-3.5 w-3.5" aria-hidden="true" />
					</a>
				{/if}
			</div>
		</div>
	{/if}

	{#if actionError}
		<div
			transition:modalBanner={{ duration: 220, slideY: 0 }}
			role="alert"
			class="border-b border-border bg-danger-soft px-4 py-2.5 text-xs text-danger"
		>
			{actionError}
		</div>
	{/if}

	{#if loading}
		<div role="status" aria-busy="true" class="flex flex-col divide-y divide-border">
			<span class="sr-only">Loading library bundles…</span>
			{#each [0, 1] as idx (idx)}
				<div class="flex items-center justify-between px-4 py-3.5">
					<Skeleton class="h-4 w-40" />
					<Skeleton rounded="md" class="h-7 w-20" />
				</div>
			{/each}
		</div>
	{:else if loadError}
		<div role="alert" class="bg-danger-soft px-4 py-3 text-xs text-danger">
			{loadError}
		</div>
	{:else}
		{#if suggestions.length > 0}
			<div class="border-b border-border bg-elevated/40 px-4 py-3">
				<div class="flex items-center gap-1.5 font-heading text-xs font-semibold text-fg-primary">
					<Sparkles class="h-3.5 w-3.5 text-accent" aria-hidden="true" />
					<span>Detected overlapping libraries</span>
				</div>
				<div class="mt-2 divide-y divide-border">
					{#each suggestions as suggestion (suggestionKey(suggestion))}
						{@const key = suggestionKey(suggestion)}
						{@const highConfidence = suggestion.overlapPercent >= 80}
						<div
							data-testid="bundle-suggestion-row"
							class="flex flex-wrap items-center justify-between gap-3 py-2.5 first:pt-1 last:pb-0"
						>
							<div class="min-w-0 flex-1">
								<div class="flex flex-wrap items-center gap-2">
									<span class="font-heading text-sm font-semibold text-fg-primary">
										{suggestion.suggestedName}
									</span>
									<span class="font-mono text-xs text-fg-muted tabular-nums">
										{suggestion.overlapPercent.toFixed(0)}% overlap · {suggestion.sharedEntityCount.toLocaleString()} shared {pluralize(suggestion.sharedEntityCount, 'item', 'items')}
									</span>
								</div>
								<div class="mt-1.5 flex flex-wrap items-center gap-1.5">
									{#each suggestion.members as member (`${member.serverId}:${member.sectionKey}`)}
										<ServerBadge
											serverId={member.serverId}
											serverName={member.serverName}
											serverType={member.serverType}
											compact
										/>
									{/each}
								</div>
							</div>

							<div class="flex shrink-0 items-center gap-2">
								{#if highConfidence}
									<Button
										variant="outline"
										size="sm"
										class="min-h-11 md:min-h-0"
										disabled={quickBundlingKey === key}
										onclick={() => quickAcceptSuggestion(suggestion)}
									>
										{quickBundlingKey === key ? 'Bundling…' : 'Bundle'}
									</Button>
								{:else}
									<Button
										variant="outline"
										size="sm"
										class="min-h-11 md:min-h-0"
										onclick={() => openReviewSuggestion(suggestion)}
									>
										Review &amp; Bundle
									</Button>
								{/if}
							</div>
						</div>
					{/each}
				</div>
			</div>
		{/if}

		{#if bundles.length === 0}
			<div class="p-4">
				<EmptyState
					compact
					title="No library bundles yet"
					description={canCreate
						? 'Libraries stay tracked independently until you combine overlapping ones across servers.'
						: 'Connect at least two media servers to bundle overlapping libraries.'}
				/>
			</div>
		{:else}
			<div class="divide-y divide-border">
				{#each bundles as bundle (bundle.id)}
					{@const Icon = sectionIcon(bundle.sectionType)}
					<div
						data-testid="admin-bundle-row"
						class="flex flex-wrap items-center justify-between gap-3 px-4 py-3.5"
					>
						<div class="min-w-0 flex-1">
							<div class="flex flex-wrap items-center gap-2">
								<Icon class="h-4 w-4 shrink-0 text-fg-muted" aria-hidden="true" />
								<span class="font-heading text-sm font-semibold text-fg-primary">
									{bundle.name}
								</span>
								{#if bundle.degraded}
									<Tag tone="warning">
										<span class="inline-flex items-center gap-1">
											<AlertTriangle class="h-3 w-3" aria-hidden="true" />
											Inactive · {formatCount(bundle.activeMemberCount, 'active server', 'active servers')}
										</span>
									</Tag>
								{/if}
							</div>
							<div class="mt-1.5 flex flex-wrap items-center gap-2">
								{#each bundle.members as member (`${member.serverId}:${member.sectionKey}`)}
									{@const statusNote = memberStatusNote(member.status)}
									<span class="inline-flex items-center gap-1 text-xs {statusNote ? 'opacity-65' : ''}">
										<ServerBadge
											serverId={member.serverId}
											serverName={member.serverName}
											serverType={member.serverType}
											compact
										/>
										<span class="text-fg-secondary">{member.title}</span>
										{#if statusNote}
											<span class="text-fg-muted">({statusNote})</span>
										{/if}
									</span>
								{/each}
							</div>
						</div>

						<div class="flex shrink-0 items-center gap-2">
							<Button
								variant="outline"
								size="sm"
								class="min-h-11 md:min-h-0"
								onclick={() => openEditModal(bundle)}
							>
								Edit
							</Button>
							<ConfirmDestructiveButton
								id={`delete-bundle-${bundle.id}`}
								title={`Remove '${bundle.name}' bundle?`}
								description="Member libraries remain monitored independently. No playback history or cached media is deleted."
								confirmLabel="Remove bundle"
								busyLabel="Removing…"
								triggerLabel={`Remove ${bundle.name} bundle`}
								onconfirm={() => handleDeleteBundle(bundle)}
							>
								Remove
							</ConfirmDestructiveButton>
						</div>
					</div>
				{/each}
			</div>
		{/if}
	{/if}
</section>

<LibraryBundleModal
	bind:open={modalOpen}
	{servers}
	{editingBundle}
	{prefillSuggestion}
	onOpenChange={(next) => {
		modalOpen = next;
	}}
	onOpenChangeComplete={(next) => {
		if (!next && !modalOpen) {
			editingBundle = null;
			prefillSuggestion = null;
		}
	}}
	onSaved={handleModalSaved}
/>
