<script lang="ts">
	import { onDestroy } from 'svelte';
	import { flip } from 'svelte/animate';
	import EyeOff from '@lucide/svelte/icons/eye-off';
	import RefreshCw from '@lucide/svelte/icons/refresh-cw';
	import ShieldAlert from '@lucide/svelte/icons/shield-alert';
	import SlidersHorizontal from '@lucide/svelte/icons/sliders-horizontal';
	import X from '@lucide/svelte/icons/x';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type {
		GuardrailMode,
		GuardrailRuleDto,
		GuardrailRuleType,
		TerminationAuditAction,
		TerminationAuditEntryDto,
		TerminationAuditSource
	} from '$api/types';
	import Button from '$components/ui/Button.svelte';
	import EmptyState from '$components/ui/EmptyState.svelte';
	import ModeCrossfade from '$components/ui/ModeCrossfade.svelte';
	import SegmentedControl, { type SegmentOption } from '$components/ui/SegmentedControl.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import Timestamp from '$components/ui/Timestamp.svelte';
	import { smoothResize } from '$lib/actions/smoothResize';
	import { createBadgePulseTracker } from '$lib/badgePulse.svelte';
	import { formatStreamDecision } from '$lib/format/streams';
	import { createLogArrivalsTracker } from '$lib/logArrivals.svelte';
	import {
		logEventIn,
		logEventInOptions,
		logEventOut,
		logEventOutOptions,
		miruFlip,
		modalBanner
	} from '$lib/motion';
	import { createMiruQuery, queryKeys } from '$lib/query/createMiruQuery.svelte';
	import { formatGuardrailsExemptNotice } from '$lib/trackingIgnore';
	import { cn } from '$lib/utils';

	interface AdminAuditSnapshot {
		items: TerminationAuditEntryDto[];
		totalCount: number;
		sourceFilter: 'ALL' | TerminationAuditSource;
	}

	const AUDIT_PAGE_SIZE = 20;
	const AUDIT_SOURCE_OPTIONS: ReadonlyArray<SegmentOption<'ALL' | TerminationAuditSource>> = [
		{ value: 'ALL', label: 'All' },
		{ value: 'MANUAL', label: 'Manual' },
		{ value: 'GUARDRAIL', label: 'Guardrail' }
	];
	const GUARDRAIL_MODE_OPTIONS: ReadonlyArray<SegmentOption<GuardrailMode>> = [
		{ value: 'DISABLED', label: 'Disabled' },
		{ value: 'WARN', label: 'Dry-run warn' },
		{ value: 'ENFORCE', label: 'Enforce' }
	];

	type Props = {
		guardrails: ReadonlyArray<GuardrailRuleDto>;
		trackingIgnoredUserCount?: number;
		guardrailsError: string | null;
		loading: boolean;
		enabled: boolean;
		onRuleUpdated: (updated: GuardrailRuleDto) => void;
	};

	let {
		guardrails,
		trackingIgnoredUserCount = 0,
		guardrailsError,
		loading,
		enabled,
		onRuleUpdated
	}: Props = $props();

	const badgePulses = createBadgePulseTracker();
	const auditArrivals = createLogArrivalsTracker();

	let auditSourceFilter = $state<'ALL' | TerminationAuditSource>('ALL');
	let loadedAuditSourceFilter = $state<'ALL' | TerminationAuditSource>('ALL');
	let auditOffset = $state(0);
	let loadedAuditOffset = $state(0);
	let animateAuditSettle = $state(false);
	let nextAuditAnimate = false;

	// Inline Guardrail Editor
	let editRuleTarget = $state<GuardrailRuleDto | null>(null);
	let editRuleMode = $state<GuardrailMode>('DISABLED');
	let editRuleThreshold = $state<number>(30);
	let editRuleMessage = $state('');
	let editRuleSubmitting = $state(false);
	let editRuleError = $state<string | null>(null);
	let guardrailNotice = $state<string | null>(null);

	const auditQuery = createMiruQuery<AdminAuditSnapshot>(() => {
		const sourceFilter = auditSourceFilter;
		const offset = auditOffset;
		const isDefault = sourceFilter === 'ALL' && offset === 0;
		return {
			key: queryKeys.adminAudit(sourceFilter, offset),
			enabled,
			cache: isDefault,
			keepPreviousData: true,
			fallbackError: 'Failed to load termination audit log',
			fetcher: (signal) =>
				api
					.GET('/api/v1/admin/guardrails/audit', {
						params: {
							query: {
								source: sourceFilter === 'ALL' ? undefined : sourceFilter,
								limit: AUDIT_PAGE_SIZE,
								offset
							}
						},
						signal
					})
					.then(unwrap)
					.then((data) => ({
						items: data.items,
						totalCount: data.totalCount,
						sourceFilter
					})),
			onSuccess: (data) => {
				const animate = nextAuditAnimate;
				nextAuditAnimate = false;
				auditArrivals.commit(data.items, {
					scopeKey: data.sourceFilter,
					offset,
					getId: (entry) => entry.id,
					animate
				});
				if (loadedAuditSourceFilter !== data.sourceFilter || loadedAuditOffset !== offset) {
					animateAuditSettle = true;
				}
				loadedAuditSourceFilter = data.sourceFilter;
				loadedAuditOffset = offset;
			}
		};
	});

	if (auditQuery.data !== null) {
		loadedAuditSourceFilter = auditQuery.data.sourceFilter;
		auditArrivals.commit(auditQuery.data.items, {
			scopeKey: auditQuery.data.sourceFilter,
			offset: 0,
			getId: (entry) => entry.id,
			animate: false
		});
	}

	const auditEntries = $derived(auditQuery.data?.items ?? []);
	const auditTotalCount = $derived(auditQuery.data?.totalCount ?? 0);
	const auditBodyMode = $derived<'empty' | 'rows'>(auditEntries.length === 0 ? 'empty' : 'rows');
	const auditPageKey = $derived(`${loadedAuditSourceFilter}:${loadedAuditOffset}`);
	const auditLoading = $derived(auditQuery.fetching);
	const auditRefreshing = $derived(auditQuery.refreshing);
	const combinedGuardrailError = $derived(auditQuery.error ?? guardrailsError);
	const canPrevAuditPage = $derived(auditOffset > 0);
	const canNextAuditPage = $derived(auditOffset + AUDIT_PAGE_SIZE < auditTotalCount);

	const editRuleDirty = $derived.by(() => {
		if (!editRuleTarget) return false;
		const thresholdChanged =
			editRuleTarget.ruleType !== 'TRANSCODE_4K' &&
			Number(editRuleThreshold) !==
				(editRuleTarget.threshold ??
					(editRuleTarget.ruleType === 'PAUSED_TIMEOUT' ? 30 : 2));
		return (
			editRuleMode !== editRuleTarget.mode ||
			thresholdChanged ||
			editRuleMessage.trim() !== editRuleTarget.message.trim()
		);
	});

	function loadAudit(
		sourceFilter: 'ALL' | TerminationAuditSource = auditSourceFilter,
		offset = 0,
		options: { animate?: boolean } = {}
	) {
		const { animate = false } = options;
		const sameKey = sourceFilter === auditSourceFilter && offset === auditOffset;
		if (!animate || !sameKey) {
			auditArrivals.clear();
		}
		nextAuditAnimate = animate;
		if (sameKey) {
			return auditQuery.refetch();
		}
		auditSourceFilter = sourceFilter;
		auditOffset = offset;
		return Promise.resolve(null);
	}

	function guardrailTitle(ruleType: GuardrailRuleType): string {
		switch (ruleType) {
			case 'TRANSCODE_4K':
				return '4K Video Transcode';
			case 'PAUSED_TIMEOUT':
				return 'Paused Stream Timeout';
			case 'CONCURRENT_STREAMS':
				return 'Per-User Concurrent Stream Cap';
		}
	}

	function guardrailModeLabel(mode: GuardrailMode): string {
		switch (mode) {
			case 'DISABLED':
				return 'Disabled';
			case 'WARN':
				return 'Dry-run warn';
			case 'ENFORCE':
				return 'Enforce';
		}
	}

	function guardrailModeDescription(mode: GuardrailMode): string {
		switch (mode) {
			case 'DISABLED':
				return 'Rule is off and will not evaluate streams.';
			case 'WARN':
				return 'Record matches in the audit log without stopping streams.';
			case 'ENFORCE':
				return 'Stop matching live streams and show the viewer message below.';
		}
	}

	function guardrailModeTone(mode: GuardrailMode): 'neutral' | 'warning' | 'danger' {
		switch (mode) {
			case 'DISABLED':
				return 'neutral';
			case 'WARN':
				return 'warning';
			case 'ENFORCE':
				return 'danger';
		}
	}

	function guardrailThresholdLabel(rule: GuardrailRuleDto): string {
		switch (rule.ruleType) {
			case 'TRANSCODE_4K':
				return 'Any 4K / UHD video transcode';
			case 'PAUSED_TIMEOUT':
				return `${rule.threshold ?? 30}m paused`;
			case 'CONCURRENT_STREAMS':
				return `Max ${rule.threshold ?? 2} streams / user`;
		}
	}

	function auditActionLabel(action: TerminationAuditAction): string {
		switch (action) {
			case 'TERMINATED':
				return 'Terminated';
			case 'WARNED':
				return 'Dry-run warn';
			case 'TERMINATE_FAILED':
				return 'Failed';
		}
	}

	function auditActionTone(action: TerminationAuditAction): 'neutral' | 'warning' | 'danger' {
		switch (action) {
			case 'TERMINATED':
				return 'neutral';
			case 'WARNED':
				return 'warning';
			case 'TERMINATE_FAILED':
				return 'danger';
		}
	}

	function openEditGuardrail(rule: GuardrailRuleDto) {
		if (editRuleTarget?.ruleType === rule.ruleType) {
			closeEditGuardrail();
			return;
		}
		editRuleTarget = rule;
		editRuleMode = rule.mode;
		editRuleThreshold =
			rule.threshold ??
			(rule.ruleType === 'PAUSED_TIMEOUT'
				? 30
				: rule.ruleType === 'CONCURRENT_STREAMS'
					? 2
					: 0);
		editRuleMessage = rule.message;
		editRuleError = null;
	}

	function closeEditGuardrail(restoreFocus = false) {
		if (editRuleSubmitting) return;
		const closingRuleType = editRuleTarget?.ruleType ?? null;
		editRuleTarget = null;
		editRuleError = null;
		if (restoreFocus && closingRuleType && typeof document !== 'undefined') {
			document.getElementById(`guardrail-toggle-${closingRuleType}`)?.focus();
		}
	}

	function guardrailShortcuts(node: HTMLFormElement) {
		function onKeydown(e: KeyboardEvent) {
			if (e.key === 'Escape' && !editRuleSubmitting) {
				e.preventDefault();
				closeEditGuardrail(true);
			} else if ((e.metaKey || e.ctrlKey) && e.key === 'Enter' && !editRuleSubmitting) {
				e.preventDefault();
				node.requestSubmit();
			}
		}
		node.addEventListener('keydown', onKeydown);
		return {
			destroy() {
				node.removeEventListener('keydown', onKeydown);
			}
		};
	}

	async function handleSaveGuardrail(e: SubmitEvent) {
		e.preventDefault();
		if (!editRuleTarget || editRuleSubmitting) return;
		editRuleSubmitting = true;
		editRuleError = null;
		try {
			const updated = unwrap(
				await api.PUT('/api/v1/admin/guardrails/{ruleType}', {
					params: { path: { ruleType: editRuleTarget.ruleType } },
					body: {
						mode: editRuleMode,
						threshold:
							editRuleTarget.ruleType === 'TRANSCODE_4K' ? null : Number(editRuleThreshold),
						message: editRuleMessage.trim() || null
					}
				})
			);
			onRuleUpdated(updated);
			guardrailNotice = `Updated ${guardrailTitle(updated.ruleType)} (${guardrailModeLabel(updated.mode)}).`;
			if (updated.mode === 'ENFORCE') {
				badgePulses.trigger(`guardrail:${updated.ruleType}`);
			}
			editRuleTarget = null;
		} catch (err) {
			editRuleError = err instanceof MiruApiError ? err.detail : 'Failed to update guardrail rule';
		} finally {
			editRuleSubmitting = false;
		}
	}

	onDestroy(() => {
		auditArrivals.dispose();
	});
