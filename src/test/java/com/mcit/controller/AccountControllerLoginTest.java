package com.mcit.controller;

import com.mcit.entity.User;
import com.mcit.jwt.LoginForm;
import com.mcit.repo.UserRepository;
import com.mcit.security.AuthAbuseFilter;
import com.mcit.security.AuthAbuseGuard;
import com.mcit.service.ActivityLogService;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AccountControllerLoginTest {
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void logsSubmittedIdentifierForRejectedCredentials(boolean accountExists) {
        var controller = new AccountController();
        var users = mock(UserRepository.class);
        var authentication = mock(AuthenticationManager.class);
        var guard = mock(AuthAbuseGuard.class);
        var activity = mock(ActivityLogService.class);
        ReflectionTestUtils.setField(controller, "userRepository", users);
        ReflectionTestUtils.setField(controller, "authenticationManager", authentication);
        ReflectionTestUtils.setField(controller, "abuseGuard", guard);
        ReflectionTestUtils.setField(controller, "activityLogService", activity);

        String identifier = "entered@example.com";
        Long accountId = accountExists ? 42L : null;
        when(users.findByUsername(identifier)).thenReturn(Optional.empty());
        if (accountExists) {
            var account = new User();
            account.setId(accountId);
            account.setUsername("registeredUsername");
            when(users.findByEmail(identifier)).thenReturn(Optional.of(account));
            when(guard.beginLogin(accountId.toString())).thenReturn(mock(AuthAbuseGuard.LoginAttempt.class));
        } else {
            when(users.findByEmail(identifier)).thenReturn(Optional.empty());
        }
        when(guard.beginLoginIdentifier(identifier)).thenReturn(mock(AuthAbuseGuard.LoginAttempt.class));
        when(authentication.authenticate(any())).thenThrow(new BadCredentialsException("Invalid credentials"));
        var request = new MockHttpServletRequest();
        request.setAttribute(AuthAbuseFilter.CLIENT_IP, "192.0.2.1");

        var response = controller.authenticateAndGetToken(
                new LoginForm(identifier, "incorrect"), request, new MockHttpServletResponse());

        assertEquals(401, response.getStatusCode().value());
        verify(activity).logActivity("AUTH", accountId, "LOGIN_FAILED",
                "Failed login attempt from IP: 192.0.2.1", identifier);
    }
}
