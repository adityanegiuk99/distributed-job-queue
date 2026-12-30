package dev.jobqueue.worker;

import dev.jobqueue.common.JobRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class QueueMaintenance {
    private static final Logger log = LoggerFactory.getLogger(QueueMaintenance.class);
    private final JobRepository jobs;
    private final StringRedisTemplate redis;
    private final String key;
    private final Counter reaped, published;
    private final MeterRegistry metrics;

    public QueueMaintenance(JobRepository jobs, StringRedisTemplate redis, MeterRegistry metrics,
                            @Value("${queue.key}") String key) {
        this.jobs = jobs;
        this.redis = redis;
        this.key = key;
        this.metrics = metrics;
        reaped = metrics.counter("queue.jobs.reaped");
        published = metrics.counter("queue.jobs.republished");
    }

    @Scheduled(fixedDelay = 2000)
    public void reap() {
        try {
            int count = jobs.reapExpired(100);
            if (count > 0) { reaped.increment(count); log.info("Recovered {} expired claims", count); }
        } catch (RuntimeException e) { log.error("Lease reaper failed", e); }
    }

    @Scheduled(fixedDelay = 2000)
    public void sweep() {
        try {
            for (var id : jobs.reservePublications(100)) {
                redis.opsForList().rightPush(key, id.toString());
                published.increment();
            }
        } catch (RuntimeException e) { log.error("Queue sweep failed; reserved IDs will become eligible again", e); }
    }

    @Scheduled(fixedDelay = 60000)
    public void reportMetrics() {
        log.info("Queue metrics claimed={} succeeded={} failed={} reaped={} republished={}",
            metrics.counter("queue.jobs.claimed").count(), metrics.counter("queue.jobs.succeeded").count(),
            metrics.counter("queue.jobs.failed").count(), reaped.count(), published.count());
    }
}
