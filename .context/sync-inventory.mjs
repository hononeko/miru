#!/usr/bin/env node
// sync-inventory prints the Miru structural inventory derived from the codebase,
// and with --check verifies that .context/ and AGENTS.md still match the repository.
//
//   bun .context/sync-inventory.mjs          # inventory tables
//   bun .context/sync-inventory.mjs --check  # drift check, exit 1 on drift
//   (also runs directly with node)

import fs from 'node:fs';
import path from 'node:path';
import process from 'node:process';

const CONTEXT_DIR = '.context';
const AGENTS_FILE = 'AGENTS.md';
const WEB_AGENTS_FILE = 'web/AGENTS.md';
const BACKEND_MODULES = [
	'miru-core',
	'miru-runtime',
	'miru-services',
	'miru-auth',
	'miru-analytics',
	'miru-persistence',
	'miru-adapters',
	'miru-importers',
	'miru-api',
	'miru-app'
];
const KOTLIN_ROOTS = BACKEND_MODULES.map((m) => `${m}/src/main/kotlin/app/hononeko/miru`);
const TEST_FIXTURE_ROOTS = BACKEND_MODULES.map((m) => `${m}/src/testFixtures/kotlin/app/hononeko/miru`);
const API_ROOT = 'miru-api/src/main/kotlin/app/hononeko/miru';
const SERVICE_DIRS = [
	'miru-services/src/main/kotlin/app/hononeko/miru/service',
	'miru-auth/src/main/kotlin/app/hononeko/miru/auth/service',
	'miru-analytics/src/main/kotlin/app/hononeko/miru/analytics/service',
	'miru-app/src/main/kotlin/app/hononeko/miru/service/http'
];
const TABLE_DIR = 'miru-persistence/src/main/kotlin/app/hononeko/miru/persistence/table';
const REPO_DIRS = [
	'miru-core/src/main/kotlin/app/hononeko/miru/persistence/repository',
	'miru-core/src/main/kotlin/app/hononeko/miru/analytics/persistence',
	'miru-persistence/src/main/kotlin/app/hononeko/miru/persistence/exposed'
];
const SQLITE_MIG_DIR = 'miru-persistence/src/main/resources/db/migration/sqlite';
const POSTGRES_MIG_DIR = 'miru-persistence/src/main/resources/db/migration/postgres';
const WEB_ROUTES_DIR = 'web/src/routes';
const WEB_STORES_DIR = 'web/src/lib/stores';
const HELM_TEMPLATES_DIR = 'charts/miru/templates';
const WORKFLOWS_DIR = '.github/workflows';
const MAX_LINES = 180;
const MAX_BYTES = 24000;
const MAX_LINE_CHARS = 900;

const PATH_PREFIXES = [
	'src/',
	'miru-core/',
	'miru-runtime/',
	'miru-services/',
	'miru-auth/',
	'miru-analytics/',
	'miru-persistence/',
	'miru-adapters/',
	'miru-importers/',
	'miru-api/',
	'miru-app/',
	'build-logic/',
	'web/',
	'charts/',
	'docs/',
	'config/',
	'gradle/',
	'native/',
	'telemetry-worker/',
	'benchmarks/',
	'.github/',
	'.githooks/',
	'.context/'
];

const CONTEXT_REL_PREFIXES = ['domains/', 'flows/'];

// Build outputs referenced in prose that do not exist on a clean checkout.
const IGNORED_BUILD_PATHS = new Set([
	'web/build',
	'miru-app/build/libs/miru-all.jar',
	'build/reports/kover/report.xml'
]);

const DIGEST_RE = /sha256:[0-9a-f]{12,}/i;
const VERSION_TAG_RE = /[A-Za-z0-9_/-]:v?\d+\.\d+\.\d+/;
const LINE_LINK_RE = /#L\d+/;
const INLINE_HEADING_RE = /\S\s+#{2,6}\s+\S/;
const TABLE_DEF_RE = /^object\s+(\w+)\s*:\s*Table\("([^"]+)"\)/gm;

function toPosix(p) {
	return p.split(path.sep).join('/');
}

function isTokenBoundaryChar(ch) {
	if (!ch) return true;
	const code = ch.charCodeAt(0);
	const isAlphaNum =
		(code >= 48 && code <= 57) || (code >= 65 && code <= 90) || (code >= 97 && code <= 122);
	return !(isAlphaNum || ch === '_' || ch === '.' || ch === '/' || ch === '-');
}

