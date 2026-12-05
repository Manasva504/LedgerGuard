package com.ledgerguard.api;

import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.webmvc.error.ErrorController;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Replaces Spring Boot's default /error page, which handles errors that never reach a controller (for
 * example an exception thrown by a servlet filter), so that those also use the API's error format.
 * Its presence switches off Boot's BasicErrorController.
 */
@RestController
public class ApiErrorController implements ErrorController {

    @RequestMapping("${server.error.path:/error}")
    public ResponseEntity<ApiError> error(HttpServletRequest request) {
        Object code = request.getAttribute(RequestDispatcher.ERROR_STATUS_CODE);
        int status = code instanceof Integer i ? i : 500;
        Object exception = request.getAttribute(RequestDispatcher.ERROR_EXCEPTION);
        ApiError error = GlobalExceptionHandler.forStatus(HttpStatusCode.valueOf(status),
                exception instanceof Exception e ? e : null);
        return ResponseEntity.status(error.code().status()).contentType(MediaType.APPLICATION_JSON).body(error);
    }
}
