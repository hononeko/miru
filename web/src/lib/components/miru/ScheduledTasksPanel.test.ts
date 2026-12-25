import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api } from '$api/client';
import type { ScheduledJobDto, ScheduledJobRunDto } from '$api/types';
import { DEFAULT_USER_PREFERENCES, preferencesStore } from '$stores/preferences.svelte';
import ScheduledTasksPanel from './ScheduledTasksPanel.svelte';

function makeJobs(): ScheduledJobDto[] {
	return [
		{
			id: 'session_cleanup',
			name: 'Auth Session Cleanup',
			description: 'Removes expired authentication sessions from the database.',
			category: 'maintenance',
			enabled: true,
			cronExpression: '0 * * * *',
			defaultCronExpression: '0 * * * *',
			runOnStartup: false,
			defaultRunOnStartup: false,
			isRunning: false,
			supportsManualRun: true,
			lastRunAtMs: 1_700_000_000_000,
			lastStatus: 'SUCCEEDED',
			lastDurationMs: 145,
			lastSummary: 'Removed 3 expired sessions',
			lastError: null,
			nextRunAtMs: 1_700_003_600_000
		},
		{
			id: 'library_deep_scan',
			name: 'Library Deep Scan',
			description: 'Scans all configured media server libraries.',
			category: 'library',
			enabled: false,
			cronExpression: '0 4 * * *',
			defaultCronExpression: '0 4 * * *',
			runOnStartup: false,
			defaultRunOnStartup: false,
			isRunning: false,
			supportsManualRun: true,
			lastRunAtMs: 1_699_990_000_000,
			lastStatus: 'FAILED',
			lastDurationMs: 4200,
			lastSummary: null,
			lastError: 'Upstream server unreachable',
			nextRunAtMs: null
		}
	];
}

function makeRuns(): ScheduledJobRunDto[] {
	return [
		{
			id: 'run-2',
			jobId: 'session_cleanup',
			triggerType: 'MANUAL',
			startedAtMs: 1_700_000_000_000,
			finishedAtMs: 1_700_000_000_145,
			durationMs: 145,
			status: 'SUCCEEDED',
			summary: 'Removed 3 expired sessions',
			errorDetail: null
		},
		{
			id: 'run-1',
			jobId: 'session_cleanup',
			triggerType: 'CRON',
			startedAtMs: 1_699_996_400_000,
			finishedAtMs: 1_699_996_402_500,
			durationMs: 2500,
			status: 'FAILED',
			summary: null,
			errorDetail: 'Database busy'
		}
	];
}

