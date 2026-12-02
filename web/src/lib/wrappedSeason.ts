import { getZonedDateTimeParts } from '$lib/utils';

/**
 * Returns true during Miru's annual Year in Review spotlight window:
 * December 1 through January 7 (inclusive, in `timeZone` or browser local calendar).
 */
export function isWrappedSeason(now: Date = new Date(), timeZone?: string | null): boolean {
	const parts = getZonedDateTimeParts(now.getTime(), timeZone);
	return parts.month === 12 || (parts.month === 1 && parts.day <= 7);
}

/**
 * Returns the review year spotlighted during the Year in Review season:
 * the current year in December, or the just-completed year in January.
 */
export function getWrappedSeasonYear(now: Date = new Date(), timeZone?: string | null): number {
	const parts = getZonedDateTimeParts(now.getTime(), timeZone);
	return parts.month === 1 ? parts.year - 1 : parts.year;
}

/**
 * Returns the default year for Year in Review views:
 * - During Dec 1 – Jan 7: the spotlighted review year (current year in Dec, prior year in Jan 1–7).
 * - Outside Dec 1 – Jan 7: the latest completed year (`year - 1`), never an incomplete in-progress year.
 */
export function getDefaultWrappedYear(now: Date = new Date(), timeZone?: string | null): number {
	const parts = getZonedDateTimeParts(now.getTime(), timeZone);
	return isWrappedSeason(now, timeZone) ? getWrappedSeasonYear(now, timeZone) : parts.year - 1;
}

/**
 * Returns the descending, deduplicated year options for the Year in Review picker:
 * `[anchor, anchor - 1, anchor - 2]` anchored at `getDefaultWrappedYear(now, timeZone)`,
 * plus `selectedYear` if explicitly deep-linked (e.g. via `?year=`).
 */
export function getWrappedYearOptions(
	selectedYear?: number | null,
	now: Date = new Date(),
	timeZone?: string | null
): number[] {
	const anchor = getDefaultWrappedYear(now, timeZone);
	const set = new Set<number>([anchor, anchor - 1, anchor - 2]);
	if (
		typeof selectedYear === 'number' &&
		Number.isInteger(selectedYear) &&
		selectedYear >= 1970 &&
		selectedYear <= 2100
	) {
		set.add(selectedYear);
	}
	return Array.from(set).sort((a, b) => b - a);
}

/**
 * Returns true when `year` is strictly before the current calendar year in `timeZone`
 * (immutable historical Wrapped year that can safely use an opt-in `staleTimeMs`).
 */
export function isCompletedWrappedYear(
	year: number,
	now: Date = new Date(),
	timeZone?: string | null
): boolean {
	return year < getZonedDateTimeParts(now.getTime(), timeZone).year;
}
