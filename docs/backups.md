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

> [!NOTE]
> **NAS / Unraid SMB shares:** Because `/data/backups` (`0700`) and each archive/sidecar (`0600`) are owner-only (for example `99:100` `nobody:users` on Unraid), non-owner SMB users cannot read backup files directly from the share. Download archives through **Admin → Backups** in Miru's WebUI or enable encrypted off-site S3 uploads.

## Automatic Scheduled Backups & Retention

On file-backed SQLite deployments, Miru registers the built-in `database_backup` scheduled job (visible in both **Admin → Backups** and **Admin → Tasks**). It is **not** registered on PostgreSQL or in-memory SQLite deployments.

### Defaults & Configuration

| Env Var | Helm Value | Default | Notes |
| --- | --- | --- | --- |
| `BACKUP_AUTO_ENABLED` | `backup.autoEnabled` | `true` | Enable/disable automatic scheduled backups |
| `BACKUP_SCHEDULE_CRON` | `backup.scheduleCron` | `0 3 * * *` | 5-field UTC cron expression (daily at 03:00 UTC) |
| `BACKUP_RETENTION_COUNT` | `backup.retentionCount` | `7` | Max scheduled backups to keep (`0..365`; `0` disables count cap) |
| `BACKUP_RETENTION_DAYS` | `backup.retentionDays` | `30` | Max age in days for scheduled backups (`0..3650`; `0` disables age cap) |

Admins can override the schedule and retention bounds at runtime from **Admin → Backups → Configure** (or `PATCH /api/v1/admin/backups/policy`) and inspect every run in **Run History** (`GET /api/v1/admin/jobs/database_backup/runs`).

### Retention Pruning Guarantees

- **Prune only after verified success:** If `VACUUM INTO`, `PRAGMA quick_check`, disk-space pre-flight, or compression fails, **zero** existing backups are deleted.
- **Manual backups are never auto-pruned:** Retention pruning strictly targets `SCHEDULED` backups. Manual snapshots taken before upgrades or externally dropped `.db.gz` files are left untouched.
- **1-backup safety floor:** Miru always retains at least the single newest successful scheduled backup, even if all backups exceed `retentionDays`.

### Helm Configuration Example

```yaml
backup:
  dir: "/data/backups"
  autoEnabled: true
  scheduleCron: "0 3 * * *"
  retentionCount: 14
  retentionDays: 30
```

### Prometheus Alerting Example

When `METRICS_ENABLED=true`, Miru exports `miru_backup_last_success_timestamp_seconds`, `miru_backups_total`, `miru_backup_duration_seconds`, `miru_backup_stored_count`, `miru_backup_stored_bytes`, `miru_backup_pruned_total`, `miru_backup_s3_uploads_total`, `miru_backup_s3_upload_duration_seconds`, and `miru_backup_s3_pruned_total`. Example Prometheus alert rule for stale or failing backups:

```yaml
groups:
  - name: miru-backups
    rules:
      - alert: MiruBackupStale
        expr: miru_backup_last_success_timestamp_seconds > 0 and (time() - miru_backup_last_success_timestamp_seconds) > 129600
        for: 15m
        labels:
          severity: warning
        annotations:
          summary: "Miru SQLite backup is older than 36 hours"
      - alert: MiruBackupFailed
        expr: increase(miru_backups_total{status="failure"}[1h]) > 0
        labels:
          severity: warning
        annotations:
          summary: "Miru SQLite backup failed in the last hour"
      - alert: MiruS3BackupUploadFailed
        expr: increase(miru_backup_s3_uploads_total{status="failure"}[1h]) > 0
        labels:
          severity: warning
        annotations:
          summary: "Miru off-site S3 backup upload failed in the last hour"
```

## Off-Site S3-Compatible Backups

Miru includes a zero-dependency AWS SigV4 S3 client supporting **AWS S3**, **Cloudflare R2**, **Backblaze B2**, **MinIO**, **Garage**, **Ceph RGW**, and **SeaweedFS**.

You can configure S3 in two ways:
- **Admin UI (**Admin → Backups → Configure S3**):** Credentials are encrypted at rest with `MIRU_ENCRYPTION_KEY` (AES-256-GCM) and never returned in API responses.
- **Declarative environment variables / Helm (`BACKUP_S3_*` / `backup.s3.*`):** When any S3 target env var is set, S3 configuration is env-managed and read-only in the Admin UI.

### Storage Modes & Independent S3 Retention

- **`mirror` (default):** Keeps the verified local `.db.gz` archive and uploads a copy to S3. If an S3 upload fails, the verified local archive is preserved, `s3Error` is surfaced in the UI, and you can retry via **Upload to S3**.
- **`upload_only`:** Removes the local `.db.gz` archive **only after** the S3 upload completes cleanly. If the S3 upload fails, the local archive is preserved so no backup is lost.
- **Independent S3 retention:** Set `BACKUP_S3_RETENTION_COUNT` / `BACKUP_S3_RETENTION_DAYS` (or configure in the UI) to prune old `SCHEDULED` objects in S3 on a separate schedule from local disk. Pruning strictly filters to `<prefix>miru-backup-*-scheduled-*.db.gz[.enc]`, never touches manual backups or unrelated objects in the bucket, and always preserves the newest scheduled S3 backup.

### Provider Setup Examples

#### AWS S3

