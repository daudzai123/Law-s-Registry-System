package com.mcit.controller;

import com.mcit.security.AuthAbuseGuard;
import com.mcit.security.AuthSessions;
import com.mcit.security.SessionCookies;
import com.mcit.security.SessionPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.transaction.annotation.Transactional;
import com.mcit.dto.*;
import com.mcit.entity.User;
import com.mcit.enums.Role;
import com.mcit.exception.ResourceNotFoundException;
import com.mcit.repo.ForgotPasswordRepository;
import com.mcit.repo.UserRepository;
import com.mcit.service.ActivityLogService;
import com.mcit.service.FileStorageService;
import com.mcit.service.ForgotPasswordService;
import com.mcit.service.MyUserDetailService;
import jakarta.validation.Valid;
import org.springframework.data.domain.Page;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.*;
import java.util.stream.Collectors;

@RestController
@RequestMapping("/api/users")
public class UserController {
    @org.springframework.beans.factory.annotation.Autowired
    private AuthAbuseGuard abuseGuard;
    @org.springframework.beans.factory.annotation.Autowired
    private AuthSessions sessions;
    @org.springframework.beans.factory.annotation.Autowired
    private SessionCookies cookies;

    private final UserRepository userRepository;
    private final MyUserDetailService myUserDetailService;
    private final ForgotPasswordService forgotPasswordService;
    private final FileStorageService fileStorageService;
    private final ActivityLogService activityLogService;

    public UserController(UserRepository userRepository, MyUserDetailService myUserDetailService, ForgotPasswordRepository forgotPasswordRepository, ForgotPasswordService forgotPasswordService, FileStorageService fileStorageService, ActivityLogService activityLogService) {
        this.userRepository = userRepository;
        this.myUserDetailService = myUserDetailService;
        this.forgotPasswordService = forgotPasswordService;
        this.fileStorageService = fileStorageService;
        this.activityLogService = activityLogService;
    }

    @Transactional
    @PatchMapping("/{id}")
    public ResponseEntity<UserDetailsResponse> updateUser(
            @PathVariable Long id,
            @Valid @RequestBody UpdateUserRequest updates,
            @AuthenticationPrincipal SessionPrincipal caller
    ) {
        User user = userRepository.findByIdForUpdate(id)
                .orElseThrow(() -> new ResourceNotFoundException("User not found with id: " + id));

        boolean roleChanged = updates.role() != null && updates.role() != user.getRole();
        if (updates.firstname() != null) user.setFirstname(updates.firstname());
        if (updates.lastname() != null) user.setLastname(updates.lastname());
        if (updates.fathername() != null) user.setFathername(updates.fathername());
        if (updates.nid() != null) user.setNid(updates.nid());
        if (updates.phone() != null) user.setPhone(updates.phone());
        if (updates.position() != null) user.setPosition(updates.position());
        if (updates.username() != null) user.setUsername(updates.username().toLowerCase(Locale.ROOT));
        if (updates.email() != null) user.setEmail(updates.email().toLowerCase(Locale.ROOT));
        if (updates.role() != null) user.setRole(updates.role());
        if (updates.isActive() != null) user.setIsActive(updates.isActive());

        User updatedUser = userRepository.save(user);
        if (roleChanged || !Boolean.TRUE.equals(updatedUser.getIsActive())) {
            sessions.revokeUser(id);
        }

        activityLogService.logActivity("User", updatedUser.getId(), "UPDATE",
                "User updated: " + updatedUser.getUsername(), caller.getUsername());
        return ResponseEntity.ok(UserDetailsResponse.from(updatedUser));
    }

    @GetMapping("/{id}")
    public ResponseEntity<UserDetailsResponse> getUserById(@PathVariable Long id) {
        return ResponseEntity.of(userRepository.findById(id).map(UserDetailsResponse::from));
    }

