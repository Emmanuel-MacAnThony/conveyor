package dev.conveyor.internal.api.rest.common;

import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;

/**
 * The one error shape every REST endpoint replies with, public api and queue alike:
 * {@code {"error": code, "message": text}}. {@code error} is a stable code callers can
 * switch on; {@code message} is for humans and may change wording.
 *
 * <p>Shared so both services fail the same way: an agent or the api's queue client parses
 * a queue error exactly like a customer parses an api error.
 */
public record ApiError(String error, String message) {

    public static ResponseEntity<ApiError> reply(HttpStatusCode status, String error, String message) {
        return ResponseEntity.status(status).body(new ApiError(error, message));
    }
}
