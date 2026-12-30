package dev.jobqueue.api;

import com.fasterxml.jackson.databind.JsonNode;
import dev.jobqueue.common.*;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/jobs")
public class JobController {
    public record CreateJob(JobType type, JsonNode payload, String idempotencyKey) {}
    private final JobService service;
    private final JobRepository jobs;

    public JobController(JobService service, JobRepository jobs) { this.service = service; this.jobs = jobs; }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public JobView create(@RequestBody CreateJob request) {
        if (request == null) throw new IllegalArgumentException("Request body is required");
        return service.create(request.type(), request.payload(), request.idempotencyKey());
    }

    @GetMapping("/{id}")
    public JobView get(@PathVariable UUID id) {
        return jobs.find(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Job not found"));
    }

    @GetMapping
    public List<JobView> list(@RequestParam(required = false) JobStatus status,
                              @RequestParam(defaultValue = "50") int limit,
                              @RequestParam(defaultValue = "0") int offset) {
        if (limit < 1 || limit > 100 || offset < 0) throw new IllegalArgumentException("Invalid pagination");
        return jobs.list(status, limit, offset);
    }

    @PostMapping("/{id}/retry")
    public JobView retry(@PathVariable UUID id) { return service.retry(id); }
}
