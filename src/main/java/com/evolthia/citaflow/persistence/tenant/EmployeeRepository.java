package com.evolthia.citaflow.persistence.tenant;

import java.util.List;
import java.util.Optional;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.*;

public interface EmployeeRepository extends JpaRepository<EmployeeEntity, Long> {
    List<EmployeeEntity> findTop200ByOrderById();

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select e from EmployeeEntity e where e.id = :id")
    Optional<EmployeeEntity> lock(long id);

    @Modifying
    @Query(value = """
            INSERT INTO employee (account_id, name, specialization) VALUES (:account, :name, :specialization)
            ON DUPLICATE KEY UPDATE name = :name, specialization = :specialization
            """, nativeQuery = true)
    void upsert(long account, String name, String specialization);
}
