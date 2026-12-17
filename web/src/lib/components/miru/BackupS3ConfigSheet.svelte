<script lang="ts">
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import CheckCircle2 from '@lucide/svelte/icons/check-circle-2';
	import Loader2 from '@lucide/svelte/icons/loader-2';
	import Lock from '@lucide/svelte/icons/lock';
	import PlugZap from '@lucide/svelte/icons/plug-zap';
	import Trash2 from '@lucide/svelte/icons/trash-2';
	import { Switch } from 'bits-ui';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type { BackupS3ConfigResponse, BackupS3TestResponse } from '$api/types';
	import Button from '$components/ui/Button.svelte';
	import ConfirmDestructiveButton from '$components/ui/ConfirmDestructiveButton.svelte';
	import Sheet from '$components/ui/Sheet.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import { modalBanner } from '$lib/motion';
	import { cn } from '$lib/utils';

	interface Props {
		open: boolean;
		config: BackupS3ConfigResponse | null;
		onOpenChange: (open: boolean) => void;
		onSaved: (saved: BackupS3ConfigResponse) => Promise<void> | void;
		onDeleted: () => Promise<void> | void;
	}

	let { open = $bindable(), config, onOpenChange, onSaved, onDeleted }: Props = $props();

	const PROVIDER_PRESETS = [
		{
			id: 'aws',
			label: 'AWS S3',
			endpoint: 'https://s3.us-east-1.amazonaws.com',
			region: 'us-east-1',
			forcePathStyle: false
		},
		{
			id: 'r2',
			label: 'Cloudflare R2',
			endpoint: 'https://<account-id>.r2.cloudflarestorage.com',
			region: 'auto',
			forcePathStyle: false
		},
		{
			id: 'b2',
			label: 'Backblaze B2',
			endpoint: 'https://s3.us-west-004.backblazeb2.com',
			region: 'us-west-004',
			forcePathStyle: false
		},
		{
			id: 'minio',
			label: 'MinIO / Garage',
			endpoint: 'http://minio.storage.svc:9000',
			region: 'us-east-1',
			forcePathStyle: true
		}
	] as const;

	let enabled = $state(true);
	let endpoint = $state('');
	let region = $state('us-east-1');
	let bucket = $state('');
	let prefix = $state('miru/backups/');
	let accessKeyId = $state('');
	let secretAccessKey = $state('');
	let forcePathStyle = $state(false);
	let storageMode = $state<'mirror' | 'upload_only'>('mirror');
	let clientEncryption = $state(false);
	let retentionCountInput = $state('');
	let retentionDaysInput = $state('');

	let saving = $state(false);
	let testing = $state(false);
	let formError = $state<string | null>(null);
	let testResult = $state<BackupS3TestResponse | null>(null);

	const envManaged = $derived(config?.envManaged === true);
	const hasSavedCredentials = $derived(config?.hasCredentials === true);
	const encryptionKeyConfigured = $derived(config?.encryptionKeyConfigured === true);

	$effect(() => {
		if (!open) return;
		enabled = config?.configured ? config.enabled : true;
		endpoint = config?.endpoint ?? '';
		region = config?.region ?? 'us-east-1';
		bucket = config?.bucket ?? '';
		prefix = config?.prefix ?? 'miru/backups/';
		accessKeyId = '';
		secretAccessKey = '';
		forcePathStyle = config?.forcePathStyle ?? false;
		storageMode = config?.storageMode === 'upload_only' ? 'upload_only' : 'mirror';
		clientEncryption = config?.clientEncryption ?? false;
		retentionCountInput = config?.retentionCount != null ? String(config.retentionCount) : '';
		retentionDaysInput = config?.retentionDays != null ? String(config.retentionDays) : '';
		formError = null;
		testResult = null;
	});

	function applyPreset(preset: (typeof PROVIDER_PRESETS)[number]) {
		if (envManaged) return;
		endpoint = preset.endpoint;
		region = preset.region;
		forcePathStyle = preset.forcePathStyle;
		testResult = null;
	}

	function parseOptionalRetention(
		raw: unknown,
		label: string,
		min: number,
		max: number
	): { ok: true; value: number | null } | { ok: false; error: string } {
		const trimmed = String(raw ?? '').trim();
		if (trimmed === '') return { ok: true, value: null };
		const parsed = Number.parseInt(trimmed, 10);
		if (!Number.isInteger(parsed) || parsed < min || parsed > max) {
			return { ok: false, error: `${label} must be between ${min} and ${max} (or blank to inherit).` };
		}
		return { ok: true, value: parsed };
	}

	async function handleTestConnection() {
		if (testing) return;
		formError = null;
		testResult = null;
		testing = true;
		try {
			const res = await api
				.POST('/api/v1/admin/backups/s3/test', {
					body: envManaged
						? {}
						: {
								endpoint: endpoint.trim() || null,
								region: region.trim() || null,
								bucket: bucket.trim() || null,
								prefix: prefix.trim(),
								accessKeyId: accessKeyId.trim() || null,
								secretAccessKey: secretAccessKey.trim() || null,
								forcePathStyle
							}
				})
				.then(unwrap);
			testResult = res;
		} catch (err) {
			formError = err instanceof MiruApiError ? err.detail : 'S3 connection test failed.';
		} finally {
			testing = false;
		}
	}

	async function handleSubmit(e: SubmitEvent) {
		e.preventDefault();
		if (envManaged || saving) return;

		formError = null;
		const trimmedEndpoint = endpoint.trim();
		const trimmedBucket = bucket.trim();
		const trimmedRegion = region.trim() || 'us-east-1';
		if (!trimmedEndpoint) {
			formError = 'S3 endpoint URL is required.';
			return;
		}
		if (!trimmedBucket) {
			formError = 'S3 bucket name is required.';
			return;
		}
		if (!hasSavedCredentials && (!accessKeyId.trim() || !secretAccessKey.trim())) {
			formError = 'Access Key ID and Secret Access Key are required.';
			return;
		}
		if (clientEncryption && !encryptionKeyConfigured) {
			formError =
				'Client-side encryption requires BACKUP_S3_ENCRYPTION_KEY or MIRU_ENCRYPTION_KEY (at least 32 characters).';
			return;
		}

		const countParsed = parseOptionalRetention(retentionCountInput, 'S3 retention count', 0, 365);
		if (!countParsed.ok) {
			formError = countParsed.error;
			return;
		}
		const daysParsed = parseOptionalRetention(retentionDaysInput, 'S3 retention days', 0, 3650);
		if (!daysParsed.ok) {
			formError = daysParsed.error;
			return;
		}

		saving = true;
		try {
			const saved = await api
				.PUT('/api/v1/admin/backups/s3', {
					body: {
						enabled,
						endpoint: trimmedEndpoint,
						region: trimmedRegion,
						bucket: trimmedBucket,
						prefix: prefix.trim(),
						accessKeyId: accessKeyId.trim() || null,
						secretAccessKey: secretAccessKey.trim() || null,
						forcePathStyle,
						storageMode,
						clientEncryption,
						retentionCount: countParsed.value,
						retentionDays: daysParsed.value
					}
				})
				.then(unwrap);
			await onSaved(saved);
			onOpenChange(false);
		} catch (err) {
			formError = err instanceof MiruApiError ? err.detail : 'Failed to save S3 configuration.';
		} finally {
			saving = false;
		}
	}

	async function handleDeleteConfig(): Promise<string | null> {
		try {
			await api.DELETE('/api/v1/admin/backups/s3').then(unwrap);
			await onDeleted();
			onOpenChange(false);
			return null;
		} catch (err) {
			return err instanceof MiruApiError ? err.detail : 'Failed to remove S3 configuration.';
		}
	}