    // Pagination and Search endpoints
    @GetMapping
    public ResponseEntity<PaginatedResponseDTO<UserResponseDTO>> getUsersPaginated(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "10") int size,
            @RequestParam(defaultValue = "id,asc") String[] sort,
            @RequestParam(required = false) String username,
            @RequestParam(required = false) Role role
    ) {
        Page<User> result = myUserDetailService.getUsersPaginated(page, size, sort, username, role);

        List<UserResponseDTO> users = result.getContent()
                .stream()
                .map(this::mapToUserDTO)
                .toList();

        return ResponseEntity.ok(
                new PaginatedResponseDTO<>(
                        users,
                        result.getNumber(),
                        result.getSize(),
                        result.getTotalElements(),
                        result.getTotalPages(),
                        result.hasNext(),
                        result.hasPrevious()
                )
        );
    }

    private UserResponseDTO mapToUserDTO(User user) {
        return new UserResponseDTO(
                user.getId(),
                user.getFirstname() + " " + user.getLastname(), // ✅ fullName
                user.getFathername(),
                user.getNid(),
                user.getPhone(),
                user.getEmail(),
                user.getUsername(),
                user.getPosition(),
                user.getRole().name(),     // ✅ enum → String
                user.getIsActive(),
                user.getProfileImage(),
                user.getCreateDate(),
                user.getUpdateDate()
        );
    }

    @GetMapping("/sorted")
    public Page<UserDetailsResponse> getUsersSorted(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "5") int size,
            @RequestParam(defaultValue = "id") String sortBy) {
        return myUserDetailService.getUsersSorted(page, size, sortBy).map(UserDetailsResponse::from);
    }

    @GetMapping("/search")
    public List<UserDetailsResponse> searchUsers(@RequestParam String username) {
        return Collections.singletonList(UserDetailsResponse.from(myUserDetailService.findByUsername(username)));
    }

    @GetMapping("/search-paginated")
    public Page<UserDetailsResponse> searchUsersPaginated(
            @RequestParam String username,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "5") int size,
            @RequestParam(defaultValue = "id") String sortBy) {
        return myUserDetailService.searchUsersPaginated(username, page, size, sortBy).map(UserDetailsResponse::from);
    }


    @DeleteMapping("/{id}")
    public ResponseEntity<Void> deleteUser(
            @PathVariable Long id,
            @AuthenticationPrincipal SessionPrincipal caller
    ) {
        User user = userRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException(
                        "User not found with id: " + id));

        if (user.getProfileImage() != null && !user.getProfileImage().isBlank()) {
            String fileName = user.getProfileImage().replace("profileImages/", "");
            fileStorageService.deleteProfileImage(fileName);
        }

        userRepository.delete(user);

        // ✅ ACTIVITY LOG
        activityLogService.logActivity(
                "User",
                user.getId(),
                "DELETE",
                "User deleted: " + user.getUsername(),
                caller.getUsername()
        );

        return ResponseEntity.noContent().build();
    }

    // endpoint for getting roles enum
    @GetMapping("/enums/roles")
    public ResponseEntity<List<Map<String, String>>> getRoles() {
        List<Map<String, String>> roles = Arrays.stream(Role.values())
                .map(role -> Map.of("name", role.getDisplayName(), "value", role.name()))
                .collect(Collectors.toList());

        return ResponseEntity.ok(roles);
    }

    @PostMapping("/validate-otp-code")
    public ResponseEntity<String> validateOtpCode(@Valid @RequestBody ResetPasswordRequest request,
            @AuthenticationPrincipal SessionPrincipal caller, HttpServletResponse response) {
        abuseGuard.checkRecoveryAccount(AuthAbuseGuard.Operation.OTP, "account:" + caller.userId());
        String token = forgotPasswordService.validateOtpCode(request, caller);
        if (token == null) return ResponseEntity.badRequest().body("Invalid OTP code");
        cookies.writeReset(response, token);
        return ResponseEntity.ok("OTP validated.");
    }

    @PostMapping("/reset-password")
    public ResponseEntity<String> requestPasswordReset(@Valid @RequestBody ResetPasswordRequest request,
            @AuthenticationPrincipal SessionPrincipal caller, HttpServletRequest servletRequest,
            HttpServletResponse response) {
        abuseGuard.checkRecoveryAccount(AuthAbuseGuard.Operation.RESET_COMPLETE, "account:" + caller.userId());
        var result = forgotPasswordService.requestPasswordReset(cookies.readReset(servletRequest), request, caller);
        if (result.getStatusCode().is2xxSuccessful()) cookies.clear(response);
        return result;
    }

    @PostMapping("/forgot-password")
    public ResponseEntity<String> createAndSendOtpCodeToEmail(@Valid @RequestBody ResetPasswordOTPRequest request,
            @AuthenticationPrincipal SessionPrincipal caller) {
        abuseGuard.checkRecoveryAccount(AuthAbuseGuard.Operation.RESET_REQUEST, "account:" + caller.userId());
        abuseGuard.checkRecoveryAccount(AuthAbuseGuard.Operation.RESET_REQUEST,
                "target:" + abuseGuard.submittedKey(request.email()));
        return forgotPasswordService.createOtpCode(request, caller.userId());
    }

    @PutMapping("/change-password")
    public ResponseEntity<String> changePassword(
            @RequestBody ChangePasswordRequest request,
            @AuthenticationPrincipal SessionPrincipal userDetails, HttpServletResponse response
    ) {
        myUserDetailService.changePassword(userDetails.userId(), request);
        cookies.clear(response);

        activityLogService.logActivity(
                "User",
                null,
                "CHANGE_PASSWORD",
                "Password changed",
                userDetails.getUsername()
        );

        return ResponseEntity.ok("Password changed successfully.");
    }

    @GetMapping("/count-user-status")
    public ResponseEntity<Map<String, Long>> getUserStats() {
        long activeCount = userRepository.countByIsActiveTrue();
        long inactiveCount = userRepository.countByIsActiveFalse();
        long totalCount = userRepository.count(); // built-in method

        Map<String, Long> stats = Map.of(
                "activeUsers", activeCount,
                "inactiveUsers", inactiveCount,
                "totalUsers", totalCount
        );

        return ResponseEntity.ok(stats);
    }

}
