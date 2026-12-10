package com.evolthia.citaflow.persistence.tenant;

import java.util.List;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;

public interface ServiceRepository extends JpaRepository<ServiceEntity, Long> {
    @EntityGraph(attributePaths = "category")
    List<ServiceEntity> findTop200ByOrderById();

    @EntityGraph(attributePaths = "category")
    List<ServiceEntity> findAllByOrderById();
}
