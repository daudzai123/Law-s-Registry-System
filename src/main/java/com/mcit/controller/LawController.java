package com.mcit.controller;

import jakarta.validation.constraints.*;

import com.mcit.service.RequestPages;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ibm.icu.util.Calendar;
import com.ibm.icu.util.IslamicCalendar;
import com.mcit.dto.*;
import com.mcit.entity.Law;
import com.mcit.entity.LawAttachment;
import com.mcit.entity.User;
import com.mcit.enums.LawType;
import com.mcit.enums.Status;
import com.mcit.exception.DuplicateLawException;
import com.mcit.exception.FileStorageException;
import com.mcit.exception.ResourceNotFoundException;
import com.mcit.repo.LawAttachmentRepository;
import com.mcit.repo.LawRepository;
import com.mcit.repo.UserRepository;
import com.mcit.service.ActivityLogService;
import com.mcit.service.FileStorageService;
import com.mcit.service.LawService;
import io.swagger.v3.core.util.ObjectMapperFactory;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.Resource;
import org.springframework.data.domain.Page;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.data.domain.Pageable;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

@RestController
@RequestMapping("/api/laws")
@RequiredArgsConstructor
public class LawController {

    private final LawService lawService;
    private final LawRepository lawRepository;
    private final LawAttachmentRepository lawAttachmentRepository;
    private final UserRepository userRepository;
    private final FileStorageService fileStorageService;
    private final ObjectMapper objectMapper;
    private final ActivityLogService activityLogService;
    public record HijriDefaultResponse(int year, int month) {}

    static String logIdentifier(Long sequenceNumber, Long id, String collection) {
        if (sequenceNumber != null) {
            return "sequence number: " + sequenceNumber;
        }
        String identifier = "record ID: " + id;
        return collection == null || collection.isBlank()
                ? identifier : identifier + " and collection: " + collection;
    }

