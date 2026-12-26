package com.evolthia.citaflow;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Component
class BrowserSessionCleanup {
    private final JdbcClient master;

    BrowserSessionCleanup(JdbcClient master) {
        this.master = master;
    }

    // A consistent read avoids locking the expiration index. Lock only individual
    // primary keys, skipping rows held by another worker or a concurrent logout.
    @Scheduled(fixedDelayString = "${citaflow.auth.cleanup-ms:60000}",
            initialDelayString = "${citaflow.auth.cleanup-ms:60000}")
    @Transactional(transactionManager = "transactionManager", isolation = Isolation.READ_COMMITTED)
    public void clean() {
        var candidates = master.sql("""
                SELECT token_hash FROM browser_session
                WHERE expires_at <= UTC_TIMESTAMP(6)
                ORDER BY expires_at, token_hash LIMIT 100
                """).query((rs, row) -> rs.getBytes(1)).list();
        if (candidates.isEmpty()) return;

        var locked = master.sql("""
                SELECT token_hash FROM browser_session FORCE INDEX (PRIMARY)
                WHERE token_hash IN (:ids) AND expires_at <= UTC_TIMESTAMP(6)
                FOR UPDATE SKIP LOCKED
                """).param("ids", candidates).query((rs, row) -> rs.getBytes(1)).list();
        if (!locked.isEmpty()) {
            master.sql("""
                    DELETE s FROM browser_session s FORCE INDEX (PRIMARY)
                    WHERE token_hash IN (:ids) AND expires_at <= UTC_TIMESTAMP(6)
                    """).param("ids", locked).update();
        }
    }
}
