package ak.dev.nibras.app.common.exception;

import jakarta.servlet.http.HttpServletRequest;

import java.util.Optional;

/**
 * A feature that wants its {@link AppException} texts translated implements this (BF1; first user: chat). The
 * {@link GlobalExceptionHandler} asks every localizer in order and uses the first answer as the response
 * {@code message}; {@code errorCode} and {@code details} never change, so clients that key on the code are unaffected.
 * Must never throw.
 */
public interface ErrorMessageLocalizer {

    Optional<String> localize(AppException ex, HttpServletRequest request);
}
