package com.mcit.service;
import com.mcit.entity.LawAttachment;
import com.mcit.exception.FileStorageException;
import com.mcit.repo.LawAttachmentRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class FileStorageRestoreTest {
    @TempDir Path root;
    @Test void missingFilesAreReportedWhileExistingFilesAndRecordsArePreserved() throws Exception {
        var repo=mock(LawAttachmentRepository.class);
        var present=new LawAttachment();present.setFilePath("laws/present.pdf");
        var absent=new LawAttachment();absent.setFilePath("laws/missing.pdf");
        when(repo.findAll()).thenReturn(List.of(present,absent));
        Files.createDirectories(root.resolve("laws"));Files.writeString(root.resolve("laws/present.pdf"),"pdf");
        assertEquals(List.of("laws/missing.pdf"),new FileStorageService(repo).findMissingLawAttachmentFiles(root,2));
        verify(repo,never()).delete(any());
    }
    @Test void unsafeReferencesRemainFatal() {
        var repo=mock(LawAttachmentRepository.class);
        var file=new LawAttachment();file.setFilePath("../outside.pdf");
        when(repo.findAll()).thenReturn(List.of(file));
        assertThrows(FileStorageException.class,()->new FileStorageService(repo).findMissingLawAttachmentFiles(root,1));
    }
    @Test void databaseRecordCountMismatchRemainsFatal() {
        var repo=mock(LawAttachmentRepository.class);
        when(repo.findAll()).thenReturn(List.of());
        assertThrows(FileStorageException.class,()->new FileStorageService(repo).findMissingLawAttachmentFiles(root,1));
    }
}
