package com.mcit.service;

import com.mcit.entity.LawAttachment;
import com.mcit.exception.FileStorageException;
import com.mcit.exception.ResourceNotFoundException;
import com.mcit.repo.LawAttachmentRepository;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.PathResource;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;

@Service
public class FileStorageService {

    private final LawAttachmentRepository lawAttachmentRepository;
    @Value("${file.storage.max-bytes:104857600}")
    private long maxBytes = 104857600;

    @Value("${file.storage.base-path}")
    private String basePath;

    @Value("${file.storage.laws-subdir:laws}")
    private String lawsSubdir;

    @Value("${file.storage.profile-subdir:profileImages}")
    private String profileSubdir;

    private Path lawAttachmentLocation;
    private Path profileImageLocation;

    public FileStorageService(LawAttachmentRepository lawAttachmentRepository) {
        this.lawAttachmentRepository = lawAttachmentRepository;
    }

    @PostConstruct
    public void init() {
        this.lawAttachmentLocation = Paths.get(basePath, lawsSubdir).toAbsolutePath().normalize();
        this.profileImageLocation = Paths.get(basePath, profileSubdir).toAbsolutePath().normalize();

        try {
            checkLinks(lawAttachmentLocation);
            checkLinks(profileImageLocation);
            Path root = Paths.get(basePath).toAbsolutePath().normalize();
            if (!lawAttachmentLocation.startsWith(root) || !profileImageLocation.startsWith(root)
                    || lawAttachmentLocation.equals(profileImageLocation)) throw new IOException();
            Files.createDirectories(this.lawAttachmentLocation);
            Files.createDirectories(this.profileImageLocation);
        } catch (Exception ex) {
            throw new FileStorageException("Could not create directories to store files", ex);
        }
    }

    public Path getLawAttachmentPath() {
        return this.lawAttachmentLocation;
    }

    public Path getProfileImagePath() {
        return this.profileImageLocation;
    }

    /** Rebind cached locations after a complete attachment-directory swap. */
    public synchronized void refreshLocations() {
        this.lawAttachmentLocation = Paths.get(basePath, lawsSubdir).toAbsolutePath().normalize();
        this.profileImageLocation = Paths.get(basePath, profileSubdir).toAbsolutePath().normalize();
    }

    public String saveLawAttachment(MultipartFile file) {
        return store(file, false);
    }

    public String saveProfileImage(MultipartFile file) {
        return store(file, true);
    }

    private static final java.util.concurrent.Semaphore PARSERS = new java.util.concurrent.Semaphore(2);

    private String store(MultipartFile file, boolean image) {
        String name = file.getOriginalFilename();
        String ext = StringUtils.getFilenameExtension(name);
        if (ext == null || name.length() > 255 || unsafe(name))
            throw new FileStorageException("Choose a valid filename.");
        ext = ext.toLowerCase(java.util.Locale.ROOT);
        String mime = switch (ext) {
            case "jpg", "jpeg" -> "image/jpeg";
            case "png" -> "image/png";
            case "pdf" -> "application/pdf";
            default -> "";
        };
        if (mime.isEmpty() || image != mime.startsWith("image/") || !mime.equalsIgnoreCase(file.getContentType()))
            throw new FileStorageException(image ? "Choose a JPEG or PNG image." : "Choose a PDF document.");
        if (file.isEmpty() || file.getSize() > maxBytes)
            throw new FileStorageException("File is empty or too large.");
        if (!PARSERS.tryAcquire()) throw new FileStorageException("Upload busy. Please retry.");
        Path temp = null;
        try {
            temp = Files.createTempFile("lawmis-", ".part");
            try (var in = file.getInputStream(); var out = Files.newOutputStream(temp)) {
                byte[] buffer = new byte[16384];
                long total = 0;
                for (int n; (n = in.read(buffer)) != -1;) {
                    if ((total += n) > maxBytes) throw new IOException();
                    out.write(buffer, 0, n);
                }
                if (total != file.getSize()) throw new IOException();
            }
            UploadValidator.check(temp, mime);
            String leaf = java.util.UUID.randomUUID() + "." + ext;
            Path target = resolve(leaf, image);
            // No replacement option. Only remove a partial file created by this attempt.
            boolean created = false;
            try (var out = Files.newOutputStream(target, java.nio.file.StandardOpenOption.CREATE_NEW)) {
                created = true;
                Files.copy(temp, out);
            } catch (IOException e) {
                if (created) Files.deleteIfExists(target);
                throw e;
            }
            return (image ? "profileImages/" : "laws/") + leaf;
        } catch (Exception | StackOverflowError e) {
            throw new FileStorageException("File could not be saved. Check its format, size and content.", e);
        } finally {
            PARSERS.release();
            try {
                if (temp != null) Files.deleteIfExists(temp);
            } catch (IOException e) {
                LOG.warn("Upload temporary file cleanup failed");
            }
        }
    }

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(FileStorageService.class);

