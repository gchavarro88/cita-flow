package com.evolthia.citaflow;

import jakarta.validation.Valid;
import java.util.Map;
import org.springframework.http.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

@RestController
class MarketingCampaignController {
    private final PlatformController platform;
    private final MarketingCampaigns campaigns;

    MarketingCampaignController(PlatformController platform, MarketingCampaigns campaigns) {
        this.platform = platform;
        this.campaigns = campaigns;
    }

    @GetMapping("/api/v1/companies/{slug}/marketing-campaigns")
    MarketingCampaigns.View view(@PathVariable String slug, @AuthenticationPrincipal Jwt jwt) {
        var company = platform.company(slug, true);
        requireRealAdmin(company, jwt);
        return campaigns.view(company);
    }

    @PostMapping(path="/api/v1/companies/{slug}/marketing-campaigns", consumes=MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseStatus(HttpStatus.ACCEPTED)
    Map<String,String> send(@PathVariable String slug, @AuthenticationPrincipal Jwt jwt,
                            @Valid @RequestPart("campaign") MarketingCampaigns.Input input,
                            @RequestPart(value="image", required=false) MultipartFile image) {
        var company = platform.company(slug, true);
        var access = requireRealAdmin(company, jwt);
        return platform.withCompanyLock(company,
                () -> Map.of("id", campaigns.enqueue(company, access.account(), input, image)));
    }

    private PlatformController.Access requireRealAdmin(PlatformController.Company company, Jwt jwt) {
        if (DemoAccess.SUBJECT.equals(jwt.getSubject())) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        var access = platform.access(company, jwt);
        access.requireCompanyAdmin();
        return access;
    }

    @GetMapping(path="/api/v1/public/{slug}/marketing-unsubscribe", produces=MediaType.TEXT_HTML_VALUE)
    ResponseEntity<String> confirm(@PathVariable String slug, @RequestParam String token) {
        if (!token.matches(MarketingCampaigns.TOKEN_PATTERN)) return page("Enlace no válido.", "");
        // GET is read-only: mail security scanners must not accidentally unsubscribe a client.
        return page("Dejar de recibir publicidad", """
                <p>Si ya no deseas recibir campañas de este negocio, confirma tu decisión.</p>
                <form method="post" action="marketing-unsubscribe"><input type="hidden" name="token" value="%s">
                <button type="submit">Confirmar baja</button></form>
                """.formatted(token));
    }

    @PostMapping(path="/api/v1/public/{slug}/marketing-unsubscribe",
            consumes=MediaType.APPLICATION_FORM_URLENCODED_VALUE, produces=MediaType.TEXT_HTML_VALUE)
    ResponseEntity<String> unsubscribe(@PathVariable String slug, @RequestParam String token) {
        boolean removed = token.matches(MarketingCampaigns.TOKEN_PATTERN)
                && campaigns.unsubscribe(platform.registeredCompany(slug, false), token);
        return page(removed ? "Ya no recibirás campañas de este negocio." : "Enlace no válido.", "");
    }

    private ResponseEntity<String> page(String title, String content) {
        return ResponseEntity.ok().contentType(MediaType.TEXT_HTML).cacheControl(CacheControl.noStore())
                .header("Referrer-Policy", "no-referrer")
                .header("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'; form-action 'self'; frame-ancestors 'none'; base-uri 'none'")
                .body("""
                        <!doctype html><html lang="es"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
                        <title>CitaFlow · Preferencias de correo</title><style>body{font-family:system-ui;margin:2rem;color:#163d2c}main{max-width:35rem;margin:auto}button{font:inherit;padding:.8rem;background:#14633e;color:white;border:0;border-radius:.5rem;cursor:pointer}</style></head>
                        <body><main><h1>%s</h1>%s<p>Estas preferencias no modifican tus notificaciones de citas.</p></main></body></html>
                        """.formatted(title,content));
    }

    @ExceptionHandler(ResponseStatusException.class)
    ProblemDetail status(ResponseStatusException failure) {
        return failure.getBody();
    }
}
