package com.evolthia.citaflow.persistence.tenant;

import jakarta.persistence.*;

@Entity
@Table(name = "service_category")
public class ServiceCategoryEntity {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    private String name;

    protected ServiceCategoryEntity() {}

    public ServiceCategoryEntity(String name) {
        this.name = name;
    }

    public long id() { return id; }
    public String name() { return name; }
}