    // Add new law
    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<?> addLaw(
            @RequestPart("law") @Size(max = 16777216) String lawJson,
            @RequestPart(value = "attachment", required = false) MultipartFile attachmentFile,
            @RequestPart(value = "attachmentEng", required = false) MultipartFile attachmentEngFile,
            @RequestPart(value = "attachmentPs", required = false) MultipartFile attachmentPsFile,
            @RequestPart(value = "attachmentAr", required = false) MultipartFile attachmentArFile) {
        try {
            // 1️⃣ Parse JSON
            LawDTO lawDTO = objectMapper.readValue(lawJson, LawDTO.class);
            lawDTO.validateInput(true);
            

            String actor = SecurityContextHolder.getContext()
                    .getAuthentication()
                    .getName();

            // 2️⃣ Get authenticated user
            String username = SecurityContextHolder.getContext()
                    .getAuthentication()
                    .getName();

            User user = userRepository.findByUsername(username)
                    .orElseThrow(() -> new RuntimeException("Invalid user"));

            lawDTO.setUserId(user.getId());

            // Check if the law type requires multiple attachments
            boolean isMultiAttachmentType = isMultiAttachmentLawType(lawDTO.getType());
            boolean isSingleAttachmentType = isSingleAttachmentLawType(lawDTO.getType());

            // Prepare attachments list
            List<AttachmentDTO> attachments = new ArrayList<>();

            if (isMultiAttachmentType) {
                // Handle 3 attachments (English, Pashto, Arabic)
                // Check if existing law with same sequence number has attachments
                List<Law> existingLaws = lawRepository.findBySequenceNumber(lawDTO.getSequenceNumber());
                Optional<Law> existingLawWithAttachments = existingLaws.stream().findFirst();

                if (existingLawWithAttachments.isPresent()) {
                    // Check if attachments exist in attachment table
                    List<LawAttachment> existingAttachments = lawAttachmentRepository
                            .findByLawId(existingLawWithAttachments.get().getId());

                    if (!existingAttachments.isEmpty()) {
                        // Reuse existing attachments from attachment table
                        for (LawAttachment existingAtt : existingAttachments) {
                            AttachmentDTO attachDTO = new AttachmentDTO();
                            attachDTO.setLanguage(existingAtt.getLanguage());
                            attachDTO.setFilePath(existingAtt.getFilePath());
                            attachDTO.setFileName(existingAtt.getFileName());
                            attachDTO.setFileSize(existingAtt.getFileSize());
                            attachDTO.setMimeType(existingAtt.getMimeType());
                            attachments.add(attachDTO);
                        }
                    } else {
                        return ResponseEntity.badRequest()
                                .body(Map.of("error", "No attachments found for existing law"));
                    }
                } else {
                    // Require all 3 attachments for new law
                    if (attachmentPsFile == null || attachmentPsFile.isEmpty()) {
                        return ResponseEntity.badRequest()
                                .body(Map.of("error", "Pashto attachment is required"));
                    }

                    try {
                        // ✅ Pashto (REQUIRED)
                        String savedPsFile = fileStorageService.saveLawAttachment(attachmentPsFile);

                        AttachmentDTO psAttach = new AttachmentDTO();
                        psAttach.setLanguage("ps");
                        psAttach.setFilePath(savedPsFile);
                        psAttach.setFileName(attachmentPsFile.getOriginalFilename());
                        psAttach.setFileSize(attachmentPsFile.getSize());
                        psAttach.setMimeType(attachmentPsFile.getContentType());
                        attachments.add(psAttach);

                        // ✅ English (OPTIONAL)
                        if (attachmentEngFile != null && !attachmentEngFile.isEmpty()) {
                            String savedEngFile = fileStorageService.saveLawAttachment(attachmentEngFile);

                            AttachmentDTO engAttach = new AttachmentDTO();
                            engAttach.setLanguage("eng");
                            engAttach.setFilePath(savedEngFile);
                            engAttach.setFileName(attachmentEngFile.getOriginalFilename());
                            engAttach.setFileSize(attachmentEngFile.getSize());
                            engAttach.setMimeType(attachmentEngFile.getContentType());
                            attachments.add(engAttach);
                        }

                        // ✅ Arabic (OPTIONAL)
                        if (attachmentArFile != null && !attachmentArFile.isEmpty()) {
                            String savedArFile = fileStorageService.saveLawAttachment(attachmentArFile);

                            AttachmentDTO arAttach = new AttachmentDTO();
                            arAttach.setLanguage("ar");
                            arAttach.setFilePath(savedArFile);
                            arAttach.setFileName(attachmentArFile.getOriginalFilename());
                            arAttach.setFileSize(attachmentArFile.getSize());
                            arAttach.setMimeType(attachmentArFile.getContentType());
                            attachments.add(arAttach);
                        }

                    } catch (FileStorageException ex) {
                        return ResponseEntity.badRequest()
                                .body(Map.of("error", ex.getMessage()));
                    }
                }
            } else if (isSingleAttachmentType) {
                // Handle single attachment
               Optional<Law> existingLawWithAttachment = Optional.empty();

// ✅ ONLY apply sequence logic for types that actually use it
if (lawDTO.getType() != LawType.AHKAM_AND_FRAMIN &&
    lawDTO.getType() != LawType.MAJMOA_OF_LAW) {

    List<Law> existingLaws = lawRepository.findBySequenceNumber(lawDTO.getSequenceNumber());
    existingLawWithAttachment = existingLaws.stream().findFirst();
}

                if (existingLawWithAttachment.isPresent()) {
                    // Check attachment table first
                    List<LawAttachment> existingAttachments = lawAttachmentRepository
                            .findByLawId(existingLawWithAttachment.get().getId());

                    if (!existingAttachments.isEmpty()) {
                        for (LawAttachment existingAtt : existingAttachments) {
                            AttachmentDTO attachDTO = new AttachmentDTO();
                            attachDTO.setLanguage(existingAtt.getLanguage());
                            attachDTO.setFilePath(existingAtt.getFilePath());
                            attachDTO.setFileName(existingAtt.getFileName());
                            attachDTO.setFileSize(existingAtt.getFileSize());
                            attachDTO.setMimeType(existingAtt.getMimeType());
                            attachments.add(attachDTO);
                        }
                    } else {
                        return ResponseEntity.badRequest()
                                .body(Map.of("error", "No attachment found for existing law"));
                    }
                } else {
                    // New attachment required
                    if (attachmentFile == null || attachmentFile.isEmpty()) {
                        return ResponseEntity.badRequest()
                                .body(Map.of("error", "Attachment file is required"));
                    }

                    try {
                        String savedFile = fileStorageService.saveLawAttachment(attachmentFile);

                        AttachmentDTO attachDTO = new AttachmentDTO();
                        attachDTO.setLanguage("default");
                        attachDTO.setFilePath(savedFile);
                        attachDTO.setFileName(attachmentFile.getOriginalFilename());
                        attachDTO.setFileSize(attachmentFile.getSize());
                        attachDTO.setMimeType(attachmentFile.getContentType());
                        attachments.add(attachDTO);

                    } catch (FileStorageException ex) {
                        return ResponseEntity.badRequest()
                                .body(Map.of("error", ex.getMessage()));
                    }
                }
            }

            // Set attachments in DTO
            lawDTO.setAttachments(attachments);

            // 4️⃣ Save law
            LawDTO savedLaw = lawService.addLawFromDTO(lawDTO);

            String message = savedLaw.getType().getDisplayName() + " created with "
                    + logIdentifier(savedLaw.getSequenceNumber(), savedLaw.getId(), savedLaw.getCollection2());
            if (savedLaw.getTitleEng() != null && !savedLaw.getTitleEng().isBlank()) {
                message += " and title: " + savedLaw.getTitleEng();
            }

            // ✅ ACTIVITY LOG
            activityLogService.logActivity(
                    "Law",
                    savedLaw.getId(),
                    "CREATE",
                    message,
                    actor);

            return ResponseEntity.status(HttpStatus.CREATED).body(savedLaw);

        } catch (Exception e) {
            return ResponseEntity.badRequest().body(Map.of("error", e instanceof FileStorageException ? e.getMessage() : com.mcit.exception.GlobalExceptionHandler.invalidInput()));
        }
    }

