<script lang="ts">
	import ExternalLink from '@lucide/svelte/icons/external-link';
	import Film from '@lucide/svelte/icons/film';
	import History from '@lucide/svelte/icons/history';
	import Library from '@lucide/svelte/icons/library';
	import LoaderCircle from '@lucide/svelte/icons/loader-circle';
	import Lock from '@lucide/svelte/icons/lock';
	import MessageSquarePlus from '@lucide/svelte/icons/message-square-plus';
	import RotateCw from '@lucide/svelte/icons/rotate-cw';
	import Send from '@lucide/svelte/icons/send';
	import Tv from '@lucide/svelte/icons/tv';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type {
		ReportedIssueCorrelatedPlayDto,
		ReportedIssueDetailResponse,
		ReportedIssueExternalLinkDto,
		ReportedIssueItemDto
	} from '$api/types';
	import ProxiedImage from '$components/miru/ProxiedImage.svelte';
	import ServerProviderGlyph from '$components/miru/ServerProviderGlyph.svelte';
	import Button, { buttonVariants } from '$components/ui/Button.svelte';
	import SegmentedControl, { type SegmentOption } from '$components/ui/SegmentedControl.svelte';
	import Select, { type SelectOption } from '$components/ui/Select.svelte';
	import Sheet from '$components/ui/Sheet.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import Timestamp from '$components/ui/Timestamp.svelte';
	import { formatClockMs } from '$lib/format/datetime';
	import {
		formatCodecFlow,
		formatPlayerPlatformApp,
		formatResolutionLabel,
		getDecisionMeta
	} from '$lib/format/streams';
	import {
		createMiruQuery,
		invalidateMiruQueries,
		queryKeys
	} from '$lib/query/createMiruQuery.svelte';
	import { cn } from '$lib/utils';
	import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
	import { toastsStore } from '$stores/toasts.svelte';
	import IssueActionControls from './IssueActionControls.svelte';
	import IssueDiagnosticsSection from './IssueDiagnosticsSection.svelte';
	import {
		formatIssueActivityKind,
		formatIssueAuthorRole,
		formatIssueCategoryLabel,
		formatIssueEpisodeLabel,
		formatIssueMediaTypeLabel,
		formatIssueSourceActionLabel,
		formatIssueStatus,
		hasIssueDecision,
		isTvIssueMediaType,
		issueReporterHref,
		safeIssueExternalUrl,
		type IssueDecisionResult
	} from './issueHelpers';

	const MAX_REPLY_LENGTH = 2000;
	const REPLY_COUNTER_THRESHOLD = 1600;

	type ReplyMode = 'internal' | 'reporter';

	type Props = {
		issueId: string | null;
		fallbackItem?: ReportedIssueItemDto | null;
		onClose: () => void;
		onCloseAutoFocus?: (e: Event) => void;
		onIssueUpdated?: (detail: ReportedIssueDetailResponse) => void;
	};

	let {
		issueId,
		fallbackItem = null,
		onClose,
		onCloseAutoFocus,
		onIssueUpdated
	}: Props = $props();

	const uid = $props.id();
	const replyTextareaId = `${uid}-reply-textarea`;

	let nestedPopoverOpen = $state(false);
	let busyStatusAction = $state<'resolve' | 'dismiss' | 'reopen' | null>(null);
	let statusError = $state<{ message: string; conflict: boolean } | null>(null);
	let replyMessage = $state('');
	let replyTargetReportId = $state('all');
	let replyMode = $state<ReplyMode>('internal');
	let replySubmitting = $state(false);
	let replyError = $state<string | null>(null);
	let discardPromptOpen = $state(false);
	let trackedIssueId = $state<string | null>(null);

	$effect(() => {
		const currentId = issueId;
		if (trackedIssueId !== currentId) {
			trackedIssueId = currentId;
			nestedPopoverOpen = false;
			busyStatusAction = null;
			statusError = null;
			replyMessage = '';
			replyTargetReportId = 'all';
			replyMode = 'internal';
			replySubmitting = false;
			replyError = null;
			discardPromptOpen = false;
		}
	});

	const open = $derived(issueId !== null);
	const isMutating = $derived(replySubmitting || busyStatusAction !== null);
	const hasUnsavedReply = $derived(replyMessage.trim().length > 0);

	const detailQuery = createMiruQuery<ReportedIssueDetailResponse>(() => {
		const id = issueId;
		return {
			key: id ? queryKeys.adminIssueDetail(id) : null,
			enabled: id !== null,
			cache: false,
			keepPreviousData: false,
			fallbackError: "Couldn't load issue details.",
			fetcher: (signal) =>
				api
					.GET('/api/v1/admin/issues/{id}', {
						params: { path: { id: id! } },
						signal
					})
					.then(unwrap)
		};
	});

	const detail = $derived(
		issueId !== null && detailQuery.data?.item.id === issueId ? detailQuery.data : null
	);
	const item = $derived(detail?.item ?? (fallbackItem?.id === issueId ? fallbackItem : null));
	const canReply = $derived(hasIssueDecision(item, 'reply'));
	const isInternalReplyMode = $derived(Boolean(item?.supportsInternalNotes && replyMode === 'internal'));
	const hasStatusAction = $derived(
		hasIssueDecision(item, 'resolve') ||
			hasIssueDecision(item, 'dismiss') ||
			hasIssueDecision(item, 'reopen') ||
			(item?.sourceAccessMode === 'READ_ONLY' && item.status === 'open')
	);
	const replyModeOptions: ReadonlyArray<SegmentOption<ReplyMode>> = [
		{ value: 'internal', label: 'Internal note', icon: Lock },
		{ value: 'reporter', label: 'Reporter reply', icon: MessageSquarePlus }
	];
	const reportTargetOptions = $derived.by((): ReadonlyArray<SelectOption<string>> => {
		const reports = detail?.reports ?? [];
		if (reports.length <= 1) return [];
		return [
			{ value: 'all', label: `All reporters (${reports.length})` },
			...reports.map((report, index) => ({
				value: report.id,
				label: report.reporterDisplayName || `Reporter #${index + 1}`
			}))
		];
	});

	function handleBeforeClose(): boolean {
		if (isMutating) return false;
		if (hasUnsavedReply && !discardPromptOpen) {
			discardPromptOpen = true;
			return false;
		}
		discardPromptOpen = false;
		return true;
	}

	function confirmDiscardAndClose() {
		replyMessage = '';
		replyError = null;
		discardPromptOpen = false;
		onClose();
	}

	async function handleStatusDecision(
		kind: 'resolve' | 'dismiss' | 'reopen',
		note?: string
	): Promise<IssueDecisionResult> {
		if (!item || busyStatusAction) {
			return { ok: false, error: 'Issue is unavailable.' };
		}
		busyStatusAction = kind;
		statusError = null;
		try {
			let updated: ReportedIssueDetailResponse;
			if (kind === 'resolve') {
				updated = await api
					.POST('/api/v1/admin/issues/{id}/resolve', {
						params: { path: { id: item.id } },
						body: { note: note ?? null, expectedRevision: item.revision ?? null }
					})
					.then(unwrap);
			} else if (kind === 'dismiss') {
				updated = await api
					.POST('/api/v1/admin/issues/{id}/dismiss', {
						params: { path: { id: item.id } },
						body: { note: note ?? null, expectedRevision: item.revision ?? null }
					})
					.then(unwrap);
			} else {
				updated = await api
					.POST('/api/v1/admin/issues/{id}/reopen', {
						params: { path: { id: item.id } },
						body: { expectedRevision: item.revision ?? null }
					})
					.then(unwrap);
			}
			detailQuery.setData(updated);
			if (onIssueUpdated) {
				onIssueUpdated(updated);
			} else {
				void invalidateMiruQueries('admin:issues');
			}
			const toastTitle =
				kind === 'resolve'
					? 'Issue resolved'
					: kind === 'dismiss'
						? 'Issue dismissed'
						: 'Issue reopened';
			toastsStore.push({
				title: toastTitle,
				tone: 'success',
				variant: 'compact',
				dedupeKey: `admin:issues:decision:${item.id}`
			});
			return { ok: true, detail: updated };
		} catch (err) {
			const conflict = err instanceof MiruApiError && err.status === 409;
			const msg =
				err instanceof MiruApiError
					? err.detail
					: `Couldn't ${kind} this issue. Please try again.`;
			// Always show conflicts and direct (non-popover) Reopen failures in the inline banner.
			if (conflict || kind === 'reopen') {
				statusError = { message: msg, conflict };
			}
			return { ok: false, error: msg, conflict };
		} finally {
			busyStatusAction = null;
		}
	}

	async function handleReplySubmit() {
		if (!item || replySubmitting) return;
		const trimmed = replyMessage.trim();
		if (!trimmed) {
			replyError = 'Enter a message before sending.';
			return;
		}
		replySubmitting = true;
		replyError = null;
		try {
			const isInternal = Boolean(item.supportsInternalNotes && replyMode === 'internal');
			const targetReport = !isInternal && replyTargetReportId !== 'all' ? replyTargetReportId : null;
			const updated = await api
				.POST('/api/v1/admin/issues/{id}/replies', {
					params: { path: { id: item.id } },
					body: {
						message: trimmed,
						targetReportId: targetReport,
						reporterVisible: !isInternal
					}
				})
				.then(unwrap);
			detailQuery.setData(updated);
			replyMessage = '';
			replyTargetReportId = 'all';
			discardPromptOpen = false;
			if (onIssueUpdated) {
				onIssueUpdated(updated);
			} else {
				void invalidateMiruQueries('admin:issues');
			}
			toastsStore.push({
				title: isInternal ? 'Internal note saved' : 'Reply sent',
				tone: 'success',
				variant: 'compact',
				dedupeKey: `admin:issues:reply:${item.id}`
			});
		} catch (err) {
			replyError =
				err instanceof MiruApiError ? err.detail : "Couldn't send reply. Please try again.";
		} finally {
			replySubmitting = false;
		}
	}

	async function refreshIssueDetail() {
		statusError = null;
		await detailQuery.refetch();
	}

	const status = $derived(item ? formatIssueStatus(item.status) : null);
	const categoryLabel = $derived(item ? formatIssueCategoryLabel(item.category) : null);
	const episodeLabel = $derived(item ? formatIssueEpisodeLabel(item) : null);
	const mediaTypeLabel = $derived(item ? formatIssueMediaTypeLabel(item.mediaType) : null);
	const isTv = $derived(item ? isTvIssueMediaType(item.mediaType) : false);
	const reporterHref = $derived(item ? issueReporterHref(item) : null);
	const canOpenMedia = $derived(Boolean(item?.mediaAvailable && item?.liveRatingKey));

	const safeExternalLinks = $derived.by((): Array<{ link: ReportedIssueExternalLinkDto; url: string }> => {
		const rawLinks: ReadonlyArray<ReportedIssueExternalLinkDto> =
			detail && detail.externalLinks.length > 0
				? detail.externalLinks
				: item?.externalUrl
					? [
							{
								sourceType: item.sourceType,
								sourceInstanceId: item.sourceInstanceId,
								displayName: item.sourceDisplayName,
								externalIssueId: item.externalIssueId,
								externalUrl: item.externalUrl
							}
						]
					: [];
		const result: Array<{ link: ReportedIssueExternalLinkDto; url: string }> = [];
		const seen = new Set<string>();
		for (const link of rawLinks) {
			const url = safeIssueExternalUrl(link.externalUrl);
			if (!url || seen.has(url)) continue;
			seen.add(url);
			result.push({ link, url });
		}
		return result;
	});

	const hasLinks = $derived(canOpenMedia || safeExternalLinks.length > 0);
	const hasActionsBox = $derived(hasStatusAction || statusError !== null || hasLinks);

	const historyHref = $derived.by(() => {
		if (!item) return '/history';
		const params = new URLSearchParams();
		params.set('q', item.title);
		const sid = item.liveServerId ?? item.serverId;
		if (sid) params.set('serverId', sid);
		return `/history?${params.toString()}`;
	});

	function playHistoryHref(play: ReportedIssueCorrelatedPlayDto): string {
		const params = new URLSearchParams();
		params.set('q', play.title);
		if (play.userId) params.set('userId', play.userId);
		if (play.serverId) params.set('serverId', play.serverId);
		return `/history?${params.toString()}`;
	}

	function openInLibrary() {
		if (!item?.mediaAvailable || !item?.liveRatingKey) return;
		const targetKey = item.liveRatingKey;
		const targetServer = item.liveServerId ?? undefined;
		const title = item.title;
		const preferSeries = isTvIssueMediaType(item.mediaType);
		onClose();
		void mediaDetailsModal.open(targetKey, {
			serverId: targetServer,
			title,
			preferSeries
		});
	}
