package com.tangguo.gateway.datasource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.tangguo.gateway.api.ApiDtos.DataSourceCreateRequest;
import com.tangguo.gateway.api.ApiDtos.DataSourceTestResult;
import com.tangguo.gateway.api.GatewayException;
import com.tangguo.gateway.api.ApiDtos.DataSourceView;
import com.tangguo.gateway.audit.AuditService;
import com.tangguo.gateway.model.DatabaseType;
import com.tangguo.gateway.model.ReadOnlyStatus;
import com.tangguo.gateway.secret.ConnectionSecret;
import com.tangguo.gateway.secret.SecretStore;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.SQLException;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.ObjectMapper;

class DataSourceServiceConnectionTest {
    private DataSourceRepository repository;
    private SecretStore secretStore;
    private ObjectMapper objectMapper;
    private DataSourceConnectionManager connections;
    private ConnectorRegistry connectorRegistry;
    private AuditService auditService;
    private DataSourceRecoveryPolicyService recoveryPolicy;
    private DataSourceService service;
    private Connection connection;

    @BeforeEach
    void setUp() throws Exception {
        repository = mock(DataSourceRepository.class);
        secretStore = mock(SecretStore.class);
        objectMapper = mock(ObjectMapper.class);
        connections = mock(DataSourceConnectionManager.class);
        connectorRegistry = mock(ConnectorRegistry.class);
        auditService = mock(AuditService.class);
        recoveryPolicy = mock(DataSourceRecoveryPolicyService.class);
        connection = mock(Connection.class);
        DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        when(connection.getMetaData()).thenReturn(metadata);
        when(metadata.getDatabaseProductVersion()).thenReturn("8.4.0");
        when(metadata.getUserName()).thenReturn("reader@%");
        when(objectMapper.writeValueAsString(any())).thenReturn("{}");
        service = new DataSourceService(
                repository,
                secretStore,
                objectMapper,
                connections,
                connectorRegistry,
                auditService,
                recoveryPolicy);
    }

    @Test
    void testConnectionUsesTemporaryConnectionWithoutSavingAnything() throws Exception {
        stubTemporaryConnection();

        DataSourceTestResult result = service.testConnection(request(), "admin");

        assertThat(result.reachable()).isTrue();
        assertThat(result.readOnlyStatus()).isEqualTo(ReadOnlyStatus.COMPATIBILITY);
        assertThat(result.enabled()).isTrue();
        assertThat(result.databaseVersion()).isEqualTo("8.4.0");
        assertThat(result.account()).isEqualTo("reader@%");
        assertThat(result.message()).contains("连接检查通过");
        verifyNoInteractions(repository);
        verifyNoInteractions(secretStore);
        verify(auditService, times(2)).record(any());
    }

    @Test
    void testConnectionFailureIsAuditedAndReturnsGatewayError() throws Exception {
        when(connections.withTemporaryConnection(
                        eq(DatabaseType.MYSQL), any(ConnectionSecret.class), eq(5), any()))
                .thenThrow(new SQLException("connection refused"));

        assertThatThrownBy(() -> service.testConnection(request(), "admin"))
                .isInstanceOfSatisfying(GatewayException.class, exception -> {
                    assertThat(exception.code()).isEqualTo("DATABASE_CONNECTION_FAILED");
                    assertThat(exception.status().value()).isEqualTo(502);
                });
        verifyNoInteractions(repository);
        verifyNoInteractions(secretStore);
        verify(auditService, times(2)).record(any());
    }

    @Test
    void createPersistsVerifiedAndEnabledDataSourceAfterConnectionPasses() throws Exception {
        stubTemporaryConnection();

        DataSourceView created = service.create(request(), "admin");

        ArgumentCaptor<DataSourceConfig> configCaptor = ArgumentCaptor.forClass(DataSourceConfig.class);
        verify(repository).insert(configCaptor.capture());
        DataSourceConfig saved = configCaptor.getValue();
        assertThat(saved.readOnlyStatus()).isEqualTo(ReadOnlyStatus.COMPATIBILITY);
        assertThat(saved.enabled()).isTrue();
        assertThat(saved.lastTestedAt()).isNotNull();
        assertThat(saved.lastTestMessage()).isEqualTo("连接检查通过，查询操作由网关统一执行只读控制");
        assertThat(created.readOnlyStatus()).isEqualTo(ReadOnlyStatus.COMPATIBILITY);
        assertThat(created.enabled()).isTrue();
        verify(secretStore).put(anyString(), anyString());
        verify(auditService, times(2)).record(any());
    }

    @Test
    void createDoesNotPersistDataSourceWhenConnectionFails() throws Exception {
        when(connections.withTemporaryConnection(
                        eq(DatabaseType.MYSQL), any(ConnectionSecret.class), eq(5), any()))
                .thenThrow(new SQLException("connection refused"));

        assertThatThrownBy(() -> service.create(request(), "admin"))
                .isInstanceOfSatisfying(GatewayException.class, exception ->
                        assertThat(exception.code()).isEqualTo("DATABASE_CONNECTION_FAILED"));
        verifyNoInteractions(repository);
        verify(secretStore, never()).put(anyString(), anyString());
    }

    @Test
    void backupImportStillCreatesIsolatedDataSourceWithoutConnecting() {
        var created = service.createFromBackup(request(), "admin", 10, false);

        ArgumentCaptor<DataSourceConfig> configCaptor = ArgumentCaptor.forClass(DataSourceConfig.class);
        verify(repository).insert(configCaptor.capture());
        DataSourceConfig saved = configCaptor.getValue();
        assertThat(saved.readOnlyStatus()).isEqualTo(ReadOnlyStatus.UNKNOWN);
        assertThat(saved.enabled()).isFalse();
        assertThat(saved.lastTestedAt()).isNull();
        assertThat(saved.lastTestMessage()).isNull();
        assertThat(created.readOnlyStatus()).isEqualTo(ReadOnlyStatus.UNKNOWN);
        verifyNoInteractions(connections);
    }

    private void stubTemporaryConnection() throws Exception {
        when(connections.withTemporaryConnection(
                        eq(DatabaseType.MYSQL), any(ConnectionSecret.class), eq(5), any()))
                .thenAnswer(invocation -> {
                    DataSourceConnectionManager.TemporaryConnectionWork<?> work =
                            invocation.getArgument(3);
                    return work.use(connection);
                });
    }

    private DataSourceCreateRequest request() {
        return new DataSourceCreateRequest(
                "orders",
                DatabaseType.MYSQL,
                "127.0.0.1",
                3306,
                "orders",
                "reader",
                "secret",
                Map.of("tlsMode", "REQUIRED"),
                true,
                10);
    }
}
