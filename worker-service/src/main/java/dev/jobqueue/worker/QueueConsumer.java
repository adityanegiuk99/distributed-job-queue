package dev.jobqueue.worker;

import dev.jobqueue.common.Claim;
import dev.jobqueue.common.JobRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

@Component
public class QueueConsumer implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(QueueConsumer.class);
    private final String workerId = UUID.randomUUID().toString();
    private final JobRepository jobs;
    private final StringRedisTemplate redis;
    private final JobHandlers handlers;
    private final String queueKey;
    private final Counter claimed, succeeded, failed;
    private final AtomicReference<Claim> active = new AtomicReference<>();
    private final ExecutorService consumer = Executors.newSingleThreadExecutor();
    private final ScheduledExecutorService heartbeats = Executors.newSingleThreadScheduledExecutor();
    private volatile boolean running;

    public QueueConsumer(JobRepository jobs, StringRedisTemplate redis, JobHandlers handlers,
                         MeterRegistry metrics, @Value("${queue.key}") String queueKey) {
        this.jobs = jobs;
        this.redis = redis;
        this.handlers = handlers;
        this.queueKey = queueKey;
        claimed = metrics.counter("queue.jobs.claimed");
        succeeded = metrics.counter("queue.jobs.succeeded");
        failed = metrics.counter("queue.jobs.failed");
    }

    @Override public void run(ApplicationArguments args) {
        jobs.registerWorker(workerId);
        running = true;
        heartbeats.scheduleWithFixedDelay(this::heartbeat, 0, 5, TimeUnit.SECONDS);
        consumer.submit(this::consume);
        log.info("Worker {} started", workerId);
    }

    private void heartbeat() {
        try {
            jobs.workerHeartbeat(workerId);
            Claim claim = active.get();
            if (claim != null && !jobs.heartbeat(claim.job().id(), claim.token()))
                log.warn("Lease renewal rejected for job {}", claim.job().id());
        } catch (RuntimeException e) { log.warn("Heartbeat failed for worker {}", workerId, e); }
    }

    private void consume() {
        while (running) {
            try {
                String message = redis.opsForList().leftPop(queueKey, Duration.ofSeconds(1));
                if (message == null || !running) continue;
                UUID id;
                try { id = UUID.fromString(message); }
                catch (IllegalArgumentException e) { log.warn("Discarded invalid queue message"); continue; }
                var claim = jobs.claim(id, workerId, UUID.randomUUID());
                if (claim.isEmpty()) continue;
                active.set(claim.get());
                claimed.increment();
                try { execute(claim.get()); }
                finally { active.set(null); }
            } catch (RuntimeException e) {
                log.error("Worker {} polling or database operation failed", workerId, e);
                try { Thread.sleep(1000); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); return; }
            }
        }
    }

    private void execute(Claim claim) {
        UUID id = claim.job().id();
        log.info("Worker {} claimed job {} attempt {}", workerId, id, claim.job().attempts());
        com.fasterxml.jackson.databind.JsonNode result;
        try { result = handlers.execute(claim.job()); }
        catch (Exception e) {
            log.warn("Job {} failed", id, e);
            failed.increment();
            jobs.fail(id, claim.token(), e.getClass().getSimpleName());
            return;
        }
        if (jobs.succeed(id, claim.token(), result)) succeeded.increment();
        else log.warn("Completion rejected for job {}", id);
    }

    @PreDestroy public void shutdown() {
        running = false;
        consumer.shutdown();
        try {
            if (!consumer.awaitTermination(30, TimeUnit.SECONDS)) consumer.shutdownNow();
        } catch (InterruptedException e) { consumer.shutdownNow(); Thread.currentThread().interrupt(); }
        heartbeats.shutdownNow();
        try { jobs.stopWorker(workerId); }
        catch (RuntimeException e) { log.warn("Could not mark worker {} stopping", workerId, e); }
    }
}
