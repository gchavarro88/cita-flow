package com.evolthia.citaflow;

import jakarta.servlet.http.HttpServletRequest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.util.WebUtils;

/** A viewer cookie is never a Spring principal, browser_session or bearer credential. */
@RestController
@RequestMapping("/api/v1/showcase")
class ShowcaseController {
    static final String COOKIE = "cf_showcase";
    private static final String SLUG = "master-barber";
    private static final String DATABASE = "citaflow_tenant_master_barber";
    private static final int LIFE = 1800;
    private final SecureRandom random = new SecureRandom();
    private final Map<String, Long> sessions = new HashMap<>();
    private final DemoRateLimit starts = new DemoRateLimit();
    private final DemoRateLimit reads = new DemoRateLimit();
    private final PlatformController platform;
    private final TenantRegistry tenants;
    private final String origin;
    private final long companyId;
    private final boolean enabled;

    ShowcaseController(PlatformController platform, TenantRegistry tenants,
                       @Value("${citaflow.showcase.enabled:false}") boolean enabled,
                       @Value("${citaflow.showcase.company-id:0}") long companyId,
                       @Value("${citaflow.showcase.origin:}") String origin,
                       @Value("${citaflow.demo.enabled:false}") boolean legacy) {
        this.platform = platform;
        this.tenants = tenants;
        this.origin = origin;
        this.companyId = companyId;
        this.enabled = enabled && !legacy && companyId > 0 &&
                origin.matches("https://[a-zA-Z0-9.-]+(:[0-9]+)?|http://127[.]0[.]0[.]1:[0-9]+");
    }

    private void validate(HttpServletRequest req) {
        String source = req.getHeader("Origin");
        if (!enabled || req.getQueryString()!=null || req.getHeader("Authorization")!=null
                || !"1".equals(req.getHeader("X-CitaFlow-Showcase"))
                || (origin.startsWith("https:") && !req.isSecure())
                || ((source!=null || !"GET".equals(req.getMethod())) && !origin.equals(source))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
    }

    private void checkCompany() {
        var company = platform.company(SLUG, true);
        if (company.id()!=companyId || !SLUG.equals(company.slug()) || !DATABASE.equals(company.database())
                || !"America/Bogota".equals(company.zone()) || !"COP".equals(company.currency())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
    }

    private String cookie(HttpServletRequest req) {
        var cookie = WebUtils.getCookie(req, COOKIE);
        return cookie == null ? "" : cookie.getValue();
    }

    private String issue(String value, long seconds) {
        return ResponseCookie.from(COOKIE, value).httpOnly(true).sameSite("Strict")
                .secure(origin.startsWith("https:")).path("/api/v1/showcase").maxAge(seconds).build().toString();
    }

    @Scheduled(fixedDelay = 60000)
    synchronized void cleanup() {
        long now = Instant.now().getEpochSecond();
        sessions.values().removeIf(end -> end <= now);
    }

    private void limit(DemoRateLimit limiter, HttpServletRequest req) {
        if (!limiter.allow(req.getRemoteAddr(),false,System.nanoTime()))
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS);
    }

    @PostMapping(value="/start", consumes=MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<?> start(HttpServletRequest req, @RequestBody Map<String,Object> body) {
        validate(req);
        if (!body.isEmpty()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        limit(starts, req);
        checkCompany();
        var response = ResponseEntity.ok().cacheControl(CacheControl.noStore());
        long now = Instant.now().getEpochSecond();
        synchronized (this) {
            long end = sessions.getOrDefault(cookie(req),0L);
            if (end<=now) {
                if (sessions.size()>=5000) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS);
                byte[] bytes = new byte[32];
                random.nextBytes(bytes);
                String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
                end = now + LIFE;
                sessions.put(token,end);
                response.header(HttpHeaders.SET_COOKIE,issue(token,LIFE));
            }
            return response.body(Map.of("company",SLUG,"role","DEMO_VIEWER","expiresIn",end-now));
        }
    }

    @GetMapping("/snapshot")
    ResponseEntity<?> snapshot(HttpServletRequest req) {
        validate(req);
        synchronized(this) {
            if (sessions.getOrDefault(cookie(req),0L)<=Instant.now().getEpochSecond())
                throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }
        limit(reads,req);
        checkCompany();
        var tenant = tenants.database(DATABASE);
        var tx = new org.springframework.transaction.support.TransactionTemplate(tenant.transaction().getTransactionManager());
        tx.setReadOnly(true);
        tx.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_REPEATABLE_READ);
        var data = tx.execute(status -> ShowcaseView.read(tenant.jdbc()));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(data);
    }

    @PostMapping("/logout")
    synchronized ResponseEntity<Void> logout(HttpServletRequest req) {
        validate(req);
        sessions.remove(cookie(req));
        return ResponseEntity.noContent().header(HttpHeaders.SET_COOKIE,issue("",0)).build();
    }
}
