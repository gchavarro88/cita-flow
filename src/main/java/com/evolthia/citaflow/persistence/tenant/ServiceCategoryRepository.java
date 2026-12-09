package com.evolthia.citaflow.persistence.tenant;

import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface ServiceCategoryRepository extends JpaRepository<ServiceCategoryEntity, Long> {
    List<ServiceCategoryEntity> findTop200ByOrderById();
}
