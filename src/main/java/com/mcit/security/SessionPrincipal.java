package com.mcit.security;

import java.util.UUID;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.userdetails.User;

public final class SessionPrincipal extends User {
    private final long userId;
    private final UUID sessionId;

    public SessionPrincipal(long userId, UUID sessionId, String username, String role) {
        super(username, "", AuthorityUtils.createAuthorityList(role));
        this.userId = userId;
        this.sessionId = sessionId;
    }

    public long userId() { return userId; }
    public UUID sessionId() { return sessionId; }
}
