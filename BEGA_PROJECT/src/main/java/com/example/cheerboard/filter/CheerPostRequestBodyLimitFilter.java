package com.example.cheerboard.filter;

import com.example.cheerboard.exception.CheerPostPayloadTooLargeException;
import com.example.common.dto.ApiResponse;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
@RequiredArgsConstructor
public class CheerPostRequestBodyLimitFilter extends OncePerRequestFilter {

    public static final long MAX_BODY_BYTES = 64L * 1024L;

    private final ObjectMapper objectMapper;

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {
        if (!isCheerPostWriteRequest(request)) {
            filterChain.doFilter(request, response);
            return;
        }

        long contentLength = request.getContentLengthLong();
        if (contentLength > MAX_BODY_BYTES) {
            writePayloadTooLarge(response);
            return;
        }

        try {
            filterChain.doFilter(new LimitedBodyHttpServletRequest(request, MAX_BODY_BYTES), response);
        } catch (CheerPostPayloadTooLargeException exception) {
            if (response.isCommitted()) {
                throw exception;
            }
            writePayloadTooLarge(response);
        } catch (ServletException exception) {
            CheerPostPayloadTooLargeException payloadTooLarge = findPayloadTooLarge(exception);
            if (payloadTooLarge == null || response.isCommitted()) {
                throw exception;
            }
            writePayloadTooLarge(response);
        }
    }

    private boolean isCheerPostWriteRequest(HttpServletRequest request) {
        String path = resolveApplicationPath(request);
        if ("POST".equalsIgnoreCase(request.getMethod()) && "/api/cheer/posts".equals(path)) {
            return true;
        }
        if (!"PUT".equalsIgnoreCase(request.getMethod()) || path == null
                || !path.startsWith("/api/cheer/posts/")) {
            return false;
        }

        String postId = path.substring("/api/cheer/posts/".length());
        int end = postId.length();
        while (end > 0 && postId.charAt(end - 1) == '/') {
            end--;
        }
        postId = postId.substring(0, end);
        return !postId.isBlank() && postId.indexOf('/') < 0;
    }

    private String resolveApplicationPath(HttpServletRequest request) {
        String requestUri = request.getRequestURI();
        if (requestUri == null) {
            return null;
        }

        String contextPath = request.getContextPath();
        if (contextPath != null && !contextPath.isBlank() && requestUri.startsWith(contextPath)) {
            String path = requestUri.substring(contextPath.length());
            return path.isEmpty() ? "/" : path;
        }
        return requestUri;
    }

    private void writePayloadTooLarge(HttpServletResponse response) throws IOException {
        response.setStatus(HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        objectMapper.writeValue(response.getWriter(), ApiResponse.error(
                CheerPostPayloadTooLargeException.ERROR_CODE,
                "응원 게시글 요청 본문이 64KiB를 초과했습니다.",
                Map.of("maxBytes", MAX_BODY_BYTES)));
    }

    private CheerPostPayloadTooLargeException findPayloadTooLarge(Throwable throwable) {
        Throwable current = throwable;
        while (current != null) {
            if (current instanceof CheerPostPayloadTooLargeException payloadTooLarge) {
                return payloadTooLarge;
            }
            current = current.getCause();
        }
        return null;
    }

    private static class LimitedBodyHttpServletRequest extends HttpServletRequestWrapper {

        private final long maxBytes;
        private ServletInputStream inputStream;
        private BufferedReader reader;

        private LimitedBodyHttpServletRequest(HttpServletRequest request, long maxBytes) {
            super(request);
            this.maxBytes = maxBytes;
        }

        @Override
        public ServletInputStream getInputStream() throws IOException {
            if (reader != null) {
                throw new IllegalStateException("getReader() has already been called for this request");
            }
            if (inputStream == null) {
                inputStream = new LimitedServletInputStream(super.getInputStream(), maxBytes);
            }
            return inputStream;
        }

        @Override
        public BufferedReader getReader() throws IOException {
            if (reader == null) {
                if (inputStream != null) {
                    throw new IllegalStateException("getInputStream() has already been called for this request");
                }
                inputStream = new LimitedServletInputStream(super.getInputStream(), maxBytes);
                reader = new BufferedReader(new InputStreamReader(inputStream, resolveCharset()));
            }
            return reader;
        }

        private Charset resolveCharset() {
            String encoding = getCharacterEncoding();
            return encoding == null || encoding.isBlank() ? StandardCharsets.UTF_8 : Charset.forName(encoding);
        }
    }

    private static class LimitedServletInputStream extends ServletInputStream {

        private final ServletInputStream delegate;
        private final long maxBytes;
        private long bytesRead;

        private LimitedServletInputStream(ServletInputStream delegate, long maxBytes) {
            this.delegate = delegate;
            this.maxBytes = maxBytes;
        }

        @Override
        public int read() throws IOException {
            int value = delegate.read();
            if (value != -1) {
                recordBytes(1);
            }
            return value;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            if (length == 0) {
                return 0;
            }
            int boundedLength = (int) Math.min(length, maxBytes - bytesRead + 1);
            int read = delegate.read(buffer, offset, boundedLength);
            if (read > 0) {
                recordBytes(read);
            }
            return read;
        }

        @Override
        public int readLine(byte[] buffer, int offset, int length) throws IOException {
            if (length == 0) {
                return 0;
            }
            int boundedLength = (int) Math.min(length, maxBytes - bytesRead + 1);
            int read = delegate.readLine(buffer, offset, boundedLength);
            if (read > 0) {
                recordBytes(read);
            }
            return read;
        }

        @Override
        public boolean isFinished() {
            return delegate.isFinished();
        }

        @Override
        public boolean isReady() {
            return delegate.isReady();
        }

        @Override
        public void setReadListener(ReadListener readListener) {
            delegate.setReadListener(readListener);
        }

        private void recordBytes(long read) {
            bytesRead += read;
            if (bytesRead > maxBytes) {
                throw new CheerPostPayloadTooLargeException(maxBytes);
            }
        }
    }
}
