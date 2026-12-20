import { describe, expect, it } from 'vitest';
import {
	getDefaultWrappedYear,
	getWrappedSeasonYear,
	getWrappedYearOptions,
	isWrappedSeason
} from './wrappedSeason';

describe('wrappedSeason', () => {
	it('is active from Dec 1 through Jan 7 and inactive the rest of the year', () => {
		expect(isWrappedSeason(new Date(2026, 10, 30))).toBe(false); // Nov 30
		expect(isWrappedSeason(new Date(2026, 11, 1))).toBe(true); // Dec 1
		expect(isWrappedSeason(new Date(2026, 11, 31))).toBe(true); // Dec 31
		expect(isWrappedSeason(new Date(2027, 0, 1))).toBe(true); // Jan 1
		expect(isWrappedSeason(new Date(2027, 0, 7))).toBe(true); // Jan 7
		expect(isWrappedSeason(new Date(2027, 0, 8))).toBe(false); // Jan 8
		expect(isWrappedSeason(new Date(2026, 3, 15))).toBe(false); // Apr 15
		expect(isWrappedSeason(new Date(2026, 6, 15))).toBe(false); // Jul 15
		expect(isWrappedSeason(new Date(2026, 9, 20))).toBe(false); // Oct 20
	});

	it('spotlights the current year in December and the just-completed year in January', () => {
		expect(getWrappedSeasonYear(new Date(2026, 11, 1))).toBe(2026);
		expect(getWrappedSeasonYear(new Date(2026, 11, 31))).toBe(2026);
		expect(getWrappedSeasonYear(new Date(2027, 0, 1))).toBe(2026);
		expect(getWrappedSeasonYear(new Date(2027, 0, 7))).toBe(2026);
	});

	it('defaults Year in Review to the spotlighted year during Dec 1–Jan 7 and the latest completed year otherwise', () => {
		expect(getDefaultWrappedYear(new Date(2026, 11, 1))).toBe(2026); // Dec 1
		expect(getDefaultWrappedYear(new Date(2026, 11, 31))).toBe(2026); // Dec 31
		expect(getDefaultWrappedYear(new Date(2027, 0, 1))).toBe(2026); // Jan 1
		expect(getDefaultWrappedYear(new Date(2027, 0, 7))).toBe(2026); // Jan 7
		expect(getDefaultWrappedYear(new Date(2027, 0, 8))).toBe(2026); // Jan 8
		expect(getDefaultWrappedYear(new Date(2026, 3, 15))).toBe(2025); // Apr 15
		expect(getDefaultWrappedYear(new Date(2026, 9, 20))).toBe(2025); // Oct 20
	});

	it('omits the incomplete current year from picker options outside Dec 1–Jan 7 unless explicitly deep-linked', () => {
		// In-season (Dec 1)
		expect(getWrappedYearOptions(2026, new Date(2026, 11, 1))).toEqual([2026, 2025, 2024]);
		// In-season (Jan 7)
		expect(getWrappedYearOptions(2026, new Date(2027, 0, 7))).toEqual([2026, 2025, 2024]);
		// Off-season (Jan 8): omits 2027
		expect(getWrappedYearOptions(2026, new Date(2027, 0, 8))).toEqual([2026, 2025, 2024]);
		// Off-season (Apr 15): omits incomplete 2026
		expect(getWrappedYearOptions(2025, new Date(2026, 3, 15))).toEqual([2025, 2024, 2023]);
		// Off-season (Oct 20) with explicit ?year=2026 deep-link: includes 2026 sorted descending
		expect(getWrappedYearOptions(2026, new Date(2026, 9, 20))).toEqual([2026, 2025, 2024, 2023]);
		// Off-season with historical ?year=2020 deep-link: appends sorted descending and deduplicated
		expect(getWrappedYearOptions(2020, new Date(2026, 3, 15))).toEqual([2025, 2024, 2023, 2020]);
		// Pinned deep-linked year stays in picker options even after switching selectedYear
		expect(getWrappedYearOptions(2025, new Date(2026, 11, 15), null, [2022])).toEqual([
			2026, 2025, 2024, 2022
		]);
	});

	it('evaluates season boundaries and default year in an explicit IANA timezone', () => {
		// 2026-11-30 23:30 UTC is Nov 30 in UTC, but Dec 1 in Europe/Berlin (+01:00)
		const nov30LateUtc = new Date(Date.UTC(2026, 10, 30, 23, 30, 0));
		expect(isWrappedSeason(nov30LateUtc, 'UTC')).toBe(false);
		expect(isWrappedSeason(nov30LateUtc, 'Europe/Berlin')).toBe(true);
		expect(getDefaultWrappedYear(nov30LateUtc, 'UTC')).toBe(2025);
		expect(getDefaultWrappedYear(nov30LateUtc, 'Europe/Berlin')).toBe(2026);

		// 2027-01-07 23:30 UTC is Jan 7 in UTC (still season), but Jan 8 in Europe/Berlin (ended)
		const jan7LateUtc = new Date(Date.UTC(2027, 0, 7, 23, 30, 0));
		expect(isWrappedSeason(jan7LateUtc, 'UTC')).toBe(true);
		expect(isWrappedSeason(jan7LateUtc, 'Europe/Berlin')).toBe(false);
	});
});
