package com.tangguo.gateway.config;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.tangguo.gateway.api.ApiDtos.AdminProfileUpdateRequest;
import com.tangguo.gateway.api.ApiDtos.AdminProfileView;
import com.tangguo.gateway.api.GatewayException;
import com.tangguo.gateway.audit.AuditCommand;
import com.tangguo.gateway.audit.AuditService;
import com.tangguo.gateway.config.ConfigurationBackupService.DataSourceEntry;
import com.tangguo.gateway.config.ConfigurationBackupService.SecuritySettings;
import com.tangguo.gateway.config.ConfigurationBackupService.Selection;
import com.tangguo.gateway.config.ConfigurationBackupService.TokenEntry;
import com.tangguo.gateway.datasource.BackupCipher;
import com.tangguo.gateway.datasource.DataSourceBackupService;
import com.tangguo.gateway.datasource.DataSourceRepository;
import com.tangguo.gateway.datasource.DataSourceRecoveryPolicyService;
import com.tangguo.gateway.kubernetes.KubernetesDtos;
import com.tangguo.gateway.kubernetes.KubernetesService;
import com.tangguo.gateway.model.ActorType;
import com.tangguo.gateway.query.QueryApprovalPolicyService;
import com.tangguo.gateway.query.SqlAllowlistService;
import com.tangguo.gateway.security.AdminProfileService;
import com.tangguo.gateway.security.ApiTokenService;
import com.tangguo.gateway.server.ServerDtos;
import com.tangguo.gateway.server.ServerService;
import jakarta.validation.Validator;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

@Service
public class ConfigurationRestoreService {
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
    private final Validator validator;
    private final TransactionTemplate transaction;

    public ConfigurationRestoreService(DataSourceRepository dataSources, DataSourceBackupService dataSourceBackups,
            ServerService servers, KubernetesService clusters, ApiTokenService tokens, QueryApprovalPolicyService approval,
            DataSourceRecoveryPolicyService recovery, SqlAllowlistService sqlAllowlist, AdminProfileService profile,
            AuditService audit, ObjectMapper mapper, Validator validator, PlatformTransactionManager transactionManager) {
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
        this.validator = validator;
        this.transaction = new TransactionTemplate(transactionManager);
    }

    public record Resource(String id, String name) {}
    public record Preview(int version, List<Resource> dataSources, List<Resource> servers,
                          List<Resource> kubernetesClusters, List<Resource> tokens,
                          boolean securitySettings, boolean adminProfile) {}
    public record ImportItem(String type, String name, String status, String message, String token) {}
    public record ImportResult(List<ImportItem> items, String warning) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record Document(int version, List<DataSourceEntry> dataSources,
            List<ServerService.BackupConfiguration> servers, List<KubernetesService.BackupConfiguration> kubernetesClusters,
            List<TokenEntry> tokens, SecuritySettings securitySettings, AdminProfileView adminProfile) {
        Document {
            dataSources = dataSources == null ? List.of() : List.copyOf(dataSources);
            servers = servers == null ? List.of() : List.copyOf(servers);
            kubernetesClusters = kubernetesClusters == null ? List.of() : List.copyOf(kubernetesClusters);
            tokens = tokens == null ? List.of() : List.copyOf(tokens);
        }
    }

    public Preview preview(String password, String file) {
        return manifest(read(password, file));
    }

