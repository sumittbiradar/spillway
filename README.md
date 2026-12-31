# Spillway

Spillway is a hybrid local-and-cloud model-serving gateway and reliability lab built in **Java 21 LTS** and **Spring Boot 4.2.1**. It serves real text embeddings (`Xenova/all-MiniLM-L6-v2`, INT8 quantized ONNX) through a bounded, observable worker and forwarding gateway so queueing collapse, wasted compute, connection-pooling overhead, and failure recovery can be measured with real CPU contention rather than `Thread.sleep` stubs.

The long-term target connects a constrained local node (M1 Mac, 8 GB RAM) to elastic cloud workers (Oracle Cloud Always Free Ampere A1, 2 OCPU / 12 GB RAM, with Terraform abstractions keeping GCP as a fallback) over WireGuard—shedding overload cleanly, failing over across degraded links, and autoscaling without oscillation.

---

## Status

| Phase | Scope | State |
|---|---|---|
| **Phase 0** | Multi-module Maven build, pure-Java WordPiece tokenizer, ONNX Runtime wrapper, SHA-256 model download, smoke baseline | Complete |
| **Phase 1** | `spillway-worker` REST service, bounded fair concurrency, async warmup, drain-before-close shutdown, Prometheus metrics, Dockerfile | Complete |
| **Phase 2** | Bare `spillway-gateway` (Apache HttpClient 5, pooled/unpooled toggle), `WorkerSelector`/`WorkerClient` seams, `k6` harness, SVG plotter, **Experiment 1** | Complete |
| **Audit & Hardening** | Full multi-area code review: 13 HIGH findings resolved + medium/low contract, keep-alive, Actuator isolation, flat-buffer ONNX, tokenizer, and Dockerfile fixes | Complete (`42/42` tests) |
| **Phase 3** | Gateway admission control (`429 Retry-After`), retry budget (10% cap + jitter), per-worker sliding-window circuit breaker, **Experiment 2** | Planned |
| **Phase 4** | Terraform VPC/VM (OCI A1), WireGuard tunnel (`10.99.0.1` ↔ `10.99.0.2`), Docker Compose stack (Prometheus + Grafana), packet-path verification | Planned |
| **Phase 5** | Local-first EWMA spillover router, Linux `tc netem` chaos injection, **Experiment 4** | Planned |
| **Phase 6** | Docker Engine API autoscaler (`naive` CPU vs `fixed` queue + concurrency with stabilization window), **Experiment 3** | Planned |
| **Phase 7** | `docs/slo.md`, Prometheus alerts, 1-page runbook, 3 ADRs, **Experiment 5** alert/runbook drill | Planned |

---

## Architecture

Solid components below are built and verified today; dashed items are planned for Phases 3–6.

