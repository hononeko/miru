import { describe, expect, it } from 'vitest';
import {
	canUseSelfServiceLinking,
	formatCountdownMmSs,
	formatLinkSourceLabel,
	formatSelfLinkFlowLabel,
	formatSiloDeviceCode,
	linkSourceTagTone
} from './selfLinking';

describe('selfLinking helpers', () => {
	it('formats flow labels including Silo Device Login', () => {
		expect(formatSelfLinkFlowLabel('QUICK_CONNECT')).toBe('Quick Connect');
		expect(formatSelfLinkFlowLabel('PLEX_PIN_OAUTH')).toBe('Plex Sign-In');
		expect(formatSelfLinkFlowLabel('SILO_DEVICE_LOGIN')).toBe('Silo Device Login');
	});

	it('formats 8-character Silo device codes as 4+4 groups while preserving non-8-char codes', () => {
		expect(formatSiloDeviceCode('48217730')).toBe('4821 7730');
		expect(formatSiloDeviceCode('4821-7730')).toBe('4821 7730');
		expect(formatSiloDeviceCode(' 4821 7730 ')).toBe('4821 7730');
		expect(formatSiloDeviceCode('ABCD-EFGH')).toBe('ABCD EFGH');
		expect(formatSiloDeviceCode('123456')).toBe('123456');
		expect(formatSiloDeviceCode('   ')).toBe('');
		expect(formatSiloDeviceCode(null)).toBe('');
		expect(formatSiloDeviceCode(undefined)).toBe('');
	});

	it('formats countdown, provenance labels, tones, and interactive session eligibility', () => {
		expect(formatCountdownMmSs(180_000)).toBe('03:00');
		expect(formatCountdownMmSs(-5_000)).toBe('00:00');
		expect(formatLinkSourceLabel('SELF_VERIFIED')).toBe('Self-linked');
		expect(formatLinkSourceLabel('AUTO_EMAIL')).toBe('Linked by email');
		expect(formatLinkSourceLabel('ADMIN_MANUAL')).toBe('Admin-linked');
		expect(formatLinkSourceLabel(null)).toBeNull();
		expect(linkSourceTagTone('SELF_VERIFIED')).toBe('accent');
		expect(linkSourceTagTone('ADMIN_MANUAL')).toBe('neutral');
		expect(
			canUseSelfServiceLinking({
				loading: false,
				authenticated: true,
				authMode: 'local',
				principal: { authSource: 'SESSION_COOKIE' } as never
			})
		).toBe(true);
		expect(
			canUseSelfServiceLinking({
				loading: false,
				authenticated: true,
				authMode: 'local',
				principal: { authSource: 'API_KEY' } as never
			})
		).toBe(false);
	});
});
