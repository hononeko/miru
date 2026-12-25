export function formatBytes(bytes: number | null | undefined): string {
	if (!bytes || bytes <= 0) return '0 B';
	const units = ['B', 'KB', 'MB', 'GB', 'TB', 'PB'];
	let idx = 0;
	let value = bytes;
	while (value >= 1024 && idx < units.length - 1) {
		value /= 1024;
		idx++;
	}
	return `${value >= 100 ? value.toFixed(0) : value.toFixed(1)} ${units[idx]}`;
}

/**
 * A statistic's percentage as a label, e.g. a share of plays or an average completion. A value above zero but
 * under 1% reads "<1%", since a figure like 0.1% only suggests precision the stat does not have.
 */
export function formatStatPercent(value: number | null | undefined, decimals = 1): string {
	if (value == null || !Number.isFinite(value) || value <= 0) return `${(0).toFixed(decimals)}%`;
	if (value < 1) return '<1%';
	return `${value.toFixed(decimals)}%`;
}

/** Width of a bar showing a percentage, proportional to it and clamped to 0–100%. */
export function statBarWidth(value: number | null | undefined): string {
	if (value == null || !Number.isFinite(value) || value <= 0) return '0%';
	return `${Math.min(value, 100)}%`;
}

/** GPU-composited scaleX transform value for single-track linear bars inside an overflow-hidden track. */
export function statBarScale(value: number | null | undefined): string {
	if (value == null || !Number.isFinite(value) || value <= 0) return 'scaleX(0)';
	const ratio = Math.min(value, 100) / 100;
	const clamped = Number(Math.max(0.012, ratio).toFixed(4));
	return `scaleX(${clamped})`;
}

export function formatBandwidthKbps(kbps: number | null | undefined): string {
	if (!kbps || kbps <= 0) return '0 Mbps';
	if (kbps >= 1000) return `${(kbps / 1000).toFixed(1)} Mbps`;
	return `${Math.round(kbps)} kbps`;
}

let cachedPluralRules: { locale: string | undefined; rules: Intl.PluralRules } | null = null;

function getPluralRules(locale?: string): Intl.PluralRules {
	if (!cachedPluralRules || cachedPluralRules.locale !== locale) {
		cachedPluralRules = { locale, rules: new Intl.PluralRules(locale) };
	}
	return cachedPluralRules.rules;
}

/** Picks singular or plural form using the active locale's `Intl.PluralRules`. */
export function pluralize(count: number, singular: string, plural: string, locale?: string): string {
	return getPluralRules(locale).select(count) === 'one' ? singular : plural;
}

/** Formats a locale-grouped number with its pluralised noun (e.g. "1 active user", "2 active users"). */
export function formatCount(count: number, singular: string, plural: string, locale?: string): string {
	return `${count.toLocaleString(locale)} ${pluralize(count, singular, plural, locale)}`;
}
