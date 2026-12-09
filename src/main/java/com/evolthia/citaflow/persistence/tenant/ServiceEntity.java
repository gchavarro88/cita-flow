package com.evolthia.citaflow.persistence.tenant;

import jakarta.persistence.*;
import java.math.BigDecimal;

@Entity
@Table(name = "service")
public class ServiceEntity {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    private BigDecimal price;
    private String name;
    @Column(name = "duration_minutes")
    private int durationMinutes;
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "category_id")
    private ServiceCategoryEntity category;

    protected ServiceEntity() {}

    public ServiceEntity(ServiceCategoryEntity category, String name, BigDecimal price, int durationMinutes) {
        this.category = category;
        this.name = name;
        this.price = price;
        this.durationMinutes = durationMinutes;
    }

    public void update(ServiceCategoryEntity category, String name, BigDecimal price, int durationMinutes) {
        this.category = category;
        this.name = name;
        this.price = price;
        this.durationMinutes = durationMinutes;
    }

    public String categoryName() { return category == null ? null : category.name(); }

    public long id() { return id; }
    public BigDecimal price() { return price; }
    public String name() { return name; }
    public int durationMinutes() { return durationMinutes; }
}
