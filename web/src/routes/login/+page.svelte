<script lang="ts">
	import { onMount } from 'svelte';
	import { goto } from '$app/navigation';
	import { page } from '$app/state';
	import ArrowRight from '@lucide/svelte/icons/arrow-right';
	import LoaderCircle from '@lucide/svelte/icons/loader-circle';
	import LogIn from '@lucide/svelte/icons/log-in';
	import { MiruApiError } from '$api/client';
	import MiruLogo from '$components/layout/MiruLogo.svelte';
	import Button, { buttonVariants } from '$components/ui/Button.svelte';
	import {
		clearPendingAuthRedirect,
		savePendingAuthRedirect,
		validateAuthRedirect
	} from '$lib/authRedirect';
	import { cn } from '$lib/utils';
	import { authStore } from '$stores/auth.svelte';

	const validatedNext = $derived(validateAuthRedirect(page.url.searchParams.get('next')));

	let username = $state('');
	let password = $state('');
	let submitting = $state(false);
	let oidcRedirecting = $state(false);
	let error = $state<string | null>(null);
	let errorSeq = $state(0);

	let oidcResetTimer: ReturnType<typeof setTimeout> | null = null;

	function clearOidcResetTimer() {
		if (oidcResetTimer !== null) {
			clearTimeout(oidcResetTimer);
			oidcResetTimer = null;
		}
	}

	onMount(() => {
		const handlePageShow = () => {
			oidcRedirecting = false;
			clearOidcResetTimer();
		};
		window.addEventListener('pageshow', handlePageShow);
		return () => {
			window.removeEventListener('pageshow', handlePageShow);
			clearOidcResetTimer();
		};
	});

	function handleOidcClick(e: MouseEvent) {
		if (oidcRedirecting || submitting) {
			e.preventDefault();
			return;
		}
		if (e.metaKey || e.ctrlKey || e.shiftKey || e.altKey || e.button !== 0) {
			return;
		}
		if (validatedNext) {
			savePendingAuthRedirect(validatedNext);
		} else {
			clearPendingAuthRedirect();
		}
		oidcRedirecting = true;
		clearOidcResetTimer();
		oidcResetTimer = setTimeout(() => {
			oidcRedirecting = false;
			oidcResetTimer = null;
		}, 10_000);
	}

	const queryErrorMessage = $derived.by(() => {
		const code = page.url.searchParams.get('error');
		if (!code) return null;
		switch (code) {
			case 'forbidden':
				return 'Your account is not a member of an authorized Miru group.';
			case 'invalid_state':
				return 'Your sign-in session expired or was invalid. Please try again.';
			case 'disabled':
				return 'Your Miru account has been disabled.';
			case 'oidc_error':
				return 'Single sign-on failed. Please try again or contact an administrator.';
			default:
				return 'Authentication failed. Please try again.';
		}
	});

	const subtitleText = $derived.by(() => {
		if (authStore.oidcEnabled && authStore.localEnabled) {
			return `Sign in with ${authStore.oidcDisplayName} or local credentials`;
		}
		if (authStore.oidcEnabled) {
			return `Sign in with ${authStore.oidcDisplayName}`;
		}
		if (authStore.localEnabled) {
			return 'Enter your local Miru account credentials';
		}
		return 'No interactive sign-in providers are currently enabled';
	});

	async function handleSubmit(e: SubmitEvent) {
		e.preventDefault();
		error = null;
		submitting = true;
		try {
			await authStore.login(username.trim(), password);
			clearPendingAuthRedirect();
			await goto(validatedNext ?? '/');
		} catch (err) {
			error = err instanceof MiruApiError ? err.detail : 'Unable to sign in';
			errorSeq += 1;
		} finally {
			submitting = false;
		}
	}
</script>

<svelte:head>
	<title>Sign In · Miru</title>
</svelte:head>

