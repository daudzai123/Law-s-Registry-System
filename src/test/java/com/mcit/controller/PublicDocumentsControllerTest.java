package com.mcit.controller;

import com.mcit.entity.Law;
import com.mcit.entity.LawAttachment;
import com.mcit.enums.LawType;
import com.mcit.repo.LawAttachmentRepository;
import com.mcit.repo.LawRepository;
import com.mcit.service.FileStorageService;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PublicDocumentsControllerTest {
    private final LawRepository laws = mock(LawRepository.class);
    private final LawAttachmentRepository attachments = mock(LawAttachmentRepository.class);
    private final FileStorageService files = mock(FileStorageService.class);
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PublicDocumentsController controller = new PublicDocumentsController(laws, attachments, files, jdbc);

    @Test
    void hiddenLawAndUnrelatedAttachmentAreUnavailable() {
        Law law = new Law();
        when(laws.findById(1L)).thenReturn(Optional.of(law));
        assertEquals(404, assertThrows(ResponseStatusException.class, () -> controller.document(1)).getStatusCode().value());
        law.setPublic(true);
        assertEquals(404, assertThrows(ResponseStatusException.class,
                () -> controller.file(1, 99L, null, false, request())).getStatusCode().value());
        verifyNoInteractions(files, jdbc);
    }

    @Test
    void previewWritesDocumentViewWithTypeAndAttachment() {
        publicFile();
        controller.file(1, 2L, null, true, request());
        verify(jdbc).update(anyString(), any(UUID.class), eq("DOCUMENT_VIEW"), eq(1L), eq("JARIDA"), eq(2L), eq("ps"));
    }

    @Test
    void detailViewWritesDocumentType() {
        publicFile();
        UUID eventId = UUID.randomUUID();
        controller.view(eventId, 1L, false, request());
        verify(jdbc).update(anyString(), eq(eventId), eq("DOCUMENT_VIEW"), eq(1L), eq("JARIDA"), isNull(), isNull());
    }

    @Test
    void rangeRequestsDoNotWriteEvents() {
        publicFile();
        MockHttpServletRequest range = request();
        range.addHeader("Range", "bytes=0-10");
        controller.file(1, 2L, null, true, range);
        controller.file(1, 2L, null, false, range);
        verifyNoInteractions(jdbc);
    }

    @Test
    void downloadUsesPageLocaleForDefaultAttachmentOnly() {
        publicFile();
        LawAttachment attachment = attachments.findByLawId(1L).get(0);
        MockHttpServletRequest request = request();
        request.setParameter("locale", "fa");

        attachment.setLanguage("default");
        controller.file(1, 2L, null, false, request);
        verify(jdbc).update(anyString(), any(UUID.class), eq("DOWNLOAD"), eq(1L), eq("JARIDA"), eq(2L), eq("dr"));

        attachment.setLanguage("ps");
        controller.file(1, 2L, null, false, request);
        verify(jdbc).update(anyString(), any(UUID.class), eq("DOWNLOAD"), eq(1L), eq("JARIDA"), eq(2L), eq("ps"));
    }

    @Test
    void analyticsFailureStillServesDownload() {
        publicFile();
        when(jdbc.update(anyString(), any(Object[].class))).thenThrow(new DataAccessResourceFailureException("offline"));
        assertEquals(200, controller.file(1, 2L, null, false, request()).getStatusCode().value());
        verify(jdbc).update(anyString(), any(UUID.class), eq("DOWNLOAD"), eq(1L), eq("JARIDA"), eq(2L), eq("ps"));
    }

    private void publicFile() {
        Law law = new Law();
        law.setId(1L);
        law.setPublic(true);
        law.setType(LawType.JARIDA);
        LawAttachment file = new LawAttachment();
        file.setId(2L);
        file.setFileName("document.pdf");
        file.setLanguage("ps");
        when(laws.findById(1L)).thenReturn(Optional.of(law));
        when(attachments.findByLawId(1L)).thenReturn(List.of(file));
        when(files.loadLawAttachmentByAttachmentId(2L)).thenReturn(new ByteArrayResource(new byte[] {1}));
    }

    private MockHttpServletRequest request() {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/");
        request.addHeader("User-Agent", "Mozilla/5.0");
        return request;
    }
}
