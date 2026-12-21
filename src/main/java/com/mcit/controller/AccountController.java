package com.mcit.controller;
import jakarta.servlet.http.HttpServletRequest;
import com.mcit.security.AuthAbuseFilter;
import com.mcit.security.AuthAbuseGuard;
import com.mcit.dto.CreateUserRequest;
import com.mcit.dto.UserDetailsResponse;
import com.mcit.dto.UserProfileDTO;
import com.mcit.dto.UserResponseDTO;
import com.mcit.entity.User;
import com.mcit.exception.FileStorageException;
import com.mcit.security.AuthSessions;
import com.mcit.security.SessionCookies;
import com.mcit.security.SessionPrincipal;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Transactional;
import com.mcit.jwt.LoginForm;
import com.mcit.repo.UserRepository;
import com.mcit.service.ActivityLogService;
import com.mcit.service.FileStorageService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.Resource;
import org.springframework.core.io.UrlResource;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.net.MalformedURLException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

@RestController
@RequestMapping("/api/auth")
public class AccountController {

    @Autowired
    private UserRepository userRepository;
    @Autowired
    private PasswordEncoder passwordEncoder;
    @Autowired
    private AuthenticationManager authenticationManager;
    @Autowired
    private AuthSessions sessions;
    @Autowired
    private SessionCookies cookies;
    @Autowired
    private FileStorageService fileStorageService;
    @Autowired
    private JavaMailSender mailSender;
    @Autowired
    private ActivityLogService activityLogService;
    @Autowired
    private AuthAbuseGuard abuseGuard;

    private Optional<User> findByUsernameOrEmail(String identifier) {
        Optional<User> userOpt = userRepository.findByUsername(identifier);
        return userOpt.isPresent() ? userOpt : userRepository.findByEmail(identifier);
    }

