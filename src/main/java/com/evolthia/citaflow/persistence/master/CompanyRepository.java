package com.evolthia.citaflow.persistence.master;

import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface CompanyRepository extends JpaRepository<CompanyEntity, Long> {
    Optional<CompanyEntity> findBySlug(String slug);
    List<CompanyEntity> findTop200ByOrderById();
}
