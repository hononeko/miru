<script lang="ts">
	import { onDestroy } from 'svelte';
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import Check from '@lucide/svelte/icons/check';
	import Monitor from '@lucide/svelte/icons/monitor';
	import Moon from '@lucide/svelte/icons/moon';
	import Sun from '@lucide/svelte/icons/sun';
	import { MiruApiError } from '$api/client';
	import type {
		AnalyticsMetricPreference,
		DateFormatPreference,
		MotionPreference,
		StatsRange,
		ThemePreference,
		TimeFormatPreference
	} from '$api/types';
	import EmptyState from '$components/ui/EmptyState.svelte';
	import SegmentedControl from '$components/ui/SegmentedControl.svelte';
	import Select, { type SelectOption } from '$components/ui/Select.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import { cn, formatPreferencePreview, formatTimeZoneShortLabel } from '$lib/utils';
	import { useMediaQuery } from '$lib/viewport';
	import {
		clearDismissedHighlightsWindowKey,
		getSupportedTimeZones,
		resolveBrowserTimeZone,
		resolvePersonalHighlightsScopeKey
	} from '$lib/wrappedHighlights';
	import { authStore } from '$stores/auth.svelte';
	import {
		preferencesStore,
		type ImmediatePreferencesPatch
	} from '$stores/preferences.svelte';
	import { themeStore } from '$stores/theme.svelte';

	const THEME_OPTIONS: { value: ThemePreference; label: string; icon: typeof Monitor }[] = [
		{ value: 'system', label: 'System', icon: Monitor },
		{ value: 'dark', label: 'Dark', icon: Moon },
		{ value: 'light', label: 'Light', icon: Sun }
	];

	const MOTION_OPTIONS: { value: MotionPreference; label: string }[] = [
		{ value: 'system', label: 'System' },
		{ value: 'full', label: 'Full' },
		{ value: 'reduced', label: 'Reduced' }
	];

	const TIME_OPTIONS: { value: TimeFormatPreference; label: string }[] = [
		{ value: '24h', label: '24-hour' },
		{ value: '12h', label: '12-hour' }
	];

	const DATE_OPTIONS: { value: DateFormatPreference; label: string }[] = [
		{ value: 'iso', label: 'YYYY-MM-DD (ISO)' },
		{ value: 'mdy', label: 'MMM D, YYYY (US)' },
		{ value: 'dmy', label: 'DD/MM/YYYY (EU)' }
	];

	const RANGE_OPTIONS = (['7d', '30d', '90d'] as const satisfies readonly StatsRange[]).map((range) => ({
		value: range,
		label: range
	}));

	const ANALYTICS_METRIC_OPTIONS: { value: AnalyticsMetricPreference; label: string }[] = [
		{ value: 'plays', label: 'Play count' },
		{ value: 'duration', label: 'Watch time' }
	];

	const detectedBrowserTimeZone = resolveBrowserTimeZone();
	const autoTimeZoneLabel = detectedBrowserTimeZone
		? `Auto (Browser — ${detectedBrowserTimeZone})`
		: 'Auto (Browser)';

	// Appearance & Motion (instant-save)
	let appearanceStatus = $state<'idle' | 'saved'>('idle');
	let appearanceSavedPulse = $state(0);
	let appearanceError = $state<string | null>(null);
	let appearanceSeq = 0;
	let appearanceSavedTimer: ReturnType<typeof setTimeout> | null = null;

	// Display & Analytics (instant-save with live preview)
	let displayStatus = $state<'idle' | 'saved'>('idle');
	let displaySavedPulse = $state(0);
	let displayError = $state<string | null>(null);
	let displaySeq = 0;
	let displaySavedTimer: ReturnType<typeof setTimeout> | null = null;
	let previewSampleMs = $state(Date.now());

	function clearSavedTimer(which: 'appearance' | 'display') {
		if (which === 'appearance' && appearanceSavedTimer !== null) {
			clearTimeout(appearanceSavedTimer);
			appearanceSavedTimer = null;
		}
		if (which === 'display' && displaySavedTimer !== null) {
			clearTimeout(displaySavedTimer);
			displaySavedTimer = null;
		}
	}

	onDestroy(() => {
		clearSavedTimer('appearance');
		clearSavedTimer('display');
	});

	async function updateAppearancePref(
		patch: Partial<Pick<typeof preferencesStore.prefs, 'theme' | 'motionPreference' | 'smoothLiveProgress'>>
	) {
		const seq = ++appearanceSeq;
		clearSavedTimer('appearance');
		appearanceError = null;
		try {
			await preferencesStore.updateImmediate(patch);
			if (seq !== appearanceSeq) return;
			appearanceSavedPulse = appearanceStatus === 'saved' ? appearanceSavedPulse + 1 : 1;
			appearanceStatus = 'saved';
			appearanceSavedTimer = setTimeout(() => {
				if (seq === appearanceSeq) {
					appearanceStatus = 'idle';
					appearanceSavedPulse = 0;
				}
			}, 2500);
		} catch (err) {
			if (seq !== appearanceSeq) return;
			appearanceStatus = 'idle';
			appearanceSavedPulse = 0;
			appearanceError =
				err instanceof MiruApiError
					? err.detail
					: err instanceof Error
						? err.message
						: 'Failed to save appearance preference.';
		}
	}

	async function updateDisplayPref(patch: ImmediatePreferencesPatch) {
		const seq = ++displaySeq;
		clearSavedTimer('display');
		displayError = null;
		const wasDashboardHighlightsDisabled =
			patch.showDashboardHighlights === true && !preferencesStore.prefs.showDashboardHighlights;
		try {
			const saved = await preferencesStore.updateImmediate(patch);
			if (wasDashboardHighlightsDisabled && saved.showDashboardHighlights) {
				clearDismissedHighlightsWindowKey();
			}
			if (seq !== displaySeq) return;
			displaySavedPulse = displayStatus === 'saved' ? displaySavedPulse + 1 : 1;
			displayStatus = 'saved';
			displaySavedTimer = setTimeout(() => {
				if (seq === displaySeq) {
					displayStatus = 'idle';
					displaySavedPulse = 0;
				}
			}, 2500);
		} catch (err) {
			if (seq !== displaySeq) return;
			displayStatus = 'idle';
			displaySavedPulse = 0;
			displayError =
				err instanceof MiruApiError
					? err.detail
					: err instanceof Error
						? err.message
						: 'Failed to save display preference.';
		}
	}

	function formatTimeZoneOffset(tz: string): string | null {
		try {
			const parts = new Intl.DateTimeFormat('en-US', {
				timeZone: tz,
				timeZoneName: 'shortOffset'
			}).formatToParts(new Date());
			const raw = parts.find((p) => p.type === 'timeZoneName')?.value;
			if (!raw) return null;
			return raw.replace(/^GMT/, 'UTC');
		} catch {
			return null;
		}
	}

	const timeZoneOptions = $derived(
		getSupportedTimeZones([detectedBrowserTimeZone, preferencesStore.prefs.timeZone])
	);
	const timeZoneSelectOptions = $derived.by<SelectOption<string>[]>(() => {
		const pinned: SelectOption<string>[] = [{ value: '', label: autoTimeZoneLabel }];
		const hasUtc = timeZoneOptions.includes('UTC');
		if (hasUtc) {
			pinned.push({ value: 'UTC', label: 'UTC (UTC+0)' });
		}
		const rest = timeZoneOptions
			.filter((tz) => tz !== 'UTC')
			.map((tz) => {
				const offset = formatTimeZoneOffset(tz);
				return {
					value: tz,
					label: offset ? `${tz} (${offset})` : tz
				};
			});
		return [...pinned, ...rest];
	});

	const showInitialLoading = $derived(
		preferencesStore.loading && preferencesStore.loadedAccountId === null
	);
	const initialLoadError = $derived(
		!showInitialLoading &&
			preferencesStore.loadedAccountId === null &&
			preferencesStore.loadFailed
			? (preferencesStore.error ?? 'Failed to load user preferences.')
			: null
	);

	const showDashboardHighlightsControl = $derived(
		resolvePersonalHighlightsScopeKey(authStore) !== null
	);

	const osReducedMotion = useMediaQuery('(prefers-reduced-motion: reduce)');
	const reducedMotionActive = $derived(
		preferencesStore.prefs.motionPreference === 'reduced' ||
			(preferencesStore.prefs.motionPreference === 'system' && osReducedMotion.current)
	);
	const smoothProgressPausedByMotion = $derived(
		reducedMotionActive && preferencesStore.prefs.smoothLiveProgress
	);

	const previewTimeZoneLabel = $derived(
		formatTimeZoneShortLabel(preferencesStore.prefs.timeZone, previewSampleMs)
	);
	const previewText = $derived(formatPreferencePreview(preferencesStore.prefs, previewSampleMs));
