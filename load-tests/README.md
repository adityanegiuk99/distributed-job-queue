# Local k6 smoke measurement

One local run used Docker Desktop, PostgreSQL 16, Redis 7, Java 21 and k6 0.57.0. With 2 virtual users for 5 seconds, it completed 44 iterations and 132 HTTP requests. All 132 checks passed. The combined HTTP request duration p95 was 51.35 ms.

This short run verifies the workload and includes creation, duplicate submission and lookup requests. It is not a capacity estimate. Repeat longer runs on the target infrastructure and record the environment, backlog, completion rate and latency separately.
