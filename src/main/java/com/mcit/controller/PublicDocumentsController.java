package com.mcit.controller;

import jakarta.validation.constraints.*;

import com.mcit.entity.Law;
import com.mcit.entity.LawAttachment;
import com.mcit.repo.LawAttachmentRepository;
import com.mcit.repo.LawRepository;
import com.mcit.service.FileStorageService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.Resource;
import org.springframework.dao.DataAccessException;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

@RestController
@RequestMapping("/api/laws/public")
@RequiredArgsConstructor
@Slf4j
public class PublicDocumentsController {
    private final LawRepository laws;
    private final LawAttachmentRepository attachments;
    private final FileStorageService files;
    private final JdbcTemplate jdbc;
    private final AtomicBoolean analyticsUnavailable = new AtomicBoolean();

    public record Title(Long id, String titlePs, String titleDr, String titleEng) {}
    public record FileLink(Long id, String language, String name) {}
    public record Document(Title title, String type, Long number, String date, String status,
                           String descriptionPs, String descriptionDr, String descriptionEng,
                           List<FileLink> files) {}

    private Law publicLaw(long id) {
        return laws.findById(id).filter(Law::isPublic)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    @GetMapping("/documents/{id}")
    public Document document(@PathVariable @Positive long id) {
        Law law = publicLaw(id);
        List<FileLink> links = attachments.findByLawId(id).stream()
                .map(file -> new FileLink(file.getId(), file.getLanguage(), file.getFileName())).toList();
        return new Document(new Title(id, law.getTitlePs(), law.getTitleDr(), law.getTitleEng()),
                Objects.toString(law.getType(), null), law.getSequenceNumber(), law.getPublishDate(),
                Objects.toString(law.getStatus(), null), law.getDescriptionPs(), law.getDescriptionDr(),
                law.getDescriptionEng(), links);
    }

    @GetMapping("/document-index")
    public List<Title> index(@RequestParam(defaultValue = "0") @PositiveOrZero long after) {
        return jdbc.query("""
                SELECT id, title_ps, title_dr, title_eng FROM laws
                WHERE is_public AND id > ? ORDER BY id LIMIT 500
                """, (rs, row) -> new Title(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4)), after);
    }

    @GetMapping("/documents/{id}/file")
    public ResponseEntity<Resource> file(@PathVariable @Positive long id,
                                         @RequestParam(required = false) @Positive Long attachmentId,
                                         @RequestParam(required = false) @Size(max = 1024) String language,
                                         @RequestParam(defaultValue = "false") boolean preview,
                                         HttpServletRequest request) {
        Law law = publicLaw(id);
        LawAttachment attachment = attachments.findByLawId(id).stream()
                .filter(file -> attachmentId == null || attachmentId.equals(file.getId()))
                .filter(file -> language == null || language.equals(file.getLanguage()))
                .sorted(Comparator.comparing((LawAttachment file) -> !Boolean.TRUE.equals(file.getIsPrimary()))
                        .thenComparing(LawAttachment::getId))
                .findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        Resource resource = files.loadLawAttachmentByAttachmentId(attachment.getId());
        if ("GET".equals(request.getMethod()) && request.getHeader("Range") == null && isBrowserActivity(request)) {
            String eventLanguage = preview ? attachment.getLanguage()
                    : downloadLanguage(attachment.getLanguage(), request.getParameter("locale"));
            record(UUID.randomUUID(), preview ? "DOCUMENT_VIEW" : "DOWNLOAD", law, attachment, eventLanguage);
        }
        boolean inlinePdf = preview && attachment.getFileName().toLowerCase(Locale.ROOT).endsWith(".pdf");
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .header("X-Robots-Tag", "noindex")
                .header("X-Content-Type-Options", "nosniff")
                .headers(headers -> headers.setContentDisposition((inlinePdf ? ContentDisposition.inline()
                        : ContentDisposition.attachment()).filename(attachment.getFileName(), StandardCharsets.UTF_8).build()))
                .contentType(inlinePdf ? MediaType.APPLICATION_PDF : MediaType.APPLICATION_OCTET_STREAM)
                .body(resource);
    }

    @PostMapping("/page-view")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void view(@RequestParam UUID eventId, @RequestParam(required = false) @Positive Long lawId,
                     @RequestParam(defaultValue = "false") boolean home, HttpServletRequest request) {
        if (isBrowserActivity(request)) {
            record(eventId, lawId != null ? "DOCUMENT_VIEW" : home ? "HOME_VIEW" : "CATALOG_VIEW",
                    lawId == null ? null : publicLaw(lawId), null, null);
        }
    }

    private boolean isBrowserActivity(HttpServletRequest request) {
        String agent = Objects.toString(request.getHeader("User-Agent"), "").toLowerCase(Locale.ROOT);
        String purpose = Objects.toString(request.getHeader("Sec-Purpose"), "") + request.getHeader("Purpose");
        return !agent.isBlank() && !agent.matches(".*(bot|crawler|spider|slurp).*")
                && !purpose.toLowerCase(Locale.ROOT).contains("prefetch");
    }

    private String downloadLanguage(String attachmentLanguage, String locale) {
        if (attachmentLanguage != null && !attachmentLanguage.isBlank()
                && !"default".equalsIgnoreCase(attachmentLanguage.strip())) {
            return attachmentLanguage;
        }
        return switch (Objects.toString(locale, "")) {
            case "fa" -> "dr";
            case "ps" -> "ps";
            case "en" -> "en";
            default -> attachmentLanguage;
        };
    }

    private void record(UUID eventId, String event, Law law, LawAttachment file, String language) {
        try {
            jdbc.update("""
                    INSERT INTO lawmis_public_event (event_id, kind, law_id, law_type, attachment_id, language)
                    VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT (event_id) DO NOTHING
                    """, eventId, event, law == null ? null : law.getId(),
                    law == null ? null : Objects.toString(law.getType(), null),
                    file == null ? null : file.getId(), language);
            analyticsUnavailable.set(false);
        } catch (DataAccessException ex) {
            if (analyticsUnavailable.compareAndSet(false, true)) {
                log.warn("Public analytics write failed: {}", ex.getClass().getSimpleName());
            }
        }
    }
}