</script>

<div class="@container">
	{#if showInitialLoading}
		<div
			role="region"
			aria-label="Loading preferences"
			aria-busy="true"
			class="grid grid-cols-1 gap-5 @4xl:grid-cols-12 @4xl:items-start"
		>
			<div class="flex flex-col gap-4 rounded-xl border border-border bg-surface p-4 shadow-xs sm:p-5 @4xl:col-span-5 dark:shadow-none">
				<div class="flex flex-col gap-1.5">
					<Skeleton class="h-4 w-44" />
					<Skeleton class="h-3 w-56" />
				</div>
				<Skeleton class="h-9 w-full rounded-lg" />
				<Skeleton class="h-9 w-full rounded-lg" />
			</div>
			<div class="flex flex-col gap-4 rounded-xl border border-border bg-surface p-4 shadow-xs sm:p-5 @4xl:col-span-7 dark:shadow-none">
				<div class="flex flex-col gap-1.5">
					<Skeleton class="h-4 w-40" />
					<Skeleton class="h-3 w-64" />
				</div>
				<div class="grid grid-cols-1 gap-4 sm:grid-cols-2">
					<Skeleton class="h-9 w-full rounded-lg" />
					<Skeleton class="h-9 w-full rounded-lg" />
				</div>
				<Skeleton class="h-9 w-full rounded-lg" />
			</div>
		</div>
	{:else if initialLoadError && authStore.principal?.accountId}
		<div role="alert">
			<EmptyState
				icon={AlertTriangle}
				title="Unable to load preferences"
				description={`${initialLoadError} Retry before making changes so your saved settings are preserved.`}
				action={{
					label: 'Retry',
					onclick: () =>
						authStore.principal?.accountId &&
						void preferencesStore.loadForAccount(authStore.principal.accountId)
				}}
			/>
		</div>
	{:else}
	<div class="grid grid-cols-1 gap-5 @4xl:grid-cols-12 @4xl:items-start">
	<!-- Appearance & Motion (instant-save) -->
	<section
		aria-labelledby="settings-appearance-heading"
		class="flex min-w-0 flex-col gap-4 rounded-xl border border-border bg-surface p-4 shadow-xs sm:p-5 @4xl:col-span-5 dark:shadow-none"
	>
		<div class="flex items-start justify-between gap-3">
			<div class="flex min-w-0 flex-1 flex-col gap-1">
				<h2 id="settings-appearance-heading" class="font-heading text-base font-semibold text-fg-primary text-balance">
					Appearance &amp; Motion
				</h2>
				<p class="text-xs text-fg-secondary text-pretty">
					Changes apply and save immediately.
				</p>
			</div>
			<div class="flex min-h-6 shrink-0 items-center" aria-live="polite" aria-atomic="true">
				{#if appearanceStatus === 'saved'}
					{#key appearanceSavedPulse}
						<span
							role="status"
							data-testid="appearance-saved-badge"
							class={cn(
								'inline-flex min-h-6 shrink-0 items-center gap-1 rounded-full bg-success-soft px-2.5 py-0.5 font-heading text-xs font-semibold text-success',
								appearanceSavedPulse > 1 ? 'animate-save-repulse' : 'animate-save-pulse'
							)}
						>
							<Check class="h-3 w-3 shrink-0" aria-hidden="true" />
							Saved
						</span>
					{/key}
				{/if}
			</div>
		</div>

		{#if appearanceError}
			<div role="alert" class="rounded-lg border border-danger/50 bg-danger-soft px-3.5 py-2.5 text-xs text-danger">
				{appearanceError}
			</div>
		{/if}

		<div class="flex flex-col gap-2">
			<div class="flex items-center justify-between gap-2">
				<span class="font-heading text-xs font-semibold text-fg-primary">Color theme</span>
				{#if preferencesStore.prefs.theme === 'system'}
					<span class="text-xs text-fg-muted">
						System ({themeStore.systemTheme})
					</span>
				{/if}
			</div>
			<SegmentedControl
				options={THEME_OPTIONS}
				value={preferencesStore.prefs.theme}
				onchange={(next) => void updateAppearancePref({ theme: next })}
				label="Color theme"
				size="md"
				surface="canvas"
				fullWidth
			/>
		</div>

		<div class="flex flex-col gap-3 border-t border-border pt-4">
			<div class="flex flex-col gap-1.5">
				<div class="flex items-center justify-between gap-2">
					<span class="font-heading text-xs font-semibold text-fg-primary">Animations</span>
					{#if preferencesStore.prefs.motionPreference === 'system'}
						<span class="text-xs text-fg-muted">
							System ({osReducedMotion.current ? 'reduced' : 'full'})
						</span>
					{/if}
				</div>
				<SegmentedControl
					options={MOTION_OPTIONS}
					value={preferencesStore.prefs.motionPreference}
					onchange={(next) => void updateAppearancePref({ motionPreference: next })}
					label="Animations"
					size="md"
					surface="canvas"
					fullWidth
				/>
				<p class="text-xs text-fg-muted text-pretty">
					Follow your system setting, keep full transitions, or switch to calm reduced motion.
				</p>
			</div>

			<div class="flex items-center justify-between gap-3">
				<label
					for="settings-smooth-live-progress"
					class="min-w-0 flex-1 cursor-pointer py-1 select-none"
				>
					<span class="flex flex-wrap items-center gap-2">
						<span
							id="settings-smooth-live-progress-label"
							class="font-heading text-xs font-semibold text-fg-primary"
						>
							Smooth live progress
						</span>
						{#if smoothProgressPausedByMotion}
							<Tag tone="neutral">Paused in reduced motion</Tag>
						{/if}
					</span>
					<span id="settings-smooth-live-progress-desc" class="block text-xs text-fg-muted text-pretty">
						Advance active stream progress smoothly between updates. Pauses in reduced motion or background tabs.
					</span>
				</label>
				<button
					id="settings-smooth-live-progress"
					type="button"
					role="switch"
					aria-checked={preferencesStore.prefs.smoothLiveProgress}
					aria-labelledby="settings-smooth-live-progress-label"
					aria-describedby="settings-smooth-live-progress-desc"
					onclick={() =>
						void updateAppearancePref({
							smoothLiveProgress: !preferencesStore.prefs.smoothLiveProgress
						})}
					class={cn(
						'relative inline-flex h-6 w-11 shrink-0 cursor-pointer items-center rounded-full border transition-colors motion-reduce:transition-none focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring',
						preferencesStore.prefs.smoothLiveProgress
							? 'border-switch-on bg-switch-on'
							: 'border-border-strong bg-subtle',
						smoothProgressPausedByMotion && 'opacity-55'
					)}
				>
					<span
						class={cn(
							'inline-block h-4 w-4 rounded-full shadow transition-transform duration-200 ease-[var(--ease-out-quart)] motion-reduce:transition-none',
							preferencesStore.prefs.smoothLiveProgress
								? 'translate-x-5.5 bg-switch-knob-on'
								: 'translate-x-1 bg-white'
						)}
					></span>
				</button>
			</div>
		</div>
	</section>

	<!-- Display & Analytics (instant-save with live Preview) -->
	<section
		aria-labelledby="settings-display-heading"
		class="flex min-w-0 flex-col gap-4 rounded-xl border border-border bg-surface p-4 shadow-xs sm:p-5 @4xl:col-span-7 dark:shadow-none"
	>
		<div class="flex items-start justify-between gap-3">
			<div class="flex min-w-0 flex-1 flex-col gap-1">
				<h2 id="settings-display-heading" class="font-heading text-base font-semibold text-fg-primary text-balance">
					Display &amp; Analytics
				</h2>
				<p class="text-xs text-fg-secondary text-pretty">
					Timestamp formatting, timezone, and dashboard defaults save immediately.
				</p>
			</div>
			<div class="flex min-h-6 shrink-0 items-center" aria-live="polite" aria-atomic="true">
				{#if displayStatus === 'saved'}
					{#key displaySavedPulse}
						<span
							role="status"
							data-testid="display-saved-badge"
							class={cn(
								'inline-flex min-h-6 shrink-0 items-center gap-1 rounded-full bg-success-soft px-2.5 py-0.5 font-heading text-xs font-semibold text-success',
								displaySavedPulse > 1 ? 'animate-save-repulse' : 'animate-save-pulse'
							)}
						>
							<Check class="h-3 w-3 shrink-0" aria-hidden="true" />
							Saved
						</span>
					{/key}
				{/if}
			</div>
		</div>

		<div class="flex flex-col gap-5">
			{#if displayError}
				<div role="alert" class="rounded-lg border border-danger/50 bg-danger-soft px-3.5 py-2.5 text-xs text-danger">
					{displayError}
				</div>
			{/if}

			<!-- Date & Time Format -->
			<div class="flex flex-col gap-3">
				<h3 class="font-heading text-sm font-semibold text-fg-primary text-balance">
					Date &amp; time format
				</h3>

				<div class="grid grid-cols-1 gap-4 sm:grid-cols-2">
					<div class="flex flex-col gap-1.5">
						<span class="font-heading text-xs font-semibold text-fg-primary">Time format</span>
						<SegmentedControl
							options={TIME_OPTIONS}
							value={preferencesStore.prefs.timeFormat}
							onchange={(next) => void updateDisplayPref({ timeFormat: next })}
							label="Time format"
							size="md"
							surface="canvas"
							fullWidth
						/>
					</div>

					<div class="flex flex-col gap-1.5">
						<label for="settings-date-format" class="font-heading text-xs font-semibold text-fg-primary">
							Date layout
						</label>
						<Select
							id="settings-date-format"
							ariaLabel="Date layout"
							size="md"
							options={DATE_OPTIONS}
							value={preferencesStore.prefs.dateFormat ?? 'iso'}
							onchange={(next) => void updateDisplayPref({ dateFormat: next })}
						/>
					</div>
				</div>

				<div class="flex flex-col gap-1.5">
					<label for="settings-timezone" class="font-heading text-xs font-semibold text-fg-primary">
						Timezone
					</label>
					<Select
						id="settings-timezone"
						ariaLabel="Timezone"
						size="md"
						mono
						searchable
						searchPlaceholder="Search city, region, or UTC offset…"
						options={timeZoneSelectOptions}
						value={preferencesStore.prefs.timeZone ?? ''}
						onchange={(next) => void updateDisplayPref({ timeZone: next || null })}
					/>
					<p class="text-xs text-fg-muted text-pretty">
						{#if authStore.isAdmin}
							Used for timestamps, analytics charts, scheduled task run times, and highlights. Overrides browser detection when set.
						{:else}
							Used for timestamps, analytics charts, and highlights. Overrides browser detection when set.
						{/if}
					</p>
				</div>

				<div class="flex items-center justify-between gap-3">
					<label
						for="settings-relative-ts"
						class="min-w-0 flex-1 cursor-pointer py-1 select-none"
					>
						<span
							id="settings-relative-ts-label"
							class="block font-heading text-xs font-semibold text-fg-primary"
						>
							Relative timestamps
						</span>
						<span id="settings-relative-ts-desc" class="block text-xs text-fg-muted text-pretty">
							Show relative times like "5m ago" within the last 24 hours (full timestamp on hover).
						</span>
					</label>
					<button
						id="settings-relative-ts"
						type="button"
						role="switch"
						aria-checked={preferencesStore.prefs.relativeTimestamps}
						aria-labelledby="settings-relative-ts-label"
						aria-describedby="settings-relative-ts-desc"
						onclick={() =>
							void updateDisplayPref({
								relativeTimestamps: !preferencesStore.prefs.relativeTimestamps
							})}
						class={cn(
							'relative inline-flex h-6 w-11 shrink-0 cursor-pointer items-center rounded-full border transition-colors motion-reduce:transition-none focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring',
							preferencesStore.prefs.relativeTimestamps
								? 'border-switch-on bg-switch-on'
								: 'border-border-strong bg-subtle'
						)}
					>
						<span
							class={cn(
								'inline-block h-4 w-4 rounded-full shadow transition-transform duration-200 ease-[var(--ease-out-quart)] motion-reduce:transition-none',
								preferencesStore.prefs.relativeTimestamps
									? 'translate-x-5.5 bg-switch-knob-on'
									: 'translate-x-1 bg-white'
							)}
						></span>
					</button>
				</div>

				<div class="flex flex-wrap items-center gap-x-3 gap-y-1 rounded-lg bg-elevated px-3.5 py-2.5">
					<span class="text-xs font-medium text-fg-muted">Preview</span>
					<span class="font-mono text-xs font-semibold text-cyan-hi tabular-nums">
						{previewText}
						<span class="ml-1.5 font-medium text-fg-secondary">{previewTimeZoneLabel}</span>
					</span>
				</div>
			</div>

			<!-- Analytics Defaults -->
			<div class="flex flex-col gap-3 border-t border-border pt-4">
				<h3 class="font-heading text-sm font-semibold text-fg-primary text-balance">
					Dashboard defaults
				</h3>

				<div class="grid grid-cols-1 gap-4 sm:grid-cols-2">
					<div class="flex flex-col gap-1.5">
						<span class="font-heading text-xs font-semibold text-fg-primary">Default stats range</span>
						<SegmentedControl
							options={RANGE_OPTIONS}
							value={preferencesStore.prefs.defaultStatsRange}
							onchange={(next) => void updateDisplayPref({ defaultStatsRange: next })}
							label="Default stats range"
							size="md"
							surface="canvas"
							mono
							fullWidth
						/>
						<p class="text-xs text-fg-muted text-pretty">
							Initial time window for Activity Overview charts.
						</p>
					</div>

					<div class="flex flex-col gap-1.5">
						<span class="font-heading text-xs font-semibold text-fg-primary">Primary analytics metric</span>
						<SegmentedControl
							options={ANALYTICS_METRIC_OPTIONS}
							value={preferencesStore.prefs.analyticsMetric}
							onchange={(next) => void updateDisplayPref({ analyticsMetric: next })}
							label="Primary analytics metric"
							size="md"
							surface="canvas"
							fullWidth
						/>
						<p class="text-xs text-fg-muted text-pretty">
							Ranks Top Watched, heatmaps, and highlights.
						</p>
					</div>
				</div>

				{#if showDashboardHighlightsControl}
					<div class="flex items-center justify-between gap-3">
						<label
							for="settings-dashboard-highlights"
							class="min-w-0 flex-1 cursor-pointer py-1 select-none"
						>
							<span
								id="settings-dashboard-highlights-label"
								class="block font-heading text-xs font-semibold text-fg-primary"
							>
								Show highlights on Live Activity
							</span>
							<span
								id="settings-dashboard-highlights-desc"
								class="block text-xs text-fg-muted text-pretty"
							>
								Display timely personal highlights below Recently Watched on Live Activity.
							</span>
						</label>
						<button
							id="settings-dashboard-highlights"
							type="button"
							role="switch"
							aria-checked={preferencesStore.prefs.showDashboardHighlights}
							aria-labelledby="settings-dashboard-highlights-label"
							aria-describedby="settings-dashboard-highlights-desc"
							onclick={() =>
								void updateDisplayPref({
									showDashboardHighlights: !preferencesStore.prefs.showDashboardHighlights
								})}
							class={cn(
								'relative inline-flex h-6 w-11 shrink-0 cursor-pointer items-center rounded-full border transition-colors motion-reduce:transition-none focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring',
								preferencesStore.prefs.showDashboardHighlights
									? 'border-switch-on bg-switch-on'
									: 'border-border-strong bg-subtle'
							)}
						>
							<span
								class={cn(
									'inline-block h-4 w-4 rounded-full shadow transition-transform duration-200 ease-[var(--ease-out-quart)] motion-reduce:transition-none',
									preferencesStore.prefs.showDashboardHighlights
										? 'translate-x-5.5 bg-switch-knob-on'
										: 'translate-x-1 bg-white'
								)}
							></span>
						</button>
					</div>
				{/if}
			</div>
		</div>
	</section>
	</div>
	{/if}
</div>
