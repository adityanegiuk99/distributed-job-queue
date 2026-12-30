# Distributed job queue

A Java 21 and Spring Boot job queue with PostgreSQL, Redis and Flyway. The API and workers run as separate processes. Delivery is **at least once** under durable PostgreSQL and eventual recovery of the workers and Redis.

For interview practice, use the [interview guide](docs/interview-guide.md) alongside the implementation.

## Architecture

```text
Client --HTTPS/API key--> API --transaction--> PostgreSQL
                           |                    ^  |
                     after commit               |  +-- reaper: expired leases
                           v                    |  +-- sweeper: due jobs
                         Redis -- job IDs --> Workers
                                               |
                                      claim / renew / finish
                                               |
                                               +--> PostgreSQL
```

PostgreSQL stores payloads, state, attempts, results and leases. Redis carries only IDs. A handler can run more than once. A claim token fences database writes, and any real external side effect needs its own idempotency mechanism.

## Run locally

Install JDK 21 and Docker with Compose. The Maven wrapper downloads Maven 3.9.11 on first use. Set `JAVA_HOME` to the JDK if needed.

```powershell
docker compose up -d --wait
.\mvnw.cmd clean verify
java -jar api-service/target/api-service-0.1.0-SNAPSHOT.jar
```

In another terminal run

```powershell
java -jar worker-service/target/worker-service-0.1.0-SNAPSHOT.jar
```

Open `http://localhost:8080/dashboard.html` and enter the local key `local-dev-api-key`. The page keeps the key in memory. Stop both processes with Ctrl+C and run `docker compose down` when finished. The database volume persists.

To run both applications in containers instead, use

```powershell
docker compose -f compose.yaml -f compose.apps.yaml up -d --build --wait
docker compose -f compose.yaml -f compose.apps.yaml down
```

## API

All job routes require the `X-API-Key` header. Local credentials are development defaults. Set `API_KEY`, `DB_URL`, `DB_USER`, `DB_PASSWORD`, `REDIS_HOST`, `REDIS_PORT`, `REDIS_PASSWORD` and `QUEUE_KEY` as appropriate for other environments.

```powershell
$headers = @{ 'X-API-Key' = 'local-dev-api-key' }
$body = @{
  type = 'SIMULATED_EMAIL'
  payload = @{ recipient = 'demo@example.com'; subject = 'Welcome' }
  idempotencyKey = 'welcome-user-123'
} | ConvertTo-Json -Depth 5
$job = Invoke-RestMethod -Method Post -Uri http://localhost:8080/jobs -Headers $headers -ContentType 'application/json' -Body $body
Invoke-RestMethod -Uri "http://localhost:8080/jobs/$($job.id)" -Headers $headers
Invoke-RestMethod -Uri 'http://localhost:8080/jobs?status=SUCCEEDED&limit=50&offset=0' -Headers $headers
```

| Route | Behavior |
| --- | --- |
| `POST /jobs` | Creates a job or returns the existing ID for the same key and input. Different input with the same key returns 409. |
| `GET /jobs/{id}` | Returns the job, attempts, result and error summary. |
| `GET /jobs?status=QUEUED` | Lists jobs with optional status, limit (1–100) and offset. |
| `POST /jobs/{id}/retry` | Requeues a DEAD job and resets its attempt budget. Other states return 409. |
| `GET /dashboard/data` | Returns counts, worker liveness and recent dead jobs. |

`SIMULATED_EMAIL` requires `recipient` and `subject`. It sends no real email. Optional `delayMs` and `failUntilAttempt` are test controls. `IMAGE_RESIZE` requires a base64 PNG or JPEG in `imageBase64` and integer `targetWidth` and `targetHeight` from 1 to 2048. Inputs are limited to 1 MiB and four million pixels. The result contains a base64 PNG.

## How recovery works

```text
QUEUED ----claim----> RUNNING ----success----> SUCCEEDED
                         |
                         +-- failure / expired lease --> RETRYING --due/claim--> RUNNING
                         |
                         +-- attempts exhausted ------> DEAD --manual retry--> QUEUED
```

