<script lang="ts">
	import { goto } from '$app/navigation';
	import { MiruApiError } from '$api/client';
	import Confirmation from '$components/ui/Confirmation.svelte';
	import { authStore } from '$stores/auth.svelte';

	type Props = {
		titleId: string;
		description?: string;
		descriptionTone?: 'default' | 'warning';
		oncancel: () => void;
		/** Runs once the session is over, before leaving for the login page. */
		onsignedout?: () => void;
	};

	let { titleId, description, descriptionTone = 'default', oncancel, onsignedout }: Props = $props();

	let error = $state<string | null>(null);

	async function signOut() {
		// A second press can land before this is taken off the page
		if (authStore.loggingOut || !authStore.authenticated) return;
		error = null;
		try {
			const redirectedToIdp = await authStore.logout();
			onsignedout?.();
			if (!redirectedToIdp) {
				await goto('/login');
			}
		} catch (err) {
			error =
				err instanceof MiruApiError
					? err.detail
					: err instanceof Error
						? err.message
						: 'Unable to sign out. Please try again.';
		}
	}
</script>

<Confirmation
	{titleId}
	title="Sign out of Miru?"
	{description}
	{descriptionTone}
	confirmLabel="Sign out"
	busyLabel="Signing out…"
	busy={authStore.loggingOut}
	{error}
	{oncancel}
	onconfirm={signOut}
/>
