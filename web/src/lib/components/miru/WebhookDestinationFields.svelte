<script lang="ts">
	import Check from '@lucide/svelte/icons/check';
	import Server from '@lucide/svelte/icons/server';
	import type { WebhookServerScope } from '$api/types';
	import Button from '$components/ui/Button.svelte';
	import SegmentedControl from '$components/ui/SegmentedControl.svelte';
	import Switch from '$components/ui/Switch.svelte';
	import { smoothResize } from '$lib/actions/smoothResize';
	import { getServerDisambiguator } from '$lib/serverLabels';
	import { cn } from '$lib/utils';
	import { SERVER_SCOPE_OPTIONS, serverTypeLabel, type ScopeableServer } from './webhookCatalog';

	type AvailableServer = ScopeableServer & { id: string };

	type Props = {
		formName: string;
		formUrl: string;
		formOriginalRedactedUrl: string;
		hasRedactedUrl: boolean;
		replacingUrl: boolean;
		formEnabled: boolean;
		formServerScope: WebhookServerScope;
		formServerIds: string[];
		availableServers: ReadonlyArray<AvailableServer>;
		invalidField: string | null;
		onStartReplaceUrl: () => void;
		onCancelReplaceUrl: () => void;
		onServerScopeChange: (scope: WebhookServerScope) => void;
		onToggleServer: (serverId: string) => void;
		nameInputEl?: HTMLInputElement | undefined;
		urlInputEl?: HTMLInputElement | undefined;
		serverGridEl?: HTMLDivElement | undefined;
	};

	let {
		formName = $bindable(),
		formUrl = $bindable(),
		formOriginalRedactedUrl,
		hasRedactedUrl,
		replacingUrl,
		formEnabled = $bindable(),
		formServerScope,
		formServerIds,
		availableServers,
		invalidField,
		onStartReplaceUrl,
		onCancelReplaceUrl,
		onServerScopeChange,
		onToggleServer,
		nameInputEl = $bindable<HTMLInputElement | undefined>(undefined),
		urlInputEl = $bindable<HTMLInputElement | undefined>(undefined),
		serverGridEl = $bindable<HTMLDivElement | undefined>(undefined)
	}: Props = $props();
</script>