    private static boolean unsafe(String name) {
        return name.isBlank() || name.contains("/") || name.contains("\\") || name.contains(":")
                || name.equals(".") || name.equals("..") || name.chars().anyMatch(Character::isISOControl);
    }

    private static void checkLinks(Path path) throws IOException {
        for (Path p = path; p != null; p = p.getParent()) {
            if (Files.isSymbolicLink(p)) throw new IOException();
        }
    }

    private Path resolve(String stored, boolean image) throws IOException {
        Path folder = image ? profileImageLocation : lawAttachmentLocation;
        String prefix = image ? "profileImages/" : "laws/";
        String leaf = stored.startsWith(prefix) ? stored.substring(prefix.length()) : stored;
        for (String part : leaf.split("/", -1)) {
            if (unsafe(part)) throw new IOException();
        }
        Path file = folder.resolve(leaf);
        checkLinks(file);
        if (!file.getParent().toRealPath().equals(file.getParent())) throw new IOException();
        return file;
    }

    public Path readable(String stored, boolean image) {
        try {
            Path path = resolve(stored, image);
            if (Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS) && Files.isReadable(path)
                    && path.toRealPath().equals(path))
                return path;
            LOG.warn("Missing or incompatible {} reference", image ? "profile" : "law");
        } catch (Exception ignored) {
            LOG.warn("Blocked unsafe or inaccessible {} reference", image ? "profile" : "law");
        }
        throw new ResourceNotFoundException("File unavailable");
    }

    public Resource loadLawAttachmentById(Long lawId, String language) {
        List<LawAttachment> attachments;

        if (language != null && !language.isEmpty()) {
            attachments = lawAttachmentRepository.findByLawIdAndLanguage(lawId, language);
        } else {
            var primaryAttachment = lawAttachmentRepository.findByLawIdAndIsPrimaryTrue(lawId);
            attachments = primaryAttachment.map(List::of)
                    .orElseGet(() -> lawAttachmentRepository.findByLawId(lawId));
        }

        if (attachments.isEmpty()) {
            throw new ResourceNotFoundException("No attachment found for law id: " + lawId + " with language: " + language);
        }

        return loadAttachmentFile(attachments.get(0));
    }

    public Resource loadLawAttachmentByAttachmentId(Long attachmentId) {
        LawAttachment attachment = lawAttachmentRepository.findById(attachmentId)
                .orElseThrow(() -> new ResourceNotFoundException("Attachment not found with id: " + attachmentId));
        return loadAttachmentFile(attachment);
    }

    public Resource loadLawAttachmentForLaw(Long lawId, Long attachmentId) {
        LawAttachment attachment = lawAttachmentRepository.findByIdAndLawId(attachmentId, lawId)
                .orElseThrow(() -> new ResourceNotFoundException("Attachment not found for this law"));
        return loadAttachmentFile(attachment);
    }

    private Resource loadAttachmentFile(LawAttachment attachment) {

        String attachmentPath = attachment.getFilePath();

        if (attachmentPath == null || attachmentPath.isBlank()) {
            throw new ResourceNotFoundException("No file path found for attachment id: " + attachment.getId());
        }

        return new PathResource(readable(attachmentPath, false)) {
            @Override public String getFilename() {
                String name = attachment.getFileName();
                return name == null || unsafe(name) ? super.getFilename() : name;
            }
        };
    }

    public Resource loadLawAttachmentById(Long lawId) {
        return loadLawAttachmentById(lawId, null);
    }

    public String getFormattedFileSize(String filePath, boolean isProfileImage) {
        Long size = getFileSizeInBytes(filePath, isProfileImage);

        if (size == null) {
            return null;
        }

        double sizeInMB = size / (1024.0 * 1024.0);
        return String.format("%.2f MB", sizeInMB);
    }

    public String getFormattedFileSize(LawAttachment attachment) {
        if (attachment == null || attachment.getFilePath() == null) {
            return null;
        }

        return getFormattedFileSize(attachment.getFilePath(), false);
    }

    public String getTotalFormattedFileSizeForLaw(Long lawId) {
        List<LawAttachment> attachments = lawAttachmentRepository.findByLawId(lawId);

        if (attachments.isEmpty()) {
            return null;
        }

        long totalSize = 0;

        for (LawAttachment attachment : attachments) {
            Long size = getFileSizeInBytes(attachment.getFilePath(), false);
            if (size != null) {
                totalSize += size;
            }
        }

        if (totalSize > 0) {
            double sizeInMB = totalSize / (1024.0 * 1024.0);
            return String.format("%.2f MB", sizeInMB);
        }

        return null;
    }

    public Long getFileSizeInBytes(String filePath, boolean isProfileImage) {
        try {
            return Files.size(readable(filePath, isProfileImage));
        } catch (IOException | ResourceNotFoundException e) {
            return null;
        }
    }

    public Long getFileSizeInBytes(LawAttachment attachment) {
        if (attachment == null || attachment.getFilePath() == null) {
            return null;
        }

        return getFileSizeInBytes(attachment.getFilePath(), false);
    }

    public boolean fileExists(String filePath, boolean isProfileImage) {
        return getFileSizeInBytes(filePath, isProfileImage) != null;
    }

    public long getLawAttachmentRecordCount() {
        return lawAttachmentRepository.count();
    }

    /** Check references without treating an already missing file as database corruption. */
    public List<String> findMissingLawAttachmentFiles(Path stagedAttachmentRoot, long expectedRecordCount) {
        List<LawAttachment> records = lawAttachmentRepository.findAll();
        if (records.size() != expectedRecordCount) {
            throw new FileStorageException("Restored attachment record count does not match the backup manifest.");
        }
        Path root = stagedAttachmentRoot.toAbsolutePath().normalize();
        java.util.Set<String> missing = new java.util.LinkedHashSet<>();
        for (LawAttachment attachment : records) {
            String storedPath = attachment.getFilePath();
            if (storedPath == null || storedPath.isBlank()) {
                missing.add("Attachment record " + attachment.getId() + " has an empty file path");
                continue;
            }
            String relative = storedPath.replace('\\', '/');
            Path candidate;
            try {
                candidate = root.resolve(relative).normalize();
            } catch (java.nio.file.InvalidPathException e) {
                throw new FileStorageException("Invalid attachment path: " + storedPath);
            }
            if (relative.matches("^[A-Za-z]:.*") || !candidate.startsWith(root)) {
                throw new FileStorageException("Unsafe attachment path: " + storedPath);
            }
            if (!Files.isRegularFile(candidate) || !Files.isReadable(candidate)) missing.add(relative);
        }
        return List.copyOf(missing);
    }

    /** Strict validation is retained for callers that explicitly require every attachment. */
    public void validateLawAttachmentFiles(Path stagedAttachmentRoot, long expectedRecordCount) {
        List<String> missing = findMissingLawAttachmentFiles(stagedAttachmentRoot, expectedRecordCount);
        if (!missing.isEmpty()) throw new FileStorageException("Restored attachment is missing: " + missing.get(0));
    }
}