```text
  Load Generator (k6 v2.4.0, open-model constant-arrival-rate)
                              |
                              v  HTTP/1.1 :8080 (X-Request-Id, <= 64 KiB JSON)
  +-------------------------------------------------------------------+
  | spillway-gateway (Spring Boot 4.2.1, Java 21, 26 MB JAR)          |
  |  - GatewayRequestIdFilter (sanitized UUID, preserved on ERROR)    |
  |  - RequestBodyLimitFilter (64 KiB cap -> RFC 9457 413)            |
  |  - GatewayForwardService  (timeoutMs decrement & cap, metrics)    |
  |  - WorkerSelector         (StaticRoundRobinSelector; EWMA later)  |
  |  - ApacheWorkerClient     (HC5 pooled|unpooled, <= 1 MiB resp,    |
  |                            no retries/redirects/compression,      |
  |                            TTL 5m, validate 5s, idle evict 30s)   |
  |  - Actuator (loopback)    127.0.0.1:9080/actuator/prometheus      |
  |  - [Planned: AdmissionController, RetryBudget, CircuitBreaker,    |
  |               SpilloverRouter, DockerAutoscaler]                  |
  +------------------------------+------------------------------------+
                                 |
          HTTP/1.1 Keep-Alive    |  (Phase 4: WireGuard 10.99.0.0/24
          or Connection: close   |   to M1 + internal cloud subnet)
                                 v  :8081
  +-------------------------------------------------------------------+
  | spillway-worker (Spring Boot 4.2.1, Java 21, 77 MB JAR)           |
  |  - RequestIdFilter + RequestBodyLimitFilter (64 KiB -> 413)       |
  |  - WorkerInferenceService                                         |
  |      * Async load + warmup (/health/live=200, /health/ready=503)  |
  |      * Fair Semaphore (tryAcquire(0) fast path for queueDepth=0)  |
  |      * Atomic reserve-then-rollback wait queue + deadline checks  |
  |      * ReentrantReadWriteLock drain-before-close (phase 0)        |
  |  - WordPieceTokenizer (pure Java, ASCII fast-path, Cf/surrogate)  |
  |  - OnnxEmbeddingEngine (flat LongBuffer/FloatBuffer, INT8 MiniLM) |
  |  - Actuator (loopback)    127.0.0.1:9081/actuator/prometheus      |
  +-------------------------------------------------------------------+
```

---

## What Has Been Built (Phases 0–2 + Hardening)

### Shared Contract (`spillway-common`)
Dependency-free pure JDK module holding `ApiConstants` (header name, `384`-dim contract, `4096`-char limit, `500 ms` default / `30_000 ms` max timeout), `EmbedRequest` (`priority` field reserved for Phase 3), `EmbedResponse`, `WorkerInfoResponse` (includes `ready`, `modelLoaded`, `shuttingDown`, `inFlight`, `queueDepth`), and `RequestIdSanitizer` (shared correlation-ID validation rejecting unsafe headers with fresh UUIDs).

### Embedding Worker (`spillway-worker`)
- **Pure-Java WordPiece tokenizer:** Reads BERT `vocab.txt` with zero extra native JNI dependencies across macOS ARM64 and Linux ARM64. Treats `\u000B` and `\f` as whitespace, strips `0x0000`, `0xFFFD`, ISO controls, and Unicode format (`Cf`) characters (`\u200B`, `\uFEFF`), skips `Normalizer.normalize(NFD)` and allocates no substrings on pure-ASCII whole-word hits, and steps backward via `offsetByCodePoints` so surrogate pairs are never split.
- **Flat-buffer ONNX Runtime wrapper:** Runs `Xenova/all-MiniLM-L6-v2` (`model_quantized.onnx`, `onnxruntime 1.32.0`) via flat `LongBuffer` inputs and direct `FloatBuffer` mean-pooling + L2 normalization (zero jagged `long[][]` / `float[][][]` allocations per inference), closing partial sessions on constructor errors and never closing the singleton `OrtEnvironment`.
- **Concurrency & lifecycle safety:** Serves up to `maxConcurrency` via a fair `Semaphore.tryAcquire(0)` fast path so `maxQueueDepth=0` still works cleanly without touching `queueDepth`. Contended callers use atomic reserve-then-rollback queueing bounded by both `maxQueueWaitMs` and the caller's remaining deadline. A `ReentrantReadWriteLock` coordinates async warmup, `embed()`, and `SmartLifecycle.stop()` (phase `0`, draining Tomcat before closing the native `OrtSession` and refusing to close native memory if drain times out).
- **Hardened HTTP surface:** `64 KiB` request-body cap (declared `Content-Length` and chunked/streaming reads) returning RFC 9457 `413` via Jackson 3 `JsonMapper` before JSON parsing; complete RFC 9457 handlers for `400`, `404`, `405`, `413`, `415`, `429`, `500`, `503`, and `504`; error-dispatch `X-Request-Id` preservation; unlimited keep-alive requests with `65s` idle timeout; and loopback-only Actuator on port `9081`.

