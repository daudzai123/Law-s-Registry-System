package com.mcit.exception;

import jakarta.validation.ConstraintViolationException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.MaxUploadSizeExceededException;

import java.util.Map;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.ServletRequestBindingException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.server.ResponseStatusException;

@RestControllerAdvice
public class GlobalExceptionHandler {

    @ExceptionHandler(com.mcit.security.AuthAbuseGuard.Throttled.class)
    public ResponseEntity<Map<String, String>> authenticationThrottled(
            com.mcit.security.AuthAbuseGuard.Throttled exception) {
        return ResponseEntity.status(429)
                .header("Retry-After", Long.toString(exception.retryAfter()))
                .header("Cache-Control", "no-store")
                .body(Map.of("error", exception.message(LocaleContextHolder.getLocale())));
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<Map<String, String>> uploadTooLarge(MaxUploadSizeExceededException exception) {
        return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE)
                .body(Map.of("error", "Upload exceeds the permitted file or request size."));
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<Void> methodNotAllowed(HttpRequestMethodNotSupportedException exception) {
        return ResponseEntity.status(exception.getStatusCode()).headers(exception.getHeaders()).build();
    }

    public static String invalidInput() {
        return switch (LocaleContextHolder.getLocale().getLanguage()) {
            case "ps" -> "ورکړل شوي معلومات سم نه دي. مهرباني وکړئ بیا یې وګورئ.";
            case "fa", "prs", "dr", "da" -> "اطلاعات واردشده درست نیست. لطفاً دوباره بررسی کنید.";
            default -> "Invalid input. Please check the submitted values.";
        };
    }

    private ResponseEntity<Map<String, String>> error(int status, String message) {
        return ResponseEntity.status(status).body(Map.of("error", message, "message", message));
    }

    @ExceptionHandler({MethodArgumentNotValidException.class, ConstraintViolationException.class,
            DataIntegrityViolationException.class, IllegalArgumentException.class,
            HttpMessageNotReadableException.class, ServletRequestBindingException.class,
            MethodArgumentTypeMismatchException.class, java.time.DateTimeException.class})
    public ResponseEntity<Map<String, String>> invalidRequest(Exception ignored) {
        return error(400, invalidInput());
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String, String>> status(ResponseStatusException exception) {
        int code = exception.getStatusCode().value();
        return error(code, code == 400 ? invalidInput() : "Request could not be completed.");
    }

    @ExceptionHandler(ResourceNotFoundException.class)
    public ResponseEntity<Map<String, String>> missing() {
        return error(404, "Resource not found.");
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, String>> failed() {
        return error(500, "Request could not be completed.");
    }
}
