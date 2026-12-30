package dev.jobqueue.common;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@Testcontainers
class JobClaimConcurrencyIT {
    @Container
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16");
    static final ObjectMapper json = new ObjectMapper();
    static JdbcTemplate jdbc;
    static JobRepository jobs;

    @BeforeAll
    static void setup() {
        var dataSource = new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        Flyway.configure().dataSource(dataSource).load().migrate();
        jdbc = new JdbcTemplate(dataSource);
        jobs = new JobRepository(jdbc, json);
    }

    @Test
    void onlyOneWorkerClaimsAndStaleTokensCannotComplete() throws Exception {
        UUID id = UUID.randomUUID();
        assertTrue(jobs.insert(id, JobType.SIMULATED_EMAIL,
            json.readTree("{\"recipient\":\"demo@example.com\",\"subject\":\"Welcome\"}"), id.toString(), "test"));

        int contenders = 12;
        var workers = new ArrayList<String>();
        for (int i = 0; i < contenders; i++) {
            String worker = UUID.randomUUID().toString();
            jobs.registerWorker(worker);
            workers.add(worker);
        }
        var ready = new CountDownLatch(contenders);
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(contenders)) {
            var futures = new ArrayList<Future<java.util.Optional<Claim>>>();
            for (String worker : workers) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    if (!start.await(15, TimeUnit.SECONDS)) throw new IllegalStateException("Start timed out");
                    return jobs.claim(id, worker, UUID.randomUUID());
                }));
            }
            assertTrue(ready.await(15, TimeUnit.SECONDS));
            start.countDown();
            var winners = new ArrayList<Claim>();
            for (var future : futures) future.get(20, TimeUnit.SECONDS).ifPresent(winners::add);
            assertEquals(1, winners.size());
            assertEquals(1, jobs.find(id).orElseThrow().attempts());
            assertEquals(JobStatus.RUNNING, jobs.find(id).orElseThrow().status());
            assertFalse(jobs.succeed(id, UUID.randomUUID(), json.createObjectNode()));
            assertTrue(jobs.succeed(id, winners.getFirst().token(), json.createObjectNode()));
            assertFalse(jobs.succeed(id, winners.getFirst().token(), json.createObjectNode()));
            assertEquals(JobStatus.SUCCEEDED, jobs.find(id).orElseThrow().status());
        }
    }

    @Test
    void expiredLeaseRejectsCompletion() throws Exception {
        UUID id = UUID.randomUUID();
        String worker = UUID.randomUUID().toString();
        jobs.registerWorker(worker);
        assertTrue(jobs.insert(id, JobType.SIMULATED_EMAIL, json.createObjectNode(), id.toString(), "test"));
        var claim = jobs.claim(id, worker, UUID.randomUUID()).orElseThrow();
        jdbc.update("UPDATE jobs SET lease_expires_at = now() - interval '1 second' WHERE id = ?", id);
        assertFalse(jobs.succeed(id, claim.token(), json.createObjectNode()));
    }
}