### Forwarding Gateway (`spillway-gateway`)
- **Explicit transport & routing seams:** `WorkerSelector` (`StaticRoundRobinSelector`) and `WorkerClient` (`ApacheWorkerClient`) isolate routing and HTTP transport cleanly for Phase 3–5 additions.
- **Strict Apache HttpClient 5 configuration:** Supports runtime `pooled` (HTTP/1.1 keep-alive) vs `unpooled` (`Connection: close`) toggling. Disables automatic retries, content compression (prevents gzip-bomb heap spikes), and redirect chasing (prevents SSRF). Enforces `timeToLive=5m`, `validateAfterInactivity=5s`, `evictExpiredConnections()`, and `evictIdleConnections(30s)` so the gateway always retires idle sockets before the worker's `65s` timeout.
- **Deadline propagation & bounded payloads:** Parses inbound `EmbedRequest`, decrements elapsed wait time before dispatch, and caps both the outgoing JSON `timeoutMs` and HC5 per-request `responseTimeout` to `min(readTimeoutMs, remainingMs)`. Caps inbound requests at `64 KiB` (`413`) and streamed upstream responses at `1 MiB` (`502 UPSTREAM_BODY_TOO_LARGE`).
- **Decoupled diagnostics:** Classifies transport failures explicitly into `POOL_TIMEOUT` (`504`), `CONNECT_TIMEOUT` (`504`), `READ_TIMEOUT` (`504`), `BODY_TOO_LARGE` (`502`), and `IO_ERROR` (`502`). Local pool lease timeouts are recorded in `gateway_pool_wait_seconds` and excluded from `gateway_upstream_seconds` so per-worker latency tracking stays clean.

### Containers, CI, Scripts & Test Harness
- **Dockerfiles & `.dockerignore`:** Multi-stage builds using `maven:3.9-eclipse-temurin-21-noble` and glibc `eclipse-temurin:21-jre-noble` (required by `libonnxruntime.so`; do **not** switch to `-alpine`), non-root `spillway` user, exec-form `ENTRYPOINT ["java", "-jar", "/app/app.jar"]`, cgroup-aware `JDK_JAVA_OPTIONS` (`-XX:MaxRAMPercentage=45.0` worker / `50.0` gateway + `-XX:+ExitOnOutOfMemoryError`), and a root `.dockerignore` excluding `.git/`, `.tools/`, `**/target/`, `models/`, `benchmarks/`, `docs/`, `infra/`, and secret/state files.
- **Model integrity & CI:** `scripts/download_model.sh` downloads into a temp file with `curl` timeouts and `trap` cleanup, verifies pinned SHA-256 checksums before moving into `models/`. `.github/workflows/ci.yml` sets `permissions: contents: read`, cancels superseded runs, runs `bash -n` and `python3 -m py_compile`, caches and downloads the ONNX model, runs `mvn -B package`, and builds both Dockerfiles on `ubuntu-latest`.
- **Benchmark tooling:** Open-model `k6 v2.4.0` scripts (`exp01_saturation.js`, `exp01_pooling.js`) and zero-dependency `benchmarks/plot.py` (required `stage_seconds` argument, XML-escaped SVG output, secondary `Error %` axis, automatic `ET.parse` validation).

---

## Measured Evidence So Far

All measurements below were collected on a **MacBook Pro M1 (`arm64`, 8 GB unified memory)** over loopback (`127.0.0.1`).

### Phase 0 — Local ONNX Inference Baseline (`intraOpThreads=2`)

| Metric | Value |
|---|---|
| Model | `Xenova/all-MiniLM-L6-v2` (`model_quantized.onnx`, 22 MB) |
| Cold load time | `950.16 ms` |
| First (unwarmed) inference (10 tokens) | `10.68 ms` |
| Warmed short text (12 tokens, 20-run avg) | `1.38 ms` |
| Warmed long text (200 tokens, 20-run avg) | `17.19 ms` (~12.5× natural cost spread) |
| Cosine similarity | `sim(king, queen) = 0.6854` > `sim(king, banana) = 0.4249` (`dim=384`, norm `1.000000`) |

