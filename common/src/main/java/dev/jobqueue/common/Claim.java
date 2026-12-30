package dev.jobqueue.common;

import java.util.UUID;

public record Claim(JobView job, UUID token) {}
