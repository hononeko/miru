<script lang="ts">
	import { goto } from '$app/navigation';
	import Monitor from '@lucide/svelte/icons/monitor';
	import Moon from '@lucide/svelte/icons/moon';
	import Sun from '@lucide/svelte/icons/sun';
	import X from '@lucide/svelte/icons/x';
	import { MiruApiError } from '$api/client';
	import Button from '$components/ui/Button.svelte';
	import SegmentedControl from '$components/ui/SegmentedControl.svelte';
	import { preferencesStore } from '$stores/preferences.svelte';
	import { themeStore } from '$stores/theme.svelte';
	import { modalDialog } from '$lib/actions/modalDialog';
	import { sheetDrag } from '$lib/actions/sheetDrag';
	import { applyMotionPreference } from '$lib/motion';
	import type {
		MotionPreference,
		ThemePreference,
		TimeFormatPreference,
		UpdateUserPreferencesRequest
	} from '$api/types';
	import { cn, formatPreferencePreview } from '$lib/utils';

	let dialogEl: HTMLDialogElement | undefined = $state();
	let draft = $state<UpdateUserPreferencesRequest>({
		theme: preferencesStore.prefs.theme,
		timeFormat: preferencesStore.prefs.timeFormat,
		dateFormat: preferencesStore.prefs.dateFormat,
		defaultStatsRange: preferencesStore.prefs.defaultStatsRange,
		relativeTimestamps: preferencesStore.prefs.relativeTimestamps,
		analyticsMetric: preferencesStore.prefs.analyticsMetric,
		motionPreference: preferencesStore.prefs.motionPreference,
		smoothLiveProgress: preferencesStore.prefs.smoothLiveProgress
	});
	let previewSampleMs = $state(Date.now());
	let saveError = $state<string | null>(null);
	let saving = $state(false);
	let savedOnClose = false;

	const THEME_OPTIONS: { value: ThemePreference; label: string; icon: typeof Monitor }[] = [
		{ value: 'system', label: 'System', icon: Monitor },
		{ value: 'dark', label: 'Dark', icon: Moon },
		{ value: 'light', label: 'Light', icon: Sun }
	];

	const TIME_OPTIONS: { value: TimeFormatPreference; label: string }[] = [
		{ value: '24h', label: '24-hour' },
		{ value: '12h', label: '12-hour' }
	];

	const MOTION_OPTIONS: { value: MotionPreference; label: string }[] = [
		{ value: 'system', label: 'System' },
		{ value: 'full', label: 'Full' },
		{ value: 'reduced', label: 'Reduced' }
	];

	const hasUnsavedChanges = $derived(
		draft.theme !== preferencesStore.prefs.theme ||
			draft.timeFormat !== preferencesStore.prefs.timeFormat ||
			draft.relativeTimestamps !== preferencesStore.prefs.relativeTimestamps ||
			draft.motionPreference !== preferencesStore.prefs.motionPreference ||
			draft.smoothLiveProgress !== preferencesStore.prefs.smoothLiveProgress
	);

	const previewText = $derived(formatPreferencePreview(draft, previewSampleMs));

	function syncDraftFromStore() {
		draft = {
			theme: preferencesStore.prefs.theme,
			timeFormat: preferencesStore.prefs.timeFormat,
			dateFormat: preferencesStore.prefs.dateFormat,
			defaultStatsRange: preferencesStore.prefs.defaultStatsRange,
			relativeTimestamps: preferencesStore.prefs.relativeTimestamps,
			analyticsMetric: preferencesStore.prefs.analyticsMetric,
			motionPreference: preferencesStore.prefs.motionPreference,
			smoothLiveProgress: preferencesStore.prefs.smoothLiveProgress
		};
		previewSampleMs = Date.now();
		saveError = null;
	}

	$effect(() => {
		if (!dialogEl) return;
		if (preferencesStore.modalOpen) {
			syncDraftFromStore();
			savedOnClose = false;
			if (!dialogEl.open) {
				dialogEl.showModal();
				dialogEl.focus({ preventScroll: true });
			}
		} else if (dialogEl.open) {
			dialogEl.close();
		}
	});

	function selectTheme(nextTheme: ThemePreference) {
		draft.theme = nextTheme;
		themeStore.set(nextTheme);
	}

	function selectMotion(nextMotion: MotionPreference) {
		draft.motionPreference = nextMotion;
		applyMotionPreference(nextMotion);
	}

	function handleDialogClose() {
		if (dialogEl) {
			dialogEl.returnValue = '';
		}
		if (!savedOnClose) {
			themeStore.set(preferencesStore.prefs.theme);
			applyMotionPreference(preferencesStore.prefs.motionPreference);
		}
		saveError = null;
		preferencesStore.closeModal();
	}

	function handleCancel() {
		savedOnClose = false;
		themeStore.set(preferencesStore.prefs.theme);
		applyMotionPreference(preferencesStore.prefs.motionPreference);
		preferencesStore.closeModal();
	}

	function handleOpenProfileClick(e: MouseEvent) {
		if (e.metaKey || e.ctrlKey || e.shiftKey || e.altKey || e.button !== 0) {
			return;
		}
		e.preventDefault();
		handleCancel();
		void goto('/profile');
	}

	async function handleSave(e: SubmitEvent) {
		e.preventDefault();
		if (saving || preferencesStore.saving) return;
		saveError = null;
		saving = true;
		try {
			await preferencesStore.save(draft);
			savedOnClose = true;
			preferencesStore.closeModal();
		} catch (err) {
			saveError =
				err instanceof MiruApiError
					? err.detail
					: err instanceof Error
						? err.message
						: 'Failed to save preferences';
		} finally {
			saving = false;
		}
	}