### Experiment 01A — Baseline Saturation Curve (`0` Dropped Iterations, `0` Client Aborts)

Full setup, swap hygiene (`2159.50M → 2208.69M`, `+49M` across 2m31s), and reproduction commands are in [exp-01-saturation-and-pooling.md](docs/postmortems/exp-01-saturation-and-pooling.md).

![Exp 01A Saturation Curve](benchmarks/results/exp01_saturation.svg)

| Target RPS | Completed/s | Goodput (200/s) | Count | Error % | Dropped | p50 (ms) | p95 (ms) | p99 (ms) | Max (ms) |
|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| 40 | 40.1 | 40.1 | 321 | 0.00% | 0 | 4.84 | 25.88 | 28.28 | 32.95 |
| 80 | 80.0 | 80.0 | 640 | 0.00% | 0 | 4.22 | 31.79 | 37.67 | 52.88 |
| 120 | 120.0 | 120.0 | 960 | 0.00% | 0 | 7.65 | 34.63 | 39.20 | 65.00 |
| 160 | 160.1 | 160.1 | 1281 | 0.00% | 0 | 14.46 | 39.06 | 42.59 | 55.41 |
| 200 | 200.0 | 200.0 | 1600 | 0.00% | 0 | 18.57 | 42.75 | 55.22 | 73.48 |
| **240** | **240.0** | **240.0** | **1920** | **0.00%** | **0** | **850.34** | **1355.09** | **1401.79** | **1429.13** |
| **280** | **280.1** | **214.9** | **2241** | **23.29%** | **0** | **1562.10** | **1803.00** | **1808.51** | **1837.03** |

Between `200` and `240 req/s`, a 20% increase in arrival rate exploded `p50` by **46×** (`18.57 → 850.34 ms`) and `p99` by **25×** (`55.22 → 1401.79 ms`) before a single error fired. At `280 req/s`, goodput fell to `214.9 req/s` with `522` clean `504` responses pinned against the `1800 ms` payload deadline. Exact 3-layer reconciliation (`40` warmup + `8963` k6 = `9003` total):

| Layer | Total | HTTP `200` | HTTP `504` | Status `0` | Notes |
|---|---:|---:|---:|---:|---|
| `k6` | 8963 | 8441 | 522 | 0 | `0` dropped iterations (`vus_max=560`) |
| `spillway-gateway` | 9003 | 8481 | 522 | — | `486 read_timeout` + `36 server_error`; `gateway_pool_wait_seconds_count = 0` |
| `spillway-worker` | 9003 | 8735 | 268 | — | **254 inferences completed after gateway timeout** (wasted CPU) |

### Experiment 01B — Unpooled vs Pooled HTTP/1.1 (`100 req/s × 12s`, Short Queries)

![Exp 01B Connection Pooling](benchmarks/results/exp01_pooling.svg)

| Mode | Completed/s | Count | Error % | Dropped | p50 (ms) | p95 (ms) | p99 (ms) | Max (ms) |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| Unpooled (`Connection: close`) | 100.1 | 1201 | 0.00% | 0 | 3.19 | 3.96 | 4.83 | 15.71 |
| Pooled (`HTTP/1.1 Keep-Alive`) | 100.0 | 1200 | 0.00% | 0 | 2.26 | 3.15 | 4.96 | 11.98 |

Even on loopback with zero network RTT or TLS, disabling keep-alive added **+41% to `p50`**, **+26% to `p95`**, and **+31% to `max`**.

---

## API Contract & Observability

### Endpoints

