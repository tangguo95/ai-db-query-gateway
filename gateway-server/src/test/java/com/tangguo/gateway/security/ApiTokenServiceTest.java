package com.tangguo.gateway.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.tangguo.gateway.api.ApiDtos.TokenCreateRequest;
import com.tangguo.gateway.api.ApiDtos.TokenScopeUpdateRequest;
import com.tangguo.gateway.api.GatewayException;
import com.tangguo.gateway.audit.AuditService;
import com.tangguo.gateway.config.GatewayProperties;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import tools.jackson.databind.ObjectMapper;

class ApiTokenServiceTest {
    private JdbcTemplate jdbcTemplate;
    private ApiTokenService service;

    @BeforeEach
    void setUp() throws Exception {
        SingleConnectionDataSource dataSource =
                new SingleConnectionDataSource("jdbc:sqlite::memory:", true);
        jdbcTemplate = new JdbcTemplate(dataSource);
        executeMigration("/db/migration/V1__initial_schema.sql");
        executeMigration("/db/migration/V7__server_management.sql");
        executeMigration("/db/migration/V8__kubernetes_connections.sql");
        service = new ApiTokenService(
                jdbcTemplate,
                new ObjectMapper(),
                new GatewayProperties(),
                mock(AuditService.class));
    }

    private void executeMigration(String resource) throws Exception {
        String migration = new String(
                getClass().getResourceAsStream(resource).readAllBytes(),
                StandardCharsets.UTF_8);
        for (String statement : migration.split(";")) {
            if (!statement.isBlank()) {
                jdbcTemplate.execute(statement);
            }
        }
    }

    @Test
    void onlyEnabledReadOnlyDataSourcesCanBeAddedToTokenScope() {
        insertDataSource("strict", "STRICT", true, false);
        insertDataSource("unknown", "UNKNOWN", false, false);

        var created = service.create(request("strict"), "admin");
        assertThat(created.dataSourceIds()).containsExactly("strict");

        assertThatThrownBy(() -> service.create(request("unknown"), "admin"))
                .isInstanceOfSatisfying(
                        GatewayException.class,
                        exception -> assertThat(exception.code()).isEqualTo("DATASOURCE_NOT_AVAILABLE"));
    }

    @Test
    void applicationOnlyCompatibilityDataSourceDoesNotRequirePrivilegeAcceptance() {
        insertDataSource("compatible-accepted", "COMPATIBILITY", true, true);
        insertDataSource("compatible-denied", "COMPATIBILITY", true, false);

        assertThat(service.create(request("compatible-accepted"), "admin").dataSourceIds())
                .containsExactly("compatible-accepted");
        assertThat(service.create(request("compatible-denied"), "admin").dataSourceIds())
                .containsExactly("compatible-denied");
    }

    @Test
    void updatesScopeWithoutChangingRawTokenHashOrExpiry() {
        insertDataSource("strict", "STRICT", true, false);
        insertDataSource("new-source", "COMPATIBILITY", true, false);
        var created = service.create(request("strict"), "admin");
        String originalHash = jdbcTemplate.queryForObject(
                "SELECT token_hash FROM api_token WHERE id = ?", String.class, created.id());

        var updated = service.updateScope(
                created.id(),
                new TokenScopeUpdateRequest(List.of("strict", "new-source", "new-source"), true),
                "admin");

        assertThat(updated.dataSourceIds()).containsExactly("strict", "new-source");
        assertThat(updated.expiresAt()).isEqualTo(created.expiresAt());
        assertThat(jdbcTemplate.queryForObject(
                        "SELECT token_hash FROM api_token WHERE id = ?", String.class, created.id()))
                .isEqualTo(originalHash);
        assertThat(service.authenticate(created.token()).dataSourceIds())
                .containsExactlyInAnyOrder("strict", "new-source");
    }

