package com.mcit.controller;

import jakarta.validation.constraints.*;

import com.mcit.dto.BackupDTO;
import com.mcit.entity.User;
import com.mcit.enums.Role;
import com.mcit.jwt.JwtUtilityClass.AccessClaims;
import com.mcit.repo.UserRepository;
import com.mcit.security.AuthAbuseGuard;
import com.mcit.security.AuthSessions;
import com.mcit.security.SessionPrincipal;
import com.mcit.service.ActivityLogService;
import com.mcit.service.DbBackupService;
import com.mcit.service.RestoreProgressService;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.Part;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@RequestMapping("/api/backup")
public class BackupController {
    private final DbBackupService backupService;
    private final ActivityLogService activityLogService;
    private final RestoreProgressService restoreProgress;
    private final UserRepository users;
    private final AuthSessions sessions;
    private final AuthAbuseGuard abuseGuard;
    private final PasswordEncoder passwords;

    public BackupController(DbBackupService backupService, ActivityLogService activityLogService,
            RestoreProgressService restoreProgress, UserRepository users, AuthSessions sessions,
            AuthAbuseGuard abuseGuard, PasswordEncoder passwords) {
        this.backupService = backupService;
        this.activityLogService = activityLogService;
        this.restoreProgress = restoreProgress;
        this.users = users;
        this.sessions = sessions;
        this.abuseGuard = abuseGuard;
        this.passwords = passwords;
    }

    @GetMapping("/all")
    public List<BackupDTO> allBackups() {
        return backupService.getAllBackup();
    }

    @PostMapping("/create")
    public Map<String, Object> createBackup(@AuthenticationPrincipal SessionPrincipal caller,
            @RequestParam(required = false) String progressId)
            throws IOException, InterruptedException {
        var backup = progressId == null ? backupService.generateBackup()
                : restoreProgress.track(progressId, caller.sessionId().toString(), backupService::generateBackup);
        activityLogService.logActivity("BackupDB", null, "CREATE_BACKUP",
                "Database backup generated successfully", caller.getUsername());
        return Map.of("id", backup.getId(), "backupPath", backup.getBackupPath());
    }

    @GetMapping("/download/{fileName:.+}")
    public void download(HttpServletResponse response, @PathVariable String fileName,
            @AuthenticationPrincipal SessionPrincipal caller) throws IOException {
        backupService.downloadSql(response, fileName);
        if (response.getStatus() == HttpServletResponse.SC_OK) {
            activityLogService.logActivity("BackupDB", null, "DOWNLOAD_BACKUP",
                    "Downloaded backup file: " + fileName, caller.getUsername());
        }
    }

    @PostMapping(value = "/restore/{fileName:.+}", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<String> restoreStored(@PathVariable String fileName,
            @RequestParam(required = false) String progressId,
            @RequestPart(value = "password", required = false) Part password,
            @AuthenticationPrincipal SessionPrincipal caller) throws IOException, InterruptedException {
        return restore(caller, password, progressId, "Restored backup file: " + fileName,
                () -> backupService.restoreDB(fileName));
    }

    @PostMapping(value = "/restore/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<String> restoreUpload(@RequestParam("backup") MultipartFile backup,
            @RequestParam(required = false) String progressId,
            @RequestPart(value = "password", required = false) Part password,
            @AuthenticationPrincipal SessionPrincipal caller) throws IOException, InterruptedException {
        return restore(caller, password, progressId, "Restored uploaded database backup",
                () -> backupService.restoreUpload(backup));
    }

    private ResponseEntity<String> restore(SessionPrincipal caller, Part password, String progressId,
            String auditMessage, RestoreProgressService.RestoreOperation operation)
            throws IOException, InterruptedException {
        SessionPrincipal active = sessions.activePrincipal(new AccessClaims(caller.userId(), caller.sessionId()));
        if (active == null || active.getAuthorities().stream()
                .noneMatch(authority -> Role.ROLE_ADMIN.name().equals(authority.getAuthority()))) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body("Restore requires an active administrator session.");
        }
        ResponseEntity<String> rejection = verifyRestorePassword(active, password);
        if (rejection != null) return rejection;

        String result = progressId == null ? operation.run()
                : restoreProgress.track(progressId, active.sessionId().toString(), operation);
        activityLogService.logActivity("BackupDB", null, "RESTORE_BACKUP", auditMessage, active.getUsername());
        return ResponseEntity.ok(result);
    }

