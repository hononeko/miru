import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { cloudflareTest } from "@cloudflare/vitest-plugin";
import { defineConfig } from "vitest/config";

const migrationsDir = path.join(path.dirname(fileURLToPath(import.meta.url)), "migrations");
const migrationFiles = fs
  .readdirSync(migrationsDir)
  .filter((f) => f.endsWith(".sql"))
  .sort();

const migrationsSql = migrationFiles.map((file) =>
  fs.readFileSync(path.join(migrationsDir, file), "utf-8"),
);

export default defineConfig({
  plugins: [
    cloudflareTest({
      wrangler: { configPath: "./wrangler.jsonc" },
      miniflare: {
        bindings: {
          STATS_READ_TOKEN: "test-stats-secret-token",
          TEST_MIGRATIONS_SQL: JSON.stringify(migrationsSql),
        },
      },
    }),
  ],
});
