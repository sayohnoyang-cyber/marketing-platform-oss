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

class GlobalExceptionHandlerTest {
    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    @Test
    void handlesUploadParamTypeAndMethodExceptionsWithProperStatus() {
        ResponseEntity<Result<Void>> upload = handler.handleMaxUploadSize(new MaxUploadSizeExceededException(5_242_880L));
        assertEquals(HttpStatus.PAYLOAD_TOO_LARGE, upload.getStatusCode());
        assertNotNull(upload.getBody());

        ResponseEntity<Result<Void>> missing = handler.handleMissingParam(
                new MissingServletRequestParameterException("planId", "long"));
        assertEquals(HttpStatus.BAD_REQUEST, missing.getStatusCode());

        ResponseEntity<Result<Void>> mismatch = handler.handleTypeMismatch(
                new MethodArgumentTypeMismatchException("abc", Long.class, "id", null, new NumberFormatException("abc")));
        assertEquals(HttpStatus.BAD_REQUEST, mismatch.getStatusCode());

        ResponseEntity<Result<Void>> method = handler.handleMethodNotSupported(
                new HttpRequestMethodNotSupportedException("DELETE"));
        assertEquals(HttpStatus.METHOD_NOT_ALLOWED, method.getStatusCode());

        assertEquals(HttpStatus.FORBIDDEN, GlobalExceptionHandler.statusOf(ErrorCode.DISABLED));
    }
}
