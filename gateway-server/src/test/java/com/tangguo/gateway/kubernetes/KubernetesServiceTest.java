package com.tangguo.gateway.kubernetes;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.tangguo.gateway.api.GatewayException;
import com.tangguo.gateway.audit.AuditService;
import com.tangguo.gateway.secret.InMemorySecretStore;
import com.tangguo.gateway.security.ActorContext;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import tools.jackson.databind.ObjectMapper;

class KubernetesServiceTest {
    private static final String CLUSTER_ID = "cluster-test";
    private static final String CONFIG = "stored-test-kubeconfig";
    private static final List<String> VERSION_CHECK = List.of("get", "--raw", "/version");

    private SingleConnectionDataSource database;
    private InMemorySecretStore secrets;
    private KubectlRunner runner;
    private KubernetesService service;

    @BeforeEach
    void setUp() {
        database = new SingleConnectionDataSource("jdbc:sqlite::memory:", true);
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V8__kubernetes_connections.sql"))
                .execute(database);
        JdbcTemplate jdbc = new JdbcTemplate(database);
        secrets = new InMemorySecretStore();
        runner = mock(KubectlRunner.class);
        ObjectMapper mapper = new ObjectMapper();
        service = new KubernetesService(jdbc, secrets, mapper, mock(AuditService.class), new ActorContext(),
                new KubeconfigPolicy(mapper), new KubernetesQueryPolicy(), runner);
        String reference = "gateway.kubernetes." + CLUSTER_ID;
        secrets.put(reference, CONFIG);
        jdbc.update("""
                INSERT INTO kubernetes_config(id,name,secret_ref,context_name,namespaces,allow_container_query,enabled,updated_at)
                VALUES (?,?,?,?,?,1,0,?)
                """, CLUSTER_ID, "测试集群", reference, "stored-context", "[\"default\"]", "2026-01-01T00:00:00Z");
    }

    @AfterEach
    void closeDatabase() {
        database.destroy();
    }

    @Test
    void enablesSavedClusterWithoutChangingCredentialsOrQueryScope() {
        when(runner.run(CONFIG, VERSION_CHECK)).thenReturn("{\"major\":\"1\",\"minor\":\"32\"}");

        var cluster = service.testAndEnable(CLUSTER_ID);

        assertThat(cluster.enabled()).isTrue();
        assertThat(cluster.context()).isEqualTo("stored-context");
        assertThat(cluster.namespaces()).containsExactly("default");
        assertThat(cluster.allowContainerQuery()).isTrue();
        assertThat(secrets.get("gateway.kubernetes." + CLUSTER_ID)).contains(CONFIG);
    }

    @Test
    void keepsImportedClusterDisabledWhenVersionCheckFails() {
        when(runner.run(CONFIG, VERSION_CHECK)).thenReturn("{}");

        assertThatThrownBy(() -> service.testAndEnable(CLUSTER_ID)).isInstanceOf(GatewayException.class);

        assertThat(service.list()).singleElement().satisfies(cluster -> assertThat(cluster.enabled()).isFalse());
    }
}
