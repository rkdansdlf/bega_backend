package com.example.cheerboard.filter;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import java.io.IOException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class CheerPostRequestBodyLimitFilterTest {

    private static final int MAX_BODY_BYTES = 64 * 1024;

    private CheerPostRequestBodyLimitFilter filter;

    @BeforeEach
    void setUp() {
        filter = new CheerPostRequestBodyLimitFilter(new ObjectMapper());
    }

    @Test
    void oversizedCreateRequestWithContentLengthReturns413BeforeChain() throws Exception {
        MockHttpServletRequest request = request("POST", "/api/cheer/posts", MAX_BODY_BYTES + 1);
        MockHttpServletResponse response = new MockHttpServletResponse();
        TrackingFilterChain chain = new TrackingFilterChain();

        filter.doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(413);
        assertThat(response.getContentAsString()).contains("CHEER_POST_PAYLOAD_TOO_LARGE");
        assertThat(chain.called).isFalse();
    }

    @Test
    void oversizedUpdateRequestWithContentLengthReturns413BeforeChain() throws Exception {
        MockHttpServletRequest request = request("PUT", "/api/cheer/posts/123", MAX_BODY_BYTES + 1);
        MockHttpServletResponse response = new MockHttpServletResponse();
        TrackingFilterChain chain = new TrackingFilterChain();

        filter.doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(413);
        assertThat(chain.called).isFalse();
    }

    @Test
    void encodedUpdateIdCannotBypassBodyLimit() throws Exception {
        MockHttpServletRequest request = request("PUT", "/api/cheer/posts/%31", MAX_BODY_BYTES + 1);
        MockHttpServletResponse response = new MockHttpServletResponse();
        TrackingFilterChain chain = new TrackingFilterChain();

        filter.doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(413);
        assertThat(chain.called).isFalse();
    }

    @Test
    void oversizedUnknownLengthBodyReturns413BeforeDownstreamHandlerCompletes() throws Exception {
        MockHttpServletRequest request = unknownLengthRequest("POST", "/api/cheer/posts", MAX_BODY_BYTES + 1);
        MockHttpServletResponse response = new MockHttpServletResponse();
        ReadingFilterChain chain = new ReadingFilterChain();

        filter.doFilter(request, response, chain);

        assertThat(chain.called).isTrue();
        assertThat(chain.controllerReached).isFalse();
        assertThat(response.getStatus()).isEqualTo(413);
        assertThat(response.getContentAsString()).contains("CHEER_POST_PAYLOAD_TOO_LARGE");
    }

    @Test
    void unknownLengthBodyAtLimitPassesToDownstreamHandler() throws Exception {
        MockHttpServletRequest request = unknownLengthRequest("PUT", "/api/cheer/posts/123", MAX_BODY_BYTES);
        MockHttpServletResponse response = new MockHttpServletResponse();
        ReadingFilterChain chain = new ReadingFilterChain();

        filter.doFilter(request, response, chain);

        assertThat(chain.controllerReached).isTrue();
        assertThat(response.getStatus()).isEqualTo(200);
    }

    @Test
    void unrelatedRequestIsNotWrappedOrLimited() throws Exception {
        MockHttpServletRequest request = request("POST", "/api/cheer/posts/123/like", MAX_BODY_BYTES + 1);
        MockHttpServletResponse response = new MockHttpServletResponse();
        TrackingFilterChain chain = new TrackingFilterChain();

        filter.doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(chain.called).isTrue();
        assertThat(chain.request).isSameAs(request);
    }

    private MockHttpServletRequest request(String method, String path, int contentLength) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setMethod(method);
        request.setRequestURI(path);
        request.setContent(new byte[contentLength]);
        return request;
    }

    private MockHttpServletRequest unknownLengthRequest(String method, String path, int contentLength) {
        MockHttpServletRequest request = new MockHttpServletRequest() {
            @Override
            public int getContentLength() {
                return -1;
            }

            @Override
            public long getContentLengthLong() {
                return -1L;
            }
        };
        request.setMethod(method);
        request.setRequestURI(path);
        request.setContent(new byte[contentLength]);
        return request;
    }

    private static class TrackingFilterChain implements FilterChain {

        private boolean called;
        private ServletRequest request;

        @Override
        public void doFilter(ServletRequest request, ServletResponse response) {
            called = true;
            this.request = request;
            ((MockHttpServletResponse) response).setStatus(200);
        }
    }

    private static class ReadingFilterChain implements FilterChain {

        private boolean called;
        private boolean controllerReached;

        @Override
        public void doFilter(ServletRequest request, ServletResponse response) throws IOException {
            called = true;
            request.getInputStream().readAllBytes();
            controllerReached = true;
            ((MockHttpServletResponse) response).setStatus(200);
        }
    }
}
