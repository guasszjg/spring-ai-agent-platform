package com.shimeta.workflow;

import org.springframework.http.HttpStatus;

/** 带 HTTP 状态的业务错误 */
public class WorkflowException extends RuntimeException {
    private final HttpStatus status;

    public WorkflowException(HttpStatus status, String message) {
        super(message);
        this.status = status;
    }

    public HttpStatus status() {
        return status;
    }
}