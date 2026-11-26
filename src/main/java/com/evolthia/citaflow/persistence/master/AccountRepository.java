package com.evolthia.citaflow.persistence.master;

import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface AccountRepository extends JpaRepository<AccountEntity, Long> {
    Optional<AccountEntity> findBySubjectAndEnabledTrue(String subject);
}
