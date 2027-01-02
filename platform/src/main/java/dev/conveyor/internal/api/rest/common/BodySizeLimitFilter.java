package dev.conveyor.internal.api.rest.common;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * Rejects bodies over 256 KB with 413 before anything reads them.
 *
 * <p>It runs as a filter, ahead of JSON parsing, so an oversized body is refused without
 * being loaded into memory. Inside the handler it would be too late: Spring has already
 * parsed the whole thing.
 *
 * <p>Limit: it trusts the Content-Length header. A chunked body (no Content-Length) isn't
 * capped here yet; the ingress in front of the api will cap those once it exists.
 */
@Component
class BodySizeLimitFilter extends OncePerRequestFilter {

    static final long MAX_BODY_BYTES = 256 * 1024;

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (request.getContentLengthLong() > MAX_BODY_BYTES) {
            response.setStatus(HttpStatus.CONTENT_TOO_LARGE.value());
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.getWriter().write("""
                    {"error":"payload_too_large","message":"the request body is over 256 KB"}""");
            return;
        }
        chain.doFilter(request, response);
    }
}
