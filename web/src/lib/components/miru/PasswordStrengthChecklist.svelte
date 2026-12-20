<script lang="ts">
	import Circle from '@lucide/svelte/icons/circle';
	import CircleCheck from '@lucide/svelte/icons/circle-check';
	import { cn } from '$lib/utils';

	type Props = {
		/** DOM id referenced by the password input's `aria-describedby`. */
		id: string;
		password: string;
		/** Optional extra note shown alongside or beneath the rules (e.g. session revocation notice). */
		hintSuffix?: string;
	};

	let { id, password, hintSuffix }: Props = $props();

	const checks = $derived([
		{ label: '12+ characters', met: password.length >= 12 },
		{ label: 'Lowercase letter', met: /[a-z]/.test(password) },
		{ label: 'Uppercase letter', met: /[A-Z]/.test(password) },
		{ label: 'Digit', met: /\d/.test(password) }
	]);
</script>

<div {id} class="flex flex-col gap-1">
	{#if password.length > 0}
		<ul
			aria-label="Password requirements"
			class="flex flex-wrap items-center gap-x-3 gap-y-1 text-xs"
		>
			{#each checks as rule (rule.label)}
				<li
					class={cn(
						'inline-flex items-center gap-1',
						rule.met ? 'font-medium text-success' : 'text-fg-muted'
					)}
				>
					{#if rule.met}
						<CircleCheck aria-hidden="true" class="h-3.5 w-3.5 shrink-0 text-success" />
					{:else}
						<Circle aria-hidden="true" class="h-3 w-3 shrink-0 text-fg-muted" />
					{/if}
					<span class="sr-only">{rule.met ? 'Met: ' : 'Missing: '}</span>
					<span>{rule.label}</span>
				</li>
			{/each}
		</ul>
		{#if hintSuffix}
			<p class="text-xs text-fg-muted">{hintSuffix}</p>
		{/if}
	{:else}
		<p class="text-xs text-fg-muted">
			At least 12 characters with 1 lowercase letter, 1 uppercase letter, and 1 digit.{#if hintSuffix}{' '}{hintSuffix}{/if}
		</p>
	{/if}
</div>
