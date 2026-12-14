package com.arenafinder.auth.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.test.util.ReflectionTestUtils;

import com.arenafinder.auth.dto.AuthDTOs.LoginRequest;
import com.arenafinder.auth.dto.AuthDTOs.LoginResponse;
import com.arenafinder.auth.service.AuthService;

class AuthControllerCookieTest {
    @Test
    void loginSetsHttpOnlyCookieAndLogoutClearsIt() {
        AuthService service = mock(AuthService.class);
        LoginRequest request = new LoginRequest();
        when(service.login(request)).thenReturn(
                LoginResponse.of(1L, "jwt-value", "p@arena.com", "P", "PLAYER", 3600_000L));
        AuthController controller = new AuthController(service);
        ReflectionTestUtils.setField(controller, "cookieSecure", false);
        ReflectionTestUtils.setField(controller, "cookieSameSite", "Lax");

        String setCookie = controller.login(request).getHeaders()
                .getFirst(HttpHeaders.SET_COOKIE);
        assertThat(setCookie).contains("af_token=jwt-value")
                .contains("HttpOnly").contains("SameSite=Lax").contains("Path=/");

        String cleared = controller.logout().getHeaders().getFirst(HttpHeaders.SET_COOKIE);
        assertThat(cleared).contains("af_token=").contains("Max-Age=0").contains("HttpOnly");
    }
}
