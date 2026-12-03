<script lang="ts">
	import { tick } from 'svelte';
	import Camera from '@lucide/svelte/icons/camera';
	import Check from '@lucide/svelte/icons/check';
	import ChevronRight from '@lucide/svelte/icons/chevron-right';
	import Eye from '@lucide/svelte/icons/eye';
	import Link2 from '@lucide/svelte/icons/link-2';
	import LogOut from '@lucide/svelte/icons/log-out';
	import SlidersHorizontal from '@lucide/svelte/icons/sliders-horizontal';
	import Sparkles from '@lucide/svelte/icons/sparkles';
	import Trash2 from '@lucide/svelte/icons/trash-2';
	import Upload from '@lucide/svelte/icons/upload';
	import { api, MiruApiError, unwrap, uploadBinaryAvatar, validateAvatarFile } from '$api/client';
	import type {
		AccountResponse,
		AnalyticsMetricPreference,
		DateFormatPreference,
		PersonalHighlightsResponse,
		PrincipalResponse,
		StatsRange,
		TimeFormatPreference,
		UpdateUserPreferencesRequest,
		UserSummaryDto
	} from '$api/types';
	import Button, { buttonVariants } from '$components/ui/Button.svelte';
	import PageHeader from '$components/ui/PageHeader.svelte';
	import SegmentedControl from '$components/ui/SegmentedControl.svelte';
	import Select, { type SelectOption } from '$components/ui/Select.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import HighlightPatternCard, {
		type HighlightPatternCardMediaRef
	} from '$components/miru/HighlightPatternCard.svelte';
	import ManageAccountSheet from '$components/miru/ManageAccountSheet.svelte';
	import ProxiedImage from '$components/miru/ProxiedImage.svelte';
	import SignOutConfirmation from '$components/miru/SignOutConfirmation.svelte';
	import WrappedPatternIcon from '$components/miru/WrappedPatternIcon.svelte';
	import { accountLabel, isNoAuthAccount } from '$lib/accounts';
	import { smoothResize } from '$lib/actions/smoothResize';
	import {
		createMiruQuery,
		invalidateMiruQueries,
		queryKeys
	} from '$lib/query/createMiruQuery.svelte';
	import { ROUTE_CACHE_TTL_MS } from '$lib/routeCache';
	import { cn, formatPreferencePreview, validatePassword } from '$lib/utils';
	import {
		clearDismissedHighlightsWindowKey,
		formatPatternEyebrow,
		getPatternThemeAccent,
		getSupportedTimeZones,
		readDismissedHighlightsWindowKey,
		resolveBrowserTimeZone,
		resolveEffectiveTimeZone,
		resolvePersonalHighlightsScopeKey
	} from '$lib/wrappedHighlights';
	import { getWrappedSeasonYear, isWrappedSeason } from '$lib/wrappedSeason';
	import { authStore } from '$stores/auth.svelte';
	import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
	import { preferencesStore } from '$stores/preferences.svelte';
	import { serversStore } from '$stores/servers.svelte';
	import { themeStore } from '$stores/theme.svelte';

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

	const signOutTitleId = 'profile-sign-out-title';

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

	/** The account's own display name, which the field edits; a name taken from a linked server is only its placeholder. */
	function ownDisplayName(principal: PrincipalResponse | null | undefined): string {
		return principal?.hasCustomDisplayName ? (principal.displayName ?? '') : '';
	}

	function clonePrefs(): DisplayPreferencesDraft {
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

	const detectedBrowserTimeZone = resolveBrowserTimeZone();
	const autoTimeZoneLabel = detectedBrowserTimeZone
		? `Auto (Browser — ${detectedBrowserTimeZone})`
		: 'Auto (Browser)';

	// Identity & Account state
	let profileDisplayName = $state(ownDisplayName(authStore.principal));
	let displayNameDirty = $state(false);
	let savingDisplayName = $state(false);
	let displayNameError = $state<string | null>(null);
	let displayNameSuccess = $state<string | null>(null);

	const wrappedSeason = $derived(isWrappedSeason(new Date(), preferencesStore.prefs.timeZone));
	const wrappedSeasonYear = $derived(getWrappedSeasonYear(new Date(), preferencesStore.prefs.timeZone));
	const highlightsScopeKey = $derived(resolvePersonalHighlightsScopeKey(authStore));
	const effectiveTimeZone = $derived(resolveEffectiveTimeZone(preferencesStore.prefs.timeZone));

	const highlightsQuery = createMiruQuery<PersonalHighlightsResponse>(() => {
		const scopeKey = highlightsScopeKey;
		const tz = effectiveTimeZone;
		return {
			key: scopeKey ? queryKeys.personalHighlights(scopeKey, tz) : null,
			enabled: !authStore.loading && scopeKey !== null,
			staleTimeMs: ROUTE_CACHE_TTL_MS,
			clearOnError: true,
			fetcher: (signal) =>
				api
					.GET('/api/v1/stats/highlights/current', {
						params: {
							query: {
								...(tz ? { tz } : {})
							}
						},
						signal
					})
					.then(unwrap)
		};
	});

	const highlights = $derived(highlightsQuery.data);
	let dismissedWindowKey = $state<string | null>(readDismissedHighlightsWindowKey());
	let restoredHighlightsWindowKey = $state<string | null>(null);

	function openPatternMedia(
		mediaRef: HighlightPatternCardMediaRef,
		anchorEl?: HTMLElement | null
	) {
		const sid = mediaRef.serverId?.trim() || null;
		void mediaDetailsModal.open(mediaRef.ratingKey, {
			...(mediaRef.mediaType === 'show' ? { preferSeries: true } : {}),
			...(sid ? { serverId: sid } : {}),
			mediaAvailable: mediaRef.mediaAvailable,
			title: mediaRef.title,
			serverName: sid ? serversStore.byId(sid)?.name : null,
			anchorEl: anchorEl ?? null
		});
	}

	let avatarPanelOpen = $state(false);
	let avatarDragOver = $state(false);
	let avatarBusy = $state(false);
	let avatarError = $state<string | null>(null);
	let avatarSuccess = $state<string | null>(null);

	// Preferences state
	let draft = $state<DisplayPreferencesDraft>(clonePrefs());
	const timeZoneOptions = $derived(
		getSupportedTimeZones([detectedBrowserTimeZone, preferencesStore.prefs.timeZone, draft.timeZone])
	);
	const timeZoneSelectOptions = $derived<SelectOption<string>[]>([
		{ value: '', label: autoTimeZoneLabel },
		...timeZoneOptions.map((tz) => ({ value: tz, label: tz }))
	]);
	let dirtyPrefs = $state(false);
	let previewSampleMs = $state(Date.now());
	let savingPreferences = $state(false);
	let preferencesError = $state<string | null>(null);
	let preferencesSuccess = $state<string | null>(null);

	// Security & Session state
	let currentPassword = $state('');
	let newPassword = $state('');
	let confirmNewPassword = $state('');
	let passwordSubmitting = $state(false);
	let passwordError = $state<string | null>(null);
	let passwordSuccess = $state<string | null>(null);

	let confirmingSignOut = $state(false);
	let signOutBarEl: HTMLDivElement | undefined = $state();
	let signOutSectionEl: HTMLDivElement | undefined = $state();

	// Admin self-service media links sheet state
	let mediaLinksSheetOpen = $state(false);
	let mediaLinksLoading = $state(false);
	let mediaLinksError = $state<string | null>(null);
	let mediaLinksAccount = $state<AccountResponse | null>(null);
	let mediaLinksAccounts = $state<AccountResponse[]>([]);
	let mediaLinksUsers = $state<UserSummaryDto[]>([]);
	let mediaLinksEmailLinkingEnabled = $state(false);

	const showAccountSections = $derived(authStore.authenticated);

	const canChangePassword = $derived(
		showAccountSections &&
			authStore.localEnabled &&
			authStore.principal?.authSource !== 'API_KEY' &&
			authStore.principal?.authProvider === 'LOCAL'
	);

	const isSsoAccount = $derived(
		showAccountSections &&
			authStore.authMode !== 'none' &&
			authStore.principal?.authSource !== 'API_KEY' &&
			authStore.principal?.authProvider === 'OIDC'
	);

	const canSignOut = $derived(authStore.authMode !== 'none' && authStore.authenticated);

	const showSecuritySection = $derived(canChangePassword || isSsoAccount || canSignOut);

	const ssoProviderName = $derived(authStore.oidcDisplayName?.trim() || 'SSO');

	const showYearInReview = $derived(!authStore.isUnlinkedUser && authStore.authenticated);

	const yearInReviewSubtitle = $derived(
		authStore.isAdmin && (authStore.principal?.linkedMediaUserIds?.length ?? 0) === 0
			? 'View server-wide annual playback highlights'
			: 'View your annual playback highlights'
	);

	const effectiveYearInReviewSeason = $derived(
		highlights?.isYearInReviewSeason ?? wrappedSeason
	);

	const effectiveYearInReviewYear = $derived(
		highlights?.yearInReviewYear ?? wrappedSeasonYear
	);

	const yearInReviewHref = $derived(
		effectiveYearInReviewSeason ? `/wrapped?year=${effectiveYearInReviewYear}` : '/wrapped'
	);

	const displayedPatterns = $derived(
		effectiveYearInReviewSeason
			? (highlights?.patterns ?? []).slice(0, 2)
			: (highlights?.patterns ?? []).slice(0, 3)
	);

	const highlightsThemeAccent = $derived(
		highlights?.theme ? getPatternThemeAccent(highlights.theme) : null
	);

	const highlightsTitle = $derived(
		effectiveYearInReviewSeason
			? 'Year in Review'
			: highlights?.title?.trim() || 'Your Highlights'
	);

	const highlightsSubtitle = $derived(
		effectiveYearInReviewSeason
			? yearInReviewSubtitle
			: 'Personal playback highlights across your servers'
	);

	const showDashboardHighlightsControl = $derived(
		resolvePersonalHighlightsScopeKey(authStore) !== null
	);

	const effectiveHighlightsWindowKey = $derived(
		highlights ? highlights.windowKey?.trim() || highlights.window : null
	);

	const canRestoreDashboardHighlights = $derived(
		preferencesStore.prefs.showDashboardHighlights &&
			effectiveHighlightsWindowKey !== null &&
			dismissedWindowKey === effectiveHighlightsWindowKey
	);

	const showRestoredHighlightsConfirmation = $derived(
		preferencesStore.prefs.showDashboardHighlights &&
			effectiveHighlightsWindowKey !== null &&
			restoredHighlightsWindowKey === effectiveHighlightsWindowKey &&
			dismissedWindowKey !== effectiveHighlightsWindowKey
	);

	function handleRestoreDashboardHighlights() {
		clearDismissedHighlightsWindowKey();
		dismissedWindowKey = null;
		restoredHighlightsWindowKey = effectiveHighlightsWindowKey;
	}

	const principalDisplayLabel = $derived(
		authStore.principal ? accountLabel(authStore.principal) : 'Guest'
	);

	const isNoAuthPrincipal = $derived(isNoAuthAccount(authStore.principal));

	const savedOwnDisplayName = $derived(ownDisplayName(authStore.principal));

	const hasDisplayNameChange = $derived(profileDisplayName.trim() !== savedOwnDisplayName.trim());

	const hasPreferenceChanges = $derived(
		draft.timeFormat !== preferencesStore.prefs.timeFormat ||
			draft.dateFormat !== preferencesStore.prefs.dateFormat ||
			draft.defaultStatsRange !== preferencesStore.prefs.defaultStatsRange ||
			draft.relativeTimestamps !== preferencesStore.prefs.relativeTimestamps ||
			draft.analyticsMetric !== preferencesStore.prefs.analyticsMetric ||
			draft.showDashboardHighlights !== preferencesStore.prefs.showDashboardHighlights ||
			draft.timeZone !== (preferencesStore.prefs.timeZone ?? '')
	);

	const hasUnsavedChanges = $derived(
		hasPreferenceChanges ||
			(showAccountSections && hasDisplayNameChange) ||
			Boolean(currentPassword || newPassword || confirmNewPassword)
	);

	const previewText = $derived(formatPreferencePreview(draft, previewSampleMs));

	const appearanceMotionSummary = $derived.by(() => {
		const { theme, motionPreference, smoothLiveProgress } = preferencesStore.prefs;
		const themeLabel =
			theme === 'system'
				? `System (${themeStore.systemTheme})`
				: theme === 'dark'
					? 'Dark'
					: 'Light';
		const motionLabel =
			motionPreference === 'system'
				? 'System motion'
				: motionPreference === 'full'
					? 'Full motion'
					: 'Reduced motion';
		const parts = [themeLabel, motionLabel];
		if (smoothLiveProgress) {
			parts.push('Smooth progress');
		}
		return parts.join(' · ');
	});

	const pageSubtitle = $derived(
		authStore.authMode === 'none'
			? 'Manage your profile identity, media links, and display preferences.'
			: 'Manage your identity, display preferences, and account security.'
	);

	// Keep dismissedWindowKey synced and clear any stale restore confirmation when the active highlights window changes.
	let lastHighlightsWindowKey: string | null = null;
	$effect(() => {
		const currentKey = effectiveHighlightsWindowKey;
		if (currentKey !== lastHighlightsWindowKey) {
			lastHighlightsWindowKey = currentKey;
			dismissedWindowKey = readDismissedHighlightsWindowKey();
			if (restoredHighlightsWindowKey !== null && restoredHighlightsWindowKey !== currentKey) {
				restoredHighlightsWindowKey = null;
			}
		}
	});

	// Sync display name if principal loads or changes externally while user hasn't edited it.
	let lastPrincipalKey = '';
	$effect(() => {
		const p = authStore.principal;
		const key = `${p?.accountId ?? ''}:${p?.hasCustomDisplayName ? (p.displayName ?? '') : ''}`;
		if (key !== lastPrincipalKey) {
			lastPrincipalKey = key;
			if (!displayNameDirty) {
				profileDisplayName = ownDisplayName(p);
			}
		}
	});

	// Sync display preferences draft when preferencesStore loads or updates externally while clean.
	let lastPrefsKey = '';
	$effect(() => {
		const p = preferencesStore.prefs;
		const key = JSON.stringify([
			p.timeFormat,
			p.dateFormat,
			p.defaultStatsRange,
			p.relativeTimestamps,
			p.analyticsMetric,
			p.showDashboardHighlights,
			p.timeZone ?? ''
		]);
		if (key !== lastPrefsKey) {
			lastPrefsKey = key;
			if (!dirtyPrefs) {
				draft = clonePrefs();
			}
		}
	});

	function markPrefsDirty() {
		dirtyPrefs = true;
		preferencesError = null;
		preferencesSuccess = null;
	}

	function resetPreferencesDraft() {
		draft = clonePrefs();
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
				dismissedWindowKey = null;
				restoredHighlightsWindowKey = null;
			} else if (!saved.showDashboardHighlights) {
				restoredHighlightsWindowKey = null;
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

	async function uploadAvatarFile(file: File) {
		avatarError = null;
		avatarSuccess = null;
		const validationMsg = validateAvatarFile(file);
		if (validationMsg) {
			avatarError = validationMsg;
			return;
		}
		avatarBusy = true;
		try {
			const updated = await uploadBinaryAvatar<PrincipalResponse>('/api/v1/auth/me/avatar', file);
			void invalidateMiruQueries('users:', 'user:', 'history:users:');
			authStore.setPrincipal(updated);
			avatarSuccess = 'Avatar updated.';
			avatarPanelOpen = false;
		} catch (err) {
			avatarError =
				err instanceof MiruApiError
					? err.detail
					: err instanceof Error
						? err.message
						: 'Failed to upload avatar';
		} finally {
			avatarBusy = false;
		}
	}

	function handleAvatarFileSelected(e: Event) {
		const input = e.currentTarget as HTMLInputElement;
		const file = input.files?.[0];
		if (!file) return;
		input.value = '';
		void uploadAvatarFile(file);
	}

	function handleAvatarDragOver(e: DragEvent) {
		if (avatarBusy) return;
		e.preventDefault();
		avatarDragOver = true;
	}

	function handleAvatarDragLeave(e: DragEvent) {
		if (
			e.currentTarget instanceof HTMLElement &&
			e.relatedTarget instanceof Node &&
			e.currentTarget.contains(e.relatedTarget)
		) {
			return;
		}
		avatarDragOver = false;
	}

	function handleAvatarDrop(e: DragEvent) {
		e.preventDefault();
		avatarDragOver = false;
		if (avatarBusy) return;
		const file = e.dataTransfer?.files?.[0];
		if (!file) return;
		void uploadAvatarFile(file);
	}

	async function handleRemoveAvatar() {
		if (avatarBusy || !authStore.principal?.hasCustomAvatar) return;
		avatarError = null;
		avatarSuccess = null;
		avatarBusy = true;
		try {
			const updated = unwrap(await api.DELETE('/api/v1/auth/me/avatar'));
			void invalidateMiruQueries('users:', 'user:', 'history:users:');
			authStore.setPrincipal(updated);
			avatarSuccess = 'Custom avatar removed.';
			avatarPanelOpen = false;
		} catch (err) {
			avatarError =
				err instanceof MiruApiError
					? err.detail
					: err instanceof Error
						? err.message
						: 'Failed to remove avatar';
		} finally {
			avatarBusy = false;
		}
	}

	async function handleSaveDisplayName(e: SubmitEvent) {
		e.preventDefault();
		if (!showAccountSections || savingDisplayName) return;
		const trimmed = profileDisplayName.trim();
		const hadCustom = Boolean(authStore.principal?.hasCustomDisplayName);
		const currentSaved = savedOwnDisplayName.trim();

		if (trimmed === currentSaved) return;

		displayNameError = null;
		displayNameSuccess = null;
		savingDisplayName = true;
		try {
			if (!trimmed && hadCustom) {
				const updated = unwrap(
					await api.PATCH('/api/v1/auth/me/profile', {
						body: { clearDisplayName: true }
					})
				);
				void invalidateMiruQueries('users:', 'user:', 'history:users:');
				authStore.setPrincipal(updated);
				profileDisplayName = ownDisplayName(updated);
				displayNameDirty = false;
				displayNameSuccess = 'Custom display name cleared.';
			} else if (trimmed) {
				const updated = unwrap(
					await api.PATCH('/api/v1/auth/me/profile', {
						body: { displayName: trimmed }
					})
				);
				void invalidateMiruQueries('users:', 'user:', 'history:users:');
				authStore.setPrincipal(updated);
				profileDisplayName = ownDisplayName(updated);
				displayNameDirty = false;
				displayNameSuccess = 'Display name updated.';
			}
		} catch (err) {
			displayNameError =
				err instanceof MiruApiError
					? err.detail
					: err instanceof Error
						? err.message
						: 'Failed to update display name';
		} finally {
			savingDisplayName = false;
		}
	}

	async function handleClearDisplayName() {
		if (savingDisplayName) return;
		displayNameError = null;
		displayNameSuccess = null;

		if (!authStore.principal?.hasCustomDisplayName) {
			profileDisplayName = '';
			displayNameDirty = false;
			return;
		}

		savingDisplayName = true;
		try {
			const updated = unwrap(
				await api.PATCH('/api/v1/auth/me/profile', {
					body: { clearDisplayName: true }
				})
			);
			void invalidateMiruQueries('users:', 'user:', 'history:users:');
			authStore.setPrincipal(updated);
			profileDisplayName = ownDisplayName(updated);
			displayNameDirty = false;
			displayNameSuccess = 'Custom display name cleared.';
		} catch (err) {
			displayNameError =
				err instanceof MiruApiError
					? err.detail
					: err instanceof Error
						? err.message
						: 'Failed to clear display name';
		} finally {
			savingDisplayName = false;
		}
	}

	async function handleChangePassword(e: SubmitEvent) {
		e.preventDefault();
		if (passwordSubmitting) return;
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

	async function askToSignOut() {
		confirmingSignOut = true;
		await tick();
		signOutBarEl?.querySelector('button')?.focus();
	}

	async function cancelSignOut() {
		if (!confirmingSignOut || authStore.loggingOut) return;
		confirmingSignOut = false;
		await tick();
		signOutSectionEl?.querySelector<HTMLElement>('[data-sign-out]')?.focus();
	}

	function handleSignOutBarKeydown(e: KeyboardEvent) {
		if (e.key === 'Escape' && confirmingSignOut) {
			e.preventDefault();
			void cancelSignOut();
		}
	}

	async function openManageMediaLinks() {
		const principal = authStore.principal;
		if (!principal || !authStore.isAdmin || mediaLinksLoading) return;
		mediaLinksLoading = true;
		mediaLinksError = null;
		try {
			const [accRes, usersRes] = await Promise.all([
				api.GET('/api/v1/admin/accounts'),
				api.GET('/api/v1/users', { params: { query: { merged: false } } })
			]);
			const accData = unwrap(accRes);
			const usersData = unwrap(usersRes);
			const selfAccount = accData.accounts.find((a) => a.id === principal.accountId) ?? null;
			if (!selfAccount) {
				mediaLinksError = 'Unable to load your admin account details.';
				return;
			}
			mediaLinksAccounts = accData.accounts;
			mediaLinksEmailLinkingEnabled = accData.emailLinkingEnabled ?? false;
			mediaLinksUsers = usersData.users;
			mediaLinksAccount = selfAccount;
			mediaLinksSheetOpen = true;
		} catch (err) {
			mediaLinksError = err instanceof MiruApiError ? err.detail : 'Failed to load media server users';
		} finally {
			mediaLinksLoading = false;
		}
	}

	async function handleMediaLinksUpdated(updated: AccountResponse) {
		mediaLinksAccount = updated;
		mediaLinksAccounts = mediaLinksAccounts.map((a) => (a.id === updated.id ? updated : a));
		await authStore.refreshPrincipal();
		await invalidateMiruQueries('users:', 'user:', 'history:users:', 'wrapped:', 'highlights:');
	}
</script>

<svelte:head>
	<title>Profile · Miru</title>
</svelte:head>

<div class="flex flex-col gap-5">
	<PageHeader title="Profile" subtitle={pageSubtitle} />

	{#if showYearInReview}
		{#if displayedPatterns.length > 0}
			<section
				aria-labelledby="profile-highlights-heading"
				data-highlights-window={highlights?.window ?? 'evergreen'}
				use:smoothResize
				class="flex min-w-0 flex-col gap-3.5 rounded-xl border border-border bg-surface p-4 shadow-xs sm:p-5 dark:shadow-none"
			>
				<div class="flex flex-wrap items-center justify-between gap-x-3 gap-y-2.5">
					<div class="flex min-w-0 flex-1 basis-[200px] items-center gap-3.5">
						{#if effectiveYearInReviewSeason}
							<span
								class="miru-seasonal-shimmer flex h-10 w-10 shrink-0 items-center justify-center rounded-lg border border-cyan/25 bg-cyan-soft text-cyan-hi"
							>
								<Sparkles aria-hidden="true" class="miru-seasonal-sparkle h-4.5 w-4.5" />
							</span>
						{:else if highlights?.theme && highlightsThemeAccent}
							<span
								class={cn(
									'flex h-10 w-10 shrink-0 items-center justify-center rounded-lg',
									highlightsThemeAccent.iconWrapClass
								)}
							>
								<WrappedPatternIcon theme={highlights.theme} class="h-4.5 w-4.5" />
							</span>
						{:else}
							<span
								class="flex h-10 w-10 shrink-0 items-center justify-center rounded-lg bg-cyan-soft text-cyan-hi"
							>
								<Sparkles aria-hidden="true" class="h-4.5 w-4.5" />
							</span>
						{/if}
						<div class="flex min-w-0 flex-col gap-0.5">
							<h2
								id="profile-highlights-heading"
								class="flex flex-wrap items-center gap-2 font-heading text-sm font-semibold text-fg-primary"
							>
								<span>{highlightsTitle}</span>
								{#if effectiveYearInReviewSeason}
									<Tag tone="cyan" mono>{effectiveYearInReviewYear}</Tag>
								{/if}
							</h2>
							<p class="text-xs text-fg-secondary">
								{highlightsSubtitle}
							</p>
						</div>
					</div>
					<div class="flex min-w-0 flex-wrap items-center gap-1.5">
						{#if canRestoreDashboardHighlights}
							<button
								type="button"
								onclick={handleRestoreDashboardHighlights}
								class="inline-flex min-h-[36px] shrink-0 cursor-pointer items-center gap-1.5 rounded-lg border border-border bg-elevated px-2.5 py-1.5 font-heading text-xs font-semibold text-fg-secondary transition-[background-color,border-color,color,transform] duration-150 ease-[var(--ease-out-quart)] hover:border-border-strong hover:text-fg-primary active:scale-[0.98] focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:active:scale-100 [-webkit-tap-highlight-color:transparent]"
							>
								<Eye class="h-3.5 w-3.5 shrink-0" aria-hidden="true" />
								<span>Show on Live Activity</span>
							</button>
						{:else if showRestoredHighlightsConfirmation}
							<span
								role="status"
								class="animate-fade-in inline-flex min-h-[36px] shrink-0 items-center gap-1.5 rounded-lg border border-success/35 bg-success-soft px-2.5 py-1.5 font-heading text-xs font-semibold text-success"
							>
								<Check class="h-3.5 w-3.5 shrink-0" aria-hidden="true" />
								<span>Shown on Live Activity</span>
							</span>
						{/if}
						<a
							href={yearInReviewHref}
							class={cn(
								'inline-flex min-h-[36px] shrink-0 items-center gap-1 rounded-lg px-2.5 py-1.5 font-heading text-xs font-semibold transition-colors duration-150 ease-[var(--ease-out-quart)] focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none [-webkit-tap-highlight-color:transparent]',
								effectiveYearInReviewSeason
									? 'text-cyan-hi hover:bg-cyan-soft'
									: 'text-fg-secondary hover:bg-elevated hover:text-fg-primary'
							)}
						>
							<span>{effectiveYearInReviewSeason ? 'See all in Year in Review' : 'Past Years in Review'}</span>
							<span aria-hidden="true">→</span>
						</a>
					</div>
				</div>

				<div
					class={cn(
						'grid gap-2.5',
						displayedPatterns.length >= 3
							? 'grid-cols-1 sm:grid-cols-2 lg:grid-cols-3'
							: displayedPatterns.length === 2
								? 'grid-cols-1 sm:grid-cols-2'
								: 'grid-cols-1'
					)}
				>
					{#each displayedPatterns as pattern (pattern.id)}
						<HighlightPatternCard
							eyebrow={formatPatternEyebrow(pattern.eyebrow, pattern.kind)}
							headline={pattern.headline}
							subtitle={pattern.subtitle}
							metricLabel={pattern.metricLabel}
							kind={pattern.kind}
							theme={pattern.theme}
							mediaRef={pattern.mediaRef}
							surface="row"
							onselect={openPatternMedia}
						/>
					{/each}
				</div>
			</section>
		{:else}
			<a
				href={yearInReviewHref}
				class="group flex min-h-[60px] items-center justify-between gap-3 rounded-xl border border-border bg-surface p-4 text-left shadow-xs transition-[background-color,border-color,transform] duration-150 ease-[var(--ease-out-quart)] hover:-translate-y-px hover:border-border-strong active:scale-[0.99] focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:hover:translate-y-0 motion-reduce:active:scale-100 dark:shadow-none [-webkit-tap-highlight-color:transparent]"
			>
				<span class="flex min-w-0 items-center gap-3.5">
					<span
						class={cn(
							'flex h-10 w-10 shrink-0 items-center justify-center rounded-lg bg-cyan-soft text-cyan-hi',
							effectiveYearInReviewSeason && 'miru-seasonal-shimmer border border-cyan/25'
						)}
					>
						<Sparkles
							aria-hidden="true"
							class={cn('h-4.5 w-4.5', effectiveYearInReviewSeason && 'miru-seasonal-sparkle')}
						/>
					</span>
					<span class="flex min-w-0 flex-col gap-0.5">
						<span class="flex flex-wrap items-center gap-2 font-heading text-sm font-semibold text-fg-primary">
							<span>Year in Review</span>
							{#if effectiveYearInReviewSeason}
								<Tag tone="cyan" mono>{effectiveYearInReviewYear}</Tag>
							{/if}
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
	{/if}

	{#snippet displayAndAnalyticsSection()}
		<section
			aria-labelledby="profile-preferences-heading"
			class="flex min-w-0 flex-col gap-4 rounded-xl border border-border bg-surface p-4 shadow-xs sm:p-5 dark:shadow-none"
		>
			<div class="flex flex-col gap-1">
				<h2 id="profile-preferences-heading" class="font-heading text-base font-semibold text-fg-primary">
					Display & Analytics
				</h2>
				<p class="text-xs text-fg-secondary">
					Customize timestamp formatting and default dashboard views.
				</p>
			</div>

			<!-- 1-tap launcher for Quick Preferences (Appearance & Motion); kept outside the form so tapping never submits -->
			<button
				type="button"
				aria-haspopup="dialog"
				onclick={() => preferencesStore.openModal()}
				class="group flex min-h-[52px] w-full cursor-pointer items-center justify-between gap-3 rounded-lg bg-elevated px-3.5 py-2.5 text-left transition-colors duration-150 ease-[var(--ease-out-quart)] hover:bg-subtle/70 active:scale-[0.99] focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:active:scale-100 [-webkit-tap-highlight-color:transparent]"
			>
				<span class="flex min-w-0 items-center gap-3">
					<span
						class="flex h-9 w-9 shrink-0 items-center justify-center rounded-lg bg-surface text-fg-secondary transition-colors motion-reduce:transition-none group-hover:text-fg-primary"
					>
						<SlidersHorizontal aria-hidden="true" class="h-4 w-4" />
					</span>
					<span class="flex min-w-0 flex-col gap-0.5">
						<span class="font-heading text-xs font-semibold text-fg-primary">
							Appearance & Motion
						</span>
						<span class="truncate text-xs text-fg-secondary">
							{appearanceMotionSummary}
						</span>
					</span>
				</span>
				<ChevronRight
					aria-hidden="true"
					class="h-4 w-4 shrink-0 text-fg-muted transition-[color,transform] duration-150 ease-[var(--ease-out-quart)] group-hover:translate-x-0.5 group-hover:text-fg-primary motion-reduce:transition-none motion-reduce:group-hover:translate-x-0"
				/>
			</button>

			<form onsubmit={handleSavePreferences} class="flex flex-col gap-5">
				{#if preferencesError}
					<div role="alert" class="rounded-lg border border-danger/50 bg-danger-soft px-3.5 py-2.5 text-xs text-danger">
						{preferencesError}
					</div>
				{/if}
				{#if preferencesSuccess}
					<div role="status" class="animate-fade-in rounded-lg border border-success/50 bg-success-soft px-3.5 py-2.5 text-xs text-success">
						{preferencesSuccess}
					</div>
				{/if}

				<!-- Date & Time Format -->
				<div class="flex flex-col gap-3">
					<span class="font-heading text-xs font-semibold text-fg-primary">
						Date & Time Format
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
								fullWidth
							/>
						</div>

						<div class="flex flex-col gap-1.5">
							<label for="profile-date-format" class="text-xs font-medium text-fg-secondary">
								Date Layout
							</label>
							<Select
								id="profile-date-format"
								ariaLabel="Date layout"
								size="md"
								options={DATE_OPTIONS}
								value={draft.dateFormat ?? 'iso'}
								onchange={(next) => {
									draft.dateFormat = next;
									markPrefsDirty();
								}}
								class="h-[38px] text-xs"
							/>
						</div>
					</div>

					<div class="flex flex-col gap-1.5">
						<label for="profile-timezone" class="text-xs font-medium text-fg-secondary">
							Timezone
						</label>
						<Select
							id="profile-timezone"
							ariaLabel="Timezone"
							size="md"
							mono
							options={timeZoneSelectOptions}
							value={draft.timeZone}
							onchange={(next) => {
								draft.timeZone = next;
								markPrefsDirty();
							}}
							class="h-[38px] text-xs"
						/>
						<p class="text-xs text-fg-muted">
							Used for timestamps, analytics charts, scheduled task run times, and highlights; overrides browser detection when set.
						</p>
					</div>

					<div class="flex items-center justify-between gap-3 py-0.5">
						<div class="min-w-0">
							<p id="profile-relative-ts-label" class="text-xs font-semibold text-fg-primary">
								Relative Timestamps
							</p>
							<p id="profile-relative-ts-desc" class="text-xs text-fg-muted">
								Show "5m ago" alongside or instead of absolute timestamps.
							</p>
						</div>
						<button
							type="button"
							role="switch"
							aria-checked={draft.relativeTimestamps}
							aria-labelledby="profile-relative-ts-label"
							aria-describedby="profile-relative-ts-desc"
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

					<div class="flex items-center justify-between gap-2 rounded-lg bg-elevated px-3.5 py-2.5">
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
								mono
								fullWidth
							/>
							<p class="text-xs text-fg-muted">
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
								fullWidth
							/>
							<p class="text-xs text-fg-muted">
								Orders Top Watched, heatmaps, breakdowns, and highlights.
							</p>
						</div>
					</div>

					{#if showDashboardHighlightsControl}
						<div class="flex items-center justify-between gap-3 py-0.5">
							<div class="min-w-0">
								<p id="profile-dashboard-highlights-label" class="text-xs font-semibold text-fg-primary">
									Show highlights on Live Activity
								</p>
								<p id="profile-dashboard-highlights-desc" class="text-xs text-fg-muted">
									Display timely personal highlights below Recently Watched on Live Activity.
								</p>
							</div>
							<button
								type="button"
								role="switch"
								aria-checked={draft.showDashboardHighlights}
								aria-labelledby="profile-dashboard-highlights-label"
								aria-describedby="profile-dashboard-highlights-desc"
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

				<div class="flex flex-wrap items-center justify-between gap-2 border-t border-border pt-4">
					{#if hasPreferenceChanges}
						<span class="text-xs text-fg-muted">Unsaved changes</span>
					{:else}
						<span></span>
					{/if}
					<div class="flex items-center gap-2">
						{#if hasPreferenceChanges}
							<Button type="button" variant="ghost" size="sm" onclick={resetPreferencesDraft}>
								Reset
							</Button>
						{/if}
						<Button type="submit" variant="primary" size="md" disabled={savingPreferences || preferencesStore.saving}>
							{savingPreferences || preferencesStore.saving ? 'Saving…' : 'Save Preferences'}
						</Button>
					</div>
				</div>
			</form>
		</section>
	{/snippet}

	{#if showAccountSections}
		<div class="grid grid-cols-1 items-start gap-5 xl:grid-cols-2">
			<div class="flex min-w-0 flex-col gap-5">
				{#if authStore.principal}
					<section
						aria-labelledby="profile-identity-heading"
						class="flex min-w-0 flex-col gap-4 rounded-xl border border-border bg-surface p-4 shadow-xs sm:p-5 dark:shadow-none"
					>
						<h2 id="profile-identity-heading" class="font-heading text-base font-semibold text-fg-primary">
							Identity & Account
						</h2>

						<!-- Calm resting identity row; tapping the avatar reveals the upload dropzone -->
						<div class="flex min-w-0 items-center gap-3.5">
							<button
								type="button"
								aria-label="Change profile picture"
								aria-expanded={avatarPanelOpen}
								onclick={() => {
									avatarPanelOpen = !avatarPanelOpen;
									avatarError = null;
								}}
								class="group relative shrink-0 cursor-pointer rounded-full focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
							>
								<ProxiedImage
									src={authStore.principal.avatarUrl}
									alt={principalDisplayLabel}
									fallbackLabel={principalDisplayLabel}
									variant="avatar"
									class="h-14 w-14 text-base"
								/>
								<span
									aria-hidden="true"
									class="absolute -right-0.5 -bottom-0.5 inline-flex h-6 w-6 items-center justify-center rounded-full border border-border-strong bg-surface text-fg-secondary shadow-xs transition-colors motion-reduce:transition-none group-hover:text-fg-primary dark:shadow-none"
								>
									<Camera class="h-3 w-3" />
								</span>
							</button>

							<div class="flex min-w-0 flex-1 flex-col gap-1">
								<p class="truncate font-heading text-sm font-semibold text-fg-primary">
									{principalDisplayLabel}
								</p>
								<div class="flex min-w-0 flex-wrap items-center gap-x-2 gap-y-1 text-xs text-fg-secondary">
									{#if authStore.principal.role === 'ADMIN'}
										<Tag tone="primary">Admin</Tag>
									{/if}
									<span class="min-w-0 truncate">
										{#if isNoAuthPrincipal}
											No-auth admin
										{:else}
											{[
												`@${authStore.principal.username}`,
												authStore.principal.authProvider === 'OIDC' ? 'SSO' : 'Local',
												authStore.principal.email
											]
												.filter(Boolean)
												.join(' · ')}
										{/if}
									</span>
								</div>
							</div>
						</div>

						<!-- Expandable Avatar Dropzone -->
						<div use:smoothResize={{ duration: 200 }}>
							{#if avatarPanelOpen}
								<div
									role="group"
									aria-label="Profile Avatar"
									ondragover={handleAvatarDragOver}
									ondragleave={handleAvatarDragLeave}
									ondrop={handleAvatarDrop}
									class={cn(
										'flex flex-col items-center gap-2.5 rounded-xl border border-dashed px-4 py-5 text-center transition-colors motion-reduce:transition-none',
										avatarDragOver
											? 'border-cyan bg-cyan-soft/40'
											: 'border-border-strong bg-canvas'
									)}
								>
									<Upload class="h-5 w-5 text-fg-muted" aria-hidden="true" />
									<div class="flex flex-wrap items-center justify-center gap-2">
										<label
											class={cn(
												buttonVariants({ variant: 'outline', size: 'sm' }),
												'focus-within:outline-2 focus-within:outline-offset-2 focus-within:outline-focus-ring',
												avatarBusy && 'pointer-events-none opacity-50'
											)}
										>
											<input
												type="file"
												accept="image/png,image/jpeg,image/webp"
												aria-label="Upload Avatar"
												disabled={avatarBusy}
												onchange={handleAvatarFileSelected}
												class="sr-only"
											/>
											{avatarBusy ? 'Uploading…' : 'Choose image'}
										</label>
										<span class="text-xs text-fg-secondary">or drag and drop here</span>
									</div>
									<p class="text-xs text-fg-muted">
										{#if avatarDragOver}
											Drop image to upload as your new avatar.
										{:else}
											PNG, JPEG, or WebP · up to 512 KiB
										{/if}
									</p>
									<div class="flex flex-wrap items-center justify-center gap-2 pt-0.5">
										{#if authStore.principal.hasCustomAvatar}
											<Button
												type="button"
												variant="ghost"
												size="sm"
												disabled={avatarBusy}
												onclick={() => void handleRemoveAvatar()}
											>
												<Trash2 class="h-3.5 w-3.5" aria-hidden="true" />
												Remove photo
											</Button>
										{/if}
										<Button
											type="button"
											variant="ghost"
											size="sm"
											disabled={avatarBusy}
											onclick={() => (avatarPanelOpen = false)}
										>
											Done
										</Button>
									</div>
								</div>
							{/if}
						</div>

						{#if avatarError}
							<div role="alert" class="rounded-lg border border-danger/50 bg-danger-soft px-3.5 py-2.5 text-xs text-danger">
								{avatarError}
							</div>
						{/if}
						{#if avatarSuccess}
							<div role="status" class="animate-fade-in rounded-lg border border-success/50 bg-success-soft px-3.5 py-2.5 text-xs text-success">
								{avatarSuccess}
							</div>
						{/if}

						<!-- Display Name Form -->
						<form onsubmit={handleSaveDisplayName} class="flex flex-col gap-2.5 border-t border-border pt-4">
							<label for="profile-display-name" class="font-heading text-xs font-semibold text-fg-primary">
								Display name
							</label>
							<div class="flex flex-wrap items-center gap-2">
								<input
									id="profile-display-name"
									type="text"
									maxlength={100}
									placeholder={authStore.principal.displayName || (isNoAuthPrincipal ? 'Admin' : authStore.principal.username) || 'Display name'}
									bind:value={profileDisplayName}
									oninput={() => {
										displayNameDirty = true;
										displayNameError = null;
										displayNameSuccess = null;
									}}
									class="min-w-0 flex-1 rounded-lg border border-input-border bg-canvas px-3 py-2 text-sm text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
								/>
								<Button
									type="submit"
									variant="outline"
									size="md"
									disabled={savingDisplayName || !hasDisplayNameChange}
								>
									{savingDisplayName ? 'Saving…' : 'Save'}
								</Button>
								{#if authStore.principal.hasCustomDisplayName}
									<Button
										type="button"
										variant="ghost"
										size="md"
										disabled={savingDisplayName}
										onclick={() => void handleClearDisplayName()}
									>
										Use server name
									</Button>
								{/if}
							</div>
							{#if authStore.principal.hasCustomDisplayName}
								<p class="text-xs text-fg-muted">
									Shown across Miru instead of your media server name.
								</p>
							{:else if authStore.principal.displayName && authStore.principal.displayName !== authStore.principal.username}
								<p class="text-xs text-fg-muted">
									Using your media server name. Enter a name to override.
								</p>
							{/if}
							{#if displayNameError}
								<div role="alert" class="rounded-lg border border-danger/50 bg-danger-soft px-3.5 py-2.5 text-xs text-danger">
									{displayNameError}
								</div>
							{/if}
							{#if displayNameSuccess}
								<div role="status" class="animate-fade-in rounded-lg border border-success/50 bg-success-soft px-3.5 py-2.5 text-xs text-success">
									{displayNameSuccess}
								</div>
							{/if}
						</form>

						{#if authStore.isAdmin}
							{@const linkedCount = authStore.principal.linkedMediaUserIds?.length ?? 0}
							<div class="flex flex-col gap-2 border-t border-border pt-4">
								<div class="flex flex-wrap items-center justify-between gap-2">
									<div class="min-w-0">
										<p class="font-heading text-xs font-semibold text-fg-primary">
											Media Server Links
										</p>
										<p class="text-xs text-fg-muted">
											{#if linkedCount > 0}
												Linked to {linkedCount} {linkedCount === 1 ? 'media server profile' : 'media server profiles'} for Personal Highlights and My Review.
											{:else}
												Link your media server profile to unlock Personal Highlights and My Review.
											{/if}
										</p>
									</div>
									<Button
										type="button"
										variant="outline"
										size="sm"
										disabled={mediaLinksLoading}
										onclick={() => void openManageMediaLinks()}
									>
										<Link2 class="h-3.5 w-3.5" />
										{mediaLinksLoading ? 'Loading…' : 'Manage Media Links'}
									</Button>
								</div>
								{#if mediaLinksError}
									<div role="alert" class="rounded-lg border border-danger/50 bg-danger-soft px-3.5 py-2.5 text-xs text-danger">
										{mediaLinksError}
									</div>
								{/if}
							</div>
						{/if}
					</section>
				{/if}

				{#if showSecuritySection}
				<section
					aria-labelledby="profile-security-heading"
					class="flex min-w-0 flex-col gap-4 rounded-xl border border-border bg-surface p-4 shadow-xs sm:p-5 dark:shadow-none"
				>
					<div class="flex flex-col gap-1">
						<h2 id="profile-security-heading" class="font-heading text-base font-semibold text-fg-primary">
							Security & Session
						</h2>
						<p class="text-xs text-fg-secondary">
							Manage your sign-in credentials and active session.
						</p>
					</div>

					{#if canChangePassword}
						<form onsubmit={handleChangePassword} aria-label="Change Password" class="flex flex-col gap-3">
							<div class="flex items-center justify-between gap-2">
								<span class="font-heading text-xs font-semibold text-fg-primary">
									Change Password
								</span>
								<span class="text-xs text-fg-muted">Local account</span>
							</div>

							{#if passwordError}
								<div role="alert" class="rounded-lg border border-danger/50 bg-danger-soft px-3.5 py-2.5 text-xs text-danger">
									{passwordError}
								</div>
							{/if}
							{#if passwordSuccess}
								<div role="status" class="animate-fade-in rounded-lg border border-success/50 bg-success-soft px-3.5 py-2.5 text-xs text-success">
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
										class="rounded-lg border border-input-border bg-canvas px-3 py-2 font-mono text-sm text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
									/>
								</label>
								<div class="grid grid-cols-1 gap-2.5 sm:grid-cols-2">
									<label class="flex flex-col gap-1">
										<span class="text-xs font-medium text-fg-secondary">New Password</span>
										<input
											type="password"
											autocomplete="new-password"
											bind:value={newPassword}
											class="rounded-lg border border-input-border bg-canvas px-3 py-2 font-mono text-sm text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
										/>
									</label>
									<label class="flex flex-col gap-1">
										<span class="text-xs font-medium text-fg-secondary">Confirm New Password</span>
										<input
											type="password"
											autocomplete="new-password"
											bind:value={confirmNewPassword}
											class="rounded-lg border border-input-border bg-canvas px-3 py-2 font-mono text-sm text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
										/>
									</label>
								</div>
								<div class="flex flex-wrap items-center justify-between gap-2 pt-0.5">
									<span class="text-xs text-fg-muted">
										At least 12 characters with 1 lowercase, 1 uppercase, and 1 digit.
									</span>
									<Button type="submit" variant="outline" size="sm" disabled={passwordSubmitting}>
										{passwordSubmitting ? 'Updating…' : 'Update Password'}
									</Button>
								</div>
							</div>
						</form>
					{:else if isSsoAccount}
						<div class="flex flex-col gap-2">
							<div class="flex items-center justify-between gap-2">
								<span class="font-heading text-xs font-semibold text-fg-primary">
									Change Password
								</span>
								<span class="text-xs text-fg-muted">{ssoProviderName} account</span>
							</div>
							<p class="rounded-lg bg-elevated px-3.5 py-2.5 text-xs text-fg-secondary">
								Password changes are unavailable for {ssoProviderName} accounts; credentials are managed by {ssoProviderName === 'SSO'
									? 'your SSO provider'
									: ssoProviderName}.
							</p>
						</div>
					{/if}

					{#if canSignOut}
					<div
						bind:this={signOutSectionEl}
						class={cn('flex flex-col gap-3', (canChangePassword || isSsoAccount) && 'border-t border-border pt-4')}
					>
						<div class="flex flex-wrap items-center justify-between gap-3">
							<div class="min-w-0">
								<p class="font-heading text-xs font-semibold text-fg-primary">Sign Out</p>
								<p class="text-xs text-fg-muted">End your current Miru session on this browser.</p>
							</div>
							{#if !confirmingSignOut}
								<Button
									type="button"
									variant="destructive"
									size="sm"
									data-sign-out
									onclick={() => void askToSignOut()}
								>
									<LogOut class="h-3.5 w-3.5" />
									Sign Out
								</Button>
							{/if}
						</div>

						<div use:smoothResize={{ duration: 200 }}>
							{#if confirmingSignOut}
								<!-- svelte-ignore a11y_no_noninteractive_element_interactions -->
								<div
									bind:this={signOutBarEl}
									role="group"
									aria-labelledby={signOutTitleId}
									aria-describedby={hasUnsavedChanges ? `${signOutTitleId}-description` : undefined}
									onkeydown={handleSignOutBarKeydown}
									class="animate-fade-in rounded-lg bg-elevated p-3.5"
								>
									<SignOutConfirmation
										titleId={signOutTitleId}
										description={hasUnsavedChanges ? 'Your unsaved changes will be lost.' : undefined}
										oncancel={() => void cancelSignOut()}
										onsignedout={() => {
											confirmingSignOut = false;
										}}
									/>
								</div>
							{/if}
						</div>
					</div>
					{/if}
				</section>
				{/if}
			</div>

			{@render displayAndAnalyticsSection()}
		</div>
	{:else}
		{@render displayAndAnalyticsSection()}
	{/if}
</div>

{#if authStore.isAdmin}
	<ManageAccountSheet
		bind:open={mediaLinksSheetOpen}
		account={mediaLinksAccount}
		accounts={mediaLinksAccounts}
		mediaUsers={mediaLinksUsers}
		emailLinkingEnabled={mediaLinksEmailLinkingEnabled}
		initialTab="links"
		onupdated={handleMediaLinksUpdated}
	/>
{/if}
