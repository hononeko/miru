import type { GuardrailRuleDto } from '$api/types';
import { formatCount } from '$lib/format/numbers';

export interface TrackingIgnoreSummary {
	ignoredCount: number;
	totalCount: number;
	allIgnored: boolean;
	anyIgnored: boolean;
	badgeLabel: string | null;
}

const ANONYMOUS_EXTERNAL_ID_PREFIX = 'client:';

export function isAnonymousExternalUserId(externalUserId: string | null | undefined): boolean {
	return Boolean(externalUserId?.startsWith(ANONYMOUS_EXTERNAL_ID_PREFIX));
}

export function getTrackingIgnoreSummary(
	profiles: ReadonlyArray<{ trackingIgnored?: boolean }>
): TrackingIgnoreSummary {
	const totalCount = profiles.length;
	const ignoredCount = profiles.filter((p) => Boolean(p.trackingIgnored)).length;
	const allIgnored = totalCount > 0 && ignoredCount === totalCount;
	const anyIgnored = ignoredCount > 0;
	const badgeLabel =
		ignoredCount === 0
			? null
			: allIgnored
				? 'Tracking off'
				: `${ignoredCount}/${totalCount} Tracking off`;

	return {
		ignoredCount,
		totalCount,
		allIgnored,
		anyIgnored,
		badgeLabel
	};
}

export function formatGuardrailRuleLabel(rule: GuardrailRuleDto): string {
	const title =
		rule.ruleType === 'TRANSCODE_4K'
			? '4K Video Transcode'
			: rule.ruleType === 'PAUSED_TIMEOUT'
				? 'Paused Stream Timeout'
				: 'Per-User Concurrent Stream Cap';
	const modeLabel = rule.mode === 'ENFORCE' ? 'Enforce' : 'Dry-run warn';
	return `${title} (${modeLabel})`;
}

export function getActiveGuardrailLabels(
	rules: ReadonlyArray<GuardrailRuleDto> | null | undefined
): string[] {
	if (!rules || rules.length === 0) return [];
	return rules
		.filter((rule) => rule.mode === 'WARN' || rule.mode === 'ENFORCE')
		.map(formatGuardrailRuleLabel);
}

export function buildIgnoreTrackingDescription(options: {
	activeStreamCount?: number;
	activeGuardrailLabels?: ReadonlyArray<string>;
}): string {
	const parts: string[] = [];
	const activeCount = options.activeStreamCount ?? 0;
	if (activeCount > 0) {
		parts.push(
			`${formatCount(activeCount, 'active stream', 'active streams')} will be cleared from Live Activity immediately without saving to history.`
		);
	}
	parts.push(
		'Live Activity, playback history, stats, webhooks, and all stream guardrails will be bypassed while tracking is off.'
	);
	const activeGuardrails = options.activeGuardrailLabels ?? [];
	if (activeGuardrails.length > 0) {
		parts.push(`Active guardrails that will be bypassed: ${activeGuardrails.join(', ')}.`);
	}
	parts.push('Existing history is kept. Activity while tracking is off cannot be recovered later.');
	return parts.join(' ');
}

export function formatTrackingToggleNotice(options: {
	label: string;
	serverName?: string | null;
	trackingIgnored: boolean;
	discardedStreamCount?: number;
}): string {
	const target = options.serverName ? `${options.label} on ${options.serverName}` : options.label;
	if (!options.trackingIgnored) {
		return `Resumed live tracking for ${target}.`;
	}
	const discarded = options.discardedStreamCount ?? 0;
	if (discarded > 0) {
		return `Turned off live tracking for ${target} (${formatCount(discarded, 'active stream', 'active streams')} cleared).`;
	}
	return `Turned off live tracking for ${target}.`;
}

export function formatGuardrailsExemptNotice(count: number): string {
	return `${formatCount(count, 'server profile has', 'server profiles have')} tracking off and ${count === 1 ? 'is' : 'are'} exempt from stream guardrails.`;
}

export function sortByServerOrder<
	T extends { serverId: string; serverName?: string | null; username?: string | null }
>(items: ReadonlyArray<T>, orderedServerIds: ReadonlyArray<string>): T[] {
	const orderIndex = new Map<string, number>();
	orderedServerIds.forEach((id, idx) => orderIndex.set(id, idx));
	return [...items].sort((a, b) => {
		const idxA = orderIndex.get(a.serverId) ?? Number.MAX_SAFE_INTEGER;
		const idxB = orderIndex.get(b.serverId) ?? Number.MAX_SAFE_INTEGER;
		if (idxA !== idxB) return idxA - idxB;
		const srvCmp = (a.serverName ?? a.serverId).localeCompare(b.serverName ?? b.serverId);
		if (srvCmp !== 0) return srvCmp;
		return (a.username ?? '').localeCompare(b.username ?? '');
	});
}
