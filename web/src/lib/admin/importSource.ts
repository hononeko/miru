export type AdminImportSource =
	| 'server'
	| 'tautulli'
	| 'jellystat'
	| 'tracearr'
	| 'playback-reporting'
	| 'streamystats'
	| 'reconcile';

export function parseAdminImportSource(raw: string | null | undefined): AdminImportSource | null {
	if (!raw) return null;
	const normalized = raw.trim().toLowerCase();
	if (
		normalized === 'server' ||
		normalized === 'tautulli' ||
		normalized === 'jellystat' ||
		normalized === 'tracearr' ||
		normalized === 'playback-reporting' ||
		normalized === 'streamystats' ||
		normalized === 'reconcile'
	) {
		return normalized;
	}
	return null;
}

export function readAdminImportSourceFromUrl(): AdminImportSource | null {
	if (typeof window === 'undefined') return null;
	return parseAdminImportSource(new URLSearchParams(window.location.search).get('source'));
}

export function readAdminImportServerFromUrl(): string | null {
	if (typeof window === 'undefined') return null;
	const value = new URLSearchParams(window.location.search).get('server')?.trim();
	return value ? value : null;
}

export function buildAdminImportUrl(
	source: AdminImportSource,
	serverRef: string | null
): string {
	const params = new URLSearchParams();
	params.set('section', 'import');
	params.set('source', source);
	if (source === 'server' && serverRef?.trim()) {
		params.set('server', serverRef.trim());
	}
	return `${window.location.pathname}?${params.toString()}`;
}
