package com.tangguo.gateway.datasource;

import com.tangguo.gateway.api.GatewayException;
import com.tangguo.gateway.model.DatabaseType;
import com.tangguo.gateway.secret.ConnectionSecret;
import com.tangguo.gateway.secret.SecretStore;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.annotation.PreDestroy;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

@Component
public class DataSourceConnectionManager {
    private final DataSourceRepository repository;
    private final SecretStore secretStore;
    private final ObjectMapper objectMapper;
    private final ConnectorRegistry connectorRegistry;
    private final ConcurrentHashMap<String, HikariDataSource> pools = new ConcurrentHashMap<>();

    public DataSourceConnectionManager(
            DataSourceRepository repository,
            SecretStore secretStore,
            ObjectMapper objectMapper,
            ConnectorRegistry connectorRegistry) {
        this.repository = repository;
        this.secretStore = secretStore;
        this.objectMapper = objectMapper;
        this.connectorRegistry = connectorRegistry;
    }

    public Connection connection(DataSourceConfig config) throws SQLException {
        return pools.computeIfAbsent(config.id(), ignored -> createPool(config)).getConnection();
    }

    public ConnectionSecret secret(DataSourceConfig config) {
        String json = secretStore.get(config.secretRef())
                .orElseThrow(() -> new GatewayException(
                        HttpStatus.SERVICE_UNAVAILABLE, "DATASOURCE_SECRET_MISSING", "数据源凭据不可用"));
        try {
            return objectMapper.readValue(json, ConnectionSecret.class);
        } catch (JacksonException exception) {
            throw new GatewayException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "DATASOURCE_SECRET_INVALID",
                    "数据源凭据损坏",
                    exception);
        }
    }

    public void invalidate(String dataSourceId) {
        Optional.ofNullable(pools.remove(dataSourceId)).ifPresent(HikariDataSource::close);
    }

    /**
     * 用临时连接池验证尚未保存的连接参数，完成后立即关闭，不写入凭据存储或数据源连接池。
     */
    public <T> T withTemporaryConnection(
            DatabaseType databaseType,
            ConnectionSecret secret,
            int connectionTimeoutSeconds,
            TemporaryConnectionWork<T> work)
            throws SQLException {
        HikariDataSource pool = createPool(
                "gateway-draft-" + UUID.randomUUID().toString().substring(0, 8),
                databaseType,
                secret,
                connectionTimeoutSeconds,
                1);
        try (Connection connection = pool.getConnection()) {
            return work.use(connection);
        } finally {
            pool.close();
        }
    }

    @FunctionalInterface
    public interface TemporaryConnectionWork<T> {
        T use(Connection connection) throws SQLException;
    }

    @PreDestroy
    void closeAll() {
        pools.values().forEach(HikariDataSource::close);
        pools.clear();
    }

    private HikariDataSource createPool(DataSourceConfig config) {
        return createPool(
                "gateway-ds-" + config.id().substring(0, 8),
                config.databaseType(),
                secret(config),
                config.connectionTimeoutSeconds(),
                2);
    }

    private HikariDataSource createPool(
            String poolName,
            DatabaseType databaseType,
            ConnectionSecret secret,
            int connectionTimeoutSeconds,
            int maximumPoolSize) {
        JdbcConnector connector = connectorRegistry.require(databaseType);
        HikariConfig hikari = new HikariConfig();
        hikari.setPoolName(poolName);
        hikari.setDriverClassName(connector.driverClassName());
        hikari.setJdbcUrl(JdbcTimeouts.apply(connector.jdbcUrl(secret), connectionTimeoutSeconds));
        hikari.setUsername(secret.username());
        hikari.setPassword(secret.password());
        hikari.setMaximumPoolSize(maximumPoolSize);
        hikari.setMinimumIdle(0);
        hikari.setAutoCommit(false);
        hikari.setReadOnly(true);
        hikari.setConnectionTimeout(
                JdbcTimeouts.connectionTimeoutMillis(connectionTimeoutSeconds));
        hikari.setValidationTimeout(3_000);
        hikari.setIdleTimeout(60_000);
        hikari.setMaxLifetime(300_000);
        return new HikariDataSource(hikari);
    }
}
