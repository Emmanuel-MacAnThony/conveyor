package dev.conveyor.internal.api.rest.common;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.Locale;

/**
 * Everything that doesn't come back as a Result: errors Spring raises before a handler
 * runs, and real bugs. All of them leave in our one error shape, ApiError, so every caller
 * (customers, the api, agents) parses every error the same way.
 *
 * <p>Shared by the api and the queue. Public so the queue can import it by name without
 * scanning the rest of this package (see QueueApplication).
 */
@RestControllerAdvice
public class ApiErrorHandler {

    private static final Logger LOG = LoggerFactory.getLogger(ApiErrorHandler.class);

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<ApiError> malformedJson(HttpMessageNotReadableException e) {
        return ApiError.reply(HttpStatus.BAD_REQUEST, "malformed_json", "the request body is not valid JSON");
    }

    /**
     * Last resort. Two kinds land here:
     * <ul>
     *   <li>Spring's own request errors (wrong content type, wrong method, unknown path).
     *       They already know their status, so we keep it and only change the shape.</li>
     *   <li>Bugs. 500, logged with the stack trace, and the reply says nothing more than
     *       "internal_error": exception messages can name classes, hosts or data.</li>
     * </ul>
     * Without the first branch, this catch-all would turn a 415 into a 500.
     */
    @ExceptionHandler(Exception.class)
    ResponseEntity<ApiError> unexpected(Exception e) {
        if (e instanceof ErrorResponse spring) {
            return ApiError.reply(spring.getStatusCode(), codeFor(spring), spring.getBody().getDetail());
        }
        LOG.error("unhandled error", e);
        return ApiError.reply(HttpStatus.INTERNAL_SERVER_ERROR, "internal_error", "something went wrong on our side");
    }

    /** 415 → "unsupported_media_type", matching our snake_case error codes. */
    private static String codeFor(ErrorResponse spring) {
        HttpStatus status = HttpStatus.resolve(spring.getStatusCode().value());
        return status == null ? "error" : status.name().toLowerCase(Locale.ROOT);
    }
}
