import type { MediaServerSummaryDto } from '$api/types';
import type { BadgeTone } from '$components/ui/badgeTones';

export type ServerStatusKind = 'live' | 'polling' | 'reconnecting' | 'offline' | 'unknown';

export type ServerStatus = {
	kind: ServerStatusKind;
	/** Short label shown next to the server name */
	label: string;
	/** Longer explanation for tooltips and screen readers */
	description: string;
	/** Tailwind class for the status dot */
	dotClass: string;
	/** Tailwind class for the status label text */
	textClass: string;
	/** Semantic badge tone matching StatusBadge / badgeTones */
	tone: BadgeTone;
};

/** Hollow operational-green ring: reachable & healthy (same `--success` hue as Live), shape-coded for timer polling. */
export const POLLING_DOT_CLASS = 'bg-transparent ring-[1.5px] ring-inset ring-success';

const STATUSES: Record<ServerStatusKind, ServerStatus> = {
	live: {
		kind: 'live',
		label: 'Live',
		description: 'Reachable, with real-time updates over WebSocket',
		dotClass: 'bg-success',
		textClass: 'text-success',
		tone: 'success'
	},
	polling: {
		kind: 'polling',
		label: 'Polling',
		description: 'Reachable; Miru checks for changes on a timer because the WebSocket is off or not connected',
		dotClass: POLLING_DOT_CLASS,
		textClass: 'text-success',
		tone: 'accent'
	},
	reconnecting: {
		kind: 'reconnecting',
		label: 'Reconnecting',
		description: 'Reachable; the WebSocket is reconnecting and Miru polls in the meantime',
		dotClass: 'bg-warning',
		textClass: 'text-warning',
		tone: 'warning'
	},
	offline: {
		kind: 'offline',
		label: 'Offline',
		description: 'Miru cannot reach this server',
		dotClass: 'bg-danger',
		textClass: 'text-danger',
		tone: 'danger'
	},
	unknown: {
		kind: 'unknown',
		label: 'Unknown',
		description: 'Miru could not refresh server status, so it may be out of date',
		dotClass: 'bg-fg-muted',
		textClass: 'text-fg-muted',
		tone: 'neutral'
	}
};

const POLLING_ONLY_STATUS: ServerStatus = {
	kind: 'polling',
	label: 'Polling',
	description: 'Reachable; this server does not support real-time updates, so Miru polls on a timer',
	dotClass: POLLING_DOT_CLASS,
	textClass: 'text-success',
	tone: 'accent'
};

/**
 * Maps a media server summary to the status shown in the shell.
 *
 * `stale` is true when the last refresh of `/api/v1/servers` failed, so the summary
 * may no longer describe the server.
 */
export function getServerStatus(
	server: Pick<MediaServerSummaryDto, 'reachable' | 'websocketEnabled' | 'websocketState' | 'capabilities'>,
	options: { stale?: boolean } = {}
): ServerStatus {
	if (options.stale) return STATUSES.unknown;
	if (!server.reachable) return STATUSES.offline;
	if (server.capabilities?.supportsRealtime === false) return POLLING_ONLY_STATUS;
	if (server.websocketEnabled) {
		const state = server.websocketState.trim().toUpperCase();
		if (state === 'CONNECTED') return STATUSES.live;
		if (state === 'CONNECTING' || state === 'RECONNECTING' || state === 'BACKOFF') {
			return STATUSES.reconnecting;
		}
	}
	return STATUSES.polling;
}
