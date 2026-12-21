package com.mcit.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.mcit.enums.Role;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

public record CreateUserRequest(
        String firstname, String lastname, String fathername, String nid, String phone,
        @NotBlank @Email String email, @NotBlank String username,
        @NotBlank @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) String password,
        @NotNull Role role, String position, Boolean isActive) {
    @Override
    public String toString() {
        return "CreateUserRequest [redacted]";
    }
}
