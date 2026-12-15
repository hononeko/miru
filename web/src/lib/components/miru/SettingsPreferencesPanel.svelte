<script lang="ts">
	import { onDestroy, untrack } from 'svelte';
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import Check from '@lucide/svelte/icons/check';
	import Monitor from '@lucide/svelte/icons/monitor';
	import Moon from '@lucide/svelte/icons/moon';
	import RefreshCw from '@lucide/svelte/icons/refresh-cw';
	import Sun from '@lucide/svelte/icons/sun';
	import { MiruApiError } from '$api/client';
	import type {
		AnalyticsMetricPreference,
		DateFormatPreference,
		MotionPreference,
		StatsRange,
		ThemePreference,
		TimeFormatPreference,
		UpdateUserPreferencesRequest
	} from '$api/types';
	import Button from '$components/ui/Button.svelte';
	import SegmentedControl from '$components/ui/SegmentedControl.svelte';
	import Select, { type SelectOption } from '$components/ui/Select.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import { cn, formatPreferencePreview } from '$lib/utils';
	import {
		clearDismissedHighlightsWindowKey,
		getSupportedTimeZones,
		resolveBrowserTimeZone,
		resolvePersonalHighlightsScopeKey
	} from '$lib/wrappedHighlights';
	import { authStore } from '$stores/auth.svelte';
	import { preferencesStore } from '$stores/preferences.svelte';
	import { themeStore } from '$stores/theme.svelte';

	type Props = {
		hasDirtyChanges?: boolean;
	};

	let { hasDirtyChanges = $bindable(false) }: Props = $props();

	type DisplayPreferencesDraft = Pick<
		UpdateUserPreferencesRequest,
		| 'timeFormat'
		| 'dateFormat'
		| 'defaultStatsRange'
		| 'relativeTimestamps'
		| 'analyticsMetric'
		| 'showDashboardHighlights'
	> & {
		timeZone: string;
	};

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

	function cloneDisplayPrefs(): DisplayPreferencesDraft {
		return {
			timeFormat: preferencesStore.prefs.timeFormat,
			dateFormat: preferencesStore.prefs.dateFormat,
			defaultStatsRange: preferencesStore.prefs.defaultStatsRange,
			relativeTimestamps: preferencesStore.prefs.relativeTimestamps,
			analyticsMetric: preferencesStore.prefs.analyticsMetric,
			showDashboardHighlights: preferencesStore.prefs.showDashboardHighlights,
			timeZone: preferencesStore.prefs.timeZone ?? ''
		};
	}

	function displaySyncKey(p: typeof preferencesStore.prefs): string {
		return `${p.timeFormat}|${p.dateFormat}|${p.defaultStatsRange}|${p.relativeTimestamps}|${p.analyticsMetric}|${p.showDashboardHighlights}|${p.timeZone ?? ''}`;
	}

	const detectedBrowserTimeZone = resolveBrowserTimeZone();
	const autoTimeZoneLabel = detectedBrowserTimeZone
		? `Auto (Browser — ${detectedBrowserTimeZone})`
		: 'Auto (Browser)';

	// Appearance & Motion (instant-save)
	let appearanceStatus = $state<'idle' | 'saving' | 'saved'>('idle');
	let appearanceError = $state<string | null>(null);
	let appearanceSeq = 0;
	let appearanceSavedTimer: ReturnType<typeof setTimeout> | null = null;

	function clearSavedTimer() {
		if (appearanceSavedTimer !== null) {
			clearTimeout(appearanceSavedTimer);
			appearanceSavedTimer = null;
		}
	}

	onDestroy(() => {
		clearSavedTimer();
	});

	async function updateAppearancePref(
		patch: Partial<Pick<typeof preferencesStore.prefs, 'theme' | 'motionPreference' | 'smoothLiveProgress'>>
	) {
		const seq = ++appearanceSeq;
		clearSavedTimer();
		appearanceError = null;
		appearanceStatus = 'saving';
		try {
			await preferencesStore.updateImmediate(patch);
			if (seq !== appearanceSeq) return;
			appearanceStatus = 'saved';
			appearanceSavedTimer = setTimeout(() => {
				if (seq === appearanceSeq) {
					appearanceStatus = 'idle';
				}
			}, 2500);
		} catch (err) {
			if (seq !== appearanceSeq) return;
			appearanceStatus = 'idle';
			appearanceError =
				err instanceof MiruApiError
					? err.detail
					: err instanceof Error
						? err.message
						: 'Failed to save appearance preference.';
		}
	}

	// Display & Analytics (explicit Save / Reset with live preview)
	let draft = $state<DisplayPreferencesDraft>(cloneDisplayPrefs());
	let dirtyPrefs = $state(false);
	let previewSampleMs = $state(Date.now());
	let savingPreferences = $state(false);
	let preferencesError = $state<string | null>(null);
	let preferencesSuccess = $state<string | null>(null);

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
		getSupportedTimeZones([detectedBrowserTimeZone, preferencesStore.prefs.timeZone, draft.timeZone])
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
			!appearanceError &&
			!preferencesError
			? preferencesStore.error
			: null
	);

	const showDashboardHighlightsControl = $derived(
		resolvePersonalHighlightsScopeKey(authStore) !== null
	);

	const hasDisplayChanges = $derived(
		draft.timeFormat !== preferencesStore.prefs.timeFormat ||
			draft.dateFormat !== preferencesStore.prefs.dateFormat ||
			draft.defaultStatsRange !== preferencesStore.prefs.defaultStatsRange ||
			draft.relativeTimestamps !== preferencesStore.prefs.relativeTimestamps ||
			draft.analyticsMetric !== preferencesStore.prefs.analyticsMetric ||
			draft.showDashboardHighlights !== preferencesStore.prefs.showDashboardHighlights ||
			draft.timeZone !== (preferencesStore.prefs.timeZone ?? '')
	);

	$effect(() => {
		hasDirtyChanges = hasDisplayChanges;
	});

	const previewText = $derived(formatPreferencePreview(draft, previewSampleMs));

	let lastDisplayKey = untrack(() => displaySyncKey(preferencesStore.prefs));
	$effect(() => {
		const key = displaySyncKey(preferencesStore.prefs);
		if (key !== lastDisplayKey) {
			lastDisplayKey = key;
			if (!dirtyPrefs) {
				draft = cloneDisplayPrefs();
			}
		}
	});

	function markPrefsDirty() {
		dirtyPrefs = true;
		preferencesError = null;
		preferencesSuccess = null;
	}

	function resetPreferencesDraft() {
		draft = cloneDisplayPrefs();
		dirtyPrefs = false;
		preferencesError = null;
		preferencesSuccess = null;
	}

	async function handleSavePreferences(e: SubmitEvent) {
		e.preventDefault();
		if (savingPreferences || preferencesStore.saving) return;
		preferencesError = null;
		preferencesSuccess = null;
		savingPreferences = true;
		const wasDashboardHighlightsDisabled = !preferencesStore.prefs.showDashboardHighlights;
		try {
			const saved = await preferencesStore.save({
				...preferencesStore.prefs,
				...draft
			});
			if (wasDashboardHighlightsDisabled && saved.showDashboardHighlights) {
				clearDismissedHighlightsWindowKey();
			}
			dirtyPrefs = false;
			preferencesSuccess = 'Preferences saved.';
		} catch (err) {
			preferencesError =
				err instanceof MiruApiError
					? err.detail
					: err instanceof Error
						? err.message
						: 'Failed to save preferences';
		} finally {
			savingPreferences = false;
		}
	}
