import path from 'node:path';

export const BENCH_DIR = path.resolve(import.meta.dir, '..');
export const REPO_ROOT = path.resolve(BENCH_DIR, '..');

export const ALL_TARGETS = ['miru-sqlite', 'miru-pg', 'tautulli', 'tracearr'];
export const ALL_SUITES = ['images', 'import', 'resources', 'queries', 'realtime', 'frontend', 'coldstart'];

export const DEFAULTS = {
	plexToken: 'bench-plex-token',
	adminUser: 'admin',
	adminEmail: 'admin@bench.local',
	adminPass: 'BenchPass1234',
	sessionSecret: 'bench-session-secret-0123456789abcdefghijklmnopqrstuvwxyz',
	encryptionKey: 'bench-encryption-key-0123456789abcdefghijklmnopqrstuvwxyz',
	tracearrJwtSecret: '0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef',
	tracearrCookieSecret: 'fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210',
	tautulliApiKey: 'bench0tautulli0api0key0000000001',
	totalPlays: 10_000,
	appLimits: ['--cpus=2', '--memory=512m'],
	appLimitsSpec: { cpus: 2, memoryMib: 512 },
	networkName: 'miru-bench-net',
	images: {
		miruDefault: 'miru:bench',
		miruPublished: 'ghcr.io/hononeko/miru:edge',
		miruPg: 'postgres:17-alpine',
		mockPlex: 'oven/bun:1.4.4-alpine',
		tautulli: 'ghcr.io/tautulli/tautulli:latest',
		tracearr: 'ghcr.io/connorgallopo/tracearr:latest',
		tracearrDb: 'timescale/timescaledb-ha:pg18.4-ts2.29.1',
		tracearrRedis: 'redis:8-alpine'
	}
};

function expandTargets(raw) {
	if (!raw || raw === 'all') return [...ALL_TARGETS];
	const expanded = new Set();
	for (const part of raw.split(',').map((s) => s.trim().toLowerCase()).filter(Boolean)) {
		if (part === 'all') {
			ALL_TARGETS.forEach((t) => expanded.add(t));
		} else if (part === 'miru') {
			expanded.add('miru-sqlite');
			expanded.add('miru-pg');
		} else if (ALL_TARGETS.includes(part)) {
			expanded.add(part);
		} else {
			throw new Error(`Unknown --targets value "${part}". Expected comma list of: all, miru, ${ALL_TARGETS.join(', ')}`);
		}
	}
	if (expanded.size === 0) {
		throw new Error('At least one target must be selected.');
	}
	return ALL_TARGETS.filter((t) => expanded.has(t));
}

function expandSuites(raw) {
	if (!raw || raw === 'all') return [...ALL_SUITES];
	const expanded = new Set();
	for (const part of raw.split(',').map((s) => s.trim().toLowerCase()).filter(Boolean)) {
		if (part === 'all') {
			ALL_SUITES.forEach((s) => expanded.add(s));
		} else if (ALL_SUITES.includes(part)) {
			expanded.add(part);
		} else {
			throw new Error(`Unknown --suites value "${part}". Expected comma list of: all, ${ALL_SUITES.join(', ')}`);
		}
	}
	if (expanded.size === 0) {
		throw new Error('At least one suite must be selected.');
	}
	return ALL_SUITES.filter((s) => expanded.has(s));
}

export function printHelp() {
	console.log(`Miru Performance Benchmark Harness (Miru vs. Tautulli vs. Tracearr)

Usage:
  bun benchmarks/run.mjs [options]

Options:
  --targets=<list>       Targets to benchmark (default: all)
                         Values: all, miru, miru-sqlite, miru-pg, tautulli, tracearr
  --suites=<list>        Suites to run (default: all)
                         Values: all, images, import, resources, queries, realtime, frontend, coldstart
  --plays=<n>            Number of seeded plays (default: 10000)
  --miru-image=<ref>     Miru Docker image tag to benchmark (default: miru:bench)
  --skip-build           Skip docker build for miru:bench (use existing local image)
  --out=<path>           Output JSON results path (default: $BENCH_OUT or /tmp/miru-bench-results.json)
  --markdown-out=<path>  Also write a rendered Markdown comparison report to this path
  --resume               Resume from existing output JSON and skip completed stages
  --help, -h             Show this help

Examples:
  bun benchmarks/run.mjs
  bun benchmarks/run.mjs --targets=miru-sqlite,tautulli,tracearr --plays=10000
  bun benchmarks/run.mjs --targets=miru-sqlite --suites=queries --skip-build
  bun benchmarks/run.mjs --targets=miru,tracearr --markdown-out=/tmp/bench-report.md
`);
}

export function parseCliArgs(argv = process.argv.slice(2)) {
	const opts = {
		targets: [...ALL_TARGETS],
		suites: [...ALL_SUITES],
		plays: Number(process.env.BENCH_PLAYS ?? DEFAULTS.totalPlays),
		miruImage: process.env.BENCH_MIRU_IMAGE ?? DEFAULTS.images.miruDefault,
		skipBuild: process.env.BENCH_SKIP_BUILD === '1',
		resume: process.env.BENCH_RESUME === '1',
		outPath: process.env.BENCH_OUT ?? '/tmp/miru-bench-results.json',
		markdownOut: process.env.BENCH_MARKDOWN_OUT ?? null,
		help: false
	};

	for (let i = 0; i < argv.length; i++) {
		const arg = argv[i];
		const nextVal = () => {
			if (i + 1 >= argv.length) throw new Error(`Missing value for ${arg}`);
			return argv[++i];
		};

		if (arg === '--help' || arg === '-h') {
			opts.help = true;
		} else if (arg === '--skip-build') {
			opts.skipBuild = true;
		} else if (arg === '--resume') {
			opts.resume = true;
		} else if (arg.startsWith('--targets=')) {
			opts.targets = expandTargets(arg.slice('--targets='.length));
		} else if (arg === '--targets') {
			opts.targets = expandTargets(nextVal());
		} else if (arg.startsWith('--suites=')) {
			opts.suites = expandSuites(arg.slice('--suites='.length));
		} else if (arg === '--suites') {
			opts.suites = expandSuites(nextVal());
		} else if (arg.startsWith('--plays=')) {
			opts.plays = Number(arg.slice('--plays='.length));
		} else if (arg === '--plays') {
			opts.plays = Number(nextVal());
		} else if (arg.startsWith('--miru-image=')) {
			opts.miruImage = arg.slice('--miru-image='.length);
			opts.skipBuild = true;
		} else if (arg === '--miru-image') {
			opts.miruImage = nextVal();
			opts.skipBuild = true;
		} else if (arg.startsWith('--out=')) {
			opts.outPath = arg.slice('--out='.length);
		} else if (arg === '--out') {
			opts.outPath = nextVal();
		} else if (arg.startsWith('--markdown-out=')) {
			opts.markdownOut = arg.slice('--markdown-out='.length);
		} else if (arg === '--markdown-out') {
			opts.markdownOut = nextVal();
		} else {
			throw new Error(`Unknown CLI argument: ${arg}. Run with --help for usage.`);
		}
	}

	if (!Number.isFinite(opts.plays) || opts.plays <= 0) {
		throw new Error(`Invalid --plays value: ${opts.plays}`);
	}

	return opts;
}