    @PatchMapping(value = "/{id}", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<?> updateLaw(
            @PathVariable @Positive Long id,
            @RequestPart("law") @Size(max = 16777216) String lawJson,
            @RequestPart(value = "attachment", required = false) MultipartFile attachmentFile,
            @RequestPart(value = "attachmentEng", required = false) MultipartFile attachmentEngFile,
            @RequestPart(value = "attachmentPs", required = false) MultipartFile attachmentPsFile,
            @RequestPart(value = "attachmentAr", required = false) MultipartFile attachmentArFile) {
        try {
            // 1️⃣ Parse JSON into LawDTO
            LawDTO lawDTO = ObjectMapperFactory.buildStrictGenericObjectMapper()
                    .readValue(lawJson, LawDTO.class);
            lawDTO.validateInput(false);

            String actor = SecurityContextHolder.getContext()
                    .getAuthentication()
                    .getName();

            // 2️⃣ Get authenticated user
            String username = SecurityContextHolder.getContext()
                    .getAuthentication()
                    .getName();

            User user = userRepository.findByUsername(username)
                    .orElseThrow(() -> new RuntimeException("Invalid user"));

            lawDTO.setUserId(user.getId());

            // 3️⃣ Load existing law
            Law existingLaw = lawRepository.findById(id)
                    .orElseThrow(() -> new RuntimeException("Law not found"));

            // 4️⃣ Handle attachment logic based on law type
            boolean isMultiAttachmentType = isMultiAttachmentLawType(existingLaw.getType());
            boolean isSingleAttachmentType = isSingleAttachmentLawType(existingLaw.getType());

            List<AttachmentDTO> attachments = new ArrayList<>();

            if (isMultiAttachmentType) {
                // Handle 3 attachments update
                boolean hasAnyAttachment = (attachmentEngFile != null && !attachmentEngFile.isEmpty()) ||
                        (attachmentPsFile != null && !attachmentPsFile.isEmpty()) ||
                        (attachmentArFile != null && !attachmentArFile.isEmpty());

                if (hasAnyAttachment) {

    List<LawAttachment> existingAttachments = lawAttachmentRepository.findByLawId(id);

    boolean hasExistingPs = existingAttachments.stream()
            .anyMatch(att -> "ps".equalsIgnoreCase(att.getLanguage()));

    boolean hasNewPs = (attachmentPsFile != null && !attachmentPsFile.isEmpty());

    if (!hasExistingPs && !hasNewPs) {
        return ResponseEntity.badRequest()
            .body(Map.of("error", "Pashto attachment is required"));
    }

    try {
        // ✅ Pashto
        if (hasNewPs) {
            String savedPsFile = fileStorageService.saveLawAttachment(attachmentPsFile);

            AttachmentDTO psAttach = new AttachmentDTO();
            psAttach.setLanguage("ps");
            psAttach.setFilePath(savedPsFile);
            psAttach.setFileName(attachmentPsFile.getOriginalFilename());
            psAttach.setFileSize(attachmentPsFile.getSize());
            psAttach.setMimeType(attachmentPsFile.getContentType());
            attachments.add(psAttach);
        }

        // ✅ English
        if (attachmentEngFile != null && !attachmentEngFile.isEmpty()) {
            String savedEngFile = fileStorageService.saveLawAttachment(attachmentEngFile);

            AttachmentDTO engAttach = new AttachmentDTO();
            engAttach.setLanguage("eng");
            engAttach.setFilePath(savedEngFile);
            engAttach.setFileName(attachmentEngFile.getOriginalFilename());
            engAttach.setFileSize(attachmentEngFile.getSize());
            engAttach.setMimeType(attachmentEngFile.getContentType());
            attachments.add(engAttach);
        }

        // ✅ Arabic
        if (attachmentArFile != null && !attachmentArFile.isEmpty()) {
            String savedArFile = fileStorageService.saveLawAttachment(attachmentArFile);

            AttachmentDTO arAttach = new AttachmentDTO();
            arAttach.setLanguage("ar");
            arAttach.setFilePath(savedArFile);
            arAttach.setFileName(attachmentArFile.getOriginalFilename());
            arAttach.setFileSize(attachmentArFile.getSize());
            arAttach.setMimeType(attachmentArFile.getContentType());
            attachments.add(arAttach);
        }

    } catch (FileStorageException ex) {
        return ResponseEntity.badRequest()
            .body(Map.of("error", ex.getMessage()));
    }
}
            } else if (isSingleAttachmentType) {
                // Handle single attachment update
                if (attachmentFile != null && !attachmentFile.isEmpty()) {
                    // Save new attachment
                    String savedFile = fileStorageService.saveLawAttachment(attachmentFile);

                    AttachmentDTO attachDTO = new AttachmentDTO();
                    attachDTO.setLanguage("default");
                    attachDTO.setFilePath(savedFile);
                    attachDTO.setFileName(attachmentFile.getOriginalFilename());
                    attachDTO.setFileSize(attachmentFile.getSize());
                    attachDTO.setMimeType(attachmentFile.getContentType());
                    attachments.add(attachDTO);
                }
            }

            // Set attachments in DTO
            lawDTO.setAttachments(attachments);

            // 5️⃣ Update the specific law DTO fields
            LawDTO updated = lawService.updateLawFromDTO(id, lawDTO);

            // ✅ ACTIVITY LOG
            activityLogService.logActivity(
                    "Law",
                    updated.getId(),
                    "UPDATE",
                    "Law updated with " + logIdentifier(updated.getSequenceNumber(), updated.getId(), updated.getCollection2()),
                    actor);

            return ResponseEntity.ok(updated);

        } catch (DuplicateLawException e) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("error", e.getMessage()));
        } catch (Exception e) {
            return ResponseEntity.badRequest().body(Map.of("error", e instanceof FileStorageException ? e.getMessage() : com.mcit.exception.GlobalExceptionHandler.invalidInput()));
        }
    }

    // Helper method to check if law type requires multiple attachments
    private boolean isMultiAttachmentLawType(LawType lawType) {
        return lawType == LawType.JARIDA ||
                lawType == LawType.OSOLNAMA ||
                lawType == LawType.BUSINESS_ADS ||
                lawType == LawType.NIZAMNAMA;
    }

    // Helper method to check if law type requires single attachment
    private boolean isSingleAttachmentLawType(LawType lawType) {
        return lawType == LawType.MAJMOA_OF_LAW ||
                lawType == LawType.AHKAM_AND_FRAMIN;
    }

    // Read Law with attachment size
    @GetMapping("/{id}")
    public ResponseEntity<?> getLawById(@PathVariable @Positive Long id) {
        Law law = lawService.findByIdEntity(id);
        LawResponseDTO lawDTO = lawService.mapToResponseDTOWithSize(law);
        return ResponseEntity.ok(lawDTO);
    }

    // Read and Filter
    @GetMapping
    public ResponseEntity<PaginatedResponseDTO<LawResponseDTO>> searchLaws(
            @jakarta.validation.Valid LawSearchCriteriaDTO criteria,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "10") int size,
            @RequestParam(defaultValue = "publishDate,desc") String[] sort,
            @RequestParam(required = false) List<LawType> type, // Add this to accept multiple type params
            @RequestParam(required = false) Status status
    ) {
        // If multiple types are provided in query string, set them in criteria
        if (type != null && !type.isEmpty()) {
            criteria.setTypes(type);
        }
        if (status != null) {
            criteria.setStatus(status);
        }

        Page<Law> result = lawService.searchLaws(criteria, page, size, sort);

        List<LawResponseDTO> laws = result.getContent()
                .stream()
                .map(lawService::mapToResponseDTOWithSize)
                .collect(Collectors.toList());

        return ResponseEntity.ok(
                new PaginatedResponseDTO<>(
                        laws,
                        result.getNumber(),
                        result.getSize(),
                        result.getTotalElements(),
                        result.getTotalPages(),
                        result.hasNext(),
                        result.hasPrevious()));
    }

    // Check law attachment
    @GetMapping("/by-sequence-number/{sequenceNumber}")
    public ResponseEntity<AttachmentExistDTO> checkLawAttachmentBySequenceNumber(
            @PathVariable @PositiveOrZero Long sequenceNumber,
            @RequestParam(required = false) @Size(max = 1024) String language) {

        Optional<Law> lawOpt = lawService.findBySequenceNumber(sequenceNumber)
                .stream()
                .findFirst();

        if (lawOpt.isPresent()) {
            Law law = lawOpt.get();
            boolean exists = false;

            // Check attachment table
            List<LawAttachment> attachments = lawAttachmentRepository.findByLawId(law.getId());

            if (!attachments.isEmpty()) {
                if (language != null) {
                    exists = attachments.stream()
                            .anyMatch(a -> a.getLanguage().equalsIgnoreCase(language));
                } else if (isMultiAttachmentLawType(law.getType())) {
                    // Check if all three languages exist
                    boolean hasPs = attachments.stream()
                            .anyMatch(a -> a.getLanguage().equalsIgnoreCase("ps"));

                    exists = hasPs; // only Pashto required
                } else {
                    exists = true;
                }
            }

            return ResponseEntity.ok(new AttachmentExistDTO(exists));
        }

        return ResponseEntity.ok(new AttachmentExistDTO(false));
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<String> deleteLaw(@PathVariable @Positive Long id) {
        String actor = SecurityContextHolder.getContext()
                .getAuthentication()
                .getName();

        // 1️⃣ Find the law before deleting
        Law law = lawService.findByIdEntity(id);

        // 2️⃣ Delete the law and attachment(s)
        lawService.deleteById(id);

        // 3️⃣ Log activity
        activityLogService.logActivity(
                "Law",
                law.getId(),
                "DELETE",
                "Law deleted with " + logIdentifier(law.getSequenceNumber(), law.getId(), law.getCollection2()),
                actor);

        return ResponseEntity.ok("Law deleted successfully with ID: " + id);
    }

    // Search By Title

    @GetMapping("/search/byTitle")
    public ResponseEntity<?> searchByTitle(
            @RequestParam @Size(max = 8192) String title,
            @RequestParam(required = false) LawType type) {

        return ResponseEntity.ok(
                lawService.searchByTitle(title, type));
    }

    // Search By Exact Title
    @GetMapping("/search/exact-title")
    public ResponseEntity<List<LawResponseDTO>> findByExactTitle(
            @RequestParam @Size(max = 8192) String title,
            @RequestParam(required = false) LawType type) {
        return ResponseEntity.ok(
                lawService.findByExactTitle(title, type));
    }

    // Report and Statistic
    @GetMapping("/reports/law-status-counts")
    public ResponseEntity<Map<Status, Long>> getLawStatusCounts() {
        return ResponseEntity.ok(lawService.getLawCountsByStatus());
    }

    @GetMapping("/reports/law-type-counts")
    public ResponseEntity<Map<LawType, Long>> getLawTypeCounts() {
        return ResponseEntity.ok(lawService.getLawCountsByType());
    }

    @GetMapping("/reports/law-type-status")
    public ResponseEntity<Map<LawType, Map<Status, Long>>> getTypeStatusReport() {
        return ResponseEntity.ok(lawService.getTypeStatusReport());
    }

    // Endpoint: /api/laws/summary?year=2025&month=12
    @GetMapping("/reports/summary")
    public LawSummaryReportDTO getLawSummary(
            @RequestParam @Min(1) @Max(9999) int year,
            @RequestParam(required = false) @Min(1) @Max(12) Integer month) {
        return lawService.getLawSummaryByYearAndMonth(year, month);
    }
    @GetMapping("/reports/default-filters")
public HijriDefaultResponse getDefaults() {

    IslamicCalendar hijri = new IslamicCalendar();

    return new HijriDefaultResponse(
        hijri.get(Calendar.YEAR),
        hijri.get(Calendar.MONTH) + 1
    );
}

    // File Helper
    private boolean canAccessStaffAttachments() {
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        return authentication != null && authentication.getAuthorities().stream()
                .anyMatch(authority -> "ROLE_ADMIN".equals(authority.getAuthority())
                        || "ROLE_LAW_MANAGER".equals(authority.getAuthority()));
    }

    private ResponseEntity<Resource> redirectToPublicFile(Long id, String language, Long attachmentId, boolean preview) {
        var url = org.springframework.web.util.UriComponentsBuilder
                .fromPath("/api/laws/public/documents/{id}/file")
                .queryParam("preview", preview)
                .queryParamIfPresent("language", java.util.Optional.ofNullable(language))
                .queryParamIfPresent("attachmentId", java.util.Optional.ofNullable(attachmentId));
        return ResponseEntity.status(307)
                .cacheControl(org.springframework.http.CacheControl.noStore())
                .location(url.buildAndExpand(id).encode().toUri()).build();
    }

    @GetMapping("/download_attachment/{id}")
    public ResponseEntity<Resource> downloadAttachment(
            @PathVariable @Positive Long id,
            @RequestParam(required = false) @Size(max = 1024) String language,
            @RequestParam(required = false) @Positive Long attachmentId) {

        if (!canAccessStaffAttachments()) {
            return redirectToPublicFile(id, language, attachmentId, false);
        }
        Resource resource;

        if (attachmentId != null) {
            // Download by attachment ID
            resource = fileStorageService.loadLawAttachmentForLaw(id, attachmentId);
        } else {
            // Download by law ID and language
            resource = fileStorageService.loadLawAttachmentById(id, language);
        }

        // Use application/octet-stream for download
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        org.springframework.http.ContentDisposition.attachment().filename(resource.getFilename(), java.nio.charset.StandardCharsets.UTF_8).build().toString())
                .header("X-Content-Type-Options", "nosniff")
                .header("Cache-Control", "no-store")
                .body(resource);
    }

    @GetMapping("/view_attachment/{id}")
    public ResponseEntity<Resource> viewAttachment(
            @PathVariable @Positive Long id,
            @RequestParam(required = false) @Size(max = 1024) String language,
            @RequestParam(required = false) @Positive Long attachmentId) {

        if (!canAccessStaffAttachments()) {
            return redirectToPublicFile(id, language, attachmentId, true);
        }
        Resource resource;

        if (attachmentId != null) {
            // View by attachment ID
            resource = fileStorageService.loadLawAttachmentForLaw(id, attachmentId);
        } else {
            // View by law ID and language
            resource = fileStorageService.loadLawAttachmentById(id, language);
        }

        // Detect PDF automatically
        MediaType mediaType = MediaType.APPLICATION_PDF;
        String filename = resource.getFilename();
        if (filename != null && !filename.toLowerCase().endsWith(".pdf")) {
            mediaType = MediaType.APPLICATION_OCTET_STREAM;
        }

        return ResponseEntity.ok()
                .contentType(mediaType)
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        org.springframework.http.ContentDisposition.inline().filename(resource.getFilename(), java.nio.charset.StandardCharsets.UTF_8).build().toString())
                .header("X-Content-Type-Options", "nosniff")
                .header("Cache-Control", "no-store")
                .body(resource);
    }

    // New endpoint to get all attachments for a law
    @GetMapping("/{id}/attachments")
    public ResponseEntity<List<AttachmentDTO>> getLawAttachments(@PathVariable @Positive Long id) {
        List<LawAttachment> attachments = lawAttachmentRepository.findByLawId(id);
        List<AttachmentDTO> attachmentDTOs = attachments.stream()
                .map(this::toAttachmentDTO)
                .collect(Collectors.toList());
        return ResponseEntity.ok(attachmentDTOs);
    }


    //new endpoint for hide and show law
     @GetMapping("/public")
