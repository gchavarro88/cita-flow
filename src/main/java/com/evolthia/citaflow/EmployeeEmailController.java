package com.evolthia.citaflow;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1/companies/{slug}/employees")
@ConditionalOnProperty(name = "citaflow.auth.mode", havingValue = "local", matchIfMissing = true)
class EmployeeEmailController {
    private final PlatformController platform;
    private final TenantRegistry tenants;
    private final JdbcClient master;

    EmployeeEmailController(PlatformController platform, TenantRegistry tenants, JdbcClient master) {
        this.platform = platform;
        this.tenants = tenants;
        this.master = master;
    }

    @GetMapping("/{id}/email")
    EmailView view(@PathVariable String slug, @PathVariable long id, @AuthenticationPrincipal Jwt jwt) {
        var company = admin(slug, jwt);
        long account = employee(company, id);
        var current = credential(account);
        return new EmailView(current.email(), editable(company.id(), account), pending(company.id(), account, current.email()));
    }

    @PutMapping("/{id}/email")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional(transactionManager="transactionManager", isolation=Isolation.READ_COMMITTED)
    void request(@PathVariable String slug, @PathVariable long id, @AuthenticationPrincipal Jwt jwt,
                 @Valid @RequestBody EmailInput input) {
        var company = admin(slug, jwt);
        long account = employee(company, id);
        lock(account);
        var current = credential(account);
        requireEditable(company.id(), account);
        String requested = LocalAccounts.normalize(input.email());
        if (requested.equals(current.email())) {
            master.sql("DELETE FROM employee_email_request WHERE account_id=? AND company_id=?").params(account, company.id()).update();
            return;
        }
        ensureAvailable(account, requested);
        var now = LocalDateTime.now(ZoneOffset.UTC);
        // A new request supersedes the old one; the employee must explicitly approve the exact address.
        master.sql("DELETE FROM employee_email_request WHERE account_id=?").param(account).update();
        master.sql("""
                INSERT INTO employee_email_request(account_id,company_id,old_email,new_email,requested_at,expires_at)
                VALUES (?,?,?,?,?,?)
                """).params(account, company.id(), current.email(), requested, now, now.plusDays(2)).update();
    }

    @GetMapping("/me/email-request")
    PendingView ownPending(@PathVariable String slug, @AuthenticationPrincipal Jwt jwt) {
        var company = platform.company(slug, true);
        long account = own(company, jwt);
        var current = credential(account);
        return new PendingView(pending(company.id(), account, current.email()));
    }

    @PostMapping("/me/email-request/approve")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional(transactionManager="transactionManager", isolation=Isolation.READ_COMMITTED)
    void approve(@PathVariable String slug, @AuthenticationPrincipal Jwt jwt,
                 @Valid @RequestBody EmailInput input) {
        var company = platform.company(slug, true);
        long account = own(company, jwt);
        lock(account);
        requireEditable(company.id(), account);
        var current = credential(account);
        String requested = LocalAccounts.normalize(input.email());
        if (!requested.equals(pending(company.id(), account, current.email()))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Email request expired or changed");
        }
        ensureAvailable(account, requested);
        try {
            master.sql("UPDATE local_credential SET email=? WHERE account_id=?").params(requested,account).update();
            // Locally registered employees have deterministic subjects based on their original email.
            // Preserve stable account ID; update that subject only if it is the generated employee subject.
            if (current.subject().equals(employeeSubject(slug,current.email()))) {
                master.sql("UPDATE account SET subject=? WHERE id=?")
                        .params(employeeSubject(slug,requested),account).update();
            }
        } catch (DuplicateKeyException ex) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,"Email is unavailable");
        }
        master.sql("DELETE FROM password_recovery WHERE account_id=? AND used_at IS NULL").param(account).update();
        master.sql("DELETE FROM browser_session WHERE account_id=?").param(account).update();
        master.sql("DELETE FROM employee_email_request WHERE account_id=?").param(account).update();
        master.sql("INSERT INTO platform_audit(actor,company_id,action) VALUES (?,?,?)")
                .params(jwt.getSubject(),company.id(),"EMP_EMAIL_CHANGED_"+account).update();
    }

    private PlatformController.Company admin(String slug, Jwt jwt) {
        var company = platform.company(slug,true);
        platform.access(company,jwt).requireCompanyAdmin();
        if (DemoAccess.SUBJECT.equals(jwt.getSubject())) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        return company;
    }

    private long own(PlatformController.Company company, Jwt jwt) {
        var access = platform.access(company,jwt);
        if (!access.roles().contains(PlatformController.Role.EMPLOYEE) || access.account()==null
                || !tenants.database(company.database()).jdbc().sql("SELECT COUNT(*) FROM employee WHERE account_id=?")
                    .param(access.account()).query(Long.class).single().equals(1L))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        return access.account();
    }

    private long employee(PlatformController.Company company,long employeeId) {
        return tenants.database(company.database()).jdbc().sql("SELECT account_id FROM employee WHERE id=?")
                .param(employeeId).query(Long.class).optional().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    private void lock(long account) {
        master.sql("SELECT id FROM account WHERE id=? AND enabled=TRUE FOR UPDATE").param(account).query(Long.class)
                .optional().orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN));
    }

    private Credential credential(long account) {
        return master.sql("""
                SELECT l.email,a.subject FROM local_credential l JOIN account a ON a.id=l.account_id
                WHERE l.account_id=? AND l.super_admin=FALSE
                """).param(account).query((rs,i)->new Credential(rs.getString(1),rs.getString(2))).optional()
                .orElseThrow(()->new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    private boolean editable(long company,long account) {
        // A company admin must never change a global identity shared with another company or role.
        return master.sql("""
                SELECT COUNT(*) FROM membership WHERE account_id=?
                """).param(account).query(Long.class).single()==1L
                && master.sql("""
                SELECT COUNT(*) FROM membership m JOIN account a ON a.id=m.account_id
                WHERE m.account_id=? AND m.company_id=? AND m.role='EMPLOYEE' AND a.enabled=TRUE
                """).params(account,company).query(Long.class).single()==1L;
    }

    private void requireEditable(long company,long account) {
        if(!editable(company,account)) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
    }

    private String pending(long company,long account,String email) {
        return master.sql("""
                SELECT new_email FROM employee_email_request
                WHERE company_id=? AND account_id=? AND old_email=? AND expires_at>?
                """).params(company,account,email,LocalDateTime.now(ZoneOffset.UTC)).query(String.class).optional().orElse(null);
    }

    private void ensureAvailable(long account,String email) {
        if(master.sql("SELECT COUNT(*) FROM local_credential WHERE email=? AND account_id<>?")
                .params(email,account).query(Long.class).single()!=0L)
            throw new ResponseStatusException(HttpStatus.CONFLICT,"Email is unavailable");
    }

    static String employeeSubject(String slug,String email) {
        return "citaflow:employee:"+UUID.nameUUIDFromBytes((slug+":"+email).getBytes(StandardCharsets.UTF_8));
    }
    private record Credential(String email,String subject) {}
    record EmailView(String email,boolean editable,String pendingEmail) {}
    record PendingView(String pendingEmail) {}
    record EmailInput(@NotBlank @Email(regexp=ContactValidation.EMAIL) @Size(max=254) String email) {}
}