function containsToken(haystack, token) {
	let fromIndex = 0;
	while (fromIndex <= haystack.length - token.length) {
		const idx = haystack.indexOf(token, fromIndex);
		if (idx === -1) return false;
		const before = idx === 0 ? '' : haystack[idx - 1];
		const after = idx + token.length >= haystack.length ? '' : haystack[idx + token.length];
		if (isTokenBoundaryChar(before) && isTokenBoundaryChar(after)) {
			return true;
		}
		fromIndex = idx + 1;
	}
	return false;
}

function trimEdgeChars(str, leadingChars, trailingChars) {
	let start = 0;
	let end = str.length;
	while (start < end && leadingChars.includes(str[start])) start++;
	while (end > start && trailingChars.includes(str[end - 1])) end--;
	return str.slice(start, end);
}

function walkFiles(dir, predicate = () => true) {
	if (!fs.existsSync(dir)) return [];
	const results = [];
	const stack = [dir];
	while (stack.length > 0) {
		const current = stack.pop();
		const entries = fs.readdirSync(current, { withFileTypes: true });
		for (const entry of entries) {
			const full = path.join(current, entry.name);
			if (entry.isDirectory()) {
				stack.push(full);
			} else if (entry.isFile()) {
				const rel = toPosix(full);
				if (predicate(rel, entry.name)) {
					results.push(rel);
				}
			}
		}
	}
	return results.sort();
}

function discoverInventory() {
	const ktFiles = KOTLIN_ROOTS.flatMap((root) => walkFiles(root, (_rel, name) => name.endsWith('.kt'))).sort();
	const packages = [...new Set(ktFiles.map((f) => toPosix(path.dirname(f))))].sort();

	const routes = walkFiles(API_ROOT, (_rel, name) => name.endsWith('Routes.kt'));
	const services = SERVICE_DIRS.flatMap((dir) => walkFiles(dir, (_rel, name) => name.endsWith('.kt'))).sort();

	const tables = [];
	for (const tableFile of walkFiles(TABLE_DIR, (_rel, name) => name.endsWith('.kt'))) {
		const content = fs.readFileSync(tableFile, 'utf8');
		for (const match of content.matchAll(TABLE_DEF_RE)) {
			tables.push({
				objectName: match[1],
				sqlName: match[2],
				file: tableFile
			});
		}
	}
	tables.sort((a, b) => a.sqlName.localeCompare(b.sqlName));

	const repositories = REPO_DIRS.flatMap((dir) => walkFiles(dir, (_rel, name) => name.endsWith('Repository.kt'))).sort();

	const sqliteMigrations = walkFiles(SQLITE_MIG_DIR, (_rel, name) => name.endsWith('.sql')).map((f) =>
		path.basename(f)
	);
	const postgresMigrations = walkFiles(POSTGRES_MIG_DIR, (_rel, name) => name.endsWith('.sql')).map((f) =>
		path.basename(f)
	);

	const webRoutes = walkFiles(WEB_ROUTES_DIR, (_rel, name) => name === '+page.svelte');
	const webStores = walkFiles(WEB_STORES_DIR, (_rel, name) => name.endsWith('.svelte.ts'));

	const helmTemplates = walkFiles(HELM_TEMPLATES_DIR, (_rel, name) => name.endsWith('.yaml'));
	const workflows = walkFiles(WORKFLOWS_DIR, (_rel, name) => name.endsWith('.yml') || name.endsWith('.yaml'));

	const testFixtures = TEST_FIXTURE_ROOTS.flatMap((root) =>
		walkFiles(root, (_rel, name) => name.endsWith('.kt'))
	).sort();

	return {
		packages,
		routes,
		services,
		tables,
		repositories,
		sqliteMigrations,
		postgresMigrations,
		webRoutes,
		webStores,
		helmTemplates,
		workflows,
		testFixtures
	};
}

