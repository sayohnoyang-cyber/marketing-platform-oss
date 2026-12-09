package com.sayohno.marketing.common.exception;

import com.sayohno.marketing.common.result.ErrorCode;
import com.sayohno.marketing.common.result.Result;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GlobalExceptionHandlerTest {
    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    @Test
    void handlesMaxUploadSizeAs413() {
        ResponseEntity<Result<Void>> response = handler.handleMaxUploadSize(new MaxUploadSizeExceededException(5 * 1024 * 1024L));
        assertEquals(HttpStatus.PAYLOAD_TOO_LARGE, response.getStatusCode());
        assertNotNull(response.getBody());
        assertEquals(ErrorCode.VALIDATION.code(), response.getBody().getCode());
        assertTrue(response.getBody().getMessage().contains("大小超出限制"));
    }

    @Test
    void handlesMissingRequestParameterAs400() {
        ResponseEntity<Result<Void>> response = handler.handleMissingParam(
                new MissingServletRequestParameterException("activityId", "Long"));
        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        assertNotNull(response.getBody());
        assertEquals(ErrorCode.VALIDATION.code(), response.getBody().getCode());
        assertTrue(response.getBody().getMessage().contains("activityId"));
    }

    @Test
    void handlesTypeMismatchAs400() {
        MethodArgumentTypeMismatchException exception = new MethodArgumentTypeMismatchException(
                "abc", Long.class, "id", null, new NumberFormatException("For input string: \"abc\""));
        ResponseEntity<Result<Void>> response = handler.handleTypeMismatch(exception);
        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        assertNotNull(response.getBody());
        assertEquals(ErrorCode.VALIDATION.code(), response.getBody().getCode());
        assertTrue(response.getBody().getMessage().contains("id"));
    }

    @Test
    void handlesMethodNotSupportedAs405() {
        ResponseEntity<Result<Void>> response = handler.handleMethodNotSupported(
                new HttpRequestMethodNotSupportedException("TRACE"));
        assertEquals(HttpStatus.METHOD_NOT_ALLOWED, response.getStatusCode());
        assertNotNull(response.getBody());
        assertEquals(ErrorCode.VALIDATION.code(), response.getBody().getCode());
        assertTrue(response.getBody().getMessage().contains("TRACE"));
    }
}
