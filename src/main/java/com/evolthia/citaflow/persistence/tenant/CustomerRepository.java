package com.evolthia.citaflow.persistence.tenant;

import java.util.List;
import org.springframework.data.jpa.repository.*;

public interface CustomerRepository extends JpaRepository<CustomerEntity, Long> {
    List<CustomerEntity> findTop200ByOrderById();

    @Modifying
    @Query(value = """
            INSERT INTO customer (account_id, name, email, phone) VALUES (:account, :name, :email, :phone)
            ON DUPLICATE KEY UPDATE name = :name, email = :email, phone = :phone
            """, nativeQuery = true)
    void upsert(long account, String name, String email, String phone);
}