    @PostMapping("/register")
    public ResponseEntity<?> createUser(
            @AuthenticationPrincipal SessionPrincipal principal,
            @Valid @RequestPart("user") CreateUserRequest request,
                @RequestPart(value = "image", required = false) MultipartFile imageFile) {

        String creatorUsername = principal.getUsername();
        String username = request.username().toLowerCase(Locale.ROOT);
        String email = request.email().toLowerCase(Locale.ROOT);

        // Check username/email uniqueness
        if (userRepository.existsByUsername(username)) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(Map.of("error", "Username already taken", "message", "Please choose another username."));
        }
        if (userRepository.existsByEmail(email)) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(Map.of("error", "Email already taken", "message", "Please choose another email."));
        }

        // Handle profile image
        String profileImagePath;
        if (imageFile != null && !imageFile.isEmpty()) {
            try {
                profileImagePath = fileStorageService.saveProfileImage(imageFile); // use null if userId not yet available
            } catch (FileStorageException ex) {
                return ResponseEntity.badRequest()
                        .body(Map.of("error", ex.getMessage()));
            }
        } else {
            profileImagePath = "profileImages/default.png"; // store relative path
        }

        User user = new User();
        user.setFirstname(request.firstname());
        user.setLastname(request.lastname());
        user.setFathername(request.fathername());
        user.setNid(request.nid());
        user.setPhone(request.phone());
        user.setPosition(request.position());
        user.setRole(request.role());
        user.setIsActive(!Boolean.FALSE.equals(request.isActive()));
        user.setUsername(username);
        user.setEmail(email);
        user.setPassword(passwordEncoder.encode(request.password()));
        user.setProfileImage(profileImagePath);

        User savedUser = userRepository.save(user);

        activityLogService.logActivity(
                "User",
                savedUser.getId(),
                "CREATE",
                "User registered with username: " + savedUser.getUsername(),
                creatorUsername
        );

        return ResponseEntity.ok(UserDetailsResponse.from(savedUser));
    }

    @Transactional
    @PutMapping(value = "/profile", consumes = {"multipart/form-data"})
    public ResponseEntity<UserProfileDTO> updateProfile(
            @AuthenticationPrincipal SessionPrincipal principal,
            @RequestPart(value = "image") MultipartFile imageFile) {

        String identifier = principal.getUsername();
        Optional<User> userOpt = userRepository.findByIdForUpdate(principal.userId());

        if (userOpt.isEmpty()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(null);
        }

        User user = userOpt.get();

        if (imageFile != null && !imageFile.isEmpty()) {
            // Delete old profile image if exists
            if (user.getProfileImage() != null && !user.getProfileImage().endsWith("default.jpg")) {
                fileStorageService.deleteProfileImage(user.getProfileImage().replace("profileImages/", ""));
            }

            try {
                String profileImagePath = fileStorageService.saveProfileImage(imageFile);
                user.setProfileImage(profileImagePath);
            } catch (FileStorageException ex) {
                return ResponseEntity.badRequest()
                        .body((UserProfileDTO) Map.of("error", ex.getMessage()));
            }

        }

        User updatedUser = userRepository.save(user);

        activityLogService.logActivity(
                "User",
                updatedUser.getId(),
                "UPDATE",
                "Profile image updated",
                user.getUsername()
        );

        return ResponseEntity.ok(new UserProfileDTO(updatedUser));
    }

    @GetMapping("/profile/image/{username}")
    public ResponseEntity<Resource> getProfileImage(@PathVariable String username,
            @AuthenticationPrincipal SessionPrincipal caller) {
        boolean ownProfile = caller.getUsername().equals(username);
        if (!ownProfile && caller.getAuthorities().stream()
                .noneMatch(authority -> "ROLE_ADMIN".equals(authority.getAuthority()))) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        Optional<User> userOpt = ownProfile ? userRepository.findById(caller.userId())
                : userRepository.findByUsername(username);
        if (userOpt.isEmpty()) return ResponseEntity.notFound().build();

        String imagePath = userOpt.get().getProfileImage();
        if (imagePath == null || imagePath.isBlank()) return defaultProfileImage();

        Path fullPath = fileStorageService.getProfileImagePath()
                .resolve(Paths.get(imagePath).getFileName())
                .normalize();

        if (!Files.exists(fullPath)) return defaultProfileImage();

        try {
            Resource resource = new UrlResource(fullPath.toUri());

            // Detect media type from extension
            String ext = fullPath.toString().toLowerCase(Locale.ROOT);
            MediaType mediaType = ext.endsWith(".png") ? MediaType.IMAGE_PNG : MediaType.IMAGE_JPEG;

            return ResponseEntity.ok()
                    .contentType(mediaType)
                    .body(resource);

        } catch (MalformedURLException e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).build();
        }
    }

    private ResponseEntity<Resource> defaultProfileImage() {
        String svg = "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 24 24\"><rect width=\"24\" height=\"24\" fill=\"#f9fafb\"/><path fill=\"#9ca3af\" d=\"M12 12c2.21 0 4-1.79 4-4s-1.79-4-4-4-4 1.79-4 4 1.79 4 4 4zm0 2c-2.67 0-8 1.34-8 4v2h16v-2c0-2.66-5.33-4-8-4z\"/></svg>";
        Resource image = new ByteArrayResource(svg.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return ResponseEntity.ok().contentType(MediaType.valueOf("image/svg+xml")).body(image);
    }



    @PostMapping("/authenticate")
    public ResponseEntity<String> authenticateAndGetToken(
            @RequestBody LoginForm loginForm, HttpServletRequest request, HttpServletResponse response) {
        String identifier = loginForm.identifier();
        if (identifier == null || loginForm.password() == null) {
            if (identifier != null && !identifier.isBlank()) {
                logFailedLogin(identifier, null, request);
            }
            return invalidCredentials();
        }

        try (var submitted = abuseGuard.beginLoginIdentifier(identifier)) {
            Optional<User> account = findByUsernameOrEmail(identifier);
            AuthAbuseGuard.LoginAttempt shared;
            try {
                shared = account.map(user -> abuseGuard.beginLogin(user.getId().toString())).orElse(null);
            } catch (AuthAbuseGuard.Throttled ex) {
                // Keep account-wide restrictions invisible across aliases.
                submitted.failed();
                logFailedLogin(identifier, account.map(User::getId).orElse(null), request);
                return invalidCredentials();
            }

            try (shared) {
                try {
                    var authentication = authenticationManager.authenticate(
                            new UsernamePasswordAuthenticationToken(identifier, loginForm.password()));
                    if (authentication.isAuthenticated() && account.isPresent()
                            && Boolean.TRUE.equals(account.get().getIsActive())) {
                        User user = account.get();
                        var grant = sessions.start(user.getId(), user.getPassword());
                        submitted.succeeded();
                        shared.succeeded();
                        activityLogService.logActivity("AUTH", user.getId(), "LOGIN_SUCCESS",
                                "User logged in from IP: " + request.getAttribute(AuthAbuseFilter.CLIENT_IP),
                                user.getUsername());
                        cookies.write(response, grant);
                        return ResponseEntity.noContent().build();
                    }
                } catch (BadCredentialsException ex) {
                    // Use the same response for incorrect passwords and unknown identifiers.
                }

                submitted.failed();
                if (shared != null) {
                    shared.failed();
                }
                logFailedLogin(identifier, account.map(User::getId).orElse(null), request);
                return invalidCredentials();
            }
        }
    }

    private void logFailedLogin(String identifier, Long userId, HttpServletRequest request) {
        // Keep submitted identifiers within the audit column's 255-character limit.
        String username = identifier.replace("\u0000", "");
        if (username.codePointCount(0, username.length()) > 255) {
            username = username.substring(0, username.offsetByCodePoints(0, 255));
        }
        activityLogService.logActivity("AUTH", userId, "LOGIN_FAILED",
                "Failed login attempt from IP: " + request.getAttribute(AuthAbuseFilter.CLIENT_IP),
                username);
    }

    private ResponseEntity<String> invalidCredentials() {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                .body("Invalid username/email or password");
    }

    @GetMapping("/account")
    public UserResponseDTO getAccount(@AuthenticationPrincipal SessionPrincipal principal) {
        User user = userRepository.findById(principal.userId())
                .orElseThrow(() -> new RuntimeException("User not found"));

        return new UserResponseDTO(
                user.getId(),
                user.getFirstname() + " " + user.getLastname(),
                user.getFathername(),
                user.getNid(),
                user.getPhone(),
                user.getEmail(),
                user.getUsername(),
                user.getPosition(),              
                user.getRole().name(),
                user.getIsActive(),
                user.getProfileImage(),
                user.getCreateDate(),
                user.getUpdateDate()
        );
    }


    @Transactional
    @PutMapping("/{id}/toggle-active")
    public ResponseEntity<UserDetailsResponse> toggleUserActive(@PathVariable Long id,
            @AuthenticationPrincipal SessionPrincipal caller) {
        Optional<User> existingUser = userRepository.findByIdForUpdate(id);
        if (existingUser.isEmpty()) {
            return ResponseEntity.notFound().build();
        }

        User user = existingUser.get();
        user.setIsActive(!Boolean.TRUE.equals(user.getIsActive()));
        User updatedUser = userRepository.save(user);

        if (!updatedUser.getIsActive()) {
            sessions.revokeUser(id);
        }
        activityLogService.logActivity("User", updatedUser.getId(), "STATUS_CHANGE",
                updatedUser.getIsActive() ? "User activated" : "User deactivated",
                caller.getUsername());

        return ResponseEntity.ok(UserDetailsResponse.from(updatedUser));
    }
}
