package com.mcit.controller;

import com.mcit.entity.BackupDB;
import com.mcit.entity.Law;
import com.mcit.entity.LawAttachment;
import com.mcit.entity.User;
import com.mcit.enums.Role;
import com.mcit.jwt.JwtUtilityClass;
import com.mcit.jwt.JwtUtilityClass.AccessClaims;
import com.mcit.repo.ActivityLogRepository;
import com.mcit.repo.ForgotPasswordRepository;
import com.mcit.repo.LawAttachmentRepository;
import com.mcit.repo.LawRepository;
import com.mcit.repo.UserRepository;
import com.mcit.security.*;
import com.mcit.service.*;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.mock.web.MockPart;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@org.springframework.test.context.TestPropertySource(properties = {
        "lawmis.api-limits.rules.catalog.ip=12",
        "lawmis.api-limits.rules.catalog.account=12",
        "lawmis.api-limits.rules.catalog.concurrent=4"
})
@WebMvcTest({BackupController.class, AccountController.class, UserController.class,
        LawController.class, PublicDocumentsController.class, ActivityLogController.class})
@Import({SecurityConfiguration.class, AuthAbuseGuard.class, SessionCookies.class,
        RestoreProgressService.class, FileStorageService.class})
class BackupControllerTest {
    private static final String ORIGIN = "https://localhost";
    private static final UUID ADMIN_SESSION = UUID.randomUUID();
    @TempDir static Path storage;
    @DynamicPropertySource
    static void storagePath(DynamicPropertyRegistry registry) {
        registry.add("file.storage.base-path", () -> storage.toString());
    }

    @Autowired MockMvc mvc;
    @Autowired PasswordEncoder passwords;
    @Autowired RestoreProgressService progress;
    @MockitoBean DbBackupService backups;
    @MockitoBean ActivityLogService log;
    @MockitoBean ActivityLogRepository activityLogRepository;
    @MockitoBean LogCleanupService logCleanup;
    @MockitoBean AuthSessions sessions;
    @MockitoBean JwtUtilityClass jwt;
    @MockitoBean UserRepository users;
    @MockitoBean MyUserDetailService userDetails;
    @MockitoBean ForgotPasswordRepository forgotPasswordRepository;
    @MockitoBean ForgotPasswordService forgotPasswordService;
    @MockitoBean JavaMailSender mail;
    @MockitoBean LawRepository laws;
    @MockitoBean LawAttachmentRepository attachments;
    @MockitoBean LawService lawService;
    @MockitoBean JdbcTemplate jdbc;

    @BeforeEach void sessions() {
        authenticate("admin", 1L, ADMIN_SESSION, Role.ROLE_ADMIN.name());
        authenticate("manager", 2L, UUID.randomUUID(), Role.ROLE_LAW_MANAGER.name());
        authenticate("unknown-role", 3L, UUID.randomUUID(), "ROLE_OTHER");
    }

    private void authenticate(String username, long userId, UUID sessionId, String role) {
        var claims = new AccessClaims(userId, sessionId);
        when(jwt.validateAccessToken(username)).thenReturn(claims);
        when(sessions.activePrincipal(claims)).thenReturn(new SessionPrincipal(userId, sessionId, username, role));
    }

