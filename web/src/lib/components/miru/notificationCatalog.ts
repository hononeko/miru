import type {
	NotificationDeliveryMode,
	NotificationTopic,
	WebPushDisabledReason
} from '$api/types';
import type { SegmentOption } from '$components/ui/SegmentedControl.svelte';

export interface NotificationTopicMeta {
	readonly title: string;
	readonly description: string;
	readonly helperHint?: string;
	readonly adminPolicyHint?: string;
}

export const NOTIFICATION_TOPIC_META: Record<NotificationTopic, NotificationTopicMeta> = {
	media_requests_pending: {
		title: 'Requests awaiting approval',
		description: 'New media requests that need admin approval before downloading.',
		helperHint: 'Large bursts coalesce automatically into a single summary alert.'
	},
	media_requests_auto_approved: {
		title: 'Auto-approved requests',
		description: 'New media requests approved automatically by Seerr or Silo.',
		helperHint: 'Limit to in-app or turn off if auto-approvals are frequent.'
	},
	media_requests_failed: {
		title: 'Failed requests',
		description: 'Media requests that encountered a download or upstream failure.'
	},
	media_requests_available: {
		title: 'Requested title available',
		description: 'Alerts viewers when a title they requested becomes available to watch.',
		adminPolicyHint: 'Turn off if Seerr or Silo already emails or pushes viewers.'
	},
	media_issues_reported: {
		title: 'Reported playback issues',
		description: 'New playback and media issues reported by viewers.'
	},
	scheduled_tasks_failed: {
		title: 'Scheduled task failures',
		description:
			'Alerts once when an automated background job fails until it recovers, plus manual run failures.'
	},
	backups_failed: {
		title: 'Backup failures',
		description:
			'Alerts once when an automated SQLite backup fails until it recovers, plus manual backup failures.'
	},
	imports_and_reconcile: {
		title: 'Imports & duplicate cleanup',
		description: 'Completion and failure notices for history imports and duplicate reconciliation runs.'
	},
	library_sync: {
		title: 'Library sync',
		description: 'Completion and failure notices for manual and deep library metadata syncs.'
	},
	backups_completed: {
		title: 'Backups completed',
		description: 'Notices when SQLite backups are created, verified, or uploaded to S3.'
	},
	scheduled_tasks_completed: {
		title: 'Manual task completions',
		description: 'In-app completion notices when you trigger a scheduled task manually.'
	}
};

export const NOTIFICATION_MODE_LABELS: Record<NotificationDeliveryMode, string> = {
	off: 'Off',
	in_app: 'In-app',
	in_app_and_push: 'In-app + Push'
};

export const NOTIFICATION_MODE_RANK: Record<NotificationDeliveryMode, number> = {
	off: 0,
	in_app: 1,
	in_app_and_push: 2
};

export function formatDeliveryModeLabel(mode: NotificationDeliveryMode): string {
	return NOTIFICATION_MODE_LABELS[mode];
}

export function buildDeliveryModeOptions(
	supportedModes: ReadonlyArray<NotificationDeliveryMode>,
	ceilingMode?: NotificationDeliveryMode
): ReadonlyArray<SegmentOption<NotificationDeliveryMode>> {
	const ceilingRank = ceilingMode ? NOTIFICATION_MODE_RANK[ceilingMode] : Number.POSITIVE_INFINITY;
	return supportedModes.map((mode) => {
		const aboveCeiling = NOTIFICATION_MODE_RANK[mode] > ceilingRank;
		return {
			value: mode,
			label: NOTIFICATION_MODE_LABELS[mode],
			...(aboveCeiling
				? {
						disabled: true,
						title: ceilingMode
							? `Limited to ${NOTIFICATION_MODE_LABELS[ceilingMode]} by server policy`
							: undefined
					}
				: {})
		};
	});
}

export function formatWebPushDisabledExplanation(
	reason: WebPushDisabledReason | null | undefined
): string | null {
	switch (reason) {
		case 'admin_policy_disabled':
			return 'Closed-PWA Web Push is paused by server policy. Hidden-tab alerts still work while Miru is open.';
		case 'env_disabled':
			return 'Closed-PWA Web Push is disabled on this server (WEB_PUSH_ENABLED=false). Hidden-tab alerts still work while Miru is open.';
		case 'encryption_key_missing':
			return 'Closed-PWA Web Push requires MIRU_ENCRYPTION_KEY on this server. Hidden-tab alerts still work while Miru is open.';
		default:
			return null;
	}
}
