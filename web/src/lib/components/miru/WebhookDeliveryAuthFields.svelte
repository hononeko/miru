<script lang="ts">
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import ChevronDown from '@lucide/svelte/icons/chevron-down';
	import Lock from '@lucide/svelte/icons/lock';
	import type { WebhookTargetDto } from '$api/types';
	import Checkbox from '$components/ui/Checkbox.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import { smoothResize } from '$lib/actions/smoothResize';
	import { cn } from '$lib/utils';
	import { digitsOnly, preventNonDigitKeydown, preventNonDigitPaste } from './webhookCatalog';

	type Props = {
		editingTarget: WebhookTargetDto | null;
		encryptionKeyConfigured: boolean;
		formCooldownSeconds: string;
		authExpanded: boolean;
		formSigningSecret: string;
		formClearSigningSecret: boolean;
		formAuthHeaderName: string;
		formAuthHeaderValue: string;
		formClearAuthHeader: boolean;
		invalidField: string | null;
		cooldownInputEl?: HTMLInputElement | undefined;
		authHeaderNameInputEl?: HTMLInputElement | undefined;
		authHeaderValueInputEl?: HTMLInputElement | undefined;
	};

	let {
		editingTarget,
		encryptionKeyConfigured,
		formCooldownSeconds = $bindable(),
		authExpanded = $bindable(),
		formSigningSecret = $bindable(),
		formClearSigningSecret = $bindable(),
		formAuthHeaderName = $bindable(),
		formAuthHeaderValue = $bindable(),
		formClearAuthHeader = $bindable(),
		invalidField,
		cooldownInputEl = $bindable<HTMLInputElement | undefined>(undefined),
		authHeaderNameInputEl = $bindable<HTMLInputElement | undefined>(undefined),
		authHeaderValueInputEl = $bindable<HTMLInputElement | undefined>(undefined)
	}: Props = $props();
</script>

