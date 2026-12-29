<script lang="ts">
	import { onDestroy } from 'svelte';
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import Bell from '@lucide/svelte/icons/bell';
	import Check from '@lucide/svelte/icons/check';
	import Keyboard from '@lucide/svelte/icons/keyboard';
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
	import { formatPreferencePreview, formatTimeZoneShortLabel } from '$lib/format/datetime';
	import { runThemeTransition } from '$lib/motion';
	import { browserNotificationsStore } from '$lib/notifications/browserNotifications.svelte';
	import { cn } from '$lib/utils';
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
	import { toastsStore } from '$stores/toasts.svelte';

	type Props = {
		active?: boolean;
	};

	let { active = true }: Props = $props();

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

	// Appearance & Motion (instant-save, viewport-anchored toast feedback)
	let appearanceStatus = $state<'idle' | 'saved'>('idle');
	let appearanceSavedPulse = $state(0);
	let appearanceError = $state<string | null>(null);
	let paletteUndoFrom = $state<PaletteId | null>(null);
	let paletteBurstOrigin = $state<PaletteId | null>(null);
	let pendingKeyboardPalette = $state<PaletteId | null>(null);
	let failedPaletteRetry = $state<PaletteId | null>(null);
	let appearanceSeq = 0;
	let appearanceSavedTimer: ReturnType<typeof setTimeout> | null = null;
	let paletteDebounceTimer: ReturnType<typeof setTimeout> | null = null;
	let modeControlEl: HTMLDivElement | undefined = $state();
	const paletteButtonRefs = new Map<PaletteId, HTMLButtonElement>();

	// Display & Analytics (instant-save with live preview)
	let displayStatus = $state<'idle' | 'saved'>('idle');
	let displaySavedPulse = $state(0);
	let displayError = $state<string | null>(null);
	let displaySeq = 0;
	let displaySavedTimer: ReturnType<typeof setTimeout> | null = null;
	let previewSampleMs = $state(Date.now());
	let browserNotifFeedback = $state<string | null>(null);

	$effect(() => {
		if (!active) return;
		return toastsStore.registerInlineScope('settings:preferences');
	});

	async function handleBrowserNotificationsToggle(next: boolean) {
		browserNotifFeedback = null;
		const result = await browserNotificationsStore.setEnabled(next);
		if (next && result.permission === 'denied') {
			browserNotifFeedback =
				'Notifications are blocked for this site. Allow them in your browser settings to enable.';
		} else if (next && !result.enabled) {
			browserNotifFeedback = 'Permission request was dismissed.';
		}
	}

	async function handleSendTestBrowserNotification() {
		browserNotifFeedback = null;
		const sent = await browserNotificationsStore.sendTest();
		if (sent) {
			browserNotifFeedback =
				browserNotificationsStore.lastTestVia === 'web_push'
					? 'Sent a test Web Push notification via Miru.'
					: 'Sent a test notification to this browser.';
		} else {
			browserNotifFeedback =
				browserNotificationsStore.lastTestError ?? 'Could not display a browser notification right now.';
		}
	}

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

	function clearPaletteDebounce() {
		if (paletteDebounceTimer !== null) {
			clearTimeout(paletteDebounceTimer);
			paletteDebounceTimer = null;
		}
	}

	onDestroy(() => {
		clearSavedTimer('appearance');
		clearSavedTimer('display');
		clearPaletteDebounce();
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
		clearPaletteDebounce();
		pendingKeyboardPalette = null;
		const seq = ++appearanceSeq;
		const previousPalette = paletteBurstOrigin ?? preferencesStore.prefs.palette;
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
			paletteBurstOrigin = null;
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
			paletteBurstOrigin = null;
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

	function handleThemeModeChange(next: ThemePreference) {
		const nextResolved = next === 'system' ? themeStore.systemTheme : next;
		if (nextResolved !== themeStore.resolved) {
			const focusedRadio = modeControlEl?.querySelector<HTMLElement>('[role="radio"]:focus') ?? null;
			runThemeTransition(() => void updateAppearancePref({ theme: next }), {
				origin: focusedRadio ?? modeControlEl
			});
			return;
		}
		void updateAppearancePref({ theme: next });
	}

	function selectPalette(next: PalettePreference, opts?: { debounceMs?: number }) {
		const currentEffective = pendingKeyboardPalette ?? preferencesStore.prefs.palette;
		if (next === currentEffective && failedPaletteRetry === null) return;

		if (opts?.debounceMs && opts.debounceMs > 0) {
			// Preserve the pre-burst palette across rapid Arrow-key traversal so Undo returns to the starting palette
			if (paletteBurstOrigin === null) {
				paletteBurstOrigin = paletteUndoFrom ?? preferencesStore.prefs.palette;
			}
			pendingKeyboardPalette = next;
			themeStore.setPalette(next);
			clearPaletteDebounce();
			const origin = paletteBurstOrigin;
			paletteDebounceTimer = setTimeout(() => {
				paletteDebounceTimer = null;
				const target = pendingKeyboardPalette;
				if (!target) return;
				void updateAppearancePref({ palette: target }, { offerUndoFrom: origin !== target ? origin : null });
			}, opts.debounceMs);
			return;
		}

		// Direct click/tap persists immediately while keeping an active Undo origin if user clicks again mid-burst
		const origin = paletteBurstOrigin ?? paletteUndoFrom ?? preferencesStore.prefs.palette;
		void updateAppearancePref({ palette: next }, { offerUndoFrom: origin !== next ? origin : null });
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
		selectPalette(target.id, { debounceMs: 250 });
	}

	async function updateDisplayPref(patch: ImmediatePreferencesPatch) {
		const seq = ++displaySeq;
		clearSavedTimer('display');
		displayError = null;
		previewSampleMs = Date.now();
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

	const effectivePaletteId = $derived(pendingKeyboardPalette ?? preferencesStore.prefs.palette);
	const activePalette = $derived(
		PALETTE_BY_ID[effectivePaletteId] ?? PALETTE_BY_ID[DEFAULT_PALETTE]
	);
	const activePaletteVariantSummary = $derived.by(() => {
		const variant = activePalette.variantLabel[themeStore.resolved];
		return variant.toLowerCase() === themeStore.resolved
			? `${activePalette.name} · ${variant}`
			: `${activePalette.name} · ${variant} (${themeStore.resolved})`;
	});
	const isNonDefaultPalette = $derived(effectivePaletteId !== DEFAULT_PALETTE);

	const previewTimeZoneLabel = $derived(
		formatTimeZoneShortLabel(preferencesStore.prefs.timeZone, previewSampleMs)
	);
	const previewText = $derived(formatPreferencePreview(preferencesStore.prefs, previewSampleMs));
</script>

{#snippet savedToastCapsule(testId: string, pulseCount: number, undoTarget: PaletteId | null)}
	<div
		class="inline-flex items-center gap-1 rounded-full border border-border-strong bg-surface/95 p-1 shadow-xl backdrop-blur-md"
	>
		{#key pulseCount}
			<span
				role="status"
				data-testid={testId}
				class={cn(
					'inline-flex shrink-0 items-center gap-1.5 rounded-full bg-success-soft pl-2.5 pr-3 font-heading text-xs font-semibold text-success',
					undoTarget ? 'h-11 sm:h-8' : 'h-8',
					pulseCount > 1 ? 'animate-save-repulse' : 'animate-save-pulse'
				)}
			>
				<Check class="h-3.5 w-3.5 shrink-0" strokeWidth={2.25} aria-hidden="true" />
				<span>Saved</span>
			</span>
		{/key}
		{#if undoTarget}
			<button
				type="button"
				onclick={() => void updateAppearancePref({ palette: undoTarget }, { offerUndoFrom: null })}
				class="inline-flex h-11 shrink-0 cursor-pointer items-center gap-1.5 rounded-full bg-elevated pl-2.5 pr-3 font-heading text-xs font-semibold text-fg-primary transition-[background-color,color,transform,scale] duration-150 ease-[var(--ease-out-quart)] hover:bg-subtle hover:text-accent-hi active:scale-[0.97] focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:active:scale-100 sm:h-8"
			>
				<RotateCcw class="h-3.5 w-3.5 shrink-0" strokeWidth={2} aria-hidden="true" />
				<span>Undo</span>
			</button>
		{/if}
	</div>
{/snippet}

{#snippet paletteTile(palette: PaletteDefinition)}
	{@const selected = effectivePaletteId === palette.id}
	{@const swatch = palette.swatches[themeStore.resolved]}
	{@const variant = palette.variantLabel[themeStore.resolved]}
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
			'group flex min-h-12 w-full cursor-pointer items-center gap-3 rounded-lg border px-3 py-2 text-left transition-[border-color,background-color,box-shadow] duration-150 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring',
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
			<span
				class={cn(
					'block truncate font-heading text-xs font-semibold',
					selected ? 'text-accent-hi' : 'text-fg-primary'
				)}
			>
				{palette.name}
			</span>
			<span class="block truncate text-xs text-fg-muted">
				{palette.id === DEFAULT_PALETTE ? `${variant} · Default` : variant}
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

<div>
	{#if showInitialLoading}
		<div
			role="region"
			aria-label="Loading preferences"
			aria-busy="true"
			class="grid grid-cols-1 gap-5 xl:grid-cols-12 xl:items-start"
		>
			<div class="flex flex-col gap-4 rounded-xl border border-border bg-surface p-4 shadow-xs sm:p-5 xl:col-span-7 dark:shadow-none">
				<div class="flex flex-col gap-1.5">
					<Skeleton class="h-4 w-44" />
					<Skeleton class="h-3 w-56" />
				</div>
				<Skeleton class="h-9 w-full rounded-lg" />
				<Skeleton class="h-36 w-full rounded-lg" />
				<Skeleton class="h-9 w-full rounded-lg" />
			</div>
			<div class="flex flex-col gap-4 rounded-xl border border-border bg-surface p-4 shadow-xs sm:p-5 xl:col-span-5 dark:shadow-none">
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
	<div class="grid grid-cols-1 gap-5 xl:grid-cols-12 xl:items-start">
	<!-- Appearance & Motion (instant-save) -->
	<section
		aria-labelledby="settings-appearance-heading"
		class="flex min-w-0 flex-col gap-4 rounded-xl border border-border bg-surface p-4 shadow-xs sm:p-5 xl:col-span-7 dark:shadow-none"
	>
		<div class="flex flex-col gap-1">
			<h2 id="settings-appearance-heading" class="font-heading text-base font-semibold text-fg-primary text-balance">
				Appearance &amp; Motion
			</h2>
			<p class="text-xs text-fg-secondary text-pretty">
				Changes apply and save immediately.
			</p>
		</div>

		<!-- Theme & Palette -->
		<div class="flex flex-col gap-3">
			<h3 class="font-heading text-sm font-semibold text-fg-primary text-balance">
				Theme &amp; palette
			</h3>

			<div class="flex flex-col gap-2">
				<div class="flex items-center justify-between gap-2">
					<span class="font-heading text-xs font-semibold text-fg-primary">Mode</span>
					{#if preferencesStore.prefs.theme === 'system'}
						<span class="text-xs text-fg-muted">
							System ({themeStore.systemTheme})
						</span>
					{/if}
				</div>
				<div bind:this={modeControlEl}>
					<SegmentedControl
						options={THEME_OPTIONS}
						value={preferencesStore.prefs.theme}
						onchange={handleThemeModeChange}
						label="Mode"
						size="md"
						surface="canvas"
						mobileTouchTarget
						fullWidth
					/>
				</div>
			</div>

			<div class="flex flex-col gap-2.5 pt-1">
				<div class="flex min-h-6 items-center justify-between gap-2">
					<span id="settings-palette-label" class="font-heading text-xs font-semibold text-fg-primary">
						Color palette
					</span>
					{#if isNonDefaultPalette}
						<button
							type="button"
							onclick={() => selectPalette(DEFAULT_PALETTE)}
							class="-my-2.5 inline-flex min-h-11 shrink-0 cursor-pointer items-center gap-1.5 rounded-md px-2.5 py-1 font-heading text-xs font-semibold text-accent-hi transition-colors hover:bg-accent-soft/60 focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring sm:-my-1 sm:min-h-8 sm:px-2"
						>
							<RotateCcw class="h-3 w-3 shrink-0" aria-hidden="true" />
							Reset to default
						</button>
					{/if}
				</div>

				<div class="flex flex-col gap-0.5">
					<p class="text-xs font-medium text-fg-secondary" data-testid="active-palette-summary">
						{activePaletteVariantSummary}
					</p>
					<p id="settings-palette-help" class="text-xs text-fg-muted text-pretty">
						{activePalette.description} Stream status colors stay consistent across palettes.
					</p>
				</div>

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

				<!-- Viewport-anchored Appearance instant-save & error feedback (DOM-adjacent to palette radiogroup for 1-Tab Undo/Retry) -->
				<div
					aria-live="polite"
					aria-atomic="true"
					class={cn(
						'fixed right-4 bottom-[calc(5.625rem+env(safe-area-inset-bottom,0px))] z-40 flex max-w-[calc(100vw-2rem)] flex-col items-end gap-2 md:right-6 md:bottom-6',
						appearanceStatus === 'idle' && !appearanceError && 'pointer-events-none'
					)}
				>
					{#if appearanceError}
						<div
							role="alert"
							class={cn(
								'flex flex-wrap items-center gap-2.5 rounded-xl border border-danger/50 bg-danger-soft text-xs text-danger shadow-xl',
								failedPaletteRetry ? 'py-2 pr-2 pl-3.5' : 'px-3.5 py-2.5'
							)}
						>
							<span class="min-w-0 flex-1">{appearanceError}</span>
							{#if failedPaletteRetry}
								{@const retryTarget = failedPaletteRetry}
								<button
									type="button"
									onclick={() => void updateAppearancePref({ palette: retryTarget })}
									class="inline-flex h-11 shrink-0 cursor-pointer items-center rounded-lg border border-danger/40 bg-surface px-3 font-heading text-xs font-semibold text-danger transition-colors hover:bg-danger-soft focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:h-8 sm:px-2.5"
								>
									Retry
								</button>
							{/if}
						</div>
					{:else if appearanceStatus === 'saved'}
						{@render savedToastCapsule('appearance-saved-badge', appearanceSavedPulse, paletteUndoFrom)}
					{/if}
				</div>

				<!-- Flat Raised Telemetry Preview Row (zero live glow, zero nested border) -->
				<div
					data-testid="palette-telemetry-preview"
					class="mt-1 flex flex-col gap-2.5 rounded-lg bg-elevated p-3"
				>
					<div class="flex flex-wrap items-center justify-between gap-2">
						<div class="flex items-center gap-2">
							<MiruLogo size={20} />
							<span class="font-heading text-xs font-semibold text-fg-primary">
								Telemetry preview
							</span>
						</div>
						<span class="font-mono text-xs font-semibold text-accent-hi tabular-nums">
							24.8 Mbps · 4K HEVC
						</span>
					</div>
					<div class="flex flex-wrap items-center gap-1.5">
						<StatusBadge tone="direct-play">Direct Play</StatusBadge>
						<StatusBadge tone="direct-stream">Direct Stream</StatusBadge>
						<StatusBadge tone="hw-transcode">HW Transcode</StatusBadge>
						<StatusBadge tone="sw-transcode">SW Transcode</StatusBadge>
						<StatusBadge tone="danger">Offline</StatusBadge>
					</div>
				</div>
			</div>
		</div>

		<!-- Motion -->
		<div class="flex flex-col gap-3 border-t border-border pt-4">
			<h3 class="font-heading text-sm font-semibold text-fg-primary text-balance">
				Motion
			</h3>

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
					mobileTouchTarget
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
				/>
			</div>
		</div>
	</section>

	<!-- Display & Analytics (instant-save with live Preview) -->
	<section
		aria-labelledby="settings-display-heading"
		class="flex min-w-0 flex-col gap-4 rounded-xl border border-border bg-surface p-4 shadow-xs sm:p-5 xl:col-span-5 dark:shadow-none"
	>
		<div class="flex flex-col gap-1">
			<h2 id="settings-display-heading" class="font-heading text-base font-semibold text-fg-primary text-balance">
				Display &amp; Analytics
			</h2>
			<p class="text-xs text-fg-secondary text-pretty">
				Timestamp formatting, timezone, and dashboard defaults save immediately.
			</p>
		</div>

		<div class="flex flex-col gap-5">
			<!-- Date & Time Format -->
			<div class="flex flex-col gap-3">
				<h3 class="font-heading text-sm font-semibold text-fg-primary text-balance">
					Date &amp; time format
				</h3>

				<div class="grid grid-cols-1 gap-4 sm:grid-cols-2 xl:grid-cols-1">
					<div class="flex flex-col gap-1.5">
						<span class="font-heading text-xs font-semibold text-fg-primary">Time format</span>
						<SegmentedControl
							options={TIME_OPTIONS}
							value={preferencesStore.prefs.timeFormat}
							onchange={(next) => void updateDisplayPref({ timeFormat: next })}
							label="Time format"
							size="md"
							surface="canvas"
							mobileTouchTarget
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
							mobileTouchTarget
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
						mobileTouchTarget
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

				<div class="grid grid-cols-1 gap-4 sm:grid-cols-2 xl:grid-cols-1">
					<div class="flex flex-col gap-1.5">
						<span class="font-heading text-xs font-semibold text-fg-primary">Default stats range</span>
						<SegmentedControl
							options={RANGE_OPTIONS}
							value={preferencesStore.prefs.defaultStatsRange}
							onchange={(next) => void updateDisplayPref({ defaultStatsRange: next })}
							label="Default stats range"
							size="md"
							surface="canvas"
							mobileTouchTarget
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
							mobileTouchTarget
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

			<!-- Notifications (device-local browser alerts when tab is hidden) -->
			<div
				data-testid="settings-notifications-section"
				class="flex flex-col gap-3 border-t border-border pt-4"
			>
				<h3 class="font-heading text-sm font-semibold text-fg-primary text-balance">
					Notifications
				</h3>

				<div class="flex items-center justify-between gap-3">
					<label
						for="settings-browser-notifications"
						class="min-w-0 flex-1 cursor-pointer py-1 select-none"
					>
						<span class="flex flex-wrap items-center gap-2">
							<span
								id="settings-browser-notifications-label"
								class="font-heading text-xs font-semibold text-fg-primary"
							>
								Browser notifications in background
							</span>
							{#if browserNotificationsStore.permission === 'denied'}
								<Tag tone="warning">Blocked</Tag>
							{:else if !browserNotificationsStore.supported}
								<Tag tone="neutral">Unsupported</Tag>
							{:else if browserNotificationsStore.active && browserNotificationsStore.pushSubscribed}
								<Tag tone="success">Web Push</Tag>
							{/if}
						</span>
						<span
							id="settings-browser-notifications-desc"
							class="block text-xs text-fg-muted text-pretty"
						>
							{#if !browserNotificationsStore.supported}
								Not supported in this browser.
							{:else if browserNotificationsStore.permission === 'denied'}
								Blocked in browser site settings — allow notifications for this site to enable.
							{:else if browserNotificationsStore.serverPushEnabled && browserNotificationsStore.pushSupported}
								Show OS alerts on this device when background tasks finish — even when the installed PWA is closed.
							{:else}
								Show OS alerts on this device when background tasks finish while Miru is in a hidden tab.
							{/if}
						</span>
					</label>
					<Switch
						id="settings-browser-notifications"
						size="md"
						checked={browserNotificationsStore.enabled}
						disabled={!browserNotificationsStore.supported ||
							browserNotificationsStore.permission === 'denied' ||
							browserNotificationsStore.requesting}
						onCheckedChange={(next) => void handleBrowserNotificationsToggle(next)}
						aria-labelledby="settings-browser-notifications-label"
						aria-describedby="settings-browser-notifications-desc"
					/>
				</div>

				{#if browserNotificationsStore.isIosNonStandalone}
					<p class="text-xs text-fg-muted text-pretty">
						On iOS, add Miru to your Home Screen first to receive background push notifications.
					</p>
				{/if}

				{#if browserNotificationsStore.active}
					<div class="flex flex-wrap items-center justify-between gap-2">
						<span class="text-xs text-fg-muted text-pretty">
							{#if browserNotificationsStore.pushSubscribed}
								Active on this device via Web Push. In-app toasts appear automatically when you leave an active task.
							{:else}
								Device-only setting. In-app toasts appear automatically when you leave an active task.
							{/if}
						</span>
						<button
							type="button"
							data-testid="settings-browser-notifications-test"
							disabled={browserNotificationsStore.sendingTest}
							onclick={() => void handleSendTestBrowserNotification()}
							class="inline-flex min-h-11 shrink-0 cursor-pointer items-center gap-1.5 rounded-lg border border-input-border bg-surface px-3 font-heading text-xs font-semibold text-fg-primary transition-colors hover:border-border-strong hover:bg-elevated focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring disabled:cursor-not-allowed disabled:opacity-60 sm:min-h-8"
						>
							<Bell class="h-3.5 w-3.5 text-fg-secondary" aria-hidden="true" />
							{browserNotificationsStore.sendingTest ? 'Sending…' : 'Send test'}
						</button>
					</div>
				{/if}

				{#if browserNotifFeedback}
					<p role="status" class="text-xs text-fg-secondary text-pretty">
						{browserNotifFeedback}
					</p>
				{/if}
			</div>

			<div
				data-testid="settings-keyboard-shortcuts-row"
				class="hidden items-center justify-between gap-3 border-t border-border pt-4 md:flex"
			>
				<div class="min-w-0">
					<p class="font-heading text-xs font-semibold text-fg-primary">Keyboard shortcuts</p>
					<p class="text-xs text-fg-muted text-pretty">
						Press <kbd class="rounded border border-border-strong bg-canvas px-1 py-0.5 font-mono text-xs text-fg-primary">?</kbd> anywhere to view navigation and search keys.
					</p>
				</div>
				<button
					type="button"
					onclick={() => typeof window !== 'undefined' && window.dispatchEvent(new CustomEvent('miru:open-shortcuts'))}
					class="inline-flex min-h-8 shrink-0 cursor-pointer items-center gap-1.5 rounded-lg border border-input-border bg-surface px-3 font-heading text-xs font-semibold text-fg-primary transition-colors hover:border-border-strong hover:bg-elevated focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
				>
					<Keyboard class="h-3.5 w-3.5 text-fg-secondary" aria-hidden="true" />
					View shortcuts
				</button>
			</div>
		</div>

		<!-- Viewport-anchored Display instant-save & error feedback -->
		<div
			aria-live="polite"
			aria-atomic="true"
			class={cn(
				'fixed right-4 z-40 flex max-w-[calc(100vw-2rem)] flex-col items-end gap-2 md:right-6',
				appearanceStatus === 'saved' || appearanceError
					? 'bottom-[calc(9.5rem+env(safe-area-inset-bottom,0px))] md:bottom-20'
					: 'bottom-[calc(5.625rem+env(safe-area-inset-bottom,0px))] md:bottom-6',
				displayStatus === 'idle' && !displayError && 'pointer-events-none'
			)}
		>
			{#if displayError}
				<div
					role="alert"
					class="rounded-xl border border-danger/50 bg-danger-soft px-3.5 py-2.5 text-xs text-danger shadow-xl"
				>
					{displayError}
				</div>
			{:else if displayStatus === 'saved'}
				{@render savedToastCapsule('display-saved-badge', displaySavedPulse, null)}
			{/if}
		</div>
	</section>
	</div>
	{/if}
</div>
