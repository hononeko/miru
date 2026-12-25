<script lang="ts">
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import CalendarClock from '@lucide/svelte/icons/calendar-clock';
	import CheckCircle2 from '@lucide/svelte/icons/check-circle-2';
	import Clock from '@lucide/svelte/icons/clock';
	import History from '@lucide/svelte/icons/history';
	import Loader2 from '@lucide/svelte/icons/loader-2';
	import Play from '@lucide/svelte/icons/play';
	import RefreshCw from '@lucide/svelte/icons/refresh-cw';
	import RotateCcw from '@lucide/svelte/icons/rotate-ccw';
	import SlidersHorizontal from '@lucide/svelte/icons/sliders-horizontal';
	import X from '@lucide/svelte/icons/x';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type {
		ScheduledJobDto,
		ScheduledJobRunDto,
		ScheduledJobRunsResponse,
		ScheduledJobRunStatus
	} from '$api/types';
	import ActionMenu, { type ActionMenuItem } from '$components/ui/ActionMenu.svelte';
	import Button from '$components/ui/Button.svelte';
	import EmptyState from '$components/ui/EmptyState.svelte';
	import Sheet from '$components/ui/Sheet.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Switch from '$components/ui/Switch.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import Timestamp from '$components/ui/Timestamp.svelte';
	import type { BadgeTone } from '$components/ui/badgeTones';
	import { createBadgePulseTracker } from '$lib/badgePulse.svelte';
	import { modalBanner } from '$lib/motion';
	import { createMiruQuery, invalidateMiruQueries, queryKeys } from '$lib/query/createMiruQuery.svelte';
	import { createMiruPaginatedQuery } from '$lib/query/createMiruPaginatedQuery.svelte';
	import { preferencesStore } from '$stores/preferences.svelte';
	import { formatTimeZoneShortLabel } from '$lib/format/datetime';
	import { cn } from '$lib/utils';

	const badgePulses = createBadgePulseTracker();
	let actionError = $state<string | null>(null);
	let notice = $state<string | null>(null);
	let toggleAnnouncement = $state<string | null>(null);
	let runningIds = $state<Record<string, boolean>>({});
	let togglingIds = $state<Record<string, boolean>>({});
	let selectedCategory = $state<string>('ALL');

	// Schedule editor sheet state
	let scheduleTarget = $state<ScheduledJobDto | null>(null);
	let scheduleOpen = $state(false);
	let scheduleCronInput = $state('');
	let scheduleRunOnStartup = $state(false);
	let scheduleSubmitting = $state(false);
	let scheduleError = $state<string | null>(null);

	// Run history sheet state
	const RUN_HISTORY_PAGE_SIZE = 25;
	let historyTarget = $state<ScheduledJobDto | null>(null);
	let historyOpen = $state(false);
	let historyLoadMoreEl = $state<HTMLDivElement | null>(null);

	const jobsQuery = createMiruQuery<ScheduledJobDto[]>(() => ({
		key: queryKeys.adminJobs(),
		fallbackError: 'Failed to load scheduled tasks.',
		fetcher: (signal) =>
			api
				.GET('/api/v1/admin/jobs', { signal })
				.then(unwrap)
				.then((res) => res.jobs)
	}));

	const historyQuery = createMiruPaginatedQuery<
		ScheduledJobRunsResponse,
		ScheduledJobRunDto,
		string
	>(() => {
		const targetId = historyTarget?.id ?? null;
		return {
			key: historyOpen && targetId ? queryKeys.adminJobRuns(targetId) : null,
			enabled: historyOpen && targetId !== null,
			cache: false,
			keepPreviousData: false,
			fallbackError: 'Failed to load run history.',
			loadMoreFallbackError: 'Failed to load older runs.',
			fetchPage: (cursor, signal) =>
				api
					.GET('/api/v1/admin/jobs/{id}/runs', {
						params: {
							path: { id: targetId! },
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
		};
	});

	const jobs = $derived(jobsQuery.data ?? []);
	const loading = $derived(jobsQuery.loading);
	const refreshing = $derived(jobsQuery.refreshing);
	const error = $derived(actionError ?? jobsQuery.error);

	const jobCategories = $derived.by(() => {
		const counts = new Map<string, number>();
		for (const job of jobs) {
			const key = (job.category || 'system').trim().toLowerCase();
			counts.set(key, (counts.get(key) ?? 0) + 1);
		}
		return [...counts.entries()]
			.sort(([a], [b]) => a.localeCompare(b))
			.map(([key, count]) => ({ key, label: formatCategory(key), count }));
	});

	const visibleJobs = $derived(
		selectedCategory === 'ALL'
			? jobs
			: jobs.filter((job) => (job.category || 'system').trim().toLowerCase() === selectedCategory)
	);

	const CRON_PRESETS = [
		{ label: 'Every 15m', cron: '*/15 * * * *' },
		{ label: 'Hourly', cron: '0 * * * *' },
		{ label: 'Every 6h', cron: '0 */6 * * *' },
		{ label: 'Daily 03:00', cron: '0 3 * * *' },
		{ label: 'Weekly Sun 04:00', cron: '0 4 * * 0' }
	] as const;

	const historyRuns = $derived(historyQuery.items);
	const historyHasMore = $derived(historyQuery.hasMore);
	const historyLoading = $derived(historyQuery.loading);
	const historyError = $derived(historyQuery.error);
	const loadingMoreHistory = $derived(historyQuery.loadingMore);
	const loadMoreHistoryError = $derived(historyQuery.loadMoreError);

	function resetHistoryPagination() {
		historyQuery.resetPagination();
	}

	async function loadMoreHistory() {
		await historyQuery.loadMore();
	}

	$effect(() => {
		const sentinel = historyLoadMoreEl;
		if (
			!historyOpen ||
			!sentinel ||
			!historyHasMore ||
			loadingMoreHistory ||
			loadMoreHistoryError !== null ||
			typeof IntersectionObserver === 'undefined'
		) {
			return;
		}
		const scrollRoot = sentinel.closest<HTMLElement>('[data-sheet-body]');
		const observer = new IntersectionObserver(
			(entries) => {
				if (entries.some((entry) => entry.isIntersecting)) {
					void loadMoreHistory();
				}
			},
			{ root: scrollRoot, rootMargin: '120px 0px' }
		);
		observer.observe(sentinel);
		return () => observer.disconnect();
	});

	const CRON_MONTH_NAMES = ['Jan', 'Feb', 'Mar', 'Apr', 'May', 'Jun', 'Jul', 'Aug', 'Sep', 'Oct', 'Nov', 'Dec'] as const;
	const CRON_DAY_NAMES = ['Sun', 'Mon', 'Tue', 'Wed', 'Thu', 'Fri', 'Sat'] as const;

	function describeCron(cron: string): string {
		const parts = cron.trim().split(/\s+/);
		if (parts.length !== 5) return 'Custom schedule (UTC)';
		const [min, hour, dom, month, dow] = parts;
		if (dom === '*' && month === '*' && dow === '*') {
			if (min === '*' && hour === '*') return 'Every minute (UTC)';
			if (min.startsWith('*/') && hour === '*') {
				const step = Number(min.slice(2));
				if (Number.isInteger(step) && step > 0) {
					return step === 1 ? 'Every minute (UTC)' : `Every ${step} minutes (UTC)`;
				}
			}
			if (/^\d+$/.test(min) && hour === '*') {
				const m = Number(min);
				return m === 0 ? 'Every hour (UTC)' : `Hourly at :${String(m).padStart(2, '0')} UTC`;
			}
			if (/^\d+$/.test(min) && hour.startsWith('*/')) {
				const step = Number(hour.slice(2));
				const m = Number(min);
				if (Number.isInteger(step) && step > 0) {
					const suffix = m === 0 ? '' : ` at :${String(m).padStart(2, '0')}`;
					return step === 1 ? `Every hour${suffix} (UTC)` : `Every ${step} hours${suffix} (UTC)`;
				}
			}
			if (/^\d+$/.test(min) && /^\d+$/.test(hour)) {
				return `Daily at ${String(Number(hour)).padStart(2, '0')}:${String(Number(min)).padStart(2, '0')} UTC`;
			}
		}
		if (/^\d+$/.test(min) && /^\d+$/.test(hour) && dom === '*' && month === '*' && /^[0-7]$/.test(dow)) {
			const d = Number(dow) % 7;
			const h = Number(hour);
			const mi = Number(min);
			if (h >= 0 && h <= 23 && mi >= 0 && mi <= 59) {
				return `Weekly on ${CRON_DAY_NAMES[d]} at ${String(h).padStart(2, '0')}:${String(mi).padStart(2, '0')} UTC`;
			}
		}
		if (/^\d+$/.test(min) && /^\d+$/.test(hour) && /^\d+$/.test(dom) && /^\d+$/.test(month) && dow === '*') {
			const m = Number(month);
			const d = Number(dom);
			const h = Number(hour);
			const mi = Number(min);
			if (m >= 1 && m <= 12 && d >= 1 && d <= 31 && h >= 0 && h <= 23 && mi >= 0 && mi <= 59) {
				return `Yearly on ${CRON_MONTH_NAMES[m - 1]} ${d} at ${String(h).padStart(2, '0')}:${String(mi).padStart(2, '0')} UTC`;
			}
		}
		return 'Custom schedule (UTC)';
	}

	function formatDurationMs(ms: number | null | undefined): string {
		if (ms == null || ms < 0) return '—';
		if (ms < 1000) return `${Math.round(ms)}ms`;
		const totalSeconds = ms / 1000;
		if (totalSeconds < 60) return `${totalSeconds.toFixed(1)}s`;
		const minutes = Math.floor(totalSeconds / 60);
		const seconds = Math.round(totalSeconds % 60);
		return seconds > 0 ? `${minutes}m ${seconds}s` : `${minutes}m`;
	}

	function formatCategory(category: string): string {
		if (!category) return 'System';
		return category.charAt(0).toUpperCase() + category.slice(1).toLowerCase();
	}

	function isNoOpSummary(summary: string | null | undefined): boolean {
		const trimmed = summary?.trim() ?? '';
		if (!trimmed) return false;
		return /^(no configured\b|skipped\b|nothing to\b)/i.test(trimmed);
	}

	function jobStatusBadge(job: ScheduledJobDto): { label: string; tone: BadgeTone; pulse: boolean } {
		if (job.isRunning || runningIds[job.id]) {
			return { label: 'Running', tone: 'primary', pulse: true };
		}
		if (!job.enabled) {
			return { label: 'Disabled', tone: 'neutral', pulse: false };
		}
		switch (job.lastStatus) {
			case 'SUCCEEDED':
				if (isNoOpSummary(job.lastSummary)) {
					return { label: 'Skipped', tone: 'neutral', pulse: false };
				}
				return { label: 'Succeeded', tone: 'success', pulse: false };
			case 'FAILED':
				return { label: 'Failed', tone: 'danger', pulse: false };
			case 'CANCELLED':
				return { label: 'Cancelled', tone: 'warning', pulse: false };
			case 'RUNNING':
				return { label: 'Running', tone: 'primary', pulse: true };
			default:
				return { label: 'Idle', tone: 'neutral', pulse: false };
		}
	}

	function runStatusBadge(
		status: ScheduledJobRunStatus,
		summary?: string | null
	): { label: string; tone: BadgeTone; pulse: boolean } {
		switch (status) {
			case 'SUCCEEDED':
				if (isNoOpSummary(summary)) {
					return { label: 'Skipped', tone: 'neutral', pulse: false };
				}
				return { label: 'Succeeded', tone: 'success', pulse: false };
			case 'FAILED':
				return { label: 'Failed', tone: 'danger', pulse: false };
			case 'CANCELLED':
				return { label: 'Cancelled', tone: 'warning', pulse: false };
			case 'RUNNING':
				return { label: 'Running', tone: 'primary', pulse: true };
		}
	}

	function jobOverflowItems(job: ScheduledJobDto): ActionMenuItem[] {
		return [
			{
				id: 'schedule',
				label: 'Edit schedule',
				icon: SlidersHorizontal,
				opensDialog: true,
				onselect: () => openScheduleEditor(job)
			},
			{
				id: 'history',
				label: 'View run history',
				icon: History,
				opensDialog: true,
				onselect: () => openRunHistory(job)
			}
		];
	}

	function triggerLabel(triggerType: ScheduledJobRunDto['triggerType']): string {
		switch (triggerType) {
			case 'MANUAL':
				return 'Manual';
			case 'STARTUP':
				return 'Startup';
			default:
				return 'Scheduled';
		}
	}

	async function toggleJob(job: ScheduledJobDto) {
		if (togglingIds[job.id]) return;
		togglingIds = { ...togglingIds, [job.id]: true };
		actionError = null;
		try {
			const updated = unwrap(
				await api.PATCH('/api/v1/admin/jobs/{id}', {
					params: { path: { id: job.id } },
					body: { enabled: !job.enabled }
				})
			);
			jobsQuery.setData((prev) => (prev ?? []).map((item) => (item.id === updated.id ? updated : item)));
			if (updated.enabled) {
				badgePulses.trigger(`job:${updated.id}`);
			}
			if (updated.id === 'database_backup') {
				void invalidateMiruQueries(queryKeys.adminBackups());
			}
			toggleAnnouncement = `${updated.name} ${updated.enabled ? 'enabled' : 'disabled'}.`;
		} catch (err) {
			actionError = err instanceof MiruApiError ? err.detail : `Failed to update ${job.name}.`;
		} finally {
			const next = { ...togglingIds };
			delete next[job.id];
			togglingIds = next;
		}
	}

	async function triggerRun(job: ScheduledJobDto) {
		if (runningIds[job.id] || job.isRunning || !job.supportsManualRun) return;
		runningIds = { ...runningIds, [job.id]: true };
		actionError = null;
		try {
			const run = unwrap(
				await api.POST('/api/v1/admin/jobs/{id}/run', {
					params: { path: { id: job.id } }
				})
			);
			if (run.status === 'FAILED') {
				notice = null;
				actionError = `${job.name} failed: ${run.errorDetail ?? 'Unknown error'}`;
			} else {
				toggleAnnouncement = null;
				notice = run.summary ? `${job.name}: ${run.summary}` : `${job.name} completed.`;
			}
			await jobsQuery.refetch();
			if (run.status === 'SUCCEEDED' || run.status === 'FAILED') {
				badgePulses.trigger(`job:${job.id}`);
			}
			if (job.id === 'release_update_check' && run.status === 'SUCCEEDED') {
				void invalidateMiruQueries(queryKeys.adminSystemUpdate());
			}
			if (job.id === 'database_backup') {
				void invalidateMiruQueries(queryKeys.adminBackups());
			}
			if (historyOpen && historyTarget?.id === job.id) {
				resetHistoryPagination();
				await historyQuery.refetch();
			}
		} catch (err) {
			actionError = err instanceof MiruApiError ? err.detail : `Failed to run ${job.name}.`;
		} finally {
			const next = { ...runningIds };
			delete next[job.id];
			runningIds = next;
		}
	}

	function openScheduleEditor(job: ScheduledJobDto) {
		scheduleTarget = job;
		scheduleCronInput = job.cronExpression;
		scheduleRunOnStartup = job.runOnStartup;
		scheduleError = null;
		scheduleOpen = true;
	}

	async function saveSchedule(event: SubmitEvent) {
		event.preventDefault();
		if (!scheduleTarget || scheduleSubmitting) return;
		const trimmed = scheduleCronInput.trim();
		if (!trimmed) {
			scheduleError = 'Enter a 5-field UTC cron expression or reset to default.';
			return;
		}
		scheduleSubmitting = true;
		scheduleError = null;
		notice = null;
		try {
			const updated = unwrap(
				await api.PATCH('/api/v1/admin/jobs/{id}', {
					params: { path: { id: scheduleTarget.id } },
					body: { cronExpression: trimmed, runOnStartup: scheduleRunOnStartup }
				})
			);
			jobsQuery.setData((prev) => (prev ?? []).map((item) => (item.id === updated.id ? updated : item)));
			if (updated.id === 'database_backup') {
				void invalidateMiruQueries(queryKeys.adminBackups());
			}
			notice = `Updated schedule for ${updated.name}.`;
			scheduleOpen = false;
			scheduleTarget = null;
		} catch (err) {
			scheduleError = err instanceof MiruApiError ? err.detail : 'Invalid cron expression.';
		} finally {
			scheduleSubmitting = false;
		}
	}

	async function resetScheduleToDefault() {
		if (!scheduleTarget || scheduleSubmitting) return;
		scheduleSubmitting = true;
		scheduleError = null;
		notice = null;
		try {
			const updated = unwrap(
				await api.PATCH('/api/v1/admin/jobs/{id}', {
					params: { path: { id: scheduleTarget.id } },
					body: { cronExpression: '', runOnStartup: scheduleTarget.defaultRunOnStartup }
				})
			);
			jobsQuery.setData((prev) => (prev ?? []).map((item) => (item.id === updated.id ? updated : item)));
			if (updated.id === 'database_backup') {
				void invalidateMiruQueries(queryKeys.adminBackups());
			}
			notice = `Reset ${updated.name} schedule to default (${updated.defaultCronExpression}).`;
			scheduleOpen = false;
			scheduleTarget = null;
		} catch (err) {
			scheduleError = err instanceof MiruApiError ? err.detail : 'Failed to reset schedule.';
		} finally {
			scheduleSubmitting = false;
		}
	}

	function openRunHistory(job: ScheduledJobDto) {
		resetHistoryPagination();
		historyTarget = job;
		historyOpen = true;
	}
</script>

<section aria-labelledby="scheduled-tasks-heading" class="overflow-hidden rounded-xl border border-border bg-surface shadow-xs dark:shadow-none">
	<div class="flex flex-col gap-3 border-b border-border px-4 py-3.5 sm:flex-row sm:items-start sm:justify-between">
		<div class="min-w-0 flex-1">
			<div class="flex flex-wrap items-center gap-2">
				<CalendarClock aria-hidden="true" class="h-4 w-4 shrink-0 text-fg-secondary" />
				<h2 id="scheduled-tasks-heading" class="font-heading text-sm font-semibold text-fg-primary">
					Scheduled Tasks
				</h2>
				{#if jobs.length > 0}
					<Tag tone="neutral" mono>{jobs.length}</Tag>
				{/if}
			</div>
			<p class="mt-0.5 text-xs text-fg-muted text-pretty">
				Background maintenance and sync jobs on UTC cron schedules. Run times are shown in your time zone.
			</p>
		</div>
		<Button
			variant="outline"
			size="sm"
			disabled={jobsQuery.fetching}
			onclick={() => {
				actionError = null;
				void jobsQuery.refetch();
			}}
			class="self-start shrink-0"
		>
			<RefreshCw aria-hidden="true" class={cn('h-3.5 w-3.5', refreshing && 'animate-spin motion-reduce:animate-none')} />
			Refresh
		</Button>
	</div>

	<div aria-live="polite" aria-atomic="true" class="sr-only">
		{#if toggleAnnouncement && !notice}
			<span role="status">{toggleAnnouncement}</span>
		{/if}
	</div>

	{#if notice}
		<div
			transition:modalBanner={{ duration: 220, slideY: 0 }}
			role="status"
			class="flex items-center justify-between gap-3 border-b border-border bg-success-soft px-4 py-2.5 text-xs text-success"
		>
			<div class="flex min-w-0 items-center gap-2">
				<CheckCircle2 aria-hidden="true" class="h-4 w-4 shrink-0" />
				<span class="min-w-0 break-words">{notice}</span>
			</div>
			<button
				type="button"
				aria-label="Dismiss task notice"
				onclick={() => (notice = null)}
				class="inline-flex h-6 w-6 shrink-0 cursor-pointer items-center justify-center rounded text-success/80 hover:text-success focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
			>
				<X class="h-3.5 w-3.5" aria-hidden="true" />
			</button>
		</div>
	{/if}

	{#if error}
		<div
			transition:modalBanner={{ duration: 220, slideY: 0 }}
			role="alert"
			class="flex items-center gap-2 border-b border-border bg-danger-soft px-4 py-2.5 text-xs text-danger"
		>
			<AlertTriangle aria-hidden="true" class="h-4 w-4 shrink-0" />
			<span class="min-w-0 break-words">{error}</span>
		</div>
	{/if}

	{#if loading && jobs.length === 0}
		<div role="status" aria-busy="true" data-testid="scheduled-tasks-skeleton">
			<span class="sr-only">Loading scheduled tasks…</span>
			<ul class="divide-y divide-border" aria-hidden="true">
				{#each [0, 1, 2] as idx (idx)}
					<li class="px-4 py-3.5">
						<div class="flex flex-col gap-3 lg:flex-row lg:items-start lg:justify-between">
							<div class="min-w-0 flex-1 space-y-2">
								<div class="flex flex-wrap items-center gap-1.5">
									<Skeleton class="h-4 w-40" />
									<Skeleton rounded="full" class="h-5 w-16" />
									<Skeleton rounded="md" class="h-5 w-20" />
								</div>
								<Skeleton class="h-3.5 w-3/4 max-w-md opacity-80" />
								<Skeleton tone="muted" rounded="lg" class="h-12 opacity-70" />
							</div>
							<div class="flex flex-wrap items-center gap-1.5 lg:shrink-0">
								<Skeleton tone="muted" rounded="lg" class="h-8 w-24" />
								<Skeleton tone="muted" rounded="lg" class="h-8 w-20" />
								<Skeleton tone="muted" rounded="lg" class="h-8 w-20" />
								<Skeleton tone="muted" rounded="lg" class="h-8 w-20" />
							</div>
						</div>
					</li>
				{/each}
			</ul>
		</div>
	{:else if jobs.length === 0}
		<div class="p-4">
			<EmptyState
				compact
				icon={CalendarClock}
				title="No scheduled tasks registered"
				description="Background maintenance and sync jobs will appear here once the scheduler is active."
			/>
		</div>
	{:else}
		{#if jobCategories.length >= 2}
			<div
				role="group"
				aria-label="Filter tasks by category"
				data-testid="tasks-category-filter"
				class="flex flex-wrap items-center gap-1.5 border-b border-border bg-elevated/35 px-4 py-2.5"
			>
				<button
					type="button"
					aria-pressed={selectedCategory === 'ALL'}
					onclick={() => (selectedCategory = 'ALL')}
					class={cn(
						'inline-flex min-h-8 cursor-pointer items-center gap-1.5 rounded-lg border px-2.5 py-1 font-heading text-xs font-semibold transition-colors focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring',
						selectedCategory === 'ALL'
							? 'border-border-strong bg-surface text-fg-primary shadow-xs dark:shadow-none'
							: 'border-transparent text-fg-secondary hover:bg-elevated hover:text-fg-primary'
					)}
				>
					<span>All</span>
					<span class="font-mono text-xs text-fg-muted tabular-nums">{jobs.length}</span>
				</button>
				{#each jobCategories as cat (cat.key)}
					<button
						type="button"
						aria-pressed={selectedCategory === cat.key}
						onclick={() => (selectedCategory = cat.key)}
						class={cn(
							'inline-flex min-h-8 cursor-pointer items-center gap-1.5 rounded-lg border px-2.5 py-1 font-heading text-xs font-semibold transition-colors focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring',
							selectedCategory === cat.key
								? 'border-border-strong bg-surface text-fg-primary shadow-xs dark:shadow-none'
								: 'border-transparent text-fg-secondary hover:bg-elevated hover:text-fg-primary'
						)}
					>
						<span>{cat.label}</span>
						<span class="font-mono text-xs text-fg-muted tabular-nums">{cat.count}</span>
					</button>
				{/each}
			</div>
		{/if}

		<ul
			class={cn('divide-y divide-border transition-opacity duration-150', refreshing && 'opacity-65')}
			aria-label="Scheduled tasks list"
		>
			{#each visibleJobs as job (job.id)}
				{@const badge = jobStatusBadge(job)}
				{@const isBusy = job.isRunning || Boolean(runningIds[job.id])}
				{@const isCustomCron = job.cronExpression !== job.defaultCronExpression}
				<li class="px-4 py-3.5">
					<div class="flex flex-col gap-3 lg:flex-row lg:items-start lg:justify-between">
						<div class="min-w-0 flex-1 space-y-2">
							<div class="flex flex-wrap items-center gap-1.5">
								<h3 class="font-heading text-sm font-semibold text-fg-primary">
									{job.name}
								</h3>
								<StatusBadge
									tone={badge.tone}
									pulse={badge.pulse}
									confirmPulse={badgePulses.get(`job:${job.id}`)}
								>
									{badge.label}
								</StatusBadge>
								<Tag tone="neutral">{formatCategory(job.category)}</Tag>
								{#if job.runOnStartup}
									<Tag tone="neutral">Runs at startup</Tag>
								{/if}
								{#if isCustomCron}
									<Tag tone="primary">Custom schedule</Tag>
								{/if}
							</div>

							<p class="max-w-2xl text-xs leading-relaxed text-fg-secondary text-pretty">
								{job.description}
							</p>

							<dl class="grid grid-cols-1 divide-y divide-border/70 rounded-lg bg-elevated/60 text-xs sm:grid-cols-[minmax(0,1.15fr)_minmax(0,0.95fr)_minmax(0,1.1fr)] sm:divide-x sm:divide-y-0">
								<div class="flex min-w-0 items-baseline justify-between gap-2 px-3 py-2 sm:block">
									<dt class="shrink-0 font-heading text-xs font-semibold text-fg-muted">Schedule</dt>
									<dd class="flex min-w-0 flex-wrap items-center justify-end gap-x-1.5 gap-y-1 text-fg-primary sm:mt-1 sm:justify-start">
										<span class="whitespace-nowrap">{describeCron(job.cronExpression)}</span>
										<code class="whitespace-nowrap rounded bg-surface px-1.5 py-0.5 font-mono text-xs font-medium tabular-nums text-fg-secondary">
											{job.cronExpression}
										</code>
									</dd>
								</div>

								<div class="flex min-w-0 items-baseline justify-between gap-2 px-3 py-2 sm:block">
									<dt class="shrink-0 font-heading text-xs font-semibold text-fg-muted">Last run</dt>
									<dd class="flex min-w-0 flex-wrap items-center justify-end gap-x-1.5 gap-y-0.5 text-fg-primary sm:mt-1 sm:justify-start">
										{#if job.lastRunAtMs != null}
											<span class="inline-flex flex-wrap items-center gap-x-1.5 gap-y-0.5">
												<Timestamp at={job.lastRunAtMs} class="whitespace-nowrap text-xs text-fg-primary" />
												{#if job.lastDurationMs != null}
													<span class="whitespace-nowrap rounded bg-surface px-1.5 py-0.5 font-mono text-xs tabular-nums text-fg-secondary">
														{formatDurationMs(job.lastDurationMs)}
													</span>
												{/if}
											</span>
										{:else}
											<span class="text-fg-muted">Never run</span>
										{/if}
									</dd>
								</div>

								<div class="flex min-w-0 items-baseline justify-between gap-2 px-3 py-2 sm:block">
									<dt class="shrink-0 font-heading text-xs font-semibold text-fg-muted">Next run</dt>
									<dd class="flex min-w-0 flex-wrap items-center justify-end gap-x-1.5 gap-y-0.5 text-fg-primary sm:mt-1 sm:justify-start">
										{#if !job.enabled}
											<span class="text-fg-muted">Paused</span>
										{:else if job.nextRunAtMs != null}
											<Clock aria-hidden="true" class="h-3.5 w-3.5 shrink-0 text-fg-muted" />
											<Timestamp at={job.nextRunAtMs} absolute class="whitespace-nowrap text-xs text-fg-primary" />
											<span class="whitespace-nowrap font-mono text-xs text-fg-muted">
												{formatTimeZoneShortLabel(preferencesStore.prefs.timeZone, job.nextRunAtMs)}
											</span>
										{:else}
											<span class="text-fg-muted">Pending</span>
										{/if}
									</dd>
								</div>
							</dl>

							{#if job.lastError}
								<p class="flex items-start gap-1.5 text-xs text-danger">
									<AlertTriangle aria-hidden="true" class="mt-0.5 h-3.5 w-3.5 shrink-0" />
									<span class="min-w-0 break-words">{job.lastError}</span>
								</p>
							{:else if job.lastSummary}
								<p class="text-xs text-fg-secondary break-words">
									{job.lastSummary}
								</p>
							{/if}
						</div>

						<div class="flex flex-wrap items-center gap-1.5 lg:shrink-0 lg:justify-end">
							<button
								type="button"
								role="switch"
								aria-checked={job.enabled}
								aria-label={`Enable ${job.name}`}
								disabled={Boolean(togglingIds[job.id])}
								onclick={() => toggleJob(job)}
								class={cn(
									'inline-flex h-8 cursor-pointer items-center gap-2 rounded-lg px-2 font-heading text-xs font-semibold transition-colors motion-reduce:transition-none focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring disabled:cursor-not-allowed disabled:opacity-50 [-webkit-tap-highlight-color:transparent]',
									job.enabled
										? 'text-fg-primary hover:bg-elevated'
										: 'text-fg-muted hover:bg-elevated hover:text-fg-primary'
								)}
							>
								<span
									aria-hidden="true"
									class={cn(
										'relative inline-flex h-5 w-9 shrink-0 items-center rounded-full border transition-[background-color,border-color] duration-[220ms] ease-[var(--ease-in-out)] motion-reduce:transition-none',
										job.enabled ? 'border-switch-on bg-switch-on' : 'border-border-strong bg-subtle'
									)}
								>
									<span
										data-size="sm"
										data-state={job.enabled ? 'checked' : 'unchecked'}
										class={cn(
											'miru-switch-thumb inline-block rounded-full shadow-xs motion-reduce:transition-none',
											job.enabled ? 'bg-switch-knob-on' : 'bg-white'
										)}
									></span>
								</span>
								<span class="min-w-[3.5rem] text-left">{job.enabled ? 'Enabled' : 'Disabled'}</span>
							</button>

							<span aria-hidden="true" class="hidden h-4 w-px bg-border sm:inline-block"></span>

							<Button
								variant="secondary"
								size="sm"
								disabled={isBusy || !job.supportsManualRun}
								onclick={() => triggerRun(job)}
							>
								{#if isBusy}
									<Loader2 aria-hidden="true" class="h-3.5 w-3.5 animate-spin motion-reduce:animate-none" />
									Running…
								{:else}
									<Play aria-hidden="true" class="h-3.5 w-3.5" />
									Run Now
								{/if}
							</Button>

							<ActionMenu
								label={`More actions for ${job.name}`}
								items={jobOverflowItems(job)}
							/>
						</div>
					</div>
				</li>
			{/each}
		</ul>
	{/if}
</section>

<!-- Schedule Editor Sheet -->
<Sheet
	bind:open={scheduleOpen}
	onOpenChange={(open) => {
		scheduleOpen = open;
	}}
	onOpenChangeComplete={(open) => {
		if (!open && !scheduleOpen) {
			scheduleTarget = null;
			scheduleError = null;
		}
	}}
	showCloseButton={false}
	title={scheduleTarget ? `Schedule · ${scheduleTarget.name}` : 'Edit Schedule'}
	description="5-field UTC cron expression (minute hour day-of-month month day-of-week)"
>
	{#if scheduleTarget}
		<form class="flex flex-col gap-4" onsubmit={saveSchedule}>
			{#if scheduleError}
				<div
					transition:modalBanner={{ duration: 200 }}
					role="alert"
					class="rounded-lg border border-danger/40 bg-danger-soft px-3 py-2 text-xs text-danger"
				>
					{scheduleError}
				</div>
			{/if}

			<div class="space-y-1.5">
				<label for="cron-expression-input" class="block font-heading text-xs font-semibold text-fg-primary">
					Cron expression (UTC)
				</label>
				<input
					id="cron-expression-input"
					type="text"
					bind:value={scheduleCronInput}
					placeholder={scheduleTarget.defaultCronExpression}
					aria-invalid={scheduleError ? 'true' : undefined}
					autocomplete="off"
					spellcheck="false"
					class="h-10 w-full rounded-lg border border-input-border bg-canvas px-3 py-2 font-mono text-sm text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
				/>
				<p class="text-xs text-fg-secondary">
					Preview: <span class="font-medium text-fg-primary">{describeCron(scheduleCronInput)}</span>
				</p>
				<p class="text-xs text-fg-muted">
					Default: <code class="rounded bg-elevated px-1.5 py-0.5 font-mono text-xs tabular-nums text-fg-secondary">{scheduleTarget.defaultCronExpression}</code>
				</p>
			</div>

			<div class="space-y-1.5">
				<span class="block font-heading text-xs font-semibold text-fg-secondary">Quick presets</span>
				<div class="flex flex-wrap items-center gap-1.5" data-testid="cron-presets">
					{#each CRON_PRESETS as preset (preset.cron)}
						{@const active = scheduleCronInput.trim() === preset.cron}
						<button
							type="button"
							disabled={scheduleSubmitting}
							onclick={() => {
								scheduleCronInput = preset.cron;
								scheduleError = null;
							}}
							class={cn(
								'inline-flex min-h-8 cursor-pointer items-center gap-1.5 rounded-lg border px-2.5 py-1 text-xs transition-colors focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring disabled:cursor-not-allowed disabled:opacity-50',
								active
									? 'border-accent/50 bg-accent-soft font-semibold text-accent-hi'
									: 'border-border bg-elevated/45 text-fg-secondary hover:border-border-strong hover:bg-elevated hover:text-fg-primary'
							)}
						>
							<span>{preset.label}</span>
							<code class="font-mono text-xs opacity-80">{preset.cron}</code>
						</button>
					{/each}
				</div>
				<p class="text-xs text-fg-muted">
					Fields: <code class="font-mono text-fg-secondary">min (0–59)</code> · <code class="font-mono text-fg-secondary">hour (0–23)</code> · <code class="font-mono text-fg-secondary">day (1–31)</code> · <code class="font-mono text-fg-secondary">month (1–12)</code> · <code class="font-mono text-fg-secondary">weekday (0–6, Sun=0)</code>
				</p>
			</div>

			<div class="flex items-start justify-between gap-4 rounded-lg bg-elevated/60 px-3.5 py-3">
				<div class="min-w-0 space-y-0.5">
					<label for="run-on-startup-switch" class="block cursor-pointer font-heading text-xs font-semibold text-fg-primary">
						Run at startup
					</label>
					<p class="text-xs text-fg-secondary">
						Run this task once automatically whenever Miru starts.
					</p>
					<p class="text-xs text-fg-muted">
						Default: <span class="font-medium text-fg-secondary">{scheduleTarget.defaultRunOnStartup ? 'On' : 'Off'}</span>
					</p>
				</div>
				<Switch
					id="run-on-startup-switch"
					bind:checked={scheduleRunOnStartup}
					disabled={scheduleSubmitting}
					class="mt-0.5"
				/>
			</div>

			<div class="flex flex-wrap items-center justify-between gap-2 border-t border-border pt-3">
				<Button
					type="button"
					variant="ghost"
					size="md"
					disabled={scheduleSubmitting ||
						(scheduleTarget.cronExpression === scheduleTarget.defaultCronExpression &&
							scheduleTarget.runOnStartup === scheduleTarget.defaultRunOnStartup)}
					onclick={resetScheduleToDefault}
				>
					<RotateCcw aria-hidden="true" class="h-3.5 w-3.5" />
					Reset to default
				</Button>
				<div class="flex items-center gap-2">
					<Button
						type="button"
						variant="outline"
						size="md"
						disabled={scheduleSubmitting}
						onclick={() => (scheduleOpen = false)}
					>
						Cancel
					</Button>
					<Button type="submit" variant="primary" size="md" disabled={scheduleSubmitting}>
						{#if scheduleSubmitting}
							<Loader2 aria-hidden="true" class="h-3.5 w-3.5 animate-spin motion-reduce:animate-none" />
							Saving…
						{:else}
							Save schedule
						{/if}
					</Button>
				</div>
			</div>
		</form>
	{/if}
</Sheet>

<!-- Run History Sheet -->
<Sheet
	bind:open={historyOpen}
	onOpenChange={(open) => {
		historyOpen = open;
	}}
	onOpenChangeComplete={(open) => {
		if (!open && !historyOpen) {
			resetHistoryPagination();
			historyTarget = null;
		}
	}}
	title={historyTarget ? `Run History · ${historyTarget.name}` : 'Run History'}
	description="Recent scheduled and manual runs, newest first."
>
	{#if historyError}
		<div
			transition:modalBanner={{ duration: 200 }}
			role="alert"
			class="rounded-lg border border-danger/40 bg-danger-soft px-3 py-2 text-xs text-danger"
		>
			{historyError}
		</div>
	{:else if historyLoading}
		<div role="status" aria-busy="true" data-testid="run-history-skeleton">
			<span class="sr-only">Loading run history…</span>
			<ul class="divide-y divide-border" aria-hidden="true">
				{#each [0, 1, 2] as idx (idx)}
					<li class="py-3 first:pt-0 last:pb-0">
						<div class="flex items-center justify-between gap-2">
							<div class="flex items-center gap-1.5">
								<Skeleton rounded="full" class="h-5 w-16" />
								<Skeleton rounded="md" class="h-5 w-16" />
							</div>
							<Skeleton class="h-3.5 w-12" />
						</div>
						<Skeleton class="mt-2 h-3.5 w-36 opacity-80" />
						<Skeleton class="mt-1.5 h-3.5 w-52 opacity-60" />
					</li>
				{/each}
			</ul>
		</div>
	{:else if historyRuns.length === 0}
		<EmptyState
			icon={History}
			title="No runs recorded yet"
			description="Execution logs will appear here after the task runs on schedule or manually."
		/>
	{:else}
		<ul class="divide-y divide-border" aria-label="Task run history">
			{#each historyRuns as run (run.id)}
				{@const badge = runStatusBadge(run.status, run.summary)}
				<li class="py-3 first:pt-0 last:pb-0">
					<div class="flex flex-wrap items-center justify-between gap-2">
						<div class="flex flex-wrap items-center gap-1.5">
							<StatusBadge tone={badge.tone} pulse={badge.pulse}>{badge.label}</StatusBadge>
							<Tag tone="neutral">{triggerLabel(run.triggerType)}</Tag>
						</div>
						<span class="font-mono text-xs tabular-nums text-fg-secondary">
							{formatDurationMs(run.durationMs)}
						</span>
					</div>
					<div class="mt-1.5 text-xs text-fg-muted">
						<Timestamp at={run.startedAtMs} class="text-xs text-fg-secondary" />
					</div>
					{#if run.errorDetail}
						<p class="mt-1 text-xs text-danger break-words">{run.errorDetail}</p>
					{:else if run.summary}
						<p class="mt-1 text-xs text-fg-secondary break-words">{run.summary}</p>
					{/if}
				</li>
			{/each}
		</ul>

		{#if historyHasMore}
			<div bind:this={historyLoadMoreEl} class="mt-3 flex flex-col items-center gap-2 border-t border-border pt-3">
				{#if loadMoreHistoryError}
					<div
						role="alert"
						class="flex w-full items-center justify-between gap-2 rounded-lg border border-danger/40 bg-danger-soft px-3 py-2 text-xs text-danger"
					>
						<span>{loadMoreHistoryError}</span>
						<Button variant="outline" size="sm" onclick={() => void loadMoreHistory()}>
							Retry
						</Button>
					</div>
				{:else}
					<Button
						type="button"
						variant="outline"
						size="sm"
						class="min-h-11 w-full sm:min-h-8"
						disabled={loadingMoreHistory}
						onclick={() => void loadMoreHistory()}
					>
						{#if loadingMoreHistory}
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
</Sheet>