</script>

<dialog
	bind:this={dialogEl}
	tabindex="-1"
	aria-labelledby="user-preferences-title"
	onclose={handleDialogClose}
	use:modalDialog
	use:sheetDrag={{ onDismiss: handleCancel }}
	class="m-0 mt-auto w-full max-w-none rounded-t-2xl border-t border-border-strong bg-surface p-0 text-fg-primary shadow-2xl focus:outline-none open:flex open:flex-col max-h-[90dvh] md:m-auto md:w-full md:max-w-lg md:rounded-2xl md:border"
>
	{#if preferencesStore.modalOpen}
		<div
			data-sheet-drag-handle
			class="flex shrink-0 cursor-grab touch-none justify-center pt-2.5 pb-1 active:cursor-grabbing md:hidden"
		>
			<div class="h-1 w-10 rounded-full bg-border-strong"></div>
		</div>

		<!-- Header -->
		<div class="flex items-start justify-between gap-3 border-b border-border px-5 py-4">
			<div class="min-w-0">
				<h2 id="user-preferences-title" class="font-heading text-base font-semibold text-fg-primary">
					Quick Preferences
				</h2>
				<a
					href="/profile"
					onclick={handleOpenProfileClick}
					class="mt-0.5 inline-flex min-h-7 items-center gap-1 py-1 text-xs font-medium text-cyan-hi transition-colors motion-reduce:transition-none hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
				>
					Open full Profile & account settings →
				</a>
			</div>
			<button
				type="button"
				aria-label="Close"
				onclick={handleCancel}
				class="inline-flex h-8 w-8 shrink-0 cursor-pointer items-center justify-center rounded-lg text-fg-muted transition-colors motion-reduce:transition-none hover:bg-elevated hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
			>
				<X class="h-4 w-4" />
			</button>
		</div>

		<!-- Preferences form: flex-auto, not flex-1, because WebKit before 26.4 resolves a 0% basis to 0px in an
		auto-height dialog and collapses the modal -->
		<form onsubmit={handleSave} class="flex min-h-0 flex-auto flex-col">
			<div data-modal-body class="flex min-h-0 flex-col gap-4 overflow-y-auto overscroll-contain px-5 py-4">
				{#if saveError}
					<div role="alert" class="rounded-lg border border-danger/50 bg-danger-soft px-3.5 py-2.5 text-xs text-danger">
						{saveError}
					</div>
				{/if}

				<!-- Appearance -->
				<section aria-label="Appearance" class="flex flex-col gap-2">
					<div class="flex items-center justify-between gap-2">
						<span class="font-heading text-xs font-semibold text-fg-primary">
							Appearance
						</span>
						{#if draft.theme === 'system'}
							<span class="text-xs text-fg-muted">
								System ({themeStore.systemTheme})
							</span>
						{/if}
					</div>
					<SegmentedControl
						options={THEME_OPTIONS}
						value={draft.theme}
						onchange={selectTheme}
						label="Color theme"
						fullWidth
					/>
				</section>

				<!-- Time & Timestamps -->
				<section aria-label="Time & Timestamps" class="flex flex-col gap-3 border-t border-border pt-4">
					<span class="font-heading text-xs font-semibold text-fg-primary">
						Time & Timestamps
					</span>

					<div class="flex flex-col gap-1.5">
						<span class="text-xs font-medium text-fg-secondary">Time Format</span>
						<SegmentedControl
							options={TIME_OPTIONS}
							value={draft.timeFormat}
							onchange={(next) => (draft.timeFormat = next)}
							label="Time format"
							fullWidth
						/>
					</div>

					<div class="flex items-center justify-between gap-3 py-0.5">
						<div class="min-w-0">
							<p id="quick-relative-ts-label" class="text-xs font-semibold text-fg-primary">
								Relative Timestamps
							</p>
							<p class="text-xs text-fg-muted">
								Show "5m ago" alongside or instead of absolute timestamps.
							</p>
						</div>
						<button
							type="button"
							role="switch"
							aria-checked={draft.relativeTimestamps}
							aria-labelledby="quick-relative-ts-label"
							onclick={() => (draft.relativeTimestamps = !draft.relativeTimestamps)}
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

					<div class="flex items-center justify-between gap-2 rounded-lg bg-elevated px-3.5 py-2.5">
						<span class="text-xs font-medium text-fg-muted">Preview</span>
						<span class="font-mono text-xs font-semibold text-cyan-hi tabular-nums">
							{previewText}
						</span>
					</div>
				</section>

				<!-- Motion -->
				<section aria-label="Motion" class="flex flex-col gap-3 border-t border-border pt-4">
					<span class="font-heading text-xs font-semibold text-fg-primary">
						Motion
					</span>

					<div class="flex flex-col gap-1.5">
						<span class="text-xs font-medium text-fg-secondary">Animations</span>
						<SegmentedControl
							options={MOTION_OPTIONS}
							value={draft.motionPreference}
							onchange={selectMotion}
							label="Animation preference"
							fullWidth
						/>
						<p class="text-xs text-fg-muted">
							Follow your system setting, keep full transitions, or switch to calm reduced motion.
						</p>
					</div>

					<div class="flex items-center justify-between gap-3 py-0.5">
						<div class="min-w-0">
							<p id="quick-smooth-live-progress-label" class="text-xs font-semibold text-fg-primary">
								Smooth Live Progress
							</p>
							<p class="text-xs text-fg-muted">
								Continuously advance active stream progress bars between server ticks (pauses in reduced motion or background tabs).
							</p>
						</div>
						<button
							type="button"
							role="switch"
							aria-checked={draft.smoothLiveProgress}
							aria-labelledby="quick-smooth-live-progress-label"
							onclick={() => (draft.smoothLiveProgress = !draft.smoothLiveProgress)}
							class={cn(
								'relative inline-flex h-6 w-11 shrink-0 cursor-pointer items-center rounded-full border transition-colors motion-reduce:transition-none focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring',
								draft.smoothLiveProgress
									? 'border-switch-on bg-switch-on'
									: 'border-border-strong bg-subtle'
							)}
						>
							<span
								class={cn(
									'inline-block h-4 w-4 rounded-full shadow transition-transform duration-200 ease-[var(--ease-out-quart)] motion-reduce:transition-none',
									draft.smoothLiveProgress ? 'translate-x-5.5 bg-switch-knob-on' : 'translate-x-1 bg-white'
								)}
							></span>
						</button>
					</div>
				</section>
			</div>

			<!-- Footer -->
			<div class="flex items-center justify-between gap-2 border-t border-border px-5 py-3.5 safe-pb">
				{#if hasUnsavedChanges}
					<span class="text-xs text-fg-muted">Unsaved changes</span>
				{:else}
					<span></span>
				{/if}
				<div class="flex items-center gap-2">
					<Button type="button" variant="ghost" size="sm" onclick={handleCancel}>
						Cancel
					</Button>
					<Button type="submit" variant="primary" size="sm" disabled={saving || preferencesStore.saving}>
						{saving || preferencesStore.saving ? 'Saving…' : 'Save Preferences'}
					</Button>
				</div>
			</div>
		</form>
	{/if}
</dialog>

<style>
	dialog:modal {
		overscroll-behavior: contain;
	}

	dialog::backdrop {
		background-color: rgb(0 0 0 / 0.6);
		backdrop-filter: blur(2px);
		overflow: hidden;
		overscroll-behavior: contain;
	}

	dialog[open] {
		animation: miru-sheet-up 230ms var(--ease-out-quart) backwards;
	}

	dialog[open]::backdrop {
		animation: miru-fade-in 180ms var(--ease-out-quart) backwards;
	}

	@media (min-width: 768px) {
		dialog[open] {
			animation: miru-dialog-in 210ms var(--ease-out-quart) backwards;
		}
	}

	:global(:root[data-motion='reduced']) dialog[open],
	:global(:root[data-motion='reduced']) dialog[open]::backdrop {
		animation: none;
	}

	@media (prefers-reduced-motion: reduce) {
		:global(:root:not([data-motion='full'])) dialog[open],
		:global(:root:not([data-motion='full'])) dialog[open]::backdrop {
			animation: none;
		}
	}
</style>