</script>

<div class="flex flex-col gap-5">
	{#if showInitialLoading}
		<section
			aria-label="Loading preferences"
			aria-busy="true"
			class="flex flex-col gap-4 rounded-xl border border-border bg-surface p-4 shadow-xs sm:p-5 dark:shadow-none"
		>
			<div class="flex flex-col gap-1.5">
				<Skeleton class="h-4 w-44" />
				<Skeleton class="h-3 w-64" />
			</div>
			<Skeleton class="h-9 w-full rounded-lg" />
			<Skeleton class="h-9 w-full rounded-lg" />
		</section>
	{:else}
		{#if initialLoadError && authStore.principal?.accountId}
			<div
				role="alert"
				class="flex flex-wrap items-center justify-between gap-3 rounded-xl border border-danger/45 bg-danger-soft/50 px-4 py-3 text-xs text-danger"
			>
				<span class="inline-flex items-center gap-2">
					<AlertTriangle class="h-4 w-4 shrink-0" aria-hidden="true" />
					<span>{initialLoadError}</span>
				</span>
				<Button
					type="button"
					variant="outline"
					size="sm"
					onclick={() =>
						authStore.principal?.accountId &&
						void preferencesStore.loadForAccount(authStore.principal.accountId)}
				>
					<RefreshCw class="h-3.5 w-3.5" aria-hidden="true" />
					Retry
				</Button>
			</div>
		{/if}

	<!-- Appearance & Motion (instant-save) -->
	<section
		aria-labelledby="settings-appearance-heading"
		class="flex min-w-0 flex-col gap-4 rounded-xl border border-border bg-surface p-4 shadow-xs sm:p-5 dark:shadow-none"
	>
		<div class="flex flex-wrap items-start justify-between gap-2">
			<div class="flex min-w-0 flex-col gap-1">
				<h2 id="settings-appearance-heading" class="font-heading text-base font-semibold text-fg-primary">
					Appearance &amp; Motion
				</h2>
				<p class="text-xs text-fg-secondary text-pretty">
					Changes apply and save immediately.
				</p>
			</div>
			<div class="flex min-h-6 shrink-0 items-center" aria-live="polite" aria-atomic="true">
				{#if appearanceStatus === 'saving'}
					<span role="status" class="inline-flex min-h-6 shrink-0 items-center text-xs text-fg-muted">
						Saving…
					</span>
				{:else if appearanceStatus === 'saved'}
					<span
						role="status"
						class="animate-fade-in inline-flex min-h-6 shrink-0 items-center gap-1 rounded-full bg-success-soft px-2.5 py-0.5 font-heading text-xs font-semibold text-success"
					>
						<Check class="h-3 w-3 shrink-0" aria-hidden="true" />
						Saved
					</span>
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
				<span class="font-heading text-xs font-semibold text-fg-primary">Color Theme</span>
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
				<span class="font-heading text-xs font-semibold text-fg-primary">Animations</span>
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
					<span
						id="settings-smooth-live-progress-label"
						class="block font-heading text-xs font-semibold text-fg-primary"
					>
						Smooth Live Progress
					</span>
					<span id="settings-smooth-live-progress-desc" class="block text-xs text-fg-muted text-pretty">
						Advance active stream progress smoothly between updates (pauses in reduced motion or background tabs).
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
							: 'border-border-strong bg-subtle'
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

	<!-- Display & Analytics (explicit Save / Reset with live Preview) -->
	<section
		aria-labelledby="settings-display-heading"
		class="flex min-w-0 flex-col gap-4 rounded-xl border border-border bg-surface p-4 shadow-xs sm:p-5 dark:shadow-none"
	>
		<div class="flex flex-col gap-1">
			<h2 id="settings-display-heading" class="font-heading text-base font-semibold text-fg-primary">
				Display &amp; Analytics
			</h2>
			<p class="text-xs text-fg-secondary text-pretty">
				Customize timestamp formatting, timezone, and default dashboard views.
			</p>
		</div>

		<form onsubmit={handleSavePreferences} class="flex flex-col gap-5">
			{#if preferencesError}
				<div role="alert" class="rounded-lg border border-danger/50 bg-danger-soft px-3.5 py-2.5 text-xs text-danger">
					{preferencesError}
				</div>
			{/if}
			<div aria-live="polite" aria-atomic="true" class={preferencesSuccess ? undefined : 'sr-only'}>
				{#if preferencesSuccess}
					<div role="status" class="animate-fade-in rounded-lg border border-success/50 bg-success-soft px-3.5 py-2.5 text-xs text-success">
						{preferencesSuccess}
					</div>
				{/if}
			</div>

			<!-- Date & Time Format -->
			<div class="flex flex-col gap-3">
				<span class="font-heading text-xs font-semibold text-fg-primary">
					Date &amp; Time Format
				</span>

				<div class="grid grid-cols-1 gap-3 sm:grid-cols-2">
					<div class="flex flex-col gap-1.5">
						<span class="text-xs font-medium text-fg-secondary">Time Format</span>
						<SegmentedControl
							options={TIME_OPTIONS}
							value={draft.timeFormat}
							onchange={(next) => {
								draft.timeFormat = next;
								markPrefsDirty();
							}}
							label="Time format"
							size="md"
							surface="canvas"
							fullWidth
						/>
					</div>

					<div class="flex flex-col gap-1.5">
						<label for="settings-date-format" class="text-xs font-medium text-fg-secondary">
							Date Layout
						</label>
						<Select
							id="settings-date-format"
							ariaLabel="Date layout"
							size="md"
							options={DATE_OPTIONS}
							value={draft.dateFormat ?? 'iso'}
							onchange={(next) => {
								draft.dateFormat = next;
								markPrefsDirty();
							}}
							class="text-xs"
						/>
					</div>
				</div>

				<div class="flex flex-col gap-1.5">
					<label for="settings-timezone" class="text-xs font-medium text-fg-secondary">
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
						value={draft.timeZone}
						onchange={(next) => {
							draft.timeZone = next;
							markPrefsDirty();
						}}
						class="text-xs"
					/>
					<p class="text-xs text-fg-muted text-pretty">
						Used for timestamps, analytics charts, scheduled task run times, and highlights; overrides browser detection when set.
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
							Relative Timestamps
						</span>
						<span id="settings-relative-ts-desc" class="block text-xs text-fg-muted text-pretty">
							Show "5m ago" alongside or instead of absolute timestamps.
						</span>
					</label>
					<button
						id="settings-relative-ts"
						type="button"
						role="switch"
						aria-checked={draft.relativeTimestamps}
						aria-labelledby="settings-relative-ts-label"
						aria-describedby="settings-relative-ts-desc"
						onclick={() => {
							draft.relativeTimestamps = !draft.relativeTimestamps;
							markPrefsDirty();
						}}
						class={cn(
							'relative inline-flex h-6 w-11 shrink-0 cursor-pointer items-center rounded-full border transition-colors motion-reduce:transition-none focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring',
							draft.relativeTimestamps
								? 'border-switch-on bg-switch-on'
								: 'border-border-strong bg-subtle'
						)}
					>
						<span
							class={cn(
								'inline-block h-4 w-4 rounded-full shadow transition-transform duration-200 ease-[var(--ease-out-quart)] motion-reduce:transition-none',
								draft.relativeTimestamps ? 'translate-x-5.5 bg-switch-knob-on' : 'translate-x-1 bg-white'
							)}
						></span>
					</button>
				</div>

				<div class="flex flex-wrap items-center gap-x-3 gap-y-1 rounded-lg bg-elevated px-3.5 py-2.5">
					<span class="text-xs font-medium text-fg-muted">Preview</span>
					<span class="font-mono text-xs font-semibold text-cyan-hi tabular-nums">
						{previewText}
					</span>
				</div>
			</div>

			<!-- Analytics Defaults -->
			<div class="flex flex-col gap-3 border-t border-border pt-4">
				<span class="font-heading text-xs font-semibold text-fg-primary">
					Dashboard Defaults
				</span>

				<div class="grid grid-cols-1 gap-4 sm:grid-cols-2">
					<div class="flex flex-col gap-1.5">
						<span class="text-xs font-medium text-fg-secondary">Default Stats Range</span>
						<SegmentedControl
							options={RANGE_OPTIONS}
							value={draft.defaultStatsRange}
							onchange={(next) => {
								draft.defaultStatsRange = next;
								markPrefsDirty();
							}}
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
						<span class="text-xs font-medium text-fg-secondary">Primary Analytics Metric</span>
						<SegmentedControl
							options={ANALYTICS_METRIC_OPTIONS}
							value={draft.analyticsMetric}
							onchange={(next) => {
								draft.analyticsMetric = next;
								markPrefsDirty();
							}}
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
							aria-checked={draft.showDashboardHighlights}
							aria-labelledby="settings-dashboard-highlights-label"
							aria-describedby="settings-dashboard-highlights-desc"
							onclick={() => {
								draft.showDashboardHighlights = !draft.showDashboardHighlights;
								markPrefsDirty();
							}}
							class={cn(
								'relative inline-flex h-6 w-11 shrink-0 cursor-pointer items-center rounded-full border transition-colors motion-reduce:transition-none focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring',
								draft.showDashboardHighlights
									? 'border-switch-on bg-switch-on'
									: 'border-border-strong bg-subtle'
							)}
						>
							<span
								class={cn(
									'inline-block h-4 w-4 rounded-full shadow transition-transform duration-200 ease-[var(--ease-out-quart)] motion-reduce:transition-none',
									draft.showDashboardHighlights
										? 'translate-x-5.5 bg-switch-knob-on'
										: 'translate-x-1 bg-white'
								)}
							></span>
						</button>
					</div>
				{/if}
			</div>

			<div
				class={cn(
					'flex flex-wrap items-center justify-between gap-2 transition-colors motion-reduce:transition-none',
					hasDisplayChanges
						? 'sticky bottom-[calc(4.75rem+env(safe-area-inset-bottom,0px))] z-10 -mx-1 rounded-xl border border-primary/40 bg-surface/95 px-3.5 py-2.5 shadow-md backdrop-blur-xs md:bottom-4 dark:shadow-lg'
						: 'border-t border-border pt-4'
				)}
			>
				{#if hasDisplayChanges}
					<span class="inline-flex items-center gap-1.5 font-heading text-xs font-semibold text-primary-text">
						<span aria-hidden="true" class="h-1.5 w-1.5 rounded-full bg-primary"></span>
						Unsaved changes
					</span>
				{:else}
					<span class="text-xs text-fg-muted">All display settings saved</span>
				{/if}
				<div class="flex items-center gap-2">
					{#if hasDisplayChanges}
						<Button type="button" variant="ghost" size="sm" onclick={resetPreferencesDraft}>
							Reset
						</Button>
					{/if}
					<Button
						type="submit"
						variant="primary"
						size="md"
						disabled={savingPreferences || preferencesStore.saving || !hasDisplayChanges}
					>
						{savingPreferences || preferencesStore.saving ? 'Saving…' : 'Save Preferences'}
					</Button>
				</div>
			</div>
		</form>
	</section>
	{/if}
</div>