    public synchronized ImportResult importFile(String actor, String password, String file, boolean all,
            Selection selection, boolean confirmCloudDataRisk) {
        Document document = read(password, file);
        Document selected = select(document, all, selection);
        if (!selected.tokens().isEmpty() && !confirmCloudDataRisk) {
            throw bad("CLOUD_DATA_RISK_NOT_CONFIRMED", "请确认令牌查询结果可能发送给云端 AI");
        }
        record(actor, "CONFIGURATION_IMPORT_REQUESTED", "REQUESTED", Map.of("version", document.version(), "all", all));
        List<ImportItem> results = new ArrayList<>();
        for (var source : selected.dataSources()) {
            String name = source.configuration().source().name().trim();
            results.add(restore("DATASOURCE", name, () -> restoreDataSource(actor, source, name, document.version())));
        }
        for (var server : selected.servers()) {
            results.add(restore("SERVER", server.name(), () -> {
                validate(new ServerDtos.SaveRequest(server.name(), server.connection()));
                validate(new ServerDtos.NotesRequest(server.notes()));
                if (server.connection() == null) throw invalidFields();
                servers.restoreConfiguration(server);
                return imported("SERVER", server.name(), "已导入，连接复检通过后可使用");
            }));
        }
        for (var cluster : selected.kubernetesClusters()) {
            results.add(restore("KUBERNETES", cluster.name(), () -> {
                validate(new KubernetesDtos.SaveRequest(cluster.name(), cluster.kubeconfig(), cluster.context(),
                        cluster.namespaces(), cluster.allowContainerQuery()));
                clusters.restoreConfiguration(cluster);
                return imported("KUBERNETES", cluster.name(), "已导入，连接测试通过并保存后可使用");
            }));
        }
        for (var token : selected.tokens()) {
            results.add(restore("TOKEN", token.name(), () -> restoreToken(token)));
        }
        if (selected.securitySettings() != null) {
            results.add(restore("SECURITY", "安全设置", () -> {
                transaction.executeWithoutResult(status -> restoreSettings(selected.securitySettings()));
                return imported("SECURITY", "安全设置", "已恢复");
            }));
        }
        if (selected.adminProfile() != null) {
            results.add(restore("PROFILE", "管理员资料", () -> {
                var current = selected.adminProfile();
                if (current.displayName() == null) throw invalidFields();
                var request = new AdminProfileUpdateRequest(current.displayName(),
                        current.avatarDataUrl() == null ? "" : current.avatarDataUrl());
                validate(request);
                transaction.executeWithoutResult(status -> profile.update(actor, request));
                return imported("PROFILE", "管理员资料", "已恢复显示名称和头像");
            }));
        }
        long failures = results.stream().filter(item -> item.status().equals("FAILED")).count();
        String warning = null;
        try {
            record(actor, "CONFIGURATION_IMPORT_COMPLETED", failures == 0 ? "SUCCESS" : "FAILED",
                    Map.of("version", document.version(), "count", results.size(), "failed", failures));
        } catch (GatewayException exception) {
            // 配置已经写入，仍返回恢复结果和只能显示一次的新令牌。
            warning = "恢复结果已生成，完成事件未能写入审计，请检查本机审计状态";
        }
        return new ImportResult(List.copyOf(results), warning);
    }

    private Document read(String password, String file) {
        byte[] plain = null;
        try {
            plain = BackupCipher.decrypt(Base64.getDecoder().decode(file), password);
            var root = mapper.readTree(plain);
            Document document = switch (root.path("version").asInt()) {
                case 1 -> readLegacy(mapper.treeToValue(root, DataSourceBackupService.BackupDocument.class));
                case ConfigurationBackupService.DOCUMENT_VERSION -> mapper.treeToValue(root, Document.class);
                default -> throw new IllegalArgumentException();
            };
            Preview preview = manifest(document);
            if (preview.dataSources().isEmpty() && preview.servers().isEmpty() && preview.kubernetesClusters().isEmpty()
                    && preview.tokens().isEmpty() && !preview.securitySettings() && !preview.adminProfile()) {
                throw new IllegalArgumentException();
            }
            return document;
        } catch (Exception exception) {
            throw bad("INVALID_CONFIGURATION_BACKUP", "无法读取备份，请检查备份密码、文件格式和版本");
        } finally {
            if (plain != null) Arrays.fill(plain, (byte) 0);
        }
    }

    private Document readLegacy(DataSourceBackupService.BackupDocument legacy) {
        if (legacy.sources().size() > 1000) throw new IllegalArgumentException();
        List<DataSourceEntry> sources = new ArrayList<>();
        Set<String> names = new HashSet<>();
        for (var entry : legacy.sources()) {
            dataSourceBackups.validateEntry(entry);
            if (!names.add(entry.source().name().trim())) throw new IllegalArgumentException();
            sources.add(new DataSourceEntry("legacy-" + (sources.size() + 1), false, Set.of(), entry));
        }
        return new Document(1, sources, null, null, null, null, null);
    }

