package com.evolthia.citaflow.persistence.tenant;

import jakarta.persistence.*;

@Entity
@Table(name = "customer")
public class CustomerEntity {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    @Column(name = "account_id")
    private Long accountId;
    private String name;
    private String email;
    private String phone;

    protected CustomerEntity() {}

    public CustomerEntity(String name, String email, String phone) {
        update(name, email, phone);
    }

    public void update(String name, String email, String phone) {
        this.name = name;
        this.email = email;
        this.phone = phone;
    }

    public long id() { return id; }
    public String name() { return name; }
    public String email() { return email; }
    public String phone() { return phone; }
}
