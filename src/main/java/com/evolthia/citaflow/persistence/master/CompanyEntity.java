package com.evolthia.citaflow.persistence.master;

import jakarta.persistence.*;

@Entity
@Table(name = "company")
public class CompanyEntity {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    private String slug;
    private String name;
    @Column(name = "zone_id")
    private String zone;
    private String currency;
    @Column(name = "database_name")
    private String database;
    private String status;
    @Column(name = "initial_admin_subject")
    private String initialAdminSubject;

    protected CompanyEntity() {}

    public long id() { return id; }
    public String slug() { return slug; }
    public String name() { return name; }
    public String zone() { return zone; }
    public String currency() { return currency; }
    public String database() { return database; }
    public String status() { return status; }
    public String initialAdminSubject() { return initialAdminSubject; }
}