    @Test
    void rejectsUnavailableDataSourceAndKeepsPreviousScope() {
        insertDataSource("strict", "STRICT", true, false);
        insertDataSource("isolated", "COMPATIBILITY", false, false);
        var created = service.create(request("strict"), "admin");

        assertThatThrownBy(() -> service.updateScope(
                        created.id(),
                        new TokenScopeUpdateRequest(List.of("strict", "isolated"), true),
                        "admin"))
                .isInstanceOfSatisfying(
                        GatewayException.class,
                        exception -> assertThat(exception.code()).isEqualTo("DATASOURCE_NOT_AVAILABLE"));
        assertThat(service.list().getFirst().dataSourceIds()).containsExactly("strict");
    }

    @Test
    void updatesScopeWhileKeepingExistingUnavailableDataSource() {
        insertDataSource("strict", "STRICT", true, false);
        insertDataSource("new-source", "COMPATIBILITY", true, false);
        var created = service.create(request("strict"), "admin");
        jdbcTemplate.update(
                "UPDATE data_source_config SET enabled = 0, read_only_status = 'UNKNOWN' WHERE id = ?",
                "strict");

        var updated = service.updateScope(
                created.id(),
                new TokenScopeUpdateRequest(List.of("strict", "new-source"), true),
                "admin");

        assertThat(updated.dataSourceIds()).containsExactly("strict", "new-source");
    }

    @Test
    void scopeUpdateStillRejectsAddingNewUnavailableDataSource() {
        insertDataSource("existing", "STRICT", true, false);
        insertDataSource("isolated", "COMPATIBILITY", false, false);
        var created = service.create(request("existing"), "admin");
        jdbcTemplate.update(
                "UPDATE data_source_config SET enabled = 0, read_only_status = 'UNKNOWN' WHERE id = ?",
                "existing");

        assertThatThrownBy(() -> service.updateScope(
                        created.id(),
                        new TokenScopeUpdateRequest(List.of("existing", "isolated"), true),
                        "admin"))
                .isInstanceOfSatisfying(
                        GatewayException.class,
                        exception -> assertThat(exception.code()).isEqualTo("DATASOURCE_NOT_AVAILABLE"));
        assertThat(service.list().getFirst().dataSourceIds()).containsExactly("existing");
    }

    @Test
    void scopeUpdateRejectsRetainingDeletedDataSource() {
        insertDataSource("strict", "STRICT", true, false);
        var created = service.create(request("strict"), "admin");
        jdbcTemplate.update("UPDATE data_source_config SET deleted = 1 WHERE id = ?", "strict");

        assertThatThrownBy(() -> service.updateScope(
                        created.id(),
                        new TokenScopeUpdateRequest(List.of("strict"), true),
                        "admin"))
                .isInstanceOfSatisfying(
                        GatewayException.class,
                        exception -> assertThat(exception.code()).isEqualTo("DATASOURCE_NOT_AVAILABLE"));
    }

    @Test
    void updatesScopeWhileKeepingExistingUnavailableServerButRejectsNewUnavailableServer() {
        insertDataSource("strict", "STRICT", true, false);
        insertDataSource("another", "COMPATIBILITY", true, false);
        insertServer("existing-server", true);
        insertServer("disabled-server", false);
        var created = service.create(
                new TokenCreateRequest(
                        "test-token", List.of("strict"), 30, true, List.of("existing-server"), null),
                "admin");
        jdbcTemplate.update("UPDATE server_config SET enabled = 0 WHERE id = ?", "existing-server");

        var updated = service.updateScope(
                created.id(),
                new TokenScopeUpdateRequest(
                        List.of("strict", "another"), true, List.of("existing-server"), null),
                "admin");

        assertThat(updated.serverIds()).containsExactly("existing-server");
        assertThatThrownBy(() -> service.updateScope(
                        created.id(),
                        new TokenScopeUpdateRequest(
                                List.of("strict", "another"),
                                true,
                                List.of("existing-server", "disabled-server"),
                                null),
                        "admin"))
                .isInstanceOfSatisfying(
                        GatewayException.class,
                        exception -> assertThat(exception.code()).isEqualTo("SERVER_NOT_AVAILABLE"));
    }

