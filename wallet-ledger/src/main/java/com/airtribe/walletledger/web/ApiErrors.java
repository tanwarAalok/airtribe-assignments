package com.airtribe.walletledger.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.io.IOException;
import java.util.UUID;

/** One error shape everywhere: {"code": ..., "message": ..., "request_id": ...}. */
@RestControllerAdvice
public class ApiErrors {
    private static final Logger log = LoggerFactory.getLogger(ApiErrors.class);
    private static final String ATTR = "requestId";

    public record ErrorBody(String code, String message, String requestId) {}

    public static String requestId() {
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes a) {
            Object id = a.getRequest().getAttribute(ATTR);
            if (id != null) return id.toString();
        }
        return UUID.randomUUID().toString();
    }

    public static ErrorBody body(ApiException e) {
        return new ErrorBody(e.code, e.getMessage(), requestId());
    }

    @ExceptionHandler(ApiException.class)
    ResponseEntity<ErrorBody> api(ApiException e) {
        return ResponseEntity.status(e.status).body(body(e));
    }

    @ExceptionHandler(NoResourceFoundException.class)
    ResponseEntity<ErrorBody> noRoute(NoResourceFoundException e) {
        return ResponseEntity.status(404).body(new ErrorBody("NOT_FOUND", "no such endpoint", requestId()));
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<ErrorBody> unexpected(Exception e) {
        log.error("unhandled error", e);
        return ResponseEntity.status(500).body(new ErrorBody("INTERNAL", "unexpected error", requestId()));
    }

    /** Gives every request an id (client-supplied X-Request-Id or a new UUID), echoed in the response. */
    @Component
    static class RequestIdFilter extends OncePerRequestFilter {
        @Override
        protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
                throws ServletException, IOException {
            String id = req.getHeader("X-Request-Id");
            if (id == null || id.isBlank() || id.length() > 100) id = UUID.randomUUID().toString();
            req.setAttribute(ATTR, id);
            res.setHeader("X-Request-Id", id);
            chain.doFilter(req, res);
        }
    }
}
