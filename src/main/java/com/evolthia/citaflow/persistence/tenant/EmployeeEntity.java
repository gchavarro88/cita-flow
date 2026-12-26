package com.evolthia.citaflow.persistence.tenant;

import jakarta.persistence.*;

@Entity
@Table(name = "employee")
public class EmployeeEntity {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    @Column(name = "account_id")
    private Long accountId;
    private String name;
    private String specialization;
    private boolean active;

    public boolean active() { return active; }

    protected EmployeeEntity() {}

    public long id() { return id; }
    public String name() { return name; }
    public String specialization() { return specialization; }
}