    private Preview manifest(Document document) {
        return new Preview(document.version(),
                resources(document.dataSources(), DataSourceEntry::id, source -> source.configuration().source().name().trim(), document.version() != 1),
                resources(document.servers(), ServerService.BackupConfiguration::id, ServerService.BackupConfiguration::name, true),
                resources(document.kubernetesClusters(), KubernetesService.BackupConfiguration::id, KubernetesService.BackupConfiguration::name, true),
                resources(document.tokens(), TokenEntry::id, TokenEntry::name, true),
                document.securitySettings() != null, document.adminProfile() != null);
    }

    private <T> List<Resource> resources(List<T> entries, Function<T, String> id, Function<T, String> name, boolean uuid) {
        Set<String> ids = new HashSet<>();
        return entries.stream().map(entry -> {
            String itemId = id.apply(entry);
            String itemName = name.apply(entry);
            if ((uuid && !validId(itemId)) || !ids.add(itemId) || itemName == null
                    || itemName.isBlank() || itemName.length() > 100) throw new IllegalArgumentException();
            return new Resource(itemId, itemName);
        }).toList();
    }

    private Document select(Document document, boolean all, Selection selection) {
        if (all && selection == null) return document;
        if (all || selection == null || selection.isEmpty()) {
            throw bad("INVALID_CONFIGURATION_SELECTION", "请选择全部资源或至少一项资源");
        }
        if ((selection.securitySettings() && document.securitySettings() == null)
                || (selection.adminProfile() && document.adminProfile() == null)) {
            throw bad("INVALID_CONFIGURATION_SELECTION", "备份不包含所选配置");
        }
        return new Document(document.version(),
                pick(document.dataSources(), selection.dataSourceIds(), DataSourceEntry::id),
                pick(document.servers(), selection.serverIds(), ServerService.BackupConfiguration::id),
                pick(document.kubernetesClusters(), selection.clusterIds(), KubernetesService.BackupConfiguration::id),
                pick(document.tokens(), selection.tokenIds(), TokenEntry::id),
                selection.securitySettings() ? document.securitySettings() : null,
                selection.adminProfile() ? document.adminProfile() : null);
    }

    private <T> List<T> pick(List<T> entries, Set<String> ids, Function<T, String> id) {
        List<T> selected = entries.stream().filter(entry -> ids.contains(id.apply(entry))).toList();
        if (selected.size() != ids.size()) throw bad("INVALID_CONFIGURATION_SELECTION", "备份不包含所选资源");
        return selected;
    }

    private ImportItem restoreDataSource(String actor, DataSourceEntry source, String name, int version) {
        String id = version == 1 ? UUID.randomUUID().toString() : restoredDataSourceId(source.id());
        String deletedId = dataSources.deletedIdByName(name);
        // 保留已删除数据源的历史与原有授权记录，恢复项使用新 ID，并避开保留的名称。
        String suffix = deletedId == null ? "" : "（恢复-" + deletedId.substring(0, 8) + "）";
        String restoredName = suffix.isEmpty() ? name : name.substring(0, Math.min(name.length(), 100 - suffix.length())) + suffix;
        if (dataSources.findAll().stream().anyMatch(existing -> existing.id().equals(id) || existing.name().equals(restoredName))) {
            return new ImportItem("DATASOURCE", name, "SKIPPED", "同名或同标识数据源已存在，已跳过", null);
        }
        dataSourceBackups.validateEntry(source.configuration());
        if (source.sqlFunctions() == null) throw invalidFields();
        dataSourceBackups.restoreEntry(actor, id, restoredName, source.configuration(),
                config -> transaction.executeWithoutResult(status -> {
                    dataSources.insert(config);
                    sqlAllowlist.saveFunctions(config.id(), List.copyOf(source.sqlFunctions()));
                }));
        return imported("DATASOURCE", name, name.equals(restoredName) ? "已导入，连接复检通过后可查询"
                : "已恢复为「" + restoredName + "」，连接复检通过后可查询");
    }

    private String restoredDataSourceId(String originalId) {
        String id = originalId;
        while (dataSources.isDeleted(id)) {
            id = UUID.nameUUIDFromBytes(("gateway.restore.datasource:" + id).getBytes(StandardCharsets.UTF_8)).toString();
        }
        return id;
    }

