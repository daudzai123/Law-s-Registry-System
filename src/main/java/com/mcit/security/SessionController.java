package com.mcit.security;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import com.mcit.jwt.JwtUtilityClass;
import com.mcit.service.ActivityLogService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api")
public class SessionController {
    private final AuthSessions sessions;
    private final SessionCookies cookies;
    private final JwtUtilityClass jwt;
    private final ActivityLogService activity;

    public SessionController(AuthSessions sessions, SessionCookies cookies, JwtUtilityClass jwt, ActivityLogService activity) {
        this.sessions = sessions;
        this.cookies = cookies;
        this.jwt = jwt;
        this.activity = activity;
    }

    @GetMapping("/session")
    public ResponseEntity<Void> verify() {
        return ResponseEntity.noContent().header("Cache-Control", "no-store").build();
    }

    @PostMapping("/session/refresh")
    public ResponseEntity<Void> refresh(HttpServletRequest request, HttpServletResponse response) {
        var rotation = sessions.rotate(SessionCookies.read(request, SessionCookies.REFRESH));
        if (rotation.overlap()) return ResponseEntity.status(HttpStatus.CONFLICT).header("Cache-Control", "no-store").build();
        if (rotation.grant() == null) {
            // No Set-Cookie on rejection, so a stale response cannot overwrite a later successful login.
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).header("Cache-Control", "no-store").build();
        }
        cookies.write(response, rotation.grant());
        return ResponseEntity.noContent().build();
    }

    @PostMapping({"/session/logout", "/auth/logout"})
    public ResponseEntity<Void> logout(HttpServletRequest request, HttpServletResponse response) {
        Long actor = sessions.logout(SessionCookies.read(request, SessionCookies.REFRESH),
                jwt.validateAccessToken(SessionCookies.read(request, SessionCookies.ACCESS)));
        cookies.clear(response);
        if (actor != null) activity.logActivity("User", actor, "LOGOUT", "User logged out", null);
        return ResponseEntity.noContent().build();
    }
}
