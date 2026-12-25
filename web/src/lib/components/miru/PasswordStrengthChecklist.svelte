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
		/** Always render the live checklist even while the field is empty (e.g. Setup and Settings forms). */
		alwaysShow?: boolean;
		/** Inline wrapping row for wide forms or compact 2-column grid for narrow auth cards. */
		layout?: 'inline' | 'grid';
		class?: string;
	};

	let {
		id,
		password,
		hintSuffix,
		alwaysShow = false,
		layout = 'inline',
		class: className = ''
	}: Props = $props();

	const checks = $derived([
		{ label: '12+ characters', met: password.length >= 12 },
		{ label: 'Lowercase letter', met: /[a-z]/.test(password) },
		{ label: 'Uppercase letter', met: /[A-Z]/.test(password) },
		{ label: 'Digit', met: /\d/.test(password) }
	]);
</script>

<div {id} class={cn('flex flex-col gap-1', className)}>
	{#if alwaysShow || password.length > 0}
		<ul
			aria-label="Password requirements"
			class={cn(
				'text-xs',
				layout === 'grid'
					? 'grid grid-cols-2 gap-x-3 gap-y-1'
					: 'flex flex-wrap items-center gap-x-3 gap-y-1'
			)}
		>
			{#each checks as rule (rule.label)}
				<li
					data-met={rule.met ? 'true' : 'false'}
					class={cn(
						'inline-flex items-center gap-1 transition-colors duration-150 ease-[var(--ease-out-quart)] motion-reduce:transition-none',
						rule.met ? 'font-medium text-success' : 'text-fg-muted'
					)}
				>
					{#if rule.met}
						<CircleCheck
							aria-hidden="true"
							class="animate-icon-pop h-3.5 w-3.5 shrink-0 text-success"
						/>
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