| Service | Port | Endpoint | Purpose |
|---|---:|---|---|
| Worker | `8081` | `POST /v1/embed` | Run tokenization + ONNX inference; returns `requestId`, `workerId`, `tier`, `dimension`, optional `vector`, `vectorNorm`, `queueMs`, `inferenceMs` |
| Worker | `8081` | `GET /v1/info` | Runtime snapshot (`maxConcurrency`, `maxQueueDepth`, `maxQueueWaitMs`, `ready`, `modelLoaded`, `shuttingDown`, `coldLoadMs`, `warmupMs`, `inFlight`, `queueDepth`) |
| Gateway | `8080` | `POST /v1/embed` | Parse/propagate `timeoutMs` and forward to selected worker |
| Gateway | `8080` | `GET /v1/workers` | Active `httpMode` and configured worker targets |
| Both | `8081` / `8080` | `GET /health/live` | Process liveness (`200 UP`, independent of model/worker state) |
| Both | `8081` / `8080` | `GET /health/ready` | Readiness (`200 UP` or `503 OUT_OF_SERVICE`) |
| Both | `127.0.0.1:9081` / `9080` | `GET /actuator/prometheus` | Prometheus scrape endpoint (public ports return `404 application/problem+json`) |

All responses echo a sanitized `X-Request-Id` header (preserved across servlet `ERROR` dispatches). Request payloads accept `text` (max `4096` chars, `64 KiB` body cap), `priority` (reserved for Phase 3), `timeoutMs` (default `500`, max `30_000`), and `returnVector` (default `true`; set `false` during load tests to avoid egress noise). Null fields are omitted (`non_null` Jackson inclusion).

Error responses use RFC 9457 `application/problem+json` with `reason` and `requestId`:
- `400`: `MALFORMED_JSON`, `INVALID_TEXT`, `TEXT_TOO_LONG`
- `404`: `NOT_FOUND` | `405`: `METHOD_NOT_ALLOWED` | `413`: `PAYLOAD_TOO_LARGE` | `415`: `UNSUPPORTED_MEDIA_TYPE`
- `429` (`Retry-After: 1`): `QUEUE_FULL`, `QUEUE_WAIT_TIMEOUT`
- `500`: `INTERNAL_ERROR`, `INFERENCE_ERROR`
- `502`: `UPSTREAM_ERROR`, `UPSTREAM_BODY_TOO_LARGE`
- `503`: `WORKER_NOT_READY`, `SHUTTING_DOWN`, `INTERRUPTED`, `NO_WORKERS_CONFIGURED`
- `504`: `POOL_TIMEOUT`, `CONNECT_TIMEOUT`, `UPSTREAM_TIMEOUT`, `DEADLINE_EXCEEDED`

### Key Prometheus Metrics

- **Worker (`127.0.0.1:9081`):** `worker_in_flight`, `worker_queue_depth`, `worker_ready`, `worker_queue_wait_seconds` (13 SLO buckets `1 ms..5000 ms`), `worker_inference_seconds` (13 SLO buckets `1 ms..5000 ms`), `worker_requests_total{status}`, `worker_rejected_total{reason}` (capacity/lifecycle rejections only), `worker_invalid_requests_total{reason}` (`400` validation failures separated from alerts).
- **Gateway (`127.0.0.1:9080`):** `gateway_in_flight`, `gateway_upstream_seconds{worker_id, tier, outcome, http_mode}` (wire attempts only), `gateway_pool_wait_seconds{worker_id, tier, http_mode}` (local pool lease timeouts), `gateway_request_seconds{worker_id, tier, status, outcome, http_mode}`, `gateway_requests_total{worker_id, tier, status, outcome, http_mode}` (`outcome` in `ok`, `rejected_429`, `client_error`, `server_error`, `pool_timeout`, `connect_timeout`, `read_timeout`, `io_error`, `body_too_large`).

---

## Configuration Reference

