package com.evolthia.citaflow;

import com.evolthia.citaflow.AppointmentEmails.Event;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.server.ResponseStatusException;

final class AppointmentEmailTemplates {
    private static final List<String> VARIABLES = List.of(
            "empresa", "cliente", "profesional", "cita", "dia", "horario", "zonaHoraria");
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{\\s*([^{}]+?)\\s*}}");

    private AppointmentEmailTemplates() {}

    static List<View> list(JdbcClient jdbc) {
        var saved = new EnumMap<Event, Template>(Event.class);
        jdbc.sql("SELECT event_type, subject, body FROM appointment_email_template").query(rs -> {
            while (rs.next()) {
                saved.put(Event.valueOf(rs.getString("event_type")),
                        new Template(rs.getString("subject"), rs.getString("body")));
            }
            return saved;
        });
        return Arrays.stream(Event.values()).map(event -> {
            Template template = saved.getOrDefault(event, event.defaultTemplate());
            return new View(event, template.subject(), template.body(), saved.containsKey(event), VARIABLES);
        }).toList();
    }

    static Template resolve(JdbcClient jdbc, Event event) {
        return jdbc.sql("SELECT subject, body FROM appointment_email_template WHERE event_type = ?")
                .param(event.name()).query((rs, row) -> new Template(rs.getString("subject"), rs.getString("body")))
                .optional().orElseGet(event::defaultTemplate);
    }

    static void save(JdbcClient jdbc, Event event, Template template) {
        if (template.subject().contains("\r") || template.subject().contains("\n")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Email subject must be a single line");
        }
        validateVariables(template.subject());
        validateVariables(template.body());
        jdbc.sql("""
                INSERT INTO appointment_email_template (event_type, subject, body)
                VALUES (?, ?, ?)
                ON DUPLICATE KEY UPDATE subject = ?, body = ?
                """).params(event.name(), template.subject(), template.body(), template.subject(), template.body()).update();
    }

    static void reset(JdbcClient jdbc, Event event) {
        jdbc.sql("DELETE FROM appointment_email_template WHERE event_type = ?").param(event.name()).update();
    }

    private static void validateVariables(String text) {
        if (PLACEHOLDER.matcher(text).results().anyMatch(match -> !VARIABLES.contains(match.group(1)))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown email template variable");
        }
    }

    static String render(String text, Map<String, String> values) {
        return PLACEHOLDER.matcher(text).replaceAll(match -> java.util.regex.Matcher.quoteReplacement(
                values.getOrDefault(match.group(1), match.group())));
    }

    record Template(@NotBlank @Size(max = 200) String subject, @NotBlank @Size(max = 8000) String body) {}
    record View(Event event, String subject, String body, boolean customized, List<String> variables) {}
}
