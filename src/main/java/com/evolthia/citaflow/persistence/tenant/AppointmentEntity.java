package com.evolthia.citaflow.persistence.tenant;

import jakarta.persistence.*;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

@Entity
@Table(name = "appointment")
public class AppointmentEntity {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    @Column(name = "customer_id")
    private long customerId;
    @Column(name = "employee_id")
    private long employeeId;
    @Column(name = "service_id")
    private long serviceId;
    // DATETIME stores the UTC wall time supplied by BookingService.
    @JdbcTypeCode(SqlTypes.LOCAL_DATE_TIME)
    private LocalDateTime starts;
    @JdbcTypeCode(SqlTypes.LOCAL_DATE_TIME)
    private LocalDateTime ends;
    private BigDecimal price;
    @Enumerated(EnumType.STRING)
    private Status status;
    @Column(name = "guest_token_hash")
    private byte[] guestTokenHash;
    @Column(name = "whatsapp_opt_in_phone")
    private String whatsAppOptInPhone;

    protected AppointmentEntity() {}

    public AppointmentEntity(long customerId, long employeeId, long serviceId, LocalDateTime starts, LocalDateTime ends,
                             BigDecimal price, Status status, byte[] guestTokenHash, String whatsAppOptInPhone) {
        this.customerId = customerId;
        this.employeeId = employeeId;
        this.serviceId = serviceId;
        this.starts = starts;
        this.ends = ends;
        this.price = price;
        this.status = status;
        this.guestTokenHash = guestTokenHash;
        this.whatsAppOptInPhone = whatsAppOptInPhone;
    }

    public long id() { return id; }
    public Status status() { return status; }

    public enum Status { PENDING, CONFIRMED, CANCELLED, COMPLETED, NO_SHOW }

    public void edit(long customerId, long employeeId, long serviceId, LocalDateTime starts, LocalDateTime ends,
                     BigDecimal price, Status status) {
        if (this.customerId != customerId) whatsAppOptInPhone = null;
        this.customerId = customerId;
        this.employeeId = employeeId;
        this.serviceId = serviceId;
        this.price = price;
        change(starts, ends, status);
    }

    public void cancel() {
        this.status = Status.CANCELLED;
    }

    public void change(LocalDateTime starts, LocalDateTime ends, Status status) {
        this.starts = starts;
        this.ends = ends;
        this.status = status;
    }
}
