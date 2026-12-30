package dev.jobqueue.api;

import dev.jobqueue.common.JobRepository;
import dev.jobqueue.common.JobStatus;
import dev.jobqueue.common.JobView;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import java.util.List;
import java.util.Map;

@RestController
public class DashboardController {
    private final JobRepository jobs;
    public DashboardController(JobRepository jobs) { this.jobs = jobs; }

    public record Failure(String id, String status, int attempts, String error) {}
    public record Dashboard(List<Map<String, Object>> counts, List<Map<String, Object>> workers, List<Failure> failures) {}

    @GetMapping("/dashboard/data")
    public Dashboard data() {
        List<Failure> failures = jobs.list(JobStatus.DEAD, 20, 0).stream()
            .map(job -> new Failure(job.id().toString(), job.status().name(), job.attempts(), job.lastError())).toList();
        return new Dashboard(jobs.statusCounts(), jobs.workerSummaries(), failures);
    }
}
