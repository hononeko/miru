import type { BackupRecordDto, BackupS3ConfigResponse } from '$api/types';
import type { BadgeTone } from '$components/ui/badgeTones';

export const SCHEDULE_PRESETS = [
	{ id: 'daily-03', label: 'Daily at 03:00 UTC', cron: '0 3 * * *' },
	{ id: 'every-12h', label: 'Every 12 hours', cron: '0 */12 * * *' },
	{ id: 'weekly-sun', label: 'Weekly on Sunday at 03:00 UTC', cron: '0 3 * * 0' }
] as const;

export function locationLabel(location: BackupRecordDto['location']): string {
	if (location === 'both') return 'Local + S3';
	if (location === 's3') return 'S3';
	return 'Local';
}

export function locationTone(location: BackupRecordDto['location']): BadgeTone {
	if (location === 'both') return 'success';
	if (location === 's3') return 'primary';
	return 'neutral';
}

export function formatS3RetentionSummary(cfg: BackupS3ConfigResponse): string {
	const parts: string[] = [];
	if (cfg.retentionCount != null) {
		parts.push(cfg.retentionCount === 0 ? 'No count cap' : `Keep last ${cfg.retentionCount}`);
	}
	if (cfg.retentionDays != null) {
		parts.push(cfg.retentionDays === 0 ? 'No age cap' : `${cfg.retentionDays} days`);
	}
	return parts.length > 0 ? parts.join(' / ') : 'Inherits local retention policy';
}

export function describeBackupCron(cron: string): string {
	const preset = SCHEDULE_PRESETS.find((p) => p.cron === cron.trim());
	if (preset) return preset.label;
	const parts = cron.trim().split(/\s+/);
	if (parts.length !== 5) return `${cron} (UTC)`;
	const [min, hour, dom, month, dow] = parts;
	if (dom === '*' && month === '*' && dow === '*' && /^\d+$/.test(min) && /^\d+$/.test(hour)) {
		return `Daily at ${String(Number(hour)).padStart(2, '0')}:${String(Number(min)).padStart(2, '0')} UTC`;
	}
	if (dom === '*' && month === '*' && dow === '*' && /^\d+$/.test(min) && hour.startsWith('*/')) {
		const step = Number(hour.slice(2));
		if (Number.isInteger(step) && step > 0) return `Every ${step} hours (UTC)`;
	}
	return `Cron ${cron} (UTC)`;
}

export function scheduleStatusTone(status: string | null | undefined): BadgeTone {
	switch (status) {
		case 'SUCCEEDED':
			return 'success';
		case 'FAILED':
			return 'danger';
		case 'RUNNING':
			return 'primary';
		case 'CANCELLED':
			return 'warning';
		default:
			return 'neutral';
	}
}

export function formatBackupDurationMs(ms: number | null | undefined): string {
	if (ms == null || ms < 0) return '—';
	if (ms < 1000) return `${Math.round(ms)}ms`;
	const sec = ms / 1000;
	return sec < 60 ? `${sec.toFixed(1)}s` : `${Math.floor(sec / 60)}m ${Math.round(sec % 60)}s`;
}

const IEC_UNIT_MAP: Record<string, string> = {
	KiB: 'KB',
	MiB: 'MB',
	GiB: 'GB',
	TiB: 'TB'
};

/** Normalizes binary IEC unit suffixes (e.g. `2.0 MiB`) in backend job summaries to match `formatBytes` (`2.0 MB`). */
export function normalizeBackupUnitLabels(text: string): string {
	return text.replace(/\b(KiB|MiB|GiB|TiB)\b/g, (unit) => IEC_UNIT_MAP[unit] ?? unit);
}
