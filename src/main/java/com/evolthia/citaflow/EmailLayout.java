package com.evolthia.citaflow;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.springframework.web.util.HtmlUtils;

final class EmailLayout {
    static final String MARKETING_UNSUBSCRIBE = "Dejar de recibir publicidad";
    private EmailLayout() {}

    enum Kind {
        CONFIRM("Confirmar cita", "Confirmar", "#168344", "#ffffff", "#168344", null),
        CANCEL("Cancelar cita", "Cancelar", "#b52535", "#ffffff", "#b52535", null),
        RESCHEDULE("Reprogramar cita", "Reprogramar", "#ffffff", "#14633e", "#14633e", null),
        GOOGLE("Agregar al calendario de Google", "Google", "#ffffff", "#213d30", "#cde7d7", "google-calendar"),
        MICROSOFT("Agregar al calendario de Microsoft", "Microsoft", "#ffffff", "#213d30", "#cde7d7", "microsoft-calendar"),
        CALENDAR("Agregar al calendario de iPhone / Apple", "Apple Calendar / iPhone", "#ffffff", "#14633e", "#cde7d7", null);

        final String label;
        final String button;
        final String background;
        final String color;
        final String border;
        final String icon;

        Kind(String label, String button, String background, String color, String border, String icon) {
            this.label = label;
            this.button = button;
            this.background = background;
            this.color = color;
            this.border = border;
            this.icon = icon;
        }
    }

    record Action(Kind kind, String url) {
        String label() {
            return kind.label;
        }
    }

    static String render(String subject, String text, int imageCount, String setupUrl, String actionLabel, List<Action> actions, String companyName, CompanyProfile.Details profile) {
        var images = new StringBuilder();
        for (int index = 0; index < imageCount; index++) {
            images.append("""
                    <p style="margin:24px 0 0"><img src="cid:template-image-%d" alt="Imagen de la notificación"
                        style="display:block;max-width:100%%;height:auto;border-radius:12px"></p>
                    """.formatted(index));
        }
        boolean marketing = setupUrl != null && MARKETING_UNSUBSCRIBE.equals(actionLabel);
        String action = setupUrl == null || marketing ? "" : """
                <p style="margin:28px 0 0"><a href="%s"
                    style="display:inline-block;padding:13px 20px;background:#144b32;color:#ffffff;
                    font-weight:bold;text-decoration:none;border-radius:8px">%s</a></p>
                """.formatted(HtmlUtils.htmlEscape(setupUrl), HtmlUtils.htmlEscape(actionLabel));
        action += group("Acciones de la cita:", actions, List.of(Kind.CONFIRM, Kind.CANCEL, Kind.RESCHEDULE));
        action += group("Agregar al calendario:", actions, List.of(Kind.GOOGLE, Kind.MICROSOFT));
        var apple = actions.stream().filter(link -> link.kind() == Kind.CALENDAR).findFirst();
        if (apple.isPresent()) {
            action += "<p style=\"margin:12px 0 0;font-size:13px\"><a style=\"color:#14633e\" href=\""
                    + HtmlUtils.htmlEscape(apple.get().url()) + "\">Apple Calendar / iPhone</a></p>";
        }
        if (actions.stream().anyMatch(link -> link.kind() == Kind.GOOGLE || link.kind() == Kind.MICROSOFT)) {
            action += "<p style=\"font-size:13px;margin:8px 0 0\">Para Apple Calendar u otros calendarios, abre el archivo cita.ics adjunto.</p>";
        }
        String companyImage = profile != null && profile.logo() != null ? """
                <td align="right" valign="middle" width="45%">
                    <img src="cid:company-logo" alt="Logo de la empresa" width="110"
                        style="display:block;max-width:100%;max-height:72px;width:auto;height:auto">
                </td>
                """ : "";
        String footer = marketing ? "<br><a href=\"" + HtmlUtils.htmlEscape(setupUrl)
                + "\" style=\"color:#144b32;text-decoration:underline;display:inline-block;padding-top:8px\">"
                + MARKETING_UNSUBSCRIBE + "</a>" : "";
        return """
                <!doctype html>
                <html lang="es"><head><meta charset="utf-8">
                <meta name="viewport" content="width=device-width, initial-scale=1"></head>
                <body style="margin:0;background:#e9f8ef;color:#213d30;font-family:Arial,sans-serif">
                <table role="presentation" width="100%%" cellpadding="0" cellspacing="0" bgcolor="#e9f8ef">
                <tr><td align="center" style="padding:24px 12px">
                <table role="presentation" width="100%%" cellpadding="0" cellspacing="0"
                    style="max-width:600px;border:1px solid #cde7d7;border-radius:16px;background:#ffffff">
                <tr><td bgcolor="#082b1f" style="padding:24px 24px 20px;background:#082b1f;border-radius:16px 16px 0 0">
                    <table role="presentation" width="100%%" cellpadding="0" cellspacing="0">
                    <tr><td align="left" valign="middle">
                        <img src="cid:citaflow-logo" width="148" alt="CitaFlow"
                            style="display:block;width:148px;max-width:100%%;height:auto">
                    </td>%s</tr></table>
                    <h1 style="margin:16px 0 0;color:#ffffff;font-size:24px;line-height:1.25">%s</h1>
                </td></tr>
                <tr><td style="padding:24px;font-size:16px;line-height:1.65;overflow-wrap:anywhere">
                    %s%s%s%s
                </td></tr>
                <tr><td style="padding:16px 24px;border-top:1px solid #e1efe7;font-size:13px;color:#40624e">
                    CitaFlow · Reservas y gestión de citas<br>
                    <a href="https://evolthia.com/" style="color:#144b32;text-decoration:underline">Powered by Evolthia</a>%s
                </td></tr>
                </table></td></tr></table></body></html>
                """.formatted(companyImage, HtmlUtils.htmlEscape(subject),
                HtmlUtils.htmlEscape(text).replace("\r\n", "\n").replace("\r", "\n").replace("\n", "<br>"),
                images, action, contact(companyName, profile), footer);
    }

