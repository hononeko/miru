<script lang="ts">
	import ArrowRight from '@lucide/svelte/icons/arrow-right';
	import Flag from '@lucide/svelte/icons/flag';
	import type { MediaReportedIssuesDto } from '$api/types';
	import Tag from '$components/ui/Tag.svelte';
	import Timestamp from '$components/ui/Timestamp.svelte';
	import { authStore } from '$stores/auth.svelte';
	import { formatIssueCategoryLabel } from './issues/issueHelpers';

	type Props = {
		reportedIssues: MediaReportedIssuesDto | null | undefined;
		onNavigateToIssue: () => void;
	};

	let { reportedIssues, onNavigateToIssue }: Props = $props();

	const visibleItems = $derived(reportedIssues?.items ?? []);
	const openCount = $derived(reportedIssues?.openCount ?? 0);
	const hasMore = $derived(openCount > visibleItems.length);
	const countLabel = $derived(
		openCount === 1 ? '1 open reported issue' : `${openCount.toLocaleString()} open reported issues`
	);
</script>

{#if authStore.isAdmin && reportedIssues && openCount > 0}
	<section
		data-testid="media-details-issues-card"
		aria-label="Open reported issues"
		class="flex flex-col gap-2.5 rounded-xl border border-warning/40 bg-warning-soft/45 px-4 py-3 text-xs"
	>
		<div class="flex flex-wrap items-center justify-between gap-2">
			<div class="flex items-center gap-2">
				<Flag class="h-4 w-4 shrink-0 text-warning" aria-hidden="true" />
				<h3 class="font-heading text-xs font-semibold text-fg-primary">
					{countLabel}
				</h3>
			</div>
			{#if hasMore}
				<a
					href="/issues"
					onclick={onNavigateToIssue}
					class="inline-flex min-h-9 shrink-0 items-center gap-1 rounded-sm font-heading text-xs font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:min-h-6"
				>
					<span>View all</span>
					<ArrowRight class="h-3 w-3" aria-hidden="true" />
				</a>
			{/if}
		</div>

		{#if visibleItems.length > 0}
			<ul class="divide-y divide-warning/25">
				{#each visibleItems as issue (issue.id)}
					<li class="flex flex-col gap-1.5 py-2 first:pt-0.5 last:pb-0">
						<div class="flex flex-wrap items-center justify-between gap-2">
							<div class="flex flex-wrap items-center gap-1.5">
								<Tag tone="neutral">{formatIssueCategoryLabel(issue.category)}</Tag>
								{#if issue.sourceDisplayName}
									<Tag tone="neutral">{issue.sourceDisplayName}</Tag>
								{/if}
							</div>
							<a
								href={`/issues?issue=${encodeURIComponent(issue.id)}`}
								onclick={onNavigateToIssue}
								class="inline-flex min-h-9 shrink-0 items-center gap-1 rounded-sm font-heading text-xs font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:min-h-6"
							>
								<span>View issue</span>
								<ArrowRight class="h-3 w-3" aria-hidden="true" />
							</a>
						</div>
						{#if issue.summaryText}
							<p class="line-clamp-2 max-w-[68ch] leading-relaxed text-pretty break-words text-fg-secondary">
								{issue.summaryText}
							</p>
						{/if}
						<p class="flex flex-wrap items-center gap-x-1.5 text-fg-muted">
							<span>Reported by <span class="font-medium text-fg-secondary">{issue.reporterDisplayName}</span></span>
							<span aria-hidden="true">·</span>
							<Timestamp at={issue.reportedAtMs} />
						</p>
					</li>
				{/each}
			</ul>
		{:else}
			<a
				href="/issues"
				onclick={onNavigateToIssue}
				class="inline-flex min-h-9 w-fit items-center gap-1 rounded-sm font-heading text-xs font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:min-h-6"
			>
				<span>Open Issues queue</span>
				<ArrowRight class="h-3 w-3" aria-hidden="true" />
			</a>
		{/if}
	</section>
{/if}
