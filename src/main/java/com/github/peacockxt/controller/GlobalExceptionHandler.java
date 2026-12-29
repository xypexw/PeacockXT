package com.github.peacockxt.controller;

import com.github.peacockxt.dto.ErrorResponse;
import com.github.peacockxt.exception.AppException;
import com.github.peacockxt.exception.ErrorCode;
import com.github.peacockxt.infrastructure.constants.LoggingStandard;
import com.github.peacockxt.infrastructure.constants.LoggingStandard.Field;
import com.github.peacockxt.infrastructure.constants.LoggingStandard.Outcome;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.FieldError;
import org.springframework.validation.ObjectError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.server.ResponseStatusException;

@RestControllerAdvice
@Slf4j
public class GlobalExceptionHandler {

    @ExceptionHandler(AppException.class)
    public ResponseEntity<ErrorResponse> handleAppException(AppException e) {
        ErrorCode code = e.getErrorCode();
        HttpStatus status = code.getStatus();
        if (status.is5xxServerError()) {
            LoggingStandard.API_ERROR_APP
                    .apply(log.atError(), Outcome.FAILURE)
                    .addKeyValue(Field.HTTP_STATUS_CODE, status.value())
                    .addKeyValue(Field.LABEL_ERROR_CODE, code.name())
                    .setCause(e)
                    .log("Application server error: {}", e.getMessage());
        } else {
            LoggingStandard.API_ERROR_APP
                    .apply(log.atWarn(), Outcome.FAILURE)
                    .addKeyValue(Field.HTTP_STATUS_CODE, status.value())
                    .addKeyValue(Field.LABEL_ERROR_CODE, code.name())
                    .log("Application error: {}", e.getMessage());
        }
        return ResponseEntity
                .status(status)
                .body(ErrorResponse.of(code.name(), e.getMessage()));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ErrorResponse> handleValidationException(MethodArgumentNotValidException e) {
        String message = e.getBindingResult().getFieldErrors().stream()
                .map(FieldError::getDefaultMessage)
                .filter(msg -> msg != null && !msg.isBlank())
                .findFirst()
                .orElseGet(() -> e.getBindingResult().getGlobalErrors().stream()
                        .map(ObjectError::getDefaultMessage)
                        .filter(msg -> msg != null && !msg.isBlank())
                        .findFirst()
                        .orElse("Invalid request parameters"));
        LoggingStandard.API_ERROR_VALIDATION
                .apply(log.atWarn(), Outcome.FAILURE)
                .addKeyValue(Field.HTTP_STATUS_CODE, HttpStatus.BAD_REQUEST.value())
                .addKeyValue(Field.LABEL_ERROR_CODE, ErrorCode.VALIDATION_ERROR.name())
                .log("Request validation failed: {}", message);
        return ResponseEntity
                .status(HttpStatus.BAD_REQUEST)
                .body(ErrorResponse.of(ErrorCode.VALIDATION_ERROR.name(), message));
    }

    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<ErrorResponse> handleConstraintViolation(ConstraintViolationException e) {
        String message = e.getConstraintViolations().stream()
                .map(ConstraintViolation::getMessage)
                .filter(msg -> msg != null && !msg.isBlank())
                .findFirst()
                .orElse("Invalid request parameters");
        LoggingStandard.API_ERROR_VALIDATION
                .apply(log.atWarn(), Outcome.FAILURE)
                .addKeyValue(Field.HTTP_STATUS_CODE, HttpStatus.BAD_REQUEST.value())
                .addKeyValue(Field.LABEL_ERROR_CODE, ErrorCode.VALIDATION_ERROR.name())
                .log("Constraint violation: {}", message);
        return ResponseEntity
                .status(HttpStatus.BAD_REQUEST)
                .body(ErrorResponse.of(ErrorCode.VALIDATION_ERROR.name(), message));
    }

    @ExceptionHandler({
            MissingRequestHeaderException.class,
            MissingServletRequestParameterException.class,
            MethodArgumentTypeMismatchException.class,
            HttpMessageNotReadableException.class
    })
    public ResponseEntity<ErrorResponse> handleBadRequestBinding(Exception e) {
        LoggingStandard.API_ERROR_VALIDATION
                .apply(log.atWarn(), Outcome.FAILURE)
                .addKeyValue(Field.HTTP_STATUS_CODE, HttpStatus.BAD_REQUEST.value())
                .addKeyValue(Field.LABEL_ERROR_CODE, ErrorCode.VALIDATION_ERROR.name())
                .log("Malformed request input: {}", e.getMessage());
        return ResponseEntity
                .status(HttpStatus.BAD_REQUEST)
                .body(ErrorResponse.of(ErrorCode.VALIDATION_ERROR.name(), e.getMessage()));
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<ErrorResponse> handleResponseStatusException(ResponseStatusException e) {
        HttpStatus status = HttpStatus.resolve(e.getStatusCode().value());
        String code = (status != null) ? status.name() : "HTTP_ERROR";
        String message = (e.getReason() != null && !e.getReason().isBlank()) ? e.getReason() : code;
        LoggingStandard.API_ERROR_APP
                .apply(log.atWarn(), Outcome.FAILURE)
                .addKeyValue(Field.HTTP_STATUS_CODE, e.getStatusCode().value())
                .addKeyValue(Field.LABEL_ERROR_CODE, code)
                .log("Response status error: {}", message);
        return ResponseEntity
                .status(e.getStatusCode())
                .body(ErrorResponse.of(code, message));
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<ErrorResponse> handleDataIntegrityViolation(DataIntegrityViolationException e) {
        LoggingStandard.API_ERROR_CONFLICT
                .apply(log.atWarn(), Outcome.FAILURE)
                .addKeyValue(Field.HTTP_STATUS_CODE, HttpStatus.CONFLICT.value())
                .addKeyValue(Field.LABEL_ERROR_CODE, ErrorCode.CONFLICT.name())
                .log("Data integrity violation: {}", e.getMostSpecificCause().getMessage());
        return ResponseEntity
                .status(HttpStatus.CONFLICT)
                .body(ErrorResponse.of(ErrorCode.CONFLICT.name(), "Resource conflict or constraint violation"));
    }

    @ExceptionHandler(DataAccessException.class)
    public ResponseEntity<ErrorResponse> handleDatabaseException(DataAccessException e) {
        LoggingStandard.API_ERROR_DATABASE
                .apply(log.atError(), Outcome.FAILURE)
                .addKeyValue(Field.HTTP_STATUS_CODE, HttpStatus.INTERNAL_SERVER_ERROR.value())
                .addKeyValue(Field.LABEL_ERROR_CODE, ErrorCode.INTERNAL_ERROR.name())
                .setCause(e)
                .log("Database error occurred: {}", e.getMessage());
        return ResponseEntity
                .status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(ErrorResponse.of(
                        ErrorCode.INTERNAL_ERROR.name(),
                        "An unexpected database error occurred. Please try again later."
                ));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ErrorResponse> handleUnexpectedException(Exception e) {
        LoggingStandard.API_ERROR_UNEXPECTED
                .apply(log.atError(), Outcome.FAILURE)
                .addKeyValue(Field.HTTP_STATUS_CODE, HttpStatus.INTERNAL_SERVER_ERROR.value())
                .addKeyValue(Field.LABEL_ERROR_CODE, ErrorCode.INTERNAL_ERROR.name())
                .setCause(e)
                .log("Unexpected internal error occurred: {}", e.getMessage());
        return ResponseEntity
                .status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(ErrorResponse.of(
                        ErrorCode.INTERNAL_ERROR.name(),
                        "An unexpected internal error occurred. Please try again later."
                ));
    }
}
