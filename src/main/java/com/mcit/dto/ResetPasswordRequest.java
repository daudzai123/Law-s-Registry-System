package com.mcit.dto;

import jakarta.validation.constraints.Size;

public record ResetPasswordRequest(
        @Size(max = 65536) String newPassword,
        @Size(max = 65536) String confirmNewPassword,
        @Size(max = 1024) String otpCode
) {
    @Override public String toString() { return "Password reset [redacted]"; }
}
