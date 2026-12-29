<script lang="ts">
	import ExternalLink from '@lucide/svelte/icons/external-link';
	import Film from '@lucide/svelte/icons/film';
	import History from '@lucide/svelte/icons/history';
	import Library from '@lucide/svelte/icons/library';
	import RotateCw from '@lucide/svelte/icons/rotate-cw';
	import Tv from '@lucide/svelte/icons/tv';
	import { api, unwrap } from '$api/client';
	import type {
		ReportedIssueCorrelatedPlayDto,
		ReportedIssueDetailResponse,
		ReportedIssueExternalLinkDto,
		ReportedIssueItemDto
	} from '$api/types';
	import ProxiedImage from '$components/miru/ProxiedImage.svelte';
	import ServerProviderGlyph from '$components/miru/ServerProviderGlyph.svelte';
	import Button, { buttonVariants } from '$components/ui/Button.svelte';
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
	import { createMiruQuery, queryKeys } from '$lib/query/createMiruQuery.svelte';
	import { cn } from '$lib/utils';
	import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
	import IssueDiagnosticsSection from './IssueDiagnosticsSection.svelte';
	import {
		formatIssueActivityKind,
		formatIssueAuthorRole,
		formatIssueCategoryLabel,
		formatIssueEpisodeLabel,
		formatIssueMediaTypeLabel,
		formatIssueSourceActionLabel,
		formatIssueStatus,
		isTvIssueMediaType,
		issueReporterHref,
		safeIssueExternalUrl
	} from './issueHelpers';

	type Props = {
		issueId: string | null;
		fallbackItem?: ReportedIssueItemDto | null;
		onClose: () => void;
		onCloseAutoFocus?: (e: Event) => void;
	};

	let { issueId, fallbackItem = null, onClose, onCloseAutoFocus }: Props = $props();

	const open = $derived(issueId !== null);

	const detailQuery = createMiruQuery<ReportedIssueDetailResponse>(() => {
		const id = issueId;
		return {
			key: id ? queryKeys.adminIssueDetail(id) : null,
			enabled: id !== null,
			cache: false,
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

	const detail = $derived(detailQuery.data);
	const item = $derived(detail?.item ?? fallbackItem ?? null);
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
				<Button variant="outline" size="sm" onclick={() => void detailQuery.refetch()}>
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

					{#if canOpenMedia}
						<button
							type="button"
							onclick={openInLibrary}
							data-testid="issue-detail-media-link"
							class="w-fit max-w-full cursor-pointer rounded-sm text-left font-heading text-sm font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
						>
							{item.title}
						</button>
					{/if}

					<dl class="grid grid-cols-[auto_minmax(0,1fr)] gap-x-3 gap-y-1 text-xs">
						<dt class="text-fg-muted">Reporter</dt>
						<dd class="min-w-0 truncate text-fg-primary">
							{#if reporterHref}
								<a
									href={reporterHref}
									onclick={onClose}
									class="font-heading font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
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
			{#if canOpenMedia || safeExternalLinks.length > 0}
				<div class="flex flex-wrap items-center gap-2 rounded-2xl border border-border bg-elevated/50 p-3">
					{#if canOpenMedia}
						<Button
							variant="outline"
							size="sm"
							class="min-h-11 bg-surface sm:min-h-8"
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
					<Button variant="outline" size="sm" onclick={() => void detailQuery.refetch()}>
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

				<!-- Unified Activity / Comment Timeline -->
				{#if detail.activity.length > 0}
					<section aria-label="Activity and comments" data-testid="issue-activity-section" class="flex flex-col gap-2.5">
						<h3 class="font-heading text-xs font-semibold text-fg-primary">
							Activity &amp; Comments
						</h3>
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
										<p class="font-mono text-fg-muted">
											{entry.statusFrom} → {entry.statusTo}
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
								class="inline-flex min-h-9 items-center gap-1 rounded-sm font-heading text-xs font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:min-h-6"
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
										{#if playerLabel !== '—'}
											<span aria-hidden="true" class="text-fg-muted">·</span>
											<span class="truncate">{playerLabel}</span>
										{/if}
									</div>
									<div class="flex flex-wrap items-center justify-between gap-2 text-fg-muted">
										<span class="font-mono tabular-nums">
											{Math.round(play.completionPercent)}% watched
										</span>
										<a
											href={playHistoryHref(play)}
											onclick={onClose}
											class="inline-flex min-h-9 items-center gap-1 rounded-sm font-heading font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:min-h-6"
										>
											<span>History</span>
											<History class="h-3 w-3" aria-hidden="true" />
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
