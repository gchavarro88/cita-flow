package com.evolthia.citaflow;

import org.springframework.web.util.HtmlUtils;

final class EmailLayout {
    private EmailLayout() {}

    record Action(String label, String url) {}

    static String render(String subject, String text, int imageCount, String setupUrl, String actionLabel, java.util.List<Action> actions) {
        var images = new StringBuilder();
        for (int index = 0; index < imageCount; index++) {
            images.append("""
                    <p style="margin:24px 0 0"><img src="cid:template-image-%d" alt="Imagen de la notificación"
                        style="display:block;max-width:100%%;height:auto;border-radius:12px"></p>
                    """.formatted(index));
        }
        String action = setupUrl == null ? "" : """
                <p style="margin:28px 0 0"><a href="%s"
                    style="display:inline-block;padding:13px 20px;background:#144b32;color:#ffffff;
                    font-weight:bold;text-decoration:none;border-radius:8px">%s</a></p>
                """.formatted(HtmlUtils.htmlEscape(setupUrl), HtmlUtils.htmlEscape(actionLabel));
        for (var link : actions) {
            action += """
                    <p style="margin:14px 0 0"><a href="%s"
                    style="display:inline-block;padding:12px 18px;background:#144b32;color:white;
                    font-weight:bold;text-decoration:none;border-radius:8px">%s</a></p>
                    """.formatted(HtmlUtils.htmlEscape(link.url()), HtmlUtils.htmlEscape(link.label()));
        }
        if (actions.stream().anyMatch(link -> link.label().contains("calendario"))) {
            action += "<p>Para Apple Calendar (iPhone) u otros calendarios, abre el archivo cita.ics adjunto.</p>";
        }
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
                    <img src="cid:citaflow-logo" width="148" alt="Logo de la empresa"
                        style="display:block;width:148px;max-width:100%%;height:auto">
                    <h1 style="margin:16px 0 0;color:#ffffff;font-size:24px;line-height:1.25">%s</h1>
                </td></tr>
                <tr><td style="padding:24px;font-size:16px;line-height:1.65;overflow-wrap:anywhere">
                    %s%s%s
                </td></tr>
                <tr><td style="padding:16px 24px;border-top:1px solid #e1efe7;font-size:13px;color:#40624e">
                    CitaFlow · Reservas y gestión de citas<br>
                    <a href="https://evolthia.com/" style="color:#144b32;text-decoration:underline">Powered by Evolthia</a>
                </td></tr>
                </table></td></tr></table></body></html>
                """.formatted(HtmlUtils.htmlEscape(subject),
                HtmlUtils.htmlEscape(text).replace("\r\n", "\n").replace("\r", "\n").replace("\n", "<br>"),
                images, action);
    }
}
