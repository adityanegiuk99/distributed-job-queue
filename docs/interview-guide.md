# Interview practice

Answer each question aloud before opening the notes.

## Step 4 — Recovery

1. Why is worker liveness separate from a job lease?
2. What happens if Redis loses an ID after the API commits?
3. What prevents a stale worker from writing a result?

<details><summary>Answer notes</summary>

- Worker heartbeats inform the dashboard. A job lease controls ownership for one execution.
- The sweeper finds eligible durable rows and republishes IDs. Duplicate publications are safe for claiming.
- Completion checks both the current token and the lease deadline. External side effects need their own protection.
</details>

## Step 5 — Retries

1. Why add jitter to exponential backoff?
2. Why count claims as attempts?
3. What does a manual retry change?

<details><summary>Answer notes</summary>

- Jitter spreads retries across time, reducing synchronized bursts.
- A claim may execute before a worker crashes. Counting it bounds repeated execution after crashes.
- A manual retry moves a dead job to QUEUED and resets its attempt budget.
</details>

## Step 6 — Tests

1. Why test claims against PostgreSQL instead of an in-memory database?
2. What does killing the worker during a job prove?
3. What does the crash test still leave unproven?

<details><summary>Answer notes</summary>

- PostgreSQL locking, SQL syntax and isolation behavior matter to the claim.
- The lease expires, maintenance recovers the job and another worker completes a later attempt.
- One test cannot cover every timing, network partition or external side effect.
</details>

## Step 7 — Observability and load

1. What does the dashboard's live worker indicator mean?
2. How would you measure completion throughput?
3. Why is a short k6 run insufficient to establish capacity?

<details><summary>Answer notes</summary>

- It means an active worker reported a heartbeat within the last 20 seconds.
- Count transitions to SUCCEEDED over a time window and compare against arrivals and backlog.
- A short run may miss saturation, warm-up, resource contention and failure recovery.
</details>

## Step 8 — AWS

1. Why are PostgreSQL and Redis in private subnets?
2. What cost trade-off comes with public Fargate task subnets?
3. Does a budget alert stop charges?

<details><summary>Answer notes</summary>

- Security groups restrict database and cache access to the application tasks.
- Public task subnets allow outbound access without a NAT gateway. Public IPv4 addresses still cost money and inbound access must be restricted.
- Budget alerts notify subscribers. They can be delayed and do not stop resources.
</details>

## Step 9 — Architecture

1. Why is delivery at least once?
2. Why use a unique idempotency key and a request hash?
3. When would you choose a transactional outbox?

<details><summary>Answer notes</summary>

- A worker can finish an external action and crash before recording success. Recovery can execute the handler again.
- The key deduplicates submissions. The hash detects reuse of the key for different input.
- An outbox is useful when publication events need a durable history or must feed multiple consumers.
</details>
