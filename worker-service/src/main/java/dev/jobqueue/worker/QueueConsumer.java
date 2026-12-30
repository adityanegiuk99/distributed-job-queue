package dev.jobqueue.worker;
import dev.jobqueue.common.*;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import java.time.Duration;
import java.util.UUID;
@Component
public class QueueConsumer implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(QueueConsumer.class);
    private final String workerId = UUID.randomUUID().toString();
    private final JobRepository jobs;
    private final StringRedisTemplate redis;
    private final JobHandlers handlers;
    private final String key;
    private volatile boolean ready;
    public QueueConsumer(JobRepository jobs, StringRedisTemplate redis, JobHandlers handlers,
                         @Value("${queue.key}") String key) {
        this.jobs = jobs; this.redis = redis; this.handlers = handlers; this.key = key;
    }
    public void run(ApplicationArguments args) { jobs.registerWorker(workerId); ready = true; }
    @Scheduled(fixedDelay = 100)
    public void poll() {
        if (!ready) return;
        try {
            String message = redis.opsForList().leftPop(key, Duration.ofSeconds(1));
            if (message == null) return;
            var claim = jobs.claim(UUID.fromString(message), workerId, UUID.randomUUID());
            if (claim.isEmpty()) return;
            var c = claim.get();
            try { jobs.succeed(c.job().id(), c.token(), handlers.execute(c.job())); }
            catch (Exception e) { jobs.fail(c.job().id(), c.token(), e.getClass().getSimpleName()); }
        } catch (RuntimeException e) { log.error("Polling failed", e); }
    }
    @PreDestroy public void shutdown() { ready = false; jobs.stopWorker(workerId); }
}