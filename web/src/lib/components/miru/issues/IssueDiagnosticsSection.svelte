<script lang="ts">
	import type {
		ReportedIssueFileDto,
		ReportedIssueReportDto,
		ReportedIssueVersionDto
	} from '$api/types';
	import MiddleTruncate from '$components/ui/MiddleTruncate.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import { formatBytes } from '$lib/format/numbers';
	import { formatCodecFlow, formatResolutionFlow, formatStreamDecision } from '$lib/format/streams';
	import {
		formatAdaptationReason,
		formatIssuePlayMethod,
		formatIssueSubtitleSummary,
		formatIssueVersionSummary
	} from './issueHelpers';

	type Props = {
		version?: ReportedIssueVersionDto | null;
		reports?: ReadonlyArray<ReportedIssueReportDto>;
		files?: ReadonlyArray<ReportedIssueFileDto>;
		folderPaths?: ReadonlyArray<string>;
	};

	let {
		version = null,
		reports = [],
		files = [],
		folderPaths = []
	}: Props = $props();

	const versionSummary = $derived(formatIssueVersionSummary(version));
	const diagnosticReports = $derived(
		reports.filter((report) => {
			const ctx = report.playbackContext;
			const obs = report.clientObservations;
			return Boolean(
				ctx &&
					(ctx.playMethod ||
						ctx.clientName ||
						ctx.devicePlatform ||
						ctx.targetResolution ||
						ctx.targetVideoCodec ||
						ctx.targetAudioCodec ||
						ctx.targetBitrateKbps != null ||
						ctx.outputContainer ||
						ctx.outputProtocol ||
						ctx.hardwareAccel ||
						ctx.toneMapMode ||
						ctx.videoDecision ||
						ctx.audioDecision ||
						ctx.endReason ||
						ctx.adaptationReasons.length > 0 ||
						ctx.subtitle)
			) || Boolean(
				obs &&
					(obs.decodeEngine || obs.droppedFrames != null || obs.subtitleDelayMs != null)
			);
		})
	);
	const hasDiagnostics = $derived(
		Boolean(
			versionSummary ||
				diagnosticReports.length > 0 ||
				files.length > 0 ||
				folderPaths.length > 0
		)
	);

	function buildClientLabel(report: ReportedIssueReportDto): string | null {
		const ctx = report.playbackContext;
		if (!ctx) return null;
		const nameWithVersion = [
			ctx.clientName?.trim(),
			ctx.clientVersion?.trim() ? `v${ctx.clientVersion.trim()}` : null,
			ctx.clientBuild?.trim() ? `(${ctx.clientBuild.trim()})` : null
		]
			.filter(Boolean)
			.join(' ');
		const parts = [nameWithVersion || null, ctx.devicePlatform?.trim() || null].filter(Boolean);
		return parts.length > 0 ? parts.join(' · ') : null;
	}

	function buildTargetLabel(report: ReportedIssueReportDto): string | null {
		const ctx = report.playbackContext;
		if (!ctx) return null;
		const res = formatResolutionFlow(null, ctx.targetResolution);
		const vCodec = formatCodecFlow(null, ctx.targetVideoCodec);
		const aCodec = formatCodecFlow(null, ctx.targetAudioCodec);
		const bitrate =
			ctx.targetBitrateKbps != null && ctx.targetBitrateKbps > 0
				? `${(ctx.targetBitrateKbps / 1000).toFixed(ctx.targetBitrateKbps >= 10_000 ? 0 : 1)} Mbps`
				: null;
		const container = [ctx.outputContainer?.trim()?.toUpperCase(), ctx.outputProtocol?.trim()?.toUpperCase()]
			.filter(Boolean)
			.join(' / ');
		const parts = [res, vCodec, aCodec, bitrate, container || null].filter(Boolean);
		return parts.length > 0 ? parts.join(' · ') : null;
	}

	function buildFileTechSummary(file: ReportedIssueFileDto): string | null {
		const parts = [
			file.edition?.trim(),
			file.resolution?.trim()?.toUpperCase(),
			file.hdr ? 'HDR' : null,
			file.videoCodec?.trim()?.toUpperCase(),
			file.audioCodec?.trim()?.toUpperCase(),
			file.container?.trim()?.toUpperCase(),
			file.fileSizeBytes != null && file.fileSizeBytes > 0 ? formatBytes(file.fileSizeBytes) : null
		].filter(Boolean);
		return parts.length > 0 ? parts.join(' · ') : null;
	}
</script>

