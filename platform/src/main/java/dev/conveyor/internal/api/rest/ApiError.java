package dev.conveyor.internal.api.rest;

import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;

/**
 * The one error shape every endpoint replies with: {@code {"error": code, "message": text}}.
 * {@code error} is a stable code customers can switch on; {@code message} is for humans
 * and may change wording.
 */
record ApiError(String error, String message) {

    static ResponseEntity<ApiError> reply(HttpStatusCode status, String error, String message) {
        return ResponseEntity.status(status).body(new ApiError(error, message));
    }
}
