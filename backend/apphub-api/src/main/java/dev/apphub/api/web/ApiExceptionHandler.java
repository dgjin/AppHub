package dev.apphub.api.web;

import dev.apphub.core.error.DomainException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.ConstraintViolationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.ProblemDetail;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.transaction.TransactionException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.ServletRequestBindingException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

@RestControllerAdvice
public class ApiExceptionHandler {
    private static final Logger LOG = LoggerFactory.getLogger(ApiExceptionHandler.class);
    private final Problems problems;

    public ApiExceptionHandler(Problems problems) {
        this.problems = problems;
    }

    @ExceptionHandler(DomainException.class)
    ProblemDetail domain(DomainException error, HttpServletRequest request) {
        return problems.create(error.getStatus(), error.getCode(), error.getMessage(), request);
    }

    @ExceptionHandler({MethodArgumentNotValidException.class, HttpMessageNotReadableException.class,
            ConstraintViolationException.class, MethodArgumentTypeMismatchException.class,
            HandlerMethodValidationException.class, ServletRequestBindingException.class})
    ProblemDetail invalid(Exception error, HttpServletRequest request) {
        return problems.create(400, "INVALID_REQUEST", "Request validation failed.", request);
    }

    @ExceptionHandler({DataIntegrityViolationException.class, OptimisticLockingFailureException.class})
    ProblemDetail conflict(Exception error, HttpServletRequest request) {
        return problems.create(409, "CONFLICT", "The request conflicts with the current state.", request);
    }

    @ExceptionHandler(AccessDeniedException.class)
    ProblemDetail forbidden(AccessDeniedException error, HttpServletRequest request) {
        return problems.create(403, "FORBIDDEN", "Access is denied.", request);
    }

    @ExceptionHandler(NoResourceFoundException.class)
    ProblemDetail notFound(NoResourceFoundException error, HttpServletRequest request) {
        return problems.create(404, "NOT_FOUND", "The requested resource was not found.", request);
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    ProblemDetail method(HttpRequestMethodNotSupportedException error, HttpServletRequest request) {
        return problems.create(405, "METHOD_NOT_ALLOWED", "The HTTP method is not supported.", request);
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    ProblemDetail media(HttpMediaTypeNotSupportedException error, HttpServletRequest request) {
        return problems.create(415, "UNSUPPORTED_MEDIA_TYPE", "The content type is not supported.", request);
    }

    @ExceptionHandler({DataAccessException.class, TransactionException.class})
    ProblemDetail unavailable(Exception error, HttpServletRequest request) {
        LOG.error("Request unavailable: type={}, traceId={}", error.getClass().getSimpleName(),
                TraceIdFilter.traceId(request));
        return problems.create(503, "SERVICE_UNAVAILABLE", "The service is temporarily unavailable.", request);
    }

    @ExceptionHandler(Exception.class)
    ProblemDetail unexpected(Exception error, HttpServletRequest request) {
        LOG.error("Request failed: type={}, traceId={}", error.getClass().getSimpleName(),
                TraceIdFilter.traceId(request));
        return problems.create(500, "INTERNAL_ERROR", "The request could not be completed.", request);
    }
}