<main id="main-content" class="flex min-h-dvh flex-col items-center justify-center bg-canvas px-4 py-10">
	<div class="flex w-full max-w-[420px] flex-col items-center gap-6">
		<div class="animate-fade-up flex flex-col items-center gap-2 text-center">
			<MiruLogo size={52} />
			<h1 class="font-display text-3xl font-bold tracking-wide text-fg-primary">Miru (見る)</h1>
			<p class="text-xs text-fg-secondary">Live activity, playback history, and library insights</p>
		</div>

		<div
			class="animate-fade-up flex w-full flex-col gap-4 rounded-xl border border-border bg-surface p-6 shadow-xs dark:shadow-none sm:p-7"
			style="animation-delay: 60ms;"
		>
			<div>
				<h2 class="font-heading text-xl font-semibold text-fg-primary">Sign in</h2>
				<p class="text-xs text-fg-secondary">{subtitleText}</p>
			</div>

			{#if authStore.oidcEnabled}
				<a
					href={authStore.oidcLoginUrl ?? '/api/v1/auth/oidc/login'}
					onclick={handleOidcClick}
					aria-disabled={oidcRedirecting || submitting ? 'true' : undefined}
					aria-busy={oidcRedirecting ? 'true' : undefined}
					tabindex={oidcRedirecting || submitting ? -1 : undefined}
					class={cn(
						buttonVariants({
							variant: authStore.localEnabled ? 'outline' : 'primary',
							size: 'lg'
						}),
						'group w-full',
						(oidcRedirecting || submitting) && 'pointer-events-none cursor-wait opacity-60'
					)}
				>
					{#if oidcRedirecting}
						<LoaderCircle class="h-4 w-4 animate-spin" />
						Redirecting to {authStore.oidcDisplayName}…
					{:else}
						<LogIn
							class="h-4 w-4 transition-transform duration-150 ease-[var(--ease-out-quart)] group-hover:translate-x-0.5 motion-reduce:group-hover:translate-x-0"
						/>
						Sign in with {authStore.oidcDisplayName}
					{/if}
				</a>
			{/if}

			{#if queryErrorMessage && !error}
				<div
					role="alert"
					class="rounded-lg border border-danger/50 bg-danger-soft px-3 py-2 text-xs text-danger"
				>
					{queryErrorMessage}
				</div>
			{/if}

			{#if authStore.oidcEnabled && authStore.localEnabled}
				<div class="flex items-center gap-3">
					<div class="h-px flex-1 bg-border"></div>
					<span class="text-xs text-fg-muted">or local credentials</span>
					<div class="h-px flex-1 bg-border"></div>
				</div>
			{/if}

			{#if authStore.localEnabled}
				<form onsubmit={handleSubmit} class="flex flex-col gap-4">
					<label class="flex flex-col gap-1.5">
						<span class="font-heading text-xs font-semibold text-fg-primary">Username</span>
						<input
							type="text"
							name="username"
							autocomplete="username"
							required
							bind:value={username}
							placeholder="username"
							class="rounded-lg border border-input-border bg-canvas px-3 py-2.5 text-sm text-fg-primary placeholder:text-fg-muted transition-[border-color,box-shadow] duration-150 focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
						/>
					</label>

					<label class="flex flex-col gap-1.5">
						<span class="font-heading text-xs font-semibold text-fg-primary">Password</span>
						<input
							type="password"
							name="password"
							autocomplete="current-password"
							required
							bind:value={password}
							class="rounded-lg border border-input-border bg-canvas px-3 py-2.5 font-mono text-sm text-fg-primary placeholder:text-fg-muted transition-[border-color,box-shadow] duration-150 focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
						/>
					</label>

					{#if error}
						{#key errorSeq}
							<div
								role="alert"
								class="animate-shake rounded-lg border border-danger/50 bg-danger-soft px-3 py-2 text-xs text-danger"
							>
								{error}
							</div>
						{/key}
					{/if}

					<Button
						type="submit"
						variant="primary"
						size="lg"
						disabled={submitting || oidcRedirecting}
						class="group mt-1 w-full"
					>
						{#if submitting}
							<LoaderCircle class="h-4 w-4 animate-spin" />
							Signing in…
						{:else}
							Sign In
							<ArrowRight
								class="h-4 w-4 transition-transform duration-150 ease-[var(--ease-out-quart)] group-hover:translate-x-0.5 motion-reduce:group-hover:translate-x-0"
							/>
						{/if}
					</Button>
				</form>
			{/if}

			{#if !authStore.oidcEnabled && !authStore.localEnabled}
				<div
					role="alert"
					class="rounded-lg border border-warning/50 bg-warning-soft px-3.5 py-3 text-xs text-warning"
				>
					Neither local sign-in nor OIDC single sign-on is enabled for this Miru instance. Check your server authentication configuration or contact an administrator.
				</div>
			{/if}
		</div>
	</div>
</main>
