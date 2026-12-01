/**
 * Returns true during Miru's annual Year in Review spotlight window:
 * December 1 through January 7 (inclusive, local calendar).
 */
export function isWrappedSeason(now: Date = new Date()): boolean {
	const month = now.getMonth();
	return month === 11 || (month === 0 && now.getDate() <= 7);
}

/**
 * Returns the review year spotlighted during the Year in Review season:
 * the current year in December, or the just-completed year in January.
 */
export function getWrappedSeasonYear(now: Date = new Date()): number {
	return now.getMonth() === 0 ? now.getFullYear() - 1 : now.getFullYear();
}

/**
 * Returns the default year for Year in Review views:
 * - During Dec 1 – Jan 7: the spotlighted review year (current year in Dec, prior year in Jan 1–7).
 * - Outside Dec 1 – Jan 7: the latest completed year (`now.getFullYear() - 1`), never an incomplete in-progress year.
 */
export function getDefaultWrappedYear(now: Date = new Date()): number {
	return isWrappedSeason(now) ? getWrappedSeasonYear(now) : now.getFullYear() - 1;
}

/**
 * Returns the descending, deduplicated year options for the Year in Review picker:
 * `[anchor, anchor - 1, anchor - 2]` anchored at `getDefaultWrappedYear(now)`,
 * plus `selectedYear` if explicitly deep-linked (e.g. via `?year=`).
 */
export function getWrappedYearOptions(
	selectedYear?: number | null,
	now: Date = new Date()
): number[] {
	const anchor = getDefaultWrappedYear(now);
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
