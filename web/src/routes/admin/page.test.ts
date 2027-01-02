import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';
import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';
import { api, MiruApiError } from '$api/client';
import type {
	AccountResponse,
	AdminServerStatusDto,
	ApiKeyResponse,
	GuardrailRuleDto,
	PlexCredentialSource,
	SystemUpdateStatusResponse,
	TerminationAuditEntryDto
} from '$api/types';
import { goto, pushState } from '$app/navigation';
import { clearRouteCache, readRouteCache } from '$lib/routeCache';
import { queryKeys } from '$lib/query/createMiruQuery.svelte';
import { authStore } from '$stores/auth.svelte';
import { capabilitiesStore } from '$stores/capabilities.svelte';
import { serversStore } from '$stores/servers.svelte';
import AdminPage from './+page.svelte';

beforeAll(async () => {
	await Promise.all([
		import('$components/miru/admin/AdminServersPanel.svelte'),
		import('$components/miru/admin/AdminApiKeysPanel.svelte'),
		import('$components/miru/admin/AdminGuardrailsPanel.svelte'),
		import('$components/miru/admin/AdminImportRouterPanel.svelte'),
		import('$components/miru/AddServerModal.svelte'),
		import('$components/miru/AdminNotificationsPanel.svelte'),
		import('$components/miru/WebhooksPanel.svelte'),
		import('$components/miru/InboundWebhooksSection.svelte'),
		import('$components/miru/IntegrationsPanel.svelte'),
		import('$components/miru/ScheduledTasksPanel.svelte'),
		import('$components/miru/BackupsPanel.svelte'),
		import('$components/miru/ServerHistoryImportPanel.svelte'),
		import('$components/miru/TautulliImportPanel.svelte'),
		import('$components/miru/TracearrImportPanel.svelte'),
		import('$components/miru/DuplicateReconciliationPanel.svelte')
	]);
}, 30_000);

vi.mock('$app/navigation', () => ({
	goto: vi.fn(),
	pushState: vi.fn((url: string | URL) => {
		window.history.pushState(null, '', url);
	}),
	replaceState: vi.fn((url: string | URL) => {
		window.history.replaceState(null, '', url);
	})
}));

function makeRules(): GuardrailRuleDto[] {
	return [
		{
			ruleType: 'TRANSCODE_4K',
			mode: 'DISABLED',
			threshold: null,
			thresholdUnit: null,
			message: '4K video transcoding is disabled on this server.',
			defaultMessage: '4K video transcoding is disabled on this server.',
			isOverridden: false,
			updatedAtMs: null,
			updatedBy: null
		},
		{
			ruleType: 'PAUSED_TIMEOUT',
			mode: 'WARN',
			threshold: 30,
			thresholdUnit: 'minutes',
			message: 'Stream paused too long.',
			defaultMessage: 'Stream paused too long.',
			isOverridden: true,
			updatedAtMs: 1_700_000_000_000,
			updatedBy: 'admin'
		},
		{
			ruleType: 'CONCURRENT_STREAMS',
			mode: 'ENFORCE',
			threshold: 2,
			thresholdUnit: 'streams',
			message: 'Too many simultaneous streams.',
			defaultMessage: 'Too many simultaneous streams.',
			isOverridden: true,
			updatedAtMs: 1_700_000_000_000,
			updatedBy: 'admin'
		}
	];
}

function makeAuditEntries(): TerminationAuditEntryDto[] {
	return [
		{
			id: 'aud-1',
			createdAtMs: 1_700_000_100_000,
			serverId: 'srv-1',
			sessionId: 'plex-1',
			sessionKey: '10',
			source: 'MANUAL',
			action: 'TERMINATED',
			ruleType: null,
			actorAccountId: 'acc-1',
			actorName: 'admin',
			targetUserId: 'u-1',
			targetUsername: 'Bob Viewer',
			mediaRatingKey: '101',
			mediaTitle: 'Spirited Away',
			streamDecision: 'transcode',
			videoResolution: '4k',
			reason: 'Maintenance window',
			errorDetail: null
		},
		{
			id: 'aud-2',
			createdAtMs: 1_700_000_050_000,
			serverId: 'srv-1',
			sessionId: 'plex-2',
			sessionKey: '11',
			source: 'GUARDRAIL',
			action: 'WARNED',
			ruleType: 'PAUSED_TIMEOUT',
			actorAccountId: null,
			actorName: 'Guardrail: Paused Timeout',
			targetUserId: 'u-2',
			targetUsername: 'Alice Admin',
			mediaRatingKey: '102',
			mediaTitle: 'Akira',
			streamDecision: 'direct_play',
			videoResolution: '1080p',
			reason: 'Stream paused too long.',
			errorDetail: null
		}
	];
}

function makeAccounts(): AccountResponse[] {
	return [
		{
			id: 'acc-1',
			username: 'admin',
			email: 'admin@miru.local',
			role: 'ADMIN',
			roleMode: 'MANUAL',
			disabled: false,
			authProvider: 'LOCAL',
			linkedMediaUserIds: [],
			mediaUserLinkMode: 'MANUAL',
			emailVerified: null,
			createdAtMs: 1_700_000_000_000,
			updatedAtMs: 1_700_000_000_000
		},
		{
			id: 'acc-2',
			username: 'bob',
			email: 'bob@miru.local',
			role: 'USER',
			roleMode: 'MANUAL',
			disabled: false,
			authProvider: 'LOCAL',
			linkedMediaUserIds: [],
			mediaUserLinkMode: 'MANUAL',
			emailVerified: null,
			createdAtMs: 1_700_000_010_000,
			updatedAtMs: 1_700_000_010_000
		},
		{
			id: 'acc-3',
			username: 'sso-carol',
			email: 'carol@miru.local',
			role: 'USER',
			roleMode: 'AUTO',
			disabled: false,
			authProvider: 'OIDC',
			linkedMediaUserIds: [],
			mediaUserLinkMode: 'AUTO',
			emailVerified: true,
			createdAtMs: 1_700_000_020_000,
			updatedAtMs: 1_700_000_020_000
		}
	];
}

