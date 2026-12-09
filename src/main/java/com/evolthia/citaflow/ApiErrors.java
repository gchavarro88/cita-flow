package com.evolthia.citaflow;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
class ApiErrors {
    @ExceptionHandler(DataIntegrityViolationException.class)
    ProblemDetail invalidReference() {
        return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, "Duplicate record or invalid reference");
    }
}
