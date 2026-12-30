package com.evolthia.citaflow;

import com.evolthia.citaflow.PlatformController.Company;
import com.evolthia.citaflow.EmailLayout.Kind;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;

final class BookingCalendar {
    private static final DateTimeFormatter UTC = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);

    private BookingCalendar() {}

    static EmailLayout.Action manage(Company company, long id, String email, Kind kind) {
        return manage(company,id,email,null,kind);
    }

    static EmailLayout.Action manage(Company company, long id, String email, String token, Kind kind) {
        String credentials = token != null ? "&token=" + encode(token) : email != null && !email.isBlank() ? "&email="+encode(email) : "";
        return new EmailLayout.Action(kind, "https://citaflow.evolthia.com/?company=" + encode(company.slug())
                + "#manage&number=" + id + credentials + "&action=" + kind.name());
    }

    static List<EmailLayout.Action> links(Company company, long id, String email, Instant start, Instant end) {
        String title = "Cita #" + id + " · " + company.name();
        var actions = new java.util.ArrayList<>(List.of(
                new EmailLayout.Action(Kind.GOOGLE, "https://calendar.google.com/calendar/render?action=TEMPLATE&text="
                        + encode(title) + "&dates=" + UTC.format(start) + "/" + UTC.format(end)),
                new EmailLayout.Action(Kind.MICROSOFT, "https://outlook.live.com/calendar/0/deeplink/compose?subject="
                        + encode(title) + "&startdt=" + encode(start.toString()) + "&enddt=" + encode(end.toString()))));
        if (email != null) actions.add(manage(company, id, email, Kind.CALENDAR));
        return actions;
    }

    static String ics(Company company, long id, Instant start, Instant end) {
        String title = escape("Cita #" + id + " · " + company.name());
        return String.join("\r\n", "BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//Evolthia//CitaFlow//ES",
                "CALSCALE:GREGORIAN", "METHOD:PUBLISH", "BEGIN:VEVENT",
                "UID:" + company.slug() + "-" + id + "@citaflow.evolthia.com", "DTSTAMP:" + UTC.format(Instant.now()),
                "DTSTART:" + UTC.format(start), "DTEND:" + UTC.format(end), fold("SUMMARY:" + title),
                "END:VEVENT", "END:VCALENDAR", "");
    }

    private static String fold(String line) {
        var folded = new StringBuilder();
        int bytes = 0;
        for (int offset = 0; offset < line.length();) {
            int point = line.codePointAt(offset);
            String character = Character.toString(point);
            int length = character.getBytes(StandardCharsets.UTF_8).length;
            if (bytes + length > 75) {
                folded.append("\r\n ");
                bytes = 1;
            }
            folded.append(character);
            bytes += length;
            offset += Character.charCount(point);
        }
        return folded.toString();
    }

    private static String escape(String text) {
        return text.replace("\\", "\\\\").replace("\r\n", "\\n").replace("\n", "\\n").replace("\r", "\\n")
                .replace(",", "\\,").replace(";", "\\;");
    }

    private static String encode(String text) {
        return URLEncoder.encode(text, StandardCharsets.UTF_8);
    }
}
