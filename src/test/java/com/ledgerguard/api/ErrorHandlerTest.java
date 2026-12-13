package com.ledgerguard.api;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.servlet.RequestDispatcher;
import java.lang.reflect.Method;
import java.sql.SQLException;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.method.annotation.ExceptionHandlerMethodResolver;

/**
 * Error cases that cannot be produced through the running application on demand: an unexpected exception,
 * lock and connection failures, and errors routed to /error by the servlet container.
 */
class ErrorHandlerTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    @Test
    void unexpectedException_500_revealsNothing() {
        ResponseEntity<ApiError> r = handler.other(new DataIntegrityViolationException(
                "ERROR: duplicate key value violates unique constraint \"secret_table_pkey\" SELECT * FROM secret_table"));

        assertThat(r.getStatusCode().value()).isEqualTo(500);
        assertThat(r.getBody()).isEqualTo(new ApiError(ErrorCode.INTERNAL_ERROR, "An unexpected error occurred.", Map.of()));
        assertThat(r.getBody().toString()).doesNotContain("secret");
    }

    @Test
    void lockTimeout_503_retryLater_withRetryAfter() {
        SQLException lockTimeout = new SQLException("ERROR: canceling statement due to lock timeout", "55P03");
        ResponseEntity<ApiError> r = handler.other(new UncategorizedSQLException("lock", "SELECT ...", lockTimeout));

        assertThat(r.getStatusCode().value()).isEqualTo(503);
        assertThat(r.getBody().code()).isEqualTo(ErrorCode.RETRY_LATER);
        assertThat(r.getHeaders().getFirst("Retry-After")).isEqualTo("1");
        assertThat(r.getBody().details()).isEmpty();
    }

    @Test
    void noConnection_503_databaseUnavailable() {
        for (Exception e : new Exception[] {
                new CannotCreateTransactionException("Could not open JDBC Connection for transaction"),
                new CannotGetJdbcConnectionException("Failed to obtain JDBC Connection")}) {
            ResponseEntity<ApiError> r = handler.databaseUnavailable(e);
            assertThat(r.getStatusCode().value()).isEqualTo(503);
            assertThat(r.getBody()).isEqualTo(new ApiError(ErrorCode.DATABASE_UNAVAILABLE,
                    "The database is unavailable. Try again later.", Map.of()));
        }
    }

    @Test
    void clientGone_isRoutedToItsOwnHandler_notToTheCatchAll() {
        // Spring MVC picks the handler the same way: a disconnected client must not reach other(), which logs an
        // ERROR and builds a 500 body.
        ExceptionHandlerMethodResolver resolver = new ExceptionHandlerMethodResolver(GlobalExceptionHandler.class);
        Method chosen = resolver.resolveMethod(
                new AsyncRequestNotUsableException("Servlet container error notification for disconnected client"));

        assertThat(chosen).isNotNull();
        assertThat(chosen.getName()).isEqualTo("clientGone");
        assertThat(chosen.getReturnType()).isEqualTo(void.class);
        assertThat(resolver.resolveMethod(new IllegalStateException("boom")).getName()).isEqualTo("other");
    }

    @Test
    void errorController_usesTheApiFormat() {
        ApiErrorController controller = new ApiErrorController();

        assertThat(controller.error(errorRequest(400)).getBody())
                .isEqualTo(new ApiError(ErrorCode.BAD_REQUEST, "The request could not be read.", Map.of()));
        assertThat(controller.error(errorRequest(404)).getBody())
                .isEqualTo(new ApiError(ErrorCode.NOT_FOUND, "No such endpoint.", Map.of()));
        ResponseEntity<ApiError> fallback = controller.error(new MockHttpServletRequest());
        assertThat(fallback.getStatusCode().value()).isEqualTo(500);
        assertThat(fallback.getBody().code()).isEqualTo(ErrorCode.INTERNAL_ERROR);
    }

    private static MockHttpServletRequest errorRequest(int status) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute(RequestDispatcher.ERROR_STATUS_CODE, status);
        return request;
    }
}
