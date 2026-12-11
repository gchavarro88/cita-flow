package com.evolthia.citaflow;

import com.evolthia.citaflow.AppointmentEmails.Event;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.server.ResponseStatusException;

final class AppointmentEmailTemplates {
    private static final int MAX_IMAGES = 5;
    private static final int MAX_IMAGE_BYTES = 512 * 1024;
    private static final List<String> VARIABLES = List.of(
            "empresa", "cliente", "profesional", "cita", "dia", "horario", "zonaHoraria");
    private static final List<String> REMINDER_VARIABLES = List.of("empresa", "cliente", "dia", "horario", "zonaHoraria");
    private static List<String> variables(Event event) {
        return event == Event.GENERAL_REMINDER ? REMINDER_VARIABLES : VARIABLES;
    }

    private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{\\s*([^{}]+?)\\s*}}");

    private AppointmentEmailTemplates() {}

    static List<View> list(JdbcClient jdbc) {
        var saved = new EnumMap<Event, View>(Event.class);
        jdbc.sql("""
                SELECT t.event_type, t.subject, t.body, a.id, a.file_name, a.image_type,
                       OCTET_LENGTH(a.image_data) AS image_size
                FROM appointment_email_template t
                LEFT JOIN appointment_email_attachment a ON a.event_type = t.event_type
                ORDER BY t.event_type, a.id
                """).query(rs -> {
            while (rs.next()) {
                Event event = Event.valueOf(rs.getString("event_type"));
                if (!saved.containsKey(event)) {
                    saved.put(event, new View(event, rs.getString("subject"), rs.getString("body"),
                            true, variables(event), new ArrayList<>()));
                }
                long id = rs.getLong("id");
                if (!rs.wasNull()) {
                    saved.get(event).attachments().add(new AttachmentView(id, rs.getString("file_name"),
                            rs.getString("image_type"), rs.getInt("image_size")));
                }
            }
            return saved;
        });
        return Arrays.stream(Event.values()).map(event -> {
            Template template = event.defaultTemplate();
            return saved.getOrDefault(event, new View(event, template.subject(), template.body(), false, variables(event), List.of()));
        }).toList();
    }

    static Template resolve(JdbcClient jdbc, Event event) {
        return jdbc.sql("""
                SELECT t.subject, t.body, a.id, a.file_name, a.image_type, a.image_data
                FROM appointment_email_template t
                LEFT JOIN appointment_email_attachment a ON a.event_type = t.event_type
                WHERE t.event_type = ? ORDER BY a.id
                """).param(event.name()).query(rs -> {
            if (!rs.next()) return event.defaultTemplate();
            String subject = rs.getString("subject");
            String body = rs.getString("body");
            var images = new ArrayList<Image>();
            do {
                long id = rs.getLong("id");
                if (!rs.wasNull()) {
                    images.add(new Image(id, rs.getString("file_name"), rs.getString("image_type"), rs.getBytes("image_data")));
                }
            } while (rs.next());
            return new Template(subject, body, List.copyOf(images));
        });
    }

    static List<PreviewImage> previewImages(JdbcClient jdbc, Event event) {
        return resolve(jdbc, event).images().stream().map(image -> new PreviewImage(image.id(), image.name(),
                "data:" + image.type() + ";base64," + Base64.getEncoder().encodeToString(image.data()))).toList();
    }

    record PreviewImage(Long id, String name, String url) {}

    static void save(JdbcClient jdbc, Event event, Input input) {
        // The caller holds a tenant transaction. Upserting the parent serializes writes to the same template.
        jdbc.sql("""
                INSERT INTO appointment_email_template (event_type, subject, body)
                VALUES (?, ?, ?) ON DUPLICATE KEY UPDATE subject = ?, body = ?
                """).params(event.name(), input.subject(), input.body(), input.subject(), input.body()).update();
        Template template = draft(event, input, resolve(jdbc, event).images());
        var retained = template.images().stream().filter(image -> image.id() != null).map(Image::id).toList();
        if (retained.isEmpty()) {
            jdbc.sql("DELETE FROM appointment_email_attachment WHERE event_type = ?").param(event.name()).update();
        } else {
            jdbc.sql("DELETE FROM appointment_email_attachment WHERE event_type = :event AND id NOT IN (:ids)")
                    .param("event", event.name()).param("ids", retained).update();
        }
        for (Image image : template.images()) {
            if (image.id() == null) {
                jdbc.sql("""
                        INSERT INTO appointment_email_attachment (event_type, file_name, image_type, image_data)
                        VALUES (?, ?, ?, ?)
                        """).params(event.name(), image.name(), image.type(), image.data()).update();
            }
        }
    }

    static Template draft(Event event, Input input, List<Image> existingImages) {
        if (input.subject().contains("\r") || input.subject().contains("\n")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Email subject must be a single line");
        }
        validateVariables(event, input.subject());
        validateVariables(event, input.body());
        Set<Long> removed = input.removeAttachmentIds() == null ? Set.of() : input.removeAttachmentIds();
        var images = new ArrayList<Image>();
        if (!input.removeImage() && input.image() == null) {
            existingImages.stream().filter(image -> !removed.contains(image.id())).forEach(images::add);
        }
        if (input.image() != null) {
            images.add(decodeImage(input.image(), null));
        }
        if (input.attachments() != null) {
            for (AttachmentInput attachment : input.attachments()) {
                images.add(decodeImage(attachment.data(), attachment.name()));
            }
        }
        if (images.size() > MAX_IMAGES || images.stream().mapToLong(image -> image.data().length).sum() > MAX_IMAGE_BYTES) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Template attachments exceed the allowed limit");
        }
        return new Template(input.subject(), input.body(), List.copyOf(images));
    }

    static Image decodeImage(String encoded, String name) {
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
                                    boolean png = format.equalsIgnoreCase("PNG");
                                    String fileName = name == null || name.isBlank()
                                            ? (png ? "imagen.png" : "imagen.jpg") : name.replaceAll("[\\p{Cntrl}]", "_");
                                    return new Image(null, fileName, png ? "image/png" : "image/jpeg", data);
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

    static void validateVariables(Event event, String text) {
        if (PLACEHOLDER.matcher(text).results().anyMatch(match -> !variables(event).contains(match.group(1)))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown email template variable");
        }
    }

    static String render(String text, Map<String, String> values) {
        return PLACEHOLDER.matcher(text).replaceAll(match -> java.util.regex.Matcher.quoteReplacement(
                values.getOrDefault(match.group(1), match.group())));
    }

    record Input(@NotBlank @Size(max = 200) String subject, @NotBlank @Size(max = 8000) String body,
                 @Size(max = 699052) String image, boolean removeImage,
                 @Size(max = MAX_IMAGES) List<@NotNull @Valid AttachmentInput> attachments,
                 @Size(max = MAX_IMAGES) Set<@NotNull @Positive Long> removeAttachmentIds) {}
    record AttachmentInput(@NotBlank @Size(max = 255) String name,
                           @NotBlank @Size(max = 699052) String data) {}
    record Image(Long id, String name, String type, byte[] data) {}
    record AttachmentView(long id, String name, String type, int size) {}
    record Template(String subject, String body, List<Image> images) {
        Template(String subject, String body) {
            this(subject, body, List.of());
        }
    }
    record View(Event event, String subject, String body, boolean customized, List<String> variables,
                List<AttachmentView> attachments) {
        @com.fasterxml.jackson.annotation.JsonProperty("hasImage")
        public boolean hasImage() { return !attachments.isEmpty(); }
    }
}