function printInventory(inv) {
	console.log('\n## Backend Kotlin Packages\n');
	console.log('| Package Path |');
	console.log('|---|');
	for (const pkg of inv.packages) {
		console.log(`| \`${pkg}\` |`);
	}

	console.log('\n## HTTP Route Modules & Services\n');
	console.log('Routes: ' + inv.routes.map((r) => `\`${path.basename(r)}\``).join(', '));
	console.log('Services: ' + inv.services.map((s) => `\`${path.basename(s)}\``).join(', '));

	console.log('\n## Database Tables & Repositories\n');
	console.log('| SQL Table | Exposed Object | File |');
	console.log('|---|---|---|');
	for (const t of inv.tables) {
		console.log(`| \`${t.sqlName}\` | \`${t.objectName}\` | \`${t.file}\` |`);
	}
	console.log('\nRepositories: ' + inv.repositories.map((r) => `\`${path.basename(r)}\``).join(', '));
	console.log(
		`Migrations: ${inv.sqliteMigrations.length} SQLite, ${inv.postgresMigrations.length} PostgreSQL`
	);

	console.log('\n## Frontend Routes & Stores\n');
	console.log('| Route File |');
	console.log('|---|');
	for (const r of inv.webRoutes) {
		console.log(`| \`${r}\` |`);
	}
	console.log('\nStores: ' + inv.webStores.map((s) => `\`${s}\``).join(', '));

	console.log('\n## Helm Templates, Workflows & Test Fixtures\n');
	console.log('Helm templates: ' + inv.helmTemplates.map((h) => `\`${h}\``).join(', '));
	console.log('Workflows: ' + inv.workflows.map((w) => `\`${w}\``).join(', '));
	console.log('Test fixtures: ' + inv.testFixtures.map((f) => `\`${f}\``).join(', '));
}

