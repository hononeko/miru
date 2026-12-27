<script lang="ts">
	import '../app.css';
	import type { Snippet } from 'svelte';
	import { onMount, untrack } from 'svelte';
	import { page } from '$app/state';
	import { goto } from '$app/navigation';
	import type { UserNotificationEventDto } from '$api/types';
	import AppShell from '$components/layout/AppShell.svelte';
	import MiruLogo from '$components/layout/MiruLogo.svelte';
	import PageScrollbar from '$components/ui/PageScrollbar.svelte';
	import { consumePendingAuthRedirect, validateAuthRedirect } from '$lib/authRedirect';
	import { streamKey } from '$lib/format/streams';
	import { browserNotificationsStore } from '$lib/notifications/browserNotifications.svelte';
	import { invalidateMiruQueries, queryKeys } from '$lib/query/createMiruQuery.svelte';
	import { authStore } from '$stores/auth.svelte';
	import { capabilitiesStore } from '$stores/capabilities.svelte';
	import { preferencesStore } from '$stores/preferences.svelte';
	import { serversStore } from '$stores/servers.svelte';
	import { resetSessionStores } from '$stores/sessionReset';
	import { streamsStore } from '$stores/streams.svelte';
	import { terminationsStore } from '$stores/terminations.svelte';
	import { toastsStore } from '$stores/toasts.svelte';

	type Props = {
		children?: Snippet;
	};

	let { children }: Props = $props();

	const isAuthPage = $derived(page.url.pathname === '/login' || page.url.pathname === '/setup');
	const isAdminOnlyRoute = $derived.by(() => {
		const pathname = page.url.pathname;
		return (
			pathname === '/admin' ||
			pathname.startsWith('/admin/') ||
			pathname === '/users' ||
			pathname.startsWith('/users/')
		);
	});

	function invalidateForServerNotification(dto: UserNotificationEventDto): void {
		switch (dto.kind) {
			case 'library_sync_completed':
				void invalidateMiruQueries('libraries:');
				return;
			case 'backup_created':
			case 'backup_verified':
			case 'backup_s3_uploaded':
				void invalidateMiruQueries(queryKeys.adminBackups());
				return;
			case 'scheduled_job_completed':
			case 'scheduled_job_failed':
				void invalidateMiruQueries(queryKeys.adminJobs());
				if (dto.dedupeKey?.startsWith('admin:job:database_backup:')) {
					void invalidateMiruQueries(queryKeys.adminBackups());
				} else if (dto.dedupeKey?.startsWith('admin:job:release_update_check:')) {
					void invalidateMiruQueries(queryKeys.adminSystemUpdate());
				}
				return;
			case 'import_completed':
			case 'reconcile_apply_completed':
				void invalidateMiruQueries(
					'history:',
					'stats:',
					'live:recent:',
					'libraries:',
					'users:'
				);
				return;
			default:
				return;
		}
	}

	onMount(() => {
		toastsStore.setServerNotificationInvalidator(invalidateForServerNotification);
		const stopServerStatus = streamsStore.onServerStatus((payload) => {
			if (!authStore.isUnlinkedUser) {
				serversStore.applyServers(payload.servers);
			}
		});
		const stopUserNotifications = streamsStore.onUserNotification((payload) => {
			toastsStore.ingestServerNotification(payload);
		});
		browserNotificationsStore.setNavigateHandler((href) => {
			void goto(href);
		});
		const onSwMessage = (event: MessageEvent) => {
			const data = event.data as { type?: unknown; href?: unknown } | null;
			if (
				data?.type === 'miru:navigate' &&
				typeof data.href === 'string' &&
				data.href.startsWith('/') &&
				!data.href.startsWith('//') &&
				!data.href.startsWith('/\\') &&
				!/[\s\u0000-\u001f\u007f\\]/.test(data.href)
			) {
				void goto(data.href);
			}
		};
		if (typeof navigator !== 'undefined' && 'serviceWorker' in navigator) {
			navigator.serviceWorker.addEventListener('message', onSwMessage);
		}
		void authStore.init();
		return () => {
			toastsStore.setServerNotificationInvalidator(null);
			stopServerStatus();
			stopUserNotifications();
			browserNotificationsStore.setNavigateHandler(null);
			if (typeof navigator !== 'undefined' && 'serviceWorker' in navigator) {
				navigator.serviceWorker.removeEventListener('message', onSwMessage);
			}
			streamsStore.disconnect();
			serversStore.stopPolling();
		};
	});

	$effect(() => {
		if (authStore.loading) return;

		const pathname = page.url.pathname;

		if (authStore.setupRequired && authStore.localEnabled) {
			resetSessionStores();
			if (pathname !== '/setup') {
				void goto('/setup');
			}
			return;
		}

		if (!authStore.authenticated) {
			resetSessionStores();
			if (pathname !== '/login') {
				const target = validateAuthRedirect(`${pathname}${page.url.search}`);
				const loginHref =
					target && target !== '/' ? `/login?next=${encodeURIComponent(target)}` : '/login';
				void goto(loginHref);
			}
			return;
		}

		const accountKey = authStore.principal?.accountId ?? 'default';
		untrack(() => {
			toastsStore.bindAccount(accountKey);
			streamsStore.bindAccount(accountKey);
		});
		if (preferencesStore.loadedAccountId !== accountKey) {
			void preferencesStore.loadForAccount(accountKey);
		}
		if (!capabilitiesStore.loaded) {
			void capabilitiesStore.refresh();
		}
		if (!authStore.isUnlinkedUser) {
			if (!serversStore.loaded) void serversStore.refresh();
			serversStore.startPolling(undefined, () => !streamsStore.isLive);
		}

		if (pathname === '/login' || pathname === '/setup') {
			const pending = consumePendingAuthRedirect();
			const nextTarget = validateAuthRedirect(page.url.searchParams.get('next'));
			void goto(nextTarget ?? pending ?? '/');
			return;
		}

		if (pathname === '/') {
			const pending = consumePendingAuthRedirect();
			if (pending && pending !== '/') {
				void goto(pending, { replaceState: true });
				return;
			}
		}

		if (isAdminOnlyRoute && !authStore.isAdmin) {
			void goto('/');
			return;
		}

		streamsStore.connect();
	});

	// Keep session-scoped termination notices synchronized with live streams across every route
	// so pending stops clear immediately even when navigated away from `/`.
	$effect(() => {
		if (terminationsStore.items.length === 0 || streamsStore.lastUpdatedAtMs === null) return;
		const activeKeys = new Set(streamsStore.streams.map((s) => streamKey(s)));
		terminationsStore.sync(activeKeys);
	});
</script>

<svelte:head>
	<title>Miru — Media Server Activity</title>
</svelte:head>

{#if authStore.loading}
	<div class="animate-fade-in flex min-h-dvh flex-col items-center justify-center gap-3 bg-canvas text-fg-secondary">
		<MiruLogo size={44} class="animate-logo-breathe" />
		<p class="font-mono text-xs text-fg-muted">Connecting to Miru…</p>
	</div>
{:else if isAuthPage}
	{@render children?.()}
{:else}
	<AppShell>
		{#if isAdminOnlyRoute && !authStore.isAdmin}
			<div class="rounded-xl border border-border bg-surface p-10 text-center font-mono text-xs text-fg-muted">
				Redirecting…
			</div>
		{:else}
			{@render children?.()}
		{/if}
	</AppShell>
{/if}

<PageScrollbar />