    private static String contact(String name, CompanyProfile.Details profile) {
        if (name == null || name.isBlank()) return "";
        var html = new StringBuilder("""
                <div style="margin-top:24px;padding:16px;background:#f2faf5;border:1px solid #e1efe7;border-radius:10px">
                <p style="margin:0 0 8px;font-size:15px;font-weight:bold">Información de la empresa</p>
                <p style="margin:0 0 6px;font-weight:bold">%s</p>
                """.formatted(HtmlUtils.htmlEscape(name)));
        if (profile != null) {
            if (present(profile.address())) {
                html.append(contactLine("Dirección", profile.address(), maps(profile.address()), "Google Maps"));
            }
            if (present(profile.phone())) {
                html.append(contactLine("Teléfono", profile.phone(), whatsapp(profile.phone()), "WhatsApp"));
            }
            if (present(profile.email())) {
                html.append(contactLine("Correo", profile.email(), null, null));
            }
        }
        return html.append("</div>").toString();
    }

    static String plainContact(String name, CompanyProfile.Details profile) {
        if (!present(name)) return "";
        var result = new StringBuilder("\n\nInformación de la empresa\n").append(name);
        if (profile != null) {
            if (present(profile.address())) result.append("\nDirección: ").append(profile.address()).append("\nGoogle Maps: ").append(maps(profile.address()));
            if (present(profile.phone())) result.append("\nTeléfono: ").append(profile.phone()).append("\nWhatsApp: ").append(whatsapp(profile.phone()));
            if (present(profile.email())) result.append("\nCorreo: ").append(profile.email());
        }
        return result.toString();
    }

    private static String contactLine(String label, String value, String url, String linkLabel) {
        String link = url == null ? "" : " <a style=\"color:#14633e;font-weight:bold\" href=\""
                + HtmlUtils.htmlEscape(url) + "\">" + HtmlUtils.htmlEscape(linkLabel) + "</a>";
        return "<p style=\"margin:5px 0;font-size:14px\"><strong>" + HtmlUtils.htmlEscape(label)
                + ":</strong> " + HtmlUtils.htmlEscape(value) + link + "</p>";
    }

    private static boolean present(String value) {
        return value != null && !value.isBlank();
    }

    private static String maps(String address) {
        return "https://www.google.com/maps/search/?api=1&query=" + URLEncoder.encode(address, StandardCharsets.UTF_8);
    }

    private static String whatsapp(String phone) {
        return "https://wa.me/" + phone.replaceAll("[^0-9]", "");
    }

    private static String group(String title, List<Action> actions, List<Kind> order) {
        var buttons = order.stream().flatMap(kind -> actions.stream().filter(link -> link.kind() == kind)).toList();
        if (buttons.isEmpty()) return "";
        var html = new StringBuilder("""
                <div style="margin-top:24px;padding-top:16px;border-top:1px solid #e1efe7">
                    <p style="margin:0 0 10px;font-weight:bold;font-size:15px">%s</p>
                    <table role="presentation" width="100%%" cellpadding="0" cellspacing="0" style="table-layout:fixed"><tr>
                """.formatted(HtmlUtils.htmlEscape(title)));
        for (var link : buttons) {
            var kind = link.kind();
            String icon = kind.icon == null ? "" : """
                    <img src="cid:%s" alt="" width="18" height="18"
                        style="display:inline-block;vertical-align:middle;margin-right:4px">
                    """.formatted(kind.icon);
            html.append("""
                    <td width="%d%%" align="center" valign="middle" style="padding:0 3px">
                        <a href="%s" style="box-sizing:border-box;display:block;padding:10px 2px;background:%s;
                           color:%s;border:1px solid %s;border-radius:8px;font-family:Arial,sans-serif;
                           font-size:12px;font-weight:bold;text-decoration:none;line-height:18px;text-align:center">%s%s</a>
                    </td>
                    """.formatted(100 / buttons.size(), HtmlUtils.htmlEscape(link.url()), kind.background,
                    kind.color, kind.border, icon, HtmlUtils.htmlEscape(kind.button)));
        }
        return html.append("</tr></table></div>").toString();
    }
}
