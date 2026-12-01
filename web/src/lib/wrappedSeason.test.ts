import { describe, expect, it } from 'vitest';
import { getWrappedSeasonYear, isWrappedSeason } from './wrappedSeason';

describe('wrappedSeason', () => {
	it('is active from Dec 1 through Jan 7 and inactive the rest of the year', () => {
		expect(isWrappedSeason(new Date(2026, 10, 30))).toBe(false); // Nov 30
		expect(isWrappedSeason(new Date(2026, 11, 1))).toBe(true); // Dec 1
		expect(isWrappedSeason(new Date(2026, 11, 31))).toBe(true); // Dec 31
		expect(isWrappedSeason(new Date(2027, 0, 1))).toBe(true); // Jan 1
		expect(isWrappedSeason(new Date(2027, 0, 7))).toBe(true); // Jan 7
		expect(isWrappedSeason(new Date(2027, 0, 8))).toBe(false); // Jan 8
		expect(isWrappedSeason(new Date(2026, 6, 15))).toBe(false); // Jul 15
	});

	it('spotlights the current year in December and the just-completed year in January', () => {
		expect(getWrappedSeasonYear(new Date(2026, 11, 1))).toBe(2026);
		expect(getWrappedSeasonYear(new Date(2026, 11, 31))).toBe(2026);
		expect(getWrappedSeasonYear(new Date(2027, 0, 1))).toBe(2026);
		expect(getWrappedSeasonYear(new Date(2027, 0, 7))).toBe(2026);
	});
});
