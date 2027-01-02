# Miru Helm Chart

Helm chart for deploying [Miru](https://hononeko.app/miru/) ([source](https://github.com/hononeko/miru), [setup guide](https://hononeko.app/miru/guide/)) on Kubernetes with `restricted` Pod Security Standard defaults, optional Ingress or Gateway API `HTTPRoute`, `NetworkPolicy`, and Prometheus/Grafana monitoring.

> [!IMPORTANT]
> **Upgrading from chart 1.x to 2.0?** Top-level `plex.*` and `jellyfin.*` values were removed and replaced by `mediaServers.*`. Migrate your values file (and `existingSecret` token keys) and run `helm upgrade` **without `--reuse-values`** — see [`docs/upgrading/2.0.md`](https://github.com/hononeko/miru/blob/main/docs/upgrading/2.0.md).

## Prerequisites

- Kubernetes 1.26+
- Helm 3.14+ (tested with Helm 4)
- Optional: Gateway API CRDs (`gateway.networking.k8s.io/v1`) when `httpRoute.enabled=true`
- Optional: Prometheus Operator CRDs (`monitoring.coreos.com/v1`) when `metrics.serviceMonitor.enabled=true`
- Optional: Grafana Operator CRDs (`grafana.integreatly.org/v1beta1`) when `metrics.grafanaOperator.enabled=true`

## Quick Start (SQLite)

Create the namespace with the `restricted` Pod Security Standard enforced (`--create-namespace` would create it without the label):

```sh
kubectl create namespace miru
kubectl label namespace miru pod-security.kubernetes.io/enforce=restricted
```

Generate two 32+ character secrets (`AUTH_SESSION_SECRET` and `MIRU_ENCRYPTION_KEY`) and install the chart from GHCR:

```sh
helm install miru oci://ghcr.io/hononeko/charts/miru \
  --namespace miru \
  --set auth.sessionSecret="$(openssl rand -base64 48)" \
  --set security.encryptionKey="$(openssl rand -base64 48)"
```

Each Miru release publishes the chart with the same version, and the chart's default image is that release, so chart `1.1.0` runs `ghcr.io/hononeko/miru:1.1.0`. Without `--version`, Helm installs the newest release; pass `--version` to pin one. The [releases page](https://github.com/hononeko/miru/releases) also attaches the packaged chart.

Installing from a checkout (`helm install miru ./charts/miru ...`) runs the `edge` image, the latest build of `main`, to match the chart on `main`.

Each push to `main` with something to release also publishes a release candidate chart, `X.Y.Z-rc.N`, which runs the release candidate image of the same version. Helm installs one only when you ask for it, with `--version 1.3.0-rc.4` or `--devel` for the newest; a plain `helm install` or `helm upgrade` stays on releases. The release `X.Y.Z` deletes its release candidate charts and images, so pin a release rather than a release candidate in anything that has to keep working.

The image version is `image.tag` in the chart's values: `helm show values oci://ghcr.io/hononeko/charts/miru --version 1.3.0` shows `tag: "1.3.0"` (charts before 1.3.0 show `tag: ""`, which runs the chart's own version). Set it in your values to run another Miru version with the same chart, for example `edge` or an older release:

```yaml
image:
  tag: "1.0.0"
```

The chart refuses to render without a session secret of at least 32 characters (unless `auth.mode=none`). Later `helm upgrade` runs keep both values when you don't pass them again: the chart reads them back from the Secret it created. `helm template`, `--dry-run=client` and Argo CD can't read the cluster, so with those, set the values in your values file or use `existingSecret`. Keep `MIRU_ENCRYPTION_KEY` stable: a new key can't read the credentials saved with the old one.

Port-forward to access the UI:

```sh
kubectl -n miru port-forward svc/miru 8080:8080
```

Open <http://127.0.0.1:8080>, create the first admin account, and connect your Plex or Jellyfin server from **Admin**.

## Common Configurations

### 1. External Secret (External Secrets, Sealed Secrets, SOPS)

Create a Secret containing `AUTH_SESSION_SECRET`, `MIRU_ENCRYPTION_KEY`, and any optional credentials (`MEDIA_SERVER_<KEY>_TOKEN`, `MEDIA_SERVER_<KEY>_PASSWORD`, `DATABASE_PASSWORD`, `OIDC_CLIENT_SECRET`, `MIRU_ADMIN_PASSWORD`, `SEERR_API_KEY`, `BACKUP_S3_ACCESS_KEY_ID`, `BACKUP_S3_SECRET_ACCESS_KEY`, `BACKUP_S3_ENCRYPTION_KEY`), then reference it via `existingSecret`:

```yaml
existingSecret: miru-secrets
```

When `existingSecret` is set, the chart creates no `Secret` of its own, and it refuses to render if one of the secret values above is also set in your values, since it would be ignored. Settings that aren't secret (`database.postgres.url`, `database.postgres.user`, `auth.adminUsername`, `mediaServers.servers[].url`, `mediaServers.servers[].username`) still come from your values and go into the `ConfigMap`. A key in your Secret overrides the `ConfigMap`, so a `DATABASE_URL` kept in the Secret still works.

#### Declarative multi-server configuration

To declare one or more Plex, Jellyfin, Silo, or opt-in music/Live TV servers declaratively (coexisting with UI-connected servers; read-only in the Admin UI), populate `mediaServers.servers`. Put tokens or passwords directly in `token` / `password` (rendered into the chart-managed `Secret`) or omit them and provide `MEDIA_SERVER_<KEY>_TOKEN` / `MEDIA_SERVER_<KEY>_PASSWORD` in `existingSecret`. Enable opt-in categories under `mediaServers.features` (`music.enabled` for Plex/Jellyfin/Silo music tracking, libraries, stats & `navidrome`/`opensubsonic`, `liveTv.enabled` for Plex/Jellyfin Live TV & `dispatcharr`):

```yaml
existingSecret: miru-secrets # provides AUTH_SESSION_SECRET, MEDIA_SERVER_HOME_TOKEN, MEDIA_SERVER_STUDIO_TOKEN, MEDIA_SERVER_MUSIC_PASSWORD

mediaServers:
  pollIntervalSeconds: 20
  websocketEnabled: true
  maxServers: 10
  features:
    music:
      enabled: true
  servers:
    - key: home
      type: plex
      url: http://plex.media.svc.cluster.local:32400
      name: Home Plex
      slug: home
      allowSelfLinking: true
    - key: studio
      type: jellyfin
      url: http://jellyfin.media.svc.cluster.local:8096
      slug: studio
      allowSelfLinking: true
    - key: music
      type: navidrome
      url: http://navidrome.media.svc.cluster.local:4533
      username: miru
      slug: music
```

### 2. PostgreSQL

With PostgreSQL, Miru keeps no SQLite database on disk, so the SQLite `PersistentVolumeClaim` is automatically omitted:

```yaml
database:
  engine: postgres
  postgres:
    url: jdbc:postgresql://postgres.database.svc.cluster.local:5432/miru
    user: miru
    maxPoolSize: 10
```

Set the password with `--set database.postgres.password=...`, or as `DATABASE_PASSWORD` in your `existingSecret`. Keep it out of the URL, which goes into the `ConfigMap`.

#### Zero-downtime `RollingUpdate` with PostgreSQL leader election

To roll out new pods without downtime, enable PostgreSQL advisory-lock leader election alongside `strategy.type: RollingUpdate`:

```yaml
database:
  engine: postgres
  postgres:
    url: jdbc:postgresql://postgres.database.svc.cluster.local:5432/miru
    user: miru

existingSecret: miru-secrets

leaderElection:
  enabled: true
  # Set to 0 on Kubernetes < 1.30 (native lifecycle.preStop.sleep requires K8s >= 1.30).
  preStopSleepSeconds: 5

strategy:
  type: RollingUpdate
```

The new pod boots, passes `/readyz` as a standby follower (bypassing per-pod caches and returning `503 Service Unavailable` + `Retry-After` on leader-only endpoints), waits for the terminating leader to sleep `preStopSleepSeconds` while Services/Endpoints drain, stop background workers, and release the PostgreSQL advisory lock, and then promotes cleanly without duplicate plays, guardrails, or webhooks. When `leaderElection.enabled` is `false` (default), `Deployment` requires `strategy.type: Recreate` (or `workload.kind: StatefulSet`, whose `updateStrategy.type: RollingUpdate` terminates `pod-0` before recreating it).

### 3. Ingress or Gateway API (`HTTPRoute`)

#### Ingress

```yaml
ingress:
  enabled: true
  className: traefik
  hosts:
    - host: miru.example.com
      paths:
        - path: /
          pathType: Prefix
  tls:
    - secretName: miru-tls
      hosts:
        - miru.example.com
```

#### Gateway API `HTTPRoute`

```yaml
httpRoute:
  enabled: true
  parentRefs:
    - name: gateway
      namespace: gateway-system
  hostnames:
    - miru.example.com
```

> [!NOTE]
> Live dashboard updates use Server-Sent Events (`/api/v1/streams/events`) with a 15-second keepalive. Disable response buffering or increase idle timeouts on your ingress controller or gateway if connections close early.
>
> When Miru is behind a single trusted ingress controller or gateway, set `server.trustProxyHeaders: true` so rate limiting uses the real client IP from `X-Forwarded-For` (and optionally `auth.cookieSecure: true` if always served over HTTPS).
>
> Miru enforces a 64 KiB request body limit on JSON API endpoints and 512 KiB on avatar uploads. Web UI Tautulli imports upload in 8 MiB compressed chunks up to `tautulliImport.maxUploadBytes` (1 GiB uncompressed by default; legacy single-request multipart imports at `POST /api/v1/admin/imports/tautulli` remain capped at 256 MiB), so reverse proxies with a 100 MiB cap work out of the box once chunk bodies up to ~8.1 MiB are allowed.
>
> For large Tautulli DB imports (hundreds of MiB), SQLite deployments automatically stage chunks on the `/data` PVC (`/data/.miru-import-tmp`). With `database.engine=postgres`, there is no `/data` PVC so staging uses `/tmp/miru-import-tmp` by default — either raise `tmpVolume.sizeLimit` (default `512Mi`) or mount a scratch volume and set `tautulliImport.tmpDir` to it.

Each entry in `httpRoute.rules` is passed through as written (`matches`, `filters`, `timeouts`, `name`, ...), and gets a `backendRefs` to the Miru Service when it has none. For example, to turn off the gateway's request timeout for the SSE stream:

```yaml
httpRoute:
  rules:
    - matches:
        - path:
            type: PathPrefix
            value: /
      timeouts:
        request: 0s
```

### 4. `NetworkPolicy`

Enable `networkPolicy.enabled=true` to restrict inbound traffic to the `http` port (and `metrics` port when `metrics.enabled=true`) and outbound traffic to DNS (`53`), Plex (`32400`), Jellyfin (`8096`), Silo (`8080`), HTTPS (`443`), plus automatic egress to PostgreSQL (`5432`, when `database.engine=postgres`), Navidrome (`4533`, when `mediaServers.features.music.enabled=true`), Dispatcharr (`9191`, when `mediaServers.features.liveTv.enabled=true`), and Seerr (`5055`, when `integrations.seerr.enabled=true`, overridable via `networkPolicy.egress.seerr.enabled=false`). Plex, Jellyfin, and Silo are allowed by default so servers connected from the Admin UI are reachable; turn off any you don't use with `networkPolicy.egress.<provider>.enabled=false`, change `networkPolicy.egress.*.port` if your server listens elsewhere, and optionally restrict destinations with `networkPolicy.egress.<target>.to`:

```yaml
networkPolicy:
  enabled: true
  ingressFrom:
    - namespaceSelector:
        matchLabels:
          kubernetes.io/metadata.name: ingress-system
  metricsFrom:
    - namespaceSelector:
        matchLabels:
          kubernetes.io/metadata.name: monitoring
  egress:
    postgres:
      to:
        - namespaceSelector:
            matchLabels:
              kubernetes.io/metadata.name: database
```

### 5. Prometheus & Grafana

Enable Prometheus metrics on dedicated internal port `9090`, a `ServiceMonitor`, and the Grafana sidecar dashboard `ConfigMap` (e.g. `kube-prometheus-stack`):

```yaml
metrics:
  enabled: true
  serviceMonitor:
    enabled: true
    # Optional: create the ServiceMonitor where Prometheus runs
    namespace: monitoring
  grafanaDashboard:
    enabled: true
```

The metrics port is served by a separate `ClusterIP` Service, `<release>-metrics`, so `/metrics` stays inside the cluster even when `service.type` is `LoadBalancer` or `NodePort`. When `metrics.serviceMonitor.namespace` is set, the `ServiceMonitor` gets a `namespaceSelector` for the release namespace.

#### Grafana Operator (`GrafanaDashboard`)

If you run [Grafana Operator](https://grafana.github.io/grafana-operator/) (`grafana.integreatly.org/v1beta1`), enable `metrics.grafanaOperator` instead of (or alongside, during migrations) `metrics.grafanaDashboard`. Miru embeds `miru-dashboard.json` inline in `spec.json` and uses a native Prometheus datasource template variable (`${datasource}`), so it works with zero datasource config out of the box (use `variables` on Grafana Operator v5+ to pin a specific datasource UID in multi-Prometheus clusters).

- **CR in Miru's namespace** (requires Grafana Operator watching Miru's namespace; use `folderUID` or `folder` across namespaces):

```yaml
metrics:
  enabled: true
  serviceMonitor:
    enabled: true
    namespace: monitoring
  grafanaOperator:
    enabled: true
    instanceSelector:
      matchLabels:
        dashboards: grafana
    allowCrossNamespaceImport: true
    # Optional: set at most one of folder, folderRef, or folderUID
    folderUID: media-folder-uid
    # Optional: override reconciliation interval (defaults to operator setting, typically 10m)
    resyncPeriod: 30m
    # Optional: pin default template variable values (Grafana Operator v5+)
    # variables:
    #   - name: datasource
    #     value: prometheus-prod
```

- **CR in the Grafana namespace** (works with namespace-scoped Grafana Operator and supports `folderRef` targeting a `GrafanaFolder` CR in the same namespace):

```yaml
metrics:
  enabled: true
  grafanaOperator:
    enabled: true
    namespace: monitoring
    instanceSelector:
      matchLabels:
        dashboards: grafana
    folderRef: media-folder
```

> [!NOTE]
> Grafana Operator treats `spec.instanceSelector` and `spec.uid` as immutable once set, and `spec.allowCrossNamespaceImport` cannot be turned back to `false` in place once enabled—changing those fields later requires recreating the `GrafanaDashboard` CR.

### 6. Single Sign-On (OIDC)

Local username/password login (`auth.mode: local`, `auth.oidc.enabled: false`) is the default; OIDC is optional. Enable it alongside local login (`auth.mode: local` + `auth.oidc.enabled: true`) or as the only login method (`auth.mode: oidc`):

```yaml
auth:
  mode: oidc # or "local" with oidc.enabled: true
  oidc:
    enabled: true
    issuerUrl: https://auth.example.com/application/o/miru/
    clientId: miru
    # Set clientSecret via --set or existingSecret
    redirectUri: https://miru.example.com/api/v1/auth/oidc/callback
    adminGroups: miru-admins
    userGroups: miru-users
```

### 7. Disabling Built-In Auth (Forward-Auth / Trusted Network)

If an external proxy (Authelia, Authentik Outpost, oauth2-proxy, Cloudflare Access, Tailscale, etc.) handles authentication in front of Miru, set `auth.mode: none` so users are not prompted twice. No `auth.sessionSecret` is required (keep `security.encryptionKey` if you sign into Plex from the Admin UI).

> [!IMPORTANT]
> With `auth.mode: none`, any pod in the cluster can reach `svc/miru:8080` directly and bypass your forward-auth proxy unless you keep `service.type: ClusterIP` and restrict `networkPolicy.ingressFrom` to the ingress controller or gateway namespace (plus Kometa or Seerr if `tautulliCompat.enabled: true`).

```yaml
auth:
  mode: none

server:
  trustProxyHeaders: true

ingress:
  enabled: true
  className: traefik
  annotations:
    traefik.ingress.kubernetes.io/router.middlewares: auth-forwardauth@kubernetescrd
  hosts:
    - host: miru.example.com
      paths:
        - path: /
          pathType: Prefix

networkPolicy:
  enabled: true
  ingressFrom:
    - namespaceSelector:
        matchLabels:
          kubernetes.io/metadata.name: ingress-system
```

## Workload Kinds (`Deployment` vs `StatefulSet`)

Miru runs as a single steady-state pod (`replicaCount` is capped at `0` or `1`; PostgreSQL `leaderElection.enabled` only coordinates brief surge overlap during zero-downtime `Deployment` `RollingUpdate`s, not active-active multi-replica). By default (`workload.kind: Deployment`), the chart renders a `Deployment` and a standalone `PersistentVolumeClaim`. When `workload.kind: StatefulSet` is set, the chart renders a `StatefulSet` with a headless `Service` and `spec.volumeClaimTemplates` (when SQLite persistence is active and `persistence.existingClaim` is unset).

### Comparison

| Aspect | `Deployment` (default) | `StatefulSet` |
| --- | --- | --- |
| **Rendered workload** | `Deployment` (`<fullname>`) | `StatefulSet` (`<fullname>`) |
| **Headless Service** | None | `Service` (`<fullname>-headless`, `clusterIP: None`) |
| **SQLite PVC (default)** | Standalone `PersistentVolumeClaim` (`<fullname>-data`) | `spec.volumeClaimTemplates` (`data`, creating PVC `data-<fullname>-0`) |
| **`existingClaim` / `postgres` / `persistence.enabled: false`** | Omits standalone PVC; mounts `existingClaim` or `emptyDir` | Omits `volumeClaimTemplates`; mounts `existingClaim` or `emptyDir` |
| **Upgrade behavior** | `strategy.type: Recreate` (or `RollingUpdate` with `database.engine=postgres` and `leaderElection.enabled=true`) | `workload.statefulSet.updateStrategy.type: RollingUpdate` (default; terminates `pod-0` before recreating it), `OnDelete`, or `Recreate` (deletes `pod-0` even if unready; requires Kubernetes >= 1.38, or 1.37 with the `StatefulSetRecreateStrategy` feature gate — older versions reject `Recreate`; `strategy.*` is ignored) |
| **PVC retention on uninstall** | `persistence.keep: true` adds `helm.sh/resource-policy: keep` to `<fullname>-data` | `workload.statefulSet.persistentVolumeClaimRetentionPolicy.whenDeleted` (`Retain` or `Delete`) |
| **When to choose** | Standard single-pod installs, PostgreSQL deployments, or simple Helm-managed PVCs | GitOps / backup tools expecting `StatefulSet` `volumeClaimTemplates` (e.g. VolSync / Kopiur) or stable pod ordinal DNS (`<fullname>-0.<fullname>-headless`) |

### `workload.*` Values

| Key | Type | Default | Allowed / Notes |
| --- | --- | --- | --- |
| `workload.kind` | `string` | `"Deployment"` | `"Deployment"` or `"StatefulSet"`. |
| `workload.annotations` | `object` | `{}` | Optional metadata annotations applied to the `Deployment` or `StatefulSet` (e.g. `reloader.stakater.com/auto: "true"`). |
| `workload.statefulSet.podManagementPolicy` | `string` | `"OrderedReady"` | `"OrderedReady"` or `"Parallel"` (`StatefulSet` only). |
| `workload.statefulSet.updateStrategy.type` | `string` | `"RollingUpdate"` | `"RollingUpdate"`, `"OnDelete"`, or `"Recreate"` (`StatefulSet` only; `"Recreate"` requires Kubernetes >= 1.38, or 1.37 with the `StatefulSetRecreateStrategy` feature gate, and is rejected on older versions). |
| `workload.statefulSet.updateStrategy.rollingUpdate` | `object` | unset | Optional `StatefulSet` `rollingUpdate` settings (e.g. `partition`). Only valid when `updateStrategy.type` is `"RollingUpdate"`. |
| `workload.statefulSet.persistentVolumeClaimRetentionPolicy.whenDeleted` | `string` | `"Retain"` | `"Retain"` or `"Delete"` for `volumeClaimTemplates` PVCs when the `StatefulSet` is deleted. |
| `workload.statefulSet.persistentVolumeClaimRetentionPolicy.whenScaled` | `string` | `"Retain"` | `"Retain"` or `"Delete"` for `volumeClaimTemplates` PVCs when scaled down. |

### `persistence.*` Values

| Key | Type | Default | Allowed / Notes |
| --- | --- | --- | --- |
| `persistence.enabled` | `bool` | `true` | Creates/mounts persistent SQLite storage. Ignored (uses `emptyDir`) when `database.engine` is `postgres`/`postgresql`. |
| `persistence.existingClaim` | `string` | `""` | Existing PVC name to mount at `/data`. Omits standalone PVC / `volumeClaimTemplates`. Mutually exclusive with `dataSource` and `dataSourceRef`. |
| `persistence.storageClassName` | `string` | `""` | StorageClass name; empty uses cluster default, `"-"` renders `storageClassName: ""` to disable dynamic provisioning. |
| `persistence.accessModes` | `list[string]` | `["ReadWriteOnce"]` | `ReadWriteOnce`, `ReadOnlyMany`, `ReadWriteMany`, `ReadWriteOncePod`. |
| `persistence.size` | `string` | `"1Gi"` | PVC requested storage size (`resources.requests.storage`). |
| `persistence.keep` | `bool` | `true` | Adds `helm.sh/resource-policy: keep` to the standalone PVC in `Deployment` mode. Ignored for `StatefulSet` `volumeClaimTemplates` (use `whenDeleted`). |
| `persistence.annotations` | `object` | `{}` | Metadata annotations applied to the standalone PVC or `volumeClaimTemplates[0].metadata.annotations`. |
| `persistence.dataSourceRef` | `object` | `{}` | `TypedObjectReference` (`kind`, `name`, optional `apiGroup`, optional `namespace`). Rendered on standalone PVC and `volumeClaimTemplates[0].spec`. Mutually exclusive with `dataSource` and `existingClaim`. |
| `persistence.dataSource` | `object` | `{}` | `TypedLocalObjectReference` (`kind`, `name`, optional `apiGroup`). Rendered on standalone PVC and `volumeClaimTemplates[0].spec`. Mutually exclusive with `dataSourceRef` and `existingClaim`. |

### Examples

#### 1. `Deployment` with Standalone PVC and `dataSourceRef` / `VolumeSnapshot`

Restore a standalone `<fullname>-data` PVC from an existing `VolumeSnapshot` (via `dataSourceRef` or `dataSource`):

```yaml
workload:
  kind: Deployment

persistence:
  size: 1Gi
  storageClassName: longhorn
  dataSourceRef:
    apiGroup: snapshot.storage.k8s.io
    kind: VolumeSnapshot
    name: miru-data-snapshot
```

#### 2. `StatefulSet` with `volumeClaimTemplates` and VolSync / Kopiur `dataSourceRef`

Run Miru as a `StatefulSet` backed by `volumeClaimTemplates` (`data-<fullname>-0`) populated from a VolSync `ReplicationDestination` (or Kopiur restore source):

```yaml
workload:
  kind: StatefulSet
  annotations:
    reloader.stakater.com/auto: "true"
  statefulSet:
    podManagementPolicy: OrderedReady
    updateStrategy:
      type: RollingUpdate
    persistentVolumeClaimRetentionPolicy:
      whenDeleted: Retain
      whenScaled: Retain

persistence:
  size: 1Gi
  storageClassName: longhorn
  dataSourceRef:
    apiGroup: volsync.backube
    kind: ReplicationDestination
    name: miru-data
```

#### 3. `StatefulSet` with `persistence.existingClaim` (Omits `volumeClaimTemplates`)

Use `StatefulSet` pod scheduling while mounting a pre-existing PVC directly (omits `spec.volumeClaimTemplates`):

```yaml
workload:
  kind: StatefulSet

persistence:
  existingClaim: miru-data
```

#### 4. `StatefulSet` with PostgreSQL or `persistence.enabled: false` (Omits `volumeClaimTemplates`)

When `database.engine` is `postgres` (or `persistence.enabled: false`), `volumeClaimTemplates` is omitted and `/data` uses an `emptyDir` volume:

```yaml
workload:
  kind: StatefulSet

database:
  engine: postgres
  postgres:
    url: jdbc:postgresql://postgres.database.svc.cluster.local:5432/miru
    user: miru

existingSecret: miru-secrets
```

### Migrating from `Deployment` to `StatefulSet`

A `Deployment` mounts a standalone PVC named `<fullname>-data` (for example `miru-data`), whereas a `StatefulSet` with `volumeClaimTemplates` creates and mounts `data-<fullname>-0` (for example `data-miru-0`). Switching `workload.kind` from `Deployment` to `StatefulSet` in place will **not** automatically attach `miru-data`; instead, Kubernetes will provision a new empty `data-miru-0` PVC unless you follow one of these paths:

- **Option A — Reuse `<fullname>-data` via `persistence.existingClaim`:**
  1. Scale the `Deployment` down or accept brief downtime during the switch so two pods never open the SQLite file simultaneously.
  2. Set `workload.kind: StatefulSet` and `persistence.existingClaim: miru-data` (replace `miru` with your release `<fullname>`).
  3. Run `helm upgrade`. The `StatefulSet` omits `volumeClaimTemplates` and mounts `miru-data` directly.
- **Option B — Populate `data-<fullname>-0` via snapshot / `dataSourceRef`:**
  1. Scale the `Deployment` to `0` (`--set replicaCount=0`) so SQLite flushes cleanly to disk.
  2. Create a `VolumeSnapshot` (or VolSync backup) of `<fullname>-data` (`miru-data`).
  3. Set `workload.kind: StatefulSet`, `replicaCount: 1`, and point `persistence.dataSourceRef` (or `persistence.dataSource`) at the snapshot / `ReplicationDestination`.
  4. Run `helm upgrade`. Kubernetes provisions `data-<fullname>-0` pre-populated from the snapshot, and mounts it at `/data`. (Remove `dataSourceRef` only if re-creating the `StatefulSet`, as `volumeClaimTemplates` is immutable.)

> [!WARNING]
> **`StatefulSet.spec.volumeClaimTemplates` immutability:** Kubernetes forbids modifying `spec.volumeClaimTemplates` (including `size`, `storageClassName`, `accessModes`, `annotations`, `dataSourceRef`, or `dataSource`) on an existing `StatefulSet` in place. To change any of those fields after initial creation, delete the `StatefulSet` without deleting its pod or PVC (`kubectl -n miru delete sts miru --cascade=orphan`) before running `helm upgrade` (and resize the underlying `data-<fullname>-0` PVC separately if supported by your `StorageClass`).

### Validation Rules

Both `values.schema.json` and the chart's `miru.validate` helper reject unsafe or conflicting settings at render/lint time:

- `workload.kind` must be `Deployment` or `StatefulSet`.
- `replicaCount` must be `0` or `1` (multiple active pods would duplicate playback history).
- `leaderElection.enabled: true` is rejected unless `database.engine` is `postgres` (`postgresql`).
- `strategy.type: RollingUpdate` is rejected when `workload.kind` is `Deployment` unless `database.engine` is `postgres` (`postgresql`) and `leaderElection.enabled` is `true` (ignored when `workload.kind` is `StatefulSet`, whose `updateStrategy.type: RollingUpdate` terminates `pod-0` before recreating it).
- `strategy.rollingUpdate` cannot be set when `strategy.type` is `Recreate` in `Deployment` mode.
- `workload.statefulSet.updateStrategy.rollingUpdate` cannot be set when `workload.statefulSet.updateStrategy.type` is `OnDelete` or `Recreate` in `StatefulSet` mode.
- `persistence.dataSource` and `persistence.dataSourceRef` cannot be set simultaneously.
- Neither `persistence.dataSource` nor `persistence.dataSourceRef` may be set alongside `persistence.existingClaim`.
- When `persistence.dataSourceRef` or `persistence.dataSource` is non-empty, both `kind` and `name` are required.
- `metrics.grafanaOperator.instanceSelector` must specify non-empty `matchLabels` or `matchExpressions` when `metrics.enabled` and `metrics.grafanaOperator.enabled` are `true`.
- At most one of `metrics.grafanaOperator.folder`, `metrics.grafanaOperator.folderRef`, or `metrics.grafanaOperator.folderUID` may be set.
- `metrics.grafanaOperator.resyncPeriod` must be a valid Go duration (e.g. `10m`, `1h30m`), and `metrics.grafanaOperator.uid` must be at most 40 alphanumeric/`-`/`_` characters.
- Declarative `mediaServers.servers[]` entries with music types (`navidrome`, `opensubsonic`) require `mediaServers.features.music.enabled: true`, and Live TV types (`dispatcharr`) require `mediaServers.features.liveTv.enabled: true`.
- `mediaServers.servers[].allowSelfLinking: true` is only supported on `plex`, `jellyfin`, and `silo` servers and renders `MEDIA_SERVER_<KEY>_ALLOW_SELF_LINKING`.
- Each `mediaServers.servers[]` entry cannot combine `token` with `username`/`password`, and inline `token`/`password` values cannot be set alongside `existingSecret`.

## Storage

With `workload.kind: Deployment` and SQLite, the playback history lives on `<fullname>-data`, which carries `helm.sh/resource-policy: keep` (`persistence.keep: true`) so `helm uninstall` leaves it in place:

```sh
kubectl -n miru delete pvc miru-data
```

With `workload.kind: StatefulSet` and `volumeClaimTemplates`, the claim is named `data-<fullname>-0` and its lifecycle is governed by `workload.statefulSet.persistentVolumeClaimRetentionPolicy`:

```sh
kubectl -n miru delete pvc data-miru-0
```

## Pod Security Standard

The chart enforces Kubernetes `restricted` Pod Security Standard settings by default (`runAsNonRoot: true`, `runAsUser: 10001`, `runAsGroup: 10001`, `fsGroup: 10001`, `readOnlyRootFilesystem: true`, `allowPrivilegeEscalation: false`, `capabilities.drop: ["ALL"]`, `seccompProfile.type: RuntimeDefault`, `automountServiceAccountToken: false`, `enableServiceLinks: false`), bounds `/tmp` via `tmpVolume.sizeLimit` (`512Mi`), and supports SHA-256 image digest pinning (`image.digest`).

The chart doesn't create the namespace. Label it to have Kubernetes enforce the `restricted` profile for every pod in it, as in the [Quick Start](#quick-start-sqlite):

```sh
kubectl label namespace miru pod-security.kubernetes.io/enforce=restricted
```

For the full environment variable reference, see [`docs/environment-variables.md`](https://github.com/hononeko/miru/blob/main/docs/environment-variables.md).