- The API inserts a job with a unique idempotency key and a hash of canonicalized input. It publishes the ID after commit. A failed publish leaves the durable job available to the sweeper.
- A conditional PostgreSQL update claims a due job, increments attempts and creates a fresh token. Concurrent updates recheck eligibility after obtaining the row lock.
- A worker renews its 30-second lease every 5 seconds using a separate thread. Completion and failure require the current token and an unexpired lease.
- The reaper locks expired rows with `SKIP LOCKED` and moves them to RETRYING or DEAD. The sweeper reserves batches of due IDs and republishes them. A reservation can be retried after 15 seconds if publication fails. Multiple maintenance processes can run concurrently.
- Failed attempts use full jitter between zero and an exponentially growing cap, starting at 1 second and capped at 60 seconds. The default budget is five claims. Retries and expired claims consume the same budget.
- On shutdown a worker stops accepting work, waits up to 30 seconds for its current handler and continues heartbeats during that wait. An interrupted or killed process is recovered through lease expiry.

The sweeper favors simple recovery using the existing jobs table. A transactional outbox would give publication its own durable event history. Redis Streams could provide pending-entry tracking, but PostgreSQL remains the ownership authority in this design. The lease cannot undo an external action already performed by a stale worker.

## Verification

```powershell
.\mvnw.cmd verify
docker compose up -d --wait
.\scripts\smoke-test.ps1 -WorkerCount 3 -InjectDuplicates
.\scripts\smoke-test.ps1 -CrashRecovery
docker compose down
```

`mvn verify` runs JUnit and Testcontainers against a temporary PostgreSQL instance. Docker API 1.44 is configured for modern Docker Desktop. The concurrency test races 12 connections, checks the winning claim and rejects stale or expired completion tokens. The smoke script starts and stops its own processes on port 8080. The crash test kills its own worker, waits for lease recovery and checks that a replacement completes attempt two. It also checks dead-letter and manual retry behavior. Logs are under `target/smoke`.

### Load measurement

Install k6 and run with the local API and worker running.

```powershell
k6 run -e VUS=5 -e DURATION=30s load-tests/jobs.js
```

On Windows with Docker Desktop, `.\scripts\load-test.ps1 -Vus 5 -Duration 30s` starts the local applications and runs k6 in a container. Start the Compose dependencies first and build the JARs with `.\mvnw.cmd package`. See the [local measurement](load-tests/README.md) for one smoke run.

Set `BASE_URL`, `API_KEY`, `VUS`, `DURATION` and optionally `RUN_ID` to customize the run. k6 reports observed request rates, latency percentiles and checks. These defaults define a test workload and do not represent measured capacity. Jobs persist after the run, so use a disposable database for large tests. Measure completion throughput and backlog separately from submission latency.

## Deployment

The [AWS runbook](infra/aws/README.md) describes the Terraform deployment, image publication and cleanup. It uses ECS Fargate, RDS PostgreSQL, ElastiCache Redis, an HTTPS load balancer, ECR, Secrets Manager and CloudWatch logs. Resources incur charges. Budget alerts are notifications and do not stop spending.

## Layout

| Path | Purpose |
| --- | --- |
| `common` | Shared types, validation, SQL access and migrations |
| `api-service` | HTTP API, authentication and dashboard |
| `worker-service` | Consumers, handlers, heartbeats and maintenance |
| `scripts` | Process-level smoke and crash checks |
| `load-tests` | k6 workload |
| `infra/aws` | Terraform and deployment runbook |

## Trade-offs and limits

- One worker process executes one job at a time. Scale processes for more concurrency.
- Redis lists may lose an ID on pop or restart. The sweeper restores delivery from PostgreSQL.
- The demo uses a shared API key and bounded image payloads. Production needs key rotation, per-client authorization, request rate limits and request-size limits.
- Worker liveness is inferred from recent heartbeats. Historical worker rows need retention management at scale.
- The AWS configuration uses single-instance database and cache deployments to limit cost. Multi-AZ failover, backups and disaster recovery need additional planning.
- JVM time zones are set to UTC to avoid platform-specific PostgreSQL connection aliases. Database timestamps use `TIMESTAMPTZ`.
