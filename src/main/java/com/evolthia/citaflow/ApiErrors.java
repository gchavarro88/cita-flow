package com.evolthia.citaflow;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
class ApiErrors {
    @ExceptionHandler(BookingService.Unavailable.class)
    ProblemDetail unavailable() {
        return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, "El horario o profesional ya no está disponible.");
    }

    @ExceptionHandler(Memberships.Expired.class)
    ProblemDetail expiredMembership() {
        return ProblemDetail.forStatusAndDetail(HttpStatus.PAYMENT_REQUIRED, "Servicio temporalmente suspendido");
    }

    @ExceptionHandler(Memberships.EmployeeLimit.class)
    ProblemDetail employeeLimit(Memberships.EmployeeLimit error) {
        return error.getBody();
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    ProblemDetail invalidReference() {
        return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, "Duplicate record or invalid reference");
    }
}