public ResponseEntity<PaginatedResponseDTO<LawResponseDTO>> getPublicLaws(
        @RequestParam(defaultValue = "0") int page,
        @RequestParam(defaultValue = "10") int size,
        @RequestParam(defaultValue = "publishDate,desc") String[] sort,
        @RequestParam(required = false) LawType type,
        @RequestParam(required = false) Status status) {
    
    // Match your existing pattern
    Pageable pageable = RequestPages.LAWS.page(page, size, sort);
    
    Page<LawResponseDTO> result = lawService.getPublicLaws(pageable, type, status);
    
    return ResponseEntity.ok(
        new PaginatedResponseDTO<>(
            result.getContent(),
            result.getNumber(),
            result.getSize(),
            result.getTotalElements(),
            result.getTotalPages(),
            result.hasNext(),
            result.hasPrevious()));
}

// NEW: Public search endpoint (without authentication)
@GetMapping("/public/search/byTitle")
public ResponseEntity<List<LawResponseDTO>> searchPublicByTitle(
        @RequestParam @Size(max = 8192) String title,
        @RequestParam(required = false) LawType type,
        @RequestParam(required = false) Status status) {
    
    List<LawResponseDTO> results = lawService.searchPublicByTitle(title, type, status);
    return ResponseEntity.ok(results);
}

