# Database Backups & Restore

Miru provides built-in, zero-downtime hot backups for **file-backed SQLite** deployments using SQLite's native `VACUUM INTO` statement—no shell, `sqlite3` binary, or service downtime required.

On **PostgreSQL**, built-in backups are intentionally disabled in favor of native PostgreSQL tooling (`pg_dump --format=custom`, CloudNativePG `Backup`/`ScheduledBackup`, or managed provider snapshots).

## How SQLite Backups Work

When an admin triggers a backup from **Admin → Backups** or `POST /api/v1/admin/backups`:

1. **Pre-flight checks:** Miru confirms the backup directory is writable, is **not** mounted on `tmpfs` (preventing container `shmem` OOM kills), and has sufficient free disk space (`>= 1.5× database footprint + 32 MiB`).
2. **Consistent hot snapshot:** Miru executes `VACUUM INTO` against a dedicated short-lived WAL connection, producing a clean, defragmented standalone `.db` snapshot while live stream tracking and reads continue safely.
3. **Integrity verification:** Miru opens the snapshot read-only and executes `PRAGMA quick_check`, requiring a single `"ok"` result, and records the latest applied Flyway schema version.
4. **Streaming compression & checksums:** Miru streams the snapshot through a 64 KiB buffer into a gzip archive (`.db.gz`) while calculating both uncompressed and compressed SHA-256 digests.
5. **Atomic publish:** Miru writes a paired `.meta.json` sidecar with `0600` permissions inside a `0700` directory and atomically moves both artifacts into place. Temporary `.tmp-*` files are always cleaned up on failure, cancellation, or startup.

By default, backups are stored in `<sqlite-dir>/backups` (typically `/data/backups`). Override this location with `BACKUP_DIR` (`backup.dir` in Helm).

## Security & `MIRU_ENCRYPTION_KEY`

> [!IMPORTANT]
> Backup archives contain your full Miru database, including **AES-256-GCM encrypted** media server tokens and webhook secrets.
>
> - Store downloaded backup archives privately (encrypted volume or restricted storage).
> - Back up your `MIRU_ENCRYPTION_KEY` **separately** in your password manager or secrets vault. Restoring a database without the matching `MIRU_ENCRYPTION_KEY` prevents Miru from decrypting saved media server and webhook credentials.

## Scripted API Backups

You can trigger and download verified backups from external cron scripts using an Admin API key (`X-Api-Key`):

```bash
# 1. Create a verified backup
BACKUP_JSON=$(curl -fsS -X POST "https://miru.example.com/api/v1/admin/backups" \
  -H "X-Api-Key: ${MIRU_ADMIN_API_KEY}" \
  -H "Content-Type: application/json" \
  -d '{"note":"nightly external snapshot"}')

BACKUP_ID=$(echo "${BACKUP_JSON}" | jq -r '.id')
EXPECTED_SHA=$(echo "${BACKUP_JSON}" | jq -r '.sha256')

# 2. Download the .db.gz archive and verify SHA-256
curl -fsS "https://miru.example.com/api/v1/admin/backups/${BACKUP_ID}/download" \
  -H "X-Api-Key: ${MIRU_ADMIN_API_KEY}" \
  -o "${BACKUP_ID}.db.gz"

echo "${EXPECTED_SHA}  ${BACKUP_ID}.db.gz" | sha256sum -c -
```

## Offline Restore (SQLite)

Miru intentionally does not perform live in-app database replacement so active connection pools cannot corrupt open files. Always restore offline while Miru is stopped, and **always remove stale `-wal` and `-shm` sidecar files** before restarting.

### Docker Compose

```bash
# 1. Stop Miru cleanly
docker compose stop miru

# 2. Verify archive integrity (optional if already verified via sha256sum)
gzip -t miru-backup-20261214T120000Z-manual-a1b2c3d4.db.gz

# 3. Back up the current database (just in case) and remove stale WAL/SHM files
cp ./data/miru.db ./data/miru.db.pre-restore
rm -f ./data/miru.db-wal ./data/miru.db-shm

# 4. Decompress the snapshot over miru.db (preserving 10001:10001 ownership if needed)
gunzip -c miru-backup-20261214T120000Z-manual-a1b2c3d4.db.gz > ./data/miru.db
chmod 0600 ./data/miru.db

# 5. Start Miru again
docker compose start miru
```

### Kubernetes / Helm

```bash
# 1. Scale Miru down to 0 replicas
kubectl scale deployment/miru --replicas=0 -n miru
# (or statefulset/miru when workloadKind=StatefulSet)

# 2. Mount the PVC in a temporary maintenance pod (matching UID/GID 10001)
kubectl run miru-restore --rm -it --restart=Never -n miru \
  --image=busybox:1.37 \
  --overrides='{
    "spec": {
      "securityContext": {"runAsUser": 10001, "runAsGroup": 10001, "fsGroup": 10001},
      "containers": [{
        "name": "miru-restore",
        "image": "busybox:1.37",
        "command": ["sh"],
        "stdin": true,
        "tty": true,
        "volumeMounts": [{"name": "data", "mountPath": "/data"}]
      }],
      "volumes": [{"name": "data", "persistentVolumeClaim": {"claimName": "miru"}}]
    }
  }'

# Inside the maintenance pod:
rm -f /data/miru.db-wal /data/miru.db-shm
gunzip -c /data/backups/miru-backup-<timestamp>-manual-<id>.db.gz > /data/miru.db
chmod 0600 /data/miru.db
exit

# 3. Scale Miru back up to 1 replica
kubectl scale deployment/miru --replicas=1 -n miru
```

## PostgreSQL Backups

When running Miru with `DB_ENGINE=postgres`, use native PostgreSQL backup tools:

```bash
# Logical custom-format backup (compressed & parallel-restorable)
pg_dump --format=custom --no-owner --file=miru-$(date -u +%Y%m%dT%H%M%SZ).dump "$DATABASE_URL"

# Restore into a fresh database
pg_restore --clean --if-exists --no-owner --dbname="$DATABASE_URL" miru-20261214T120000Z.dump
```

For Kubernetes deployments managed with [CloudNativePG](https://cloudnative-pg.io/), configure a `ScheduledBackup` resource targeting your Miru PostgreSQL cluster.
