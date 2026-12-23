package com.fossiles.fossilescorebackend.infrastructure.config;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StoreApiKeyInterceptorTest {

    private static final String KEY = "llave-de-prueba";

    private static int statusFor(String configuredKey, String headerValue) {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/public/store/catalog");
        if (headerValue != null) {
            request.addHeader(StoreApiKeyInterceptor.HEADER, headerValue);
        }
        MockHttpServletResponse response = new MockHttpServletResponse();
        boolean allowed = new StoreApiKeyInterceptor(configuredKey).preHandle(request, response, new Object());
        assertEquals(response.getStatus() == 200, allowed);
        return response.getStatus();
    }

    @Test
    void sinLlaveConfiguradaTodoResponde503() {
        assertEquals(503, statusFor("", KEY));
        assertEquals(503, statusFor("   ", null));
        assertEquals(503, statusFor(null, ""));
    }

    @Test
    void llaveAusenteOIncorrectaResponde401() {
        assertEquals(401, statusFor(KEY, null));
        assertEquals(401, statusFor(KEY, ""));
        assertEquals(401, statusFor(KEY, KEY + "x"));
        assertEquals(401, statusFor(KEY, "llave-de-prueb"));
    }

    @Test
    void llaveCorrectaDejaPasar() {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/public/store/orders");
        request.addHeader(StoreApiKeyInterceptor.HEADER, KEY);
        MockHttpServletResponse response = new MockHttpServletResponse();
        assertTrue(new StoreApiKeyInterceptor(KEY).preHandle(request, response, new Object()));
        assertFalse(response.isCommitted());
    }
}