<div class="flex flex-col gap-3.5">
	<div class="rounded-xl bg-elevated px-3.5 py-3">
		<label class="flex flex-wrap items-center justify-between gap-3">
			<div class="min-w-0 flex-1">
				<span class="font-heading text-xs font-semibold text-fg-primary">Cooldown (sec)</span>
				<p class="mt-0.5 text-xs text-fg-muted text-pretty">
					Minimum seconds between repeated notifications for the same event (<span class="font-mono tabular-nums">0–86400</span>, <span class="font-mono tabular-nums">0</span> = disabled).
				</p>
			</div>
			<input
				bind:this={cooldownInputEl}
				type="text"
				inputmode="numeric"
				autocomplete="off"
				spellcheck={false}
				maxlength={5}
				required
				aria-invalid={invalidField === 'cooldown' ? 'true' : undefined}
				aria-describedby={invalidField === 'cooldown' ? 'webhook-form-error' : undefined}
				value={formCooldownSeconds}
				onkeydown={preventNonDigitKeydown}
				onpaste={preventNonDigitPaste}
				oninput={(e) => {
					const clean = digitsOnly(e.currentTarget.value);
					formCooldownSeconds = clean;
					e.currentTarget.value = clean;
				}}
				class={cn(
					'h-10 w-28 rounded-lg border bg-canvas px-2.5 py-1.5 font-mono text-xs tabular-nums text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring md:h-9',
					invalidField === 'cooldown' ? 'border-danger' : 'border-input-border'
				)}
			/>
		</label>
	</div>

	<!-- Collapsible Authentication & Signing (full-height >= 44px disclosure button) -->
	<div class="overflow-hidden rounded-xl bg-elevated">
		<button
			type="button"
			aria-expanded={authExpanded}
			onclick={() => (authExpanded = !authExpanded)}
			class="flex min-h-11 w-full cursor-pointer items-center justify-between gap-2 px-3.5 py-3 text-left transition-colors hover:bg-surface/40 focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-focus-ring"
		>
			<div class="flex min-w-0 flex-wrap items-center gap-2">
				<Lock class="h-3.5 w-3.5 shrink-0 text-fg-muted" />
				<span class="font-heading text-xs font-semibold text-fg-primary">
					Authentication &amp; Signing (optional)
				</span>
				{#if (editingTarget?.hasSigningSecret && !formClearSigningSecret) || formSigningSecret.length > 0}
					<Tag tone="neutral">Signed</Tag>
				{/if}
				{#if (editingTarget?.hasAuthHeader && !formClearAuthHeader) || formAuthHeaderName.trim().length > 0}
					<Tag tone="neutral">
						Auth header{formAuthHeaderName.trim() ? `: ${formAuthHeaderName.trim()}` : ''}
					</Tag>
				{/if}
			</div>
			<ChevronDown
				aria-hidden="true"
				class={cn(
					'h-4 w-4 shrink-0 text-fg-muted transition-transform duration-200 ease-[var(--ease-out-quart)] motion-reduce:transition-none',
					authExpanded && 'rotate-180'
				)}
			/>
		</button>

		<div use:smoothResize={{ duration: 200 }}>
			{#if authExpanded}
				<div class="px-3.5 pb-3.5">
					<div class="animate-panel-in flex flex-col gap-3 border-t border-border pt-3">
						{#if !encryptionKeyConfigured}
							<div
								class="flex items-start gap-2 rounded-lg bg-warning-soft px-3 py-2 text-xs text-fg-secondary"
							>
								<AlertTriangle class="mt-0.5 h-3.5 w-3.5 shrink-0 text-warning" />
								<p class="text-pretty">
									Set <code class="font-mono text-fg-primary">MIRU_ENCRYPTION_KEY</code>
									(&ge; 32 chars) to store signing secrets or auth headers encrypted at rest.
								</p>
							</div>
						{/if}

						<div class="flex flex-col gap-1.5">
							<label class="flex flex-col gap-1">
								<span class="font-heading text-xs font-semibold text-fg-primary">
									HMAC Signing Secret (optional)
								</span>
								<input
									type="password"
									autocomplete="new-password"
									maxlength={512}
									disabled={formClearSigningSecret}
									placeholder={editingTarget?.hasSigningSecret
										? 'Leave blank to keep existing secret'
										: 'Sent as X-Miru-Signature-256'}
									bind:value={formSigningSecret}
									class="rounded-lg border border-input-border bg-canvas px-3 py-2 font-mono text-xs text-fg-primary disabled:opacity-50 focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
								/>
							</label>
							<p class="text-xs text-fg-muted text-pretty">
								Signs the JSON body with HMAC-SHA256 in <code class="font-mono text-fg-secondary">X-Miru-Signature-256</code> (<code class="font-mono text-fg-secondary">sha256=&lt;hex&gt;</code>).
							</p>
							{#if editingTarget?.hasSigningSecret}
								<label
									class="flex min-h-11 cursor-pointer items-center gap-2.5 py-1.5 text-xs text-fg-secondary md:min-h-8"
								>
									<Checkbox
										bind:checked={formClearSigningSecret}
										onCheckedChange={(next) => {
											if (next) formSigningSecret = '';
										}}
									/>
									<span>Clear existing signing secret</span>
								</label>
							{/if}
						</div>

						<div class="flex flex-col gap-2">
							<span class="font-heading text-xs font-semibold text-fg-primary">
								Custom Auth Header (optional)
							</span>
							<div class="grid grid-cols-1 gap-2.5 sm:grid-cols-2">
								<label class="flex flex-col gap-1">
									<span class="font-heading text-xs text-fg-secondary">Header Name</span>
									<input
										bind:this={authHeaderNameInputEl}
										type="text"
										maxlength={128}
										disabled={formClearAuthHeader}
										placeholder="e.g. Authorization or X-Api-Key"
										aria-invalid={invalidField === 'authHeaderName' ? 'true' : undefined}
										aria-describedby={invalidField === 'authHeaderName' ? 'webhook-form-error' : undefined}
										bind:value={formAuthHeaderName}
										class={cn(
											'rounded-lg border bg-canvas px-3 py-2 font-mono text-xs text-fg-primary disabled:opacity-50 focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring',
											invalidField === 'authHeaderName' ? 'border-danger' : 'border-input-border'
										)}
									/>
								</label>
								<label class="flex flex-col gap-1">
									<span class="font-heading text-xs text-fg-secondary">Header Value</span>
									<input
										bind:this={authHeaderValueInputEl}
										type="password"
										autocomplete="new-password"
										maxlength={2048}
										disabled={formClearAuthHeader}
										placeholder={editingTarget?.hasAuthHeader
											? 'Leave blank to keep existing value'
											: 'e.g. Bearer <token>'}
										aria-invalid={invalidField === 'authHeaderValue' ? 'true' : undefined}
										aria-describedby={invalidField === 'authHeaderValue' ? 'webhook-form-error' : undefined}
										bind:value={formAuthHeaderValue}
										class={cn(
											'rounded-lg border bg-canvas px-3 py-2 font-mono text-xs text-fg-primary disabled:opacity-50 focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring',
											invalidField === 'authHeaderValue' ? 'border-danger' : 'border-input-border'
										)}
									/>
								</label>
							</div>
							{#if editingTarget?.hasAuthHeader}
								<label
									class="flex min-h-11 cursor-pointer items-center gap-2.5 py-1.5 text-xs text-fg-secondary md:min-h-8"
								>
									<Checkbox
										bind:checked={formClearAuthHeader}
										onCheckedChange={(next) => {
											if (next) {
												formAuthHeaderName = '';
												formAuthHeaderValue = '';
											} else {
												formAuthHeaderName = editingTarget?.authHeaderName ?? '';
											}
										}}
									/>
									<span>Clear existing auth header</span>
								</label>
							{/if}
						</div>
					</div>
				</div>
			{/if}
		</div>
	</div>
</div>
