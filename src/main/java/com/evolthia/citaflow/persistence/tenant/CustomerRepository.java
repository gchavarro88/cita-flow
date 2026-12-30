package com.evolthia.citaflow.persistence.tenant;

import java.util.List;
import org.springframework.data.jpa.repository.*;

public interface CustomerRepository extends JpaRepository<CustomerEntity, Long> {
    List<CustomerEntity> findTop200ByOrderById();

}
