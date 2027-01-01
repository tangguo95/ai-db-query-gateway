package com.tangguo.gateway.audit;

import com.tangguo.gateway.api.ApiDtos.AuditPage;
import com.tangguo.gateway.api.ApiDtos.AuditView;
import com.tangguo.gateway.api.GatewayException;
import com.tangguo.gateway.security.SettingService;
import jakarta.annotation.PostConstruct;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

@Service
public class AuditService {
    private static final String LAST_CLEANUP_DATE = "audit.last-cleanup-date";
    private static final int BATCH_SIZE = 500;
    private static final String GENESIS_HMAC = "GENESIS";
    private static final String FIELD_SEPARATOR = "\u001f";
    private static final List<String> APPROVAL_EVENTS = List.of(
            "QUERY_PENDING_APPROVAL",
            "QUERY_APPROVAL_REQUESTED",
            "QUERY_APPROVED",
            "QUERY_POLICY_AUTO_APPROVED");

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;
    private final AuditCryptoService crypto;
    private final SettingService settings;
    private final TransactionTemplate transaction;
    private volatile boolean chainValid = true;

    public AuditService(
            JdbcTemplate jdbcTemplate,
            ObjectMapper objectMapper,
            AuditCryptoService crypto,
            SettingService settings,
            PlatformTransactionManager transactionManager) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
        this.crypto = crypto;
        this.settings = settings;
        this.transaction = new TransactionTemplate(transactionManager);
    }

    /**
     * 审计采用同步先写策略；任何加密或写入失败都会中止业务操作，避免无审计执行生产查询。
     */
    public synchronized void record(AuditCommand command) {
        if (!chainValid) {
            throw new GatewayException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "AUDIT_CHAIN_INVALID",
                    "审计链校验未通过，操作已中止");
        }
        try {
            String previous = jdbcTemplate.query(
                    "SELECT record_hmac FROM audit_event ORDER BY sequence_no DESC LIMIT 1",
                    resultSet -> resultSet.next() ? resultSet.getString(1) : GENESIS_HMAC);
            String eventId = UUID.randomUUID().toString();
            String occurredAt = Instant.now().toString();
            String payload = crypto.encrypt(objectMapper.writeValueAsString(command.sensitivePayload()));
            String material = material(
                    eventId,
                    occurredAt,
                    command.actor(),
                    command.actorType().name(),
                    command.eventType(),
                    command.dataSourceId(),
                    command.queryId(),
                    command.purpose(),
                    command.sqlFingerprint(),
                    payload,
                    command.status(),
                    command.durationMs(),
                    command.rowCount(),
                    command.byteCount(),
                    command.errorCode(),
                    previous);
            String hmac = crypto.hmac(material);
            jdbcTemplate.update(
                    """
                    INSERT INTO audit_event(
                        event_id, occurred_at, actor, actor_type, event_type, data_source_id, query_id,
                        purpose, sql_fingerprint, encrypted_payload, status, duration_ms, row_count,
                        byte_count, error_code, previous_hmac, record_hmac)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    eventId,
                    occurredAt,
                    command.actor(),
                    command.actorType().name(),
                    command.eventType(),
                    command.dataSourceId(),
                    command.queryId(),
                    command.purpose(),
                    command.sqlFingerprint(),
                    payload,
                    command.status(),
                    command.durationMs(),
                    command.rowCount(),
                    command.byteCount(),
                    command.errorCode(),
                    previous,
                    hmac);
        } catch (RuntimeException exception) {
            chainValid = false;
            throw new GatewayException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "AUDIT_UNAVAILABLE",
                    "审计写入失败，操作已中止",
                    exception);
        }
    }

    @PostConstruct
    @Scheduled(cron = "0 0 0 * * *")
    public synchronized void verifyAndCleanUp() {
        try {
            transaction.executeWithoutResult(status -> {
                // 过期记录也必须先校验，避免清理时掩盖被篡改的记录。
                if (!verifyChain()) {
                    throw new IllegalStateException("审计链校验失败，已中止清理");
                }
                Instant now = Instant.now();
                String today = now.atZone(ZoneId.systemDefault()).toLocalDate().toString();
                if (settings.get(LAST_CLEANUP_DATE).filter(today::equals).isPresent()) {
                    return;
                }
                // Instant 统一写入 UTC，去掉末尾 Z 才能正确比较同一秒内不同精度的时间。
                int deleted = jdbcTemplate.update(
                        "DELETE FROM audit_event WHERE rtrim(occurred_at, 'Z') < rtrim(?, 'Z')",
                        now.minus(Duration.ofDays(1)).toString());
                if (deleted > 0) {
                    rebuildChain();
                }
                settings.put(LAST_CLEANUP_DATE, today);
            });
        } catch (RuntimeException exception) {
            chainValid = false;
            throw exception;
        }
    }

    public synchronized boolean verifyChain() {
        try {
            chainValid = jdbcTemplate.query("SELECT * FROM audit_event ORDER BY sequence_no", rows -> {
                String previous = GENESIS_HMAC;
                while (rows.next()) {
                    String actual = rows.getString("record_hmac");
                    if (!crypto.constantTimeEquals(previous, rows.getString("previous_hmac"))
                            || !crypto.constantTimeEquals(recordHmac(rows, previous), actual)) {
                        return false;
                    }
                    previous = actual;
                }
                return true;
            });
        } catch (RuntimeException exception) {
            chainValid = false;
        }
        return chainValid;
    }

    // 保留原序号、事件内容和密文，从 GENESIS 分批重连剩余记录。
    private void rebuildChain() {
        AuditLink last = new AuditLink(0, null, GENESIS_HMAC);
        while (true) {
            AuditLink start = last;
            List<AuditLink> links = jdbcTemplate.query(
                    "SELECT * FROM audit_event WHERE sequence_no > ? ORDER BY sequence_no LIMIT ?",
                    rows -> {
                        List<AuditLink> batch = new ArrayList<>();
                        String previous = start.hmac();
                        while (rows.next()) {
                            String hmac = recordHmac(rows, previous);
                            batch.add(new AuditLink(rows.getLong("sequence_no"), previous, hmac));
                            previous = hmac;
                        }
                        return batch;
                    },
                    start.sequence(), BATCH_SIZE);
            if (links.isEmpty()) {
                return;
            }
            jdbcTemplate.batchUpdate(
                    "UPDATE audit_event SET previous_hmac = ?, record_hmac = ? WHERE sequence_no = ?",
                    links, BATCH_SIZE, (statement, link) -> {
                        statement.setString(1, link.previous());
                        statement.setString(2, link.hmac());
                        statement.setLong(3, link.sequence());
                    });
            last = links.getLast();
        }
    }

    private record AuditLink(long sequence, String previous, String hmac) {}

    private String recordHmac(ResultSet row, String previous) throws SQLException {
        return crypto.hmac(material(
                row.getString("event_id"),
                row.getString("occurred_at"),
                row.getString("actor"),
                row.getString("actor_type"),
                row.getString("event_type"),
                row.getString("data_source_id"),
                row.getString("query_id"),
                row.getString("purpose"),
                row.getString("sql_fingerprint"),
                row.getString("encrypted_payload"),
                row.getString("status"),
                nullableLong(row, "duration_ms"),
                nullableInteger(row, "row_count"),
                nullableLong(row, "byte_count"),
                row.getString("error_code"),
                previous));
    }

    public boolean isChainValid() {
        return chainValid;
    }

    public AuditPage findPage(
            int page, int size, String eventType, String status, String queryId) {
        return findPage(page, size, eventType, status, queryId, null, null);
    }

    public AuditPage findPage(
            int page, int size, String eventType, String status, String queryId, Instant from, Instant to) {
        return findRecords(page, size, eventType, status, queryId, from, to, 200);
    }

    public List<AuditView> exportRecords(
            String eventType, String status, String queryId, Instant from, Instant to) {
        var result = findRecords(0, 50_001, eventType, status, queryId, from, to, 50_001);
        if (result.total() > 50_000) {
            throw new GatewayException(HttpStatus.BAD_REQUEST, "AUDIT_EXPORT_TOO_LARGE",
                    "导出最多支持 50000 条记录，请缩小时间或事件范围");
        }
        return result.items();
    }

    private AuditPage findRecords(
            int page, int size, String eventType, String status, String queryId,
            Instant from, Instant to, int maxSize) {
        if (from != null && to != null && !from.isBefore(to)) {
            throw new GatewayException(HttpStatus.BAD_REQUEST, "INVALID_AUDIT_FILTER", "开始时间必须早于结束时间");
        }
        int safeSize = Math.max(1, Math.min(size, maxSize));
        int safePage = Math.max(0, page);
        String normalizedEventType = optionalFilter(eventType, 64, "eventType");
        String normalizedStatus = optionalFilter(status, 32, "status");
        String normalizedQueryId = optionalQueryId(queryId);
        List<String> predicates = new ArrayList<>();
        List<Object> arguments = new ArrayList<>();
        // 使用时间值比较，兼容历史 ISO 时间的小数秒精度；结束时间为开区间。
        if (from != null) {
            predicates.add("julianday(a.occurred_at) >= julianday(?)");
            arguments.add(from.toString());
        }
        if (to != null) {
            predicates.add("julianday(a.occurred_at) < julianday(?)");
            arguments.add(to.toString());
        }
        if (normalizedEventType != null) {
            if ("APPROVAL".equals(normalizedEventType)) {
                predicates.add("a.event_type IN (?, ?, ?, ?)");
                arguments.addAll(APPROVAL_EVENTS);
            } else {
                predicates.add("a.event_type LIKE ? ESCAPE '\\'");
                arguments.add(escapeLike(normalizedEventType) + "%");
            }
        }
        if (normalizedStatus != null) {
            predicates.add("a.status = ?");
            arguments.add(normalizedStatus);
        }
        if (normalizedQueryId != null) {
            predicates.add("a.query_id = ?");
            arguments.add(normalizedQueryId);
        }
        String where = predicates.isEmpty() ? "" : " WHERE " + String.join(" AND ", predicates);
        List<Object> pageArguments = new ArrayList<>(arguments);
        pageArguments.add(safeSize);
        pageArguments.add(safePage * safeSize);
        List<AuditView> items = jdbcTemplate.query(
                """
                SELECT a.sequence_no, a.event_id, a.occurred_at, a.actor, a.actor_type, a.event_type,
                       a.data_source_id, COALESCE(ds.name, a.data_source_id) AS data_source_name,
                       a.query_id, a.purpose, a.sql_fingerprint, a.status, a.duration_ms,
                       a.row_count, a.byte_count, a.error_code
                  FROM audit_event a
                  LEFT JOIN data_source_config ds ON ds.id = a.data_source_id
                """
                        + where
                        + " ORDER BY sequence_no DESC LIMIT ? OFFSET ?",
                (resultSet, rowNum) -> new AuditView(
                        resultSet.getLong("sequence_no"),
                        resultSet.getString("event_id"),
                        Instant.parse(resultSet.getString("occurred_at")),
                        resultSet.getString("actor"),
                        resultSet.getString("actor_type"),
                        resultSet.getString("event_type"),
                        resultSet.getString("data_source_id"),
                        resultSet.getString("data_source_name"),
                        resultSet.getString("query_id"),
                        resultSet.getString("purpose"),
                        resultSet.getString("sql_fingerprint"),
                        resultSet.getString("status"),
                        nullableLong(resultSet, "duration_ms"),
                        nullableInteger(resultSet, "row_count"),
                        nullableLong(resultSet, "byte_count"),
                        resultSet.getString("error_code"),
                        chainValid),
                pageArguments.toArray());
        Long totalValue = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM audit_event a LEFT JOIN data_source_config ds ON ds.id = a.data_source_id" + where,
                Long.class,
                arguments.toArray());
        long total = totalValue == null ? 0 : totalValue;
        return new AuditPage(items, safePage, safeSize, total, chainValid);
    }

    private String optionalFilter(String value, int maxLength, String field) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String normalized = value.trim().toUpperCase(java.util.Locale.ROOT);
        if (normalized.length() > maxLength || !normalized.matches("[A-Z0-9_]+")) {
            throw new GatewayException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_AUDIT_FILTER",
                    "审计筛选字段 " + field + " 格式无效");
        }
        return normalized;
    }

    private String optionalQueryId(String queryId) {
        if (queryId == null || queryId.isBlank()) {
            return null;
        }
        String normalized = queryId.trim();
        try {
            return UUID.fromString(normalized).toString();
        } catch (IllegalArgumentException exception) {
            throw new GatewayException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_AUDIT_FILTER",
                    "审计 queryId 格式无效");
        }
    }

    private String escapeLike(String value) {
        return value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    private String material(
            Object eventId,
            Object occurredAt,
            Object actor,
            Object actorType,
            Object eventType,
            Object dataSourceId,
            Object queryId,
            Object purpose,
            Object sqlFingerprint,
            Object payload,
            Object status,
            Object durationMs,
            Object rowCount,
            Object byteCount,
            Object errorCode,
            Object previous) {
        return String.join(
                FIELD_SEPARATOR,
                string(eventId),
                string(occurredAt),
                string(actor),
                string(actorType),
                string(eventType),
                string(dataSourceId),
                string(queryId),
                string(purpose),
                string(sqlFingerprint),
                string(payload),
                string(status),
                string(durationMs),
                string(rowCount),
                string(byteCount),
                string(errorCode),
                string(previous));
    }

    private String string(Object value) {
        return value == null ? "" : value.toString();
    }

    private Long nullableLong(ResultSet resultSet, String column) throws SQLException {
        long value = resultSet.getLong(column);
        return resultSet.wasNull() ? null : value;
    }

    private Integer nullableInteger(ResultSet resultSet, String column) throws SQLException {
        int value = resultSet.getInt(column);
        return resultSet.wasNull() ? null : value;
    }
}