<div class="mx-auto flex w-full max-w-2xl flex-col gap-4">
	<label class="flex flex-col gap-1">
		<span class="font-heading text-xs font-semibold text-fg-primary">Target Name</span>
		<input
			bind:this={nameInputEl}
			type="text"
			required
			maxlength={100}
			placeholder="e.g. Discord Alerts or Home Assistant"
			aria-invalid={invalidField === 'name' ? 'true' : undefined}
			aria-describedby={invalidField === 'name' ? 'webhook-form-error' : undefined}
			bind:value={formName}
			class={cn(
				'rounded-lg border bg-canvas px-3 py-2 text-sm text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring',
				invalidField === 'name' ? 'border-danger' : 'border-input-border'
			)}
		/>
	</label>

	{#if hasRedactedUrl && !replacingUrl}
		<div class="flex flex-col gap-1.5">
			<span class="font-heading text-xs font-semibold text-fg-primary">Destination URL</span>
			<div class="flex flex-wrap items-center gap-2 rounded-lg border border-border bg-elevated px-3 py-2">
				<span
					class="min-w-0 flex-1 truncate font-mono text-xs text-fg-secondary"
					title={formOriginalRedactedUrl}
				>
					{formOriginalRedactedUrl}
				</span>
				<Button
					type="button"
					variant="outline"
					size="sm"
					onclick={onStartReplaceUrl}
					class="shrink-0"
				>
					Replace URL
				</Button>
			</div>
			<span class="text-xs text-fg-muted">
				Query parameters are hidden to protect secrets. Click Replace URL to enter a new destination.
			</span>
		</div>
	{:else}
		<div class="flex flex-col gap-1">
			<div class="flex items-center justify-between gap-2">
				<label for="webhook-destination-url" class="font-heading text-xs font-semibold text-fg-primary">
					Destination URL
				</label>
				{#if hasRedactedUrl && replacingUrl}
					<button
						type="button"
						onclick={onCancelReplaceUrl}
						class="inline-flex min-h-8 cursor-pointer items-center rounded-md px-2 font-heading text-xs font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
					>
						Keep existing URL
					</button>
				{/if}
			</div>
			<input
				id="webhook-destination-url"
				bind:this={urlInputEl}
				type="url"
				required
				maxlength={2048}
				placeholder="https://hooks.example.com/miru"
				aria-invalid={invalidField === 'url' ? 'true' : undefined}
				aria-describedby={invalidField === 'url' ? 'webhook-form-error' : undefined}
				bind:value={formUrl}
				class={cn(
					'rounded-lg border bg-canvas px-3 py-2 font-mono text-xs text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring',
					invalidField === 'url' ? 'border-danger' : 'border-input-border'
				)}
			/>
		</div>
	{/if}

	<!-- Enabled switch (Miru design-system toggle) -->
	<div class="flex min-h-11 items-center justify-between gap-3 rounded-xl bg-elevated px-3.5 py-2.5">
		<div class="min-w-0">
			<span id="webhook-enabled-label" class="font-heading text-xs font-semibold text-fg-primary">
				Enabled
			</span>
			<p class="mt-0.5 text-xs text-fg-muted">
				Deliver matching events to this endpoint
			</p>
		</div>
		<Switch
			size="md"
			bind:checked={formEnabled}
			aria-labelledby="webhook-enabled-label"
		/>
	</div>

	<!-- Server Scope -->
	<div class="rounded-xl bg-elevated px-3.5 py-3">
		<div class="flex flex-wrap items-center justify-between gap-2">
			<span class="font-heading text-xs font-semibold text-fg-primary">Media Servers</span>
			<SegmentedControl
				options={SERVER_SCOPE_OPTIONS}
				value={formServerScope}
				onchange={onServerScopeChange}
				label="Webhook server scope"
			/>
		</div>
		<div use:smoothResize={{ duration: 200 }}>
			{#if formServerScope === 'ALL'}
				<div class="pt-2">
					<p class="text-xs text-fg-muted">
						Receives events from every media server, including servers connected later.
					</p>
				</div>
			{:else if availableServers.length === 0}
				<div class="pt-2">
					<p class="text-xs text-warning">
						No saved media servers are available yet. Connect a server first or choose All servers.
					</p>
				</div>
			{:else}
				<div class="pt-2.5">
					<div
						bind:this={serverGridEl}
						role="group"
						aria-label="Media servers"
						class="grid grid-cols-1 gap-2 sm:grid-cols-2"
					>
						{#each availableServers as srv (srv.id)}
							{@const selected = formServerIds.includes(srv.id)}
							{@const disambiguator = getServerDisambiguator(srv, availableServers)}
							<button
								type="button"
								aria-pressed={selected}
								onclick={() => onToggleServer(srv.id)}
								class={cn(
									'group flex min-h-12 w-full cursor-pointer items-center justify-between gap-2.5 rounded-lg border px-3 py-2 text-left transition-[background-color,border-color,box-shadow,color,transform,translate,scale] duration-150 ease-[var(--ease-out-quart)] active:scale-[0.99] motion-reduce:transition-none motion-reduce:active:scale-100 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring',
									selected
										? 'border-accent bg-surface text-fg-primary shadow-xs ring-1 ring-accent/25 dark:bg-accent-soft dark:ring-accent/40'
										: cn(
												'bg-transparent text-fg-secondary hover:border-border-strong hover:bg-surface/80 hover:text-fg-primary dark:bg-surface/75 dark:hover:bg-surface',
												invalidField === 'servers' ? 'border-danger/70' : 'border-border-strong/75 dark:border-border/90'
											)
								)}
							>
								<div class="flex min-w-0 items-center gap-2.5">
									<span
										class={cn(
											'inline-flex h-7 w-7 shrink-0 items-center justify-center rounded-md transition-colors',
											selected
												? 'bg-accent-soft text-accent-hi dark:bg-accent/25'
												: 'bg-canvas/75 text-fg-secondary group-hover:text-fg-primary dark:bg-canvas/60 dark:text-fg-muted dark:group-hover:text-fg-secondary'
										)}
									>
										<Server aria-hidden="true" class="h-3.5 w-3.5" />
									</span>
									<div class="min-w-0 flex-1">
										<span
											class={cn(
												'block truncate font-heading text-xs font-semibold transition-colors',
												selected
													? 'text-fg-primary'
													: 'text-fg-primary/85 group-hover:text-fg-primary dark:text-fg-secondary dark:group-hover:text-fg-primary'
											)}
										>
											{srv.name}
											{#if disambiguator}
												<span class="ml-1 font-mono font-normal text-fg-muted">({disambiguator})</span>
											{/if}
										</span>
										<span class="mt-0.5 flex items-center gap-1.5 text-xs text-fg-muted">
											<span>{serverTypeLabel(srv.serverType)}</span>
											{#if !srv.configured}
												<span>· Disconnected</span>
											{/if}
										</span>
									</div>
								</div>
								<Check
									aria-hidden="true"
									class={cn(
										'h-4 w-4 shrink-0 text-accent-hi transition-[opacity,transform,translate,scale] duration-150 motion-reduce:transition-none',
										selected ? 'scale-100 opacity-100' : 'scale-75 opacity-0'
									)}
								/>
							</button>
						{/each}
					</div>
				</div>
			{/if}
		</div>
	</div>
</div>
