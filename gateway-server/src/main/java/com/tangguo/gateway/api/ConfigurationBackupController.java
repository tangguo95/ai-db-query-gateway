package com.tangguo.gateway.api;

import com.tangguo.gateway.config.ConfigurationBackupService;
import com.tangguo.gateway.config.ConfigurationBackupService.Selection;
import com.tangguo.gateway.config.ConfigurationRestoreService;
import com.tangguo.gateway.datasource.BackupCipher;
import com.tangguo.gateway.security.ActorContext;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/configuration/backup")
public class ConfigurationBackupController {
    private final ConfigurationBackupService backups;
    private final ConfigurationRestoreService restore;
    private final ActorContext actor;

    public ConfigurationBackupController(ConfigurationBackupService backups, ConfigurationRestoreService restore,
            ActorContext actor) {
        this.backups = backups;
        this.restore = restore;
        this.actor = actor;
    }

    public record ExportRequest(
            @NotNull @Size(min = 12, max = 256) String password,
            boolean all,
            @Valid Selection selection) {}

    public record PreviewRequest(
            @NotNull @Size(min = 12, max = 256) String password,
            @NotBlank @Size(max = BackupCipher.MAX_BASE64_CHARS) String file) {}

    public record ImportRequest(
            @NotNull @Size(min = 12, max = 256) String password,
            @NotBlank @Size(max = BackupCipher.MAX_BASE64_CHARS) String file,
            boolean all,
            @Valid Selection selection,
            Boolean confirmCloudDataRisk) {}

    @PostMapping("/export")
    ResponseEntity<byte[]> exportFile(@Valid @RequestBody ExportRequest request) {
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_OCTET_STREAM)
                .header("Content-Disposition", "attachment; filename=gateway-config.gwbackup")
                .header("Cache-Control", "no-store")
                .body(backups.exportFile(actor.actor(), request.password(), request.all(), request.selection()));
    }

    @PostMapping("/preview")
    ResponseEntity<ConfigurationRestoreService.Preview> preview(@Valid @RequestBody PreviewRequest request) {
        return ResponseEntity.ok().header("Cache-Control", "no-store")
                .body(restore.preview(request.password(), request.file()));
    }

    @PostMapping("/import")
    ResponseEntity<ConfigurationRestoreService.ImportResult> importFile(@Valid @RequestBody ImportRequest request) {
        return ResponseEntity.ok().header("Cache-Control", "no-store")
                .body(restore.importFile(actor.actor(), request.password(), request.file(), request.all(),
                        request.selection(), Boolean.TRUE.equals(request.confirmCloudDataRisk())));
    }
}
