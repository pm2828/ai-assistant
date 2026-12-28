package com.example.aichatbot.observability;

import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for the request correlation filter: header echo/generation,
 * MDC lifecycle across the chain and sanitising of untrusted client ids.
 */
class RequestLoggingFilterTest {

    private final RequestLoggingFilter filter = new RequestLoggingFilter();

    @AfterEach
    void clearMdc() {
        MDC.clear();
    }

    @Test
    void echoesSafeIncomingRequestIdIntoMdcAndResponseHeader() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/chats");
        request.addHeader(RequestLoggingFilter.REQUEST_ID_HEADER, "client.req-12345678");
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicReference<String> mdcInChain = new AtomicReference<>();
        FilterChain chain = (req, res) -> {
            mdcInChain.set(MDC.get(RequestLoggingFilter.MDC_KEY));
            ((MockHttpServletResponse) res).setStatus(200);
        };

        filter.doFilter(request, response, chain);

        assertThat(mdcInChain.get()).isEqualTo("client.req-12345678");
        assertThat(response.getHeader(RequestLoggingFilter.REQUEST_ID_HEADER)).isEqualTo("client.req-12345678");
        assertThat(MDC.get(RequestLoggingFilter.MDC_KEY)).isNull();
    }

    @Test
    void generatesUuidWhenHeaderIsMissing() throws Exception {
        assertGeneratesNewId(null);
    }

    @Test
    void replacesUnsafeOrTooShortHeaderValuesWithGeneratedId() throws Exception {
        assertGeneratesNewId("short");
        assertGeneratesNewId("has spaces and !!!");
        assertGeneratesNewId("a".repeat(65));
        assertGeneratesNewId("line\nbreak");
    }

    @Test
    void clearsMdcEvenWhenDownstreamThrows() {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/chats");
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain failingChain = (req, res) -> {
            throw new IllegalStateException("boom");
        };

        try {
            filter.doFilter(request, response, failingChain);
        } catch (Exception ex) {
            assertThat(ex).isInstanceOf(IllegalStateException.class);
        }

        assertThat(MDC.get(RequestLoggingFilter.MDC_KEY)).isNull();
        assertThat(response.getHeader(RequestLoggingFilter.REQUEST_ID_HEADER)).isNotNull();
    }

    @Test
    void resolveRequestIdAcceptsMinimumAndMaximumLengths() {
        assertThat(RequestLoggingFilter.resolveRequestId("12345678")).isEqualTo("12345678");
        String max = "a".repeat(64);
        assertThat(RequestLoggingFilter.resolveRequestId(max)).isEqualTo(max);
    }

    private void assertGeneratesNewId(String headerValue) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/health");
        if (headerValue != null) {
            request.addHeader(RequestLoggingFilter.REQUEST_ID_HEADER, headerValue);
        }
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicReference<String> mdcInChain = new AtomicReference<>();
        FilterChain chain = (req, res) -> mdcInChain.set(MDC.get(RequestLoggingFilter.MDC_KEY));

        filter.doFilter(request, response, chain);

        String generated = response.getHeader(RequestLoggingFilter.REQUEST_ID_HEADER);
        assertThat(generated).isNotNull();
        assertThat(UUID.fromString(generated)).isNotNull();
        assertThat(mdcInChain.get()).isEqualTo(generated);
        assertThat(MDC.get(RequestLoggingFilter.MDC_KEY)).isNull();
    }
}