    @Test void createRequiresAdminPostAndValidCsrf() throws Exception {
        var backup = new BackupDB();
        backup.setId(1L);
        backup.setBackupPath("backup.zip");
        when(backups.generateBackup()).thenReturn(backup);
        mvc.perform(get("/api/backup/create").cookie(cookie("admin")))
                .andExpect(status().isMethodNotAllowed());
        mvc.perform(post("/api/backup/create").servletPath("/api/backup/create").header("Origin", ORIGIN).cookie(cookie("admin")))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/backup/create").servletPath("/api/backup/create").header("Origin", "https://invalid.example")
                .header("X-LawMIS-Request", "1").cookie(cookie("admin"))).andExpect(status().isForbidden());
        mvc.perform(write(post("/api/backup/create"), "manager")).andExpect(status().isForbidden());
        verify(backups, never()).generateBackup();
        mvc.perform(write(post("/api/backup/create"), "admin"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.backupPath").value("backup.zip"));
        mvc.perform(get("/api/backup/all").cookie(cookie("admin"))).andExpect(status().isOk());
    }

    @Test void backupRoutesDenyUnauthorizedCallers() throws Exception {
        mvc.perform(get("/api/backup/all")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/backup/all").cookie(cookie("manager"))).andExpect(status().isForbidden());
        mvc.perform(get("/api/backup/download/backup.zip").cookie(cookie("manager")))
                .andExpect(status().isForbidden());
        mvc.perform(write(post("/api/backup/download-ticket/backup.zip"), "manager"))
                .andExpect(status().isForbidden());
        mvc.perform(write(post("/api/backup/download-by-ticket/example"), "manager"))
                .andExpect(status().isForbidden());
        mvc.perform(write(post("/api/backup/download-by-ticket/example"), null))
                .andExpect(status().isUnauthorized());
        mvc.perform(write(delete("/api/backup/delete/1"), "manager")).andExpect(status().isForbidden());
        mvc.perform(write(multipart("/api/backup/restore/backup.zip").part(password("example")), "manager"))
                .andExpect(status().isForbidden());
        mvc.perform(write(multipart("/api/backup/restore/upload").file(archive()).part(password("example")),
                "manager")).andExpect(status().isForbidden());
        mvc.perform(write(post("/api/backup/restore-progress"), "manager")).andExpect(status().isForbidden());
        verifyNoInteractions(backups);
    }

    @Test void restoreRequiresAdministratorPasswordForStoredAndUploadedBackups() throws Exception {
        User admin = user(1L, Role.ROLE_ADMIN);
        admin.setPassword(passwords.encode("restore-test"));
        when(users.findById(1L)).thenReturn(Optional.of(admin));
        when(backups.restoreDB("backup.zip")).thenReturn("Restored");
        when(backups.restoreUpload(any())).thenReturn("Uploaded");

        mvc.perform(write(multipart("/api/backup/restore/backup.zip"), "admin"))
                .andExpect(status().isForbidden());
        mvc.perform(write(multipart("/api/backup/restore/upload").file(archive()).part(password("wrong")), "admin"))
                .andExpect(status().isForbidden()).andExpect(content().string("Incorrect administrator password."));
        verifyNoInteractions(backups);
        mvc.perform(write(multipart("/api/backup/restore/backup.zip").part(password("restore-test")), "admin"))
                .andExpect(status().isOk()).andExpect(content().string("Restored"));
        mvc.perform(write(multipart("/api/backup/restore/upload").file(archive()).part(password("restore-test")), "admin"))
                .andExpect(status().isOk()).andExpect(content().string("Uploaded"));
    }

    @Test void downloadStreamsArchiveAndTicketOperationsUseTheSession() throws Exception {
        doAnswer(call -> {
            call.<HttpServletResponse>getArgument(0).getOutputStream().write(new byte[]{1, 2, 3});
            return null;
        }).when(backups).downloadSql(any(), eq("backup.zip"));
        mvc.perform(get("/api/backup/download/backup.zip").cookie(cookie("admin")))
                .andExpect(status().isOk()).andExpect(content().bytes(new byte[]{1, 2, 3}));

        when(backups.createDownloadTicket("backup.zip", ADMIN_SESSION)).thenReturn("ticket");
        mvc.perform(write(post("/api/backup/download-ticket/backup.zip"), "admin"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.ticket").value("ticket"));
        mvc.perform(get("/api/backup/download-by-ticket/ticket").cookie(cookie("admin")))
                .andExpect(status().isMethodNotAllowed());
        mvc.perform(write(post("/api/backup/download-by-ticket/ticket"), "admin"))
                .andExpect(status().isOk());
        verify(backups).downloadWithTicket(any(), eq("ticket"), eq(ADMIN_SESSION));
    }

    @Test void progressStreamUsesTheAuthenticatedSession() throws Exception {
        String id = progress.create(ADMIN_SESSION.toString());
        authenticate("other-session", 1L, UUID.randomUUID(), Role.ROLE_ADMIN.name());
        mvc.perform(get("/api/backup/restore-progress/" + id).cookie(cookie("other-session")))
                .andExpect(status().isNotFound());

        var stream = mvc.perform(get("/api/backup/restore-progress/" + id + "/stream").cookie(cookie("admin")))
                .andExpect(status().isOk()).andExpect(request().asyncStarted())
                .andExpect(header().string("X-Accel-Buffering", "no")).andReturn();
        assertTrue(stream.getResponse().getContentAsString().contains("WAITING"));
        when(sessions.activePrincipal(new AccessClaims(1L, ADMIN_SESSION))).thenReturn(null);
        progress.track(id, ADMIN_SESSION.toString(), () -> "Restored");
        stream.getAsyncResult(5000);
        mvc.perform(asyncDispatch(stream)).andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("COMPLETED")));
    }

    @Test void adminCanCreateEditAndDeactivateAccountsWithoutMassAssignment() throws Exception {
        when(users.save(any(User.class))).thenAnswer(call -> {
            User user = call.getArgument(0);
            if (user.getId() == null) user.setId(7L);
            assertNull(user.getIpAddress());
            return user;
        });
        var registration = new MockMultipartFile("user", "", "application/json", """
                {"id":100,"username":"NEW","email":"NEW@example.test","password":"creation-test",
                 "role":"ROLE_LAW_MANAGER","profileImage":"forged","ipAddress":"forged"}
                """.getBytes());
        mvc.perform(write(multipart("/api/auth/register").file(registration), "admin"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.id").value(7))
                .andExpect(jsonPath("$.username").value("new"))
                .andExpect(jsonPath("$.profileImage").value("profileImages/default.png"))
                .andExpect(jsonPath("$.password").doesNotExist());
        verify(users).save(argThat(user -> passwords.matches("creation-test", user.getPassword())));

        User target = user(2L, Role.ROLE_LAW_MANAGER);
        target.setPassword("preserved-hash");
        when(users.findByIdForUpdate(2L)).thenReturn(Optional.of(target));
        mvc.perform(write(patch("/api/users/2").contentType("application/json").content("""
                {"id":100,"firstname":"Edited","password":"forged","role":"ROLE_ADMIN","actor":"forged"}
                """), "admin"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.firstname").value("Edited"))
                .andExpect(jsonPath("$.role").value("ROLE_ADMIN")).andExpect(jsonPath("$.id").value(2))
                .andExpect(jsonPath("$.password").doesNotExist());
        assertEquals("preserved-hash", target.getPassword());
        verify(sessions).revokeUser(2L);

        mvc.perform(write(put("/api/auth/2/toggle-active").param("actor", "forged"), "admin"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.isActive").value(false));
        verify(sessions, times(2)).revokeUser(2L);
        verify(log).logActivity("User", 2L, "STATUS_CHANGE", "User deactivated", "admin");
    }

    @Test void managersCannotAdministerAccountsOrReadStaffRecords() throws Exception {
        mvc.perform(write(multipart("/api/auth/register"), "manager")).andExpect(status().isForbidden());
        mvc.perform(write(patch("/api/users/1").contentType("application/json").content("""
                {"role":"ROLE_ADMIN"}
                """), "manager")).andExpect(status().isForbidden());
        mvc.perform(write(patch("/api/users/2").contentType("application/json").content("""
                {"role":"ROLE_ADMIN"}
                """), "manager")).andExpect(status().isForbidden());
        mvc.perform(write(put("/api/auth/1/toggle-active"), "manager")).andExpect(status().isForbidden());
        mvc.perform(write(delete("/api/users/1"), "manager")).andExpect(status().isForbidden());
        mvc.perform(get("/api/users/1").cookie(cookie("manager"))).andExpect(status().isForbidden());
        mvc.perform(get("/api/users").cookie(cookie("manager"))).andExpect(status().isForbidden());
        mvc.perform(get("/api/activity-log/all").cookie(cookie("manager"))).andExpect(status().isForbidden());
        mvc.perform(get("/api/auth/profile/image/admin").cookie(cookie("manager")))
                .andExpect(status().isForbidden());
        verifyNoInteractions(users);
    }

    @Test void staffAttachmentsRequireMatchingLawAndPublicFilesRemainAvailable() throws Exception {
        var law = new Law();
        law.setId(10L);
        law.setPublic(true);
        var file = new LawAttachment();
        file.setId(5L);
        file.setLaw(law);
        file.setFileName("test.pdf");
        file.setFilePath("laws/test.pdf");
        Files.write(storage.resolve("laws/test.pdf"), new byte[]{1, 2});
        when(attachments.findByIdAndLawId(5L, 10L)).thenReturn(Optional.of(file));
        when(attachments.findById(5L)).thenReturn(Optional.of(file));
        when(attachments.findByLawId(10L)).thenReturn(List.of(file));
        when(laws.findById(10L)).thenReturn(Optional.of(law));

        for (String action : List.of("download_attachment", "view_attachment")) {
            mvc.perform(get("/api/laws/" + action + "/11").param("attachmentId", "5").cookie(cookie("manager")))
                    .andExpect(status().isNotFound());
            mvc.perform(get("/api/laws/" + action + "/10").param("attachmentId", "5").cookie(cookie("manager")))
                    .andExpect(status().isOk()).andExpect(content().bytes(new byte[]{1, 2}));
        }
        mvc.perform(get("/api/laws/download_attachment/10").param("attachmentId", "5"))
                .andExpect(status().isTemporaryRedirect());
        String url = "/api/laws/public/documents/10/file?attachmentId=5";
        mvc.perform(get(url)).andExpect(status().isOk()).andExpect(content().bytes(new byte[]{1, 2}));
        Files.write(storage.resolve("laws/replaced.pdf"), new byte[]{3, 4, 5});
        file.setFilePath("laws/replaced.pdf");
        mvc.perform(get(url)).andExpect(status().isOk()).andExpect(content().bytes(new byte[]{3, 4, 5}));
        mvc.perform(get(url).header("Range", "bytes=1-2"))
                .andExpect(status().isPartialContent()).andExpect(content().bytes(new byte[]{4, 5}));
    }

    @Test void lawManagersKeepPublishingDeletingAndSelfService() throws Exception {
        var law = new Law();
        law.setId(10L);
        when(lawService.findByIdEntity(10L)).thenReturn(law);
        User manager = user(2L, Role.ROLE_LAW_MANAGER);
        when(users.findById(2L)).thenReturn(Optional.of(manager));
        when(users.findByIdForUpdate(2L)).thenReturn(Optional.of(manager));
        when(users.save(manager)).thenReturn(manager);
        mvc.perform(write(patch("/api/laws/10/visibility").param("isPublic", "true"), "manager"))
                .andExpect(status().isOk());
        mvc.perform(write(delete("/api/laws/10"), "manager")).andExpect(status().isOk());
        mvc.perform(write(delete("/api/laws/10"), "unknown-role")).andExpect(status().isForbidden());
        mvc.perform(get("/api/auth/account").cookie(cookie("manager"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(2));
        var png = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(2, 2, 1), "png", png);
        var image = new MockMultipartFile("image", "profile.png", "image/png", png.toByteArray());
        mvc.perform(write(multipart(HttpMethod.PUT, "/api/auth/profile").file(image)
                .param("id", "1").param("role", "ROLE_ADMIN"), "manager"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.role").value("ROLE_LAW_MANAGER"));
        assertTrue(manager.getProfileImage().startsWith("profileImages/"));
        verify(users, never()).findByIdForUpdate(1L);
        verify(lawService).toggleVisibility(10L, true);
        mvc.perform(write(delete("/api/laws/attachments/5"), "unknown-role")).andExpect(status().isForbidden());
        verify(lawService, never()).removeAttachment(5L);
        verify(lawService).deleteById(10L);
    }

    @Test void credentialedCorsUsesOnlyTheCsrfOriginAndApprovedHeaders() throws Exception {
        String path = "/api/auth/account";
        mvc.perform(options(path).header("Origin", ORIGIN)
                .header("Access-Control-Request-Method", "GET")
                .header("Access-Control-Request-Headers", "X-LawMIS-Request"))
                .andExpect(status().isOk())
                .andExpect(header().string("Access-Control-Allow-Origin", ORIGIN))
                .andExpect(header().string("Access-Control-Allow-Credentials", "true"));
        for (String origin : List.of("http://localhost:3000", "http://103.132.98.195", "https://other.invalid")) {
            mvc.perform(get(path).header("Origin", origin).cookie(cookie("admin")))
                    .andExpect(status().isForbidden())
                    .andExpect(header().doesNotExist("Access-Control-Allow-Origin"));
        }
        mvc.perform(options(path).header("Origin", ORIGIN)
                .header("Access-Control-Request-Method", "GET")
                .header("Access-Control-Request-Headers", "X-Unknown"))
                .andExpect(status().isForbidden());
    }

    @Test void publicCatalogLimitRunsInsideSecurityChain() throws Exception {
        for (int i = 0; i < 13; i++) {
            var result = mvc.perform(get("/api/laws/public/documents/99999")
                    .with(r -> { r.setRemoteAddr("192.0.2.212"); return r; }));
            if (i < 12) result.andExpect(status().isNotFound());
            else result.andExpect(status().isTooManyRequests()).andExpect(header().exists("Retry-After"));
        }
    }

    @Test void recoveryRemainsSignedInOnly() throws Exception {
        for (String endpoint : List.of("forgot-password", "validate-otp-code", "reset-password")) {
            mvc.perform(post("/api/users/" + endpoint).header("Origin", ORIGIN).header("X-LawMIS-Request", "1")
                    .contentType("application/json").content("{}")).andExpect(status().isUnauthorized());
        }
        verifyNoInteractions(forgotPasswordService);
    }

    @Test void publicRequestValidation() throws Exception {
        mvc.perform(get("/api/laws/public").param("sort", "user.password,desc")
                .locale(java.util.Locale.forLanguageTag("ps")))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error").value(
                        org.hamcrest.Matchers.containsString("معلومات")));
        mvc.perform(get("/api/laws/public").param("size", "501")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/laws/public/documents/0")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/laws/reports/summary").cookie(cookie("manager"))
                .param("year", "1448").param("month", "13")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/laws/public/search/byTitle").param("title", "a".repeat(8193)))
                .andExpect(status().isBadRequest());
        String title = "پښتو، قانون دری O'Brien ' OR 1=1 --";
        mvc.perform(get("/api/laws/public/search/byTitle").param("title", title)).andExpect(status().isOk());
        verify(lawService).searchPublicByTitle(title, null, null);
        when(lawService.searchPublicByTitle(title, null, null))
                .thenThrow(new org.springframework.dao.DataIntegrityViolationException("SQL /private/path"));
        mvc.perform(get("/api/laws/public/search/byTitle").param("title", title)
                        .locale(java.util.Locale.forLanguageTag("fa")))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("اطلاعات")))
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("private"))));
    }

    private static User user(long id, Role role) {
        var user = new User();
        user.setId(id);
        user.setUsername(role == Role.ROLE_ADMIN ? "admin" : "manager");
        user.setRole(role);
        return user;
    }

    private static Cookie cookie(String name) {
        return new Cookie(SessionCookies.ACCESS, name);
    }

    private static MockHttpServletRequestBuilder write(MockHttpServletRequestBuilder request, String name) {
        request.header("Origin", ORIGIN).header("X-LawMIS-Request", "1").with(servletRequest -> {
            servletRequest.setServletPath(servletRequest.getRequestURI());
            return servletRequest;
        });
        return name == null ? request : request.cookie(cookie(name));
    }

    private static MockMultipartFile archive() {
        return new MockMultipartFile("backup", "backup.zip", "application/zip", new byte[]{1});
    }

    private static MockPart password(String value) {
        return new MockPart("password", value.getBytes());
    }
}
