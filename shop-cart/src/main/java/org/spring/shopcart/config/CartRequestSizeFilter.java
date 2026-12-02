package org.spring.shopcart.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.spring.shopcommon.result.Result;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

@Component
class CartRequestSizeFilter extends OncePerRequestFilter {
    private static final int MAX_BODY_BYTES = 4096;
    private final ObjectMapper json;

    CartRequestSizeFilter(ObjectMapper json) { this.json = json; }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !"POST".equals(request.getMethod()) && !"PUT".equals(request.getMethod());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        byte[] body = request.getContentLengthLong() > MAX_BODY_BYTES ? null
                : request.getInputStream().readNBytes(MAX_BODY_BYTES + 1);
        if (body == null || body.length > MAX_BODY_BYTES) {
            response.setStatus(413);
            response.setContentType("application/json;charset=UTF-8");
            json.writeValue(response.getOutputStream(), Result.fail("REQUEST_TOO_LARGE", "购物车请求体最多 4 KiB"));
            return;
        }
        chain.doFilter(new BufferedRequest(request, body), response);
    }

    private static class BufferedRequest extends HttpServletRequestWrapper {
        private final ServletInputStream body;

        BufferedRequest(HttpServletRequest request, byte[] bytes) {
            super(request);
            var buffer = new ByteArrayInputStream(bytes);
            body = new ServletInputStream() {
                @Override public int read() { return buffer.read(); }
                @Override public int read(byte[] target, int offset, int length) { return buffer.read(target, offset, length); }
                @Override public boolean isFinished() { return buffer.available() == 0; }
                @Override public boolean isReady() { return true; }
                @Override public void setReadListener(ReadListener listener) {
                    throw new IllegalStateException("Cart request reading is synchronous");
                }
            };
        }

        @Override public ServletInputStream getInputStream() { return body; }
        @Override public BufferedReader getReader() { return new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8)); }
    }
}
