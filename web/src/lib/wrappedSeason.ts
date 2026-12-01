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
