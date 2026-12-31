package com.mcit.dto;

import jakarta.validation.constraints.Size;

public record ResetPasswordOTPRequest(
        @Size(max = 1024) String email
){}