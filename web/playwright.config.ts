import { defineConfig, devices, type ReporterDescription } from '@playwright/test';

const isCI = Boolean(process.env.CI);
const blobName = process.env.PLAYWRIGHT_BLOB_NAME?.trim();

const reporters: ReporterDescription[] = [
	['list'],
	['html', { open: 'never', outputFolder: 'playwright-report' }]
];

if (blobName) {
	reporters.push(['blob', { outputDir: 'blob-report', fileName: `report-${blobName}.zip` }]);
}

export default defineConfig({
	testDir: './e2e',
	fullyParallel: false,
	forbidOnly: isCI,
	retries: isCI ? 1 : 0,
	workers: isCI ? 4 : 4,
	timeout: 60_000,
	expect: {
		timeout: 15_000
	},
	reporter: reporters,
	outputDir: 'test-results',
	use: {
		trace: 'retain-on-failure',
		screenshot: 'only-on-failure',
		video: 'retain-on-failure',
		actionTimeout: 15_000,
		navigationTimeout: 20_000
	},
	projects: [
		{
			name: 'chromium',
			use: { ...devices['Desktop Chrome'] }
		}
	]
});