| Variable | Service | Default | Description |
|---|---|---:|---|
| `SERVER_PORT` | Worker / Gateway | `8081` / `8080` | Public HTTP listener port |
| `MANAGEMENT_SERVER_PORT` | Worker / Gateway | `9081` / `9080` | Isolated Actuator listener port |
| `MANAGEMENT_SERVER_ADDRESS` | Worker / Gateway | `127.0.0.1` | Actuator bind address (override only on private networks) |
| `TOMCAT_MAX_THREADS` | Worker / Gateway | `32` / `128` | Tomcat worker pool size |
| `SPRING_THREADS_VIRTUAL_ENABLED` | Worker / Gateway | `false` | Toggle Java 21 virtual threads for benchmarking |
| `SPILLWAY_WORKER_ID` | Worker / Gateway | `worker-local` | Worker identity tag |
| `SPILLWAY_TIER` | Worker / Gateway | `local` | Routing tier (`SPILLWAY_WORKER_TIER` also supported on gateway) |
| `SPILLWAY_INTRA_OP_THREADS` | Worker | `2` | ONNX Runtime intra-op thread count |
| `SPILLWAY_MAX_CONCURRENCY` | Worker | `2` | Concurrent inference permit cap |
| `SPILLWAY_MAX_QUEUE_DEPTH` | Worker | `16` | Bounded wait queue (`0` allowed) |
| `SPILLWAY_MAX_QUEUE_WAIT_MS` | Worker | `250` | Max queue wait before `429 QUEUE_WAIT_TIMEOUT` |
| `SPILLWAY_HTTP_MODE` | Gateway | `pooled` | `pooled` (keep-alive) or `unpooled` (`Connection: close`) |
| `SPILLWAY_CONNECT_TIMEOUT_MS` | Gateway | `500` | TCP connect & connection-pool lease timeout |
| `SPILLWAY_READ_TIMEOUT_MS` | Gateway | `2000` | Max upstream response wait and forwarded `timeoutMs` cap |
| `SPILLWAY_MAX_CONN_TOTAL` / `SPILLWAY_MAX_CONN_PER_ROUTE` | Gateway | `128` / `128` | HC5 connection pool bounds |
| `SPILLWAY_WORKER_URL` | Gateway | `http://127.0.0.1:8081` | Target worker base URL |

---

## Quickstart

Requires **Java 21 LTS** and **Maven 3.9+** (`mvn`).

```bash
# 1. Download all-MiniLM-L6-v2 (INT8 quantized ONNX, 22 MB) + vocab.txt (SHA-256 verified)
./scripts/download_model.sh

# 2. Build, run all 42 tests (22 worker + 20 gateway), and package runnable JARs
mvn -B package
# Fallback on the local M1 dev machine if mvn is not on PATH:
#   export JAVA_HOME=/Library/Java/JavaVirtualMachines/temurin-21.jdk/Contents/Home
#   ./.tools/apache-maven-3.9.16/bin/mvn -B package

# 3. Terminal 1 — start worker (public :8081, loopback Actuator :9081)
java -Xmx512m -jar spillway-worker/target/spillway-worker-0.1.0-SNAPSHOT.jar

# 4. Terminal 2 — start gateway (public :8080, loopback Actuator :9080)
#    Set SPILLWAY_HTTP_MODE=unpooled to disable gateway->worker keep-alive.
java -Xmx256m -jar spillway-gateway/target/spillway-gateway-0.1.0-SNAPSHOT.jar

# 5. Terminal 3 — smoke-test endpoints & loopback metrics
curl -s http://127.0.0.1:8081/health/live
curl -s http://127.0.0.1:8081/health/ready
curl -s http://127.0.0.1:8081/v1/info
curl -s -X POST http://127.0.0.1:8080/v1/embed \
  -H "Content-Type: application/json" \
  -d '{"text":"bounded queues protect tail latency","returnVector":false}'
curl -s http://127.0.0.1:9081/actuator/prometheus | grep ^worker_
curl -s http://127.0.0.1:9080/actuator/prometheus | grep ^gateway_

# 6. Reproduce and plot Experiment 01 (stage_seconds is required)
k6 run --out csv=benchmarks/results/tmp/exp01_saturation.csv benchmarks/k6/exp01_saturation.js
python3 benchmarks/plot.py saturation benchmarks/results/tmp/exp01_saturation.csv \
  benchmarks/results/exp01_saturation.svg \
  "Exp 01A: Baseline Saturation Curve (M1, 1 Worker, 70% Short / 30% Long)" 8
python3 benchmarks/plot.py pooling benchmarks/results/tmp/exp01_unpooled.csv \
  benchmarks/results/tmp/exp01_pooled.csv \
  benchmarks/results/exp01_pooling.svg \
  "Exp 01B: Unpooled vs Pooled HTTP/1.1 at 100 req/s (Short Queries)" 12
```

