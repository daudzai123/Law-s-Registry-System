package com.mcit.service;

import com.mcit.dto.AttachmentDTO;
import com.mcit.entity.*;
import com.mcit.exception.*;
import com.mcit.repo.*;
import org.apache.pdfbox.pdmodel.*;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.support.TransactionTemplate;

import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import javax.imageio.ImageIO;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class UploadSecurityTest {
    @TempDir Path root;
    LawAttachmentRepository records = mock(LawAttachmentRepository.class);
    FileStorageService files = new FileStorageService(records);
    String name = "پښتو-قانون دری.pdf";

    @BeforeEach void setup() {
        ReflectionTestUtils.setField(files, "basePath", root.toString());
        ReflectionTestUtils.setField(files, "lawsSubdir", "laws");
        ReflectionTestUtils.setField(files, "profileSubdir", "profileImages");
        files.init();
    }

    byte[] pdf(String action, boolean text) throws Exception {
        try (var doc = new PDDocument(); var out = new ByteArrayOutputStream()) {
            var page = new PDPage();
            doc.addPage(page);
            try (var canvas = new PDPageContentStream(doc, page)) {
                canvas.drawImage(LosslessFactory.createFromImage(doc, new BufferedImage(20, 20, 1)), 0, 0);
                if (text) {
                    var font = List.of("C:/Windows/Fonts/arial.ttf", "/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf")
                            .stream().map(File::new).filter(File::exists).findFirst();
                    Assumptions.assumeTrue(font.isPresent());
                    canvas.beginText();
                    canvas.setFont(PDType0Font.load(doc, font.get()), 12);
                    canvas.newLineAtOffset(60, 700);
                    canvas.showText("پښتو قانون دری فارسی العربية English");
                    canvas.endText();
                }
            }
            if (action != null) {
                var dict = new org.apache.pdfbox.cos.COSDictionary();
                if (action.equals("EmbeddedFile")) dict.setName("Type", action);
                else dict.setName("S", action);
                doc.getDocumentCatalog().getCOSObject().setItem("OpenAction", dict);
            }
            doc.save(out);
            return out.toByteArray();
        }
    }

    String upload(byte[] data) {
        return files.saveLawAttachment(new MockMultipartFile("attachment", name, "application/pdf", data));
    }

    @Test void multilingual() throws Exception {
        byte[] data = pdf(null, true);
        String stored = upload(data);
        assertFalse(stored.contains(name));
        assertArrayEquals(data, Files.readAllBytes(root.resolve(stored)));
    }

    @Test void scannedAndDangerous() throws Exception {
        byte[] scan = pdf(null, false);
        assertNotEquals(upload(scan), upload(scan));
        for (String action : List.of("JavaScript", "Launch", "EmbeddedFile")) {
            byte[] data = pdf(action, false);
            assertThrows(FileStorageException.class, () -> upload(data));
        }
        assertThrows(FileStorageException.class, () -> upload("%PDF-1.4 broken".getBytes()));
        assertThrows(FileStorageException.class, () -> upload("fake".getBytes()));
        ReflectionTestUtils.setField(files, "maxBytes", 20L);
        assertThrows(FileStorageException.class, () -> upload(scan));
    }

    @Test void images() throws Exception {
        for (String format : List.of("jpeg", "png")) {
            var out = new ByteArrayOutputStream();
            ImageIO.write(new BufferedImage(3, 3, 1), format, out);
            files.saveProfileImage(new MockMultipartFile("image", "a."+format, "image/"+format, out.toByteArray()));
            assertThrows(FileStorageException.class, () -> upload(out.toByteArray()));
            assertThrows(FileStorageException.class, () -> files.saveProfileImage(
                    new MockMultipartFile("image", "a."+format, "application/pdf", out.toByteArray())));
        }
        var out = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(10001, 1, 1), "png", out);
        assertThrows(FileStorageException.class, () -> files.saveProfileImage(
                new MockMultipartFile("image", "a.png", "image/png", out.toByteArray())));
    }

    @Test void containment() throws Exception {
        Path other = Files.writeString(root.resolve("outside"), "private");
        assertFalse(files.fileExists("laws/../outside", false));
        assertFalse(files.fileExists(other.toString(), false));
        Path link = root.resolve("laws/link.pdf");
        try {
            Files.createSymbolicLink(link, other);
        } catch (FileSystemException denied) {
            Files.writeString(link, "simulate link to regular file");
            try (var mockFiles = mockStatic(Files.class, CALLS_REAL_METHODS)) {
                mockFiles.when(() -> Files.isSymbolicLink(link)).thenReturn(true);
                mockFiles.clearInvocations();
                assertThrows(ResourceNotFoundException.class, () -> files.readable("link.pdf", false));
                mockFiles.verify(() -> Files.isSymbolicLink(link));
            }
            return;
        }
        assertFalse(files.fileExists("link.pdf", false));
    }

    @Test void sharedReferencesAndRollback() throws Exception {
        var ds = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        var db = new JdbcTemplate(ds);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        db.execute("create table refs(id bigint primary key, path varchar(255))");
        db.execute("insert into refs values (11,'laws/old.pdf'),(12,'laws/old.pdf')");
        Path old = Files.writeString(root.resolve("laws/old.pdf"), "legacy");
        var laws = mock(LawRepository.class);
        var service = new LawService(laws, records, null, files, null);
        var group = List.of(new Law(), new Law());
        when(laws.findBySequenceNumber(7L)).thenReturn(group);
        for (int i = 0; i < 2; i++) {
            Law law = group.get(i);
            long id = i + 11L;
            law.setId(id + 100);
            law.setSequenceNumber(7L);
            when(records.findByLawId(law.getId())).thenAnswer(call -> db.query(
                    "select path from refs where id=?", (rs, row) -> {
                        var a = new LawAttachment();
                        a.setLaw(law);
                        a.setId(id);
                        a.setLanguage("ps");
                        a.setFilePath(rs.getString(1));
                        a.setFileName(name);
                        return a;
                    }, id));
            when(records.findById(id)).thenAnswer(call -> records.findByLawId(law.getId()).stream().findFirst());
        }
        when(records.save(any())).thenAnswer(call -> {
            LawAttachment a = call.getArgument(0);
            assertEquals(1, db.update("update refs set path=? where id=?", a.getFilePath(), a.getId()));
            return a;
        });
        doAnswer(call -> db.update("delete from refs where id=?", ((LawAttachment) call.getArgument(0)).getId()))
                .when(records).delete(any());
        var change = new AttachmentDTO();
        change.setLanguage("ps");
        change.setFileName(name);
        byte[] scan = pdf(null, false);
        change.setFilePath(upload(scan));
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class, () ->
                tx.executeWithoutResult(status -> {
                    service.synchronizeAttachments(group.get(0), List.of(change));
                    db.execute("insert into refs values (11,'duplicate')");
                }));
        assertEquals("legacy", files.loadLawAttachmentByAttachmentId(11L).getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
        assertEquals("laws/old.pdf", records.findById(12L).orElseThrow().getFilePath());
        tx.executeWithoutResult(status -> service.synchronizeAttachments(group.get(0), List.of(change)));
        for (long id : List.of(11L, 12L))
            assertArrayEquals(scan, files.loadLawAttachmentByAttachmentId(id).getContentAsByteArray());
        tx.executeWithoutResult(status -> service.removeAttachment(11L));
        assertTrue(records.findById(11L).isEmpty());
        assertArrayEquals(scan, files.loadLawAttachmentByAttachmentId(12L).getContentAsByteArray());
        assertEquals("legacy", Files.readString(old));
    }
}