</script>

<Sheet
	bind:open
	onOpenChange={(next) => {
		if (!saving) onOpenChange(next);
	}}
	title="Off-Site S3 Backup Target"
	description={envManaged
		? 'This S3 target is declared via environment variables and is read-only in the Admin UI.'
		: 'Upload verified SQLite backups to AWS S3, Cloudflare R2, Backblaze B2, MinIO, or Garage.'}
>
	<form class="flex flex-col gap-4" onsubmit={handleSubmit}>
		{#if envManaged}
			<div class="flex flex-wrap items-center gap-2 rounded-lg bg-elevated/60 px-3 py-2 text-xs text-fg-secondary">
				<Tag tone="primary">Env-managed</Tag>
				<span>Modify <code class="font-mono">BACKUP_S3_*</code> environment variables to update these settings.</span>
			</div>
		{/if}

		{#if formError}
			<div
				transition:modalBanner={{ duration: 220 }}
				role="alert"
				class="flex items-start gap-2 rounded-lg bg-danger-soft px-3 py-2 text-xs text-danger"
			>
				<AlertTriangle class="mt-0.5 h-3.5 w-3.5 shrink-0" aria-hidden="true" />
				<span>{formError}</span>
			</div>
		{/if}

		{#if testResult}
			<div
				transition:modalBanner={{ duration: 220 }}
				role="status"
				class={cn(
					'flex items-start gap-2 rounded-lg px-3 py-2 text-xs',
					testResult.ok
						? 'bg-success-soft text-success'
						: 'bg-danger-soft text-danger'
				)}
			>
				{#if testResult.ok}
					<CheckCircle2 class="mt-0.5 h-3.5 w-3.5 shrink-0" aria-hidden="true" />
				{:else}
					<AlertTriangle class="mt-0.5 h-3.5 w-3.5 shrink-0" aria-hidden="true" />
				{/if}
				<div class="min-w-0">
					<div class="font-medium">
						{testResult.message}
						<span class="font-mono tabular-nums">({testResult.latencyMs}ms)</span>
					</div>
					{#if testResult.hint}
						<p class="mt-1 text-xs">{testResult.hint}</p>
					{/if}
				</div>
			</div>
		{/if}

		{#if !envManaged}
			<div class="flex flex-col gap-1.5">
				<span class="font-heading text-xs font-semibold text-fg-primary">Provider quick-fill</span>
				<div class="flex flex-wrap gap-1.5">
					{#each PROVIDER_PRESETS as preset (preset.id)}
						<button
							type="button"
							onclick={() => applyPreset(preset)}
							class={cn(
								'cursor-pointer rounded-md border px-2.5 py-1.5 text-xs transition-colors motion-reduce:transition-none focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring',
								endpoint.trim() === preset.endpoint
									? 'border-cyan bg-cyan-soft font-semibold text-cyan-hi'
									: 'border-border bg-elevated/50 text-fg-secondary hover:border-border-strong hover:text-fg-primary'
							)}
						>
							{preset.label}
						</button>
					{/each}
				</div>
			</div>
		{/if}

		<div class="flex items-center justify-between gap-3 rounded-lg bg-elevated/60 px-3 py-2.5">
			<div class="min-w-0">
				<div class="font-heading text-xs font-semibold text-fg-primary">Enable off-site S3 uploads</div>
				<div class="text-xs text-fg-muted">
					Upload manual and scheduled verified backups to S3 automatically.
				</div>
			</div>
			<Switch.Root
				checked={enabled}
				disabled={envManaged || saving}
				onCheckedChange={(v) => (enabled = v)}
				aria-label="Enable off-site S3 uploads"
				class="relative inline-flex h-5 w-9 shrink-0 cursor-pointer items-center rounded-full border border-border-strong bg-subtle transition-colors motion-reduce:transition-none focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring data-[state=checked]:border-switch-on data-[state=checked]:bg-switch-on disabled:cursor-not-allowed disabled:opacity-50"
			>
				<Switch.Thumb
					class="pointer-events-none block h-3.5 w-3.5 translate-x-0.5 rounded-full bg-white shadow-xs transition-transform duration-200 ease-[var(--ease-out-quart)] motion-reduce:transition-none data-[state=checked]:translate-x-[18px] data-[state=checked]:bg-switch-knob-on"
				/>
			</Switch.Root>
		</div>

		<label class="flex flex-col gap-1.5 text-xs">
			<span class="font-heading font-semibold text-fg-primary">Endpoint URL</span>
			<input
				id="s3-endpoint-input"
				type="url"
				bind:value={endpoint}
				disabled={envManaged || saving}
				placeholder="https://s3.us-east-1.amazonaws.com"
				class="h-9 rounded-lg border border-input-border bg-canvas px-3 font-mono text-xs text-fg-primary placeholder:text-fg-muted focus-visible:outline-2 focus-visible:outline-offset-0 focus-visible:outline-focus-ring disabled:opacity-60"
			/>
		</label>

		<div class="grid gap-3 sm:grid-cols-2">
			<label class="flex flex-col gap-1.5 text-xs">
				<span class="font-heading font-semibold text-fg-primary">Bucket</span>
				<input
					id="s3-bucket-input"
					type="text"
					bind:value={bucket}
					disabled={envManaged || saving}
					placeholder="miru-backups"
					class="h-9 rounded-lg border border-input-border bg-canvas px-3 font-mono text-xs text-fg-primary placeholder:text-fg-muted focus-visible:outline-2 focus-visible:outline-offset-0 focus-visible:outline-focus-ring disabled:opacity-60"
				/>
			</label>
			<label class="flex flex-col gap-1.5 text-xs">
				<span class="font-heading font-semibold text-fg-primary">Region</span>
				<input
					id="s3-region-input"
					type="text"
					bind:value={region}
					disabled={envManaged || saving}
					placeholder="us-east-1 or auto"
					class="h-9 rounded-lg border border-input-border bg-canvas px-3 font-mono text-xs text-fg-primary placeholder:text-fg-muted focus-visible:outline-2 focus-visible:outline-offset-0 focus-visible:outline-focus-ring disabled:opacity-60"
				/>
			</label>
		</div>

		<label class="flex flex-col gap-1.5 text-xs">
			<span class="font-heading font-semibold text-fg-primary">Key prefix</span>
			<input
				id="s3-prefix-input"
				type="text"
				bind:value={prefix}
				disabled={envManaged || saving}
				placeholder="miru/backups/"
				class="h-9 rounded-lg border border-input-border bg-canvas px-3 font-mono text-xs text-fg-primary placeholder:text-fg-muted focus-visible:outline-2 focus-visible:outline-offset-0 focus-visible:outline-focus-ring disabled:opacity-60"
			/>
		</label>

		{#if !envManaged}
			<div class="grid gap-3 sm:grid-cols-2">
				<label class="flex flex-col gap-1.5 text-xs">
					<span class="font-heading font-semibold text-fg-primary">Access Key ID</span>
					<input
						id="s3-access-key-input"
						type="text"
						bind:value={accessKeyId}
						disabled={saving}
						autocomplete="off"
						placeholder={config?.accessKeyIdPreview
							? `Saved (${config.accessKeyIdPreview}) — leave blank to keep`
							: 'AKIA…'}
						class="h-9 rounded-lg border border-input-border bg-canvas px-3 font-mono text-xs text-fg-primary placeholder:text-fg-muted focus-visible:outline-2 focus-visible:outline-offset-0 focus-visible:outline-focus-ring"
					/>
				</label>
				<label class="flex flex-col gap-1.5 text-xs">
					<span class="font-heading font-semibold text-fg-primary">Secret Access Key</span>
					<input
						id="s3-secret-key-input"
						type="password"
						bind:value={secretAccessKey}
						disabled={saving}
						autocomplete="new-password"
						placeholder={hasSavedCredentials
							? 'Saved (write-only) — leave blank to keep'
							: 'Enter secret access key'}
						class="h-9 rounded-lg border border-input-border bg-canvas px-3 font-mono text-xs text-fg-primary placeholder:text-fg-muted focus-visible:outline-2 focus-visible:outline-offset-0 focus-visible:outline-focus-ring"
					/>
				</label>
			</div>
		{:else if config?.accessKeyIdPreview}
			<div class="text-xs text-fg-secondary">
				Access Key ID: <code class="font-mono text-fg-primary">{config.accessKeyIdPreview}</code>
			</div>
		{/if}

		<div class="flex items-center justify-between gap-3 rounded-lg bg-elevated/60 px-3 py-2.5">
			<div class="min-w-0">
				<div class="font-heading text-xs font-semibold text-fg-primary">Force path-style URLs</div>
				<div class="text-xs text-fg-muted">
					Use <code class="font-mono">endpoint/bucket/key</code> (required for MinIO, Garage, Ceph RGW).
				</div>
			</div>
			<Switch.Root
				checked={forcePathStyle}
				disabled={envManaged || saving}
				onCheckedChange={(v) => (forcePathStyle = v)}
				aria-label="Force path-style URLs"
				class="relative inline-flex h-5 w-9 shrink-0 cursor-pointer items-center rounded-full border border-border-strong bg-subtle transition-colors motion-reduce:transition-none focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring data-[state=checked]:border-switch-on data-[state=checked]:bg-switch-on disabled:cursor-not-allowed disabled:opacity-50"
			>
				<Switch.Thumb
					class="pointer-events-none block h-3.5 w-3.5 translate-x-0.5 rounded-full bg-white shadow-xs transition-transform duration-200 ease-[var(--ease-out-quart)] motion-reduce:transition-none data-[state=checked]:translate-x-[18px] data-[state=checked]:bg-switch-knob-on"
				/>
			</Switch.Root>
		</div>

		<div class="flex flex-col gap-1.5 text-xs">
			<span class="font-heading font-semibold text-fg-primary">Storage mode</span>
			<div class="grid grid-cols-2 gap-2">
				<button
					type="button"
					disabled={envManaged || saving}
					onclick={() => (storageMode = 'mirror')}
					class={cn(
						'cursor-pointer rounded-lg border p-2.5 text-left transition-colors motion-reduce:transition-none focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring disabled:cursor-not-allowed disabled:opacity-60',
						storageMode === 'mirror'
							? 'border-cyan bg-cyan-soft text-cyan-hi'
							: 'border-border bg-elevated/40 text-fg-secondary hover:border-border-strong'
					)}
				>
					<div class="font-heading font-semibold">Mirror (Recommended)</div>
					<div class="mt-0.5 text-xs opacity-90">Keep local copy and upload to S3.</div>
				</button>
				<button
					type="button"
					disabled={envManaged || saving}
					onclick={() => (storageMode = 'upload_only')}
					class={cn(
						'cursor-pointer rounded-lg border p-2.5 text-left transition-colors motion-reduce:transition-none focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring disabled:cursor-not-allowed disabled:opacity-60',
						storageMode === 'upload_only'
							? 'border-cyan bg-cyan-soft text-cyan-hi'
							: 'border-border bg-elevated/40 text-fg-secondary hover:border-border-strong'
					)}
				>
					<div class="font-heading font-semibold">Upload only</div>
					<div class="mt-0.5 text-xs opacity-90">Remove local copy after S3 upload succeeds.</div>
				</button>
			</div>
		</div>

		<div class="flex flex-col gap-2 rounded-lg bg-elevated/60 px-3 py-2.5">
			<div class="flex items-center justify-between gap-3">
				<div class="min-w-0">
					<div class="flex items-center gap-1.5 font-heading text-xs font-semibold text-fg-primary">
						<Lock class="h-3.5 w-3.5 text-fg-secondary" aria-hidden="true" />
						<span>Client-side AES-256-GCM encryption</span>
					</div>
					<div class="text-xs text-fg-muted">
						Encrypt archives (<code class="font-mono">.db.gz.enc</code>) before uploading to S3.
					</div>
				</div>
				<Switch.Root
					checked={clientEncryption}
					disabled={envManaged || saving || !encryptionKeyConfigured}
					onCheckedChange={(v) => (clientEncryption = v)}
					aria-label="Enable client-side archive encryption"
					class="relative inline-flex h-5 w-9 shrink-0 cursor-pointer items-center rounded-full border border-border-strong bg-subtle transition-colors motion-reduce:transition-none focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring data-[state=checked]:border-switch-on data-[state=checked]:bg-switch-on disabled:cursor-not-allowed disabled:opacity-50"
				>
					<Switch.Thumb
						class="pointer-events-none block h-3.5 w-3.5 translate-x-0.5 rounded-full bg-white shadow-xs transition-transform duration-200 ease-[var(--ease-out-quart)] motion-reduce:transition-none data-[state=checked]:translate-x-[18px] data-[state=checked]:bg-switch-knob-on"
					/>
				</Switch.Root>
			</div>
			{#if !encryptionKeyConfigured}
				<p class="text-xs text-warning">
					Set <code class="font-mono">BACKUP_S3_ENCRYPTION_KEY</code> or{' '}
					<code class="font-mono">MIRU_ENCRYPTION_KEY</code> (at least 32 characters) to enable
					client-side archive encryption.
				</p>
			{:else if clientEncryption}
				<p class="text-xs text-fg-muted">
					Store your encryption key separately. Decrypt offline with{' '}
					<code class="font-mono">miru backup decrypt &lt;file.db.gz.enc&gt; &lt;out.db.gz&gt;</code>.
				</p>
			{/if}
		</div>

		<div class="grid gap-3 sm:grid-cols-2">
			<label class="flex flex-col gap-1.5 text-xs">
				<span class="font-heading font-semibold text-fg-primary">S3 keep last N scheduled</span>
				<input
					id="s3-retention-count"
					type="number"
					min={0}
					max={365}
					bind:value={retentionCountInput}
					disabled={envManaged || saving}
					placeholder="Inherit local policy"
					class="h-9 rounded-lg border border-input-border bg-canvas px-3 font-mono text-xs text-fg-primary tabular-nums placeholder:text-fg-muted focus-visible:outline-2 focus-visible:outline-offset-0 focus-visible:outline-focus-ring disabled:opacity-60"
				/>
				<span class="text-xs text-fg-muted">Blank = inherit local · 0 = no cap</span>
			</label>
			<label class="flex flex-col gap-1.5 text-xs">
				<span class="font-heading font-semibold text-fg-primary">S3 delete after N days</span>
				<input
					id="s3-retention-days"
					type="number"
					min={0}
					max={3650}
					bind:value={retentionDaysInput}
					disabled={envManaged || saving}
					placeholder="Inherit local policy"
					class="h-9 rounded-lg border border-input-border bg-canvas px-3 font-mono text-xs text-fg-primary tabular-nums placeholder:text-fg-muted focus-visible:outline-2 focus-visible:outline-offset-0 focus-visible:outline-focus-ring disabled:opacity-60"
				/>
				<span class="text-xs text-fg-muted">Blank = inherit local · 0 = no cap</span>
			</label>
		</div>

		<div class="flex flex-wrap items-center justify-between gap-2 border-t border-border pt-3">
			<div class="flex items-center gap-2">
				<Button
					type="button"
					variant="outline"
					size="sm"
					disabled={testing || saving}
					onclick={handleTestConnection}
				>
					{#if testing}
						<Loader2 class="h-3.5 w-3.5 animate-spin motion-reduce:animate-none" aria-hidden="true" />
						<span>Testing…</span>
					{:else}
						<PlugZap class="h-3.5 w-3.5" aria-hidden="true" />
						<span>Test Connection</span>
					{/if}
				</Button>
				{#if !envManaged && config?.configured}
					<ConfirmDestructiveButton
						id="delete-s3-backup-config"
						title="Remove S3 target?"
						description="Remove saved S3 backup credentials and disable off-site uploads. Existing archives already in your bucket will not be deleted."
						confirmLabel="Remove S3 target"
						busyLabel="Removing…"
						triggerLabel="Remove S3 target"
						onconfirm={handleDeleteConfig}
					>
						<Trash2 class="h-3.5 w-3.5" aria-hidden="true" />
					</ConfirmDestructiveButton>
				{/if}
			</div>

			<div class="flex items-center gap-2">
				<Button
					type="button"
					variant="ghost"
					size="sm"
					disabled={saving}
					onclick={() => onOpenChange(false)}
				>
					{envManaged ? 'Close' : 'Cancel'}
				</Button>
				{#if !envManaged}
					<Button type="submit" variant="primary" size="sm" disabled={saving}>
						{#if saving}
							<Loader2 class="h-3.5 w-3.5 animate-spin motion-reduce:animate-none" aria-hidden="true" />
							<span>Saving…</span>
						{:else}
							<span>Save S3 Target</span>
						{/if}
					</Button>
				{/if}
			</div>
		</div>
	</form>
</Sheet>