function extractCandidatePaths(line, { includeContextRelative = false, baseDir = '' } = {}) {
	const results = [];
	const parts = line.split(/[\s`"'(),;|]+/);
	for (const part of parts) {
		if (!part) continue;
		const cleaned = trimEdgeChars(part, '[', ':.,;!?');
		if (baseDir && cleaned.startsWith('../')) {
			const resolved = toPosix(path.normalize(path.join(baseDir, cleaned)));
			if (PATH_PREFIXES.some((prefix) => resolved.startsWith(prefix)) || !resolved.includes('/')) {
				results.push({ raw: cleaned, resolved });
			}
		} else if (baseDir && cleaned.startsWith('src/')) {
			results.push({ raw: cleaned, resolved: toPosix(path.join(baseDir, cleaned)) });
		} else if (PATH_PREFIXES.some((prefix) => cleaned.startsWith(prefix))) {
			results.push({ raw: cleaned, resolved: cleaned });
		} else if (includeContextRelative && CONTEXT_REL_PREFIXES.some((prefix) => cleaned.startsWith(prefix))) {
			results.push({ raw: cleaned, resolved: `${CONTEXT_DIR}/${cleaned}` });
		}
	}
	return results;
}

function hasPlaceholderSyntax(p) {
	return (
		p.includes('*') ||
		p.includes('<') ||
		p.includes('>') ||
		p.includes('{') ||
		p.includes('}') ||
		p.includes('$') ||
		p.includes('...')
	);
}

function checkStalePath(resolvedPath) {
	const cleaned = trimEdgeChars(resolvedPath, '', '/');
	if (!cleaned || IGNORED_BUILD_PATHS.has(cleaned)) return null;

	// If token contains glob/placeholder syntax, validate its concrete parent prefix.
	if (hasPlaceholderSyntax(cleaned)) {
		const segments = cleaned.split('/');
		const concrete = [];
		for (const seg of segments) {
			if (hasPlaceholderSyntax(seg)) break;
			concrete.push(seg);
		}
		if (concrete.length < 2) return null;
		const prefix = concrete.join('/');
		if (!IGNORED_BUILD_PATHS.has(prefix) && !fs.existsSync(prefix)) {
			return prefix;
		}
		return null;
	}

	return fs.existsSync(cleaned) ? null : cleaned;
}

function runCheck(inv) {
	const problems = [];

	const domainFiles = walkFiles(path.join(CONTEXT_DIR, 'domains'), (_rel, name) => name.endsWith('.md'));
	const flowFiles = walkFiles(path.join(CONTEXT_DIR, 'flows'), (_rel, name) => name.endsWith('.md'));
	const allMdFiles = [...domainFiles, ...flowFiles].sort();

	const domainTexts = new Map(domainFiles.map((f) => [f, fs.readFileSync(f, 'utf8')]));
	const allDomainsText = [...domainTexts.values()].join('\n');

	// 1. Every backend Kotlin package must be indexed in .context/domains/*.md
	for (const pkg of inv.packages) {
		const pkgPrefix = `${pkg}/`;
		if (!containsToken(allDomainsText, pkg) && !allDomainsText.includes(pkgPrefix)) {
			problems.push(`not indexed: package \`${pkg}\` -> add it to a .context/domains/*.md file`);
		}
	}

	// 2. Every HTTP route module must be indexed in http-api-and-services.md; every service in domains/*.md
	const httpDoc = domainTexts.get('.context/domains/http-api-and-services.md') ?? '';
	for (const routeFile of inv.routes) {
		const base = path.basename(routeFile);
		const relToApiRoot = toPosix(path.relative(API_ROOT, routeFile));
		if (
			!containsToken(httpDoc, base) &&
			!containsToken(httpDoc, routeFile) &&
			!containsToken(httpDoc, relToApiRoot)
		) {
			problems.push(
				`not indexed: route \`${routeFile}\` -> add \`${base}\` to .context/domains/http-api-and-services.md`
			);
		}
	}
	for (const serviceFile of inv.services) {
		const base = path.basename(serviceFile);
		if (!containsToken(allDomainsText, base) && !containsToken(allDomainsText, serviceFile)) {
			problems.push(
				`not indexed: service \`${serviceFile}\` -> add \`${base}\` to .context/domains/http-api-and-services.md`
			);
		}
	}

	// 3. Every DB table & repository must be indexed in persistence.md
	const persistenceDoc = domainTexts.get('.context/domains/persistence.md') ?? '';
	for (const table of inv.tables) {
		if (!persistenceDoc.includes(`\`${table.sqlName}\``)) {
			problems.push(
				`not indexed: table \`${table.sqlName}\` (${table.objectName}) -> add to .context/domains/persistence.md`
			);
		}
	}
	for (const repoFile of inv.repositories) {
		const base = path.basename(repoFile);
		if (!containsToken(persistenceDoc, base) && !containsToken(persistenceDoc, repoFile)) {
			problems.push(
				`not indexed: repository \`${repoFile}\` -> add \`${base}\` to .context/domains/persistence.md`
			);
		}
	}

	// 4. Dual-DB Flyway migration 1:1 filename parity
	const sqliteSet = new Set(inv.sqliteMigrations);
	const postgresSet = new Set(inv.postgresMigrations);
	for (const name of inv.sqliteMigrations) {
		if (!postgresSet.has(name)) {
			problems.push(`migration parity: \`${SQLITE_MIG_DIR}/${name}\` missing in \`${POSTGRES_MIG_DIR}/\``);
		}
	}
	for (const name of inv.postgresMigrations) {
		if (!sqliteSet.has(name)) {
			problems.push(`migration parity: \`${POSTGRES_MIG_DIR}/${name}\` missing in \`${SQLITE_MIG_DIR}/\``);
		}
	}

	// 5. Every frontend route & store must be indexed in frontend-web.md
	const webDoc = domainTexts.get('.context/domains/frontend-web.md') ?? '';
	for (const webRoute of inv.webRoutes) {
		if (!containsToken(webDoc, webRoute)) {
			problems.push(`not indexed: frontend route \`${webRoute}\` -> add to .context/domains/frontend-web.md`);
		}
	}
	for (const storeFile of inv.webStores) {
		if (!containsToken(webDoc, storeFile)) {
			problems.push(`not indexed: frontend store \`${storeFile}\` -> add to .context/domains/frontend-web.md`);
		}
	}

	// 6. Every Helm template & GitHub workflow must be indexed in build-deploy-and-ci.md
	const opsDoc = domainTexts.get('.context/domains/build-deploy-and-ci.md') ?? '';
	for (const tmpl of inv.helmTemplates) {
		if (!containsToken(opsDoc, tmpl)) {
			problems.push(`not indexed: Helm template \`${tmpl}\` -> add to .context/domains/build-deploy-and-ci.md`);
		}
	}
	for (const wf of inv.workflows) {
		if (!containsToken(opsDoc, wf)) {
			problems.push(`not indexed: workflow \`${wf}\` -> add to .context/domains/build-deploy-and-ci.md`);
		}
	}

	// 6b. Every shared backend testFixtures file must be indexed in testing-and-release.md
	const testingFlowPath = '.context/flows/testing-and-release.md';
	const testingFlowDoc = fs.existsSync(testingFlowPath) ? fs.readFileSync(testingFlowPath, 'utf8') : '';
	for (const fixtureFile of inv.testFixtures) {
		if (!containsToken(testingFlowDoc, fixtureFile)) {
			problems.push(`not indexed: test fixture \`${fixtureFile}\` -> add to ${testingFlowPath}`);
		}
	}

	// 7. Every .context/domains/*.md and .context/flows/*.md must be routed in AGENTS.md;
	//    validate paths and formatting in AGENTS.md and web/AGENTS.md.
	function checkAgentsFile(filePath, baseDir) {
		if (!fs.existsSync(filePath)) {
			problems.push(`missing: ${filePath}`);
			return null;
		}
		const content = fs.readFileSync(filePath, 'utf8');
		const lines = content.replace(/\n$/, '').split('\n');
		const reportedMissing = new Set();
		let inFence = false;
		for (let i = 0; i < lines.length; i++) {
			const line = lines[i];
			if (line.trimStart().startsWith('```')) {
				inFence = !inFence;
				continue;
			}
			if (line.length > MAX_LINE_CHARS) {
				problems.push(
					`line too long: ${filePath}:${i + 1} has ${line.length} chars (limit <=${MAX_LINE_CHARS})`
				);
			}
			if (!inFence && INLINE_HEADING_RE.test(line)) {
				problems.push(`collapsed heading: ${filePath}:${i + 1} has an inline markdown heading`);
			}
			for (const candidate of extractCandidatePaths(line, { baseDir })) {
				const missing = checkStalePath(candidate.resolved);
				if (missing && !reportedMissing.has(missing)) {
					reportedMissing.add(missing);
					problems.push(`stale path: ${filePath}:${i + 1} references ${missing}, which does not exist`);
				}
			}
		}
		return content;
	}

	const agentsText = checkAgentsFile(AGENTS_FILE, '');
	if (agentsText !== null) {
		for (const mdFile of allMdFiles) {
			if (!agentsText.includes(mdFile)) {
				problems.push(`unrouted: \`${mdFile}\` is not listed in ${AGENTS_FILE}`);
			}
		}
	}
	checkAgentsFile(WEB_AGENTS_FILE, 'web');

	// 8. Per-file line/byte/line-length budgets, stale path check, and no volatile data check
	for (const mdFile of allMdFiles) {
		const content = fs.readFileSync(mdFile, 'utf8');
		const byteLength = Buffer.byteLength(content, 'utf8');
		const lines = content.replace(/\n$/, '').split('\n');
		if (lines.length >= MAX_LINES) {
			problems.push(`too long: ${mdFile} has ${lines.length} lines (limit <${MAX_LINES})`);
		}
		if (byteLength > MAX_BYTES) {
			problems.push(`too large: ${mdFile} has ${byteLength} bytes (limit <=${MAX_BYTES})`);
		}
		const reportedMissing = new Set();
		let inFence = false;
		for (let i = 0; i < lines.length; i++) {
			const line = lines[i];
			if (line.trimStart().startsWith('```')) {
				inFence = !inFence;
				continue;
			}
			if (line.length > MAX_LINE_CHARS) {
				problems.push(
					`line too long: ${mdFile}:${i + 1} has ${line.length} chars (limit <=${MAX_LINE_CHARS})`
				);
			}
			if (!inFence && INLINE_HEADING_RE.test(line)) {
				problems.push(`collapsed heading: ${mdFile}:${i + 1} has an inline markdown heading`);
			}
			for (const candidate of extractCandidatePaths(line, { includeContextRelative: true })) {
				const missing = checkStalePath(candidate.resolved);
				if (missing && !reportedMissing.has(missing)) {
					reportedMissing.add(missing);
					problems.push(`stale path: ${mdFile}:${i + 1} references ${missing}, which does not exist`);
				}
			}
			if (DIGEST_RE.test(line) || VERSION_TAG_RE.test(line)) {
				problems.push(`volatile data: ${mdFile}:${i + 1} looks like a pinned version tag or digest`);
			}
			if (LINE_LINK_RE.test(line)) {
				problems.push(`volatile data: ${mdFile}:${i + 1} contains a hardcoded line reference (#L...)`);
			}
		}
	}

	if (problems.length > 0) {
		for (const p of problems) {
			console.log(`DRIFT: ${p}`);
		}
		console.log(`FAIL: ${problems.length} problem(s)`);
		return 1;
	}

	console.log(
		`OK: ${inv.packages.length} packages, ${inv.routes.length} routes, ${inv.services.length} services, ` +
			`${inv.tables.length} tables, ${inv.sqliteMigrations.length} dual-DB migrations, ` +
			`${inv.webRoutes.length} web routes, ${inv.webStores.length} stores, ` +
			`${inv.helmTemplates.length} Helm templates, ${inv.workflows.length} workflows, ` +
			`and ${inv.testFixtures.length} testFixtures are indexed across ${allMdFiles.length} .context files`
	);
	return 0;
}

const missingRoots = KOTLIN_ROOTS.filter((root) => !fs.existsSync(root));
if (missingRoots.length > 0) {
	console.error(`ERROR: run from the repository root (missing ${missingRoots.join(', ')})`);
	process.exit(2);
}

const inv = discoverInventory();
const isCheck = process.argv.includes('--check');
if (isCheck) {
	process.exit(runCheck(inv));
} else {
	printInventory(inv);
}
