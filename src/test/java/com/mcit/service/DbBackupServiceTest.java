package com.mcit.service;

import com.mcit.repo.DbBackupRepository;
import com.mcit.entity.BackupDB;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;
import java.nio.file.*;
import java.io.*;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class DbBackupServiceTest {
    @TempDir Path root;
    DbBackupRepository repository = mock(DbBackupRepository.class);
    BackupProcessRunner runner = mock(BackupProcessRunner.class);
    DbBackupService service;
    FileStorageService storage;

    @BeforeEach void setup() throws Exception {
        storage = mock(FileStorageService.class);
        Path laws = Files.createDirectories(root.resolve("attachments/laws"));
        when(storage.getLawAttachmentPath()).thenReturn(laws);
        service = new DbBackupService(repository, mock(CurrentUserInfoService.class), storage, runner);
        ReflectionTestUtils.setField(service, "backupPath", root.resolve("backups").toString());
        ReflectionTestUtils.setField(service, "datasourceUrl", "jdbc:postgresql://db.example:5433/lawDB");
        ReflectionTestUtils.setField(service, "username", "postgres");
        ReflectionTestUtils.setField(service, "pgdump", "pg_dump");
        ReflectionTestUtils.setField(service, "pgrestore", "pg_restore");
        when(repository.save(any(BackupDB.class))).thenAnswer(i -> i.getArgument(0));
    }

    @Test void downloadTicketCanOnlyBeRedeemedOnceByItsIssuingSession() throws Exception {
        Path backup = Files.createDirectories(root.resolve("backups")).resolve("existing.zip");
        Files.writeString(backup, "archive");
        var session = java.util.UUID.randomUUID();
        String ticket = service.createDownloadTicket("existing.zip", session);

        var other = new org.springframework.mock.web.MockHttpServletResponse();
        service.downloadWithTicket(other, ticket, java.util.UUID.randomUUID());
        assertEquals(404, other.getStatus());

        var owner = new org.springframework.mock.web.MockHttpServletResponse();
        service.downloadWithTicket(owner, ticket, session);
        assertEquals("archive", owner.getContentAsString());

        var replay = new org.springframework.mock.web.MockHttpServletResponse();
        service.downloadWithTicket(replay, ticket, session);
        assertEquals(404, replay.getStatus());
    }

    @Test void backupUsesConfiguredConnectionAndWorksWithoutLogin() throws Exception {
        doAnswer(i -> {
            List<String> command = i.getArgument(0);
            assertTrue(command.contains("db.example"));
            assertTrue(command.contains("5433"));
            Files.writeString(Path.of(command.get(command.indexOf("-f") + 1)), "PGDMP");
            return null;
        }).when(runner).run(anyList());
        BackupDB backup = service.generateBackup();
        assertNull(backup.getCreatername());
        assertTrue(Files.exists(root.resolve("backups").resolve(backup.getBackupPath())));
    }

    @Test void failedBackupDoesNotSaveRecord() throws Exception {
        doThrow(new IOException("failed")).when(runner).run(anyList());
        assertThrows(IOException.class, () -> service.generateBackup());
        verify(repository, never()).save(any());
        verify(repository, never()).findAll();
        verify(repository, never()).delete(any());
        try (var files = Files.list(root.resolve("backups"))) { assertEquals(0, files.count()); }
    }

    @Test void successfulBackupDeletesOlderArchivesAndKeepsTheNewestThree() throws Exception {
        fakePostgresTools();
        Path archives = Files.createDirectories(root.resolve("backups"));
        List<BackupDB> existing = new ArrayList<>();
        LocalDateTime timestamp = LocalDateTime.of(2025, 1, 1, 12, 0);
        for (long id : List.of(3L, 1L, 4L, 2L)) {
            BackupDB backup = new BackupDB();
            backup.setId(id);
            backup.setCreated_at(timestamp);
            backup.setBackupPath("backup-" + id + ".zip");
            Files.writeString(archives.resolve(backup.getBackupPath()), "archive");
            existing.add(backup);
        }
        when(repository.save(any(BackupDB.class))).thenAnswer(invocation -> {
            BackupDB backup = invocation.getArgument(0);
            backup.setId(5L);
            existing.add(backup);
            return backup;
        });
        when(repository.findAll()).thenReturn(existing);

        BackupDB newest = service.generateBackup();

        var calls = inOrder(repository);
        calls.verify(repository).save(newest);
        calls.verify(repository).findAll();
        calls.verify(repository).delete(existing.get(1));
        calls.verify(repository).delete(existing.get(3));
        calls.verifyNoMoreInteractions();
        try (var files = Files.list(archives)) {
            assertEquals(List.of("backup-3.zip", "backup-4.zip", newest.getBackupPath()),
                    files.map(path -> path.getFileName().toString()).sorted().toList());
        }
    }

    @Test void invalidUploadNeverRunsRestore() {
        assertThrows(IllegalArgumentException.class, () -> service.restoreUpload(
                new MockMultipartFile("database", "test.sql", "text/plain", "SELECT 1".getBytes()), null));
        verifyNoInteractions(runner);
    }

    @Test void localRestoreIsAtomicAndTemporaryFileIsDeleted() throws Exception {
        var commands = org.mockito.ArgumentCaptor.forClass(List.class);
        ByteArrayOutputStream zipData = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(zipData)) {
            ZipEntry entry = new ZipEntry("laws/test.pdf");
            entry.setComment("9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08");
            zip.putNextEntry(entry); zip.write("test".getBytes()); zip.closeEntry();
        }
        assertThrows(IllegalArgumentException.class, () -> service.restoreUpload(
                new MockMultipartFile("database", "PGDMPexample".getBytes()),
                new MockMultipartFile("attachments", zipData.toByteArray())));
    }

    @Test void zipTraversalRejectedBeforeDatabaseChanges() throws Exception {
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(data)) {
            zip.putNextEntry(new ZipEntry("../outside.txt"));
            zip.write(1); zip.closeEntry();
        }
        assertThrows(IllegalArgumentException.class, () -> service.restoreUpload(
                new MockMultipartFile("database", "PGDMPexample".getBytes()),
                new MockMultipartFile("attachments", data.toByteArray())));
        verifyNoInteractions(runner);
    }

    @Test void rejectsPathsOutsideBackupDirectory() {
        assertThrows(IllegalArgumentException.class, () -> service.restoreDB("../other.sql"));
        verifyNoInteractions(runner);
    }

    private void fakePostgresTools() throws Exception {
        doAnswer(invocation -> {
            List<String> command = invocation.getArgument(0);
            if (command.contains("-f")) Files.writeString(Path.of(command.get(command.indexOf("-f") + 1)), "PGDMP-test");
            return null;
        }).when(runner).run(anyList());
    }

    private MockMultipartFile packageUpload(boolean omitPdf, boolean corruptPdf, boolean corruptDatabase) throws Exception {
        fakePostgresTools();
        Files.writeString(root.resolve("attachments/laws/present.pdf"), "present");
        Files.writeString(root.resolve("attachments/laws/missing.pdf"), "missing");
        BackupDB original = service.generateBackup();
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        try (ZipInputStream input = new ZipInputStream(Files.newInputStream(root.resolve("backups").resolve(original.getBackupPath())));
             ZipOutputStream output = new ZipOutputStream(data)) {
            ZipEntry entry;
            while ((entry = input.getNextEntry()) != null) {
                byte[] content = input.readAllBytes();
                if (omitPdf && entry.getName().equals("attachments/laws/missing.pdf")) continue;
                if (corruptPdf && entry.getName().equals("attachments/laws/missing.pdf")) content = "corrupt".getBytes();
                if (corruptDatabase && entry.getName().equals("database/lawmis.dump")) content = "bad-dump".getBytes();
                if (entry.getName().equals("manifest.json")) {
                    // Match the pre-existing v2 format, without any newly added optional fields.
                    var json = new com.fasterxml.jackson.databind.ObjectMapper();
                    var manifest = (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(content);
                    manifest.remove("missingReferencedAttachments");
                    content = json.writeValueAsBytes(manifest);
                }
                output.putNextEntry(new ZipEntry(entry.getName()));
                output.write(content);output.closeEntry();
            }
        }
        return new MockMultipartFile("backup", "old-v2.zip", "application/zip", data.toByteArray());
    }

    @Test void uploadedNameNeverSelectsToolOrOptions() throws Exception {
        var archive = packageUpload(false, false, false);
        String name = "--dbname=other; echo injected.zip";
        service.restoreUpload(new MockMultipartFile("backup", name, "application/zip", archive.getBytes()));
        verify(runner, atLeastOnce()).run(argThat(args -> args.contains("--single-transaction")));
        verify(runner, never()).run(argThat(args -> !List.of("pg_dump", "pg_restore").contains(args.get(0))
                || args.stream().anyMatch(arg -> arg.contains("other") || arg.contains("injected"))));
    }

    @Test void oldV2BackupWithMissingPdfRestoresAvailableFilesAndReportsWarning() throws Exception {
        var upload = packageUpload(true, false, false);
        String result = service.restoreUpload(upload);
        assertTrue(result.contains("Restore completed with warnings"));
        assertTrue(result.contains("laws/missing.pdf"));
        assertEquals("present", Files.readString(root.resolve("attachments/laws/present.pdf")));
        assertFalse(Files.exists(root.resolve("attachments/laws/missing.pdf")));
        verify(runner, times(1)).run(argThat(command -> command.contains("--single-transaction")));
    }

    @Test void missingDatabaseReferenceDoesNotBlockSafetyBackupOrRestore() throws Exception {
        var upload = packageUpload(false, false, false);
        when(storage.findMissingLawAttachmentFiles(any(Path.class), anyLong())).thenReturn(List.of("laws/already-missing.pdf"));
        String result = service.restoreUpload(upload);
        assertTrue(result.contains("laws/already-missing.pdf"));
        assertTrue(Files.isRegularFile(root.resolve("attachments/laws/present.pdf")));
    }

    @Test void corruptPdfStillStopsBeforeDatabaseRestore() throws Exception {
        var upload = packageUpload(false, true, false);
        assertThrows(IOException.class, () -> service.restoreUpload(upload));
        verify(runner, never()).run(argThat(command -> command.contains("--single-transaction")));
        assertEquals("missing", Files.readString(root.resolve("attachments/laws/missing.pdf")));
    }

    @Test void corruptDatabaseStillStopsBeforeDatabaseRestore() throws Exception {
        var upload = packageUpload(false, false, true);
        assertThrows(IOException.class, () -> service.restoreUpload(upload));
        verify(runner, never()).run(argThat(command -> command.contains("--single-transaction")));
    }

    @Test void archiveWithAuthSchemaIsRejectedBeforeRestoreOrRollback() throws Exception {
        var upload = packageUpload(false, false, false);
        doAnswer(invocation -> {
            List<String> command = invocation.getArgument(0);
            if (command.contains("--list")) {
                Path catalog = Path.of(command.get(command.indexOf("--file") + 1));
                Files.writeString(catalog, "6; 2615 16392 SCHEMA - lawmis_auth lawmis_test\n");
            }
            return null;
        }).when(runner).run(anyList());
        var error = assertThrows(IOException.class, () -> service.restoreUpload(upload));
        assertTrue(error.getMessage().contains("authentication schema"));
        verify(runner, never()).run(argThat(command -> command.contains("--single-transaction")));
    }

    @Test void databaseFailureRestoresSafetyPackage() throws Exception {
        var upload = packageUpload(true, false, false);
        java.util.concurrent.atomic.AtomicInteger restores = new java.util.concurrent.atomic.AtomicInteger();
        doAnswer(invocation -> {
            List<String> command = invocation.getArgument(0);
            if(command.contains("-f")) Files.writeString(Path.of(command.get(command.indexOf("-f") + 1)), "PGDMP-test");
            if(command.contains("--single-transaction") && restores.incrementAndGet() == 1) throw new IOException("Restore failure");
            return null;
        }).when(runner).run(anyList());
        assertThrows(IOException.class, () -> service.restoreUpload(upload));
        assertEquals(2, restores.get());
        assertEquals("missing", Files.readString(root.resolve("attachments/laws/missing.pdf")));
    }
}
