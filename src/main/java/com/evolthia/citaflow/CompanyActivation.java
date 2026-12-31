package com.evolthia.citaflow;

import java.util.*;
import java.sql.Connection;
import java.time.Instant;
import java.time.Duration;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.ByteArrayInputStream;
import com.google.zxing.common.HybridBinarizer;
import javax.imageio.ImageIO;
import com.google.zxing.*;
import com.google.zxing.qrcode.QRCodeWriter;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

final class CompanyActivation {
    private CompanyActivation() {}
    record Check(String label, boolean complete, boolean required, String guidance) {}
    record View(long count, String group, boolean demo, String evidence, String link, String sector,
                List<Check> checklist, String logo, String qr) {}
    record Preview(String recipient, String subject, String text, String link, String qr, String confirmation) {
        Preview withConfirmation(String token) { return new Preview(recipient, subject, text, link, qr, token); }
    }

    // In-memory, short-lived and single-use; a restart simply requires a fresh preview.
    // Only a currently authenticated platform administrator can obtain or consume a token.
    static final class Confirmations {
        private record Entry(String slug, String user, String digest, Instant expires) {}
        private final Map<String, Entry> pending = new HashMap<>();

        synchronized Preview issue(String slug, String user, Preview preview, Instant now) {
            pending.entrySet().removeIf(e -> !e.getValue().expires().isAfter(now));
            if (pending.size() >= 1000)
                throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "Too many pending previews");
            var token = UUID.randomUUID().toString();
            pending.put(token, new Entry(slug, user, preview.confirmation(), now.plus(Duration.ofMinutes(10))));
            return preview.withConfirmation(token);
        }

