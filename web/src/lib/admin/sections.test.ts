import { describe, expect, it } from 'vitest';
import {
	ADMIN_SECTIONS,
	getVisibleAdminSections,
	parseAdminSection,
	resolveActiveAdminSection
} from './sections';

describe('shared ADMIN_SECTIONS registry', () => {
	it('defines the canonical ordered admin sections including integrations and backups', () => {
		expect(ADMIN_SECTIONS.map((s) => s.id)).toEqual([
			'servers',
			'integrations',
			'webhooks',
			'api-keys',
			'guardrails',
			'notifications',
			'tasks',
			'backups',
			'import'
		]);
		expect(ADMIN_SECTIONS.every((s) => s.href === `/admin#${s.id}`)).toBe(true);
	});

	it('omits integrations when Seerr integration is disabled while always keeping backups', () => {
		const withoutSeerr = getVisibleAdminSections({ seerrIntegrationEnabled: false });
		expect(withoutSeerr.map((s) => s.id)).toEqual([
			'servers',
			'webhooks',
			'api-keys',
			'guardrails',
			'notifications',
			'tasks',
			'backups',
			'import'
		]);

		const withSeerr = getVisibleAdminSections({ seerrIntegrationEnabled: true });
		expect(withSeerr.map((s) => s.id)).toEqual([
			'servers',
			'integrations',
			'webhooks',
			'api-keys',
			'guardrails',
			'notifications',
			'tasks',
			'backups',
			'import'
		]);

		const withRequestServerOnly = getVisibleAdminSections({
			seerrIntegrationEnabled: false,
			hasMediaRequestServer: true
		});
		expect(withRequestServerOnly.map((s) => s.id)).toEqual([
			'servers',
			'integrations',
			'webhooks',
			'api-keys',
			'guardrails',
			'notifications',
			'tasks',
			'backups',
			'import'
		]);

		const withoutNotifications = getVisibleAdminSections({
			seerrIntegrationEnabled: false,
			hasCapabilityIntegrationServer: true,
			notificationsEnabled: false
		});
		expect(withoutNotifications.map((s) => s.id)).toEqual([
			'servers',
			'integrations',
			'webhooks',
			'api-keys',
			'guardrails',
			'tasks',
			'backups',
			'import'
		]);
	});

	it('parses and resolves active sections from query params, hashes, and liveHash', () => {
		expect(parseAdminSection('  BACKUPS ')).toBe('backups');
		expect(parseAdminSection('notifications')).toBe('notifications');
		expect(parseAdminSection('integrations')).toBe('integrations');
		expect(parseAdminSection('accounts')).toBeNull();
		expect(parseAdminSection(null)).toBeNull();

		expect(
			resolveActiveAdminSection(new URL('http://localhost/admin#backups'), {
				seerrIntegrationEnabled: false
			})
		).toBe('backups');

		expect(
			resolveActiveAdminSection(new URL('http://localhost/admin#integrations'), {
				seerrIntegrationEnabled: true
			})
		).toBe('integrations');

		expect(
			resolveActiveAdminSection(new URL('http://localhost/admin#integrations'), {
				seerrIntegrationEnabled: false
			})
		).toBe('servers');

		expect(
			resolveActiveAdminSection(new URL('http://localhost/admin?section=tasks#webhooks'), {
				seerrIntegrationEnabled: false
			})
		).toBe('tasks');

		expect(
			resolveActiveAdminSection(new URL('http://localhost/admin#notifications'), {
				seerrIntegrationEnabled: false,
				notificationsEnabled: false
			})
		).toBe('servers');

		expect(
			resolveActiveAdminSection(new URL('http://localhost/admin#servers'), {
				seerrIntegrationEnabled: false,
				liveHash: '#backups'
			})
		).toBe('backups');
	});
});
