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
              worker_id = ?, lease_expires_at = clock_timestamp() + interval '5 minutes', updated_at = now()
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
            UPDATE jobs SET status = 'DEAD', last_error = ?, claim_token = NULL,
              worker_id = NULL, lease_expires_at = NULL, completed_at = now(), updated_at = now()
            WHERE id = ? AND status = 'RUNNING' AND claim_token = ? AND lease_expires_at > clock_timestamp()
            """, error, id, token) == 1;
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
