package com.evolthia.citaflow;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
class DemoAccess {
    static final String SUBJECT = "citaflow:demo:master-barber";
    static final String SLUG = "master-barber";
    private static final Pattern READ = Pattern.compile("/api/v1/companies/master-barber/"
            + "(appointments(/report)?|employees(/[0-9]+/(schedule|services))?|customers|categories|services|profile|closures"
            + "|retention/report|reminders(/channels|/templates)?|appointment-email-templates)");
    private static final Set<String> POST = Set.of("/api/v1/auth/demo/start", "/api/v1/auth/demo/reserve", "/api/v1/public/master-barber/appointments", "/api/v1/auth/login", "/api/v1/auth/session",
            "/api/v1/auth/logout", "/api/v1/auth/demo/exchange", "/api/v1/auth/demo/resume",
            "/api/v1/auth/demo/logout", "/api/v1/platform/demo", "/api/v1/platform/demo/revoke");
    private final JdbcClient db;
    private final TenantRegistry tenants;
    private final DemoRateLimit limiter = new DemoRateLimit();
    final boolean enabled;
    final boolean publicEntry;
    final String origin;

    DemoAccess(JdbcClient db, TenantRegistry tenants, @Value("${citaflow.demo.enabled:false}") boolean enabled,
               @Value("${citaflow.demo.public-entry:false}") boolean publicEntry,
               @Value("${citaflow.demo.origin:}") String origin,
               @Value("${citaflow.auth.mode:local}") String mode,
               @Value("${CITAFLOW_WHATSAPP_BOOKING_ENABLED:false}") boolean whatsapp,
               @Value("${CITAFLOW_WHATSAPP_REMINDER_ENABLED:false}") boolean whatsappReminder,
               @Value("${citaflow.renewals.enabled:false}") boolean renewals,
               @Value("${CITAFLOW_GRAPH_MAIL_ENABLED:false}") boolean graph,
               @Value("${SPRING_MAIL_HOST:}") String smtp) {
        this.db = db;
        this.tenants = tenants;
        if (enabled && !"citaflow_demo".equals(db.sql("SELECT DATABASE()").query(String.class).single())) {
            throw new IllegalArgumentException("Use a dedicated citaflow_demo database");
        }
        this.enabled = enabled;
        this.publicEntry = enabled && publicEntry;
        if (enabled && (!mode.equals("local") || whatsapp || whatsappReminder || renewals || graph || !smtp.isBlank())) {
            throw new IllegalArgumentException("Demo requires local auth and all outbound notifications disabled");
        }
        this.origin = origin;
        if (this.enabled && !origin.matches("https://[a-zA-Z0-9.-]+(:[0-9]+)?|http://127[.]0[.]0[.]1:[0-9]+")) {
            throw new IllegalArgumentException("Demo requires a trusted HTTPS origin or loopback");
        }
    }

    void requirePublicOrigin(HttpServletRequest request) {
        if (!publicEntry || !origin.equals(request.getHeader("Origin"))
                || (origin.startsWith("https:") && !request.isSecure())) {
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.FORBIDDEN);
        }
    }

    BookingService.Guest fictitiousGuest(String slug, BookingService.Guest guest) {
        if (!enabled) return guest;
        if (!SLUG.equals(slug) || account() == null) {
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.FORBIDDEN);
        }
        // Never persist contact details supplied by visitors in the shared demo.
        String code = java.util.UUID.randomUUID().toString().substring(0, 8);
        return new BookingService.Guest("Cliente Demo " + code, "demo-" + code + "@example.test", null, false);
    }

    // Never infer that an existing customer with the same slug is a demonstration.
    Long account() {
        if (!enabled) return null;
        Long identity = db.sql("""
                SELECT a.id FROM demo_instance d JOIN company c ON c.id=d.company_id
                JOIN account a ON a.id=d.account_id JOIN membership m ON m.account_id=a.id AND m.company_id=c.id
                JOIN subscription s ON s.company_id=c.id
                WHERE DATABASE()='citaflow_demo' AND c.slug='master-barber' AND c.status='ACTIVE'
                AND c.database_name='citaflow_tenant_master_barber' AND a.enabled AND a.subject=?
                AND m.role='COMPANY_ADMIN' AND s.expires_at_utc > UTC_TIMESTAMP()
                AND NOT EXISTS(SELECT 1 FROM local_credential WHERE account_id=a.id)
                AND NOT EXISTS(SELECT 1 FROM membership WHERE account_id=a.id
                    AND (company_id<>c.id OR role<>'COMPANY_ADMIN'))
                """).param(SUBJECT).query(Long.class).optional().orElse(null);
        if (identity == null) return null;
        var tenant = tenants.database("citaflow_tenant_master_barber").jdbc();
        return tenant.sql("""
                SELECT EXISTS(SELECT 1 FROM information_schema.tables
                WHERE table_schema=DATABASE() AND table_name='synthetic_demo_only')
                """).query(Boolean.class).single() ? identity : null;
    }

    OncePerRequestFilter guard() {
        return new OncePerRequestFilter() {
            @Override protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res,
                    FilterChain chain) throws IOException, ServletException {
                var auth = SecurityContextHolder.getContext().getAuthentication();
                String path = req.getRequestURI();
                // A viewer request cannot fall through to public booking or ordinary APIs.
                if (!path.startsWith("/api/v1/showcase/") && (req.getHeader("X-CitaFlow-Showcase") != null
                        || org.springframework.web.util.WebUtils.getCookie(req, ShowcaseController.COOKIE) != null)) {
                    res.setStatus(403);
                    return;
                }
                boolean get = req.getMethod().equals("GET");
                boolean start = path.equals("/api/v1/auth/demo/start");
                boolean reserve = path.equals("/api/v1/auth/demo/reserve");
                boolean publicLink = "1".equals(req.getHeader("X-CitaFlow-Demo"));
                if ((publicLink || start || reserve) && !publicEntry) {
                    res.setStatus(403);
                    return;
                }
                if (enabled && path.startsWith("/api/v1/public/") && !path.startsWith("/api/v1/public/master-barber/")) {
                    res.setStatus(403);
                    return;
                }
                if (enabled && (start || reserve || path.equals("/api/v1/public/master-barber/appointments"))
                        && !limiter.allow(req.getRemoteAddr(), !start, System.nanoTime())) {
                    res.setHeader("Retry-After", "60");
                    res.setStatus(429);
                    return;
                }
                if (publicLink && get && path.startsWith("/api/v1/public/") && account() == null) {
                    res.setStatus(403);
                    return;
                }
                if (auth != null && auth.getPrincipal() instanceof Jwt jwt && SUBJECT.equals(jwt.getSubject())) {
                    if (!get || !READ.matcher(path).matches() || !SLUG.equals(jwt.getClaimAsString("company"))
                            || !"COMPANY_ADMIN".equals(jwt.getClaimAsString("role")) || account() == null) {
                        res.setStatus(403);
                        return;
                    }
                } else if (enabled && !get && !(req.getMethod().equals("POST") && POST.contains(path))) {
                    // Includes anonymous writes, marketing, password changes and notification endpoints.
                    res.setStatus(403);
                    return;
                }
                chain.doFilter(req, res);
            }
        };
    }
}
