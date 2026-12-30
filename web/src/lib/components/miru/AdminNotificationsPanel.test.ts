import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api } from '$api/client';
import type { AdminNotificationPolicyResponse, AdminNotificationTopicPolicyDto } from '$api/types';
import Toaster from '$components/ui/Toaster.svelte';
import { browserNotificationsStore } from '$lib/notifications/browserNotifications.svelte';
import { clearRouteCache, readRouteCache, writeRouteCache } from '$lib/routeCache';
import { queryKeys } from '$lib/query/queryKeys';
import { toastsStore } from '$stores/toasts.svelte';
import AdminNotificationsPanel from './AdminNotificationsPanel.svelte';

const ok = <T>(data: T) => ({ data, response: new Response(null, { status: 200 }) }) as never;

function topicPolicy(
	overrides: Partial<AdminNotificationTopicPolicyDto> & {
		topic: AdminNotificationTopicPolicyDto['topic'];
	}
): AdminNotificationTopicPolicyDto {
	return {
		category: 'requests',
		group: 'alerts',
		audience: 'admin',
		supportedModes: ['off', 'in_app', 'in_app_and_push'],
		defaultMode: 'in_app_and_push',
		policyMode: 'in_app_and_push',
		customized: false,
		capabilityGate: 'media_requests',
		featureActive: true,
		...overrides
	};
}

function makePolicyResponse(
	overrides: Partial<AdminNotificationPolicyResponse> = {}
): AdminNotificationPolicyResponse {
	return {
		webPush: {
			envEnabled: true,
			encryptionKeyConfigured: true,
			policyEnabled: true,
			effectiveEnabled: true,
			disabledReason: null,
			subject: 'mailto:alerts@miru.local'
		},
		hasCustomizations: false,
		updatedAtMs: 1_000,
		topics: [
			topicPolicy({
				topic: 'media_requests_available',
				audience: 'all_users',
				featureActive: false
			}),
			topicPolicy({
				topic: 'media_requests_pending',
				audience: 'admin',
				group: 'alerts',
				featureActive: true
			}),
			topicPolicy({
				topic: 'backups_failed',
				category: 'backups',
				audience: 'admin',
				group: 'alerts',
				capabilityGate: 'sqlite_backups',
				featureActive: false
			}),
			topicPolicy({
				topic: 'scheduled_tasks_completed',
				category: 'tasks',
				audience: 'admin',
				group: 'actions',
				supportedModes: ['off', 'in_app'],
				defaultMode: 'in_app',
				policyMode: 'in_app',
				capabilityGate: 'none',
				featureActive: true
			})
		],
		...overrides
	};
}

