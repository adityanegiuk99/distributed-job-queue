package dev.jobqueue.common;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public class JobRepository {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    public JobRepository(JdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    public record Existing(UUID id, String requestHash) {}

    public boolean insert(UUID id, JobType type, JsonNode payload, String key, String hash) {
        return jdbc.update("""
            INSERT INTO jobs(id, type, payload, idempotency_key, request_hash)
            VALUES (?, ?, ?::jsonb, ?, ?) ON CONFLICT (idempotency_key) DO NOTHING
            """, id, type.name(), payload.toString(), key, hash) == 1;
    }

    public Existing findByKey(String key) {
        return jdbc.queryForObject("SELECT id, request_hash FROM jobs WHERE idempotency_key = ?",
            (rs, n) -> new Existing(rs.getObject("id", UUID.class), rs.getString("request_hash")), key);
    }

    public Optional<JobView> find(UUID id) {
        return jdbc.query("SELECT * FROM jobs WHERE id = ?", mapper, id).stream().findFirst();
    }

    public List<JobView> list(JobStatus status, int limit, int offset) {
        if (status == null) {
            return jdbc.query("SELECT * FROM jobs ORDER BY created_at DESC, id LIMIT ? OFFSET ?", mapper, limit, offset);
        }
        return jdbc.query("SELECT * FROM jobs WHERE status = ? ORDER BY created_at DESC, id LIMIT ? OFFSET ?",
            mapper, status.name(), limit, offset);
    }

    public boolean retryDead(UUID id) {
        return jdbc.update("""
            UPDATE jobs SET status = 'QUEUED', attempts = 0, available_at = now(),
              result = NULL, last_error = NULL, completed_at = NULL, updated_at = now()
            WHERE id = ? AND status = 'DEAD'
            """, id) == 1;
    }

    public void registerWorker(String id) {
        jdbc.update("""
            INSERT INTO workers(id) VALUES (?) ON CONFLICT (id) DO UPDATE
            SET last_heartbeat_at = now(), status = 'ACTIVE'
            """, id);
    }

    public void stopWorker(String id) {
        jdbc.update("UPDATE workers SET status = 'STOPPING' WHERE id = ?", id);
    }

    public Optional<Claim> claim(UUID id, String worker, UUID token) {
        List<JobView> rows = jdbc.query("""
            UPDATE jobs SET status = 'RUNNING', attempts = attempts + 1, claim_token = ?,
              worker_id = ?, lease_expires_at = clock_timestamp() + interval '30 seconds', updated_at = now()
            WHERE id = ? AND status IN ('QUEUED', 'RETRYING')
              AND available_at <= now() AND attempts < max_attempts
            RETURNING *
            """, mapper, token, worker, id);
        return rows.stream().findFirst().map(job -> new Claim(job, token));
    }

    public boolean succeed(UUID id, UUID token, JsonNode result) {
        return jdbc.update("""
            UPDATE jobs SET status = 'SUCCEEDED', result = ?::jsonb, last_error = NULL,
              claim_token = NULL, worker_id = NULL, lease_expires_at = NULL,
              completed_at = now(), updated_at = now()
            WHERE id = ? AND status = 'RUNNING' AND claim_token = ? AND lease_expires_at > clock_timestamp()
            """, result.toString(), id, token) == 1;
    }

    public boolean fail(UUID id, UUID token, String error) {
        return jdbc.update("""
            UPDATE jobs SET status = CASE WHEN attempts >= max_attempts THEN 'DEAD' ELSE 'RETRYING' END,
              last_error = ?, claim_token = NULL, worker_id = NULL, lease_expires_at = NULL,
              completed_at = CASE WHEN attempts >= max_attempts THEN clock_timestamp() ELSE NULL END,
              available_at = clock_timestamp() + interval '1 millisecond' *
                (random() * least(60000.0, 1000.0 * power(2.0, least(attempts - 1, 16)))),
              last_published_at = NULL, updated_at = clock_timestamp()
            WHERE id = ? AND status = 'RUNNING' AND claim_token = ? AND lease_expires_at > clock_timestamp()
            """, error, id, token) == 1;
    }

    public boolean heartbeat(UUID id, UUID token) {
        return jdbc.update("""
            UPDATE jobs SET lease_expires_at = clock_timestamp() + interval '30 seconds', updated_at = clock_timestamp()
            WHERE id = ? AND status = 'RUNNING' AND claim_token = ? AND lease_expires_at > clock_timestamp()
            """, id, token) == 1;
    }

    public void workerHeartbeat(String worker) {
        jdbc.update("UPDATE workers SET last_heartbeat_at = clock_timestamp() WHERE id = ?", worker);
    }

    public int reapExpired(int limit) {
        return jdbc.update("""
            WITH expired AS (
              SELECT id FROM jobs WHERE status = 'RUNNING' AND lease_expires_at <= clock_timestamp()
              ORDER BY lease_expires_at LIMIT ? FOR UPDATE SKIP LOCKED
            )
            UPDATE jobs j SET status = CASE WHEN j.attempts >= j.max_attempts THEN 'DEAD' ELSE 'RETRYING' END,
              last_error = 'Lease expired', claim_token = NULL, worker_id = NULL, lease_expires_at = NULL,
              completed_at = CASE WHEN j.attempts >= j.max_attempts THEN clock_timestamp() ELSE NULL END,
              available_at = clock_timestamp() + interval '1 millisecond' *
                (random() * least(60000.0, 1000.0 * power(2.0, least(j.attempts - 1, 16)))),
              last_published_at = NULL, updated_at = clock_timestamp()
            FROM expired WHERE j.id = expired.id
            """, limit);
    }

    // Reserve a bounded publication batch. A failed push becomes eligible again after 15 seconds.
    public List<UUID> reservePublications(int limit) {
        return jdbc.query("""
            WITH ready AS (
              SELECT id FROM jobs WHERE status IN ('QUEUED', 'RETRYING') AND available_at <= clock_timestamp()
                AND attempts < max_attempts
                AND (last_published_at IS NULL OR last_published_at <= clock_timestamp() - interval '15 seconds')
              ORDER BY last_published_at NULLS FIRST, available_at, id LIMIT ? FOR UPDATE SKIP LOCKED
            )
            UPDATE jobs j SET last_published_at = clock_timestamp() FROM ready WHERE j.id = ready.id RETURNING j.id
            """, (rs, n) -> rs.getObject("id", UUID.class), limit);
    }

    public List<java.util.Map<String, Object>> workerSummaries() {
        return jdbc.queryForList("""
            SELECT id, status, started_at, last_heartbeat_at,
              (status = 'ACTIVE' AND last_heartbeat_at > clock_timestamp() - interval '20 seconds') AS live
            FROM workers ORDER BY started_at DESC LIMIT 200
            """);
    }

    public List<java.util.Map<String, Object>> statusCounts() {
        return jdbc.queryForList("SELECT status, count(*) AS count FROM jobs GROUP BY status ORDER BY status");
    }

    private final RowMapper<JobView> mapper = (rs, n) -> new JobView(
        rs.getObject("id", UUID.class), JobType.valueOf(rs.getString("type")),
        parse(rs.getString("payload")), JobStatus.valueOf(rs.getString("status")),
        rs.getInt("attempts"), rs.getInt("max_attempts"), instant(rs, "available_at"),
        parse(rs.getString("result")), rs.getString("last_error"), instant(rs, "created_at"),
        instant(rs, "updated_at"), instant(rs, "completed_at"));

    private JsonNode parse(String value) throws SQLException {
        if (value == null) return null;
        try { return json.readTree(value); }
        catch (JsonProcessingException e) { throw new SQLException("Invalid stored JSON", e); }
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }
}