//public search by sequence number
@GetMapping("/public/search/by-sequence-number/{sequenceNumber}")
public ResponseEntity<List<LawResponseDTO>> searchPublicBySequenceNumber(
        @PathVariable @PositiveOrZero Long sequenceNumber,
        @RequestParam(required = false) LawType type,
        @RequestParam(required = false) Status status) {
    
    List<LawResponseDTO> results = lawService.searchPublicBySequenceNumber(sequenceNumber, type, status);
    return ResponseEntity.ok(results);
}


// Toggle visibility endpoint (with authentication)
// In LawController.java - Update toggleVisibility
@PatchMapping("/{id}/visibility")
public ResponseEntity<?> toggleVisibility(
        @PathVariable @Positive Long id,
        @RequestParam boolean isPublic) {
    try {
        String actor = SecurityContextHolder.getContext()
                .getAuthentication()
                .getName();
        
        LawDTO updatedLaw = lawService.toggleVisibility(id, isPublic);
        
        // Log the activity
        activityLogService.logActivity(
            "Law",
            id,
            "VISIBILITY_TOGGLE",
            "Law visibility changed to: " + (isPublic ? "PUBLIC" : "HIDDEN"),
            actor);
        
        // Return the updated law with the new isPublic value
        return ResponseEntity.ok(updatedLaw);
        
    } catch (ResourceNotFoundException e) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(Map.of("error", e.getMessage()));
    } catch (Exception e) {
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(Map.of("error", "Failed to update visibility."));
    }
}

    // New endpoint to delete a specific attachment
    @DeleteMapping("/attachments/{attachmentId}")
    public ResponseEntity<?> deleteAttachment(@PathVariable @Positive Long attachmentId) {
        String actor = SecurityContextHolder.getContext()
                .getAuthentication()
                .getName();

        Long lawId = lawService.removeAttachment(attachmentId);

        activityLogService.logActivity(
                "Law",
                lawId,
                "DELETE_ATTACHMENT",
                "Attachment deleted for law ID: " + lawId,
                actor);

        return ResponseEntity.ok(Map.of("message", "Attachment deleted successfully"));
    }



    private AttachmentDTO toAttachmentDTO(LawAttachment attachment) {
        AttachmentDTO dto = new AttachmentDTO();
        dto.setId(attachment.getId());
        dto.setLanguage(attachment.getLanguage());
        dto.setFilePath(attachment.getFilePath());
        dto.setFileName(attachment.getFileName());
        dto.setFileSize(attachment.getFileSize());
        dto.setMimeType(attachment.getMimeType());
        dto.setIsPrimary(attachment.getIsPrimary());
        dto.setVersion(attachment.getVersion());
        dto.setUploadDate(attachment.getUploadDate());
        return dto;
    }
}
