package com.mcit.dto;

import jakarta.validation.constraints.Size;

import com.mcit.enums.Role;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Pattern;

public record UpdateUserRequest(
        @Size(max = 1024) String firstname,
        @Size(max = 1024) String lastname,
        @Size(max = 1024) String fathername,
        @Size(max = 1024) String nid,
        @Size(max = 1024) String phone,
        @Email @Pattern(regexp = ".*\\S.*") @Size(max = 1024) String email,
        @Pattern(regexp = ".*\\S.*") @Size(max = 1024) String username,
        Role role,
        @Size(max = 1024) String position, Boolean isActive) {}
