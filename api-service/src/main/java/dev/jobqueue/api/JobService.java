package dev.jobqueue.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.jobqueue.common.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.server.ResponseStatusException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.TreeMap;
import java.util.UUID;

@Service
public class JobService {
    private static final Logger log = LoggerFactory.getLogger(JobService.class);
    private final JobRepository jobs;
    private final StringRedisTemplate redis;
    private final ObjectMapper json;
    private final String queueKey;

    public JobService(JobRepository jobs, StringRedisTemplate redis, ObjectMapper json,
                      @Value("${queue.key}") String queueKey) {
        this.jobs = jobs;
        this.redis = redis;
        this.json = json;
        this.queueKey = queueKey;
    }

    @Transactional
    public JobView create(JobType type, JsonNode payload, String key) {
        if (type == null || key == null || key.isBlank() || key.length() > 200)
            throw new IllegalArgumentException("type and a nonblank idempotencyKey of at most 200 characters are required");
        JobInputs.validate(type, payload);
        String hash = hash(type.name() + "\n" + canonical(payload));
        UUID id = UUID.randomUUID();
        if (jobs.insert(id, type, payload, key, hash)) {
            publishAfterCommit(id);
        } else {
            JobRepository.Existing existing = jobs.findByKey(key);
            if (!existing.requestHash().equals(hash))
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Idempotency key has different input");
            id = existing.id();
        }
        return jobs.find(id).orElseThrow();
    }

    @Transactional
    public JobView retry(UUID id) {
        if (!jobs.retryDead(id)) {
            if (jobs.find(id).isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Job not found");
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Only DEAD jobs can be retried");
        }
        publishAfterCommit(id);
        return jobs.find(id).orElseThrow();
    }

    private void publishAfterCommit(UUID id) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() {
                try { redis.opsForList().rightPush(queueKey, id.toString()); }
                catch (RuntimeException e) { log.warn("Redis publication failed for job {}", id, e); }
            }
        });
    }

    private JsonNode canonical(JsonNode node) {
        if (node.isObject()) {
            ObjectNode sorted = json.createObjectNode();
            TreeMap<String, JsonNode> fields = new TreeMap<>();
            node.fields().forEachRemaining(e -> fields.put(e.getKey(), e.getValue()));
            fields.forEach((key, value) -> sorted.set(key, canonical(value)));
            return sorted;
        }
        if (node.isArray()) {
            ArrayNode array = json.createArrayNode();
            node.forEach(value -> array.add(canonical(value)));
            return array;
        }
        return node;
    }

    private static String hash(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
}
