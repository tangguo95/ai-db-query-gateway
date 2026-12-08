package com.tangguo.gateway.config;

import com.tangguo.gateway.api.ApiDtos.AdminProfileView;
import com.tangguo.gateway.api.GatewayException;
import com.tangguo.gateway.audit.AuditCommand;
import com.tangguo.gateway.audit.AuditService;
import com.tangguo.gateway.datasource.BackupCipher;
import com.tangguo.gateway.datasource.DataSourceBackupService;
import com.tangguo.gateway.datasource.DataSourceConfig;
import com.tangguo.gateway.datasource.DataSourceRecoveryPolicyService;
import com.tangguo.gateway.datasource.DataSourceRepository;
import com.tangguo.gateway.kubernetes.KubernetesDtos.ClusterView;
import com.tangguo.gateway.kubernetes.KubernetesService;
import com.tangguo.gateway.model.ActorType;
import com.tangguo.gateway.model.DatabaseType;
import com.tangguo.gateway.query.QueryApprovalPolicyService;
import com.tangguo.gateway.query.SqlAllowlistService;
import com.tangguo.gateway.security.AdminProfileService;
import com.tangguo.gateway.security.ApiTokenService;
import com.tangguo.gateway.server.ServerDtos.ServerView;
import com.tangguo.gateway.server.ServerService;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

@Service
public class ConfigurationBackupService {
    public static final int DOCUMENT_VERSION = 2;

    private final DataSourceRepository dataSources;
    private final DataSourceBackupService dataSourceBackups;
    private final ServerService servers;
    private final KubernetesService clusters;
    private final ApiTokenService tokens;
    private final QueryApprovalPolicyService approval;
    private final DataSourceRecoveryPolicyService recovery;
    private final SqlAllowlistService sqlAllowlist;
    private final AdminProfileService profile;
    private final AuditService audit;
    private final ObjectMapper mapper;

    public ConfigurationBackupService(DataSourceRepository dataSources, DataSourceBackupService dataSourceBackups,
            ServerService servers, KubernetesService clusters, ApiTokenService tokens,
            QueryApprovalPolicyService approval, DataSourceRecoveryPolicyService recovery, SqlAllowlistService sqlAllowlist,
            AdminProfileService profile, AuditService audit, ObjectMapper mapper) {
        this.dataSources = dataSources;
        this.dataSourceBackups = dataSourceBackups;
        this.servers = servers;
        this.clusters = clusters;
        this.tokens = tokens;
        this.approval = approval;
        this.recovery = recovery;
        this.sqlAllowlist = sqlAllowlist;
        this.profile = profile;
        this.audit = audit;
        this.mapper = mapper;
    }

    public record Selection(
            @NotNull Set<@NotBlank @Size(max = 128) String> dataSourceIds,
            @NotNull Set<@NotBlank @Size(max = 128) String> serverIds,
            @NotNull Set<@NotBlank @Size(max = 128) String> clusterIds,
            @NotNull Set<@NotBlank @Size(max = 128) String> tokenIds,
            boolean securitySettings,
            boolean adminProfile) {
        boolean isEmpty() {
            return dataSourceIds.isEmpty() && serverIds.isEmpty() && clusterIds.isEmpty() && tokenIds.isEmpty()
                    && !securitySettings && !adminProfile;
        }
    }

    record DataSourceEntry(String id, boolean enabled, Set<String> sqlFunctions,
                                   DataSourceBackupService.BackupEntry configuration) {}
    record TokenEntry(String id, String name, List<String> dataSourceIds, List<String> serverIds,
                              List<String> clusterIds, List<String> permissions, Instant expiresAt) {}
    record SecuritySettings(Boolean approvalRequired, Boolean autoRetryConnectionChecks,
                                    Map<DatabaseType, Set<String>> sqlHints) {}

