package com.evolthia.citaflow;

import jakarta.mail.MessagingException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
class MarketingContactController {
    static final String PATH = "/api/v1/public/contact";
    private static final Logger LOG = LoggerFactory.getLogger(MarketingContactController.class);
    private static final Map<String, String> TOPICS = Map.of(
            "demo", "Cómo se vería mi negocio en CitaFlow",
            "obtener", "Cómo obtener CitaFlow",
            "llamada", "Una llamada para aclarar dudas",
            "activar", "Activar CitaFlow para mi negocio",
            "planes", "Planes y precios",
            "agenda", "Organizar la agenda y los recordatorios");
    private static final long WINDOW = Duration.ofMinutes(1).toNanos();
    private static final int MAX_REQUESTS = 15;

    private final AppointmentEmails emails;
    private long windowStarted = System.nanoTime();
    private int requestsInWindow;

    MarketingContactController(AppointmentEmails emails) {
        this.emails = emails;
    }

    @PostMapping(path = PATH, consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Void> submit(@Valid @RequestBody Inquiry inquiry) {
        if (!inquiry.website().isBlank() || inquiry.name().lines().count() > 1
                || inquiry.interests().stream().anyMatch(topic -> !TOPICS.containsKey(topic))
                || (inquiry.interests().isEmpty() && inquiry.message().isBlank())) {
            return ResponseEntity.badRequest().build();
        }
        if (!emails.configured()) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        }
        if (!reserveRequest()) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).build();
        }
        var interests = inquiry.interests().stream().distinct().map(TOPICS::get).toList();
        String body = """
                Nueva solicitud desde citaflow.evolthia.com/contactanos

                Nombre: %s
                Correo: %s
                Celular: %s
                Temas: %s

                Mensaje:
                %s
                """.formatted(inquiry.name().strip(), inquiry.email(), inquiry.phone(),
                interests.isEmpty() ? "Consulta general" : String.join(", ", interests),
                inquiry.message().strip());
        try {
            emails.sendSalesInquiry(inquiry.email(), body);
        } catch (MessagingException failure) {
            LOG.warn("CitaFlow contact delivery failed: {}", failure.getClass().getSimpleName());
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY).build();
        }
        return ResponseEntity.noContent().build();
    }

    @ExceptionHandler({MethodArgumentNotValidException.class, HttpMessageNotReadableException.class})
    ResponseEntity<Void> invalidBody() {
        return ResponseEntity.badRequest().build();
    }

    private synchronized boolean reserveRequest() {
        long now = System.nanoTime();
        if (now - windowStarted >= WINDOW) {
            windowStarted = now;
            requestsInWindow = 0;
        }
        if (requestsInWindow >= MAX_REQUESTS) {
            return false;
        }
        requestsInWindow++;
        return true;
    }

    record Inquiry(
            @NotBlank @Size(max = 100) String name,
            @NotBlank @Email @Size(max = 254) String email,
            @NotBlank @Pattern(regexp = "\\+[1-9][0-9]{6,14}") String phone,
            @NotNull @Size(max = 6) List<@NotBlank @Size(max = 24) String> interests,
            @NotNull @Size(max = 1200) String message,
            @NotNull @Size(max = 120) String website) {}
}