</script>

<Sheet
	{open}
	busy={isMutating}
	ignoreOutsideAndEscape={nestedPopoverOpen}
	onBeforeClose={handleBeforeClose}
	{onCloseAutoFocus}
	onOpenChange={(next) => {
		if (!next) onClose();
	}}
	title={item?.title ?? 'Reported Issue'}
	description={item
		? [mediaTypeLabel, episodeLabel, item.year, item.sourceDisplayName].filter(Boolean).join(' · ')
		: 'Issue details, diagnostics, and correlated playback'}
	contentClass="md:max-w-[560px]"
>
	{#snippet banner()}
		{#if discardPromptOpen}
			<div
				role="alert"
				data-testid="issue-discard-reply-banner"
				class="flex flex-wrap items-center justify-between gap-2 border-b border-warning/45 bg-warning-soft/70 px-5 py-2.5 text-xs text-fg-primary"
			>
				<span class="font-medium">Discard your unsaved {isInternalReplyMode ? 'note' : 'reply'}?</span>
				<div class="flex items-center gap-1.5">
					<Button
						variant="ghost"
						size="sm"
						class="min-h-11 sm:min-h-7"
						onclick={() => {
							discardPromptOpen = false;
						}}
					>
						Keep editing
					</Button>
					<Button
						variant="destructive"
						size="sm"
						class="min-h-11 sm:min-h-7"
						onclick={confirmDiscardAndClose}
					>
						Discard
					</Button>
				</div>
			</div>
		{/if}
	{/snippet}

	{#if detailQuery.loading && !item}
		<div role="status" aria-busy="true" class="flex flex-col gap-4">
			<span class="sr-only">Loading issue details…</span>
			<div class="flex items-start gap-3">
				<Skeleton rounded="md" class="h-24 w-16 shrink-0" />
				<div class="flex flex-1 flex-col gap-2">
					<Skeleton class="h-4 w-44" />
					<Skeleton tone="muted" class="h-3.5 w-32" />
					<Skeleton tone="muted" class="h-3.5 w-24" />
				</div>
			</div>
			<Skeleton rounded="xl" class="h-20 w-full" />
			<Skeleton rounded="xl" class="h-28 w-full" />
		</div>
	{:else if detailQuery.error && !item}
		<div
			role="alert"
			class="flex flex-col gap-3 rounded-xl border border-danger/50 bg-danger-soft p-4 text-xs text-danger"
		>
			<p>{detailQuery.error}</p>
			<div class="flex justify-end">
				<Button variant="outline" size="sm" class="min-h-11 sm:min-h-8" onclick={() => void detailQuery.refetch()}>
					<RotateCw class="h-3.5 w-3.5" aria-hidden="true" />
					Try again
				</Button>
			</div>
		</div>
	{:else if item && status}
		<div class="flex flex-col gap-5" data-testid="issue-detail-sheet-body">
			<!-- Media Header -->
			<div class="flex items-start gap-3.5">
				{#if item.thumbUrl}
					<ProxiedImage
						src={item.thumbUrl}
						serverId={item.liveServerId ?? undefined}
						alt=""
						fallbackLabel={item.title}
						variant="poster"
						width={64}
						height={96}
						aspect="poster"
						sizes="64px"
						eager
						class="h-24 w-16 shrink-0 rounded-lg"
					/>
				{:else}
					<span
						aria-hidden="true"
						class="flex h-24 w-16 shrink-0 items-center justify-center rounded-lg border border-border bg-elevated text-fg-muted"
					>
						{#if isTv}
							<Tv class="h-6 w-6" />
						{:else}
							<Film class="h-6 w-6" />
						{/if}
					</span>
				{/if}

				<div class="flex min-w-0 flex-1 flex-col gap-2">
					<div class="flex flex-wrap items-center gap-1.5">
						<StatusBadge tone={status.tone}>
							{status.label}
						</StatusBadge>
						{#if categoryLabel}
							<Tag tone="neutral">{categoryLabel}</Tag>
						{/if}
						<Tag tone="neutral" class="gap-1">
							{#if item.sourceType === 'silo'}
								<ServerProviderGlyph serverType="silo" class="h-3 w-3 shrink-0 text-fg-muted" />
							{/if}
							<span>{item.sourceDisplayName}</span>
						</Tag>
						{#if item.reportCount > 1}
							<Tag tone="neutral" mono>{item.reportCount} reports</Tag>
						{/if}
					</div>

					<dl class="grid grid-cols-[auto_minmax(0,1fr)] gap-x-3 gap-y-1 text-xs">
						<dt class="text-fg-muted">Reporter</dt>
						<dd class="min-w-0 truncate text-fg-primary">
							{#if reporterHref}
								<a
									href={reporterHref}
									onclick={onClose}
									class="-my-2 inline-flex min-h-11 items-center py-2 font-heading font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:my-0 sm:min-h-0 sm:py-0"
								>
									{item.reporterDisplayName}
								</a>
							{:else}
								<span class="font-medium">{item.reporterDisplayName}</span>
							{/if}
						</dd>

						<dt class="text-fg-muted">Reported</dt>
						<dd class="text-fg-primary">
							<Timestamp at={item.reportedAtMs} absolute />
						</dd>

						<dt class="text-fg-muted">Updated</dt>
						<dd class="text-fg-primary">
							<Timestamp at={item.updatedAtMs} absolute />
						</dd>

						{#if item.resolvedAtMs}
							<dt class="text-fg-muted">Resolved</dt>
							<dd class="text-fg-primary">
								<Timestamp at={item.resolvedAtMs} absolute />
							</dd>
						{/if}

						{#if item.mirroredSources.length > 0}
							<dt class="text-fg-muted">Also in</dt>
							<dd class="text-fg-primary">
								{item.mirroredSources.map((m) => m.displayName).join(', ')}
							</dd>
						{/if}
					</dl>
				</div>
			</div>

			<!-- Actions & Source Deep-Links -->
			{#if hasActionsBox}
				<div class="flex flex-col gap-2.5 rounded-2xl border border-border bg-elevated/50 p-3">
					{#if hasStatusAction}
						<IssueActionControls
							{item}
							busyAction={busyStatusAction}
							popoverAlign="start"
							onDecision={handleStatusDecision}
							onPopoverOpenChange={(isOpen) => {
								nestedPopoverOpen = isOpen;
							}}
						/>
					{/if}

					{#if statusError}
						<div
							role="alert"
							data-testid={statusError.conflict ? 'issue-conflict-banner' : 'issue-status-error-banner'}
							class={cn(
								'flex flex-wrap items-center justify-between gap-2 rounded-lg border px-3 py-2 text-xs',
								statusError.conflict
									? 'border-warning/45 bg-warning-soft/60 text-fg-primary'
									: 'border-danger/45 bg-danger-soft text-danger'
							)}
						>
							<span class="min-w-0 flex-1 text-pretty">{statusError.message}</span>
							{#if statusError.conflict}
								<Button
									variant="outline"
									size="sm"
									class="min-h-11 bg-surface sm:min-h-7"
									onclick={() => void refreshIssueDetail()}
								>
									<RotateCw class="h-3 w-3" aria-hidden="true" />
									Refresh
								</Button>
							{/if}
						</div>
					{/if}

					{#if hasLinks}
						<div
							class={cn(
								'flex flex-wrap items-center gap-2',
								(hasStatusAction || statusError !== null) && 'border-t border-border/60 pt-2.5'
							)}
						>
							{#if canOpenMedia}
								<Button
									variant="outline"
									size="sm"
									class="min-h-11 bg-surface sm:min-h-8"
									data-testid="issue-detail-media-link"
									onclick={openInLibrary}
								>
									<Library class="h-3.5 w-3.5" aria-hidden="true" />
									View in Library
								</Button>
							{/if}

							{#each safeExternalLinks as { link, url } (`${link.sourceType}:${link.sourceInstanceId}:${link.externalIssueId}`)}
								<a
									href={url}
									target="_blank"
									rel="noopener noreferrer"
									class={cn(buttonVariants({ variant: 'outline', size: 'sm' }), 'min-h-11 bg-surface sm:min-h-8')}
								>
									<span>{formatIssueSourceActionLabel(link.sourceType, link.displayName)}</span>
									<ExternalLink class="h-3.5 w-3.5 shrink-0 text-fg-muted" aria-hidden="true" />
									<span class="sr-only"> (opens in a new tab)</span>
								</a>
							{/each}
						</div>
					{/if}
				</div>
			{/if}

			{#if item.summaryText}
				<section aria-label="Issue summary" class="rounded-xl border border-border bg-elevated/40 px-3.5 py-3 text-xs">
					<h3 class="font-heading font-semibold text-fg-primary">Summary</h3>
					<p class="mt-1 max-w-[68ch] leading-relaxed text-pretty break-words text-fg-secondary">
						{item.summaryText}
					</p>
				</section>
			{/if}

			{#if item.resolutionNote}
				<section aria-label="Resolution note" class="rounded-xl border border-success/35 bg-success-soft/45 px-3.5 py-3 text-xs">
					<h3 class="font-heading font-semibold text-fg-primary">Resolution note</h3>
					<p class="mt-1 max-w-[68ch] leading-relaxed text-pretty break-words text-fg-secondary">
						{item.resolutionNote}
					</p>
				</section>
			{/if}

			{#if detailQuery.loading && !detail}
				<div role="status" aria-busy="true" class="flex flex-col gap-3">
					<span class="sr-only">Loading reports and diagnostics…</span>
					<Skeleton rounded="xl" class="h-24 w-full" />
					<Skeleton rounded="xl" class="h-20 w-full" />
				</div>
			{:else if detailQuery.error}
				<div
					role="alert"
					class="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-danger/40 bg-danger-soft/60 px-3.5 py-2.5 text-xs text-danger"
				>
					<span>{detailQuery.error}</span>
					<Button variant="outline" size="sm" class="min-h-11 sm:min-h-7" onclick={() => void detailQuery.refetch()}>
						<RotateCw class="h-3 w-3" aria-hidden="true" />
						Retry
					</Button>
				</div>
			{/if}

			{#if detail}
				<!-- Individual User Reports -->
				{#if detail.reports.length > 0}
					<section aria-label="User reports" data-testid="issue-reports-section" class="flex flex-col gap-2">
						<h3 class="font-heading text-xs font-semibold text-fg-primary">
							Reports <span class="font-mono font-normal text-fg-muted tabular-nums">({detail.reports.length})</span>
						</h3>
						<ul class="divide-y divide-border/70 rounded-xl border border-border bg-elevated/40 text-xs">
							{#each detail.reports as report, idx (`${report.id}:${report.createdAtMs}:${idx}`)}
								<li class="flex flex-col gap-1 px-3.5 py-2.5">
									<div class="flex flex-wrap items-center justify-between gap-x-2 gap-y-0.5">
										<span class="font-heading font-semibold text-fg-primary">
											{report.reporterDisplayName || 'Reporter'}
										</span>
										<div class="flex items-center gap-2 text-fg-muted">
											{#if report.positionMs != null && report.positionMs > 0}
												<span class="font-mono tabular-nums">at {formatClockMs(report.positionMs)}</span>
											{/if}
											<Timestamp at={report.createdAtMs} />
										</div>
									</div>
									<p class="max-w-[68ch] leading-relaxed text-pretty break-words text-fg-secondary">
										{report.description}
									</p>
								</li>
							{/each}
						</ul>
					</section>
				{/if}

				<!-- Unified Activity / Comment Timeline & Reply Composer -->
				{#if detail.activity.length > 0 || canReply}
					<section aria-label="Activity and comments" data-testid="issue-activity-section" class="flex flex-col gap-3">
						<h3 class="font-heading text-xs font-semibold text-fg-primary">
							Activity &amp; Comments
						</h3>
						{#if detail.activity.length > 0}
							<ol class="flex flex-col gap-2.5 border-l border-border pl-3.5">
								{#each detail.activity as entry, idx (`${entry.id}:${entry.createdAtMs}:${idx}`)}
									{@const roleLabel = formatIssueAuthorRole(entry.authorRole)}
									{@const isInternal = entry.audience?.trim().toLowerCase() === 'internal' || entry.audience?.trim().toLowerCase() === 'private'}
									<li class="relative flex flex-col gap-0.5 text-xs">
										<span
											aria-hidden="true"
											class="absolute top-1.5 -left-[18px] h-2 w-2 rounded-full border border-border-strong bg-surface"
										></span>
										<div class="flex flex-wrap items-center justify-between gap-x-2 gap-y-0.5">
											<div class="flex flex-wrap items-center gap-1.5">
												<span class="font-heading font-semibold text-fg-primary">
													{formatIssueActivityKind(entry.kind)}
												</span>
												{#if entry.authorName}
													<span class="text-fg-secondary">by {entry.authorName}</span>
												{/if}
												{#if roleLabel}
													<Tag tone="neutral">{roleLabel}</Tag>
												{/if}
												{#if isInternal}
													<Tag tone="warning">Internal</Tag>
												{/if}
											</div>
											<Timestamp at={entry.createdAtMs} class="text-fg-muted" />
										</div>
										{#if entry.statusFrom && entry.statusTo}
											<p class="text-fg-muted">
												{formatIssueStatus(entry.statusFrom).label} → {formatIssueStatus(entry.statusTo).label}
											</p>
										{/if}
										{#if entry.body}
											<p class="max-w-[68ch] leading-relaxed text-pretty break-words text-fg-secondary">
												{entry.body}
											</p>
										{/if}
									</li>
								{/each}
							</ol>
						{/if}

						{#if canReply}
							<form
								data-testid="issue-reply-form"
								class={cn(
									'flex flex-col gap-2.5 rounded-xl border p-3 transition-colors duration-150 motion-reduce:transition-none',
									isInternalReplyMode
										? 'border-warning/40 bg-warning-soft/35'
										: 'border-border bg-elevated/45'
								)}
								onsubmit={(e) => {
									e.preventDefault();
									void handleReplySubmit();
								}}
							>
								<div class="flex flex-wrap items-center justify-between gap-2">
									<label
										for={replyTextareaId}
										class="inline-flex items-center gap-1.5 font-heading text-xs font-semibold text-fg-primary"
									>
										{#if isInternalReplyMode}
											<Lock class="h-3.5 w-3.5 text-warning" aria-hidden="true" />
											<span>Add internal note</span>
										{:else}
											<MessageSquarePlus class="h-3.5 w-3.5 text-fg-muted" aria-hidden="true" />
											<span>Reply to reporter</span>
										{/if}
									</label>
									{#if item.supportsInternalNotes}
										<SegmentedControl
											options={replyModeOptions}
											value={replyMode}
											onchange={(next) => {
												replyMode = next;
												replyError = null;
											}}
											label="Reply visibility"
											surface="canvas"
											mobileTouchTarget
											testId="issue-reply-mode-control"
										/>
									{/if}
								</div>

								{#if reportTargetOptions.length > 0 && !isInternalReplyMode}
									<div class="flex items-center gap-2 text-xs">
										<span class="shrink-0 font-heading font-medium text-fg-secondary">Recipient</span>
										<Select
											options={reportTargetOptions}
											value={replyTargetReportId}
											onchange={(next) => {
												replyTargetReportId = next;
											}}
											ariaLabel="Recipient"
											size="sm"
											surface="canvas"
											mobileTouchTarget
										/>
									</div>
								{/if}

								<textarea
									id={replyTextareaId}
									rows="3"
									bind:value={replyMessage}
									maxlength={MAX_REPLY_LENGTH}
									disabled={replySubmitting}
									oninput={() => {
										replyError = null;
									}}
									onkeydown={(e) => {
										if ((e.metaKey || e.ctrlKey) && e.key === 'Enter') {
											e.preventDefault();
											void handleReplySubmit();
										}
									}}
									placeholder={isInternalReplyMode
										? 'Write an admin-only note for this issue…'
										: 'Write a reply to the reporter…'}
									class="w-full resize-y rounded-md border border-input-border bg-canvas px-2.5 py-2 text-base text-fg-primary placeholder:text-fg-muted focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring disabled:opacity-60 sm:text-xs"
								></textarea>

								{#if replyError}
									<p role="alert" class="rounded-md border border-danger/40 bg-danger-soft px-2.5 py-1.5 text-xs text-danger">
										{replyError}
									</p>
								{/if}

								<div class="flex flex-wrap items-center justify-between gap-2">
									<div class="flex items-center gap-2 text-xs text-fg-muted">
										<span>
											{isInternalReplyMode
												? 'Admins only — not sent to reporter'
												: `Sent via ${item.sourceDisplayName}`}
										</span>
										{#if replyMessage.length >= REPLY_COUNTER_THRESHOLD}
											<span class="font-mono tabular-nums text-fg-secondary">
												{replyMessage.length}/{MAX_REPLY_LENGTH}
											</span>
										{/if}
									</div>
									<div class="flex items-center gap-2">
										<span class="hidden text-xs text-fg-muted sm:inline" aria-hidden="true">⌘↵</span>
										<Button
											type="submit"
											variant="primary"
											size="sm"
											class="min-h-11 sm:min-h-8"
											disabled={replySubmitting || replyMessage.trim().length === 0}
										>
											{#if replySubmitting}
												<LoaderCircle class="h-3.5 w-3.5 animate-spin motion-reduce:animate-none" aria-hidden="true" />
												<span>Sending…</span>
											{:else if isInternalReplyMode}
												<Lock class="h-3.5 w-3.5" aria-hidden="true" />
												<span>Save internal note</span>
											{:else}
												<Send class="h-3.5 w-3.5" aria-hidden="true" />
												<span>Send reply</span>
											{/if}
										</Button>
									</div>
								</div>
							</form>
						{/if}
					</section>
				{/if}

				<!-- Playback & File Diagnostics -->
				<IssueDiagnosticsSection
					version={detail.version}
					reports={detail.reports}
					files={detail.files}
					folderPaths={detail.folderPaths}
				/>

				<!-- Correlated Miru Plays -->
				{#if detail.recentPlays.length > 0}
					<section aria-label="Correlated Miru plays" data-testid="issue-correlated-plays-section" class="flex flex-col gap-2">
						<div class="flex items-center justify-between gap-2">
							<h3 class="font-heading text-xs font-semibold text-fg-primary">
								Correlated Miru Plays
							</h3>
							<a
								href={historyHref}
								onclick={onClose}
								class="inline-flex min-h-11 items-center gap-1 rounded-sm font-heading text-xs font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:min-h-6"
							>
								<History class="h-3 w-3" aria-hidden="true" />
								<span>View in History</span>
							</a>
						</div>
						<ul class="divide-y divide-border/70 rounded-xl border border-border bg-elevated/40 text-xs">
							{#each detail.recentPlays as play (play.id)}
								{@const decision = getDecisionMeta(
									play.streamTech.streamDecision,
									play.streamTech.hwTranscode,
									{
										videoDecision: play.streamTech.videoDecision,
										audioDecision: play.streamTech.audioDecision,
										mediaType: play.mediaType
									}
								)}
								{@const videoCodec = formatCodecFlow(play.streamTech.videoCodec, play.streamTech.transcodeVideoCodec)}
								{@const audioCodec = formatCodecFlow(play.streamTech.audioCodec, play.streamTech.transcodeAudioCodec)}
								{@const resolution = formatResolutionLabel(play.streamTech.videoResolution)}
								{@const playerLabel = formatPlayerPlatformApp(play.player)}
								<li class="flex flex-col gap-1.5 px-3.5 py-2.5">
									<div class="flex flex-wrap items-center justify-between gap-2">
										<div class="flex flex-wrap items-center gap-1.5">
											<StatusBadge tone={decision.tone}>
												{decision.label}
											</StatusBadge>
											{#if play.matchedBySessionId}
												<Tag tone="success">Matched session</Tag>
											{/if}
										</div>
										<Timestamp at={play.startedAtMs} class="text-fg-muted" />
									</div>
									<div class="flex flex-wrap items-center gap-x-2 gap-y-0.5 text-fg-secondary">
										<span class="font-medium text-fg-primary">
											{play.displayName || play.username || 'Viewer'}
										</span>
										{#if resolution}
											<span aria-hidden="true" class="text-fg-muted">·</span>
											<span class="font-mono tabular-nums">{resolution}</span>
										{/if}
										{#if videoCodec}
											<span aria-hidden="true" class="text-fg-muted">·</span>
											<span class="font-mono">{videoCodec}</span>
										{/if}
										{#if audioCodec}
											<span aria-hidden="true" class="text-fg-muted">·</span>
											<span class="font-mono">{audioCodec}</span>
										{/if}
									</div>
									<div class="flex flex-wrap items-center justify-between gap-2 text-fg-muted">
										<span class="min-w-0 truncate">{playerLabel}</span>
										<a
											href={playHistoryHref(play)}
											onclick={onClose}
											class="inline-flex min-h-11 shrink-0 items-center font-heading font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:min-h-0"
										>
											History
										</a>
									</div>
								</li>
							{/each}
						</ul>
					</section>
				{/if}
			{/if}
		</div>
	{/if}
</Sheet>