    public synchronized byte[] exportFile(String actor, String password, boolean all, Selection selection) {
        if (all ? selection != null : selection == null || selection.isEmpty()) {
            throw new GatewayException(HttpStatus.BAD_REQUEST, "INVALID_CONFIGURATION_SELECTION",
                    "请选择全部配置或至少一项资源");
        }
        record(actor, "CONFIGURATION_BACKUP_REQUESTED", "REQUESTED", Map.of("all", all));
        byte[] plain = null;
        byte[] file;
        try {
            Map<String, Object> document = new LinkedHashMap<>();
            document.put("version", DOCUMENT_VERSION);
            document.put("exportedAt", Instant.now());
            collect(document, "dataSources", all ? null : selection.dataSourceIds(),
                    dataSources::findAll, DataSourceConfig::id, this::dataSource);
            collect(document, "servers", all ? null : selection.serverIds(),
                    servers::list, ServerView::id, server -> servers.backupConfiguration(server.id()));
            collect(document, "kubernetesClusters", all ? null : selection.clusterIds(),
                    clusters::list, ClusterView::id, cluster -> clusters.backupConfiguration(cluster.id()));
            collect(document, "tokens", all ? null : selection.tokenIds(), tokens::list, token -> token.id(),
                    token -> new TokenEntry(token.id(), token.name(), token.dataSourceIds(), token.serverIds(),
                            token.clusterIds(), token.permissions(), token.expiresAt()));
            if (all || selection.securitySettings()) {
                var hints = new EnumMap<DatabaseType, Set<String>>(DatabaseType.class);
                for (var type : DatabaseType.values()) hints.put(type, sqlAllowlist.hints(type));
                document.put("securitySettings", new SecuritySettings(approval.approvalRequired(),
                        recovery.autoRetryConnectionChecks(), hints));
            }
            if (all || selection.adminProfile()) {
                AdminProfileView adminProfile = profile.profile(actor);
                document.put("adminProfile", adminProfile);
            }
            plain = mapper.writeValueAsBytes(document);
            if (plain.length > BackupCipher.MAX_BYTES - BackupCipher.OVERHEAD_BYTES) {
                throw new GatewayException(HttpStatus.PAYLOAD_TOO_LARGE, "CONFIGURATION_BACKUP_TOO_LARGE",
                        "备份超过 12 MiB，请缩小导出范围后分批导出");
            }
            file = BackupCipher.encrypt(plain, password);
        } catch (GatewayException exception) {
            record(actor, "CONFIGURATION_BACKUP_FAILED", "FAILED", Map.of("errorCode", exception.code()));
            throw exception;
        } catch (Exception exception) {
            record(actor, "CONFIGURATION_BACKUP_FAILED", "FAILED", Map.of());
            throw new GatewayException(HttpStatus.INTERNAL_SERVER_ERROR, "CONFIGURATION_BACKUP_FAILED",
                    "配置导出失败，请检查本机凭据存储后重试");
        } finally {
            if (plain != null) Arrays.fill(plain, (byte) 0);
        }
        record(actor, "CONFIGURATION_BACKUP_EXPORTED", "SUCCESS", Map.of("all", all));
        return file;
    }

    private DataSourceEntry dataSource(DataSourceConfig source) {
        return new DataSourceEntry(source.id(), source.enabled(), sqlAllowlist.functions(source.id()),
                dataSourceBackups.backupEntry(source));
    }

    private <T> void collect(Map<String, Object> document, String key, Set<String> ids,
            Supplier<List<T>> list, Function<T, String> id, Function<T, ?> export) {
        if (ids != null && ids.isEmpty()) return;
        List<T> available = list.get();
        if (ids != null) {
            available = available.stream().filter(resource -> ids.contains(id.apply(resource))).toList();
            if (available.size() != ids.size()) {
                throw new GatewayException(HttpStatus.CONFLICT, "CONFIGURATION_SELECTION_CHANGED",
                        "部分所选资源已删除，请重新打开导出窗口后选择");
            }
        }
        document.put(key, available.stream().map(export).toList());
    }

    private void record(String actor, String event, String status, Map<String, Object> details) {
        audit.record(AuditCommand.simple(actor, ActorType.ADMIN, event, status, details));
    }
}