describe('ScheduledTasksPanel', () => {
	let getSpy: ReturnType<typeof vi.spyOn>;
	let patchSpy: ReturnType<typeof vi.spyOn>;
	let postSpy: ReturnType<typeof vi.spyOn>;

	beforeEach(() => {
		getSpy = vi.spyOn(api, 'GET');
		patchSpy = vi.spyOn(api, 'PATCH');
		postSpy = vi.spyOn(api, 'POST');
	});

	afterEach(() => {
		cleanup();
		vi.restoreAllMocks();
	});

	it('renders scheduled jobs with status badges, human schedule, cron expression, and summary/error', async () => {
		const jobs = [
			...makeJobs(),
			{
				...makeJobs()[0],
				id: 'wrapped_patterns_refresh',
				name: 'Wrapped Patterns Refresh',
				description: 'Pre-warms current-year Personal Wrapped pattern snapshots.',
				category: 'analytics',
				cronExpression: '0 12 30 11 *',
				defaultCronExpression: '0 12 30 11 *',
				lastSummary: 'Refreshed 2 personal wrapped snapshots'
			},
			{
				...makeJobs()[0],
				id: 'library_hygiene_alerts',
				name: 'Library Hygiene Alerts',
				description: 'Emits stale media digests per library.',
				category: 'library',
				enabled: false,
				cronExpression: '0 5 * * 1',
				defaultCronExpression: '0 5 * * 1',
				lastRunAtMs: null,
				lastStatus: null,
				lastDurationMs: null,
				lastSummary: null,
				nextRunAtMs: null
			}
		];
		getSpy.mockResolvedValue({
			data: { jobs },
			error: undefined,
			response: new Response(null, { status: 200 })
		} as never);

		render(ScheduledTasksPanel);

		await waitFor(() => expect(screen.getByText('Auth Session Cleanup')).toBeTruthy());
		expect(screen.getByText('Library Deep Scan')).toBeTruthy();
		expect(screen.getByText('Wrapped Patterns Refresh')).toBeTruthy();
		expect(screen.getByText('Every hour (UTC)')).toBeTruthy();
		expect(screen.getByText('0 * * * *')).toBeTruthy();
		expect(screen.getByText('Daily at 04:00 UTC')).toBeTruthy();
		expect(screen.getByText('Yearly on Nov 30 at 12:00 UTC')).toBeTruthy();
		expect(screen.getByText('0 12 30 11 *')).toBeTruthy();
		expect(screen.getByText('Library Hygiene Alerts')).toBeTruthy();
		expect(screen.getByText('Weekly on Mon at 05:00 UTC')).toBeTruthy();
		expect(screen.getByText('0 5 * * 1')).toBeTruthy();
		expect(screen.getByText('Removed 3 expired sessions')).toBeTruthy();
		expect(screen.getByText('Upstream server unreachable')).toBeTruthy();
		expect(screen.getAllByText('Succeeded').length).toBe(2);
		expect(screen.getAllByText('Paused').length).toBe(2);
	});

	it('toggles job enabled state via PATCH /api/v1/admin/jobs/{id}', async () => {
		const initialJobs = makeJobs();
		getSpy.mockResolvedValue({
			data: { jobs: initialJobs },
			error: undefined,
			response: new Response(null, { status: 200 })
		} as never);
		patchSpy.mockResolvedValue({
			data: { ...initialJobs[0], enabled: false, nextRunAtMs: null },
			error: undefined,
			response: new Response(null, { status: 200 })
		} as never);

		render(ScheduledTasksPanel);

		await waitFor(() => expect(screen.getByText('Auth Session Cleanup')).toBeTruthy());
		const toggle = screen.getByRole('switch', { name: 'Enable Auth Session Cleanup' });
		expect(toggle.getAttribute('aria-checked')).toBe('true');

		await fireEvent.click(toggle);

		await waitFor(() => expect(patchSpy).toHaveBeenCalledTimes(1));
		expect(patchSpy).toHaveBeenCalledWith('/api/v1/admin/jobs/{id}', {
			params: { path: { id: 'session_cleanup' } },
			body: { enabled: false }
		});
		await waitFor(() => expect(screen.getByRole('status').textContent).toContain('disabled'));
	});

	it('triggers a manual run via POST /api/v1/admin/jobs/{id}/run and refreshes jobs', async () => {
		const initialJobs = makeJobs();
		getSpy.mockResolvedValue({
			data: { jobs: initialJobs },
			error: undefined,
			response: new Response(null, { status: 200 })
		} as never);
		postSpy.mockResolvedValue({
			data: {
				id: 'run-new',
				jobId: 'session_cleanup',
				triggerType: 'MANUAL',
				startedAtMs: 1_700_001_000_000,
				finishedAtMs: 1_700_001_000_080,
				durationMs: 80,
				status: 'SUCCEEDED',
				summary: 'Removed 1 expired session',
				errorDetail: null
			},
			error: undefined,
			response: new Response(null, { status: 200 })
		} as never);

		render(ScheduledTasksPanel);

		await waitFor(() => expect(screen.getByText('Auth Session Cleanup')).toBeTruthy());
		const listItems = screen.getAllByRole('listitem');
		const runButton = within(listItems[0]).getByRole('button', { name: /Run Now/i });
		await fireEvent.click(runButton);

		await waitFor(() => expect(postSpy).toHaveBeenCalledTimes(1));
		expect(postSpy).toHaveBeenCalledWith('/api/v1/admin/jobs/{id}/run', {
			params: { path: { id: 'session_cleanup' } }
		});
		await waitFor(() =>
			expect(screen.getByRole('status').textContent).toContain('Removed 1 expired session')
		);
		expect(getSpy).toHaveBeenCalledTimes(2);
	});

	it('opens the schedule editor sheet, saves a custom cron expression and run-at-startup toggle, and supports reset to default', async () => {
		const initialJobs = makeJobs();
		getSpy.mockResolvedValue({
			data: { jobs: initialJobs },
			error: undefined,
			response: new Response(null, { status: 200 })
		} as never);
		patchSpy.mockResolvedValueOnce({
			data: { ...initialJobs[0], cronExpression: '*/15 * * * *', runOnStartup: true },
			error: undefined,
			response: new Response(null, { status: 200 })
		} as never);

		render(ScheduledTasksPanel);

		await waitFor(() => expect(screen.getByText('Auth Session Cleanup')).toBeTruthy());
		await fireEvent.click(screen.getByRole('button', { name: 'More actions for Auth Session Cleanup' }));
		await fireEvent.click(await screen.findByRole('menuitem', { name: 'Edit schedule' }));

		const input = await screen.findByLabelText('Cron expression (UTC)');
		await fireEvent.click(screen.getByRole('button', { name: /Every 15m/i }));
		expect((input as HTMLInputElement).value).toBe('*/15 * * * *');
		expect(screen.getByText('Every 15 minutes (UTC)')).toBeTruthy();

		const startupSwitch = screen.getByRole('switch', { name: 'Run at startup' });
		expect(startupSwitch.getAttribute('aria-checked')).toBe('false');
		await fireEvent.click(startupSwitch);
		expect(startupSwitch.getAttribute('aria-checked')).toBe('true');

		await fireEvent.click(screen.getByRole('button', { name: 'Save schedule' }));

		await waitFor(() => expect(patchSpy).toHaveBeenCalledTimes(1));
		expect(patchSpy).toHaveBeenCalledWith('/api/v1/admin/jobs/{id}', {
			params: { path: { id: 'session_cleanup' } },
			body: { cronExpression: '*/15 * * * *', runOnStartup: true }
		});
		await waitFor(() => expect(screen.getByText('Custom schedule')).toBeTruthy());
		expect(screen.getByText('Runs at startup')).toBeTruthy();
	});

	it('opens the run history sheet and displays recent runs', async () => {
		getSpy.mockImplementation(((path: string) => {
			if (path === '/api/v1/admin/jobs') {
				return Promise.resolve({
					data: { jobs: makeJobs() },
					error: undefined,
					response: new Response(null, { status: 200 })
				});
			}
			return Promise.resolve({
				data: { runs: makeRuns(), nextCursor: null, hasMore: false },
				error: undefined,
				response: new Response(null, { status: 200 })
			});
		}) as never);

		render(ScheduledTasksPanel);

		await waitFor(() => expect(screen.getByText('Auth Session Cleanup')).toBeTruthy());
		await fireEvent.click(screen.getByRole('button', { name: 'More actions for Auth Session Cleanup' }));
		await fireEvent.click(await screen.findByRole('menuitem', { name: 'View run history' }));

		await waitFor(() => expect(screen.getByText('Database busy')).toBeTruthy());
		expect(getSpy).toHaveBeenCalledWith(
			'/api/v1/admin/jobs/{id}/runs',
			expect.objectContaining({
				params: { path: { id: 'session_cleanup' }, query: { limit: 25 } }
			})
		);
		const historyDialog = screen.getByRole('dialog');
		const sheetBody = historyDialog.querySelector('[data-sheet-body]');
		expect(sheetBody?.className).toContain('miru-overlay-scroll');
		expect(within(historyDialog).getByText('Manual')).toBeTruthy();
		expect(within(historyDialog).getByText('Scheduled')).toBeTruthy();
		expect(within(historyDialog).getByText('145ms')).toBeTruthy();
		expect(within(historyDialog).getByText('2.5s')).toBeTruthy();
		expect(within(historyDialog).queryByRole('button', { name: 'Load more runs' })).toBeNull();
	});

	it('paginates run history via Load more button, inline retry, and IntersectionObserver infinite scroll', async () => {
		const observedCallbacks: Array<(entries: Array<{ isIntersecting: boolean }>) => void> = [];
		const originalIntersectionObserver = globalThis.IntersectionObserver;
		class MockIntersectionObserver {
			constructor(cb: (entries: Array<{ isIntersecting: boolean }>) => void) {
				observedCallbacks.push(cb);
			}
			observe = vi.fn();
			disconnect = vi.fn();
			unobserve = vi.fn();
		}
		globalThis.IntersectionObserver = MockIntersectionObserver as unknown as typeof IntersectionObserver;

		let cursor1Attempts = 0;
		getSpy.mockImplementation(((path: string, init?: { params?: { query?: { cursor?: string; limit?: number } } }) => {
			if (path === '/api/v1/admin/jobs') {
				return Promise.resolve({
					data: { jobs: makeJobs() },
					error: undefined,
					response: new Response(null, { status: 200 })
				});
			}
			const cursor = init?.params?.query?.cursor;
			if (!cursor) {
				return Promise.resolve({
					data: { runs: makeRuns(), nextCursor: 'cursor-1', hasMore: true },
					error: undefined,
					response: new Response(null, { status: 200 })
				});
			}
			if (cursor === 'cursor-1') {
				cursor1Attempts += 1;
				if (cursor1Attempts === 1) {
					return Promise.resolve({
						data: undefined,
						error: {
							type: 'https://miru.hononeko.app/errors/internal',
							title: 'Internal Server Error',
							status: 500,
							detail: 'Temporary database lock'
						},
						response: new Response(null, { status: 500 })
					});
				}
				return Promise.resolve({
					data: {
						runs: [
							{
								id: 'run-3',
								jobId: 'session_cleanup',
								triggerType: 'CRON',
								startedAtMs: 1_700_000_200_000,
								finishedAtMs: 1_700_000_200_320,
								durationMs: 320,
								status: 'SUCCEEDED',
								summary: 'Page 2 run summary',
								errorDetail: null
							}
						],
						nextCursor: 'cursor-2',
						hasMore: true
					},
					error: undefined,
					response: new Response(null, { status: 200 })
				});
			}
			if (cursor === 'cursor-2') {
				return Promise.resolve({
					data: {
						runs: [
							{
								id: 'run-4',
								jobId: 'session_cleanup',
								triggerType: 'STARTUP',
								startedAtMs: 1_700_000_100_000,
								finishedAtMs: 1_700_000_100_120,
								durationMs: 120,
								status: 'SUCCEEDED',
								summary: 'Page 3 oldest run',
								errorDetail: null
							}
						],
						nextCursor: null,
						hasMore: false
					},
					error: undefined,
					response: new Response(null, { status: 200 })
				});
			}
			throw new Error(`Unexpected cursor ${cursor}`);
		}) as never);

		try {
			render(ScheduledTasksPanel);

			await waitFor(() => expect(screen.getByText('Auth Session Cleanup')).toBeTruthy());
			await fireEvent.click(screen.getByRole('button', { name: 'More actions for Auth Session Cleanup' }));
			await fireEvent.click(await screen.findByRole('menuitem', { name: 'View run history' }));

			await waitFor(() => expect(screen.getByText('Database busy')).toBeTruthy());
			const historyDialog = screen.getByRole('dialog');
			const loadMoreBtn = within(historyDialog).getByRole('button', { name: 'Load more runs' });

			// First attempt fails -> inline retry shown, existing runs preserved
			await fireEvent.click(loadMoreBtn);
			await waitFor(() => expect(within(historyDialog).getByText('Temporary database lock')).toBeTruthy());
			expect(within(historyDialog).getByText('Database busy')).toBeTruthy();

			// Retry loads page 2
			await fireEvent.click(within(historyDialog).getByRole('button', { name: 'Retry' }));
			await waitFor(() => expect(within(historyDialog).getByText('Page 2 run summary')).toBeTruthy());
			expect(getSpy).toHaveBeenCalledWith(
				'/api/v1/admin/jobs/{id}/runs',
				expect.objectContaining({
					params: { path: { id: 'session_cleanup' }, query: { limit: 25, cursor: 'cursor-1' } }
				})
			);

			// IntersectionObserver loads page 3 automatically and hides Load more button
			await waitFor(() => expect(observedCallbacks.length).toBeGreaterThan(0));
			observedCallbacks.at(-1)?.([{ isIntersecting: true }]);

			await waitFor(() => expect(within(historyDialog).getByText('Page 3 oldest run')).toBeTruthy());
			expect(getSpy).toHaveBeenCalledWith(
				'/api/v1/admin/jobs/{id}/runs',
				expect.objectContaining({
					params: { path: { id: 'session_cleanup' }, query: { limit: 25, cursor: 'cursor-2' } }
				})
			);
			expect(within(historyDialog).queryByRole('button', { name: 'Load more runs' })).toBeNull();
		} finally {
			globalThis.IntersectionObserver = originalIntersectionObserver;
		}
	});

	it('renders a calm skeleton list while loading and includes focus-ring and reduced-motion classes on the enable switch', async () => {
		let resolveJobs: ((value: unknown) => void) | undefined;
		getSpy.mockReturnValue(
			new Promise((resolve) => {
				resolveJobs = resolve;
			}) as never
		);

		render(ScheduledTasksPanel);

		expect(screen.getByTestId('scheduled-tasks-skeleton')).toBeTruthy();
		expect(screen.getByText('Loading scheduled tasks…')).toBeTruthy();

		resolveJobs?.({
			data: { jobs: makeJobs() },
			error: undefined,
			response: new Response(null, { status: 200 })
		});

		await waitFor(() => expect(screen.getByText('Auth Session Cleanup')).toBeTruthy());
		expect(screen.queryByTestId('scheduled-tasks-skeleton')).toBeNull();

		const toggle = screen.getByRole('switch', { name: 'Enable Auth Session Cleanup' });
		expect(toggle.className).toContain('focus-visible:outline-focus-ring');
		expect(toggle.className).toContain('motion-reduce:transition-none');
	});

	it('shows an error alert when loading scheduled tasks fails', async () => {
		getSpy.mockResolvedValue({
			data: undefined,
			error: {
				type: 'https://miru.hononeko.app/errors/internal',
				title: 'Internal Server Error',
				status: 500,
				detail: 'Scheduler storage unavailable'
			},
			response: new Response(null, { status: 500 })
		} as never);

		render(ScheduledTasksPanel);

		await waitFor(() => expect(screen.getByRole('alert').textContent).toContain('Scheduler storage unavailable'));
	});

	it('keeps cron schedule in UTC while rendering Next run in the user’s configured timezone', async () => {
		preferencesStore.prefs = {
			...DEFAULT_USER_PREFERENCES,
			dateFormat: 'iso',
			timeFormat: '24h',
			timeZone: 'Asia/Tokyo'
		};
		const jobs = makeJobs();
		// 2026-11-20 23:00 UTC -> 2026-11-21 08:00 JST (GMT+9)
		jobs[0] = {
			...jobs[0],
			cronExpression: '0 23 * * *',
			nextRunAtMs: Date.UTC(2026, 10, 20, 23, 0, 0)
		};
		getSpy.mockResolvedValue({
			data: { jobs },
			error: undefined,
			response: new Response(null, { status: 200 })
		} as never);

		render(ScheduledTasksPanel);

		await waitFor(() => expect(screen.getByText('Auth Session Cleanup')).toBeTruthy());
		expect(screen.getByText('Daily at 23:00 UTC')).toBeTruthy();
		expect(screen.getByText('2026-11-21 08:00')).toBeTruthy();
		expect(screen.getByText(/^(JST|GMT\+9)$/)).toBeTruthy();
		preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES };
	});

	it('filters tasks by category and marks no-op succeeded runs as Skipped', async () => {
		const jobs = [
			...makeJobs(),
			{
				...makeJobs()[0],
				id: 'noop_sync',
				name: 'Library Metadata Sync',
				category: 'library',
				lastStatus: 'SUCCEEDED' as const,
				lastSummary: 'No configured media servers with libraries to sync'
			}
		];
		getSpy.mockResolvedValue({
			data: { jobs },
			error: undefined,
			response: new Response(null, { status: 200 })
		} as never);

		render(ScheduledTasksPanel);

		await waitFor(() => expect(screen.getByText('Library Metadata Sync')).toBeTruthy());
		expect(screen.getByText('Skipped')).toBeTruthy();

		const filterBar = screen.getByTestId('tasks-category-filter');
		await fireEvent.click(within(filterBar).getByRole('button', { name: /Library/i }));

		expect(screen.queryByText('Auth Session Cleanup')).toBeNull();
		expect(screen.getByText('Library Deep Scan')).toBeTruthy();
		expect(screen.getByText('Library Metadata Sync')).toBeTruthy();

		await fireEvent.click(within(filterBar).getByRole('button', { name: /All/i }));
		expect(screen.getByText('Auth Session Cleanup')).toBeTruthy();
	});
});
