package com.mcit.dto;

import com.mcit.entity.User;
import com.mcit.enums.Role;

public record UserDetailsResponse(
        Long id, String firstname, String lastname, String fathername, String nid,
        String phone, String email, String username, String position, Role role,
        Boolean isActive, String profileImage, String createDate, String updateDate) {

    public static UserDetailsResponse from(User user) {
        return new UserDetailsResponse(user.getId(), user.getFirstname(), user.getLastname(),
                user.getFathername(), user.getNid(), user.getPhone(), user.getEmail(),
                user.getUsername(), user.getPosition(), user.getRole(), user.getIsActive(),
                user.getProfileImage(), user.getCreateDate(), user.getUpdateDate());
    }
}