---

## Repository Layout

```text
spillway/
├── pom.xml                                  # Parent Maven POM (Java 21, Spring Boot 4.2.1)
├── .dockerignore                            # Excludes target/, models/, .tools/, benchmarks/, secrets
├── .github/workflows/ci.yml                 # Build, test, script checks, cached ONNX, Docker builds
├── scripts/download_model.sh                # Temp-file SHA-256 verified model downloader
├── spillway-common/                         # Pure-JDK DTOs, ApiConstants, RequestIdSanitizer
├── spillway-worker/                         # ONNX Runtime worker, tokenizer, limits, Dockerfile, 22 tests
├── spillway-gateway/                        # HC5 forwarding gateway, seams, limits, Dockerfile, 20 tests
├── benchmarks/
│   ├── k6/exp01_saturation.js               # Open-model stepped arrival-rate test (70/30 mix)
│   ├── k6/exp01_pooling.js                  # Pooled vs unpooled keep-alive test
│   ├── plot.py                              # Zero-dependency CSV -> XML-validated SVG plotter
│   └── results/                             # exp01_saturation.svg, exp01_pooling.svg
└── docs/postmortems/
    └── exp-01-saturation-and-pooling.md     # Hypothesis, setup, reconciliation, and conclusions
```

---

## Known Deferred Items & Next Steps

- **Docker image build verification:** Both Dockerfiles are ready and wired into GitHub Actions CI, but `docker build` has not been run locally yet because the M1 dev machine has no container runtime installed; it will be exercised in CI and on the Phase 4 OCI VM.
- **Multi-arch `onnxruntime` JAR size (`77 MB` worker JAR):** Contains ~44.9 MB of non-target native libraries (including `.dSYM`). Kept intact for cross-platform macOS/Linux parity until container image stripping can be verified inside a live Docker build.
- **Offline build conveniences:** `maven-enforcer-plugin` and `./mvnw` are not added yet; `download_model.sh` pins SHA-256 checksums on `main` (commit-hash pinning deferred until `vocab.txt` is verified directly at that revision).
- **Phase 3 (`feat/phase3-reliability`):** Plain-Java `AdmissionController` (`429 Retry-After` shedding), `RetryBudget` (10% cap + jitter), per-worker sliding-window `CircuitBreaker` with injectable `Clock`, and **Experiment 2** proving flat admitted `p99` under 2× overload without those 254 wasted post-timeout worker completions.

## Engineering Guardrails

1. **Reproduce failure before building the fix:** Experiment 1 captured real queue collapse and 254 wasted inferences before Phase 3 adds admission control.
2. **Readable plain Java over magic annotations:** Core reliability primitives stay small, dependency-light, and unit-tested without hiding mechanics behind resilience frameworks.
3. **Strict benchmark hygiene:** Record dropped iterations, client aborts, swap delta, and cross-layer request reconciliation on every run.
4. **No secrets or weights in git:** Keys, `.env` files, Terraform state, and ONNX weights stay gitignored; only templates and SHA-256 download scripts are committed.
