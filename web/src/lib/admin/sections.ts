import Bell from '@lucide/svelte/icons/bell';
import CalendarClock from '@lucide/svelte/icons/calendar-clock';
import DatabaseBackup from '@lucide/svelte/icons/database-backup';
import KeyRound from '@lucide/svelte/icons/key-round';
import Plug from '@lucide/svelte/icons/plug';
import Server from '@lucide/svelte/icons/server';
import ShieldAlert from '@lucide/svelte/icons/shield-alert';
import Upload from '@lucide/svelte/icons/upload';
import Webhook from '@lucide/svelte/icons/webhook';

export type AdminSectionId =
	| 'servers'
	| 'api-keys'
	| 'guardrails'
	| 'notifications'
	| 'webhooks'
	| 'integrations'
	| 'tasks'
	| 'backups'
	| 'import';

export interface AdminSectionDefinition {
	readonly id: AdminSectionId;
	readonly href: `/admin#${AdminSectionId}`;
	readonly label: string;
	readonly icon: typeof Server;
	readonly requiresNotifications?: boolean;
	readonly requiresIntegrations?: boolean;
}

export const ADMIN_SECTIONS: ReadonlyArray<AdminSectionDefinition> = [
	{ id: 'servers', href: '/admin#servers', label: 'Servers', icon: Server },
	{
		id: 'integrations',
		href: '/admin#integrations',
		label: 'Integrations',
		icon: Plug,
		requiresIntegrations: true
	},
	{ id: 'webhooks', href: '/admin#webhooks', label: 'Webhooks', icon: Webhook },
	{ id: 'api-keys', href: '/admin#api-keys', label: 'API Keys', icon: KeyRound },
	{ id: 'guardrails', href: '/admin#guardrails', label: 'Guardrails', icon: ShieldAlert },
	{
		id: 'notifications',
		href: '/admin#notifications',
		label: 'Notifications',
		icon: Bell,
		requiresNotifications: true
	},
	{ id: 'tasks', href: '/admin#tasks', label: 'Tasks', icon: CalendarClock },
	{ id: 'backups', href: '/admin#backups', label: 'Backups', icon: DatabaseBackup },
	{ id: 'import', href: '/admin#import', label: 'Import', icon: Upload }
];

const VALID_ADMIN_SECTIONS = new Set<string>(ADMIN_SECTIONS.map((section) => section.id));

/** Returns the ordered Admin sections currently visible for the active feature capabilities. */
export function getVisibleAdminSections(options: {
	seerrIntegrationEnabled: boolean;
	hasCapabilityIntegrationServer?: boolean;
	hasMediaRequestServer?: boolean;
	notificationsEnabled?: boolean;
}): ReadonlyArray<AdminSectionDefinition> {
	const showIntegrations =
		options.seerrIntegrationEnabled ||
		Boolean(options.hasCapabilityIntegrationServer) ||
		Boolean(options.hasMediaRequestServer);
	const showNotifications = options.notificationsEnabled !== false;
	return ADMIN_SECTIONS.filter((section) => {
		if (section.requiresNotifications && !showNotifications) return false;
		if (section.requiresIntegrations && !showIntegrations) return false;
		return true;
	});
}

export function parseAdminSection(raw: string | null | undefined): AdminSectionId | null {
	if (!raw) return null;
	const normalized = raw.trim().toLowerCase();
	return VALID_ADMIN_SECTIONS.has(normalized) ? (normalized as AdminSectionId) : null;
}

/**
 * Resolves the active Admin section from `?section=` or `#hash` against the currently visible sections,
 * falling back to `'servers'`.
 */
export function resolveActiveAdminSection(
	url: { searchParams: Pick<URLSearchParams, 'get'>; hash: string },
	options: {
		seerrIntegrationEnabled?: boolean;
		hasCapabilityIntegrationServer?: boolean;
		hasMediaRequestServer?: boolean;
		notificationsEnabled?: boolean;
		liveHash?: string;
	} = {}
): AdminSectionId {
	const visible = getVisibleAdminSections({
		seerrIntegrationEnabled: options.seerrIntegrationEnabled ?? true,
		hasCapabilityIntegrationServer: options.hasCapabilityIntegrationServer ?? false,
		hasMediaRequestServer: options.hasMediaRequestServer ?? false,
		notificationsEnabled: options.notificationsEnabled ?? true
	});
	const fromQuery = parseAdminSection(url.searchParams.get('section'));
	const rawHash = (options.liveHash || url.hash).replace(/^#/, '');
	const fromHash = parseAdminSection(rawHash);
	const candidate = fromQuery ?? fromHash ?? 'servers';
	return visible.some((section) => section.id === candidate) ? candidate : 'servers';
}
