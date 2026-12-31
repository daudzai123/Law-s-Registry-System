package com.mcit.dto;

import jakarta.validation.constraints.Size;

public record ChangePasswordRequest(
        @Size(max = 65536) String currentPassword,
        @Size(max = 65536) String newPassword,
        @Size(max = 65536) String confirmNewPassword
) {}
