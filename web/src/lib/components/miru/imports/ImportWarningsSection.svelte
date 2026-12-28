<script lang="ts">
	import ChevronDown from '@lucide/svelte/icons/chevron-down';

	type Props = {
		id: string;
		warnings: ReadonlyArray<string>;
		open?: boolean;
	};

	let { id, warnings, open = $bindable(false) }: Props = $props();
</script>

{#if warnings.length > 0}
	<div class="border-t border-border pt-2.5">
		<button
			type="button"
			aria-expanded={open}
			aria-controls={id}
			onclick={() => (open = !open)}
			class="flex min-h-11 w-full cursor-pointer items-center justify-between gap-2 rounded-md py-1 text-left text-xs font-semibold text-fg-secondary transition-colors hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:min-h-8"
		>
			<span>Warnings (<span class="font-mono tabular-nums">{warnings.length}</span>)</span>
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
				{#if open}
					<ul class="flex flex-col gap-1 pt-1.5 text-xs text-fg-secondary">
						{#each warnings as warning, idx (`${idx}:${warning}`)}
							<li class="text-pretty">• {warning}</li>
						{/each}
					</ul>
				{/if}
			</div>
		</div>
	</div>
{/if}
