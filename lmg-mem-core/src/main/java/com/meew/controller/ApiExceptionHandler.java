package com.meew.controller;

import com.meew.dto.ApiError;

import com.meew.exception.BadRequestException;
import com.meew.exception.ConflictException;
import com.meew.exception.ForbiddenException;
import com.meew.exception.NotFoundException;
import com.meew.exception.TooManyRequestsException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.List;

/** 统一错误协议：400 校验 / 403 治理拒绝 / 404 不存在 / 409 冲突（附 dependents）/ 429 频控 / 500 兜底。 */
@RestControllerAdvice
public class ApiExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<ApiError> missingParam(MissingServletRequestParameterException e) {
        return body(HttpStatus.BAD_REQUEST, "missing required parameter: " + e.getParameterName(), null);
    }

    @ExceptionHandler(BadRequestException.class)
    public ResponseEntity<ApiError> badRequest(BadRequestException e) {
        return body(HttpStatus.BAD_REQUEST, e.getMessage(), null);
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ApiError> malformed(HttpMessageNotReadableException e) {
        return body(HttpStatus.BAD_REQUEST, "malformed JSON body", null);
    }

    @ExceptionHandler(ForbiddenException.class)
    public ResponseEntity<ApiError> forbidden(ForbiddenException e) {
        return body(HttpStatus.FORBIDDEN, e.getMessage(), null);
    }

    @ExceptionHandler(NotFoundException.class)
    public ResponseEntity<ApiError> notFound(NotFoundException e) {
        return body(HttpStatus.NOT_FOUND, e.getMessage(), null);
    }

    /** 无映射路径（含已删除端点）：404 而非落 500 兜底——客户端 404 才是「端点不存在」的诚实信号。 */
    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<ApiError> noSuchEndpoint(NoResourceFoundException e) {
        return body(HttpStatus.NOT_FOUND, "no such endpoint: /" + e.getResourcePath(), null);
    }

    @ExceptionHandler(ConflictException.class)
    public ResponseEntity<ApiError> conflict(ConflictException e) {
        List<String> deps = e.dependents().isEmpty() ? null : e.dependents();
        return body(HttpStatus.CONFLICT, e.getMessage(), deps);
    }

    @ExceptionHandler(TooManyRequestsException.class)
    public ResponseEntity<ApiError> tooManyRequests(TooManyRequestsException e) {
        return body(HttpStatus.TOO_MANY_REQUESTS, e.getMessage(), null);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiError> unexpected(Exception e) {
        log.error("unhandled error", e);
        return body(HttpStatus.INTERNAL_SERVER_ERROR, "internal error", null);
    }

    private ResponseEntity<ApiError> body(HttpStatus status, String message, List<String> dependents) {
        return ResponseEntity.status(status).body(new ApiError(message, dependents));
    }
}
