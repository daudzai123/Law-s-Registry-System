package com.mcit.service;

import com.mcit.dto.ResetPasswordOTPRequest;
import com.mcit.dto.ResetPasswordRequest;
import com.mcit.entity.ForgotPassword;
import com.mcit.entity.User;
import com.mcit.security.AuthSessions;
import com.mcit.security.SessionPrincipal;
import org.springframework.transaction.annotation.Transactional;
import com.mcit.repo.ForgotPasswordRepository;
import com.mcit.repo.UserRepository;
import jakarta.mail.MessagingException;
import jakarta.mail.internet.MimeMessage;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.mail.javamail.JavaMailSender;
import com.mcit.security.AuthAbuseGuard;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.Objects;
import java.util.List;
import java.time.Duration;
import java.security.SecureRandom;
import java.security.MessageDigest;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import com.mcit.jwt.JwtUtilityClass;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.util.HtmlUtils;

@Service
public class ForgotPasswordService {

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private ForgotPasswordRepository forgotPasswordRepository;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private JavaMailSender javaMailSender;

    @Autowired
    private AuthAbuseGuard abuseGuard;

    @Autowired
    private AuthSessions sessions;

    private static final String RECOVERY_RESPONSE = "If the account exists, a code will be sent.";

    @Autowired private JwtUtilityClass credentials;
    @Autowired private AuthAbuseGuard.Policy limits;

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String ALPHABET = "23456789abcdefghijkmnpqrstuvwxyz";
    private static final String VERSION = "v2:";
    private static final Duration LIFETIME = Duration.ofMinutes(5);
    private static final int MAX_TRIES = 5;