{#if hasDiagnostics}
	<section
		aria-label="Playback and file diagnostics"
		data-testid="issue-diagnostics-section"
		class="flex flex-col gap-2"
	>
		<h3 class="font-heading text-xs font-semibold text-fg-primary">
			Playback &amp; File Diagnostics
		</h3>

		<div class="divide-y divide-border/70 rounded-xl border border-border bg-elevated/45 text-xs">
			{#if versionSummary}
				<div class="flex flex-col gap-1 px-3.5 py-2.5">
					<span class="font-heading font-medium text-fg-muted">Reported version</span>
					<span class="font-mono text-fg-primary tabular-nums">{versionSummary}</span>
				</div>
			{/if}

			{#each diagnosticReports as report, idx (`${report.id}:${report.createdAtMs}:${idx}`)}
				{@const ctx = report.playbackContext}
				{@const obs = report.clientObservations}
				{@const playMethod = formatIssuePlayMethod(ctx?.playMethod)}
				{@const clientLabel = buildClientLabel(report)}
				{@const targetLabel = buildTargetLabel(report)}
				{@const videoDecision = formatStreamDecision(ctx?.videoDecision)}
				{@const audioDecision = formatStreamDecision(ctx?.audioDecision)}
				{@const subtitleLabel = formatIssueSubtitleSummary(ctx?.subtitle)}
				<div class="flex flex-col gap-2 px-3.5 py-2.5">
					{#if diagnosticReports.length > 1 || report.reporterDisplayName}
						<div class="flex flex-wrap items-center justify-between gap-2">
							<span class="font-heading font-semibold text-fg-primary">
								{report.reporterDisplayName || 'Report diagnostics'}
							</span>
							{#if ctx?.ended === true}
								<Tag tone="neutral">Ended</Tag>
							{/if}
						</div>
					{/if}

					<dl class="grid grid-cols-[auto_minmax(0,1fr)] gap-x-3 gap-y-1">
						{#if playMethod}
							<dt class="text-fg-muted">Play method</dt>
							<dd class="font-medium text-fg-primary">{playMethod}</dd>
						{/if}
						{#if videoDecision || audioDecision}
							<dt class="text-fg-muted">Decisions</dt>
							<dd class="text-fg-primary">
								{[videoDecision ? `Video: ${videoDecision}` : null, audioDecision ? `Audio: ${audioDecision}` : null]
									.filter(Boolean)
									.join(' · ')}
							</dd>
						{/if}
						{#if clientLabel}
							<dt class="text-fg-muted">Client</dt>
							<dd class="min-w-0 break-words text-fg-primary">{clientLabel}</dd>
						{/if}
						{#if targetLabel}
							<dt class="text-fg-muted">Target</dt>
							<dd class="min-w-0 break-words font-mono text-fg-primary tabular-nums">{targetLabel}</dd>
						{/if}
						{#if ctx?.hardwareAccel}
							<dt class="text-fg-muted">HW accel</dt>
							<dd class="font-mono text-fg-primary">{ctx.hardwareAccel}</dd>
						{/if}
						{#if ctx?.toneMapMode}
							<dt class="text-fg-muted">Tone map</dt>
							<dd class="font-mono text-fg-primary">{ctx.toneMapMode}</dd>
						{/if}
						{#if subtitleLabel}
							<dt class="text-fg-muted">Subtitle</dt>
							<dd class="min-w-0 break-words text-fg-primary">{subtitleLabel}</dd>
						{/if}
						{#if ctx?.endReason}
							<dt class="text-fg-muted">End reason</dt>
							<dd class="min-w-0 break-words text-fg-primary">{ctx.endReason}</dd>
						{/if}
						{#if obs?.decodeEngine}
							<dt class="text-fg-muted">Decode engine</dt>
							<dd class="font-mono text-fg-primary">{obs.decodeEngine}</dd>
						{/if}
						{#if obs?.droppedFrames != null}
							<dt class="text-fg-muted">Dropped frames</dt>
							<dd class="font-mono text-fg-primary tabular-nums">{obs.droppedFrames.toLocaleString()}</dd>
						{/if}
						{#if obs?.subtitleDelayMs != null}
							<dt class="text-fg-muted">Subtitle delay</dt>
							<dd class="font-mono text-fg-primary tabular-nums">{obs.subtitleDelayMs.toLocaleString()} ms</dd>
						{/if}
					</dl>

					{#if ctx && ctx.adaptationReasons.length > 0}
						<div class="flex flex-wrap items-center gap-1.5 pt-0.5">
							<span class="text-fg-muted">Transcode reasons:</span>
							{#each ctx.adaptationReasons as reason, idx (`${reason}:${idx}`)}
								<Tag tone="neutral">{formatAdaptationReason(reason)}</Tag>
							{/each}
						</div>
					{/if}
				</div>
			{/each}

			{#if files.length > 0}
				<div class="flex flex-col gap-2 px-3.5 py-2.5">
					<span class="font-heading font-medium text-fg-muted">
						Media {files.length === 1 ? 'file' : 'files'}
					</span>
					<ul class="flex flex-col gap-2">
						{#each files as file, idx (`${file.fileId}:${file.filePath}:${idx}`)}
							{@const fileTech = buildFileTechSummary(file)}
							<li class="flex flex-col gap-0.5">
								<div class="flex flex-wrap items-center gap-1.5">
									<span class="min-w-0 flex-1 font-mono text-fg-primary">
										<MiddleTruncate text={file.filePath} />
									</span>
									{#if !file.present}
										<Tag tone="warning">Missing</Tag>
									{/if}
								</div>
								{#if file.libraryName || file.label || fileTech}
									<p class="flex flex-wrap items-center gap-x-1.5 text-fg-muted">
										{#if file.libraryName}
											<span>{file.libraryName}</span>
										{/if}
										{#if file.label}
											{#if file.libraryName}<span aria-hidden="true">·</span>{/if}
											<span>{file.label}</span>
										{/if}
										{#if fileTech}
											{#if file.libraryName || file.label}<span aria-hidden="true">·</span>{/if}
											<span class="font-mono tabular-nums">{fileTech}</span>
										{/if}
									</p>
								{/if}
							</li>
						{/each}
					</ul>
				</div>
			{/if}

			{#if folderPaths.length > 0}
				<div class="flex flex-col gap-1 px-3.5 py-2.5">
					<span class="font-heading font-medium text-fg-muted">
						{folderPaths.length === 1 ? 'Folder path' : 'Folder paths'}
					</span>
					<ul class="flex flex-col gap-1">
						{#each folderPaths as folder, idx (`${folder}:${idx}`)}
							<li class="font-mono break-all text-fg-secondary">{folder}</li>
						{/each}
					</ul>
				</div>
			{/if}
		</div>
	</section>
{/if}