        synchronized void consume(String slug, String user, Preview preview, String token, Instant now) {
            var entry = pending.get(token);
            if (entry == null || !entry.slug().equals(slug) || !entry.user().equals(user)
                    || !entry.expires().isAfter(now) || !entry.digest().equals(preview.confirmation()))
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Preview changed or expired; review before sending");
            pending.remove(token);
        }
    }

    static String group(long count, boolean demo) {
        if (demo) return "DEMO";
        return count == 0 ? "ZERO" : count < 5 ? "STARTING" : "ACTIVE";
    }

    static String link(String slug) {
        if (slug == null || !slug.matches("[a-z0-9]+(?:-[a-z0-9]+)*"))
            throw new IllegalArgumentException("Invalid company slug");
        return "https://citaflow.evolthia.com/?company=" + slug;
    }

    static View read(Connection conn, PlatformController.Company company, boolean kit) {
        var jdbc = JdbcClient.create(new SingleConnectionDataSource(conn, true));
        var count = count(jdbc, "SELECT COUNT(*) FROM appointment");
        var profile = CompanyProfile.details(jdbc);
        var services = count(jdbc, "SELECT COUNT(*) FROM service");
        var valid = count(jdbc, "SELECT COUNT(*) FROM service WHERE price >= 0 AND duration_minutes BETWEEN 5 AND 480");
        var staff = count(jdbc, "SELECT COUNT(*) FROM employee WHERE active = TRUE");
        var assigned = count(jdbc, """
                SELECT COUNT(*) FROM service s WHERE EXISTS (
                    SELECT 1 FROM employee_service es JOIN employee e ON e.id=es.employee_id
                    WHERE es.service_id=s.id AND e.active=TRUE)
                """);
        var scheduled = count(jdbc, """
                SELECT COUNT(*) FROM service s WHERE EXISTS (
                    SELECT 1 FROM employee_service es JOIN employee e ON e.id=es.employee_id
                    JOIN employee_schedule h ON h.employee_id=e.id
                    WHERE es.service_id=s.id AND e.active=TRUE AND TIMESTAMPDIFF(MINUTE, h.starts, h.ends) >= s.duration_minutes)
                """);
        var checks = List.of(
            new Check("Nombre comercial", present(company.name()), true, "Completa el nombre comercial."),
            new Check("Logo", profile.logo() != null && profile.logo().data().length > 0, false, "Agrega tu logo para reforzar tu marca."),
            new Check("Correo de contacto", present(profile.email()), false, "Agrega el correo del negocio."),
            new Check("Teléfono / WhatsApp", present(profile.phone()), false, "Agrega tu WhatsApp comercial para que tus clientes puedan contactarte."),
            new Check("Dirección", present(profile.address()), false, "Agrega la dirección si atiendes en un lugar físico."),
            new Check("Instagram", present(profile.instagramUrl()), false, "Agrega Instagram si tienes perfil comercial."),
            new Check("Facebook", present(profile.facebookUrl()), false, "Agrega Facebook si tienes página comercial."),
            new Check("TikTok", present(profile.tiktokUrl()), false, "Agrega TikTok si tienes cuenta comercial."),
            new Check("Servicios con precio y duración", services > 0 && services == valid, true, "Crea al menos un servicio con precio y duración válidos."),
            new Check("Profesionales activos", staff > 0, true, "Crea o activa al menos un profesional, incluso si trabajas por tu cuenta."),
            new Check("Servicios asignados", services > 0 && assigned == services, true, "Asigna cada servicio a un profesional activo."),
            new Check("Horarios de atención", services > 0 && scheduled == services, true, "Configura horarios de profesionales activos para todos los servicios."));
        String sector = CompanyProfile.theme(jdbc).style();
        boolean demo = "master-barber".equals(company.slug());
        String url = link(company.slug());
        String logo = kit && profile.logo() != null ? "data:" + profile.logo().type() + ";base64," + Base64.getEncoder().encodeToString(profile.logo().data()) : null;
        return new View(count, group(count, demo), demo, demo ? "Empresa de demostración; fuera de los grupos de activación."
                : "Citas registradas (todos los estados); no existe marca de prueba/real. No son citas reales verificadas.",
                url, sector, checks, logo, kit ? dataUrl(qrBytes(url)) : null);
    }

    private static long count(JdbcClient jdbc, String sql) {
        return jdbc.sql(sql).query(Long.class).single();
    }

    private static boolean present(String value) { return value != null && !value.isBlank(); }

    static byte[] qrBytes(String url) {
        try {
            var matrix = new QRCodeWriter().encode(url, BarcodeFormat.QR_CODE, 480, 480, Map.of(EncodeHintType.MARGIN, 4));
            var image = new BufferedImage(matrix.getWidth(), matrix.getHeight(), BufferedImage.TYPE_INT_RGB);
            for (int y=0; y<matrix.getHeight(); y++) for (int x=0; x<matrix.getWidth(); x++)
                image.setRGB(x,y,matrix.get(x,y) ? 0 : 0xffffff);
            var output = new ByteArrayOutputStream();
            if (!ImageIO.write(image, "PNG", output)) throw new IllegalStateException("PNG unavailable");
            return output.toByteArray();
        } catch (Exception error) { throw new IllegalStateException("Could not create QR", error); }
    }

    private static String dataUrl(byte[] image) {
        return "data:image/png;base64," + Base64.getEncoder().encodeToString(image);
    }

    static Preview preview(PlatformController.Company company, View view, String email, String name) {
        if (view.demo() && !"master-barber".equals(company.slug())) throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "Demo company is excluded");
        String title = "Pon en marcha tu agenda en CitaFlow · " + company.name();
        String opening = switch (view.group()) {
            case "DEMO" -> "Te invitamos a probar la configuración de tu agenda y compartir tu enlace de reservas.";
            case "ZERO" -> "Te invitamos a dar el primer paso y recibir tu primera reserva en CitaFlow.";
            case "STARTING" -> "Tu agenda ya tiene citas registradas. Aprovecha este impulso para seguir compartiendo tu enlace con tus clientes.";
            default -> "Tu agenda tiene varias citas registradas. Sigue aprovechando CitaFlow para organizar tiempos y compartir tu enlace.";
        };
        var missing = view.checklist().stream().filter(c -> !c.complete()).map(c -> "• " + c.guidance()).toList();
        String next = missing.isEmpty() ? "Tu configuración básica está lista. Revisa cómo se ve tu portal antes de compartirlo."
                : "Te sugerimos completar estos pasos:\n" + String.join("\n", missing);
        String text = """
                Hola, %s:

                %s

                %s

                Tu enlace de reservas: %s
                Incluimos tu código QR para que puedas guardarlo e imprimirlo. Compártelo en tarjetas, flyers, volantes, en la puerta de tu negocio, en tu sitio web o redes sociales.
                Por WhatsApp, comparte el enlace y el QR solo con clientes que acepten recibir tus mensajes. Puedes explicarlo así: «Ya puedes reservar tu cita con nosotros desde el celular, sin descargar aplicaciones».

                Si quieres, te acompañamos para revisar tu configuración y aprender a gestionar las reservas. Responde a este correo y coordinamos una llamada.

                Equipo de CitaFlow
                """.formatted(name, opening, next, view.link());
        return new Preview(email, title, text, view.link(), dataUrl(qrBytes(view.link())), digest(company.slug(), email, title, text));
    }

    static Preview flyerPreview(PlatformController.Company company, View view, String email, String name) {
        if (view.demo() && !"master-barber".equals(company.slug())) throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "Demo company is excluded");
        String subject = "Tu flyer de reservas está listo · " + company.name();
        String text = """
                Hola, %s:

                Pensando en ayudarte a dar a conocer tu negocio, diseñamos este ejemplo de flyer con tu identidad, servicios y código QR de reservas.

                Así podrías crear tus flyers y tarjetas, y compartirlos por WhatsApp, redes sociales, en tu local o impresos. Tus clientes podrán escanear el código y empezar a reservar sus citas de manera sencilla.

                Recuerda que desde CitaFlow, en el módulo Campañas, también puedes enviar esta información por correo a tus clientes que hayan autorizado recibir tus comunicaciones.

                Tu enlace de reservas: %s

                Estamos para ayudarte a sacarle el máximo provecho a CitaFlow.

                Equipo CitaFlow · EvolthIA Technologies
                """.formatted(name, view.link());
        return new Preview(email, subject, text, view.link(), null, digest("flyer", company.slug(), email, subject, text));
    }

    static byte[] validateFlyer(String encoded, String expectedUrl) {
        try {
            if (encoded == null || encoded.length() > 4_500_000) throw new IllegalArgumentException();
            byte[] bytes = Base64.getDecoder().decode(encoded);
            if (bytes.length > 3_300_000 || bytes.length < 8 ||
                    !Arrays.equals(Arrays.copyOf(bytes, 8), new byte[]{(byte)137,80,78,71,13,10,26,10}))
                throw new IllegalArgumentException();
            // Read dimensions before decompressing and refuse oversized or foreign payloads.
            try (var stream = ImageIO.createImageInputStream(new ByteArrayInputStream(bytes))) {
                var readers = ImageIO.getImageReaders(stream);
                if (!readers.hasNext()) throw new IllegalArgumentException();
                var reader = readers.next();
                try {
                    reader.setInput(stream);
                    if (reader.getWidth(0) != 1080 || reader.getHeight(0) != 1350) throw new IllegalArgumentException();
                    var image = reader.read(0);
                    var qr = image.getSubimage(625,844,384,384);
                    var pixels = qr.getRGB(0,0,384,384,null,0,384);
                    var decoded = new MultiFormatReader().decode(new BinaryBitmap(new HybridBinarizer(
                        new RGBLuminanceSource(384,384,pixels))));
                    if (!expectedUrl.equals(decoded.getText())) throw new IllegalArgumentException();
                    // Normalize PNG and discard metadata/auxiliary payload before attachment.
                    var normalized = new ByteArrayOutputStream();
                    if (!ImageIO.write(image,"PNG",normalized) || normalized.size() > 3_300_000) throw new IllegalArgumentException();
                    return normalized.toByteArray();
                } finally { reader.dispose(); }
            }
        } catch (Exception invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid flyer or mismatched booking QR");
        }
    }

    private static String digest(String... values) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(String.join("\u0000", values).getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

}
