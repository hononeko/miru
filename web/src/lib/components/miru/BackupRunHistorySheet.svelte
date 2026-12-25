<script lang="ts">
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import Loader2 from '@lucide/svelte/icons/loader-2';
	import { api, unwrap } from '$api/client';
	import type { ScheduledJobRunDto, ScheduledJobRunsResponse } from '$api/types';
	import Button from '$components/ui/Button.svelte';
	import EmptyState from '$components/ui/EmptyState.svelte';
	import Sheet from '$components/ui/Sheet.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import Timestamp from '$components/ui/Timestamp.svelte';
	import { queryKeys } from '$lib/query/createMiruQuery.svelte';
	import { createMiruPaginatedQuery } from '$lib/query/createMiruPaginatedQuery.svelte';
	import {
		formatBackupDurationMs,
		normalizeBackupUnitLabels,
		scheduleStatusTone
	} from './backupsHelpers';

	const DATABASE_BACKUP_JOB_ID = 'database_backup';
	const RUN_HISTORY_PAGE_SIZE = 25;

	type Props = {
		open: boolean;
		onOpenChange: (open: boolean) => void;
	};

	let { open = $bindable(false), onOpenChange }: Props = $props();

	let loadMoreEl = $state<HTMLDivElement | null>(null);

	const historyQuery = createMiruPaginatedQuery<
		ScheduledJobRunsResponse,
		ScheduledJobRunDto,
		string
	>(() => ({
		key: open ? queryKeys.adminJobRuns(DATABASE_BACKUP_JOB_ID) : null,
		enabled: open,
		cache: false,
		keepPreviousData: false,
		fallbackError: 'Failed to load backup run history.',
		loadMoreFallbackError: 'Failed to load older runs.',
		fetchPage: (cursor, signal) =>
			api
				.GET('/api/v1/admin/jobs/{id}/runs', {
					params: {
						path: { id: DATABASE_BACKUP_JOB_ID },
						query: {
							limit: RUN_HISTORY_PAGE_SIZE,
							...(cursor ? { cursor } : {})
						}
					},
					signal
				})
				.then(unwrap),
		getItems: (page) => page.runs,
		getItemKey: (run) => run.id,
		getNextCursor: (page) => (page.hasMore && page.nextCursor ? page.nextCursor : null)
	}));

	const runs = $derived(historyQuery.items);
	const hasMore = $derived(historyQuery.hasMore);
	const loading = $derived(historyQuery.loading);
	const error = $derived(historyQuery.error);
	const loadingMore = $derived(historyQuery.loadingMore);
	const loadMoreError = $derived(historyQuery.loadMoreError);

	$effect(() => {
		const sentinel = loadMoreEl;
		if (
			!open ||
			!sentinel ||
			!hasMore ||
			loadingMore ||
			loadMoreError !== null ||
			typeof IntersectionObserver === 'undefined'
		) {
			return;
		}
		const scrollRoot = sentinel.closest<HTMLElement>('[data-sheet-body]');
		const observer = new IntersectionObserver(
			(entries) => {
				if (entries.some((entry) => entry.isIntersecting)) {
					void historyQuery.loadMore();
				}
			},
			{ root: scrollRoot, rootMargin: '120px 0px' }
		);
		observer.observe(sentinel);
		return () => observer.disconnect();
	});
</script>

<Sheet
	{open}
	onOpenChange={(next) => {
		onOpenChange(next);
		if (!next) historyQuery.resetPagination();
	}}
	title="Automatic Backup Run History"
	description="Recent scheduled and manual executions recorded for database_backup."
>
	<div class="flex flex-col gap-3">
		<div class="flex items-center justify-between gap-2 text-xs">
			<span class="text-fg-secondary">Managed via Scheduled Tasks</span>
			<a href="/admin#tasks" class="font-heading font-semibold text-primary-text hover:underline">
				Open Admin → Tasks
			</a>
		</div>

		{#if error}
			<div
				role="alert"
				class="flex items-start gap-2 rounded-lg bg-danger-soft px-3 py-2 text-xs text-danger"
			>
				<AlertTriangle class="mt-0.5 h-3.5 w-3.5 shrink-0" aria-hidden="true" />
				<span>{error}</span>
			</div>
		{:else if loading}
			<div class="flex flex-col gap-2">
				{#each [1, 2, 3] as row (row)}
					<Skeleton class="h-14 w-full rounded-lg" />
				{/each}
			</div>
		{:else if runs.length === 0}
			<EmptyState
				compact
				title="No automatic backup runs yet"
				description="Runs will appear here after the next scheduled backup executes."
			/>
		{:else}
			<ul class="divide-y divide-border rounded-lg bg-elevated/40">
				{#each runs as run (run.id)}
					<li class="p-3 text-xs">
						<div class="flex flex-wrap items-center justify-between gap-2">
							<div class="flex items-center gap-2">
								<StatusBadge tone={scheduleStatusTone(run.status)}>
									{run.status.toLowerCase()}
								</StatusBadge>
								<Tag tone="neutral">{run.triggerType.toLowerCase()}</Tag>
							</div>
							<span class="font-mono text-xs text-fg-muted tabular-nums">
								{formatBackupDurationMs(run.durationMs)}
							</span>
						</div>
						<div class="mt-1.5 text-xs text-fg-muted">
							<Timestamp at={run.startedAtMs} />
						</div>
						{#if run.summary}
							<p class="mt-1 break-words text-fg-primary">{normalizeBackupUnitLabels(run.summary)}</p>
						{/if}
						{#if run.errorDetail}
							<p class="mt-1 break-words text-danger">{run.errorDetail}</p>
						{/if}
					</li>
				{/each}
			</ul>

			{#if hasMore}
				<div bind:this={loadMoreEl} class="flex flex-col items-center gap-2 pt-1">
					{#if loadMoreError}
						<div
							role="alert"
							class="flex w-full items-center justify-between gap-2 rounded-lg border border-danger/40 bg-danger-soft px-3 py-2 text-xs text-danger"
						>
							<span>{loadMoreError}</span>
							<Button variant="outline" size="sm" onclick={() => void historyQuery.loadMore()}>
								Retry
							</Button>
						</div>
					{:else}
						<Button
							type="button"
							variant="outline"
							size="sm"
							class="min-h-11 w-full sm:min-h-8"
							disabled={loadingMore}
							onclick={() => void historyQuery.loadMore()}
						>
							{#if loadingMore}
								<Loader2 aria-hidden="true" class="h-3.5 w-3.5 animate-spin motion-reduce:animate-none" />
								Loading more…
							{:else}
								Load more runs
							{/if}
						</Button>
					{/if}
				</div>
			{/if}
		{/if}
	</div>
</Sheet>
