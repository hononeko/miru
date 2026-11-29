<script lang="ts">
	import Trash2 from '@lucide/svelte/icons/trash-2';
	import type { AccountResponse } from '$api/types';
	import ConfirmDestructiveButton from '$components/ui/ConfirmDestructiveButton.svelte';

	type Props = {
		account: AccountResponse;
		/** Deletes the account. Resolves to the reason when that is not possible. */
		ondelete: (account: AccountResponse) => Promise<string | null>;
		class?: string;
	};

	let { account, ondelete, class: className = '' }: Props = $props();

	const description = $derived(
		'Signs them out and deletes their API keys and preferences. Watch history stays.' +
			(account.authProvider === 'OIDC' ? ' They can sign in with SSO again, as a new account.' : '')
	);
</script>

<ConfirmDestructiveButton
	id={`delete-account-${account.id}`}
	title={`Delete account '${account.username}'?`}
	{description}
	confirmLabel="Delete"
	busyLabel="Deleting…"
	triggerLabel={`Delete account ${account.username}`}
	onconfirm={() => ondelete(account)}
	class={className}
>
	<Trash2 class="h-3.5 w-3.5" />
	Delete
</ConfirmDestructiveButton>