    @PostMapping(value = "/verify-restore-password", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<String> verifyRestorePasswordRequest(
            @AuthenticationPrincipal SessionPrincipal caller,
            @RequestPart(value = "password", required = false) Part password) throws IOException {
        if (caller == null || caller.getAuthorities().stream()
                .noneMatch(authority -> Role.ROLE_ADMIN.name().equals(authority.getAuthority()))) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body("Restore requires an active administrator session.");
        }
        ResponseEntity<String> rejection = verifyRestorePassword(caller, password);
        return rejection == null ? ResponseEntity.noContent().build() : rejection;
    }

    private ResponseEntity<String> verifyRestorePassword(SessionPrincipal active, Part password) throws IOException {
        if (password == null || password.getSize() == 0 || password.getSize() > 1024) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body("Enter your current password to restore a backup.");
        }

        String currentPassword;
        try (var input = password.getInputStream()) {
            currentPassword = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
        try (var attempt = abuseGuard.beginLogin(Long.toString(active.userId()))) {
            User user = users.findById(active.userId()).orElse(null);
            if (user == null || !Boolean.TRUE.equals(user.getIsActive()) || user.getRole() != Role.ROLE_ADMIN
                    || !passwords.matches(currentPassword, user.getPassword())) {
                attempt.failed();
                return ResponseEntity.status(HttpStatus.FORBIDDEN).body("Incorrect administrator password.");
            }
            attempt.succeeded();
        }

        return null;
    }

    @PostMapping("/download-ticket/{fileName:.+}")
    public Map<String, String> createDownloadTicket(@PathVariable String fileName,
            @AuthenticationPrincipal SessionPrincipal caller) {
        return Map.of("ticket", backupService.createDownloadTicket(fileName, caller.sessionId()));
    }

    @PostMapping("/download-by-ticket/{ticket}")
    public void downloadByTicket(HttpServletResponse response, @PathVariable String ticket,
            @AuthenticationPrincipal SessionPrincipal caller) throws IOException {
        backupService.downloadWithTicket(response, ticket, caller.sessionId());
    }

    @PostMapping("/restore-progress")
    public Map<String, String> createRestoreProgress(@AuthenticationPrincipal SessionPrincipal caller) {
        return Map.of("id", restoreProgress.create(caller.sessionId().toString()));
    }

    @GetMapping("/restore-progress/{id}")
    public RestoreProgressService.Snapshot restoreProgress(@PathVariable String id,
            @AuthenticationPrincipal SessionPrincipal caller) {
        return restoreProgress.get(id, caller.sessionId().toString());
    }

    @GetMapping(value = "/restore-progress/{id}/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamRestoreProgress(@PathVariable String id, HttpServletResponse response,
            @AuthenticationPrincipal SessionPrincipal caller) throws IOException {
        response.setHeader("X-Accel-Buffering", "no");
        response.setHeader("Cache-Control", "no-cache, no-transform");
        return restoreProgress.stream(id, caller.sessionId().toString());
    }

    @DeleteMapping("/delete/{id}")
    public String deleteBackup(@PathVariable @Positive Long id, @AuthenticationPrincipal SessionPrincipal caller) {
        String result = backupService.deleteBackup(id);
        activityLogService.logActivity("BackupDB", id, "DELETE_BACKUP",
                "Deleted backup with ID: " + id, caller.getUsername());
        return result;
    }
}
