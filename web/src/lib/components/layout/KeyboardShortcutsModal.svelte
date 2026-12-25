<script lang="ts">
	import Button from '$components/ui/Button.svelte';
	import Modal from '$components/ui/Modal.svelte';

	type Props = {
		open: boolean;
		onOpenChange: (open: boolean) => void;
	};

	let { open = $bindable(false), onOpenChange }: Props = $props();

	const SHORTCUT_GROUPS: ReadonlyArray<{
		title: string;
		items: ReadonlyArray<{ keys: ReadonlyArray<string>; label: string }>;
	}> = [
		{
			title: 'Navigation & Shell',
			items: [
				{ keys: ['?'], label: 'Open or close keyboard shortcuts' },
				{ keys: ['Ctrl', 'B'], label: 'Collapse or expand sidebar (⌘B on macOS)' },
				{ keys: ['R'], label: 'Refresh Live Activity streams' }
			]
		},
		{
			title: 'Search & Filtering',
			items: [
				{ keys: ['/'], label: 'Focus search or filter input on current page' },
				{ keys: ['Esc'], label: 'Clear active search or close menus and dialogs' }
			]
		},
		{
			title: 'Modals & Forms',
			items: [
				{ keys: ['Ctrl', 'Enter'], label: 'Submit active dialog form (⌘Enter on macOS)' }
			]
		}
	];
</script>

<Modal
	bind:open
	{onOpenChange}
	size="sm"
	title="Keyboard Shortcuts"
	description="Quick navigation and filtering keys across Miru."
>
	<div class="flex flex-col gap-4" data-testid="keyboard-shortcuts-list">
		{#each SHORTCUT_GROUPS as group (group.title)}
			<section class="flex flex-col gap-2">
				<h3 class="font-heading text-xs font-semibold text-fg-muted">{group.title}</h3>
				<dl class="divide-y divide-border rounded-lg border border-border bg-canvas/60">
					{#each group.items as item (item.label)}
						<div class="flex items-center justify-between gap-3 px-3 py-2 text-xs">
							<dt class="min-w-0 text-fg-primary text-pretty">{item.label}</dt>
							<dd class="flex shrink-0 items-center gap-1">
								{#each item.keys as key, idx (key)}
									{#if idx > 0}
										<span aria-hidden="true" class="text-fg-muted">+</span>
									{/if}
									<kbd
										class="inline-flex min-w-6 items-center justify-center rounded-md border border-border-strong bg-surface px-1.5 py-0.5 font-mono text-xs font-semibold text-fg-primary shadow-2xs dark:shadow-none"
									>
										{key}
									</kbd>
								{/each}
							</dd>
						</div>
					{/each}
				</dl>
			</section>
		{/each}
	</div>

	{#snippet footer()}
		<span class="text-xs text-fg-muted">Shortcuts pause while typing in text fields.</span>
		<Button
			type="button"
			variant="outline"
			size="sm"
			onclick={() => onOpenChange(false)}
			class="ml-auto"
		>
			Close
		</Button>
	{/snippet}
</Modal>
