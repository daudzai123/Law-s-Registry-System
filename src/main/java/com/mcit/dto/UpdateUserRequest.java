package com.mcit.dto;

import com.mcit.enums.Role;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Pattern;

public record UpdateUserRequest(
        String firstname, String lastname, String fathername, String nid, String phone,
        @Email @Pattern(regexp = ".*\\S.*") String email,
        @Pattern(regexp = ".*\\S.*") String username,
        Role role, String position, Boolean isActive) {}