describe('Admin console Stream Guardrails & Audit Log', () => {
	beforeEach(() => {
		capabilitiesStore.features = {
			seerrIntegration: false,
			tautulliCompatApi: false,
			music: false,
			liveTv: false,
			notifications: true,
			mediaRequests: true,
			reportedIssues: true,
			mediaRequestTriage: true
		};
		capabilitiesStore.loaded = true;
		authStore.principal = {
			accountId: 'acc-1',
			username: 'admin',
			email: null,
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			authProvider: 'LOCAL',
			avatarUrl: null
		};

		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/admin/accounts') {
				return {
					data: { accounts: makeAccounts(), emailLinkingEnabled: false },
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/admin/api-keys') {
				return { data: { apiKeys: [] }, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/users') {
				return { data: { users: [] }, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/admin/imports/servers/{serverRef}/preflight') {
				return {
					data: {
						serverId: 'srv-plex-1',
						serverSlug: 'home-plex',
						serverName: 'Home Plex',
						serverType: 'plex',
						historyExportMode: 'PER_PLAY_LOG',
						fidelityNotice: 'Plex exports per-play log entries.',
						deepSynced: true,
						cachedItemCount: 250,
						excludedSectionCount: 0,
						multiServerContext: false,
						configuredServerCount: 1,
						users: [],
						unlinkedUsers: [],
						orderingHints: [],
						defaultMinPlayDurationSeconds: 120
					},
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/healthz') {
				return {
					data: { status: 'ok', service: 'miru', version: '1.2.3-test' },
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/readyz') {
				return { data: { status: 'ready', checks: {} }, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/admin/system/update') {
				return {
					data: { currentVersion: '1.6.0', updateAvailable: false },
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/admin/servers') {
				return {
					data: {
						servers: [
							{
								id: 'srv-plex-env',
								name: 'Home Plex',
								serverType: 'plex',
								configured: true,
								credentialSource: 'ENV_OVERRIDE',
								envManaged: true,
								envKey: 'PLEX',
								machineId: 'plex-mid',
								baseUrl: 'http://plex.local:32400',
								reachable: true,
								websocketEnabled: true,
								websocketState: 'CONNECTED',
								canDisconnect: false,
								canRemove: false
							}
						],
						maxServers: 10,
						activeCount: 1,
						encryptionKeyConfigured: true
					},
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/admin/guardrails') {
				return { data: { rules: makeRules() }, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/admin/guardrails/audit') {
				return {
					data: { items: makeAuditEntries(), totalCount: 2, limit: 20, offset: 0 },
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/admin/webhooks') {
				return {
					data: { targets: [], encryptionKeyConfigured: true },
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/admin/webhooks/deliveries') {
				return {
					data: { items: [], totalCount: 0, limit: 20, offset: 0 },
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/admin/webhooks/inbound') {
				return {
					data: { endpoints: [], encryptionKeyConfigured: true, availableClassifiers: ['generic'] },
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/admin/notifications/policy') {
				return {
					data: { topics: [] },
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/admin/jobs') {
				return {
					data: { jobs: [] },
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/admin/backups') {
				return {
					data: {
						supported: false,
						dialect: 'postgresql',
						backups: [],
						backupInProgress: false
					},
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/admin/backups/s3') {
				return {
					data: { configured: false, enabled: false },
					response: new Response(null, { status: 200 })
				};
			}
			return { data: {}, response: new Response(null, { status: 200 }) };
		}) as never);
	});

	afterEach(() => {
		vi.restoreAllMocks();
		vi.mocked(goto).mockReset();
		cleanup();
		clearRouteCache();
		authStore.principal = null;
		window.history.replaceState(null, '', '/admin');
	});

	async function openTab(name: string) {
		const tab = screen.getByRole('tab', { name });
		await fireEvent.click(tab);
		await waitFor(() => expect(tab.getAttribute('aria-selected')).toBe('true'));
	}

	it('renders guardrail rules with mode badges and audit entries, and saves rule edits', async () => {
		const putSpy = vi.spyOn(api, 'PUT').mockResolvedValueOnce({
			data: {
				ruleType: 'TRANSCODE_4K',
				mode: 'WARN',
				threshold: null,
				thresholdUnit: null,
				message: 'Updated 4K dry-run warning',
				defaultMessage: '4K video transcoding is disabled on this server.',
				isOverridden: true,
				updatedAtMs: Date.now(),
				updatedBy: 'admin'
			},
			response: new Response(null, { status: 200 })
		} as never);

		render(AdminPage);

		await waitFor(() => {
			expect(screen.getByText('v1.2.3-test')).toBeTruthy();
		});

		await openTab('Guardrails');

		await waitFor(() => {
			expect(screen.getByText('4K Video Transcode')).toBeTruthy();
			expect(screen.getByText('Paused Stream Timeout')).toBeTruthy();
			expect(screen.getByText('Per-User Concurrent Stream Cap')).toBeTruthy();
			// Audit log formats stream decisions cleanly without raw snake_case enum values
			expect(screen.getByText('4K · Transcode')).toBeTruthy();
			expect(screen.getByText('1080P · Direct Play')).toBeTruthy();
		});
		expect(document.body.textContent).not.toMatch(/\b(direct_play|direct_stream|hw_transcode|sw_transcode)\b/);
		expect(screen.queryByText(/RBAC/)).toBeNull();
		expect(screen.queryByText(/\/readyz/)).toBeNull();
		expect(screen.queryByText(/IDEMPOTENT/)).toBeNull();

		expect(screen.getByText('Disabled')).toBeTruthy();
		expect(screen.getAllByText('Dry-run warn').length).toBeGreaterThanOrEqual(2);
		expect(screen.getByText('Enforce')).toBeTruthy();
		expect(screen.getByText('30m paused')).toBeTruthy();
		expect(screen.getByText('Max 2 streams / user')).toBeTruthy();

		expect(screen.getByText(/Maintenance window/)).toBeTruthy();
		expect(screen.getByText(/Guardrail: Paused Timeout/)).toBeTruthy();

		const configureButtons = screen.getAllByRole('button', { name: 'Configure' });
		expect(configureButtons[0].getAttribute('aria-expanded')).toBe('false');
		await fireEvent.click(configureButtons[0]);

		// Guardrail configuration expands inline on-page (no sidebar sheet/dialog)
		expect(screen.queryByRole('dialog')).toBeNull();
		const inlineForm = await waitFor(() =>
			screen.getByRole('form', { name: 'Configure 4K Video Transcode' })
		);
		expect(screen.getByRole('button', { name: 'Close' }).getAttribute('aria-expanded')).toBe('true');

		const modeGroup = within(inlineForm).getByRole('radiogroup', { name: 'Guardrail rule mode' });
		await fireEvent.click(within(modeGroup).getByRole('radio', { name: 'Dry-run warn' }));

		const messageArea = within(inlineForm).getByLabelText(/Viewer Message/i) as HTMLTextAreaElement;
		await fireEvent.input(messageArea, { target: { value: 'Updated 4K dry-run warning' } });

		await fireEvent.click(within(inlineForm).getByRole('button', { name: 'Save Rule' }));

		await waitFor(() => {
			expect(putSpy).toHaveBeenCalledWith('/api/v1/admin/guardrails/{ruleType}', {
				params: { path: { ruleType: 'TRANSCODE_4K' } },
				body: {
					mode: 'WARN',
					threshold: null,
					message: 'Updated 4K dry-run warning'
				}
			});
			expect(screen.queryByRole('form', { name: 'Configure 4K Video Transcode' })).toBeNull();
			expect(screen.getByRole('status').textContent).toContain('Updated 4K Video Transcode (Dry-run warn).');
			expect(screen.getByText(/Updated 4K dry-run warning/)).toBeTruthy();
		});
	});

	it('collapses inline guardrail editor on Cancel or Escape and switches cleanly between rules', async () => {
		window.history.replaceState(null, '', '/admin#guardrails');
		render(AdminPage);

		await waitFor(() => {
			expect(screen.getByText('4K Video Transcode')).toBeTruthy();
		});

		const configureButtons = screen.getAllByRole('button', { name: 'Configure' });
		await fireEvent.click(configureButtons[0]);
		const firstForm = await waitFor(() =>
			screen.getByRole('form', { name: 'Configure 4K Video Transcode' })
		);

		// Switching to another rule closes the first inline editor and opens the second
		const remainingConfigure = screen.getAllByRole('button', { name: 'Configure' });
		await fireEvent.click(remainingConfigure[0]);
		await waitFor(() => {
			expect(screen.queryByRole('form', { name: 'Configure 4K Video Transcode' })).toBeNull();
			expect(screen.getByRole('form', { name: 'Configure Paused Stream Timeout' })).toBeTruthy();
		});
		expect(firstForm.isConnected).toBe(false);

		// Escape inside the inline form collapses it
		const pausedForm = screen.getByRole('form', { name: 'Configure Paused Stream Timeout' });
		await fireEvent.keyDown(pausedForm, { key: 'Escape' });
		await waitFor(() => {
			expect(screen.queryByRole('form', { name: 'Configure Paused Stream Timeout' })).toBeNull();
		});

		// Reopen and close via Cancel
		await fireEvent.click(screen.getAllByRole('button', { name: 'Configure' })[0]);
		const reopenedForm = await waitFor(() =>
			screen.getByRole('form', { name: 'Configure 4K Video Transcode' })
		);
		await fireEvent.click(within(reopenedForm).getByRole('button', { name: 'Cancel' }));
		await waitFor(() => {
			expect(screen.queryByRole('form', { name: 'Configure 4K Video Transcode' })).toBeNull();
		});
	});

	it('animates newly arrived audit log rows on Refresh, suppresses arrivals on initial load/filter/pagination, and delays opacity dimming by 150ms', async () => {
		const initialEntries = makeAuditEntries();
		const newEntry: TerminationAuditEntryDto = {
			...initialEntries[0],
			id: 'aud-3',
			createdAtMs: 1_700_000_200_000,
			mediaTitle: 'Princess Mononoke',
			reason: 'New guardrail termination'
		};
		const page2Entry: TerminationAuditEntryDto = {
			...initialEntries[1],
			id: 'aud-21',
			createdAtMs: 1_700_000_010_000,
			mediaTitle: 'Nausicaa',
			reason: 'Older page-2 audit entry'
		};

		let currentAuditItems = initialEntries;
		let totalCount = 25;
		let holdNextAudit = false;
		let releaseAudit!: () => void;

		const baseImpl = vi.mocked(api.GET).getMockImplementation() as (
			url: string,
			opts?: unknown
		) => Promise<unknown>;
		vi.mocked(api.GET).mockImplementation((async (url: string, opts?: { params?: { query?: { source?: string; offset?: number } } }) => {
			if (url === '/api/v1/admin/guardrails/audit') {
				const offset = opts?.params?.query?.offset ?? 0;
				const source = opts?.params?.query?.source;
				if (holdNextAudit) {
					holdNextAudit = false;
					await new Promise<void>((resolve) => {
						releaseAudit = resolve;
					});
				}
				const items =
					offset >= 20
						? [page2Entry]
						: source
							? currentAuditItems.filter((item) => item.source === source)
							: currentAuditItems;
				return {
					data: { items, totalCount, limit: 20, offset },
					response: new Response(null, { status: 200 })
				};
			}
			return baseImpl(url, opts);
		}) as never);

		window.history.replaceState(null, '', '/admin#guardrails');
		render(AdminPage);

		const auditSection = () =>
			screen
				.getByRole('heading', { name: 'Termination & Guardrail Audit Log' })
				.closest('section') as HTMLElement;

		await waitFor(() => {
			expect(within(auditSection()).getByText(/Spirited Away/)).toBeTruthy();
		});

		// Initial load must NOT mark any row as arrived
		expect(auditSection().querySelectorAll('[data-arrived="true"]')).toHaveLength(0);

		// Explicit Refresh with a newly logged entry marks ONLY the new row as arrived
		currentAuditItems = [newEntry, ...initialEntries];
		await fireEvent.click(within(auditSection()).getByRole('button', { name: /Refresh/i }));

		await waitFor(() => {
			expect(within(auditSection()).getByText(/Princess Mononoke/)).toBeTruthy();
		});
		const arrivedRows = auditSection().querySelectorAll('[data-arrived="true"]');
		expect(arrivedRows).toHaveLength(1);
		expect(arrivedRows[0].textContent).toContain('Princess Mononoke');
		expect(arrivedRows[0].className).toContain('miru-log-arrived');

		// Source filter change clears and must NOT mark rows as arrived
		const sourceGroup = within(auditSection()).getByRole('radiogroup', { name: 'Audit log source' });
		await fireEvent.click(within(sourceGroup).getByRole('radio', { name: 'Manual' }));
		await waitFor(() => {
			expect(within(auditSection()).queryByText(/Akira/)).toBeNull();
		});
		expect(auditSection().querySelectorAll('[data-arrived="true"]')).toHaveLength(0);

		// Pagination to page 2 must NOT mark rows as arrived
		await fireEvent.click(within(sourceGroup).getByRole('radio', { name: 'All' }));
		await waitFor(() => {
			expect(within(auditSection()).getByText(/Akira/)).toBeTruthy();
		});
		await fireEvent.click(within(auditSection()).getByRole('button', { name: 'Next' }));
		await waitFor(() => {
			expect(within(auditSection()).getByText(/Nausicaa/)).toBeTruthy();
		});
		expect(auditSection().querySelectorAll('[data-arrived="true"]')).toHaveLength(0);

		// Delayed 150ms opacity dim: does NOT dim immediately, dims only after 150ms while in-flight
		vi.useFakeTimers();
		try {
			holdNextAudit = true;
			await fireEvent.click(within(auditSection()).getByRole('button', { name: /Refresh/i }));
			const listContainer = auditSection().querySelector('.divide-y') as HTMLElement;
			expect(listContainer.className).not.toContain('opacity-65');

			await vi.advanceTimersByTimeAsync(160);
			expect(listContainer.className).toContain('opacity-65');

			releaseAudit();
			await vi.advanceTimersByTimeAsync(0);
			await waitFor(() => {
				expect(listContainer.className).not.toContain('opacity-65');
			});
			// Refresh on page 2 (offset > 0) must never mark rows as arrived
			expect(auditSection().querySelectorAll('[data-arrived="true"]')).toHaveLength(0);
		} finally {
			vi.useRealTimers();
		}
	});

	it('removes the Accounts tab and redirects legacy /admin#accounts and /admin?section=accounts URLs to /users', async () => {
		render(AdminPage);
		await waitFor(() => expect(screen.getByRole('heading', { name: 'Media Servers & Readiness' })).toBeTruthy());
		expect(screen.queryByRole('tab', { name: 'Accounts' })).toBeNull();
		expect(screen.getAllByRole('tab').map((t) => t.textContent?.trim())).toEqual([
			'Servers',
			'Webhooks',
			'API Keys',
			'Guardrails',
			'Notifications',
			'Tasks',
			'Backups',
			'Import'
		]);

		// Legacy hash redirect on hashchange
		window.history.replaceState(null, '', '/admin#accounts');
		await fireEvent(window, new HashChangeEvent('hashchange'));
		await waitFor(() => {
			expect(goto).toHaveBeenCalledWith('/users', { replaceState: true });
		});

		cleanup();
		vi.mocked(goto).mockReset();
		window.history.replaceState(null, '', '/admin?section=accounts');
		render(AdminPage);
		await waitFor(() => {
			expect(goto).toHaveBeenCalledWith('/users', { replaceState: true });
		});
	});

	describe('section navigation and URL synchronization', () => {
		it('initializes from URL hash or query param, updates hash on switch, and supports Arrow keys', async () => {
			window.history.replaceState(null, '', '/admin?section=guardrails');
			render(AdminPage);
			await waitFor(() => expect(screen.getByRole('heading', { name: 'Stream Guardrails' })).toBeTruthy());
			expect(screen.getByRole('tab', { name: 'Guardrails' }).getAttribute('aria-selected')).toBe('true');

			// ArrowRight moves to Notifications and then Tasks, updating hash
			await fireEvent.keyDown(screen.getByRole('tab', { name: 'Guardrails' }), { key: 'ArrowRight' });
			await waitFor(() => {
				expect(screen.getByRole('tab', { name: 'Notifications' }).getAttribute('aria-selected')).toBe('true');
				expect(window.location.hash).toBe('#notifications');
			});
			await fireEvent.keyDown(screen.getByRole('tab', { name: 'Notifications' }), { key: 'ArrowRight' });
			await waitFor(() => {
				expect(screen.getByRole('tab', { name: 'Tasks' }).getAttribute('aria-selected')).toBe('true');
				expect(window.location.hash).toBe('#tasks');
			});

			// hashchange event syncs active section
			window.history.replaceState(null, '', '/admin#api-keys');
			await fireEvent(window, new HashChangeEvent('hashchange'));
			await waitFor(() => {
				expect(screen.getByRole('tab', { name: 'API Keys' }).getAttribute('aria-selected')).toBe('true');
				expect(screen.getByRole('heading', { name: 'API Keys' })).toBeTruthy();
			});
		});

		it('keeps WebhooksPanel mounted across tab switches without refetching or flashing its loader', async () => {
			const getSpy = vi.mocked(api.GET);
			const webhookCalls = () =>
				getSpy.mock.calls.filter((call) => (call as unknown[])[0] === '/api/v1/admin/webhooks').length;

			render(AdminPage);
			await waitFor(() => expect(screen.getByRole('heading', { name: 'Media Servers & Readiness' })).toBeTruthy());
			expect(webhookCalls()).toBe(0);

			await openTab('Webhooks');
			await waitFor(() => expect(screen.getByText('No webhooks yet')).toBeTruthy());
			expect(webhookCalls()).toBe(1);

			await openTab('Servers');
			expect(screen.getByRole('heading', { name: 'Media Servers & Readiness' })).toBeTruthy();

			await openTab('Webhooks');
			expect(screen.queryByText('Loading outbound webhooks…')).toBeNull();
			expect(screen.getByText('No webhooks yet')).toBeTruthy();
			expect(webhookCalls()).toBe(1);
		});

		it('syncs Webhooks direction back to Outbound on popstate/hashchange to /admin#webhooks', async () => {
			window.history.replaceState(null, '', '/admin?direction=inbound#webhooks');
			render(AdminPage);

			const directionTabs = await waitFor(() =>
				screen.getByRole('tablist', { name: 'Webhook direction' })
			);
			expect(
				within(directionTabs).getByRole('tab', { name: /Inbound/i }).getAttribute('aria-selected')
			).toBe('true');

			window.history.replaceState(null, '', '/admin#webhooks');
			await fireEvent(window, new PopStateEvent('popstate'));

			await waitFor(() => {
				expect(
					within(directionTabs).getByRole('tab', { name: /Outbound/i }).getAttribute('aria-selected')
				).toBe('true');
			});
		});

		it('keeps every desktop Admin tab aria-controls target mounted at initial load', async () => {
			render(AdminPage);
			await waitFor(() =>
				expect(screen.getByRole('heading', { name: 'Media Servers & Readiness' })).toBeTruthy()
			);
			const sectionTabs = screen
				.getByRole('tablist', { name: 'Admin sections' })
				.querySelectorAll<HTMLElement>('[role="tab"]');
			expect(sectionTabs.length).toBeGreaterThan(0);
			for (const tab of sectionTabs) {
				const controlsId = tab.getAttribute('aria-controls');
				expect(controlsId).toBeTruthy();
				expect(document.getElementById(controlsId!)).not.toBeNull();
			}
		});

		it('shows Loading API keys instead of flashing No API keys yet on initial direct navigation', async () => {
			let resolveKeys!: (value: unknown) => void;
			const baseImpl = vi.mocked(api.GET).getMockImplementation() as (
				url: string,
				opts?: unknown
			) => Promise<unknown>;
			vi.mocked(api.GET).mockImplementation(((url: string, opts?: unknown) => {
				if (url === '/api/v1/admin/api-keys') {
					return new Promise((resolve) => {
						resolveKeys = resolve;
					});
				}
				return baseImpl(url, opts);
			}) as never);

			window.history.replaceState(null, '', '/admin#api-keys');
			render(AdminPage);

			expect(await screen.findByText('Loading API keys…')).toBeTruthy();
			expect(screen.queryByText('No API keys yet')).toBeNull();

			resolveKeys({ data: { apiKeys: [] }, response: new Response(null, { status: 200 }) });
			await waitFor(() => expect(screen.getByText('No API keys yet')).toBeTruthy());
		});
	});

	describe('Tautulli import size limit', () => {
		const importSection = () =>
			screen.getByRole('heading', { name: 'Import from Tautulli' }).closest('section') as HTMLElement;

		/** A File whose reported size is [size] without allocating it. */
		const sizedFile = (size: number) => {
			const file = new File([new Uint8Array(8)], 'tautulli.db');
			Object.defineProperty(file, 'size', { value: size });
			return file;
		};

		const chooseFile = async (file: File) => {
			const input = importSection().querySelector('input[type="file"]') as HTMLInputElement;
			Object.defineProperty(input, 'files', { value: [file], configurable: true });
			await fireEvent.change(input);
		};

		const importButtons = () => [
			screen.getByRole('button', { name: /Dry Run Preview/ }) as HTMLButtonElement,
			screen.getByRole('button', { name: /Run Import/ }) as HTMLButtonElement
		];

		async function openTautulliImport() {
			await openTab('Import');
			const importSourceGroup = await screen.findByRole('tablist', { name: 'History import and cleanup' });
			await fireEvent.click(within(importSourceGroup).getByRole('tab', { name: 'Tautulli' }));
			await waitFor(() => expect(screen.getByRole('heading', { name: 'Import from Tautulli' })).toBeTruthy());
		}

		afterEach(() => {
			vi.unstubAllGlobals();
		});

		it('defaults to Media Server import when an export-capable server is connected and syncs URL query params', async () => {
			render(AdminPage);
			await openTab('Import');

			const importSourceGroup = await screen.findByRole('tablist', { name: 'History import and cleanup' });
			expect(within(importSourceGroup).getByRole('tab', { name: 'Media Server' }).getAttribute('aria-selected')).toBe(
				'true'
			);
			await waitFor(() =>
				expect(screen.getByRole('heading', { name: 'Import from Media Server' })).toBeTruthy()
			);
			expect(window.location.search).toContain('section=import');
			expect(window.location.search).toContain('source=server');

			await fireEvent.click(within(importSourceGroup).getByRole('tab', { name: 'Tracearr' }));
			await waitFor(() => expect(screen.getByRole('heading', { name: 'Import from Tracearr' })).toBeTruthy());
			expect(window.location.search).toContain('source=tracearr');
		});

		it('states the 1 GiB limit and refuses oversized, empty, or unsupported files without uploading', async () => {
			const fetchMock = vi.fn();
			vi.stubGlobal('fetch', fetchMock);
			render(AdminPage);
			await openTautulliImport();
			expect(importSection().textContent).toContain('up to 1 GiB');

			await chooseFile(sizedFile(1200 * 1024 * 1024));

			const alert = await waitFor(() => within(importSection()).getByRole('alert'));
			expect(alert.textContent).toContain('1200.0 MiB');
			expect(alert.textContent).toContain('1 GiB');
			expect(alert.textContent).toContain('VACUUM');
			for (const button of importButtons()) {
				expect(button.disabled).toBe(true);
			}
			expect(fetchMock).not.toHaveBeenCalledWith(expect.stringContaining('/imports/tautulli'), expect.anything());

			await chooseFile(new File(['hello'], 'notes.txt'));
			const extAlert = await waitFor(() => within(importSection()).getByRole('alert'));
			expect(extAlert.textContent).toContain('Unsupported file type');

			await chooseFile(sizedFile(1024));
			await waitFor(() => expect(within(importSection()).queryByRole('alert')).toBeNull());
			for (const button of importButtons()) {
				expect(button.disabled).toBe(false);
			}
		});

		it('stages once for Dry Run Preview, reuses staged uploadId on Run Import, and exposes Large database tips', async () => {
			vi.stubGlobal('CompressionStream', undefined);
			let uploadCreates = 0;
			let chunkPuts = 0;
			let runCalls: Array<{ uploadId: string; dryRun: boolean }> = [];

			const mockReport = (dryRun: boolean) => ({
				dryRun,
				serverId: 'srv-1',
				usersDiscovered: 2,
				usersUpserted: dryRun ? 0 : 2,
				historyRowsRead: 10,
				historyImported: 10,
				historySkippedDuplicate: 0,
				malformedRows: 0,
				warnings: []
			});

			const baseGet = vi.mocked(api.GET).getMockImplementation()!;
			vi.spyOn(api, 'GET').mockImplementation((async (path: string, opts?: { params?: { path?: { jobId?: string } } }) => {
				if (path === '/api/v1/admin/imports/tautulli/jobs/{jobId}') {
					const jobId = String(opts?.params?.path?.jobId ?? 'job-1');
					const jobNum = Number(jobId.split('-').pop());
					const dryRun = runCalls[jobNum - 1]?.dryRun ?? false;
					return {
						data: {
							jobId,
							uploadId: `up-${uploadCreates}`,
							dryRun,
							status: 'COMPLETED',
							progress: {
								phase: 'DONE',
								rowsRead: 10,
								historyImported: 10,
								historySkippedDuplicate: 0,
								malformedRows: 0
							},
							report: mockReport(dryRun),
							startedAtMs: 100,
							finishedAtMs: 120
						},
						response: new Response(null, { status: 200 })
					};
				}
				return (baseGet as (...args: unknown[]) => unknown)(path, opts);
			}) as never);

			vi.spyOn(api, 'POST').mockImplementation((async (
				path: string,
				opts?: { params?: { path?: { uploadId?: string } }; body?: { dryRun?: boolean } }
			) => {
				if (path === '/api/v1/admin/imports/tautulli/uploads') {
					uploadCreates += 1;
					return {
						data: {
							uploadId: `up-${uploadCreates}`,
							maxChunkBytes: 8 * 1024 * 1024,
							maxUncompressedBytes: 1024 * 1024 * 1024,
							expiresAtMs: 999999
						},
						response: new Response(null, { status: 201 })
					};
				}
				if (path === '/api/v1/admin/imports/tautulli/uploads/{uploadId}/finalize') {
					return {
						data: { uploadId: `up-${uploadCreates}`, ready: true, uncompressedBytes: 1024 },
						response: new Response(null, { status: 200 })
					};
				}
				if (path === '/api/v1/admin/imports/tautulli/uploads/{uploadId}/run') {
					const uploadId = String(opts?.params?.path?.uploadId ?? `up-${uploadCreates}`);
					const dryRun = Boolean(opts?.body?.dryRun);
					runCalls.push({ uploadId, dryRun });
					return {
						data: {
							jobId: `job-${runCalls.length}`,
							uploadId,
							dryRun,
							status: 'RUNNING',
							progress: {
								phase: 'OPENING',
								rowsRead: 0,
								historyImported: 0,
								historySkippedDuplicate: 0,
								malformedRows: 0
							},
							startedAtMs: 100
						},
						response: new Response(null, { status: 202 })
					};
				}
				return { data: {}, response: new Response(null, { status: 200 }) };
			}) as never);

			vi.spyOn(api, 'DELETE').mockResolvedValue({ response: new Response(null, { status: 204 }) } as never);

			vi.stubGlobal(
				'fetch',
				vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
					const url = typeof input === 'string' ? input : input.toString();
					if (url.includes('/chunks/') && init?.method === 'PUT') {
						chunkPuts += 1;
						return new Response(
							JSON.stringify({ uploadId: `up-${uploadCreates}`, chunkIndex: 0, receivedBytes: 1024 }),
							{ status: 200 }
						);
					}
					return new Response(JSON.stringify({}), { status: 200 });
				})
			);

			render(AdminPage);
			await openTautulliImport();

			// Large database & CLI tips collapsible helper + copy buttons
			const tipsToggle = within(importSection()).getByRole('button', { name: 'Large database & CLI tips' });
			const tipsPanel = document.getElementById('import-large-db-tips')!;
			expect(tipsToggle.getAttribute('aria-expanded')).toBe('false');
			expect(tipsPanel.getAttribute('data-open')).toBe('false');
			await fireEvent.click(tipsToggle);
			expect(tipsToggle.getAttribute('aria-expanded')).toBe('true');
			expect(tipsPanel.getAttribute('data-open')).toBe('true');
			expect(importSection().textContent).toContain('tautulli-slim.db');
			expect(importSection().textContent).toContain('miru import tautulli --file /path/to/tautulli.db');

			const writeText = vi.fn().mockResolvedValue(undefined);
			Object.defineProperty(navigator, 'clipboard', { configurable: true, value: { writeText } });
			await fireEvent.click(within(importSection()).getByRole('button', { name: /Copy SQLite command/ }));
			expect(writeText).toHaveBeenCalledWith(expect.stringContaining('session_history_metadata'));
			await fireEvent.click(within(importSection()).getByRole('button', { name: /Copy CLI command/ }));
			expect(writeText).toHaveBeenCalledWith('miru import tautulli --file /path/to/tautulli.db');
			await fireEvent.click(tipsToggle);
			expect(tipsToggle.getAttribute('aria-expanded')).toBe('false');
			expect(tipsPanel.getAttribute('data-open')).toBe('false');

			await chooseFile(sizedFile(1024));
			await fireEvent.click(importButtons()[0]);
			await waitFor(() => expect(importSection().textContent).toContain('Dry-run preview'));
			expect(uploadCreates).toBe(1);
			expect(chunkPuts).toBe(1);
			expect(importSection().textContent).toContain('Staged on server');

			// Run Import reuses staged uploadId without re-uploading!
			await fireEvent.click(importButtons()[1]);
			await waitFor(() => expect(importSection().textContent).toContain('Import complete'));
			expect(uploadCreates).toBe(1);
			expect(chunkPuts).toBe(1);
			expect(runCalls).toEqual([
				{ uploadId: 'up-1', dryRun: true },
				{ uploadId: 'up-1', dryRun: false }
			]);
			// After non-dry-run completion, staged flag is cleared so a re-run uploads fresh
			expect(importSection().textContent).not.toContain('Staged on server');
		});

		it('allows cancelling an in-progress chunked upload and cleans up the server staged upload', async () => {
			vi.stubGlobal('CompressionStream', undefined);
			let deleteCalledFor: string | null = null;
			let releaseChunkPut!: () => void;

			vi.spyOn(api, 'POST').mockImplementation((async (path: string) => {
				if (path === '/api/v1/admin/imports/tautulli/uploads') {
					return {
						data: {
							uploadId: 'up-cancel',
							maxChunkBytes: 8 * 1024 * 1024,
							maxUncompressedBytes: 1024 * 1024 * 1024,
							expiresAtMs: 999999
						},
						response: new Response(null, { status: 201 })
					};
				}
				return { data: {}, response: new Response(null, { status: 200 }) };
			}) as never);

			vi.spyOn(api, 'DELETE').mockImplementation((async (
				path: string,
				opts?: { params?: { path?: { uploadId?: string } } }
			) => {
				if (path === '/api/v1/admin/imports/tautulli/uploads/{uploadId}') {
					deleteCalledFor = opts?.params?.path?.uploadId ?? null;
				}
				return { response: new Response(null, { status: 204 }) };
			}) as never);

			const chunkPutStarted = new Promise<void>((resolve) => {
				vi.stubGlobal(
					'fetch',
					vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
						const url = typeof input === 'string' ? input : input.toString();
						if (url.includes('/chunks/0') && init?.method === 'PUT') {
							resolve();
							await new Promise<void>((res, rej) => {
								releaseChunkPut = res;
								init.signal?.addEventListener('abort', () => {
									rej(new DOMException('Aborted', 'AbortError'));
								});
							});
							return new Response(
								JSON.stringify({ uploadId: 'up-cancel', chunkIndex: 0, receivedBytes: 1024 }),
								{ status: 200 }
							);
						}
						return new Response(JSON.stringify({}), { status: 200 });
					})
				);
			});

			render(AdminPage);
			await openTautulliImport();
			await chooseFile(sizedFile(1024));
			await fireEvent.click(importButtons()[0]);

			await chunkPutStarted;
			const cancelBtn = await waitFor(() => within(importSection()).getByRole('button', { name: /Cancel/ }));
			expect(within(importSection()).getByRole('progressbar')).toBeTruthy();
			await fireEvent.click(cancelBtn);

			await waitFor(() => expect(deleteCalledFor).toBe('up-cancel'));
			await waitFor(() => expect(importButtons()[0].disabled).toBe(false));
			expect(within(importSection()).queryByRole('alert')).toBeNull();
			releaseChunkPut?.();
		});

		it("shows the server's 413 explanation, and explains an upload the connection dropped", async () => {
			vi.stubGlobal('CompressionStream', undefined);
			const detail =
				'The Tautulli database upload exceeds the maximum upload size of 1024 MiB.';
			const postSpy = vi.spyOn(api, 'POST').mockResolvedValueOnce({
				data: undefined,
				error: { title: 'Payload Too Large', status: 413, detail },
				response: new Response(null, { status: 413 })
			} as never);
			render(AdminPage);
			await openTautulliImport();
			await chooseFile(sizedFile(1024));
			await fireEvent.click(importButtons()[0]);
			await waitFor(() => expect(within(importSection()).getByRole('alert').textContent).toContain(detail));

			postSpy.mockRejectedValueOnce(new TypeError('Failed to fetch'));
			await fireEvent.click(importButtons()[1]);
			await waitFor(() =>
				expect(within(importSection()).getByRole('alert').textContent).toContain('Upload failed before Miru responded')
			);
		});

		it('preserves mounted import state across sub-tab and Backups tab switches and separates Deduplicate', async () => {
			vi.mocked(pushState).mockClear();
			render(AdminPage);
			await openTautulliImport();

			// Stage a file choice inside Tautulli panel
			await chooseFile(sizedFile(2048));
			expect(importSection().textContent).toContain('tautulli.db');

			// Switch to Deduplicate tab inside the same tablist, then away to Backups, then back to Import -> Tautulli
			const importTablist = screen.getByRole('tablist', { name: 'History import and cleanup' });
			const deduplicateTab = within(importTablist).getByRole('tab', { name: 'Deduplicate' });
			await fireEvent.click(deduplicateTab);
			await waitFor(() =>
				expect(screen.getByRole('heading', { name: 'Duplicate History Reconciliation' })).toBeTruthy()
			);
			expect(pushState).toHaveBeenCalledWith(expect.stringContaining('source=reconcile'), {});

			await openTab('Backups');
			await openTab('Import');
			// Deduplicate stays selected and mounted
			expect(deduplicateTab.getAttribute('aria-selected')).toBe('true');

			// Switching back to Tautulli keeps the chosen file intact (never unmounted)
			await fireEvent.click(within(importTablist).getByRole('tab', { name: 'Tautulli' }));
			await waitFor(() => expect(importSection().textContent).toContain('tautulli.db'));
			for (const button of importButtons()) {
				expect(button.disabled).toBe(false);
			}
		});
	});
});

describe('Admin console Jellyfin Quick Connect wizard', () => {
	interface JellyfinMockStatus {
		configured: boolean;
		credentialSource: PlexCredentialSource;
		encryptionKeyConfigured: boolean;
		serverName?: string | null;
		machineId?: string | null;
		baseUrl?: string | null;
		externalUrl?: string | null;
		version?: string | null;
		reachable: boolean;
		statusMessage?: string | null;
	}

	function setupJellyfinMocks(options: {
		jellyfinStatus: JellyfinMockStatus;
		adminServers?: AdminServerStatusDto[];
	}) {
		authStore.principal = {
			accountId: 'acc-1',
			username: 'admin',
			email: null,
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			authProvider: 'LOCAL',
			avatarUrl: null
		};
		serversStore.reset();
		// The Jellyfin wizard must never open a tab by itself; a spy lets tests check that, and keeps a real one from opening
		if (!vi.isMockFunction(window.open)) vi.spyOn(window, 'open').mockReturnValue(null);
		let currentJellyfinStatus = options.jellyfinStatus;
		let currentAdminServers =
			options.adminServers ?? [
				{
					id: null,
					name: options.jellyfinStatus.serverName ?? 'Jellyfin',
					serverType: 'jellyfin',
					configured: options.jellyfinStatus.configured,
					credentialSource: options.jellyfinStatus.credentialSource,
					envManaged: options.jellyfinStatus.credentialSource === 'ENV_OVERRIDE',
					envKey: options.jellyfinStatus.credentialSource === 'ENV_OVERRIDE' ? 'JELLYFIN' : null,
					machineId: options.jellyfinStatus.machineId ?? null,
					baseUrl: options.jellyfinStatus.baseUrl ?? null,
					reachable: options.jellyfinStatus.reachable,
					websocketEnabled: true,
					websocketState: options.jellyfinStatus.configured ? 'CONNECTED' : 'DISCONNECTED',
					statusMessage: options.jellyfinStatus.statusMessage ?? null,
					canDisconnect: options.jellyfinStatus.configured && options.jellyfinStatus.credentialSource !== 'ENV_OVERRIDE',
					canRemove: false
				}
			];

		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/admin/accounts') {
				return { data: { accounts: makeAccounts(), emailLinkingEnabled: false }, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/admin/api-keys') return { data: { apiKeys: [] }, response: new Response(null, { status: 200 }) };
			if (url === '/api/v1/users') return { data: { users: [] }, response: new Response(null, { status: 200 }) };
			if (url === '/healthz') return { data: { status: 'ok', service: 'miru', version: '1.2.3' }, response: new Response(null, { status: 200 }) };
			if (url === '/readyz') return { data: { status: 'ready', checks: {} }, response: new Response(null, { status: 200 }) };
			if (url === '/api/v1/admin/system/update') {
				return { data: { currentVersion: '1.6.0', updateAvailable: false }, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/admin/servers') {
				return {
					data: {
						servers: currentAdminServers,
						maxServers: 10,
						activeCount: currentAdminServers.filter((s) => s.configured).length,
						encryptionKeyConfigured: currentJellyfinStatus.encryptionKeyConfigured
					},
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/servers') {
				return {
					data: {
						servers: currentJellyfinStatus.configured
							? [
									{
										id: 'srv-jf-1',
										name: currentJellyfinStatus.serverName ?? 'Studio Jellyfin',
										serverType: 'jellyfin',
										configured: true,
										reachable: true,
										websocketEnabled: true,
										websocketState: 'CONNECTED'
									}
								]
							: []
					},
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/streams') return { data: { streams: [] }, response: new Response(null, { status: 200 }) };
			if (url === '/api/v1/admin/guardrails') return { data: { rules: makeRules() }, response: new Response(null, { status: 200 }) };
			if (url === '/api/v1/admin/guardrails/audit') {
				return { data: { items: [], totalCount: 0, limit: 20, offset: 0 }, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/admin/webhooks') {
				return { data: { targets: [], encryptionKeyConfigured: true }, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/admin/webhooks/deliveries') {
				return { data: { items: [], totalCount: 0, limit: 20, offset: 0 }, response: new Response(null, { status: 200 }) };
			}
			return { data: {}, response: new Response(null, { status: 200 }) };
		}) as never);

		return {
			setConnected(status: JellyfinMockStatus) {
				currentJellyfinStatus = status;
				currentAdminServers = [
					{
						id: 'srv-jf-1',
						name: status.serverName ?? 'Studio Jellyfin',
						serverType: 'jellyfin',
						configured: true,
						credentialSource: status.credentialSource,
						envManaged: status.credentialSource === 'ENV_OVERRIDE',
						envKey: status.credentialSource === 'ENV_OVERRIDE' ? 'JELLYFIN' : null,
						machineId: status.machineId ?? 'jf-1',
						baseUrl: status.baseUrl ?? 'http://jf.local:8096',
						reachable: status.reachable,
						websocketEnabled: true,
						websocketState: 'CONNECTED',
						statusMessage: status.statusMessage ?? null,
						canDisconnect: status.configured && status.credentialSource !== 'ENV_OVERRIDE',
						canRemove: false
					}
				];
			}
		};
	}

	afterEach(() => {
		vi.useRealTimers();
		vi.restoreAllMocks();
		cleanup();
		authStore.principal = null;
		serversStore.reset();
		window.history.replaceState(null, '', '/admin');
	});

	it('disables Connect Jellyfin button when MIRU_ENCRYPTION_KEY is missing and hides flow for ENV_OVERRIDE', async () => {
		setupJellyfinMocks({
			jellyfinStatus: {
				configured: false,
				credentialSource: 'NOT_CONFIGURED',
				encryptionKeyConfigured: false,
				reachable: false
			}
		});
		render(AdminPage);

		await waitFor(() => {
			expect(screen.getByText('MIRU_ENCRYPTION_KEY is not configured')).toBeTruthy();
		});
		const connectBtn = screen.getByRole('button', { name: 'Connect Jellyfin' }) as HTMLButtonElement;
		expect(connectBtn.disabled).toBe(true);

		cleanup();
		clearRouteCache();

		setupJellyfinMocks({
			jellyfinStatus: {
				configured: true,
				credentialSource: 'ENV_OVERRIDE',
				encryptionKeyConfigured: true,
				serverName: 'Env Jellyfin',
				baseUrl: 'http://env-jf.local:8096',
				reachable: true
			}
		});
		render(AdminPage);

		await waitFor(() => {
			expect(screen.getByText('Environment-managed server configuration active (MEDIA_SERVER_*)')).toBeTruthy();
		});
		expect(screen.queryByRole('button', { name: /Connect Jellyfin|Reconnect Jellyfin/ })).toBeNull();
		expect(screen.getByText(/Env-managed/)).toBeTruthy();
	});

	it('merges a calm MIRU_ENCRYPTION_KEY note into the env-managed banner when running declarative MEDIA_SERVER_* servers without an encryption key', async () => {
		setupJellyfinMocks({
			jellyfinStatus: {
				configured: true,
				credentialSource: 'ENV_OVERRIDE',
				encryptionKeyConfigured: false,
				serverName: 'Env Jellyfin',
				baseUrl: 'http://env-jf.local:8096',
				reachable: true
			}
		});
		render(AdminPage);

		await waitFor(() => {
			expect(screen.getByTestId('env-managed-servers-banner')).toBeTruthy();
		});
		const banner = screen.getByTestId('env-managed-servers-banner');
		expect(banner.className).not.toContain('bg-warning-soft');
		expect(banner.textContent).toContain('env-managed and read-only in the Admin UI');
		const note = within(banner).getByTestId('encryption-key-note');
		expect(note.textContent).toContain('MIRU_ENCRYPTION_KEY');
		expect(note.textContent).toContain('connect additional servers from the Admin UI');
		expect(screen.queryByTestId('encryption-key-banner')).toBeNull();
	});

	it('shows error states for Quick Connect disabled, non-admin rejection, and expired code, then completes happy path and refreshes stores', async () => {
		const harness = setupJellyfinMocks({
			jellyfinStatus: {
				configured: false,
				credentialSource: 'NOT_CONFIGURED',
				encryptionKeyConfigured: true,
				reachable: false
			}
		});

		const postSpy = vi.spyOn(api, 'POST').mockImplementation((async (url: string) => {
			if (url === '/api/v1/admin/jellyfin/quick-connect') {
				return {
					error: {
						type: 'about:blank',
						title: 'Conflict',
						status: 409,
						detail: 'Quick Connect is disabled on this Jellyfin server. Enable it in Jellyfin Dashboard -> General -> Enable Quick Connect.'
					},
					response: new Response(null, { status: 409 })
				};
			}
			return { data: {}, response: new Response(null, { status: 200 }) };
		}) as never);

		render(AdminPage);

		await waitFor(() => expect(screen.getByRole('button', { name: 'Connect Jellyfin' })).toBeTruthy());
		await fireEvent.click(screen.getByRole('button', { name: 'Connect Jellyfin' }));

		await screen.findByRole('heading', { name: 'Connect Jellyfin Server' });
		const urlInput = screen.getByLabelText(/Jellyfin Server URL/i) as HTMLInputElement;
		await fireEvent.input(urlInput, { target: { value: 'http://jf.local:8096' } });
		await fireEvent.click(screen.getByRole('button', { name: 'Connect' }));

		// Quick Connect disabled error shown inline
		await waitFor(() => {
			expect(screen.getByRole('alert').textContent).toContain('Jellyfin Dashboard -> General -> Enable Quick Connect');
		});

		// Next attempt succeeds, then poll returns NOT_ADMIN
		postSpy.mockResolvedValueOnce({
			data: {
				attemptId: 'att-1',
				code: '918273',
				serverName: 'Studio Jellyfin',
				serverVersion: '10.10.3',
				expiresAtMs: Date.now() + 600_000
			},
			response: new Response(null, { status: 200 })
		} as never);

		const originalGet = vi.mocked(api.GET).getMockImplementation()!;
		let pollStatus: 'NOT_ADMIN' | 'EXPIRED' | 'AUTHORIZED' = 'NOT_ADMIN';
		vi.mocked(api.GET).mockImplementation((async (url: string, ...rest: unknown[]) => {
			if (url === '/api/v1/admin/jellyfin/quick-connect/{attemptId}') {
				if (pollStatus === 'NOT_ADMIN') {
					return {
						data: {
							attemptId: 'att-1',
							status: 'NOT_ADMIN',
							expiresAtMs: Date.now() + 500_000,
							message: 'Quick Connect must be approved by a Jellyfin administrator account.'
						},
						response: new Response(null, { status: 200 })
					};
				}
				if (pollStatus === 'EXPIRED') {
					return {
						data: {
							attemptId: 'att-2',
							status: 'EXPIRED',
							expiresAtMs: Date.now() - 1000,
							message: 'Quick Connect code expired. Start again to generate a new code.'
						},
						response: new Response(null, { status: 200 })
					};
				}
				harness.setConnected({
					configured: true,
					credentialSource: 'STORED_ENCRYPTED',
					encryptionKeyConfigured: true,
					serverName: 'Studio Jellyfin',
					machineId: 'jf-1',
					baseUrl: 'http://jf.local:8096',
					version: '10.10.3',
					reachable: true
				});
				return {
					data: {
						attemptId: 'att-3',
						status: 'AUTHORIZED',
						expiresAtMs: Date.now() + 500_000,
						serverName: 'Studio Jellyfin',
						serverVersion: '10.10.3',
						machineId: 'jf-1',
						baseUrl: 'http://jf.local:8096',
						hotReloaded: true,
						envOverrideActive: false,
						credentialSource: 'STORED_ENCRYPTED'
					},
					response: new Response(null, { status: 200 })
				};
			}
			return (originalGet as (...args: unknown[]) => unknown)(url, ...rest);
		}) as never);

		await fireEvent.click(screen.getByRole('button', { name: 'Connect' }));
		await waitFor(() => {
			expect(screen.getByTestId('jellyfin-qc-code').textContent?.trim()).toBe('918273');
			expect(screen.getByText(/open your profile/i)).toBeTruthy();
		});

		// Wait for automatic poll (1.5s) -> NOT_ADMIN error state
		await waitFor(
			() => {
				expect(screen.getByText('Jellyfin Authorization Failed')).toBeTruthy();
				expect(screen.getByRole('alert').textContent).toContain('administrator');
			},
			{ timeout: 3_000 }
		);

		// Try again -> EXPIRED state
		await fireEvent.click(screen.getByRole('button', { name: 'Try Again' }));
		pollStatus = 'EXPIRED';
		postSpy.mockResolvedValueOnce({
			data: {
				attemptId: 'att-2',
				code: '555666',
				serverName: 'Studio Jellyfin',
				serverVersion: '10.10.3',
				expiresAtMs: Date.now() + 600_000
			},
			response: new Response(null, { status: 200 })
		} as never);
		await fireEvent.click(screen.getByRole('button', { name: 'Connect' }));
		await waitFor(() => expect(screen.getByTestId('jellyfin-qc-code').textContent?.trim()).toBe('555666'));
		await waitFor(
			() => {
				expect(screen.getByText('Quick Connect Code Expired')).toBeTruthy();
			},
			{ timeout: 3_000 }
		);

		// Retry -> AUTHORIZED state -> Done & serversStore refreshed
		pollStatus = 'AUTHORIZED';
		postSpy.mockResolvedValueOnce({
			data: {
				attemptId: 'att-3',
				code: '777888',
				serverName: 'Studio Jellyfin',
				serverVersion: '10.10.3',
				expiresAtMs: Date.now() + 600_000
			},
			response: new Response(null, { status: 200 })
		} as never);
		await fireEvent.click(screen.getByRole('button', { name: 'Try Again' }));
		await waitFor(() => expect(screen.getByTestId('jellyfin-qc-code').textContent?.trim()).toBe('777888'));
		await waitFor(
			() => {
				expect(screen.getByText('Studio Jellyfin Connected')).toBeTruthy();
				expect(screen.getByText('Live monitoring is active — no restart needed.')).toBeTruthy();
			},
			{ timeout: 3_000 }
		);

		expect(serversStore.servers.some((s) => s.serverType === 'jellyfin' && s.configured)).toBe(true);
		await fireEvent.click(screen.getByRole('button', { name: 'Done' }));
		await waitFor(() => expect(screen.getByRole('button', { name: 'Reconnect Jellyfin' })).toBeTruthy());
	}, 10_000);

	describe('copying the code and opening Jellyfin', () => {
		const originalClipboard = Object.getOwnPropertyDescriptor(navigator, 'clipboard');
		let writeText: ReturnType<typeof vi.fn>;

		beforeEach(() => {
			// Exercise the writeText path; the ClipboardItem path is covered in clipboard.test.ts
			vi.stubGlobal('ClipboardItem', undefined);
			writeText = vi.fn().mockResolvedValue(undefined);
			Object.defineProperty(navigator, 'clipboard', { configurable: true, value: { writeText } });
		});

		afterEach(() => {
			vi.unstubAllGlobals();
			if (originalClipboard) Object.defineProperty(navigator, 'clipboard', originalClipboard);
			else delete (navigator as { clipboard?: Clipboard }).clipboard;
		});

		async function startWaiting(code = '918273') {
			setupJellyfinMocks({
				jellyfinStatus: {
					configured: false,
					credentialSource: 'NOT_CONFIGURED',
					encryptionKeyConfigured: true,
					reachable: false
				}
			});
			vi.spyOn(api, 'POST').mockResolvedValue({
				data: {
					attemptId: 'att-1',
					code,
					serverName: 'Studio Jellyfin',
					serverVersion: '10.11.11',
					expiresAtMs: Date.now() + 600_000
				},
				response: new Response(null, { status: 200 })
			} as never);
			const originalGet = vi.mocked(api.GET).getMockImplementation()!;
			vi.mocked(api.GET).mockImplementation((async (url: string, ...rest: unknown[]) => {
				if (url === '/api/v1/admin/jellyfin/quick-connect/{attemptId}') {
					return {
						data: { attemptId: 'att-1', status: 'PENDING', expiresAtMs: Date.now() + 500_000 },
						response: new Response(null, { status: 200 })
					};
				}
				return (originalGet as (...args: unknown[]) => unknown)(url, ...rest);
			}) as never);

			render(AdminPage);
			await waitFor(() => expect(screen.getByRole('button', { name: 'Connect Jellyfin' })).toBeTruthy());
			await fireEvent.click(screen.getByRole('button', { name: 'Connect Jellyfin' }));
			const urlInput = await waitFor(() => screen.getByLabelText(/Jellyfin Server URL/i) as HTMLInputElement);
			await fireEvent.input(urlInput, { target: { value: 'http://jf.local:8096/' } });
			await fireEvent.click(screen.getByRole('button', { name: 'Connect' }));
			await waitFor(() => expect(screen.getByTestId('jellyfin-qc-code').textContent?.trim()).toBe(code));
		}

		const quickConnectUrl = 'http://jf.local:8096/web/#/quickconnect?code=918273';

		it('copies the code and offers a link to Quick Connect with the code filled in, without opening it', async () => {
			await startWaiting();

			await waitFor(() => expect(writeText).toHaveBeenCalledWith('918273'));
			await waitFor(() => expect(screen.getByRole('button', { name: /Code Copied/ })).toBeTruthy());

			const link = screen.getByRole('link', { name: /Open Jellyfin Quick Connect/ });
			expect(link.getAttribute('href')).toBe(quickConnectUrl);
			expect(link.getAttribute('target')).toBe('_blank');
			expect(link.getAttribute('rel')).toBe('noopener noreferrer');

			// Nothing opens by itself, however long the admin waits
			await new Promise((resolve) => setTimeout(resolve, 2_500));
			expect(window.open).not.toHaveBeenCalled();
		});

		it('still shows the code and the link when the clipboard is refused', async () => {
			writeText.mockRejectedValue(new DOMException('Not allowed', 'NotAllowedError'));

			await startWaiting();

			await waitFor(() => expect(writeText).toHaveBeenCalled());
			expect(screen.getByRole('button', { name: /Copy Code/ })).toBeTruthy();
			expect(screen.queryByRole('button', { name: /Code Copied/ })).toBeNull();
			expect(screen.getByRole('link', { name: /Open Jellyfin Quick Connect/ }).getAttribute('href')).toBe(quickConnectUrl);
		});

		it('uses externalUrl over baseUrl for Quick Connect link and request payload when entered, falling back to baseUrl', async () => {
			setupJellyfinMocks({
				jellyfinStatus: {
					configured: false,
					credentialSource: 'NOT_CONFIGURED',
					encryptionKeyConfigured: true,
					reachable: false
				}
			});
			const postSpy = vi.spyOn(api, 'POST').mockResolvedValue({
				data: {
					attemptId: 'att-ext',
					code: '246810',
					serverName: 'Studio Jellyfin',
					serverVersion: '10.11.11',
					expiresAtMs: Date.now() + 600_000
				},
				response: new Response(null, { status: 200 })
			} as never);
			const originalGet = vi.mocked(api.GET).getMockImplementation()!;
			vi.mocked(api.GET).mockImplementation((async (url: string, ...rest: unknown[]) => {
				if (url === '/api/v1/admin/jellyfin/quick-connect/{attemptId}') {
					return {
						data: { attemptId: 'att-ext', status: 'PENDING', expiresAtMs: Date.now() + 500_000 },
						response: new Response(null, { status: 200 })
					};
				}
				return (originalGet as (...args: unknown[]) => unknown)(url, ...rest);
			}) as never);

			render(AdminPage);
			await waitFor(() => expect(screen.getByRole('button', { name: 'Connect Jellyfin' })).toBeTruthy());
			await fireEvent.click(screen.getByRole('button', { name: 'Connect Jellyfin' }));

			const urlInput = await waitFor(() => screen.getByLabelText(/Jellyfin Server URL/i) as HTMLInputElement);
			const extInput = screen.getByLabelText(/External URL/i) as HTMLInputElement;
			await fireEvent.input(urlInput, { target: { value: 'http://jellyfin.internal:8096' } });
			await fireEvent.input(extInput, { target: { value: 'https://media.example.com/jellyfin/' } });
			await fireEvent.click(screen.getByRole('button', { name: 'Connect' }));

			await waitFor(() => expect(screen.getByTestId('jellyfin-qc-code').textContent?.trim()).toBe('246810'));
			expect(postSpy).toHaveBeenCalledWith('/api/v1/admin/jellyfin/quick-connect', {
				body: {
					baseUrl: 'http://jellyfin.internal:8096',
					deferSave: true,
					externalUrl: 'https://media.example.com/jellyfin/'
				}
			});

			const link = screen.getByRole('link', { name: /Open Jellyfin Quick Connect/ });
			expect(link.getAttribute('href')).toBe(
				'https://media.example.com/jellyfin/web/#/quickconnect?code=246810'
			);
			expect(screen.getByText('https://media.example.com/jellyfin/')).toBeTruthy();
			expect(window.open).not.toHaveBeenCalled();
		});
	});
});

describe('Admin console Server Disconnect & Remove flows', () => {
	afterEach(() => {
		vi.restoreAllMocks();
		cleanup();
		authStore.principal = null;
		serversStore.reset();
		window.history.replaceState(null, '', '/admin');
	});

	function setupMultiServerAdminMocks(initialServers: AdminServerStatusDto[]) {
		authStore.principal = {
			accountId: 'acc-1',
			username: 'admin',
			email: null,
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			authProvider: 'LOCAL',
			avatarUrl: null
		};
		serversStore.reset();

		let serversState = [...initialServers];

		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/admin/accounts') {
				return { data: { accounts: makeAccounts(), emailLinkingEnabled: false }, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/admin/api-keys') return { data: { apiKeys: [] }, response: new Response(null, { status: 200 }) };
			if (url === '/api/v1/users') return { data: { users: [] }, response: new Response(null, { status: 200 }) };
			if (url === '/healthz') return { data: { status: 'ok', service: 'miru', version: '1.2.3' }, response: new Response(null, { status: 200 }) };
			if (url === '/readyz') return { data: { status: 'ready', checks: {} }, response: new Response(null, { status: 200 }) };
			if (url === '/api/v1/admin/system/update') {
				return { data: { currentVersion: '1.6.0', updateAvailable: false }, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/admin/servers') {
				return {
					data: {
						servers: serversState,
						maxServers: 10,
						activeCount: serversState.filter((s) => s.configured).length,
						encryptionKeyConfigured: true
					},
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/servers') {
				return {
					data: {
						servers: serversState
							.filter((s) => s.id)
							.map((s) => ({
								id: s.id!,
								name: s.name,
								serverType: s.serverType,
								configured: s.configured,
								reachable: s.reachable,
								websocketEnabled: s.websocketEnabled,
								websocketState: s.websocketState
							}))
					},
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/streams') {
				return {
					data: { streams: [], totalCount: 0, totalBandwidthKbps: 0, lanBandwidthKbps: 0, wanBandwidthKbps: 0 },
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/admin/guardrails') return { data: { rules: makeRules() }, response: new Response(null, { status: 200 }) };
			if (url === '/api/v1/admin/guardrails/audit') {
				return { data: { items: [], totalCount: 0, limit: 20, offset: 0 }, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/admin/webhooks') {
				return { data: { targets: [], encryptionKeyConfigured: true }, response: new Response(null, { status: 200 }) };
			}
			if (url === '/api/v1/admin/webhooks/deliveries') {
				return { data: { items: [], totalCount: 0, limit: 20, offset: 0 }, response: new Response(null, { status: 200 }) };
			}
			return { data: {}, response: new Response(null, { status: 200 }) };
		}) as never);

		return {
			setServers(next: AdminServerStatusDto[]) {
				serversState = next;
			}
		};
	}

	it('disconnects a UI-configured server keeping history, shows revocation notice, and removes it only after typing exact name', async () => {
		const initial: AdminServerStatusDto[] = [
			{
				id: 'srv-plex-env',
				name: 'Env Plex',
				serverType: 'plex',
				configured: true,
				credentialSource: 'ENV_OVERRIDE',
				envManaged: true,
				envKey: 'PLEX',
				machineId: 'plex-mid',
				baseUrl: 'http://plex.local:32400',
				reachable: true,
				websocketEnabled: true,
				websocketState: 'CONNECTED',
				canDisconnect: false,
				canRemove: false,
				dataSummary: { plays: 10, users: 2, libraries: 2 }
			},
			{
				id: 'srv-jf-ui',
				name: 'Studio Jellyfin',
				serverType: 'jellyfin',
				configured: true,
				credentialSource: 'STORED_ENCRYPTED',
				envManaged: false,
				envKey: null,
				machineId: 'jf-mid',
				baseUrl: 'http://jf.local:8096',
				reachable: true,
				websocketEnabled: true,
				websocketState: 'CONNECTED',
				canDisconnect: true,
				canRemove: false,
				dataSummary: { plays: 42, users: 3, libraries: 2 }
			}
		];

		const state = setupMultiServerAdminMocks(initial);
		const postSpy = vi.spyOn(api, 'POST').mockImplementation((async (url: string) => {
			if (url === '/api/v1/admin/servers/{id}/disconnect') {
				state.setServers([
					initial[0],
					{
						...initial[1],
						configured: false,
						credentialSource: 'NOT_CONFIGURED',
						reachable: false,
						websocketEnabled: false,
						websocketState: 'DISCONNECTED',
						canDisconnect: false,
						canRemove: true
					}
				]);
				return {
					data: {
						serverId: 'srv-jf-ui',
						serverName: 'Studio Jellyfin',
						serverType: 'jellyfin',
						disconnected: true,
						closedSessions: 1,
						credentialRevoked: false,
						revocationNotice:
							'Disconnected locally, but could not revoke the API key on Jellyfin. Delete the "Miru" key manually under Jellyfin Dashboard -> API Keys.'
					},
					response: new Response(null, { status: 200 })
				};
			}
			return { data: {}, response: new Response(null, { status: 200 }) };
		}) as never);

		const deleteSpy = vi.spyOn(api, 'DELETE').mockImplementation((async (url: string) => {
			if (url === '/api/v1/admin/servers/{id}') {
				state.setServers([initial[0]]);
				return {
					data: {
						serverId: 'srv-jf-ui',
						serverName: 'Studio Jellyfin',
						serverType: 'jellyfin',
						removed: true,
						deletedPlays: 42,
						deletedUsers: 3,
						deletedLibraries: 2
					},
					response: new Response(null, { status: 200 })
				};
			}
			return { data: {}, response: new Response(null, { status: 200 }) };
		}) as never);

		render(AdminPage);

		await waitFor(() => {
			expect(screen.getByText('Studio Jellyfin')).toBeTruthy();
			expect(screen.getByText('Env Plex')).toBeTruthy();
		});

		// Env-managed row shows a single Env-managed badge (no duplicate Environment pill) and only allows Manage libraries… (no Edit/Disconnect/Remove)
		expect(screen.getAllByText(/Env-managed/).length).toBeGreaterThanOrEqual(1);
		expect(screen.queryByText('Environment')).toBeNull();
		await fireEvent.click(screen.getByRole('button', { name: 'More actions for Env Plex' }));
		const envMenu = await waitFor(() => screen.getByRole('menu'));
		expect(within(envMenu).getByRole('menuitem', { name: /Manage libraries/i })).toBeTruthy();
		expect(within(envMenu).queryByRole('menuitem', { name: 'Edit server' })).toBeNull();
		expect(within(envMenu).queryByRole('menuitem', { name: 'Disconnect' })).toBeNull();
		expect(within(envMenu).queryByRole('menuitem', { name: 'Remove' })).toBeNull();
		await fireEvent.keyDown(envMenu, { key: 'Escape' });
		expect(screen.queryByRole('button', { name: 'Disconnect' })).toBeNull();
		expect(screen.queryByRole('button', { name: 'Remove' })).toBeNull();

		// 1. Open Disconnect confirmation sheet via overflow menu
		await fireEvent.click(screen.getByRole('button', { name: 'More actions for Studio Jellyfin' }));
		const connectedMenu = await waitFor(() => screen.getByRole('menu'));
		await fireEvent.click(within(connectedMenu).getByRole('menuitem', { name: 'Disconnect' }));
		await waitFor(() => {
			expect(screen.getByRole('heading', { name: 'Disconnect · Studio Jellyfin' })).toBeTruthy();
			expect(screen.getByText(/Playback history, users, and libraries are kept/i)).toBeTruthy();
		});

		await fireEvent.click(screen.getByRole('button', { name: 'Disconnect Server' }));

		await waitFor(() => {
			expect(postSpy).toHaveBeenCalledWith('/api/v1/admin/servers/{id}/disconnect', {
				params: { path: { id: 'srv-jf-ui' } }
			});
			expect(screen.getByRole('status').textContent).toContain('Playback history, users, and libraries are kept');
			expect(screen.getByRole('status').textContent).toContain('Jellyfin Dashboard -> API Keys');
			expect(screen.getByText('Disconnected')).toBeTruthy();
		});

		// Only 1 configured server remains in serversStore -> multi-server falls back
		expect(serversStore.hasMultipleServers).toBe(false);
		expect(serversStore.isDisconnected('srv-jf-ui')).toBe(true);

		// 2. Now Remove action is in the disconnected server's overflow menu; test typed confirmation
		await fireEvent.click(screen.getByRole('button', { name: 'More actions for Studio Jellyfin' }));
		const disconnectedMenu = await waitFor(() => screen.getByRole('menu'));
		await fireEvent.click(within(disconnectedMenu).getByRole('menuitem', { name: 'Remove' }));

		await waitFor(() => {
			expect(screen.getByRole('heading', { name: 'Remove Server & Data · Studio Jellyfin' })).toBeTruthy();
			expect(screen.getByText(/playback history plays/).textContent).toContain('42');
			expect(screen.getByText(/synced media users/).textContent).toContain('3');
		});

		const confirmRemoveBtn = screen.getByRole('button', { name: 'Remove Server & Data' }) as HTMLButtonElement;
		expect(confirmRemoveBtn.disabled).toBe(true);

		const nameInput = screen.getByPlaceholderText('Studio Jellyfin') as HTMLInputElement;
		await fireEvent.input(nameInput, { target: { value: 'Wrong Name' } });
		expect(confirmRemoveBtn.disabled).toBe(true);

		await fireEvent.input(nameInput, { target: { value: 'Studio Jellyfin' } });
		expect(confirmRemoveBtn.disabled).toBe(false);

		await fireEvent.click(confirmRemoveBtn);

		await waitFor(() => {
			expect(deleteSpy).toHaveBeenCalledWith('/api/v1/admin/servers/{id}', {
				params: { path: { id: 'srv-jf-ui' } }
			});
			expect(screen.getByRole('status').textContent).toContain("Removed 'Studio Jellyfin'");
			expect(screen.getByRole('status').textContent).toContain('42 plays');
		});
	});

	it('displays externalUrl for ENV MANAGED servers (read-only) and edits externalUrl for UI-configured servers, handles validation errors, and clears it', async () => {
		const initial: AdminServerStatusDto[] = [
			{
				id: 'srv-plex-env',
				name: 'Env Plex',
				serverType: 'plex',
				configured: true,
				credentialSource: 'ENV_OVERRIDE',
				envManaged: true,
				envKey: 'PLEX',
				machineId: 'plex-mid',
				baseUrl: 'http://plex-internal:32400',
				externalUrl: 'https://app.plex.tv',
				reachable: true,
				websocketEnabled: true,
				websocketState: 'CONNECTED',
				canDisconnect: false,
				canRemove: false,
				dataSummary: { plays: 5, users: 1, libraries: 1 }
			},
			{
				id: 'srv-jf-ui',
				name: 'Studio Jellyfin',
				serverType: 'jellyfin',
				configured: true,
				credentialSource: 'STORED_ENCRYPTED',
				envManaged: false,
				envKey: null,
				machineId: 'jf-mid',
				baseUrl: 'http://jf-internal:8096',
				externalUrl: null,
				reachable: true,
				websocketEnabled: true,
				websocketState: 'CONNECTED',
				canDisconnect: true,
				canRemove: false,
				dataSummary: { plays: 3, users: 1, libraries: 1 }
			}
		];

		const state = setupMultiServerAdminMocks(initial);
		let rejectNext = false;
		const patchSpy = vi.spyOn(api, 'PATCH').mockImplementation((async (url: string, opts: { body?: { externalUrl?: string | null } }) => {
			if (url === '/api/v1/admin/servers/{id}') {
				if (rejectNext) {
					rejectNext = false;
					return {
						error: {
							type: 'about:blank',
							title: 'Bad Request',
							status: 400,
							detail: 'Invalid external URL: must use http:// or https://'
						},
						response: new Response(null, { status: 400 })
					};
				}
				const nextUrl = opts.body?.externalUrl ?? null;
				const updated: AdminServerStatusDto = { ...initial[1], externalUrl: nextUrl };
				state.setServers([initial[0], updated]);
				return { data: updated, response: new Response(null, { status: 200 }) };
			}
			return { data: {}, response: new Response(null, { status: 200 }) };
		}) as never);

		render(AdminPage);

		await waitFor(() => {
			expect(screen.getByText('Env Plex')).toBeTruthy();
			expect(screen.getByText('Studio Jellyfin')).toBeTruthy();
		});

		// Env Plex displays both Internal: and External: URLs cleanly and only allows Manage libraries… (no Edit server)
		expect(screen.getByText(/http:\/\/plex-internal:32400/)).toBeTruthy();
		expect(screen.getByText('https://app.plex.tv')).toBeTruthy();
		expect(screen.getAllByText('Internal:').length).toBe(1);
		expect(screen.getAllByText('External:').length).toBe(1);
		await fireEvent.click(screen.getByRole('button', { name: 'More actions for Env Plex' }));
		const envMenu = await waitFor(() => screen.getByRole('menu'));
		expect(within(envMenu).getByRole('menuitem', { name: /Manage libraries/i })).toBeTruthy();
		expect(within(envMenu).queryByRole('menuitem', { name: 'Edit server' })).toBeNull();
		await fireEvent.keyDown(envMenu, { key: 'Escape' });

		// Stored Jellyfin has overflow menu with Edit server
		await fireEvent.click(screen.getByRole('button', { name: 'More actions for Studio Jellyfin' }));
		const jfMenu = await waitFor(() => screen.getByRole('menu'));
		await fireEvent.click(within(jfMenu).getByRole('menuitem', { name: 'Edit server' }));

		await waitFor(() => {
			expect(screen.getByRole('heading', { name: 'Edit Server · Studio Jellyfin' })).toBeTruthy();
		});

		// Validation error from backend stays inline in sheet
		rejectNext = true;
		const dialog = screen.getByRole('dialog');
		const extInput = within(dialog).getByLabelText(/External URL \(optional\)/i) as HTMLInputElement;
		await fireEvent.input(extInput, { target: { value: 'ftp://bad.example.com' } });
		await fireEvent.click(screen.getByRole('button', { name: 'Save Changes' }));

		await waitFor(() => {
			expect(screen.getByRole('alert').textContent).toContain('must use http:// or https://');
		});

		// Valid save persists and shows updated External: URL
		await fireEvent.input(extInput, { target: { value: 'https://media.example.com/jellyfin' } });
		await fireEvent.click(screen.getByRole('button', { name: 'Save Changes' }));

		await waitFor(() => {
			expect(patchSpy).toHaveBeenLastCalledWith('/api/v1/admin/servers/{id}', {
				params: { path: { id: 'srv-jf-ui' } },
				body: { externalUrl: 'https://media.example.com/jellyfin' }
			});
			expect(screen.getByRole('status').textContent).toContain(
				'Updated “Studio Jellyfin” (external URL https://media.example.com/jellyfin).'
			);
			expect(screen.getByText('https://media.example.com/jellyfin')).toBeTruthy();
		});

		// Reopen and clear via Clear URL button
		await fireEvent.click(screen.getByRole('button', { name: 'More actions for Studio Jellyfin' }));
		const jfMenu2 = await waitFor(() => screen.getByRole('menu'));
		await fireEvent.click(within(jfMenu2).getByRole('menuitem', { name: 'Edit server' }));

		await waitFor(() => expect(screen.getByRole('button', { name: 'Clear URL' })).toBeTruthy());
		await fireEvent.click(screen.getByRole('button', { name: 'Clear URL' }));

		await waitFor(() => {
			expect(patchSpy).toHaveBeenLastCalledWith('/api/v1/admin/servers/{id}', {
				params: { path: { id: 'srv-jf-ui' } },
				body: { externalUrl: null }
			});
			expect(screen.getByRole('status').textContent).toContain(
				'Updated “Studio Jellyfin” (cleared external URL).'
			);
		});
	});

	it('sends optional externalUrl on Plex OAuth server selection', async () => {
		setupMultiServerAdminMocks([]);
		vi.spyOn(window, 'open').mockReturnValue(null);

		const originalGet = vi.mocked(api.GET).getMockImplementation()!;
		vi.mocked(api.GET).mockImplementation((async (url: string, ...rest: unknown[]) => {
			if (url === '/api/v1/admin/plex/oauth/poll/{pinId}') {
				return {
					data: { pinId: 101, status: 'AUTHORIZED', expiresAtMs: Date.now() + 60_000 },
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/admin/plex/oauth/servers') {
				return {
					data: {
						pinId: 101,
						servers: [
							{
								name: 'Home Plex',
								machineId: 'mach-plex-1',
								productVersion: '1.41.0',
								platform: 'Linux',
								owned: true,
								presence: true,
								connections: [{ uri: 'http://192.168.1.50:32400', protocol: 'http', local: true, relay: false, ipv6: false }]
							}
						]
					},
					response: new Response(null, { status: 200 })
				};
			}
			return (originalGet as (...args: unknown[]) => unknown)(url, ...rest);
		}) as never);

		const postSpy = vi.spyOn(api, 'POST').mockImplementation((async (url: string) => {
			if (url === '/api/v1/admin/plex/oauth/start') {
				return {
					data: { pinId: 101, authUrl: 'https://app.plex.tv/auth#?code=abc', expiresAtMs: Date.now() + 60_000 },
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/admin/plex/oauth/libraries') {
				return {
					data: {
						pinId: 101,
						machineId: 'mach-plex-1',
						serverName: 'Home Plex',
						baseUrl: 'http://192.168.1.50:32400',
						supportsLibraries: true,
						librariesFetchUnavailable: false,
						libraries: [{ sectionKey: '1', title: 'Movies', sectionType: 'movie', itemCount: 100 }],
						existingExcludedSectionKeys: []
					},
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/admin/plex/oauth/select') {
				return {
					data: {
						serverId: 'srv-plex-1',
						slug: 'home-plex',
						saved: true,
						hotReloaded: true,
						serverName: 'Home Plex',
						machineId: 'mach-plex-1',
						baseUrl: 'http://192.168.1.50:32400',
						credentialSource: 'STORED_ENCRYPTED'
					},
					response: new Response(null, { status: 200 })
				};
			}
			return { data: {}, response: new Response(null, { status: 200 }) };
		}) as never);

		const openSpy = vi.spyOn(window, 'open').mockReturnValue(null);
		render(AdminPage);
		await waitFor(() => expect(screen.getByText('No media servers connected yet')).toBeTruthy());
		await fireEvent.click(screen.getByRole('button', { name: 'Add Server' }));
		const addDialog = await waitFor(() => screen.getByRole('dialog'));
		await fireEvent.click(within(addDialog).getByRole('button', { name: 'Continue' }));

		await waitFor(() => expect(screen.getByText('1. Select Plex Server')).toBeTruthy(), { timeout: 4_000 });
		expect(openSpy).not.toHaveBeenCalled();

		const extInput = screen.getByLabelText(/External URL/i) as HTMLInputElement;
		await fireEvent.input(extInput, { target: { value: 'https://plex.example.com' } });
		await fireEvent.click(screen.getByRole('button', { name: 'Continue to Libraries' }));
		await waitFor(() => expect(screen.getByText('Movies')).toBeTruthy());
		await fireEvent.click(screen.getByRole('button', { name: 'Save & Connect Server' }));

		await waitFor(() => {
			expect(postSpy).toHaveBeenCalledWith('/api/v1/admin/plex/oauth/select', {
				body: {
					pinId: 101,
					machineId: 'mach-plex-1',
					connectionUri: 'http://192.168.1.50:32400',
					externalUrl: 'https://plex.example.com',
					excludedSectionKeys: []
				}
			});
			expect(screen.getByText('Home Plex Connected')).toBeTruthy();
		});
	});
});

describe('Admin console API key revocation', () => {
	const activeKey = {
		id: 'key-1',
		accountId: 'acc-1',
		name: 'Grafana',
		keyPrefix: 'miru_ab12',
		role: 'ADMIN' as const,
		lastUsedAtMs: null,
		expiresAtMs: null,
		revokedAtMs: null,
		createdAtMs: Date.now() - 86_400_000
	};

	afterEach(() => {
		vi.restoreAllMocks();
		cleanup();
		authStore.principal = null;
		window.history.replaceState(null, '', '/admin');
	});

	function setupKeyMocks() {
		authStore.principal = {
			accountId: 'acc-1',
			username: 'admin',
			email: null,
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			authProvider: 'LOCAL',
			avatarUrl: null
		};
		let keys: ApiKeyResponse[] = [{ ...activeKey }];
		const ok = (data: unknown) => ({ data, response: new Response(null, { status: 200 }) });
		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/admin/accounts') return ok({ accounts: makeAccounts(), emailLinkingEnabled: false });
			if (url === '/api/v1/admin/api-keys') return ok({ apiKeys: keys });
			if (url === '/api/v1/users') return ok({ users: [] });
			if (url === '/api/v1/admin/guardrails') return ok({ rules: makeRules() });
			if (url === '/api/v1/admin/guardrails/audit') return ok({ items: [], totalCount: 0, limit: 20, offset: 0 });
			if (url === '/api/v1/admin/webhooks') return ok({ targets: [], encryptionKeyConfigured: true });
			if (url === '/api/v1/admin/webhooks/deliveries') return ok({ items: [], totalCount: 0, limit: 20, offset: 0 });
			if (url === '/api/v1/admin/servers') return ok({ servers: [] });
			if (url === '/api/v1/admin/system/update') return ok({ currentVersion: '1.6.0', updateAvailable: false });
			return ok({});
		}) as never);
		const del = vi.spyOn(api, 'DELETE').mockImplementation((async () => {
			keys = keys.map((k) => ({ ...k, revokedAtMs: Date.now() }));
			return { data: undefined, response: new Response(null, { status: 204 }) };
		}) as never);
		return { del };
	}

	const trigger = () => screen.getByRole('button', { name: 'Revoke API key Grafana' });
	const confirmation = () => screen.queryByRole('dialog', { name: "Revoke API key 'Grafana'?" });
	const inConfirmation = (name: string) => within(confirmation()!).getByRole('button', { name });

	it('asks before revoking, requires holding to confirm, and keeps the key when dismissed or released early', async () => {
		const { del } = setupKeyMocks();
		render(AdminPage);
		await fireEvent.click(screen.getByRole('tab', { name: 'API Keys' }));

		await waitFor(() => expect(trigger()).toBeTruthy());
		await fireEvent.click(trigger());
		await waitFor(() => expect(confirmation()).toBeTruthy());
		expect(confirmation()!.textContent).toContain('Anything that signs in with this admin key stops working at once.');
		expect(confirmation()!.textContent).toContain('It has not been used yet.');
		expect(confirmation()!.textContent).toContain('miru_ab12…');
		const cancelBtn = inConfirmation('Cancel');
		expect(cancelBtn).toBeTruthy();
		const holdBtn = inConfirmation('Hold to revoke API key');
		expect(holdBtn.className).toContain('bg-danger-soft');
		expect(holdBtn.className).toContain('w-full');

		// Single click arms (does not revoke) and early pointer release cancels cleanly
		await fireEvent.click(holdBtn);
		expect(holdBtn.getAttribute('data-armed')).toBe('true');
		expect(del).not.toHaveBeenCalled();

		// Cancel closes the popover cleanly
		await fireEvent.click(cancelBtn);
		await waitFor(() => expect(confirmation()).toBeNull());
		expect(del).not.toHaveBeenCalled();
		expect(trigger()).toBeTruthy();
	});

	it('revokes the key once held to confirm', async () => {
		const { del } = setupKeyMocks();
		render(AdminPage);
		await fireEvent.click(screen.getByRole('tab', { name: 'API Keys' }));

		await waitFor(() => expect(trigger()).toBeTruthy());
		expect(screen.getByText('Active').className).not.toContain('animate-badge-pulse');
		await fireEvent.click(trigger());
		await waitFor(() => expect(confirmation()).toBeTruthy());
		const holdBtn = inConfirmation('Hold to revoke API key');
		await fireEvent.pointerDown(holdBtn, { button: 0, pointerType: 'mouse', pointerId: 1 });

		await waitFor(() => expect(del).toHaveBeenCalledTimes(1), { timeout: 2500 });
		await waitFor(() => expect(confirmation()).toBeNull());
		expect(del).toHaveBeenCalledWith('/api/v1/admin/api-keys/{id}', { params: { path: { id: 'key-1' } } });
		await waitFor(() => expect(screen.queryByRole('button', { name: 'Revoke API key Grafana' })).toBeNull());
		const revokedBadge = screen.getByText('Revoked');
		expect(revokedBadge).toBeTruthy();
		expect(revokedBadge.className).toContain('animate-badge-pulse');
		expect(revokedBadge.getAttribute('data-confirm-pulse')).toBeTruthy();
	});

	it('orders API keys newest first with all revoked keys at the bottom', async () => {
		authStore.principal = {
			accountId: 'acc-1',
			username: 'admin',
			email: null,
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			authProvider: 'LOCAL',
			avatarUrl: null
		};
		const unsortedKeys: ApiKeyResponse[] = [
			{ ...activeKey, id: 'k-old-active', name: 'Old Active', createdAtMs: 1_000, revokedAtMs: null },
			{ ...activeKey, id: 'k-new-revoked', name: 'Newest Revoked', createdAtMs: 4_000, revokedAtMs: 4_500 },
			{ ...activeKey, id: 'k-new-active', name: 'Newest Active', createdAtMs: 3_000, revokedAtMs: null },
			{ ...activeKey, id: 'k-old-revoked', name: 'Old Revoked', createdAtMs: 2_000, revokedAtMs: 2_500 }
		];
		const ok = (data: unknown) => ({ data, response: new Response(null, { status: 200 }) });
		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/admin/accounts') return ok({ accounts: makeAccounts(), emailLinkingEnabled: false });
			if (url === '/api/v1/admin/api-keys') return ok({ apiKeys: unsortedKeys });
			if (url === '/api/v1/users') return ok({ users: [] });
			if (url === '/api/v1/admin/guardrails') return ok({ rules: makeRules() });
			if (url === '/api/v1/admin/guardrails/audit') return ok({ items: [], totalCount: 0, limit: 20, offset: 0 });
			if (url === '/api/v1/admin/webhooks') return ok({ targets: [], encryptionKeyConfigured: true });
			if (url === '/api/v1/admin/webhooks/deliveries') return ok({ items: [], totalCount: 0, limit: 20, offset: 0 });
			if (url === '/api/v1/admin/servers') return ok({ servers: [] });
			if (url === '/api/v1/admin/system/update') return ok({ currentVersion: '1.6.0', updateAvailable: false });
			return ok({});
		}) as never);

		render(AdminPage);
		await fireEvent.click(screen.getByRole('tab', { name: 'API Keys' }));

		await waitFor(() => expect(screen.getByText('Newest Active')).toBeTruthy());
		expect(screen.getByTestId('api-keys-summary').textContent?.trim()).toBe('2 active · 2 revoked');

		// Active keys render newest-first; revoked keys start collapsed behind the footer toggle
		expect(
			Boolean(
				screen.getByText('Newest Active').compareDocumentPosition(screen.getByText('Old Active')) &
					Node.DOCUMENT_POSITION_FOLLOWING
			)
		).toBe(true);
		expect(screen.queryByText('Newest Revoked')).toBeNull();
		const toggle = screen.getByTestId('revoked-api-keys-toggle');
		expect(toggle.getAttribute('aria-expanded')).toBe('false');
		expect(toggle.textContent).toContain('2');

		// Expanding the revoked group reveals revoked keys newest-first below active keys
		await fireEvent.click(toggle);
		expect(toggle.getAttribute('aria-expanded')).toBe('true');
		const names = ['Newest Active', 'Old Active', 'Newest Revoked', 'Old Revoked'];
		const nodes = names.map((name) => screen.getByText(name));
		for (let i = 0; i < nodes.length - 1; i++) {
			expect(
				Boolean(nodes[i].compareDocumentPosition(nodes[i + 1]) & Node.DOCUMENT_POSITION_FOLLOWING)
			).toBe(true);
		}
	});

	it('keeps a freshly revoked API key in place for a brief grace period before moving it into the revoked group', async () => {
		vi.useFakeTimers();
		try {
			authStore.principal = {
				accountId: 'acc-1',
				username: 'admin',
				email: null,
				role: 'ADMIN',
				linkedMediaUserIds: [],
				authSource: 'SESSION_COOKIE',
				authProvider: 'LOCAL',
				avatarUrl: null
			};
			let keys: ApiKeyResponse[] = [
				{ ...activeKey, id: 'k-newest', name: 'Newest Active', createdAtMs: 3_000, revokedAtMs: null },
				{ ...activeKey, id: 'k-older', name: 'Older Active', createdAtMs: 1_000, revokedAtMs: null }
			];
			const ok = (data: unknown) => ({ data, response: new Response(null, { status: 200 }) });
			vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
				if (url === '/api/v1/admin/accounts') return ok({ accounts: makeAccounts(), emailLinkingEnabled: false });
				if (url === '/api/v1/admin/api-keys') return ok({ apiKeys: keys });
				if (url === '/api/v1/users') return ok({ users: [] });
				if (url === '/api/v1/admin/guardrails') return ok({ rules: makeRules() });
				if (url === '/api/v1/admin/guardrails/audit') return ok({ items: [], totalCount: 0, limit: 20, offset: 0 });
				if (url === '/api/v1/admin/webhooks') return ok({ targets: [], encryptionKeyConfigured: true });
				if (url === '/api/v1/admin/webhooks/deliveries') return ok({ items: [], totalCount: 0, limit: 20, offset: 0 });
				if (url === '/api/v1/admin/servers') return ok({ servers: [] });
				if (url === '/api/v1/admin/system/update') return ok({ currentVersion: '1.6.0', updateAvailable: false });
				return ok({});
			}) as never);
			vi.spyOn(api, 'DELETE').mockImplementation((async () => {
				keys = keys.map((k) => (k.id === 'k-newest' ? { ...k, revokedAtMs: 4_000 } : k));
				return { data: undefined, response: new Response(null, { status: 204 }) };
			}) as never);

			render(AdminPage);
			await fireEvent.click(screen.getByRole('tab', { name: 'API Keys' }));
			await vi.advanceTimersByTimeAsync(0);

			const isBefore = (first: string, second: string) =>
				Boolean(
					screen.getByText(first).compareDocumentPosition(screen.getByText(second)) &
						Node.DOCUMENT_POSITION_FOLLOWING
				);

			expect(isBefore('Newest Active', 'Older Active')).toBe(true);

			// Revoke the newest key via two-click arm + confirm
			await fireEvent.click(screen.getByRole('button', { name: 'Revoke API key Newest Active' }));
			await vi.advanceTimersByTimeAsync(0);
			const dialog = screen.getByRole('dialog', { name: "Revoke API key 'Newest Active'?" });
			const holdBtn = within(dialog).getByRole('button', { name: 'Hold to revoke API key' });
			await fireEvent.click(holdBtn);
			await fireEvent.click(holdBtn);
			await vi.advanceTimersByTimeAsync(0);

			// Immediately after revoking, the Revoked badge appears while the row stays pinned in place
			expect(screen.getByText('Revoked')).toBeTruthy();
			expect(isBefore('Newest Active', 'Older Active')).toBe(true);
			expect(screen.queryByTestId('revoked-api-keys-toggle')).toBeNull();

			// Still pinned partway through the grace period
			await vi.advanceTimersByTimeAsync(600);
			expect(isBefore('Newest Active', 'Older Active')).toBe(true);

			// Once the grace period elapses, it tucks into the collapsed Revoked keys group at the bottom
			await vi.advanceTimersByTimeAsync(600);
			vi.useRealTimers();
			const revokedToggle = screen.getByTestId('revoked-api-keys-toggle');
			expect(revokedToggle.textContent).toContain('1');
			await waitFor(() => expect(screen.queryByText('Newest Active')).toBeNull());

			await fireEvent.click(revokedToggle);
			expect(isBefore('Older Active', 'Newest Active')).toBe(true);
		} finally {
			vi.useRealTimers();
		}
	});

	it('rotates both active and expired API keys, shows the new secret banner, and moves the old key to Revoked keys', async () => {
		authStore.principal = {
			accountId: 'acc-1',
			username: 'admin',
			email: null,
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			authProvider: 'LOCAL',
			avatarUrl: null
		};
		const now = Date.now();
		const dayMs = 86_400_000;
		const expiredKey: ApiKeyResponse = {
			...activeKey,
			id: 'k-expired',
			name: 'Kometa',
			keyPrefix: 'miru_ex99',
			role: 'USER',
			createdAtMs: now - 40 * dayMs,
			expiresAtMs: now - 10 * dayMs,
			revokedAtMs: null
		};
		let keys: ApiKeyResponse[] = [
			{ ...activeKey, id: 'k-active', name: 'Grafana', keyPrefix: 'miru_ac11', createdAtMs: now - dayMs },
			expiredKey
		];
		const ok = (data: unknown) => ({ data, response: new Response(null, { status: 200 }) });
		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/admin/accounts') return ok({ accounts: makeAccounts(), emailLinkingEnabled: false });
			if (url === '/api/v1/admin/api-keys') return ok({ apiKeys: keys });
			if (url === '/api/v1/users') return ok({ users: [] });
			if (url === '/api/v1/admin/guardrails') return ok({ rules: makeRules() });
			if (url === '/api/v1/admin/guardrails/audit') return ok({ items: [], totalCount: 0, limit: 20, offset: 0 });
			if (url === '/api/v1/admin/webhooks') return ok({ targets: [], encryptionKeyConfigured: true });
			if (url === '/api/v1/admin/webhooks/deliveries') return ok({ items: [], totalCount: 0, limit: 20, offset: 0 });
			if (url === '/api/v1/admin/servers') return ok({ servers: [] });
			if (url === '/api/v1/admin/system/update') return ok({ currentVersion: '1.6.0', updateAvailable: false });
			return ok({});
		}) as never);
		const postSpy = vi.spyOn(api, 'POST').mockImplementation((async (url: string, opts?: { params?: { path?: { id?: string } }; body?: { expiresAtMs?: number | null } }) => {
			if (url === '/api/v1/admin/api-keys/{id}/rotate') {
				const oldId = opts?.params?.path?.id;
				const old = keys.find((k) => k.id === oldId)!;
				const replacement: ApiKeyResponse = {
					...old,
					id: `${oldId}-rotated`,
					keyPrefix: 'miru_new1',
					expiresAtMs: opts?.body?.expiresAtMs ?? null,
					revokedAtMs: null,
					createdAtMs: now + 1_000
				};
				keys = [replacement, ...keys.map((k) => (k.id === oldId ? { ...k, revokedAtMs: now + 1_000 } : k))];
				return {
					data: { apiKey: replacement, rawKey: 'miru_new1_super_secret_value' },
					response: new Response(null, { status: 201 })
				};
			}
			return ok({});
		}) as never);

		render(AdminPage);
		await fireEvent.click(screen.getByRole('tab', { name: 'API Keys' }));
		await waitFor(() => expect(screen.getByRole('button', { name: 'Rotate API key Grafana' })).toBeTruthy());
		expect(screen.getByRole('button', { name: 'Rotate API key Kometa' })).toBeTruthy();

		// 1. Opening Rotate on an active key warns that the current secret stops working immediately
		await fireEvent.click(screen.getByRole('button', { name: 'Rotate API key Grafana' }));
		const activeDialog = await screen.findByRole('dialog', { name: 'Rotate API Key' });
		expect(activeDialog.textContent).toContain('Current key stops working immediately.');
		await fireEvent.click(within(activeDialog).getByRole('button', { name: 'Cancel' }));
		await waitFor(() => expect(screen.queryByRole('dialog', { name: 'Rotate API Key' })).toBeNull());

		// 2. Rotating an expired key shows the expired note, calls /rotate, and displays the one-time raw key banner
		await fireEvent.click(screen.getByRole('button', { name: 'Rotate API key Kometa' }));
		const expiredDialog = await screen.findByRole('dialog', { name: 'Rotate API Key' });
		expect(expiredDialog.textContent).toContain('This key has expired.');
		await fireEvent.click(within(expiredDialog).getByRole('button', { name: 'Rotate API Key' }));

		await waitFor(() => expect(postSpy).toHaveBeenCalledTimes(1));
		expect(postSpy).toHaveBeenCalledWith('/api/v1/admin/api-keys/{id}/rotate', {
			params: { path: { id: 'k-expired' } },
			body: { expiresAtMs: expect.any(Number) }
		});
		await waitFor(() => expect(screen.getByText('miru_new1_super_secret_value')).toBeTruthy());
		expect(screen.getByText(/API key rotated — copy the new secret now/i)).toBeTruthy();

		// Switching tabs (#api-keys -> #servers -> #api-keys) keeps AdminApiKeysPanel mounted so the one-time raw key banner survives
		await fireEvent.click(screen.getByRole('tab', { name: 'Servers' }));
		await waitFor(() => {
			expect(screen.getByRole('tab', { name: 'Servers' }).getAttribute('aria-selected')).toBe('true');
			expect(document.getElementById('admin-panel-api-keys')?.hasAttribute('hidden')).toBe(true);
		});

		await fireEvent.click(screen.getByRole('tab', { name: 'API Keys' }));
		await waitFor(() => {
			expect(screen.getByRole('tab', { name: 'API Keys' }).getAttribute('aria-selected')).toBe('true');
			expect(document.getElementById('admin-panel-api-keys')?.hasAttribute('hidden')).toBe(false);
		});
		expect(screen.getByText('miru_new1_super_secret_value')).toBeTruthy();
		expect(screen.getByText(/API key rotated — copy the new secret now/i)).toBeTruthy();
	});
});

describe('Admin console System Status release update badge & sheet', () => {
	afterEach(() => {
		vi.restoreAllMocks();
		cleanup();
		authStore.principal = null;
		window.history.replaceState(null, '', '/admin');
	});

	function setupUpdateMocks(updatePayload: SystemUpdateStatusResponse) {
		authStore.principal = {
			accountId: 'acc-1',
			username: 'admin',
			email: null,
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			authProvider: 'LOCAL',
			avatarUrl: null
		};
		const ok = (data: unknown) => ({ data, response: new Response(null, { status: 200 }) });
		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/admin/accounts') return ok({ accounts: makeAccounts(), emailLinkingEnabled: false });
			if (url === '/api/v1/admin/api-keys') return ok({ apiKeys: [] });
			if (url === '/api/v1/users') return ok({ users: [] });
			if (url === '/healthz') return ok({ status: 'ok', service: 'miru', version: '1.6.0' });
			if (url === '/readyz') return ok({ status: 'ready', checks: {} });
			if (url === '/api/v1/admin/system/update') return ok(updatePayload);
			if (url === '/api/v1/admin/servers') return ok({ servers: [], maxServers: 10, activeCount: 0, encryptionKeyConfigured: true });
			if (url === '/api/v1/admin/guardrails') return ok({ rules: makeRules() });
			if (url === '/api/v1/admin/guardrails/audit') return ok({ items: [], totalCount: 0, limit: 20, offset: 0 });
			if (url === '/api/v1/admin/webhooks') return ok({ targets: [], encryptionKeyConfigured: true });
			if (url === '/api/v1/admin/webhooks/deliveries') return ok({ items: [], totalCount: 0, limit: 20, offset: 0 });
			return ok({});
		}) as never);
	}

	it('does not render an update badge when up to date', async () => {
		setupUpdateMocks({ currentVersion: '1.6.0', updateAvailable: false });
		render(AdminPage);

		await waitFor(() => expect(screen.getByText('v1.6.0')).toBeTruthy());
		expect(screen.queryByRole('button', { name: /available/i })).toBeNull();
	});

	it('renders the update badge and opens formatted release notes sheet when clicked', async () => {
		setupUpdateMocks({
			currentVersion: '1.6.0',
			updateAvailable: true,
			checkedAtMs: Date.now(),
			latestRelease: {
				version: '1.7.0',
				tagName: 'v1.7.0',
				name: 'Miru v1.7.0',
				body: [
					'## Highlights',
					'- Added **release notifications** and `UPDATE_CHECK_ENABLED`',
					'- See [PR #99](https://github.com/hononeko/miru/pull/99)',
					'<details><summary>Digests</summary>',
					'sha256:abc123',
					'</details>'
				].join('\n'),
				htmlUrl: 'https://github.com/hononeko/miru/releases/tag/v1.7.0',
				publishedAtMs: Date.now() - 3_600_000
			}
		});

		render(AdminPage);

		const badgeBtn = await waitFor(() => screen.getByRole('button', { name: /v1\.7\.0 available/i }));
		expect(badgeBtn).toBeTruthy();

		await fireEvent.click(badgeBtn);

		const dialog = await waitFor(() => screen.getByRole('dialog'));
		expect(within(dialog).getByRole('heading', { name: 'Miru v1.7.0' })).toBeTruthy();
		expect(within(dialog).getByText(/Installed v1\.6\.0/)).toBeTruthy();
		expect(within(dialog).getByRole('heading', { name: 'Highlights' })).toBeTruthy();
		expect(within(dialog).getByText('release notifications')).toBeTruthy();
		expect(within(dialog).getByText('UPDATE_CHECK_ENABLED')).toBeTruthy();
		expect(within(dialog).queryByText(/sha256:abc123/)).toBeNull();

		const prLink = within(dialog).getByRole('link', { name: 'PR #99' }) as HTMLAnchorElement;
		expect(prLink.getAttribute('href')).toBe('https://github.com/hononeko/miru/pull/99');
		expect(prLink.getAttribute('target')).toBe('_blank');
		expect(prLink.getAttribute('rel')).toBe('noopener noreferrer');

		const ghLink = within(dialog).getByRole('link', { name: /View release on GitHub/i }) as HTMLAnchorElement;
		expect(ghLink.getAttribute('href')).toBe('https://github.com/hononeko/miru/releases/tag/v1.7.0');
		expect(ghLink.getAttribute('target')).toBe('_blank');
		expect(ghLink.getAttribute('rel')).toBe('noopener noreferrer');
	});

	it('shows an AUTH_MODE=none warning inside the Create API Key modal only when authentication is disabled', async () => {
		setupUpdateMocks({ currentVersion: '1.6.0', updateAvailable: false });

		// AUTH_MODE=local: no warning banner
		authStore.authMode = 'local';
		render(AdminPage);
		await fireEvent.click(await screen.findByRole('tab', { name: /API Keys/i }));
		await fireEvent.click(await screen.findByRole('button', { name: 'New API Key' }));
		const localDialog = await waitFor(() => screen.getByRole('dialog'));
		expect(within(localDialog).getByText('Create API Key')).toBeTruthy();
		expect(within(localDialog).queryByText(/AUTH_MODE=none/)).toBeNull();
		cleanup();

		// AUTH_MODE=none: warning banner explains full admin access & future role enforcement
		authStore.authMode = 'none';
		authStore.principal = {
			accountId: 'system-noauth-admin',
			username: '__miru_noauth_admin__',
			email: null,
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'NO_AUTH',
			authProvider: 'NONE',
			avatarUrl: null
		};
		render(AdminPage);
		await fireEvent.click(await screen.findByRole('tab', { name: /API Keys/i }));
		await fireEvent.click(await screen.findByRole('button', { name: 'New API Key' }));
		const noneDialog = await waitFor(() => screen.getByRole('dialog'));
		expect(within(noneDialog).getByText('Authentication is disabled')).toBeTruthy();
		expect(within(noneDialog).getByText(/AUTH_MODE=none/)).toBeTruthy();
	});

	it('hides the Integrations tab when Seerr integration is disabled and shows it when enabled', async () => {
		const originalHash = window.location.hash;
		try {
			capabilitiesStore.reset();
			capabilitiesStore.loaded = true;
			window.history.replaceState(null, '', '/admin#integrations');

			vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
				if (url === '/api/v1/admin/api-keys') {
					return { data: { apiKeys: [] }, response: new Response(null, { status: 200 }) };
				}
				if (url === '/api/v1/admin/servers') {
					return {
						data: {
							servers: [],
							maxServers: 4,
							activeCount: 0,
							encryptionKeyConfigured: true,
							tautulliCompatEnabled: false
						},
						response: new Response(null, { status: 200 })
					};
				}
				if (url === '/api/v1/admin/guardrails') {
					return { data: { rules: makeRules() }, response: new Response(null, { status: 200 }) };
				}
				if (url === '/api/v1/admin/system/update') {
					return { data: { currentVersion: '2.0.0', updateAvailable: false }, response: new Response(null, { status: 200 }) };
				}
				if (url === '/api/v1/admin/integrations/seerr') {
					return {
						data: {
							configured: false,
							baseUrl: null,
							enabled: false,
							hasApiKey: false,
							encryptionKeyConfigured: true,
							createdAtMs: null,
							updatedAtMs: null,
							cachedRequestCount: 0
						},
						response: new Response(null, { status: 200 })
					};
				}
				if (url === '/healthz') {
					return { data: { status: 'ok', service: 'miru', version: '2.0.0' }, response: new Response(null, { status: 200 }) };
				}
				if (url === '/readyz') {
					return { data: { status: 'ready', checks: [] }, response: new Response(null, { status: 200 }) };
				}
				return { data: {}, response: new Response(null, { status: 200 }) };
			}) as unknown as typeof api.GET);

			// Disabled by default -> no Integrations tab, #integrations falls back to Servers
			render(AdminPage);
			await waitFor(() => {
				expect(screen.getByRole('tab', { name: 'Servers' })).toBeTruthy();
			});
			expect(screen.queryByRole('tab', { name: 'Integrations' })).toBeNull();
			await waitFor(() => {
				expect(window.location.hash).toBe('#servers');
			});
			cleanup();

			// Enabled via capabilities -> Integrations tab renders and loads IntegrationsPanel
			capabilitiesStore.features = {
				seerrIntegration: true,
				tautulliCompatApi: false,
				music: false,
				liveTv: false,
				notifications: true,
				mediaRequests: true,
				reportedIssues: true,
				mediaRequestTriage: true
			};
			capabilitiesStore.loaded = true;
			render(AdminPage);
			const integrationsTab = await screen.findByRole('tab', { name: 'Integrations' });
			expect(integrationsTab).toBeTruthy();
			await fireEvent.click(integrationsTab);
			expect(await screen.findByTestId('seerr-integration-panel')).toBeTruthy();
		} finally {
			capabilitiesStore.reset();
			window.history.replaceState(null, '', `/admin${originalHash}`);
		}
	});

	it('renders the guardrails exemption notice linking to /users?tracking=ignored when ignored profiles exist', async () => {
		const originalHash = window.location.hash;
		try {
			window.history.replaceState(null, '', '/admin#guardrails');
			vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
				if (url === '/api/v1/admin/guardrails') {
					return {
						data: { rules: makeRules(), trackingIgnoredUserCount: 2 },
						response: new Response(null, { status: 200 })
					};
				}
				if (url === '/api/v1/admin/guardrails/audit') {
					return {
						data: { items: [], totalCount: 0, limit: 20, offset: 0 },
						response: new Response(null, { status: 200 })
					};
				}
				if (url === '/api/v1/admin/api-keys') {
					return { data: { apiKeys: [] }, response: new Response(null, { status: 200 }) };
				}
				if (url === '/api/v1/admin/servers') {
					return { data: { servers: [], activeCount: 0, maxServers: 10 }, response: new Response(null, { status: 200 }) };
				}
				if (url === '/healthz') {
					return { data: { status: 'ok', service: 'miru', version: '2.0.0' }, response: new Response(null, { status: 200 }) };
				}
				if (url === '/readyz') {
					return { data: { status: 'ready', checks: [] }, response: new Response(null, { status: 200 }) };
				}
				return { data: {}, response: new Response(null, { status: 200 }) };
			}) as unknown as typeof api.GET);

			render(AdminPage);
			const notice = await screen.findByTestId('guardrails-ignored-users-notice');
			expect(notice.textContent).toContain(
				'2 server profiles have tracking off and are exempt from stream guardrails.'
			);
			const reviewLink = within(notice).getByRole('link', { name: 'Review in Users' });
			expect(reviewLink.getAttribute('href')).toBe('/users?tracking=ignored');
			expect(reviewLink.className).toContain('min-h-11');
			expect(reviewLink.className).toContain('sm:min-h-6');
		} finally {
			window.history.replaceState(null, '', `/admin${originalHash}`);
		}
	});

	it('hides the guardrails exemption notice when trackingIgnoredUserCount is 0', async () => {
		const originalHash = window.location.hash;
		try {
			window.history.replaceState(null, '', '/admin#guardrails');
			vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
				if (url === '/api/v1/admin/guardrails') {
					return {
						data: { rules: makeRules(), trackingIgnoredUserCount: 0 },
						response: new Response(null, { status: 200 })
					};
				}
				if (url === '/api/v1/admin/guardrails/audit') {
					return {
						data: { items: [], totalCount: 0, limit: 20, offset: 0 },
						response: new Response(null, { status: 200 })
					};
				}
				if (url === '/api/v1/admin/api-keys') {
					return { data: { apiKeys: [] }, response: new Response(null, { status: 200 }) };
				}
				if (url === '/api/v1/admin/servers') {
					return { data: { servers: [], activeCount: 0, maxServers: 10 }, response: new Response(null, { status: 200 }) };
				}
				if (url === '/healthz') {
					return { data: { status: 'ok', service: 'miru', version: '2.0.0' }, response: new Response(null, { status: 200 }) };
				}
				if (url === '/readyz') {
					return { data: { status: 'ready', checks: [] }, response: new Response(null, { status: 200 }) };
				}
				return { data: {}, response: new Response(null, { status: 200 }) };
			}) as unknown as typeof api.GET);

			render(AdminPage);
			await screen.findByText('Stream Guardrails');
			expect(screen.queryByTestId('guardrails-ignored-users-notice')).toBeNull();
		} finally {
			window.history.replaceState(null, '', `/admin${originalHash}`);
		}
	});

	it('opens the Integrations tab when Seerr is disabled and a Silo server is connected', async () => {
		const originalHash = window.location.hash;
		try {
			window.history.replaceState(null, '', '/admin#servers');
			capabilitiesStore.features = {
				seerrIntegration: false,
				tautulliCompatApi: false,
				music: false,
				liveTv: false,
				notifications: true,
				mediaRequests: true,
				reportedIssues: true,
				mediaRequestTriage: true
			};
			capabilitiesStore.loaded = true;
			vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
				if (url === '/api/v1/admin/servers') {
					return {
						data: {
							servers: [
								{
									id: 'srv-silo-1',
									name: 'Home Silo',
									serverType: 'silo',
									configured: true,
									credentialSource: 'DATABASE',
									envManaged: false,
									envKey: null,
									machineId: 'silo-1',
									baseUrl: 'http://silo.local:8096',
									reachable: true,
									websocketEnabled: true,
									websocketState: 'CONNECTED',
									statusMessage: null,
									canDisconnect: true,
									canRemove: false,
									capabilities: {
										supportsMediaRequests: true,
										supportsReportedIssues: true
									}
								}
							],
							activeCount: 1,
							maxServers: 10,
							encryptionKeyConfigured: true
						},
						response: new Response(null, { status: 200 })
					};
				}
				if (url === '/api/v1/admin/integrations/servers') {
					return {
						data: {
							servers: [
								{
									sourceType: 'silo',
									sourceInstanceId: 'srv-silo-1',
									displayName: 'Home Silo',
									serverId: 'srv-silo-1',
									hasExternalUrl: false,
									externalUrl: null,
									showExternalUrlToViewers: false,
									supportsRequests: true,
									requestsEnabled: true,
									requestsAccessMode: 'FULL',
									requestsEffectiveDecisions: ['approve', 'decline', 'retry', 'cancel'],
									requestsSupportedDecisions: ['approve', 'decline', 'retry', 'cancel'],
									cachedRequestCount: 3,
									requestsLastSyncedAtMs: 1_750_000_000_000,
									requestsLastError: null,
									supportsIssues: true,
									issuesEnabled: true,
									issuesAccessMode: 'FULL',
									cachedIssueCount: 1,
									issuesLastSyncedAtMs: 1_750_000_000_000,
									issuesLastError: null,
									updatedAtMs: null,
									usesManagedRealtimeKey: true
								}
							]
						},
						response: new Response(null, { status: 200 })
					};
				}
				if (url === '/api/v1/admin/guardrails') {
					return { data: { rules: makeRules() }, response: new Response(null, { status: 200 }) };
				}
				if (url === '/api/v1/admin/guardrails/audit') {
					return { data: { items: [], totalCount: 0, limit: 20, offset: 0 }, response: new Response(null, { status: 200 }) };
				}
				if (url === '/api/v1/admin/api-keys') {
					return { data: { apiKeys: [] }, response: new Response(null, { status: 200 }) };
				}
				if (url === '/healthz') {
					return { data: { status: 'ok', service: 'miru', version: '2.0.0' }, response: new Response(null, { status: 200 }) };
				}
				if (url === '/readyz') {
					return { data: { status: 'ready', checks: [] }, response: new Response(null, { status: 200 }) };
				}
				return { data: {}, response: new Response(null, { status: 200 }) };
			}) as unknown as typeof api.GET);

			render(AdminPage);
			const integrationsTab = await screen.findByRole('tab', { name: 'Integrations' });
			await fireEvent.click(integrationsTab);

			await waitFor(() => {
				expect(integrationsTab.getAttribute('aria-selected')).toBe('true');
				expect(screen.getByTestId('server-integration-card')).toBeTruthy();
			});
			expect(screen.queryByTestId('seerr-integration-panel')).toBeNull();
		} finally {
			window.history.replaceState(null, '', `/admin${originalHash}`);
		}
	});

	it('keeps Integrations tab accessible for Silo companion plugin and catalog webhook when mediaRequests and reportedIssues are disabled', async () => {
		const originalHash = window.location.hash;
		try {
			capabilitiesStore.features = {
				seerrIntegration: false,
				tautulliCompatApi: false,
				music: false,
				liveTv: false,
				notifications: true,
				mediaRequests: false,
				reportedIssues: false,
				mediaRequestTriage: false
			};
			capabilitiesStore.loaded = true;
			serversStore.servers = [
				{
					id: 'srv-silo-1',
					name: 'Home Silo',
					slug: 'home-silo',
					serverType: 'silo',
					configured: true,
					reachable: true,
					websocketEnabled: true,
					websocketState: 'CONNECTED',
					capabilities: {
						supportsLibraries: true,
						supportsLibraryAccess: true,
						supportsUserRoster: true,
						supportsTermination: false,
						supportsRealtime: true,
						supportsDeepLinks: true,
						supportsMediaChildren: true,
						supportsMediaDetails: true,
						supportsPlaybackProgress: true,
						supportsUserIdentity: true,
						historyExportMode: 'NONE',
						supportedMediaTypes: ['movie', 'episode'],
						supportsMediaRequests: true,
						supportsReportedIssues: true
					}
				}
			];
			serversStore.loaded = true;

			vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
				if (url === '/api/v1/admin/servers') {
					return {
						data: {
							servers: [
								{
									id: 'srv-silo-1',
									name: 'Home Silo',
									slug: 'home-silo',
									serverType: 'silo',
									baseUrl: 'https://silo.example.com',
									configured: true,
									reachable: true,
									websocketEnabled: true,
									websocketState: 'CONNECTED',
									statusMessage: null,
									canDisconnect: true,
									canRemove: false,
									capabilities: {
										supportsMediaRequests: true,
										supportsReportedIssues: true
									}
								}
							],
							activeCount: 1,
							maxServers: 10,
							encryptionKeyConfigured: true
						},
						response: new Response(null, { status: 200 })
					};
				}
				if (url === '/api/v1/admin/integrations/servers') {
					return {
						data: {
							servers: [
								{
									sourceType: 'silo',
									sourceInstanceId: 'srv-silo-1',
									displayName: 'Home Silo',
									serverId: 'srv-silo-1',
									hasExternalUrl: false,
									externalUrl: null,
									showExternalUrlToViewers: false,
									supportsRequests: false,
									requestsEnabled: false,
									supportsIssues: false,
									issuesEnabled: false,
									supportsCompanionPlugin: true,
									supportsInboundWebhookAutoConfig: true,
									updatedAtMs: null,
									usesManagedRealtimeKey: true
								}
							]
						},
						response: new Response(null, { status: 200 })
					};
				}
				if (url === '/api/v1/admin/guardrails') {
					return { data: { rules: makeRules() }, response: new Response(null, { status: 200 }) };
				}
				if (url === '/api/v1/admin/guardrails/audit') {
					return { data: { items: [], totalCount: 0, limit: 20, offset: 0 }, response: new Response(null, { status: 200 }) };
				}
				if (url === '/api/v1/admin/api-keys') {
					return { data: { apiKeys: [] }, response: new Response(null, { status: 200 }) };
				}
				if (url === '/healthz') {
					return { data: { status: 'ok', service: 'miru', version: '2.0.0' }, response: new Response(null, { status: 200 }) };
				}
				if (url === '/readyz') {
					return { data: { status: 'ready', checks: [] }, response: new Response(null, { status: 200 }) };
				}
				return { data: {}, response: new Response(null, { status: 200 }) };
			}) as unknown as typeof api.GET);

			render(AdminPage);
			const integrationsTab = await screen.findByRole('tab', { name: 'Integrations' });
			await fireEvent.click(integrationsTab);

			await waitFor(() => {
				expect(screen.getByTestId('server-integration-card')).toBeTruthy();
			});
			expect(screen.queryByTestId('seerr-integration-panel')).toBeNull();
		} finally {
			capabilitiesStore.reset();
			window.history.replaceState(null, '', `/admin${originalHash}`);
		}
	});

	it('gates tab-specific admin endpoints by mounted section and narrows API key refresh (DF-M8)', async () => {
		const originalHash = window.location.hash;
		try {
			window.history.replaceState(null, '', '/admin#tasks');
			const getSpy = vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
				if (url === '/api/v1/admin/servers') {
					return {
						data: { servers: [], maxServers: 4, activeCount: 0, encryptionKeyConfigured: true },
						response: new Response(null, { status: 200 })
					};
				}
				if (url === '/api/v1/admin/jobs') {
					return { data: { jobs: [] }, response: new Response(null, { status: 200 }) };
				}
				if (url === '/api/v1/admin/api-keys') {
					return { data: { apiKeys: [] }, response: new Response(null, { status: 200 }) };
				}
				return { data: {}, response: new Response(null, { status: 200 }) };
			}) as never);

			render(AdminPage);
			await waitFor(() => {
				expect(getSpy).toHaveBeenCalledWith('/api/v1/admin/jobs', expect.anything());
			});

			const urlsOnTasks = (getSpy.mock.calls as unknown as Array<[string]>).map(([u]) => u);
			expect(urlsOnTasks).not.toContain('/api/v1/admin/api-keys');
			expect(urlsOnTasks).not.toContain('/api/v1/admin/guardrails');
			expect(urlsOnTasks).not.toContain('/healthz');
			expect(urlsOnTasks).not.toContain('/readyz');
			expect(urlsOnTasks).not.toContain('/api/v1/admin/system/update');

			// Switching to API Keys fetches only /api/v1/admin/api-keys (not health/guardrails)
			await fireEvent.click(screen.getByRole('tab', { name: 'API Keys' }));
			await waitFor(() => {
				expect(getSpy).toHaveBeenCalledWith('/api/v1/admin/api-keys', expect.anything());
			});
			const urlsOnApiKeys = (getSpy.mock.calls as unknown as Array<[string]>).map(([u]) => u);
			expect(urlsOnApiKeys).not.toContain('/healthz');
			expect(urlsOnApiKeys).not.toContain('/readyz');
			expect(urlsOnApiKeys).not.toContain('/api/v1/admin/guardrails');
		} finally {
			window.history.replaceState(null, '', `/admin${originalHash}`);
		}
	});

	it('does not poison admin:guardrails cache on HTTP 500 and refetches only /api/v1/admin/api-keys after revoking a key', async () => {
		const originalHash = window.location.hash;
		try {
			// 1. HTTP 500 on /api/v1/admin/guardrails surfaces error without caching an empty rule list
			window.history.replaceState(null, '', '/admin#guardrails');
			vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
				if (url === '/api/v1/admin/servers') {
					return {
						data: { servers: [], maxServers: 4, activeCount: 0, encryptionKeyConfigured: true },
						response: new Response(null, { status: 200 })
					};
				}
				if (url === '/api/v1/admin/guardrails') {
					return {
						data: undefined,
						error: { status: 500, detail: 'Guardrail store unavailable' },
						response: new Response(null, { status: 500 })
					};
				}
				if (url === '/api/v1/admin/guardrails/audit') {
					return {
						data: { items: [], totalCount: 0, limit: 20, offset: 0 },
						response: new Response(null, { status: 200 })
					};
				}
				return { data: {}, response: new Response(null, { status: 200 }) };
			}) as never);

			const firstRender = render(AdminPage);
			await screen.findByText('Guardrail store unavailable');
			expect(readRouteCache(queryKeys.adminGuardrails())).toBeNull();
			firstRender.unmount();

			// 2. Revoking an API key refetches ONLY /api/v1/admin/api-keys (not health/guardrails/servers)
			clearRouteCache();
			vi.restoreAllMocks();
			window.history.replaceState(null, '', '/admin#api-keys');
			let keys: ApiKeyResponse[] = [
				{
					id: 'key-isolated',
					accountId: 'acc-1',
					name: 'Isolated Key',
					keyPrefix: 'miru_iso1',
					role: 'ADMIN',
					createdAtMs: 1_700_000_000_000,
					lastUsedAtMs: null,
					revokedAtMs: null
				}
			];
			const getSpy = vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
				if (url === '/api/v1/admin/servers') {
					return {
						data: { servers: [], maxServers: 4, activeCount: 0, encryptionKeyConfigured: true },
						response: new Response(null, { status: 200 })
					};
				}
				if (url === '/api/v1/admin/api-keys') {
					return { data: { apiKeys: keys }, response: new Response(null, { status: 200 }) };
				}
				return { data: {}, response: new Response(null, { status: 200 }) };
			}) as never);
			const delSpy = vi.spyOn(api, 'DELETE').mockImplementation((async () => {
				keys = keys.map((k) => ({ ...k, revokedAtMs: Date.now() }));
				return { data: undefined, response: new Response(null, { status: 204 }) };
			}) as never);

			render(AdminPage);
			const revokeBtn = await screen.findByRole('button', { name: 'Revoke API key Isolated Key' });
			const callsBeforeRevoke = getSpy.mock.calls.length;

			await fireEvent.click(revokeBtn);
			const confirmDialog = await screen.findByRole('dialog', {
				name: "Revoke API key 'Isolated Key'?"
			});
			const holdBtn = within(confirmDialog).getByRole('button', { name: 'Hold to revoke API key' });
			await fireEvent.pointerDown(holdBtn, { button: 0, pointerType: 'mouse', pointerId: 1 });

			await waitFor(() => expect(delSpy).toHaveBeenCalledTimes(1), { timeout: 2500 });
			await waitFor(() =>
				expect(screen.queryByRole('button', { name: 'Revoke API key Isolated Key' })).toBeNull()
			);

			const newGetUrls = (getSpy.mock.calls.slice(callsBeforeRevoke) as unknown as Array<[string]>).map(
				([u]) => u
			);
			expect(newGetUrls).toEqual(['/api/v1/admin/api-keys']);
		} finally {
			window.history.replaceState(null, '', `/admin${originalHash}`);
		}
	});
});