describe('AdminNotificationsPanel', () => {
	beforeEach(() => {
		clearRouteCache();
		browserNotificationsStore.reset();
		toastsStore.reset();
		vi.spyOn(browserNotificationsStore, 'refreshServerConfig').mockResolvedValue();
	});

	afterEach(() => {
		vi.restoreAllMocks();
		cleanup();
		clearRouteCache();
		browserNotificationsStore.reset();
		toastsStore.reset();
	});

	it('renders Web Push runtime toggle, disabled env states, grouped topics, cross-links, and hides inactive SQLite backups', async () => {
		vi.spyOn(api, 'GET').mockResolvedValueOnce(ok(makePolicyResponse()));

		render(AdminNotificationsPanel);

		await waitFor(() => {
			expect(screen.getByRole('heading', { name: 'Web Push Delivery (VAPID)' })).toBeTruthy();
		});
		expect(screen.getByText('mailto:alerts@miru.local')).toBeTruthy();
		expect(screen.getByRole('link', { name: /Your personal preferences/i }).getAttribute('href')).toBe(
			'/settings#notifications'
		);
		expect(screen.getByRole('link', { name: /External webhooks/i }).getAttribute('href')).toBe(
			'/admin#webhooks'
		);

		expect(screen.getByRole('heading', { name: 'Viewer Notifications' })).toBeTruthy();
		expect(screen.getByRole('heading', { name: 'Admin Alerts & Activity' })).toBeTruthy();
		expect(screen.getByRole('heading', { name: 'Admin Background Actions' })).toBeTruthy();

		// Inactive non-SQLite topic remains configurable with Inactive tag
		const viewerRow = screen.getByTestId('admin-policy-row-media_requests_available');
		expect(within(viewerRow).getByText('Inactive')).toBeTruthy();
		expect(within(viewerRow).getByRole('radiogroup')).toBeTruthy();

		// Inactive uncustomized SQLite backups row is hidden
		expect(screen.queryByTestId('admin-policy-row-backups_failed')).toBeNull();

		// Inactive customized SQLite backups row stays visible so admins can inspect or revert it
		cleanup();
		clearRouteCache();
		vi.spyOn(api, 'GET').mockResolvedValueOnce(
			ok(
				makePolicyResponse({
					hasCustomizations: true,
					topics: makePolicyResponse().topics.map((t) =>
						t.topic === 'backups_failed' ? { ...t, policyMode: 'off', customized: true } : t
					)
				})
			)
		);
		render(AdminNotificationsPanel);
		const customBackupRow = await screen.findByTestId('admin-policy-row-backups_failed');
		expect(within(customBackupRow).getByText('Inactive')).toBeTruthy();
		expect(within(customBackupRow).getByText('Custom')).toBeTruthy();

		// Env-disabled state disables the switch and shows explicit env message
		cleanup();
		clearRouteCache();
		vi.spyOn(api, 'GET').mockResolvedValueOnce(
			ok(
				makePolicyResponse({
					webPush: {
						envEnabled: false,
						encryptionKeyConfigured: true,
						policyEnabled: true,
						effectiveEnabled: false,
						disabledReason: 'env_disabled',
						subject: null
					}
				})
			)
		);
		render(AdminNotificationsPanel);
		const envSwitch = (await screen.findByRole('switch', {
			name: /Enable Web Push for closed & mobile PWAs/i
		})) as HTMLButtonElement;
		expect(envSwitch.disabled).toBe(true);
		expect(screen.getByTestId('admin-web-push-section').textContent).toContain('WEB_PUSH_ENABLED=false');

		// Missing encryption key disables the switch and shows explicit key message
		cleanup();
		clearRouteCache();
		vi.spyOn(api, 'GET').mockResolvedValueOnce(
			ok(
				makePolicyResponse({
					webPush: {
						envEnabled: true,
						encryptionKeyConfigured: false,
						policyEnabled: true,
						effectiveEnabled: false,
						disabledReason: 'encryption_key_missing',
						subject: null
					}
				})
			)
		);
		render(AdminNotificationsPanel);
		const keySwitch = (await screen.findByRole('switch', {
			name: /Enable Web Push for closed & mobile PWAs/i
		})) as HTMLButtonElement;
		expect(keySwitch.disabled).toBe(true);
		expect(screen.getByTestId('admin-web-push-section').textContent).toContain('MIRU_ENCRYPTION_KEY');
	});

	it('updates Web Push and topic policies, invalidates personal preferences cache, handles 503 rollback, and resets policy', async () => {
		const initial = makePolicyResponse();
		vi.spyOn(api, 'GET').mockResolvedValueOnce(ok(initial));
		writeRouteCache(queryKeys.accountNotificationPreferences(), { cached: true });

		const putSpy = vi
			.spyOn(api, 'PUT')
			.mockResolvedValueOnce(
				ok(
					makePolicyResponse({
						webPush: {
							...initial.webPush,
							policyEnabled: false,
							effectiveEnabled: false,
							disabledReason: 'admin_policy_disabled'
						},
						hasCustomizations: true
					})
				)
			)
			.mockResolvedValueOnce({
				error: { title: 'Service Unavailable', detail: 'Active leader required', status: 503 },
				response: new Response(null, { status: 503 })
			} as never)
			.mockResolvedValueOnce(
				ok(
					makePolicyResponse({
						hasCustomizations: true,
						topics: initial.topics.map((t) =>
							t.topic === 'media_requests_pending'
								? { ...t, policyMode: 'off', customized: true }
								: t
						)
					})
				)
			);
		const postSpy = vi.spyOn(api, 'POST').mockResolvedValueOnce(ok(initial));

		render(AdminNotificationsPanel);
		render(Toaster);

		const pushSwitch = await screen.findByRole('switch', {
			name: /Enable Web Push for closed & mobile PWAs/i
		});
		await fireEvent.click(pushSwitch);

		await waitFor(() => {
			expect(putSpy).toHaveBeenCalledWith('/api/v1/admin/notifications/policy', {
				body: { webPushEnabled: false }
			});
			expect(pushSwitch.getAttribute('aria-checked')).toBe('false');
			expect(browserNotificationsStore.refreshServerConfig).toHaveBeenCalled();
			expect(readRouteCache(queryKeys.accountNotificationPreferences())).toBeNull();
			const toast = screen.getByTestId('miru-toast');
			expect(toast.dataset.toastVariant).toBe('compact');
			expect(toast.dataset.toastKey).toBe('admin:notifications:policy');
			expect(toast.textContent).toContain('Web Push paused');
		});

		// 503 follower standby rolls back topic selection and replaces toast with sticky error toast
		const pendingRow = screen.getByTestId('admin-policy-row-media_requests_pending');
		await fireEvent.click(within(pendingRow).getByRole('radio', { name: 'Off' }));
		await waitFor(() => {
			const errorToast = screen.getByTestId('miru-toast');
			expect(errorToast.dataset.toastTone).toBe('error');
			expect(errorToast.textContent).toContain('Active leader required');
		});
		expect(
			within(pendingRow).getByRole('radio', { name: 'In-app + Push' }).getAttribute('aria-checked')
		).toBe('true');

		// Retry succeeds and replaces error toast with compact Policy saved toast
		await fireEvent.click(within(pendingRow).getByRole('radio', { name: 'Off' }));
		await waitFor(() => {
			expect(within(pendingRow).getByRole('radio', { name: 'Off' }).getAttribute('aria-checked')).toBe(
				'true'
			);
			const savedToast = screen.getByTestId('miru-toast');
			expect(savedToast.dataset.toastTone).toBe('success');
			expect(savedToast.dataset.toastVariant).toBe('compact');
			expect(savedToast.textContent).toContain('Policy saved');
		});

		// Reset to defaults restores policy and updates compact toast
		await fireEvent.click(screen.getByRole('button', { name: 'Reset to defaults' }));
		await waitFor(() => {
			expect(postSpy).toHaveBeenCalledWith('/api/v1/admin/notifications/policy/reset');
			expect(screen.queryByRole('button', { name: 'Reset to defaults' })).toBeNull();
			expect(screen.getByTestId('miru-toast').textContent).toContain('Reset to defaults');
		});
	});

	it('serializes rapid policy change followed immediately by Reset to defaults so PUT never overwrites reset', async () => {
		const initial = makePolicyResponse({
			hasCustomizations: true,
			topics: makePolicyResponse().topics.map((t) =>
				t.topic === 'media_requests_pending' ? { ...t, policyMode: 'in_app', customized: true } : t
			)
		});
		const callOrder: string[] = [];
		let resolvePut!: (value: unknown) => void;
		const putPromise = new Promise((resolve) => {
			resolvePut = resolve;
		});

		vi.spyOn(api, 'GET').mockResolvedValueOnce(ok(initial));
		const putSpy = vi.spyOn(api, 'PUT').mockImplementationOnce((async () => {
			callOrder.push('PUT:start');
			const res = await putPromise;
			callOrder.push('PUT:end');
			return res;
		}) as never);
		const postSpy = vi.spyOn(api, 'POST').mockImplementationOnce((async () => {
			callOrder.push('RESET:start');
			return ok(makePolicyResponse({ hasCustomizations: false }));
		}) as never);

		render(AdminNotificationsPanel);
		const pendingRow = await screen.findByTestId('admin-policy-row-media_requests_pending');

		await fireEvent.click(within(pendingRow).getByRole('radio', { name: 'Off' }));
		await fireEvent.click(screen.getByRole('button', { name: 'Reset to defaults' }));

		expect(putSpy).toHaveBeenCalledTimes(1);
		expect(postSpy).not.toHaveBeenCalled();

		resolvePut(
			ok(
				makePolicyResponse({
					hasCustomizations: true,
					topics: makePolicyResponse().topics.map((t) =>
						t.topic === 'media_requests_pending' ? { ...t, policyMode: 'off', customized: true } : t
					)
				})
			)
		);

		await waitFor(() => {
			expect(postSpy).toHaveBeenCalledWith('/api/v1/admin/notifications/policy/reset');
			expect(
				within(pendingRow).getByRole('radio', { name: 'In-app + Push' }).getAttribute('aria-checked')
			).toBe('true');
			expect(screen.queryByRole('button', { name: 'Reset to defaults' })).toBeNull();
		});
		expect(callOrder).toEqual(['PUT:start', 'PUT:end', 'RESET:start']);
	});

	it('hides uncustomized media request and reported issue rows when locked off via deployment flags', async () => {
		const { capabilitiesStore } = await import('$stores/capabilities.svelte');
		capabilitiesStore.loaded = true;
		capabilitiesStore.features = {
			...capabilitiesStore.features,
			notifications: true,
			mediaRequests: false,
			reportedIssues: false
		};

		vi.spyOn(api, 'GET').mockResolvedValueOnce(
			ok(
				makePolicyResponse({
					topics: [
						...makePolicyResponse().topics.map((t) =>
							t.topic === 'media_requests_pending'
								? { ...t, policyMode: 'off' as const, customized: true, featureActive: false }
								: t.capabilityGate === 'media_requests'
									? { ...t, featureActive: false, customized: false }
									: t
						),
						topicPolicy({
							topic: 'media_issues_reported',
							category: 'issues',
							audience: 'admin',
							group: 'alerts',
							capabilityGate: 'reported_issues',
							featureActive: false,
							customized: false
						})
					]
				})
			)
		);

		render(AdminNotificationsPanel);

		// Customized topic remains visible so admin can reset it; uncustomized locked-off topics are hidden.
		expect(await screen.findByTestId('admin-policy-row-media_requests_pending')).toBeTruthy();
		expect(screen.queryByTestId('admin-policy-row-media_requests_available')).toBeNull();
		expect(screen.queryByTestId('admin-policy-row-media_issues_reported')).toBeNull();
		expect(screen.getByTestId('admin-policy-row-scheduled_tasks_completed')).toBeTruthy();
	});
});
