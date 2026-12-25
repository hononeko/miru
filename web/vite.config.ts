import adapter from '@sveltejs/adapter-static';
import { sveltekit } from '@sveltejs/kit/vite';
import { vitePreprocess } from '@sveltejs/vite-plugin-svelte';
import tailwindcss from '@tailwindcss/vite';
import type { Plugin } from 'vite';
import { defineConfig } from 'vitest/config';

const apiTarget = process.env.MIRU_API_URL || 'http://localhost:8080';

const clientChunkConsolidation: Plugin = {
	name: 'miru-client-chunk-consolidation',
	apply: 'build',
	configEnvironment(name) {
		if (name !== 'client') return;
		return {
			build: {
				rolldownOptions: {
					output: {
						codeSplitting: {
							groups: [
								{
									name: 'svelte-runtime',
									test: (id) =>
										id.includes('/node_modules/svelte/') ||
										id.includes('/node_modules/@sveltejs/kit/src/runtime/app/'),
									priority: 40
								},
								{
									name: 'lucide-shared',
									test: /\/node_modules\/@lucide\/svelte\//,
									minShareCount: 2,
									priority: 30
								},
								{
									name: 'bits-ui',
									test: /\/node_modules\/(bits-ui|@floating-ui|runed|svelte-toolbelt|tabbable|focus-trap|aria-hidden)\//,
									priority: 25
								},
								{
									name: 'app-core',
									test: (id) =>
										id.includes('/src/lib/') &&
										!/\/src\/lib\/(admin\/|analytics\/|format\/|providers\/|mediaTypes\.ts|asyncJobPoller\.ts|tautulliUpload\.ts|tracearrImport\.ts|serverHistoryImport\.ts|duplicateReconciliation\.ts|staleMediaCsv\.ts|zombieRequestsCsv\.ts|requestFunnel\.ts|storageRoi\.ts|heatmap\.ts|avatarUpload\.ts|historySearchShorthand\.ts|releaseNotes\.ts|query\/createMiruPaginatedQuery\.svelte\.ts)/.test(
											id
										),
									minShareCount: 2,
									maxModuleSize: 8_000,
									priority: 10
								}
							]
						}
					}
				}
			}
		};
	}
};

const forbidTestingInProdBuild: Plugin = {
	name: 'miru-forbid-testing-in-prod-build',
	apply: 'build',
	enforce: 'pre',
	resolveId(source, importer) {
		if (source === '$testing' || source.startsWith('$testing/')) {
			throw new Error(
				`Production build cannot import test-only helper "${source}"` +
					(importer ? ` (imported from ${importer})` : '')
			);
		}
		return null;
	},
	load(id) {
		if (id.replace(/\\/g, '/').includes('/src/testing/')) {
			throw new Error(`Production build cannot bundle test-only module "${id}"`);
		}
		return null;
	}
};

export default defineConfig({
	plugins: [
		...(process.env.VITEST ? [] : [tailwindcss(), clientChunkConsolidation, forbidTestingInProdBuild]),
		sveltekit({
			preprocess: vitePreprocess(),
			adapter: adapter({
				pages: 'build',
				assets: 'build',
				fallback: 'index.html',
				precompress: true,
				strict: true
			}),
			alias: {
				$lib: 'src/lib',
				$components: 'src/lib/components',
				$api: 'src/lib/api',
				$stores: 'src/lib/stores',
				$testing: 'src/testing'
			}
		})
	],
	resolve: process.env.VITEST ? { conditions: ['browser'] } : undefined,
	server: {
		port: 5173,
		proxy: {
			'/api': {
				target: apiTarget,
				changeOrigin: true
			},
			'/healthz': {
				target: apiTarget,
				changeOrigin: true
			},
			'/readyz': {
				target: apiTarget,
				changeOrigin: true
			}
		}
	},
	test: {
		pool: 'threads',
		environment: 'happy-dom',
		setupFiles: ['src/test-setup.ts'],
		include: ['src/**/*.{test,spec}.{js,ts}']
	}
});