</script>

<!-- Stream Guardrails -->
<section class="overflow-hidden rounded-xl border border-border bg-surface shadow-xs dark:shadow-none">
	<div class="border-b border-border px-4 py-3.5">
		<div class="flex items-center gap-2">
			<ShieldAlert class="h-4 w-4 shrink-0 text-fg-secondary" />
			<h2 class="font-heading text-sm font-semibold text-fg-primary">Stream Guardrails</h2>
		</div>
		<p class="mt-0.5 text-xs text-fg-muted text-pretty">
			Automatically warn or stop streams that break a rule. Every rule starts disabled so you can test with Dry-Run Warn before enforcing.
		</p>
	</div>

	{#if trackingIgnoredUserCount > 0}
		<div
			data-testid="guardrails-ignored-users-notice"
			class="flex flex-wrap items-center justify-between gap-2 border-b border-border bg-warning-soft/70 px-4 py-2.5 text-xs text-warning"
		>
			<div class="flex min-w-0 flex-1 items-center gap-2">
				<EyeOff aria-hidden="true" class="h-3.5 w-3.5 shrink-0" />
				<span class="min-w-0 text-pretty tabular-nums">
					{formatGuardrailsExemptNotice(trackingIgnoredUserCount)}
				</span>
			</div>
			<a
				href="/users?tracking=ignored"
				class="-my-2 inline-flex min-h-11 shrink-0 items-center gap-1 rounded-md px-1 font-heading text-xs font-semibold text-warning underline-offset-2 hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:my-0 sm:min-h-6"
			>
				<span>Review in Users</span>
				<span aria-hidden="true">→</span>
			</a>
		</div>
	{/if}

	{#if guardrailNotice}
		<div
			transition:modalBanner={{ duration: 220, slideY: 0 }}
			role="status"
			class="flex items-start justify-between gap-3 border-b border-border bg-success-soft px-4 py-2.5 text-xs text-success"
		>
			<p class="leading-relaxed">{guardrailNotice}</p>
			<button
				type="button"
				aria-label="Dismiss guardrail notice"
				onclick={() => (guardrailNotice = null)}
				class="inline-flex h-6 w-6 shrink-0 cursor-pointer items-center justify-center rounded text-success/80 hover:text-success focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
			>
				<X class="h-3.5 w-3.5" />
			</button>
		</div>
	{/if}

	{#if combinedGuardrailError}
		<div
			transition:modalBanner={{ duration: 220, slideY: 0 }}
			role="alert"
			class="border-b border-border bg-danger-soft px-4 py-2.5 text-xs text-danger"
		>
			{combinedGuardrailError}
		</div>
	{/if}

	{#if guardrails.length > 0}
		<div class="divide-y divide-border">
			{#each guardrails as rule (rule.ruleType)}
				{@const isEditing = editRuleTarget?.ruleType === rule.ruleType}
				{@const hasThreshold = rule.ruleType !== 'TRANSCODE_4K'}
				<div
					class={cn(
						'px-4 py-3.5 transition-colors duration-150 motion-reduce:transition-none',
						isEditing && 'bg-elevated/40'
					)}
				>
					<div class="flex flex-col gap-3 sm:flex-row sm:items-center sm:justify-between">
						<div class="min-w-0 flex-1 space-y-1.5">
							<div class="flex flex-wrap items-center gap-1.5">
								<h3 class="font-heading text-sm font-semibold text-fg-primary">
									{guardrailTitle(rule.ruleType)}
								</h3>
								<StatusBadge
									tone={guardrailModeTone(rule.mode)}
									confirmPulse={badgePulses.get(`guardrail:${rule.ruleType}`)}
								>
									{guardrailModeLabel(rule.mode)}
								</StatusBadge>
								<Tag tone="neutral">{guardrailThresholdLabel(rule)}</Tag>
								{#if rule.isOverridden}
									<Tag tone="neutral">Configured</Tag>
								{/if}
							</div>
							<p class="text-xs text-fg-secondary text-pretty" title={rule.message}>
								&ldquo;{rule.message}&rdquo;
							</p>
							<p class="text-xs text-fg-muted">
								{#if rule.updatedAtMs}
									Updated <Timestamp at={rule.updatedAtMs} />{rule.updatedBy ? ` · ${rule.updatedBy}` : ''}
								{:else}
									Environment default
								{/if}
							</p>
						</div>

						<div class="flex shrink-0 items-center">
							<Button
								id={`guardrail-toggle-${rule.ruleType}`}
								variant={isEditing ? 'secondary' : 'outline'}
								size="sm"
								aria-expanded={isEditing}
								aria-controls={`guardrail-editor-${rule.ruleType}`}
								disabled={editRuleSubmitting && !isEditing}
								onclick={() => openEditGuardrail(rule)}
							>
								{#if isEditing}
									<X class="h-3.5 w-3.5" />
									Close
								{:else}
									<SlidersHorizontal class="h-3.5 w-3.5" />
									Configure
								{/if}
							</Button>
						</div>
					</div>

					{#if isEditing && editRuleTarget}
						<div
							id={`guardrail-editor-${rule.ruleType}`}
							transition:modalBanner={{ duration: 220, slideY: 0 }}
							class="mt-3.5 border-t border-border/80 pt-3.5"
						>
							<form
								aria-label={`Configure ${guardrailTitle(rule.ruleType)}`}
								onsubmit={handleSaveGuardrail}
								use:guardrailShortcuts
								class="flex flex-col gap-3.5"
							>
								{#if editRuleError}
									<div
										transition:modalBanner={{ duration: 200 }}
										role="alert"
										class="rounded-lg border border-danger/50 bg-danger-soft px-3 py-2 text-xs text-danger"
									>
										{editRuleError}
									</div>
								{/if}

								<div
									class={cn(
										'grid grid-cols-1 gap-4',
										hasThreshold && 'md:grid-cols-[minmax(0,1.15fr)_minmax(0,0.85fr)]'
									)}
								>
									<div class="flex flex-col gap-1.5">
										<span class="font-heading text-xs font-semibold text-fg-primary">Rule Mode</span>
										<div class={cn(!hasThreshold && 'max-w-md')}>
											<SegmentedControl
												options={GUARDRAIL_MODE_OPTIONS}
												value={editRuleMode}
												onchange={(mode) => (editRuleMode = mode)}
												label="Guardrail rule mode"
												fullWidth
											/>
										</div>
										<span
											class={cn(
												'text-xs',
												editRuleMode === 'ENFORCE' ? 'font-medium text-danger' : 'text-fg-muted'
											)}
										>
											{guardrailModeDescription(editRuleMode)}
										</span>
									</div>

									{#if rule.ruleType === 'PAUSED_TIMEOUT'}
										<label class="flex flex-col gap-1.5">
											<span class="font-heading text-xs font-semibold text-fg-primary">
												Paused Threshold (minutes)
											</span>
											<input
												type="number"
												min={1}
												max={1440}
												required
												bind:value={editRuleThreshold}
												class="h-9 rounded-lg border border-input-border bg-canvas px-3 py-1.5 font-mono text-sm tabular-nums text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
											/>
											<span class="text-xs text-fg-muted">
												Continuous paused minutes before triggering (1–1440; resets when resumed).
											</span>
										</label>
									{:else if rule.ruleType === 'CONCURRENT_STREAMS'}
										<label class="flex flex-col gap-1.5">
											<span class="font-heading text-xs font-semibold text-fg-primary">
												Max Concurrent Streams Per User
											</span>
											<input
												type="number"
												min={1}
												max={50}
												required
												bind:value={editRuleThreshold}
												class="h-9 rounded-lg border border-input-border bg-canvas px-3 py-1.5 font-mono text-sm tabular-nums text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
											/>
											<span class="text-xs text-fg-muted">
												Oldest active streams are kept; newest excess streams are targeted (1–50).
											</span>
										</label>
									{/if}
								</div>

								<div class="flex flex-col gap-1">
									<div class="flex items-center justify-between gap-2">
										<label
											for="guardrail-message-input"
											class="font-heading text-xs font-semibold text-fg-primary"
										>
											Viewer Message
										</label>
										<button
											type="button"
											onclick={() => {
												if (editRuleTarget) editRuleMessage = editRuleTarget.defaultMessage;
											}}
											class="inline-flex min-h-6 cursor-pointer items-center font-heading text-xs font-medium text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
										>
											Reset to default
										</button>
									</div>
									<textarea
										id="guardrail-message-input"
										rows={2}
										maxlength={500}
										bind:value={editRuleMessage}
										class="rounded-lg border border-input-border bg-canvas px-3 py-2 text-sm text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
									></textarea>
									<span class="text-xs text-fg-muted">
										Shown to the viewer on termination (<span class="font-mono tabular-nums">{editRuleMessage.length}/500</span>).
									</span>
								</div>

								<div class="flex flex-wrap items-center justify-between gap-2 border-t border-border/70 pt-3">
									<span class="inline-flex items-center gap-1.5 text-xs text-fg-muted">
										{#if editRuleDirty}
											<span aria-hidden="true" class="h-1.5 w-1.5 shrink-0 rounded-full bg-primary"></span>
											<span class="font-medium text-fg-secondary">Unsaved changes</span>
										{:else}
											No unsaved changes
										{/if}
									</span>
									<div class="flex items-center gap-2">
										<Button
											type="button"
											variant="ghost"
											size="sm"
											disabled={editRuleSubmitting}
											onclick={() => closeEditGuardrail(true)}
										>
											Cancel
										</Button>
										<Button type="submit" variant="primary" size="sm" disabled={editRuleSubmitting}>
											{editRuleSubmitting ? 'Saving…' : 'Save Rule'}
										</Button>
									</div>
								</div>
							</form>
						</div>
					{/if}
				</div>
			{/each}
		</div>
	{:else if loading}
		<div role="status" aria-busy="true" class="divide-y divide-border">
			<span class="sr-only">Loading guardrail rules…</span>
			{#each [0, 1, 2] as idx (idx)}
				<div class="flex flex-wrap items-center justify-between gap-3 px-4 py-3.5">
					<div class="flex min-w-0 flex-1 flex-col gap-2">
						<div class="flex flex-wrap items-center gap-2">
							<Skeleton class="h-4 w-40" />
							<Skeleton rounded="full" class="h-5 w-16" />
							<Skeleton tone="muted" rounded="md" class="h-5 w-20" />
						</div>
						<Skeleton tone="muted" class="h-3.5 w-64 max-w-full" />
					</div>
					<div class="flex items-center gap-2">
						<Skeleton tone="muted" rounded="lg" class="h-8 w-16" />
						<Skeleton tone="muted" rounded="lg" class="h-8 w-8" />
					</div>
				</div>
			{/each}
		</div>
	{/if}
</section>

<!-- Termination & Guardrail Audit Log -->
<section
	use:smoothResize={{ duration: 220 }}
	class="overflow-hidden rounded-xl border border-border bg-surface shadow-xs dark:shadow-none"
>
	<div class="flex flex-col gap-3 border-b border-border px-4 py-3.5 sm:flex-row sm:items-start sm:justify-between">
		<div class="min-w-0">
			<div class="flex items-center gap-2">
				<h3 class="font-heading text-sm font-semibold text-fg-primary">
					Termination &amp; Guardrail Audit Log
				</h3>
				<Tag tone="neutral" mono>{auditTotalCount}</Tag>
			</div>
			<p class="mt-0.5 text-xs text-fg-muted text-pretty">
				Recent manual stream terminations and guardrail triggers.
			</p>
		</div>
		<div class="flex flex-wrap items-center gap-1.5">
			<SegmentedControl
				options={AUDIT_SOURCE_OPTIONS}
				value={auditSourceFilter}
				onchange={(source) => {
					if (source === auditSourceFilter) return;
					void loadAudit(source, 0);
				}}
				label="Audit log source"
			/>
			<Button
				variant="outline"
				size="sm"
				disabled={auditLoading}
				onclick={() => void loadAudit(auditSourceFilter, auditOffset, { animate: true })}
			>
				<RefreshCw
					class={cn('h-3.5 w-3.5', auditLoading && 'animate-spin motion-reduce:animate-none')}
				/>
				Refresh
			</Button>
		</div>
	</div>

	<ModeCrossfade mode={auditBodyMode}>
		{#if auditBodyMode === 'empty'}
					<div class="p-4">
						{#if loadedAuditSourceFilter !== 'ALL'}
							<EmptyState
								compact
								title="No audit events match this filter"
								action={{ label: 'Show all sources', onclick: () => void loadAudit('ALL', 0) }}
								class="py-4"
							/>
						{:else}
							<EmptyState
								compact
								title="No terminations or guardrail events yet"
								description="Manual terminations from Live Activity and triggered guardrail rules will appear here."
								class="py-4"
							/>
						{/if}
					</div>
				{:else}
					{#key auditPageKey}
						<div
							class={cn(
								'divide-y divide-border transition-opacity duration-150',
								animateAuditSettle && 'animate-content-settle',
								auditRefreshing && 'opacity-65'
							)}
						>
			{#each auditEntries as entry (entry.id)}
				{@const arrived = auditArrivals.arrivedIds.has(entry.id)}
				{@const arrivalIdx = auditArrivals.arrivalIndex(entry.id)}
				<div
					data-arrived={arrived ? 'true' : undefined}
					in:logEventIn={logEventInOptions(arrived, arrivalIdx)}
					out:logEventOut={logEventOutOptions(auditArrivals.hasArrivals)}
					animate:flip={miruFlip(220, auditArrivals.hasArrivals)}
					class={cn('flex flex-col gap-1.5 px-4 py-3 text-xs', arrived && 'miru-log-arrived')}
				>
					<div class="flex flex-wrap items-center justify-between gap-2">
						<div class="flex flex-wrap items-center gap-1.5">
							<StatusBadge tone={auditActionTone(entry.action)}>
								{auditActionLabel(entry.action)}
							</StatusBadge>
							<span class="font-heading font-semibold text-fg-primary">
								{entry.actorName}
							</span>
							<span class="text-fg-muted">→</span>
							<span class="font-heading font-semibold text-accent-hi">
								{entry.targetUsername || entry.targetUserId || 'Unknown user'}
							</span>
							<span class="text-fg-secondary">· {entry.mediaTitle}</span>
							{#if entry.videoResolution || entry.streamDecision}
								<Tag tone="neutral">
									{[entry.videoResolution?.toUpperCase(), formatStreamDecision(entry.streamDecision)]
										.filter(Boolean)
										.join(' · ')}
								</Tag>
							{/if}
						</div>
						<span class="font-mono text-xs text-fg-muted">
							<Timestamp at={entry.createdAtMs} />
						</span>
					</div>
					<p class="text-xs text-fg-secondary">
						&ldquo;{entry.reason}&rdquo;
					</p>
					{#if entry.errorDetail}
						<p class="font-mono text-xs text-danger">
							Error: {entry.errorDetail}
						</p>
					{/if}
				</div>
			{/each}
						</div>
					{/key}

		{#if auditTotalCount > AUDIT_PAGE_SIZE}
			<div class="flex items-center justify-between border-t border-border px-4 py-2.5 text-xs text-fg-muted">
				<span class="font-mono tabular-nums">
					Showing {auditOffset + 1}–{Math.min(auditOffset + auditEntries.length, auditTotalCount)} of {auditTotalCount}
				</span>
				<div class="flex items-center gap-1.5">
					<Button
						variant="outline"
						size="sm"
						disabled={!canPrevAuditPage || auditRefreshing}
						onclick={() => void loadAudit(auditSourceFilter, Math.max(0, auditOffset - AUDIT_PAGE_SIZE))}
					>
						Previous
					</Button>
					<Button
						variant="outline"
						size="sm"
						disabled={!canNextAuditPage || auditRefreshing}
						onclick={() => void loadAudit(auditSourceFilter, auditOffset + AUDIT_PAGE_SIZE)}
					>
						Next
					</Button>
				</div>
			</div>
		{/if}
		{/if}
	</ModeCrossfade>
</section>
