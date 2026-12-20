<script lang="ts">
	import { onDestroy } from 'svelte';
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import Check from '@lucide/svelte/icons/check';
	import Monitor from '@lucide/svelte/icons/monitor';
	import Moon from '@lucide/svelte/icons/moon';
	import RotateCcw from '@lucide/svelte/icons/rotate-ccw';
	import Sun from '@lucide/svelte/icons/sun';
	import { MiruApiError } from '$api/client';
	import type {
		AnalyticsMetricPreference,
		DateFormatPreference,
		MotionPreference,
		PalettePreference,
		StatsRange,
		ThemePreference,
		TimeFormatPreference
	} from '$api/types';
	import MiruLogo from '$components/layout/MiruLogo.svelte';
	import EmptyState from '$components/ui/EmptyState.svelte';
	import SegmentedControl from '$components/ui/SegmentedControl.svelte';
	import Select, { type SelectOption } from '$components/ui/Select.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Switch from '$components/ui/Switch.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import {
		DEFAULT_PALETTE,
		PALETTE_BY_ID,
		PALETTES,
		type PaletteDefinition,
		type PaletteId
	} from '$lib/theme/palettes';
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

	const MIRU_PALETTES = PALETTES.filter((p) => p.group === 'miru');
	const COMMUNITY_PALETTES = PALETTES.filter((p) => p.group === 'community');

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
	let paletteUndoFrom = $state<PaletteId | null>(null);
	let failedPaletteRetry = $state<PaletteId | null>(null);
	let appearanceSeq = 0;
	let appearanceSavedTimer: ReturnType<typeof setTimeout> | null = null;
	const paletteButtonRefs = new Map<PaletteId, HTMLButtonElement>();

	// Display & Analytics (instant-save with live preview)
	let displayStatus = $state<'idle' | 'saved'>('idle');
	let displaySavedPulse = $state(0);
	let displayError = $state<string | null>(null);
	let displaySeq = 0;
	let displaySavedTimer: ReturnType<typeof setTimeout> | null = null;
	let previewSampleMs = $state(Date.now());

	function registerPaletteButton(node: HTMLButtonElement, id: PaletteId) {
		paletteButtonRefs.set(id, node);
		return {
			destroy() {
				if (paletteButtonRefs.get(id) === node) {
					paletteButtonRefs.delete(id);
				}
			}
		};
	}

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
		patch: Partial<
			Pick<
				typeof preferencesStore.prefs,
				'theme' | 'palette' | 'motionPreference' | 'smoothLiveProgress'
			>
		>,
		options?: { offerUndoFrom?: PaletteId | null }
	) {
		const seq = ++appearanceSeq;
		const previousPalette = preferencesStore.prefs.palette;
		clearSavedTimer('appearance');
		appearanceError = null;
		failedPaletteRetry = null;
		const nextUndoFrom =
			patch.palette !== undefined
				? options?.offerUndoFrom === undefined
					? previousPalette !== patch.palette
						? previousPalette
						: null
					: options.offerUndoFrom
				: null;

		try {
			await preferencesStore.updateImmediate(patch);
			if (seq !== appearanceSeq) return;
			paletteUndoFrom = nextUndoFrom;
			appearanceSavedPulse = appearanceStatus === 'saved' ? appearanceSavedPulse + 1 : 1;
			appearanceStatus = 'saved';
			appearanceSavedTimer = setTimeout(
				() => {
					if (seq === appearanceSeq) {
						appearanceStatus = 'idle';
						appearanceSavedPulse = 0;
						paletteUndoFrom = null;
					}
				},
				nextUndoFrom ? 5000 : 2500
			);
		} catch (err) {
			if (seq !== appearanceSeq) return;
			appearanceStatus = 'idle';
			appearanceSavedPulse = 0;
			paletteUndoFrom = null;
			const detail =
				err instanceof MiruApiError
					? err.detail
					: err instanceof Error
						? err.message
						: 'Failed to save appearance preference.';
			if (patch.palette !== undefined) {
				const revertedName = PALETTE_BY_ID[preferencesStore.prefs.palette]?.name ?? 'Hononeko';
				failedPaletteRetry = patch.palette;
				appearanceError = `Couldn't save palette — reverted to ${revertedName}. (${detail})`;
			} else {
				appearanceError = detail;
			}
		}
	}

	function selectPalette(next: PalettePreference) {
		if (next === preferencesStore.prefs.palette && failedPaletteRetry === null) return;
		void updateAppearancePref({ palette: next });
	}

	function handlePaletteKeydown(event: KeyboardEvent, currentId: PaletteId) {
		const currentIndex = PALETTES.findIndex((p) => p.id === currentId);
		if (currentIndex === -1) return;
		let targetIndex: number | null = null;
		switch (event.key) {
			case 'ArrowRight':
			case 'ArrowDown':
				targetIndex = (currentIndex + 1) % PALETTES.length;
				break;
			case 'ArrowLeft':
			case 'ArrowUp':
				targetIndex = (currentIndex - 1 + PALETTES.length) % PALETTES.length;
				break;
			case 'Home':
				targetIndex = 0;
				break;
			case 'End':
				targetIndex = PALETTES.length - 1;
				break;
			default:
				return;
		}
		event.preventDefault();
		const target = PALETTES[targetIndex];
		paletteButtonRefs.get(target.id)?.focus();
		selectPalette(target.id);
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

	const activePalette = $derived(
		PALETTE_BY_ID[preferencesStore.prefs.palette] ?? PALETTE_BY_ID[DEFAULT_PALETTE]
	);
	const activePaletteVariantSummary = $derived(
		`${activePalette.name} · ${activePalette.variantLabel[themeStore.resolved]} (${themeStore.resolved})`
	);
	const isNonDefaultPalette = $derived(preferencesStore.prefs.palette !== DEFAULT_PALETTE);

	const previewTimeZoneLabel = $derived(
		formatTimeZoneShortLabel(preferencesStore.prefs.timeZone, previewSampleMs)
	);
	const previewText = $derived(formatPreferencePreview(preferencesStore.prefs, previewSampleMs));
</script>

{#snippet paletteTile(palette: PaletteDefinition)}
	{@const selected = preferencesStore.prefs.palette === palette.id}
	{@const swatch = palette.swatches[themeStore.resolved]}
	<button
		type="button"
		role="radio"
		aria-checked={selected}
		tabindex={selected ? 0 : -1}
		data-palette-option={palette.id}
		use:registerPaletteButton={palette.id}
		onclick={() => selectPalette(palette.id)}
		onkeydown={(e) => handlePaletteKeydown(e, palette.id)}
		class={cn(
			'group flex min-h-12 w-full cursor-pointer items-center gap-2.5 rounded-lg border px-2.5 py-2 text-left transition-[border-color,background-color,box-shadow] duration-150 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring',
			selected
				? 'border-accent bg-accent-soft/75 shadow-xs dark:shadow-none'
				: 'border-border bg-canvas/60 hover:border-border-strong hover:bg-elevated/70'
		)}
	>
		<!-- 3-zone surface + accent miniature chip (Canvas -> Card -> Primary & Accent) -->
		<span
			aria-hidden="true"
			class="relative flex h-7 w-9 shrink-0 items-center justify-center rounded-md border border-border-strong/60 p-1"
			style:background-color={swatch.canvas}
		>
			<span
				class="flex h-full w-full items-center justify-center gap-1 rounded-[3px] border border-black/10 px-1 dark:border-white/10"
				style:background-color={swatch.card}
			>
				<span
					class="h-2.5 w-2.5 rounded-full ring-1 ring-black/15 dark:ring-white/15"
					style:background-color={swatch.primary}
				></span>
				<span
					class="h-2.5 w-2 rounded-xs ring-1 ring-black/15 dark:ring-white/15"
					style:background-color={swatch.accent}
				></span>
			</span>
		</span>

		<span class="min-w-0 flex-1">
			<span class="flex items-center gap-1.5">
				<span
					class={cn(
						'truncate font-heading text-xs font-semibold',
						selected ? 'text-accent-hi' : 'text-fg-primary'
					)}
				>
					{palette.name}
				</span>
				{#if palette.id === DEFAULT_PALETTE}
					<span class="rounded bg-elevated px-1.5 py-0.5 text-xs leading-none font-medium text-fg-muted">
						Default
					</span>
				{/if}
			</span>
			<span class="block truncate text-xs text-fg-muted">
				{palette.variantLabel[themeStore.resolved]}
			</span>
		</span>

		<span
			aria-hidden="true"
			class={cn(
				'flex h-4 w-4 shrink-0 items-center justify-center rounded-full border transition-colors',
				selected
					? 'border-accent bg-accent text-accent-fg'
					: 'border-border-strong/70 bg-transparent text-transparent'
			)}
		>
			<Check class="h-2.5 w-2.5" strokeWidth={3} />
		</span>
	</button>
{/snippet}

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
				<Skeleton class="h-36 w-full rounded-lg" />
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
			<div class="flex min-h-6 shrink-0 items-center gap-1.5" aria-live="polite" aria-atomic="true">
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
					{#if paletteUndoFrom}
						{@const undoTarget = paletteUndoFrom}
						<button
							type="button"
							onclick={() =>
								void updateAppearancePref({ palette: undoTarget }, { offerUndoFrom: null })}
							class="inline-flex min-h-6 cursor-pointer items-center gap-1 rounded-full border border-border bg-elevated px-2 py-0.5 font-heading text-xs font-semibold text-fg-primary transition-colors hover:border-border-strong hover:text-accent-hi focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring"
						>
							<RotateCcw class="h-3 w-3 shrink-0" aria-hidden="true" />
							Undo
						</button>
					{/if}
				{/if}
			</div>
		</div>

		{#if appearanceError}
			<div
				role="alert"
				class="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-danger/50 bg-danger-soft px-3.5 py-2.5 text-xs text-danger"
			>
				<span class="min-w-0 flex-1">{appearanceError}</span>
				{#if failedPaletteRetry}
					{@const retryTarget = failedPaletteRetry}
					<button
						type="button"
						onclick={() => void updateAppearancePref({ palette: retryTarget })}
						class="inline-flex min-h-7 shrink-0 cursor-pointer items-center rounded-md border border-danger/40 bg-surface px-2.5 py-1 font-heading text-xs font-semibold text-danger transition-colors hover:bg-danger-soft focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring"
					>
						Retry
					</button>
				{/if}
			</div>
		{/if}

		<!-- Appearance Mode -->
		<div class="flex flex-col gap-2">
			<div class="flex items-center justify-between gap-2">
				<span class="font-heading text-xs font-semibold text-fg-primary">Mode</span>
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
				label="Mode"
				size="md"
				surface="canvas"
				fullWidth
			/>
		</div>

		<!-- Color Palette -->
		<div class="flex flex-col gap-2.5 border-t border-border pt-4">
			<div class="flex flex-wrap items-center justify-between gap-2">
				<div class="flex min-w-0 items-baseline gap-2">
					<span id="settings-palette-label" class="font-heading text-xs font-semibold text-fg-primary">
						Color palette
					</span>
					<span class="truncate text-xs text-fg-muted" data-testid="active-palette-summary">
						{activePaletteVariantSummary}
					</span>
				</div>
				{#if isNonDefaultPalette}
					<button
						type="button"
						onclick={() => selectPalette(DEFAULT_PALETTE)}
						class="inline-flex min-h-6 cursor-pointer items-center gap-1 rounded-md px-1.5 py-0.5 font-heading text-xs font-semibold text-accent-hi transition-colors hover:bg-accent-soft/60 focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring"
					>
						<RotateCcw class="h-3 w-3 shrink-0" aria-hidden="true" />
						Reset to default
					</button>
				{/if}
			</div>
			<p id="settings-palette-help" class="text-xs text-fg-muted text-pretty">
				Adapts automatically to Light and Dark mode. Stream status colors stay consistent across palettes.
			</p>

			<div
				role="radiogroup"
				aria-labelledby="settings-palette-label"
				aria-describedby="settings-palette-help"
				class="flex flex-col gap-3"
			>
				<div class="flex flex-col gap-1.5">
					<span class="text-xs font-medium text-fg-muted">Miru Originals</span>
					<div class="grid grid-cols-1 gap-2 sm:grid-cols-2">
						{#each MIRU_PALETTES as palette (palette.id)}
							{@render paletteTile(palette)}
						{/each}
					</div>
				</div>

				<div class="flex flex-col gap-1.5">
					<span class="text-xs font-medium text-fg-muted">Community</span>
					<div class="grid grid-cols-1 gap-2 sm:grid-cols-2">
						{#each COMMUNITY_PALETTES as palette (palette.id)}
							{@render paletteTile(palette)}
						{/each}
					</div>
				</div>
			</div>

			<!-- Inline Telemetry Preview Strip -->
			<div
				data-testid="palette-telemetry-preview"
				class="stream-card-shell stream-card-live mt-1 flex flex-col gap-2.5 rounded-lg border bg-canvas p-3"
			>
				<div class="flex flex-wrap items-center justify-between gap-2">
					<div class="flex items-center gap-2">
						<MiruLogo size={20} />
						<span class="font-heading text-xs font-semibold text-fg-primary">
							Telemetry preview
						</span>
					</div>
					<div class="flex items-center gap-1.5">
						<span class="inline-flex items-center rounded-md bg-primary px-2 py-0.5 font-heading text-xs font-semibold text-primary-fg">
							Primary
						</span>
						<span class="inline-flex items-center rounded-md bg-accent-soft px-2 py-0.5 font-heading text-xs font-semibold text-accent-hi">
							Accent
						</span>
					</div>
				</div>
				<div class="flex flex-wrap items-center gap-1.5">
					<StatusBadge tone="direct-play">Direct Play</StatusBadge>
					<StatusBadge tone="direct-stream">Direct Stream</StatusBadge>
					<StatusBadge tone="hw-transcode">HW</StatusBadge>
					<StatusBadge tone="sw-transcode">SW</StatusBadge>
					<StatusBadge tone="danger">Offline</StatusBadge>
				</div>
			</div>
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
				<Switch
					id="settings-smooth-live-progress"
					size="md"
					checked={preferencesStore.prefs.smoothLiveProgress}
					onCheckedChange={(next) =>
						void updateAppearancePref({
							smoothLiveProgress: next
						})}
					aria-labelledby="settings-smooth-live-progress-label"
					aria-describedby="settings-smooth-live-progress-desc"
					class={smoothProgressPausedByMotion ? 'opacity-55' : ''}
				/>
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
					<Switch
						id="settings-relative-ts"
						size="md"
						checked={preferencesStore.prefs.relativeTimestamps}
						onCheckedChange={(next) =>
							void updateDisplayPref({
								relativeTimestamps: next
							})}
						aria-labelledby="settings-relative-ts-label"
						aria-describedby="settings-relative-ts-desc"
					/>
				</div>

				<div class="flex flex-wrap items-center gap-x-3 gap-y-1 rounded-lg bg-elevated px-3.5 py-2.5">
					<span class="text-xs font-medium text-fg-muted">Preview</span>
					<span class="font-mono text-xs font-semibold text-accent-hi tabular-nums">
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
						<Switch
							id="settings-dashboard-highlights"
							size="md"
							checked={preferencesStore.prefs.showDashboardHighlights}
							onCheckedChange={(next) =>
								void updateDisplayPref({
									showDashboardHighlights: next
								})}
							aria-labelledby="settings-dashboard-highlights-label"
							aria-describedby="settings-dashboard-highlights-desc"
						/>
					</div>
				{/if}
			</div>
		</div>
	</section>
	</div>
	{/if}
</div>