    // Serialize issuance and verification on the same row as password changes.
    @Transactional
    public ResponseEntity<String> createOtpCode(ResetPasswordOTPRequest request, SessionPrincipal caller) {
        var response = ResponseEntity.ok(RECOVERY_RESPONSE);
        User user = userRepository.findByIdForUpdate(caller.userId()).orElse(null);
        if (user == null || user.getEmail() == null || !user.getEmail().equals(request.email())
                || sessions.activePrincipal(new JwtUtilityClass.AccessClaims(caller.userId(), caller.sessionId())) == null)
            return response;

        LocalDateTime now = LocalDateTime.now();
        Duration window = limits.resetRequestWindow();
        var recent = challenges(caller, now.minus(window).minus(LIFETIME));
        if (recent.stream().filter(row -> row.getCreatedDate().isAfter(now.minus(window))).count()
                >= limits.resetRequestsPerAccount()) return response;

        recent.forEach(row -> row.setIsUsed(true));
        sessions.discardResets(caller.userId());
        String code = generateOtp();
        var challenge = new ForgotPassword();
        challenge.setUser(user);
        challenge.setCreatedDate(now);
        challenge.setOtpExpirationDate(now.plus(LIFETIME));
        challenge.setIsUsed(false);
        // Allocate the unique database ID without ever persisting the submitted secret.
        challenge.setOtpCode("pending");
        forgotPasswordRepository.saveAndFlush(challenge);
        challenge.setOtpCode(VERSION + digest(challenge, caller, user.getEmail(), code));

        String destination = user.getEmail();
        String first = user.getFirstname(), last = user.getLastname();
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() {
                sendOtpEmail(destination, code, first, last);
            }
        });
        return response;
    }

    private List<ForgotPassword> challenges(SessionPrincipal caller, LocalDateTime since) {
        return forgotPasswordRepository.recentChallenges(caller.userId(), since);
    }

    private String digest(ForgotPassword challenge, SessionPrincipal caller, String email, String code) {
        String address = Base64.getEncoder().encodeToString(email.getBytes(StandardCharsets.UTF_8));
        return credentials.otpHash(
                caller.userId() + ":" + caller.sessionId() + ":" + challenge.getId() + ":" + address + ":" + code);
    }

    @Transactional
    public ResponseEntity<String> requestPasswordReset(String resetToken, ResetPasswordRequest request,
            SessionPrincipal caller) {
        if (request.newPassword() == null || request.newPassword().isBlank()
                || !Objects.equals(request.newPassword(), request.confirmNewPassword())) {
            return ResponseEntity.badRequest().body("The New Password and Confirm New Password don't match");
        }
        if (!sessions.consumeReset(caller, resetToken)) {
            return ResponseEntity.badRequest().body("Invalid or expired token");
        }
        User user = userRepository.findByIdForUpdate(caller.userId()).orElseThrow();
        user.setPassword(passwordEncoder.encode(request.newPassword()));
        userRepository.save(user);
        sessions.revokeUser(caller.userId());
        return ResponseEntity.ok("Password has been reset successfully.");
    }

    @Transactional
    public String validateOtpCode(ResetPasswordRequest request, SessionPrincipal caller) {
        User user = userRepository.findByIdForUpdate(caller.userId()).orElse(null);
        if (user == null || !Boolean.TRUE.equals(user.getIsActive()) || user.getEmail() == null) return null;
        LocalDateTime now = LocalDateTime.now();
        var recent = challenges(caller, now.minus(limits.otpWindow()).minus(LIFETIME));
        if (recent.isEmpty()) return null;
        var challenge = recent.get(0);
        if (!challenge.getOtpCode().startsWith(VERSION) || !Boolean.FALSE.equals(challenge.getIsUsed()) || challenge.getOtpExpirationDate() == null
                || !now.isBefore(challenge.getOtpExpirationDate()) || challenge.getCreatedDate().isAfter(now))
            return null;

        // version:<HMAC hex>[:<attempt epoch millis>...]. Count attempts even on superseded rows.
        long instant = System.currentTimeMillis();
        int attempts = 0;
        for (var row : recent) {
            String[] fields = row.getOtpCode().split(":", -1);
            if (fields.length < 2 || fields.length > MAX_TRIES + 2 || !fields[1].matches("[0-9a-f]{64}"))
                return null;
            for (int i = 2; i < fields.length; i++) {
                if (!fields[i].matches("[0-9]{1,15}")) return null;
                if (Long.parseLong(fields[i]) > instant - limits.otpWindow().toMillis()) attempts++;
            }
        }
        String stored = challenge.getOtpCode();
        String[] parts = stored.split(":");
        if (attempts >= limits.otpPerAccount() || parts.length >= MAX_TRIES + 2) return null;
        challenge.setOtpCode(stored + ":" + instant);
        if (parts.length == MAX_TRIES + 1) challenge.setIsUsed(true);
        String code = request.otpCode();
        if (code == null || !code.matches("[a-z0-9]{6}")) return null;
        String expected = digest(challenge, caller, user.getEmail(), code);
        if (!MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII),
                parts[1].getBytes(StandardCharsets.US_ASCII))) return null;
        String reset = sessions.issueReset(caller);
        if (reset != null) challenge.setIsUsed(true);
        return reset;
    }

    private String generateOtp() {
        var code = new StringBuilder(6);
        for (int i = 0; i < 6; i++) code.append(ALPHABET.charAt(RANDOM.nextInt(ALPHABET.length())));
        return code.toString();
    }

    private void sendOtpEmail(String recipientEmail, String otpCode, String firstName, String lastName) {
        try {
            MimeMessage message = javaMailSender.createMimeMessage();
            MimeMessageHelper helper = new MimeMessageHelper(message, true, "UTF-8");

            helper.setFrom("idreesdaudzai2000@gmail.com");
            helper.setTo(recipientEmail);
            helper.setSubject("Password Reset OTP | Law MIS");

            String body =  "<div style='font-family: Arial, Helvetica, sans-serif; background-color: #f4f6f8; padding: 20px;'>" +
                    "  <div style='max-width: 600px; margin: auto; background-color: #ffffff; padding: 30px; border-radius: 6px;'>" +

                    "    <h2 style='color: #2c3e50; margin-bottom: 20px;'>Password Reset Request</h2>" +

                    "    <p style='font-size: 14px; color: #333;'>Dear <strong>" + HtmlUtils.htmlEscape(firstName + " " + lastName) + "</strong>,</p>" +

                    "    <p style='font-size: 14px; color: #333;'>We received a request to reset your password for your account.</p>" +

                    "    <p style='font-size: 14px; color: #333;'>Please use the following One-Time Password (OTP) to proceed:</p>" +

                    "    <div style='text-align: center; margin: 30px 0;'>" +
                    "      <span style='display: inline-block; font-size: 28px; letter-spacing: 6px; font-weight: bold; color: #000; padding: 12px 24px; border: 1px solid #ccc; border-radius: 4px;'>" +
                    otpCode +
                    "      </span>" +
                    "    </div>" +

                    "    <p style='font-size: 14px; color: #333;'>This OTP is valid for <strong>5 minutes</strong>. For your security, please do not share this code with anyone.</p>" +

                    "    <p style='font-size: 14px; color: #333;'>If you did not request a password reset, please ignore this email.</p>" +

                    "    <hr style='border: none; border-top: 1px solid #e0e0e0; margin: 30px 0;' />" +

                    "    <p style='font-size: 13px; color: #555;'>Regards,<br>" +
                    "    <strong>Law Management System</strong><br>" +
                    "    Ministry of Law and Justice</p>" +

                    "  </div>" +
                    "</div>";

            helper.setText(body, true);
            javaMailSender.send(message);

        } catch (MessagingException | RuntimeException e) {
            abuseGuard.recoveryDeliveryFailed();
        }
    }

}
