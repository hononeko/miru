<script lang="ts">
	import type { Snippet } from 'svelte';
	import ChevronDown from '@lucide/svelte/icons/chevron-down';

	type Props = {
		id: string;
		label: string;
		open?: boolean;
		bordered?: boolean;
		class?: string;
		children: Snippet;
	};

	let {
		id,
		label,
		open = $bindable(false),
		bordered = false,
		class: className,
		children
	}: Props = $props();
</script>

<div class={className ?? (bordered ? 'border-t border-border px-4 py-3' : 'px-4 py-3')}>
	<button
		type="button"
		aria-expanded={open}
		aria-controls={id}
		onclick={() => (open = !open)}
		class="flex min-h-11 w-full cursor-pointer items-center justify-between gap-2 rounded-md py-1 text-left font-heading text-xs font-semibold text-fg-secondary transition-colors hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:min-h-8 sm:py-0.5"
	>
		<span>{label}</span>
		<ChevronDown
			aria-hidden="true"
			class={open
				? 'h-4 w-4 shrink-0 rotate-180 text-fg-muted transition-transform duration-200 ease-[var(--ease-out-quart)] motion-reduce:transition-none'
				: 'h-4 w-4 shrink-0 text-fg-muted transition-transform duration-200 ease-[var(--ease-out-quart)] motion-reduce:transition-none'}
		/>
	</button>
	<div
		{id}
		class="miru-collapse"
		data-open={open ? 'true' : 'false'}
		aria-hidden={!open}
		inert={!open}
	>
		<div class="miru-collapse-inner">
			{@render children()}
		</div>
	</div>
</div>
