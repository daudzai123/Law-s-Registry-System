package com.mcit.dto;

import jakarta.validation.constraints.Size;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.mcit.enums.Role;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

public record CreateUserRequest(
        @Size(max = 1024) String firstname,
        @Size(max = 1024) String lastname,
        @Size(max = 1024) String fathername,
        @Size(max = 1024) String nid,
        @Size(max = 1024) String phone,
        @NotBlank @Email @Size(max = 1024) String email, @NotBlank @Size(max = 1024) String username,
        @NotBlank @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) @Size(max = 65536) String password,
        @NotNull Role role,
        @Size(max = 1024) String position, Boolean isActive) {
    @Override
    public String toString() {
        return "CreateUserRequest [redacted]";
    }
}
