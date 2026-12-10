package com.evolthia.citaflow;

import com.evolthia.citaflow.AppointmentEmails.Event;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.sql.Types;
import java.util.Arrays;
import java.util.Base64;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.server.ResponseStatusException;

final class AppointmentEmailTemplates {
    private static final List<String> VARIABLES = List.of(
            "empresa", "cliente", "profesional", "cita", "dia", "horario", "zonaHoraria");
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{\\s*([^{}]+?)\\s*}}");

    private AppointmentEmailTemplates() {}

    static List<View> list(JdbcClient jdbc) {
        var saved = new EnumMap<Event, View>(Event.class);
        jdbc.sql("SELECT event_type, subject, body, image_data IS NOT NULL AS has_image FROM appointment_email_template").query(rs -> {
            while (rs.next()) {
                Event event = Event.valueOf(rs.getString("event_type"));
                saved.put(event, new View(event, rs.getString("subject"), rs.getString("body"),
                        true, VARIABLES, rs.getBoolean("has_image")));
            }
            return saved;
        });
        return Arrays.stream(Event.values()).map(event -> {
            Template template = event.defaultTemplate();
            return saved.getOrDefault(event, new View(event, template.subject(), template.body(), false, VARIABLES, false));
        }).toList();
    }

    static Template resolve(JdbcClient jdbc, Event event) {
        return jdbc.sql("SELECT subject, body, image_type, image_data FROM appointment_email_template WHERE event_type = ?")
                .param(event.name()).query((rs, row) -> {
                    byte[] data = rs.getBytes("image_data");
                    Image image = data == null ? null : new Image(rs.getString("image_type"), data);
                    return new Template(rs.getString("subject"), rs.getString("body"), image);
                })
                .optional().orElseGet(event::defaultTemplate);
    }

    static void save(JdbcClient jdbc, Event event, Input input) {
        Template template = draft(input, null);
        Image image = template.image();
        jdbc.sql("""
                INSERT INTO appointment_email_template (event_type, subject, body, image_type, image_data)
                VALUES (?, ?, ?, ?, ?)
                ON DUPLICATE KEY UPDATE subject = ?, body = ?,
                    image_type = IF(?, ?, image_type), image_data = IF(?, ?, image_data)
                """)
                .param(1, event.name()).param(2, template.subject()).param(3, template.body())
                .param(4, image == null ? null : image.type(), Types.VARCHAR)
                .param(5, image == null ? null : image.data(), Types.LONGVARBINARY)
                .param(6, template.subject()).param(7, template.body())
                .param(8, image != null || input.removeImage())
                .param(9, image == null ? null : image.type(), Types.VARCHAR)
                .param(10, image != null || input.removeImage())
                .param(11, image == null ? null : image.data(), Types.LONGVARBINARY).update();
    }

    static Template draft(Input input, Image existingImage) {
        if (input.subject().contains("\r") || input.subject().contains("\n")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Email subject must be a single line");
        }
        validateVariables(input.subject());
        validateVariables(input.body());
        Image image = input.image() != null ? decodeImage(input.image()) : input.removeImage() ? null : existingImage;
        return new Template(input.subject(), input.body(), image);
    }

    private static Image decodeImage(String encoded) {
        try {
            if (encoded.length() <= 699052) {
                byte[] data = Base64.getDecoder().decode(encoded);
                if (data.length <= 512 * 1024) {
                    try (var stream = new MemoryCacheImageInputStream(new ByteArrayInputStream(data))) {
                        var readers = ImageIO.getImageReaders(stream);
                        if (readers.hasNext()) {
                            var reader = readers.next();
                            try {
                                reader.setInput(stream);
                                String format = reader.getFormatName();
                                if ((format.equalsIgnoreCase("JPEG") || format.equalsIgnoreCase("PNG"))
                                        && reader.getWidth(0) <= 2048 && reader.getHeight(0) <= 2048
                                        && reader.read(0) != null) {
                                    return new Image(format.equalsIgnoreCase("PNG") ? "image/png" : "image/jpeg", data);
                                }
                            } finally {
                                reader.dispose();
                            }
                        }
                    }
                }
            }
        } catch (IOException | RuntimeException invalidImage) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid template image", invalidImage);
        }
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid template image");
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

    record Input(@NotBlank @Size(max = 200) String subject, @NotBlank @Size(max = 8000) String body,
                 @Size(max = 699052) String image, boolean removeImage) {}
    record Image(String type, byte[] data) {}
    record Template(String subject, String body, Image image) {
        Template(String subject, String body) {
            this(subject, body, null);
        }
    }
    record View(Event event, String subject, String body, boolean customized, List<String> variables, boolean hasImage) {}
}