    @Test
    void updatesScopeWhileKeepingExistingUnavailableClusterButRejectsNewUnavailableCluster() {
        insertDataSource("strict", "STRICT", true, false);
        insertCluster("existing-cluster", true);
        insertCluster("disabled-cluster", false);
        var created = service.create(
                new TokenCreateRequest(
                        "test-token", List.of("strict"), 30, true, null, List.of("existing-cluster")),
                "admin");
        jdbcTemplate.update(
                "UPDATE kubernetes_config SET enabled = 0 WHERE id = ?", "existing-cluster");

        var updated = service.updateScope(
                created.id(),
                new TokenScopeUpdateRequest(
                        List.of("strict"), true, null, List.of("existing-cluster")),
                "admin");

        assertThat(updated.clusterIds()).containsExactly("existing-cluster");
        assertThatThrownBy(() -> service.updateScope(
                        created.id(),
                        new TokenScopeUpdateRequest(
                                List.of("strict"),
                                true,
                                null,
                                List.of("existing-cluster", "disabled-cluster")),
                        "admin"))
                .isInstanceOfSatisfying(
                        GatewayException.class,
                        exception -> assertThat(exception.code()).isEqualTo("KUBERNETES_NOT_AVAILABLE"));
    }

    @Test
    void expiredTokenScopeCannotBeChanged() {
        insertDataSource("strict", "STRICT", true, false);
        var created = service.create(request("strict"), "admin");
        jdbcTemplate.update(
                "UPDATE api_token SET expires_at = ? WHERE id = ?",
                Instant.parse("2020-01-01T00:00:00Z").toString(),
                created.id());

        assertThatThrownBy(() -> service.updateScope(
                        created.id(),
                        new TokenScopeUpdateRequest(List.of("strict"), true),
                        "admin"))
                .isInstanceOfSatisfying(
                        GatewayException.class,
                        exception -> assertThat(exception.code()).isEqualTo("TOKEN_EXPIRED"));
    }

    private TokenCreateRequest request(String dataSourceId) {
        return new TokenCreateRequest("test-token", List.of(dataSourceId), 30, true);
    }

    private void insertDataSource(String id, String status, boolean enabled, boolean allowCompatibility) {
        jdbcTemplate.update(
                """
                INSERT INTO data_source_config(
                    id, name, database_type, secret_ref, read_only_status, enabled, deleted,
                    allow_compatibility, query_timeout_seconds, created_at, updated_at
                ) VALUES (?, ?, 'MYSQL', ?, ?, ?, 0, ?, 10, '2026-07-30T00:00:00Z', '2026-07-30T00:00:00Z')
                """,
                id,
                id,
                "secret-" + id,
                status,
                enabled ? 1 : 0,
                allowCompatibility ? 1 : 0);
    }

    private void insertServer(String id, boolean enabled) {
        jdbcTemplate.update(
                """
                INSERT INTO server_config(id, name, secret_ref, enabled, full_access, updated_at)
                VALUES (?, ?, ?, ?, 0, '2026-07-30T00:00:00Z')
                """,
                id,
                id,
                "secret-" + id,
                enabled ? 1 : 0);
    }

    private void insertCluster(String id, boolean enabled) {
        jdbcTemplate.update(
                """
                INSERT INTO kubernetes_config(
                    id, name, secret_ref, context_name, namespaces,
                    allow_container_query, enabled, updated_at
                ) VALUES (?, ?, ?, 'ctx', '["default"]', 0, ?, '2026-07-30T00:00:00Z')
                """,
                id,
                id,
                "secret-" + id,
                enabled ? 1 : 0);
    }
}
