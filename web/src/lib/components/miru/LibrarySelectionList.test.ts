import { cleanup, fireEvent, render, screen, within } from '@testing-library/svelte';
import { afterEach, describe, expect, it, vi } from 'vitest';
import LibrarySelectionList, { type SelectableLibraryItem } from './LibrarySelectionList.svelte';

function makeLibraries(count = 4): SelectableLibraryItem[] {
	const base: SelectableLibraryItem[] = [
		{ sectionKey: '1', title: 'Movies', sectionType: 'movie', itemCount: 120 },
		{ sectionKey: '2', title: '4K Movies', sectionType: 'movie', itemCount: 35 },
		{ sectionKey: '3', title: 'TV Shows', sectionType: 'show', itemCount: 42 },
		{ sectionKey: '4', title: 'Test Empty', sectionType: 'other', itemCount: 0 }
	];
	if (count <= base.length) return base.slice(0, count);
	const extra: SelectableLibraryItem[] = [];
	for (let i = base.length + 1; i <= count; i++) {
		extra.push({
			sectionKey: String(i),
			title: `Extra Library ${i}`,
			sectionType: i % 2 === 0 ? 'artist' : 'photo',
			itemCount: i * 10
		});
	}
	return [...base, ...extra];
}

describe('LibrarySelectionList', () => {
	afterEach(() => {
		cleanup();
	});

	it('groups libraries by media type in canonical order and sorts alphabetically within groups', () => {
		const libraries: SelectableLibraryItem[] = [
			{ sectionKey: 'p1', title: 'Vacation', sectionType: 'photo', itemCount: 50 },
			{ sectionKey: 'm2', title: 'Zeta Films', sectionType: 'movie', itemCount: 10 },
			{ sectionKey: 's1', title: 'Anime', sectionType: 'show', itemCount: 25 },
			{ sectionKey: 'm1', title: 'Action Movies', sectionType: 'movie', itemCount: 80 },
			{ sectionKey: 'a1', title: 'Lossless', sectionType: 'artist', itemCount: 14 }
		];

		render(LibrarySelectionList, {
			libraries,
			excludedKeys: new Set(['s1']),
			serverName: 'Home Plex',
			mode: 'onboarding',
			onChangeExcludedKeys: vi.fn()
		});

		const headers = screen.getAllByTestId('library-group-header');
		expect(headers.map((el) => el.getAttribute('data-group'))).toEqual([
			'movie',
			'show',
			'artist',
			'photo'
		]);
		expect(headers[0].textContent).toContain('Movies');
		expect(headers[0].textContent).toContain('2/2 monitored');
		expect(headers[1].textContent).toContain('TV Shows');
		expect(headers[1].textContent).toContain('0/1 monitored');

		const rows = screen.getAllByTestId('excluded-library-row');
		expect(rows.map((el) => el.getAttribute('data-section-key'))).toEqual(['m1', 'm2', 's1', 'a1', 'p1']);
	});

	it('omits group headers when all libraries share a single media type', () => {
		const libraries: SelectableLibraryItem[] = [
			{ sectionKey: '1', title: 'Movies', sectionType: 'movie', itemCount: 50 },
			{ sectionKey: '2', title: '4K Movies', sectionType: 'movie', itemCount: 12 }
		];

		render(LibrarySelectionList, {
			libraries,
			excludedKeys: new Set<string>(),
			mode: 'onboarding',
			onChangeExcludedKeys: vi.fn()
		});

		expect(screen.queryAllByTestId('library-group-header')).toHaveLength(0);
		expect(screen.getAllByTestId('excluded-library-row')).toHaveLength(2);
	});

	it('supports onboarding bulk actions (Exclude empty, Exclude all, Monitor all) and shows non-blocking 0-monitored warning', async () => {
		const onChange = vi.fn();
		const libraries = makeLibraries(4);

		const rendered = render(LibrarySelectionList, {
			libraries,
			excludedKeys: new Set<string>(),
			serverName: 'Lab Server',
			mode: 'onboarding',
			onChangeExcludedKeys: onChange
		});

		expect(screen.getByText('Empty · 0 items')).toBeTruthy();

		// Exclude empty marks only section '4'
		await fireEvent.click(screen.getByRole('button', { name: 'Exclude empty (1)' }));
		expect(onChange).toHaveBeenLastCalledWith(new Set(['4']));

		// Exclude all marks every library
		await fireEvent.click(screen.getByRole('button', { name: 'Exclude all' }));
		expect(onChange).toHaveBeenLastCalledWith(new Set(['1', '2', '3', '4']));

		// Re-render with all excluded -> shows non-blocking warning and Monitor all button
		await rendered.rerender({
			libraries,
			excludedKeys: new Set(['1', '2', '3', '4']),
			serverName: 'Lab Server',
			mode: 'onboarding',
			onChangeExcludedKeys: onChange
		});

		expect(screen.getByTestId('zero-monitored-warning')).toBeTruthy();
		await fireEvent.click(screen.getByRole('button', { name: 'Monitor all' }));
		expect(onChange).toHaveBeenLastCalledWith(new Set());
	});

	it('shows search filter when more than 6 libraries exist and filters by title or media type', async () => {
		const libraries = makeLibraries(8);

		render(LibrarySelectionList, {
			libraries,
			excludedKeys: new Set<string>(),
			mode: 'onboarding',
			onChangeExcludedKeys: vi.fn()
		});

		const searchInput = screen.getByRole('searchbox', { name: 'Filter libraries' });
		expect(searchInput).toBeTruthy();

		await fireEvent.input(searchInput, { target: { value: 'Music' } });
		const musicRows = screen.getAllByTestId('excluded-library-row');
		expect(musicRows.length).toBeGreaterThan(0);
		expect(screen.getByText(`Showing ${musicRows.length} of 8`)).toBeTruthy();
		for (const row of musicRows) {
			expect(within(row).getByText(/artist/i)).toBeTruthy();
		}

		await fireEvent.input(searchInput, { target: { value: 'does-not-exist' } });
		expect(screen.getByText('No matching libraries')).toBeTruthy();
		await fireEvent.click(screen.getByRole('button', { name: 'Clear filter' }));
		expect(screen.getAllByTestId('excluded-library-row')).toHaveLength(8);
	});

	it('toggles monitoring when clicking anywhere on a row unless disabled', async () => {
		const onChange = vi.fn();
		const libraries = makeLibraries(2);

		const rendered = render(LibrarySelectionList, {
			libraries,
			excludedKeys: new Set<string>(),
			mode: 'manage',
			onChangeExcludedKeys: onChange
		});

		const rows = screen.getAllByTestId('excluded-library-row');
		await fireEvent.click(rows[0]);
		expect(onChange).toHaveBeenCalledTimes(1);
		expect(onChange).toHaveBeenLastCalledWith(new Set([rows[0].getAttribute('data-section-key')]));

		onChange.mockClear();
		await rendered.rerender({
			libraries,
			excludedKeys: new Set<string>(),
			mode: 'manage',
			disabled: true,
			onChangeExcludedKeys: onChange
		});

		await fireEvent.click(rows[0]);
		expect(onChange).not.toHaveBeenCalled();
	});

	it('renders empty state with Retry scan button when onRetry is provided', async () => {
		const onRetry = vi.fn();
		render(LibrarySelectionList, {
			libraries: [],
			excludedKeys: new Set<string>(),
			mode: 'onboarding',
			emptyTitle: 'No libraries found on this server',
			onRetry,
			onChangeExcludedKeys: vi.fn()
		});

		expect(screen.getByText('No libraries found on this server')).toBeTruthy();
		await fireEvent.click(screen.getByRole('button', { name: 'Retry scan' }));
		expect(onRetry).toHaveBeenCalledTimes(1);
	});
});