```bash
BACKUP_S3_ENABLED=true
BACKUP_S3_ENDPOINT=https://s3.us-east-1.amazonaws.com
BACKUP_S3_REGION=us-east-1
BACKUP_S3_BUCKET=my-miru-backups
BACKUP_S3_PREFIX=miru/backups/
BACKUP_S3_FORCE_PATH_STYLE=false
BACKUP_S3_ACCESS_KEY_ID=AKIA...
BACKUP_S3_SECRET_ACCESS_KEY=...
```

#### Cloudflare R2

```bash
BACKUP_S3_ENABLED=true
BACKUP_S3_ENDPOINT=https://<account-id>.r2.cloudflarestorage.com
BACKUP_S3_REGION=auto
BACKUP_S3_BUCKET=miru-backups
BACKUP_S3_PREFIX=miru/backups/
BACKUP_S3_FORCE_PATH_STYLE=false
BACKUP_S3_ACCESS_KEY_ID=...
BACKUP_S3_SECRET_ACCESS_KEY=...
```

#### Backblaze B2 (S3-Compatible API)

```bash
BACKUP_S3_ENABLED=true
BACKUP_S3_ENDPOINT=https://s3.us-west-004.backblazeb2.com
BACKUP_S3_REGION=us-west-004
BACKUP_S3_BUCKET=miru-backups
BACKUP_S3_PREFIX=miru/backups/
BACKUP_S3_FORCE_PATH_STYLE=false
BACKUP_S3_ACCESS_KEY_ID=...
BACKUP_S3_SECRET_ACCESS_KEY=...
```

#### MinIO / Garage (Self-Hosted / Kubernetes)

```bash
BACKUP_S3_ENABLED=true
BACKUP_S3_ENDPOINT=http://minio.storage.svc:9000
BACKUP_S3_REGION=us-east-1
BACKUP_S3_BUCKET=miru-backups
BACKUP_S3_PREFIX=miru/backups/
BACKUP_S3_FORCE_PATH_STYLE=true
BACKUP_S3_ACCESS_KEY_ID=...
BACKUP_S3_SECRET_ACCESS_KEY=...
```

> [!NOTE]
> **Kubernetes `NetworkPolicy`:** If your chart enables a restrictive egress `NetworkPolicy`, allow egress from Miru pods to your S3 endpoint port (e.g. TCP `443` for cloud S3/R2/B2, or TCP `9000` for in-cluster MinIO/Garage).

### Minimal IAM Policy

Scope credentials strictly to the target bucket and prefix:

```json
{
  "Version": "2012-10-17",
  "Statement": [
    {
      "Effect": "Allow",
      "Action": ["s3:ListBucket", "s3:GetBucketLocation"],
      "Resource": "arn:aws:s3:::my-miru-backups",
      "Condition": {
        "StringLike": {
          "s3:prefix": ["miru/backups/*"]
        }
      }
    },
    {
      "Effect": "Allow",
      "Action": ["s3:GetObject", "s3:PutObject", "s3:DeleteObject", "s3:AbortMultipartUpload"],
      "Resource": "arn:aws:s3:::my-miru-backups/miru/backups/*"
    }
  ]
}
```

### Client-Side Encryption (`MIRUENC1`) & Offline Decryption

Enable `BACKUP_S3_CLIENT_ENCRYPTION=true` (or toggle **Client-side AES-256-GCM encryption** in the S3 sheet) to encrypt archives before they leave Miru. Archives are uploaded with the `.db.gz.enc` extension using a constant-memory streaming format (`MIRUENC1`):

- **57-byte header:** 8-byte ASCII magic `"MIRUENC1"` + 1-byte version (`0x01`) + 4-byte big-endian chunk size (`65536`) + 32-byte random HKDF-SHA256 salt + 12-byte random base nonce.
- **Key derivation:** HKDF-SHA256 (`info = "miru-backup-archive-v1"`) deriving a 256-bit AES key from `BACKUP_S3_ENCRYPTION_KEY` (if set) or `MIRU_ENCRYPTION_KEY`.
- **Authenticated chunks:** Each chunk carries a 4-byte plaintext length + 1-byte flag (`0x00` continuation, `0x01` final) + AES-256-GCM ciphertext and 16-byte tag with per-chunk nonce (`baseNonce XOR chunkIndex`) and AAD (`"MIRUENC1" || chunkIndex || flags`), preventing tampering, truncation, reordering, and trailing-byte injection.

#### Decrypting an S3 Archive Offline

Miru ships a built-in offline CLI subcommand (`miru backup decrypt`) that requires no running server or database:

```bash
# Using the Miru container image (pass key via file or BACKUP_S3_ENCRYPTION_KEY / MIRU_ENCRYPTION_KEY)
docker run --rm \
  -v "$PWD:/work" \
  -e MIRU_ENCRYPTION_KEY="$MIRU_ENCRYPTION_KEY" \
  ghcr.io/vehkiya/miru:latest \
  backup decrypt /work/miru-backup-20261214T030000Z-scheduled-a1b2c3d4.db.gz.enc /work/restored.db.gz

# Or using a local key file:
java -jar miru-app.jar backup decrypt \
  miru-backup-20261214T030000Z-scheduled-a1b2c3d4.db.gz.enc \
  restored.db.gz \
  --key-file ./backup.key

# Then verify and restore restored.db.gz using the Offline Restore steps below:
gzip -t restored.db.gz
```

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
