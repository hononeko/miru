<script lang="ts">
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import ArrowRight from '@lucide/svelte/icons/arrow-right';
	import Layers from '@lucide/svelte/icons/layers';
	import Plus from '@lucide/svelte/icons/plus';
	import RefreshCw from '@lucide/svelte/icons/refresh-cw';
	import Sparkles from '@lucide/svelte/icons/sparkles';
	import X from '@lucide/svelte/icons/x';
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
	import { sectionIcon } from '$lib/mediaTypes';
	import {
		createMiruQuery,
		invalidateMiruQueries,
		queryKeys
	} from '$lib/query/createMiruQuery.svelte';
	import { formatCount, pluralize } from '$lib/format/numbers';

	const MAX_INITIAL_SUGGESTIONS = 6;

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
	let showAllSuggestions = $state(false);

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
		fallbackError: 'Failed to check for overlapping library suggestions',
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
	const bundlesInitialLoadError = $derived(
		bundlesQuery.error && !bundlesQuery.hasLoaded ? bundlesQuery.error : null
	);
	const bundlesRefreshError = $derived(
		bundlesQuery.error && bundlesQuery.hasLoaded ? bundlesQuery.error : null
	);
	const suggestionsError = $derived(
		!bundlesInitialLoadError && suggestionsQuery.error ? suggestionsQuery.error : null
	);
	const mutationBusy = $derived(quickBundlingKey !== null || undoing);

	const libraryCapableServers = $derived(
		servers.filter((s) => Boolean(s.id) && s.capabilities?.supportsLibraries !== false)
	);
	const canCreate = $derived(libraryCapableServers.length >= 2);

	const hasDuplicateServerType = $derived.by(() => {
		const counts = new Map<string, number>();
		for (const srv of libraryCapableServers) {
			const type = srv.serverType.trim().toLowerCase();
			if (!type) continue;
			const next = (counts.get(type) ?? 0) + 1;
			if (next > 1) return true;
			counts.set(type, next);
		}
		return false;
	});

	const visibleSuggestions = $derived(
		showAllSuggestions ? suggestions : suggestions.slice(0, MAX_INITIAL_SUGGESTIONS)
	);
	const hiddenSuggestionCount = $derived(
		Math.max(0, suggestions.length - visibleSuggestions.length)
	);

	function suggestionKey(s: LibraryBundleSuggestionDto): string {
		return `${s.sectionType}:${s.members.map((m) => `${m.serverId}:${m.sectionKey}`).join('|')}`;
	}

	function formatOverlapPercent(raw: number): number {
		if (!Number.isFinite(raw)) return 0;
		return Math.max(0, Math.min(100, Math.round(raw)));
	}

	function safeCount(raw: number | null | undefined): number {
		if (typeof raw !== 'number' || !Number.isFinite(raw) || raw < 0) return 0;
		return Math.round(raw);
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

	async function retryLoad() {
		await Promise.all([
			bundlesQuery.error ? bundlesQuery.refetch() : Promise.resolve(),
			suggestionsQuery.error ? suggestionsQuery.refetch() : Promise.resolve()
		]);
	}

	async function quickAcceptSuggestion(suggestion: LibraryBundleSuggestionDto) {
		if (mutationBusy) return;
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
	<div class="flex flex-col gap-3 border-b border-border px-4 py-3.5 sm:flex-row sm:items-start sm:justify-between sm:gap-6">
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
			variant="outline"
			size="sm"
			class="min-h-11 shrink-0 self-start md:min-h-0"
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
			<span class="min-w-0 flex-1 break-words [overflow-wrap:anywhere]">{notice}</span>
			<div class="flex shrink-0 flex-wrap items-center gap-2">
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
				<button
					type="button"
					aria-label="Dismiss notice"
					onclick={() => {
						notice = null;
						undoBundle = null;
					}}
					class="inline-flex min-h-11 min-w-11 cursor-pointer items-center justify-center rounded-md text-success/80 transition-colors hover:bg-success/10 hover:text-success focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring md:min-h-7 md:min-w-7"
				>
					<X class="h-3.5 w-3.5" aria-hidden="true" />
				</button>
			</div>
		</div>
	{/if}

	{#if actionError}
		<div
			transition:modalBanner={{ duration: 220, slideY: 0 }}
			role="alert"
			class="flex items-start justify-between gap-2 border-b border-border bg-danger-soft px-4 py-2.5 text-xs text-danger"
		>
			<span class="min-w-0 flex-1 break-words [overflow-wrap:anywhere]">{actionError}</span>
			<button
				type="button"
				aria-label="Dismiss error"
				onclick={() => (actionError = null)}
				class="inline-flex min-h-11 min-w-11 shrink-0 cursor-pointer items-center justify-center rounded-md text-danger/80 transition-colors hover:bg-danger/10 hover:text-danger focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring md:min-h-7 md:min-w-7"
			>
				<X class="h-3.5 w-3.5" aria-hidden="true" />
			</button>
		</div>
	{/if}

	{#if loading}
		<div role="status" aria-busy="true" class="flex flex-col divide-y divide-border">
			<span class="sr-only">Loading library bundles…</span>
			{#each [0, 1] as idx (idx)}
				<div class="flex items-center justify-between gap-4 px-4 py-3.5">
					<div class="flex min-w-0 flex-1 flex-col gap-2">
						<Skeleton class="h-4 w-44" />
						<div class="flex items-center gap-2">
							<Skeleton rounded="md" tone="muted" class="h-5 w-20" />
							<Skeleton rounded="md" tone="muted" class="h-5 w-20" />
						</div>
					</div>
					<Skeleton rounded="md" class="h-8 w-24 shrink-0" />
				</div>
			{/each}
		</div>
	{:else if bundlesInitialLoadError}
		<div
			role="alert"
			class="flex flex-col gap-2.5 bg-danger-soft px-4 py-3 text-xs text-danger sm:flex-row sm:items-center sm:justify-between"
		>
			<div class="flex min-w-0 items-start gap-2">
				<AlertTriangle class="mt-0.5 h-3.5 w-3.5 shrink-0" aria-hidden="true" />
				<span class="min-w-0 break-words [overflow-wrap:anywhere]">{bundlesInitialLoadError}</span>
			</div>
			<Button
				variant="outline"
				size="sm"
				class="min-h-11 shrink-0 self-start md:min-h-0 sm:self-auto"
				disabled={bundlesQuery.fetching || suggestionsQuery.fetching}
				onclick={() => void retryLoad()}
			>
				<RefreshCw
					class={bundlesQuery.fetching ? 'h-3.5 w-3.5 animate-spin motion-reduce:animate-none' : 'h-3.5 w-3.5'}
					aria-hidden="true"
				/>
				Retry
			</Button>
		</div>
	{:else}
		{#if bundlesRefreshError}
			<div
				role="alert"
				class="flex flex-col gap-2 border-b border-border bg-danger-soft px-4 py-2.5 text-xs text-danger sm:flex-row sm:items-center sm:justify-between"
			>
				<div class="flex min-w-0 items-start gap-2">
					<AlertTriangle class="mt-0.5 h-3.5 w-3.5 shrink-0" aria-hidden="true" />
					<span class="min-w-0 break-words [overflow-wrap:anywhere]">{bundlesRefreshError}</span>
				</div>
				<Button
					variant="outline"
					size="sm"
					class="min-h-11 shrink-0 self-start md:min-h-0 sm:self-auto"
					disabled={bundlesQuery.fetching}
					onclick={() => void bundlesQuery.refetch()}
				>
					<RefreshCw
						class={bundlesQuery.fetching ? 'h-3.5 w-3.5 animate-spin motion-reduce:animate-none' : 'h-3.5 w-3.5'}
						aria-hidden="true"
					/>
					Retry
				</Button>
			</div>
		{/if}

		{#if suggestionsError}
			<div
				role="alert"
				class="flex flex-col gap-2 border-b border-border bg-warning-soft/75 px-4 py-2.5 text-xs text-fg-secondary sm:flex-row sm:items-center sm:justify-between"
			>
				<div class="flex min-w-0 items-start gap-2">
					<AlertTriangle class="mt-0.5 h-3.5 w-3.5 shrink-0 text-warning" aria-hidden="true" />
					<span class="min-w-0 break-words [overflow-wrap:anywhere]">{suggestionsError}</span>
				</div>
				<Button
					variant="outline"
					size="sm"
					class="min-h-11 shrink-0 self-start md:min-h-0 sm:self-auto"
					disabled={suggestionsQuery.fetching}
					onclick={() => void suggestionsQuery.refetch()}
				>
					<RefreshCw
						class={suggestionsQuery.fetching ? 'h-3.5 w-3.5 animate-spin motion-reduce:animate-none' : 'h-3.5 w-3.5'}
						aria-hidden="true"
					/>
					Retry
				</Button>
			</div>
		{/if}

		{#if suggestions.length > 0}
			<div class={bundles.length > 0 ? 'border-b border-border' : ''}>
				<div class="border-b border-border bg-elevated/35 px-4 py-2.5">
					<div class="flex flex-wrap items-center gap-2">
						<span class="inline-flex h-4 w-4 shrink-0 items-center justify-center" aria-hidden="true">
							<Sparkles class="h-3.5 w-3.5 text-accent-hi" />
						</span>
						<h3 class="font-heading text-xs font-semibold text-fg-primary">
							Detected overlapping libraries
						</h3>
						<Tag tone="neutral" mono>{suggestions.length}</Tag>
					</div>
					{#if bundles.length === 0}
						<p class="mt-0.5 text-xs text-fg-muted text-pretty">
							No active bundles yet — libraries stay tracked independently until you bundle a match below or create one manually.
						</p>
					{/if}
				</div>

				<div class="divide-y divide-border">
					{#each visibleSuggestions as suggestion (suggestionKey(suggestion))}
						{@const key = suggestionKey(suggestion)}
						{@const overlapPct = formatOverlapPercent(suggestion.overlapPercent)}
						{@const sharedCount = safeCount(suggestion.sharedEntityCount)}
						{@const highConfidence = overlapPct >= 80}
						{@const Icon = sectionIcon(suggestion.sectionType)}
						<div
							data-testid="bundle-suggestion-row"
							class="flex flex-col gap-3 px-4 py-3.5 sm:flex-row sm:items-center sm:justify-between sm:gap-4"
						>
							<div class="min-w-0 flex-1">
								<div class="flex flex-wrap items-baseline gap-x-2.5 gap-y-0.5">
									<span class="inline-flex min-w-0 items-start gap-2">
										<Icon class="mt-0.5 h-4 w-4 shrink-0 text-fg-muted" aria-hidden="true" />
										<span class="min-w-0 break-words font-heading text-sm font-semibold text-fg-primary [overflow-wrap:anywhere]">
											{suggestion.suggestedName}
										</span>
									</span>
									<span class="font-mono text-xs text-fg-muted tabular-nums">
										{overlapPct}% overlap · {sharedCount.toLocaleString()} shared {pluralize(sharedCount, 'item', 'items')}
									</span>
								</div>
								<div class="mt-1.5 flex flex-wrap items-center gap-x-3 gap-y-1.5">
									{#each suggestion.members as member (`${member.serverId}:${member.sectionKey}`)}
										{@const itemCount = safeCount(member.itemCount)}
										<span class="inline-flex max-w-full min-w-0 items-center gap-1.5 text-xs">
											<ServerBadge
												serverId={member.serverId}
												serverName={member.serverName}
												serverType={member.serverType}
												compact={!hasDuplicateServerType}
												omitRedundantType={hasDuplicateServerType}
												class={hasDuplicateServerType ? 'max-w-full' : 'shrink-0'}
											/>
											<span class="min-w-0 break-words text-fg-secondary [overflow-wrap:anywhere]">
												{member.title}
											</span>
											{#if itemCount > 0}
												<span class="shrink-0 font-mono text-xs text-fg-muted tabular-nums">
													({itemCount.toLocaleString()})
												</span>
											{/if}
										</span>
									{/each}
								</div>
							</div>

							<div class="flex shrink-0 items-center gap-2 self-start sm:self-center">
								{#if highConfidence}
									<Button
										variant="accent"
										size="sm"
										class="min-h-11 md:min-h-0"
										disabled={mutationBusy}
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

				{#if hiddenSuggestionCount > 0 || (showAllSuggestions && suggestions.length > MAX_INITIAL_SUGGESTIONS)}
					<div class="border-t border-border bg-elevated/20 px-4 py-2">
						<Button
							variant="ghost"
							size="sm"
							class="min-h-11 md:min-h-0"
							onclick={() => (showAllSuggestions = !showAllSuggestions)}
						>
							{#if hiddenSuggestionCount > 0}
								Show {hiddenSuggestionCount} more {pluralize(hiddenSuggestionCount, 'suggestion', 'suggestions')}
							{:else}
								Show fewer
							{/if}
						</Button>
					</div>
				{/if}
			</div>
		{/if}

		{#if bundles.length === 0}
			{#if suggestions.length === 0}
				<div class="p-4">
					<EmptyState
						compact
						title="No library bundles yet"
						description={canCreate
							? 'Libraries stay tracked independently until you combine overlapping ones across servers.'
							: 'Connect at least two media servers to bundle overlapping libraries.'}
					/>
				</div>
			{/if}
		{:else}
			{#if suggestions.length > 0}
				<div class="border-b border-border bg-elevated/25 px-4 py-2">
					<h3 class="font-heading text-xs font-semibold text-fg-secondary">
						Active bundles
					</h3>
				</div>
			{/if}
			<div class="divide-y divide-border">
				{#each bundles as bundle (bundle.id)}
					{@const Icon = sectionIcon(bundle.sectionType)}
					<div
						data-testid="admin-bundle-row"
						class="flex flex-col gap-3 px-4 py-3.5 sm:flex-row sm:items-center sm:justify-between sm:gap-4"
					>
						<div class="min-w-0 flex-1">
							<div class="flex flex-wrap items-start gap-2">
								<Icon class="mt-0.5 h-4 w-4 shrink-0 text-fg-muted" aria-hidden="true" />
								<span class="min-w-0 break-words font-heading text-sm font-semibold text-fg-primary [overflow-wrap:anywhere]">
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
							<div class="mt-1.5 flex flex-wrap items-center gap-x-3 gap-y-1.5">
								{#each bundle.members as member (`${member.serverId}:${member.sectionKey}`)}
									{@const statusNote = memberStatusNote(member.status)}
									<span class="inline-flex max-w-full min-w-0 items-center gap-1.5 text-xs {statusNote ? 'opacity-65' : ''}">
										<ServerBadge
											serverId={member.serverId}
											serverName={member.serverName}
											serverType={member.serverType}
											compact={!hasDuplicateServerType}
											omitRedundantType={hasDuplicateServerType}
											class={hasDuplicateServerType ? 'max-w-full' : 'shrink-0'}
										/>
										<span class="min-w-0 break-words text-fg-secondary [overflow-wrap:anywhere]">
											{member.title}
										</span>
										{#if statusNote}
											<span class="shrink-0 text-fg-muted">({statusNote})</span>
										{/if}
									</span>
								{/each}
							</div>
						</div>

						<div class="flex shrink-0 items-center gap-2 self-start sm:self-center">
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
								quiet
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
