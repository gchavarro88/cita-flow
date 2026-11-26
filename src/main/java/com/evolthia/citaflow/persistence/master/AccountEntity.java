package com.evolthia.citaflow.persistence.master;

import jakarta.persistence.*;

@Entity
@Table(name = "account")
public class AccountEntity {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    private String subject;
    private boolean enabled;

    protected AccountEntity() {}

    public long id() { return id; }
}
