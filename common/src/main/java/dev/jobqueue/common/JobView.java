package dev.jobqueue.common;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.UUID;

public record JobView(UUID id, JobType type, JsonNode payload, JobStatus status,
                      int attempts, int maxAttempts, Instant availableAt, JsonNode result,
                      String lastError, Instant createdAt, Instant updatedAt, Instant completedAt) {}