    private ImportItem restoreToken(TokenEntry token) {
        if (tokens.list().stream().anyMatch(existing -> existing.id().equals(token.id()))) {
            return new ImportItem("TOKEN", token.name(), "SKIPPED", "令牌已存在，已跳过", null);
        }
        if (token.expiresAt() == null || token.permissions() == null || !validIds(token.dataSourceIds())
                || !validIds(token.serverIds()) || !validIds(token.clusterIds())) throw invalidFields();
        Set<String> permissions = new HashSet<>(token.permissions());
        permissions.remove("metadata:read");
        permissions.remove("query:execute");
        Set<String> scoped = new HashSet<>();
        token.serverIds().forEach(id -> scoped.add("server:execute:" + id));
        token.clusterIds().forEach(id -> scoped.add("kubernetes:read:" + id));
        if (!permissions.equals(scoped)) throw invalidFields();

        var created = transaction.execute(status -> {
            var sourceIds = token.dataSourceIds().stream().map(this::restoredDataSourceId).toList();
            if (!dataSources.findAll().stream().map(source -> source.id()).toList().containsAll(sourceIds)
                    || !servers.list().stream().map(server -> server.id()).toList().containsAll(token.serverIds())
                    || !clusters.list().stream().map(cluster -> cluster.id()).toList().containsAll(token.clusterIds())) {
                throw bad("TOKEN_RESTORE_SCOPE_MISSING", "令牌依赖的资源未恢复，请先导入相关资源再试");
            }
            return tokens.restore(token.id(), token.name(), sourceIds, token.serverIds(), token.clusterIds(),
                    token.permissions(), token.expiresAt());
        });
        return token.expiresAt().isAfter(Instant.now())
                ? new ImportItem("TOKEN", token.name(), "IMPORTED", "已重新签发，请复制并更新使用此令牌的客户端", created.token())
                : imported("TOKEN", token.name(), "已恢复，原有效期已届满");
    }

    private void restoreSettings(SecuritySettings settings) {
        if (settings.sqlHints() == null || settings.approvalRequired() == null
                || settings.autoRetryConnectionChecks() == null) throw invalidFields();
        for (var entry : settings.sqlHints().entrySet()) {
            sqlAllowlist.saveHints(entry.getKey(), List.copyOf(entry.getValue()));
        }
        approval.setApprovalRequired(settings.approvalRequired());
        recovery.setAutoRetryConnectionChecks(settings.autoRetryConnectionChecks());
    }

    private ImportItem restore(String type, String name, Supplier<ImportItem> action) {
        try {
            return action.get();
        } catch (DuplicateKeyException exception) {
            return new ImportItem(type, name, "SKIPPED", "同名或同标识资源已存在，已跳过", null);
        } catch (GatewayException exception) {
            boolean exists = Set.of("DATASOURCE_NAME_EXISTS", "SERVER_ALREADY_EXISTS", "KUBERNETES_ALREADY_EXISTS")
                    .contains(exception.code());
            return new ImportItem(type, name, exists ? "SKIPPED" : "FAILED", exception.getMessage(), null);
        } catch (IllegalArgumentException exception) {
            return new ImportItem(type, name, "FAILED", "备份配置字段无效", null);
        } catch (RuntimeException exception) {
            return new ImportItem(type, name, "FAILED", "恢复未完成，请检查备份配置和本机存储状态", null);
        }
    }

    private ImportItem imported(String type, String name, String message) {
        return new ImportItem(type, name, "IMPORTED", message, null);
    }

    private boolean validIds(List<String> ids) {
        return ids != null && ids.stream().allMatch(this::validId);
    }

    private boolean validId(String id) {
        return id != null && id.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    }

    private void validate(Object value) {
        if (!validator.validate(value).isEmpty()) throw invalidFields();
    }

    private GatewayException invalidFields() {
        return bad("INVALID_CONFIGURATION_FIELDS", "备份配置字段无效");
    }

    private GatewayException bad(String code, String message) {
        return new GatewayException(HttpStatus.BAD_REQUEST, code, message);
    }

    private void record(String actor, String event, String status, Map<String, Object> details) {
        audit.record(AuditCommand.simple(actor, ActorType.ADMIN, event, status, details));
    }
}
