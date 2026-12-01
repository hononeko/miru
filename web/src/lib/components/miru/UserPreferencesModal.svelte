<script lang="ts">
	import { tick, untrack } from 'svelte';
	import { goto } from '$app/navigation';
	import ChevronRight from '@lucide/svelte/icons/chevron-right';
	import Monitor from '@lucide/svelte/icons/monitor';
	import Moon from '@lucide/svelte/icons/moon';
	import Sparkles from '@lucide/svelte/icons/sparkles';
	import Sun from '@lucide/svelte/icons/sun';
	import LogOut from '@lucide/svelte/icons/log-out';
	import Upload from '@lucide/svelte/icons/upload';
	import Trash2 from '@lucide/svelte/icons/trash-2';
	import Camera from '@lucide/svelte/icons/camera';
	import X from '@lucide/svelte/icons/x';
	import { api, MiruApiError, unwrap, uploadBinaryAvatar, validateAvatarFile } from '$api/client';
	import Tag from '$components/ui/Tag.svelte';
	import Button from '$components/ui/Button.svelte';
	import SegmentedControl from '$components/ui/SegmentedControl.svelte';
	import ProxiedImage from './ProxiedImage.svelte';
	import SignOutConfirmation from './SignOutConfirmation.svelte';
	import { authStore } from '$stores/auth.svelte';
	import { preferencesStore } from '$stores/preferences.svelte';
	import { themeStore } from '$stores/theme.svelte';
	import { modalDialog } from '$lib/actions/modalDialog';
	import { sheetDrag } from '$lib/actions/sheetDrag';
	import { smoothResize } from '$lib/actions/smoothResize';
	import { applyMotionPreference } from '$lib/motion';
	import type {
		AnalyticsMetricPreference,
		DateFormatPreference,
		MotionPreference,
		PrincipalResponse,
		StatsRange,
		ThemePreference,
		TimeFormatPreference,
		UpdateUserPreferencesRequest
	} from '$api/types';
	import { cn, formatPreferencePreview, validatePassword } from '$lib/utils';

	const signOutTitleId = 'preferences-sign-out-title';
	const avatarPanelTitleId = 'preferences-avatar-panel-title';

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
	let savingAll = $state(false);
	let currentPassword = $state('');
	let newPassword = $state('');
	let confirmNewPassword = $state('');
	let passwordSubmitting = $state(false);
	let passwordError = $state<string | null>(null);
	let passwordSuccess = $state<string | null>(null);
	let profileDisplayName = $state('');
	let pendingClearDisplayName = $state(false);
	let pendingAvatarFile = $state<File | null>(null);
	let pendingAvatarPreviewUrl = $state<string | null>(null);
	let pendingRemoveAvatar = $state(false);
	let profileError = $state<string | null>(null);
	let avatarInputEl: HTMLInputElement | undefined = $state();
	let avatarPanelOpen = $state(false);
	let avatarPanelEl: HTMLDivElement | undefined = $state();
	let avatarDragOver = $state(false);
	let savedOnClose = false;
	let confirmingSignOut = $state(false);
	let signOutBarEl: HTMLDivElement | undefined = $state();

	const canEditProfile = $derived(authStore.authMode !== 'none' && authStore.authenticated);

	const principalDisplayLabel = $derived(
		authStore.principal?.displayName || authStore.principal?.username || 'Guest'
	);

	const canChangePassword = $derived(
		authStore.authMode !== 'none' &&
			authStore.authenticated &&
			authStore.principal?.authSource !== 'API_KEY' &&
			authStore.principal?.authProvider === 'LOCAL'
	);

	const showYearInReviewLink = $derived(
		!authStore.isUnlinkedUser && (authStore.authenticated || authStore.authMode === 'none')
	);

	const yearInReviewSubtitle = $derived(
		authStore.authMode === 'none' ||
			(authStore.isAdmin && (authStore.principal?.linkedMediaUserIds?.length ?? 0) === 0)
			? 'View server-wide annual playback highlights'
			: 'View your annual playback highlights'
	);

	const THEME_OPTIONS: { value: ThemePreference; label: string; icon: typeof Monitor }[] = [
		{ value: 'system', label: 'System', icon: Monitor },
		{ value: 'dark', label: 'Dark', icon: Moon },
		{ value: 'light', label: 'Light', icon: Sun }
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

	const RANGE_OPTIONS = (['7d', '30d', '90d'] as const satisfies readonly StatsRange[]).map((range) => ({ value: range, label: range }));

	const ANALYTICS_METRIC_OPTIONS: { value: AnalyticsMetricPreference; label: string }[] = [
		{ value: 'plays', label: 'Play count' },
		{ value: 'duration', label: 'Watch time' }
	];

	const MOTION_OPTIONS: { value: MotionPreference; label: string }[] = [
		{ value: 'system', label: 'System' },
		{ value: 'full', label: 'Full' },
		{ value: 'reduced', label: 'Reduced' }
	];

	/** The account's own display name, which the field edits; a name taken from a linked server is only its placeholder. */
	function ownDisplayName(principal: PrincipalResponse | null | undefined): string {
		return principal?.hasCustomDisplayName ? (principal.displayName ?? '') : '';
	}

	const savedOwnDisplayName = $derived(ownDisplayName(authStore.principal));
	const hasProfileChanges = $derived(
		canEditProfile &&
			(pendingClearDisplayName ||
				profileDisplayName.trim() !== savedOwnDisplayName.trim() ||
				pendingAvatarFile !== null ||
				pendingRemoveAvatar)
	);

	const showClearDisplayName = $derived(
		(Boolean(authStore.principal?.hasCustomDisplayName) && !pendingClearDisplayName) ||
			profileDisplayName.trim().length > 0
	);

	const showRemoveAvatar = $derived(
		pendingAvatarFile !== null ||
			(Boolean(authStore.principal?.hasCustomAvatar) && !pendingRemoveAvatar)
	);

	const hasUnsavedChanges = $derived(
		draft.theme !== preferencesStore.prefs.theme ||
			draft.timeFormat !== preferencesStore.prefs.timeFormat ||
			draft.dateFormat !== preferencesStore.prefs.dateFormat ||
			draft.defaultStatsRange !== preferencesStore.prefs.defaultStatsRange ||
			draft.relativeTimestamps !== preferencesStore.prefs.relativeTimestamps ||
			draft.analyticsMetric !== preferencesStore.prefs.analyticsMetric ||
			draft.motionPreference !== preferencesStore.prefs.motionPreference ||
			draft.smoothLiveProgress !== preferencesStore.prefs.smoothLiveProgress ||
			hasProfileChanges ||
			Boolean(currentPassword || newPassword || confirmNewPassword)
	);

	const previewText = $derived(formatPreferencePreview(draft, previewSampleMs));

	$effect(() => {
		const url = pendingAvatarPreviewUrl;
		return () => {
			if (url && typeof URL.revokeObjectURL === 'function') {
				URL.revokeObjectURL(url);
			}
		};
	});

	function resetStagedProfile() {
		pendingClearDisplayName = false;
		pendingAvatarFile = null;
		pendingAvatarPreviewUrl = null;
		pendingRemoveAvatar = false;
		profileError = null;
		avatarPanelOpen = false;
		avatarDragOver = false;
	}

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
		currentPassword = '';
		newPassword = '';
		confirmNewPassword = '';
		passwordError = null;
		passwordSuccess = null;
		resetStagedProfile();
		// Untracked: saving the profile updates the principal, which must not reset the open modal
		profileDisplayName = untrack(() => ownDisplayName(authStore.principal));
	}

	$effect(() => {
		if (!dialogEl) return;
		if (preferencesStore.modalOpen) {
			syncDraftFromStore();
			savedOnClose = false;
			if (!dialogEl.open) {
				dialogEl.showModal();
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
		currentPassword = '';
		newPassword = '';
		confirmNewPassword = '';
		passwordError = null;
		passwordSuccess = null;
		resetStagedProfile();
		confirmingSignOut = false;
		preferencesStore.closeModal();
	}

	function handleClearDisplayName() {
		profileDisplayName = '';
		pendingClearDisplayName = Boolean(authStore.principal?.hasCustomDisplayName);
		profileError = null;
	}

	function stageAvatarFile(file: File) {
		profileError = null;

		const validationMsg = validateAvatarFile(file);
		if (validationMsg) {
			profileError = validationMsg;
			return;
		}

		pendingAvatarFile = file;
		pendingRemoveAvatar = false;
		pendingAvatarPreviewUrl =
			typeof URL.createObjectURL === 'function' ? URL.createObjectURL(file) : null;
	}

	function handleAvatarFileSelected(e: Event) {
		const input = e.currentTarget as HTMLInputElement;
		const file = input.files?.[0];
		if (!file) return;
		stageAvatarFile(file);
		input.value = '';
	}

	function handleAvatarDragOver(e: DragEvent) {
		if (savingAll) return;
		e.preventDefault();
		avatarDragOver = true;
	}

	function handleAvatarDragLeave(e: DragEvent) {
		if (e.currentTarget instanceof HTMLElement && e.relatedTarget instanceof Node && e.currentTarget.contains(e.relatedTarget)) {
			return;
		}
		avatarDragOver = false;
	}

	function handleAvatarDrop(e: DragEvent) {
		e.preventDefault();
		avatarDragOver = false;
		if (savingAll) return;
		const file = e.dataTransfer?.files?.[0];
		if (!file) return;
		stageAvatarFile(file);
	}

	async function openAvatarPanel() {
		if (confirmingSignOut || savingAll) return;
		avatarPanelOpen = true;
		await tick();
		avatarPanelEl?.querySelector<HTMLElement>('[data-avatar-choose]')?.focus();
	}

	async function closeAvatarPanel(restoreFocus = false) {
		if (!avatarPanelOpen) return;
		avatarPanelOpen = false;
		avatarDragOver = false;
		profileError = null;
		if (restoreFocus) {
			await tick();
			dialogEl?.querySelector<HTMLElement>('[data-avatar-trigger]')?.focus();
		}
	}

	async function toggleAvatarPanel() {
		if (avatarPanelOpen) {
			await closeAvatarPanel(true);
		} else {
			await openAvatarPanel();
		}
	}

	function handleRemoveAvatar() {
		pendingAvatarFile = null;
		pendingAvatarPreviewUrl = null;
		pendingRemoveAvatar = Boolean(authStore.principal?.hasCustomAvatar);
		profileError = null;
	}

	function handleCancel() {
		savedOnClose = false;
		themeStore.set(preferencesStore.prefs.theme);
		applyMotionPreference(preferencesStore.prefs.motionPreference);
		resetStagedProfile();
		preferencesStore.closeModal();
	}

	function handleYearInReviewClick(e: MouseEvent) {
		if (confirmingSignOut) {
			e.preventDefault();
			return;
		}
		if (e.metaKey || e.ctrlKey || e.shiftKey || e.altKey || e.button !== 0) {
			return;
		}
		e.preventDefault();
		handleCancel();
		void goto('/wrapped');
	}

	async function handleSave(e: SubmitEvent) {
		e.preventDefault();
		if (confirmingSignOut || savingAll || preferencesStore.saving) return;
		saveError = null;
		profileError = null;
		savingAll = true;
		try {
			if (canEditProfile) {
				const trimmed = profileDisplayName.trim();
				const hadCustom = Boolean(authStore.principal?.hasCustomDisplayName);
				const currentSaved = ownDisplayName(authStore.principal).trim();

				if (pendingClearDisplayName || (hadCustom && !trimmed)) {
					const updated = unwrap(
						await api.PATCH('/api/v1/auth/me/profile', {
							body: { clearDisplayName: true }
						})
					);
					authStore.setPrincipal(updated);
					profileDisplayName = ownDisplayName(updated);
					pendingClearDisplayName = false;
				} else if (trimmed && trimmed !== currentSaved) {
					const updated = unwrap(
						await api.PATCH('/api/v1/auth/me/profile', {
							body: { displayName: trimmed }
						})
					);
					authStore.setPrincipal(updated);
					profileDisplayName = ownDisplayName(updated);
				}

				if (pendingAvatarFile) {
					const updated = await uploadBinaryAvatar<PrincipalResponse>(
						'/api/v1/auth/me/avatar',
						pendingAvatarFile
					);
					authStore.setPrincipal(updated);
					pendingAvatarFile = null;
					pendingAvatarPreviewUrl = null;
				} else if (pendingRemoveAvatar) {
					const updated = unwrap(await api.DELETE('/api/v1/auth/me/avatar'));
					authStore.setPrincipal(updated);
					pendingRemoveAvatar = false;
				}
			}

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
			savingAll = false;
		}
	}

	function handlePasswordKeydown(e: KeyboardEvent) {
		if (e.key !== 'Enter' || e.isComposing) return;
		e.preventDefault();
		if (!passwordSubmitting && !confirmingSignOut) {
			void handleChangePassword();
		}
	}

	async function handleChangePassword() {
		if (passwordSubmitting || confirmingSignOut) return;
		passwordError = null;
		passwordSuccess = null;
		if (!currentPassword) {
			passwordError = 'Current password is required.';
			return;
		}
		const validationMsg = validatePassword(newPassword);
		if (validationMsg) {
			passwordError = validationMsg;
			return;
		}
		if (newPassword !== confirmNewPassword) {
			passwordError = 'New passwords do not match.';
			return;
		}
		passwordSubmitting = true;
		try {
			const res = await api.POST('/api/v1/auth/me/password', {
				body: {
					currentPassword,
					newPassword
				}
			});
			if (res.error) {
				throw new MiruApiError(res.response.status, res.error);
			}
			currentPassword = '';
			newPassword = '';
			confirmNewPassword = '';
			passwordSuccess = 'Password updated. Other active sessions have been signed out.';
		} catch (err) {
			passwordError = err instanceof MiruApiError ? err.detail : 'Failed to update password';
		} finally {
			passwordSubmitting = false;
		}
	}

	// The confirmation renders inside the dialog: a popover would open below this dialog, which is in the top layer.
	async function askToSignOut() {
		avatarPanelOpen = false;
		avatarDragOver = false;
		confirmingSignOut = true;
		await tick();
		signOutBarEl?.querySelector('button')?.focus();
	}

	async function cancelSignOut() {
		if (!confirmingSignOut || authStore.loggingOut) return;
		confirmingSignOut = false;
		await tick();
		// Unless the click that dismissed it has moved the focus to another control
		if (!document.activeElement || document.activeElement === document.body || document.activeElement === dialogEl) {
			dialogEl?.querySelector<HTMLElement>('[data-sign-out]')?.focus();
		}
	}

	/** Escape and the Android back gesture dismiss an open inline bar first, keeping the dialog and its draft. */
	function handleDialogCancel(e: Event) {
		if (confirmingSignOut) {
			e.preventDefault();
			void cancelSignOut();
			return;
		}
		if (avatarPanelOpen) {
			e.preventDefault();
			void closeAvatarPanel(true);
		}
	}

	$effect(() => {
		const dialog = dialogEl;
		if (!dialog || !confirmingSignOut) return;
		const dismissOnOutsideClick = (e: MouseEvent) => {
			if (!(e.target instanceof Node && signOutBarEl?.contains(e.target))) void cancelSignOut();
		};
		dialog.addEventListener('click', dismissOnOutsideClick);
		return () => dialog.removeEventListener('click', dismissOnOutsideClick);
	});
</script>

<dialog
	bind:this={dialogEl}
	aria-labelledby="user-preferences-title"
	onclose={handleDialogClose}
	oncancel={handleDialogCancel}
	use:modalDialog={{ canDismiss: () => !confirmingSignOut && !avatarPanelOpen }}
	use:sheetDrag={{ onDismiss: handleCancel }}
	class="m-0 mt-auto w-full max-w-none rounded-t-2xl border-t border-border-strong bg-surface p-0 text-fg-primary shadow-2xl open:flex open:flex-col max-h-[90dvh] md:m-auto md:w-full md:max-w-lg md:rounded-2xl md:border"
>
	{#if preferencesStore.modalOpen}
	<div
		data-sheet-drag-handle
		class="flex shrink-0 cursor-grab touch-none justify-center pt-2.5 pb-1 active:cursor-grabbing md:hidden"
	>
		<div class="h-1 w-10 rounded-full bg-border-strong"></div>
	</div>

	<!-- Account Summary Header (outside the preferences form) -->
	<div class="flex items-start justify-between gap-3 border-b border-border px-5 py-4">
		<div class="flex min-w-0 items-center gap-3">
			{#if canEditProfile}
				<button
					type="button"
					data-avatar-trigger
					onclick={() => void toggleAvatarPanel()}
					title="Change avatar"
					aria-label="Change avatar"
					aria-expanded={avatarPanelOpen}
					aria-controls="preferences-avatar-panel"
					disabled={savingAll || confirmingSignOut}
					class={cn(
						'group relative flex h-11 w-11 shrink-0 cursor-pointer items-center justify-center rounded-full focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring disabled:cursor-not-allowed disabled:opacity-60',
						avatarPanelOpen && 'ring-2 ring-cyan/70 ring-offset-2 ring-offset-surface'
					)}
				>
					{#if pendingAvatarPreviewUrl}
						<img
							src={pendingAvatarPreviewUrl}
							alt={principalDisplayLabel}
							class="h-full w-full rounded-full border border-primary/70 bg-surface object-cover transition-opacity group-hover:opacity-90"
						/>
					{:else}
						<ProxiedImage
							src={pendingRemoveAvatar ? null : authStore.principal?.avatarUrl}
							alt={principalDisplayLabel}
							fallbackLabel={principalDisplayLabel}
							variant="avatar"
							class="h-full w-full text-sm transition-opacity group-hover:opacity-90"
						/>
					{/if}
					<span
						aria-hidden="true"
						class={cn(
							'absolute -right-0.5 -bottom-0.5 flex h-4.5 w-4.5 items-center justify-center rounded-full border bg-surface shadow-xs transition-colors',
							avatarPanelOpen
								? 'border-cyan/60 text-cyan-hi'
								: 'border-border-strong text-fg-secondary group-hover:border-cyan/60 group-hover:text-cyan-hi'
						)}
					>
						<Camera class="h-2.5 w-2.5" />
					</span>
				</button>
				<input
					bind:this={avatarInputEl}
					type="file"
					accept="image/png,image/jpeg,image/webp"
					aria-label="Upload Avatar"
					onchange={handleAvatarFileSelected}
					class="sr-only"
				/>
			{:else}
				<ProxiedImage
					src={authStore.principal?.avatarUrl}
					alt={principalDisplayLabel}
					fallbackLabel={principalDisplayLabel}
					variant="avatar"
					class="h-11 w-11 text-sm"
				/>
			{/if}
			<div class="min-w-0">
				<div class="flex flex-wrap items-center gap-2">
					<h2 id="user-preferences-title" class="truncate font-heading text-base font-semibold text-fg-primary">
						{principalDisplayLabel}
					</h2>
					{#if authStore.principal?.role === 'ADMIN'}
						<Tag tone="neutral">Admin</Tag>
					{/if}
					{#if authStore.principal?.authProvider === 'OIDC'}
						<Tag tone="neutral">SSO</Tag>
					{/if}
				</div>
				<p class="mt-0.5 truncate text-xs text-fg-secondary">
					{#if authStore.principal?.displayName && authStore.principal.displayName !== authStore.principal.username}
						@{authStore.principal.username}{#if authStore.principal.email} · {authStore.principal.email}{/if}
					{:else if authStore.principal?.email}
						{authStore.principal.email}
					{:else if authStore.authMode === 'none'}
						Local dev bypass session
					{:else}
						Preferences & display settings
					{/if}
				</p>
			</div>
		</div>
		{#if authStore.authMode !== 'none' && authStore.authenticated && !confirmingSignOut}
			<Button
				type="button"
				variant="destructive"
				size="sm"
				data-sign-out
				class="shrink-0"
				onclick={() => void askToSignOut()}
			>
				<LogOut class="h-3.5 w-3.5" />
				Sign Out
			</Button>
		{/if}
	</div>

	<div use:smoothResize={{ duration: 200 }} class="shrink-0">
		{#if confirmingSignOut}
			<div
				bind:this={signOutBarEl}
				role="group"
				aria-labelledby={signOutTitleId}
				aria-describedby={hasUnsavedChanges ? `${signOutTitleId}-description` : undefined}
				class="animate-fade-in border-b border-border bg-elevated/70 px-5 py-3.5"
			>
				<SignOutConfirmation
					titleId={signOutTitleId}
					description={hasUnsavedChanges ? 'Your unsaved changes will be lost.' : undefined}
					oncancel={() => void cancelSignOut()}
					onsignedout={handleCancel}
				/>
			</div>
		{/if}
	</div>

	{#if canEditProfile}
		{@const avatarPanelExpanded = !confirmingSignOut && avatarPanelOpen}
		{@const compactStagedVisible = !confirmingSignOut && !avatarPanelOpen && Boolean(pendingAvatarFile || pendingRemoveAvatar)}
		<div
			id="preferences-avatar-panel"
			class="miru-collapse shrink-0"
			data-open={avatarPanelExpanded ? 'true' : 'false'}
			aria-hidden={!avatarPanelExpanded}
			inert={!avatarPanelExpanded}
		>
			<div class="miru-collapse-inner">
				<div
					bind:this={avatarPanelEl}
					role={avatarPanelExpanded ? 'group' : undefined}
					aria-labelledby={avatarPanelExpanded ? avatarPanelTitleId : undefined}
					ondragover={handleAvatarDragOver}
					ondragleave={handleAvatarDragLeave}
					ondrop={handleAvatarDrop}
					class={cn(
						'flex flex-col gap-2.5 border-b px-5 py-3.5 transition-colors',
						avatarDragOver ? 'border-cyan/60 bg-cyan-soft/50' : 'border-border bg-elevated/70'
					)}
				>
					<div class="flex items-start justify-between gap-3">
						<div class="min-w-0">
							<p id={avatarPanelTitleId} class="font-heading text-xs font-semibold text-fg-primary">
								Profile Avatar
							</p>
							<p
								class={cn(
									'mt-0.5 text-xs',
									avatarPanelExpanded && pendingAvatarFile ? 'font-medium text-cyan-hi' : 'text-fg-secondary'
								)}
							>
								{#if avatarDragOver}
									Drop image to stage as your new avatar.
								{:else if avatarPanelExpanded && pendingAvatarFile}
									New avatar staged — click Save Preferences to apply.
								{:else if avatarPanelExpanded && pendingRemoveAvatar}
									Custom avatar will be removed when you save.
								{:else if authStore.principal?.hasCustomAvatar}
									Custom avatar · PNG, JPEG, or WebP · max 512 KiB.
								{:else}
									PNG, JPEG, or WebP · max 512 KiB.
								{/if}
							</p>
						</div>
						<button
							type="button"
							aria-label="Close avatar options"
							onclick={() => void closeAvatarPanel(true)}
							class="inline-flex h-7 w-7 shrink-0 cursor-pointer items-center justify-center rounded-lg text-fg-muted transition-colors hover:bg-surface hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
						>
							<X class="h-3.5 w-3.5" />
						</button>
					</div>

					{#if profileError}
						<div role="alert" class="rounded-lg border border-danger/50 bg-danger-soft px-3 py-2 text-xs text-danger">
							{profileError}
						</div>
					{/if}

					<div class="flex flex-wrap items-center gap-2">
						<Button
							type="button"
							variant="outline"
							size="sm"
							data-avatar-choose
							disabled={savingAll}
							onclick={() => avatarInputEl?.click()}
						>
							<Upload class="h-3.5 w-3.5" />
							Choose Image
						</Button>
						{#if showRemoveAvatar}
							<Button
								type="button"
								variant="ghost"
								size="sm"
								disabled={savingAll}
								onclick={handleRemoveAvatar}
							>
								<Trash2 class="h-3.5 w-3.5" />
								Remove Avatar
							</Button>
						{/if}
						<span class="ml-auto hidden text-xs text-fg-muted sm:inline">or drop an image here</span>
					</div>
				</div>
			</div>
		</div>

		<div
			class="miru-collapse shrink-0"
			data-open={compactStagedVisible ? 'true' : 'false'}
			aria-hidden={!compactStagedVisible}
			inert={!compactStagedVisible}
		>
			<div class="miru-collapse-inner">
				{#if pendingAvatarFile || pendingRemoveAvatar}
					<div class="flex items-center justify-between gap-2 border-b border-border bg-elevated/50 px-5 py-2">
						<p class={cn('text-xs', pendingAvatarFile ? 'font-medium text-cyan-hi' : 'text-fg-secondary')}>
							{#if pendingAvatarFile}
								New avatar staged — click Save Preferences to apply.
							{:else}
								Custom avatar will be removed when you save.
							{/if}
						</p>
						<Button type="button" variant="ghost" size="sm" onclick={() => void openAvatarPanel()}>
							Edit
						</Button>
					</div>
				{/if}
			</div>
		</div>
	{/if}

	<!-- Preferences form: flex-auto, not flex-1, because WebKit before 26.4 resolves a 0% basis to 0px in an
	auto-height dialog and collapses the modal -->
	<form onsubmit={handleSave} class="flex min-h-0 flex-auto flex-col">
		<div data-modal-body class="flex min-h-0 flex-col gap-4 overflow-y-auto overscroll-contain px-5 py-4">
			{#if saveError}
				<div role="alert" class="rounded-xl border border-danger/50 bg-danger-soft px-3.5 py-2.5 text-xs text-danger">
					{saveError}
				</div>
			{/if}

			{#if showYearInReviewLink}
				<a
					href="/wrapped"
					onclick={handleYearInReviewClick}
					class="group flex min-h-[52px] items-center justify-between gap-3 rounded-xl border border-border bg-canvas px-3.5 py-2.5 text-left transition-[background-color,border-color,transform] duration-150 ease-[var(--ease-out-quart)] hover:border-border-strong hover:bg-elevated active:scale-[0.99] focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:active:scale-100 [-webkit-tap-highlight-color:transparent]"
				>
					<span class="flex min-w-0 items-center gap-3">
						<span class="flex h-9 w-9 shrink-0 items-center justify-center rounded-lg bg-cyan-soft text-cyan-hi">
							<Sparkles aria-hidden="true" class="h-4 w-4" />
						</span>
						<span class="flex min-w-0 flex-col gap-0.5">
							<span class="font-heading text-sm font-semibold text-fg-primary">
								Year in Review
							</span>
							<span class="text-xs text-fg-secondary">
								{yearInReviewSubtitle}
							</span>
						</span>
					</span>
					<ChevronRight
						aria-hidden="true"
						class="h-4 w-4 shrink-0 text-fg-muted transition-[color,transform] duration-150 ease-[var(--ease-out-quart)] group-hover:translate-x-0.5 group-hover:text-fg-primary motion-reduce:transition-none motion-reduce:group-hover:translate-x-0"
					/>
				</a>
			{/if}

			{#if canEditProfile}
				<section aria-label="Profile" class="flex flex-col gap-3">
					<div class="flex items-center justify-between gap-2">
						<span class="font-heading text-xs font-semibold uppercase tracking-wider text-fg-secondary">
							Profile
						</span>
						{#if authStore.principal?.authProvider === 'OIDC'}
							<span class="text-xs text-fg-muted">Account profile</span>
						{/if}
					</div>

					<div class="flex flex-col gap-1.5">
						<label for="profile-display-name" class="text-xs font-medium text-fg-secondary">
							Display Name
						</label>
						<div class="flex flex-wrap items-center gap-2">
							<input
								id="profile-display-name"
								type="text"
								maxlength={100}
								placeholder={authStore.principal?.displayName || authStore.principal?.username || 'Display name'}
								bind:value={profileDisplayName}
								oninput={() => {
									if (profileDisplayName.trim().length > 0) {
										pendingClearDisplayName = false;
									}
								}}
								class="min-w-0 flex-1 rounded-lg border border-input-border bg-canvas px-3 py-1.5 text-xs text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
							/>
							{#if showClearDisplayName}
								<Button
									type="button"
									variant="ghost"
									size="sm"
									disabled={savingAll}
									onclick={handleClearDisplayName}
								>
									Clear
								</Button>
							{/if}
						</div>
						{#if pendingClearDisplayName}
							<p class="text-xs text-fg-muted">Custom name will be cleared when you save.</p>
						{:else if !authStore.principal?.hasCustomDisplayName && authStore.principal?.displayName && authStore.principal.displayName !== authStore.principal.username}
							<p class="text-xs text-fg-muted">Synced from your linked profile — type here to override.</p>
						{/if}
					</div>
				</section>
			{/if}

			<!-- Appearance -->
			<section aria-label="Appearance" class={cn('flex flex-col gap-2', canEditProfile && 'border-t border-border pt-4')}>
				<div class="flex items-center justify-between gap-2">
					<span class="font-heading text-xs font-semibold uppercase tracking-wider text-fg-secondary">
						Appearance
					</span>
					{#if draft.theme === 'system'}
						<span class="text-xs text-fg-muted">
							System ({themeStore.systemTheme})
						</span>
					{/if}
				</div>
				<SegmentedControl options={THEME_OPTIONS} value={draft.theme} onchange={selectTheme} label="Color theme" fullWidth />
			</section>

			<!-- Date & Time Format -->
			<section aria-label="Date & Time Format" class="flex flex-col gap-3 border-t border-border pt-4">
				<span class="font-heading text-xs font-semibold uppercase tracking-wider text-fg-secondary">
					Date & Time Format
				</span>

				<div class="grid grid-cols-1 gap-3 sm:grid-cols-2">
					<div class="flex flex-col gap-1.5">
						<span class="text-xs font-medium text-fg-secondary">Time Format</span>
						<SegmentedControl options={TIME_OPTIONS} value={draft.timeFormat} onchange={(next) => (draft.timeFormat = next)} label="Time format" fullWidth />
					</div>

					<label class="flex flex-col gap-1.5">
						<span class="text-xs font-medium text-fg-secondary">Date Layout</span>
						<select
							bind:value={draft.dateFormat}
							aria-label="Date layout"
							class="h-[38px] rounded-lg border border-border bg-surface px-3 text-xs font-medium text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
						>
							{#each DATE_OPTIONS as opt}
								<option value={opt.value}>{opt.label}</option>
							{/each}
						</select>
					</label>
				</div>

				<div class="flex items-center justify-between gap-3 py-0.5">
					<div class="min-w-0">
						<p id="relative-ts-label" class="text-xs font-semibold text-fg-primary">
							Relative Timestamps
						</p>
						<p class="text-xs text-fg-muted">
							Show "5m ago" alongside or instead of absolute timestamps
						</p>
					</div>
					<button
						type="button"
						role="switch"
						aria-checked={draft.relativeTimestamps}
						aria-labelledby="relative-ts-label"
						onclick={() => (draft.relativeTimestamps = !draft.relativeTimestamps)}
						class={cn(
							'relative inline-flex h-6 w-11 shrink-0 cursor-pointer items-center rounded-full border transition-colors',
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

				<div class="flex items-center justify-between gap-2 rounded-xl border border-border bg-elevated/70 px-3.5 py-2.5">
					<span class="text-xs font-medium text-fg-muted">Preview</span>
					<span class="font-mono text-xs font-semibold text-cyan-hi tabular-nums">
						{previewText}
					</span>
				</div>
			</section>

			<!-- Dashboard Defaults -->
			<section aria-label="Dashboard Defaults" class="flex flex-col gap-3 border-t border-border pt-4">
				<span class="font-heading text-xs font-semibold uppercase tracking-wider text-fg-secondary">
					Dashboard Defaults
				</span>

				<div class="flex flex-col gap-1.5">
					<span class="text-xs font-medium text-fg-secondary">Default Stats Range</span>
					<SegmentedControl options={RANGE_OPTIONS} value={draft.defaultStatsRange} onchange={(next) => (draft.defaultStatsRange = next)} label="Default stats range" mono fullWidth />
					<p class="text-xs text-fg-muted">
						Initial time window for Activity Overview charts.
					</p>
				</div>

				<div class="flex flex-col gap-1.5">
					<span class="text-xs font-medium text-fg-secondary">Rank stats by</span>
					<SegmentedControl options={ANALYTICS_METRIC_OPTIONS} value={draft.analyticsMetric} onchange={(next) => (draft.analyticsMetric = next)} label="Rank stats by" fullWidth />
					<p class="text-xs text-fg-muted">
						Orders Top Watched, heatmaps, breakdowns, and Year in Review highlights.
					</p>
				</div>
			</section>

			<!-- Motion -->
			<section aria-label="Motion" class="flex flex-col gap-3 border-t border-border pt-4">
				<span class="font-heading text-xs font-semibold uppercase tracking-wider text-fg-secondary">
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
						<p id="smooth-live-progress-label" class="text-xs font-semibold text-fg-primary">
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
						aria-labelledby="smooth-live-progress-label"
						onclick={() => (draft.smoothLiveProgress = !draft.smoothLiveProgress)}
						class={cn(
							'relative inline-flex h-6 w-11 shrink-0 cursor-pointer items-center rounded-full border transition-colors focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring',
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

			{#if canChangePassword}
				<section aria-label="Change Password" class="flex flex-col gap-3 border-t border-border pt-4">
					<div class="flex items-center justify-between gap-2">
						<span class="font-heading text-xs font-semibold uppercase tracking-wider text-fg-secondary">
							Change Password
						</span>
						<span class="text-xs text-fg-muted">Local account</span>
					</div>

					{#if passwordError}
						<div role="alert" class="rounded-xl border border-danger/50 bg-danger-soft px-3.5 py-2.5 text-xs text-danger">
							{passwordError}
						</div>
					{/if}
					{#if passwordSuccess}
						<div role="status" class="animate-fade-in rounded-xl border border-success/50 bg-success-soft px-3.5 py-2.5 text-xs text-success">
							{passwordSuccess}
						</div>
					{/if}

					<div class="flex flex-col gap-2.5">
						<label class="flex flex-col gap-1">
							<span class="text-xs font-medium text-fg-secondary">Current Password</span>
							<input
								type="password"
								autocomplete="current-password"
								bind:value={currentPassword}
								onkeydown={handlePasswordKeydown}
								class="rounded-lg border border-input-border bg-canvas px-3 py-2 font-mono text-xs text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
							/>
						</label>
						<div class="grid grid-cols-1 gap-2.5 sm:grid-cols-2">
							<label class="flex flex-col gap-1">
								<span class="text-xs font-medium text-fg-secondary">New Password</span>
								<input
									type="password"
									autocomplete="new-password"
									bind:value={newPassword}
									onkeydown={handlePasswordKeydown}
									class="rounded-lg border border-input-border bg-canvas px-3 py-2 font-mono text-xs text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
								/>
							</label>
							<label class="flex flex-col gap-1">
								<span class="text-xs font-medium text-fg-secondary">Confirm New Password</span>
								<input
									type="password"
									autocomplete="new-password"
									bind:value={confirmNewPassword}
									onkeydown={handlePasswordKeydown}
									class="rounded-lg border border-input-border bg-canvas px-3 py-2 font-mono text-xs text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
								/>
							</label>
						</div>
						<div class="flex flex-wrap items-center justify-between gap-2 pt-0.5">
							<span class="text-xs text-fg-muted">
								Min 12 chars with lowercase, uppercase, and digit
							</span>
							<Button
								type="button"
								variant="outline"
								size="sm"
								disabled={passwordSubmitting}
								onclick={handleChangePassword}
							>
								{passwordSubmitting ? 'Updating…' : 'Update Password'}
							</Button>
						</div>
					</div>
				</section>
			{/if}
		</div>

		<!-- Footer -->
		{#if !confirmingSignOut}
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
					<Button type="submit" variant="primary" size="sm" disabled={savingAll || preferencesStore.saving}>
						{savingAll || preferencesStore.saving ? 'Saving…' : 'Save Preferences'}
					</Button>
				</div>
			</div>
		{/if}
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
