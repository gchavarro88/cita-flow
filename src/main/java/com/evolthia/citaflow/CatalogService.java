package com.evolthia.citaflow;

import com.evolthia.citaflow.persistence.tenant.*;
import java.time.LocalTime;
import java.util.List;
import java.util.stream.Collectors;
import java.math.BigDecimal;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
class CatalogService {
    private final TenantPersistence persistence;
    private final CustomerRepository customers;
    private final EmployeeRepository employees;
    private final ServiceCategoryRepository categories;
    private final ServiceRepository services;

    CatalogService(TenantPersistence persistence, CustomerRepository customers, EmployeeRepository employees,
                   ServiceCategoryRepository categories, ServiceRepository services) {
        this.persistence = persistence;
        this.customers = customers;
        this.employees = employees;
        this.categories = categories;
        this.services = services;
    }

    List<CustomerView> customers(String database) {
        return persistence.read(database, () -> customers.findTop200ByOrderById().stream()
                .map(customer -> new CustomerView(customer.id(), customer.name(), customer.email(), customer.phone()))
                .toList());
    }

    void saveCustomer(String database, Long account, OperationsController.Profile profile) {
        persistence.write(database, () -> {
            if (account == null) {
                customers.save(new CustomerEntity(profile.name(), profile.email(), profile.phone()));
            } else {
                customers.upsert(account, profile.name(), profile.email(), profile.phone());
            }
            return null;
        });
    }

    void updateCustomer(String database, long id, OperationsController.CustomerUpdate input) {
        persistence.write(database, () -> {
            var customer = customers.findById(id)
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Customer not found"));
            customer.update(input.name(), input.email(), input.phone());
            return null;
        });
    }

    List<EmployeeView> employees(String database) {
        return persistence.read(database, () -> {
            var staff = employees.findTop200ByOrderById();
            if (staff.isEmpty()) return List.of();

            var ids = staff.stream().map(EmployeeEntity::id).toList();
            var assignedServices = persistence.jdbc().sql("""
                    SELECT es.employee_id, s.id, s.name, sc.name AS category
                    FROM employee_service es
                    JOIN service s ON s.id = es.service_id
                    LEFT JOIN service_category sc ON sc.id = s.category_id
                    WHERE es.employee_id IN (:ids)
                    ORDER BY es.employee_id, s.name, s.id
                    """).param("ids", ids).query((rs, row) -> new EmployeeService(
                            rs.getLong("employee_id"),
                            new OperationsController.AssignedService(rs.getLong("id"), rs.getString("name"),
                                    rs.getString("category"))))
                    .list().stream().collect(Collectors.groupingBy(EmployeeService::employeeId,
                            Collectors.mapping(EmployeeService::service, Collectors.toList())));
            var schedules = persistence.jdbc().sql("""
                    SELECT employee_id, weekday, starts, ends
                    FROM employee_schedule WHERE employee_id IN (:ids)
                    ORDER BY employee_id, weekday
                    """).param("ids", ids).query((rs, row) -> new EmployeeSchedule(
                            rs.getLong("employee_id"), new Workday(rs.getInt("weekday"),
                                    rs.getObject("starts", LocalTime.class).toString(),
                                    rs.getObject("ends", LocalTime.class).toString())))
                    .list().stream().collect(Collectors.groupingBy(EmployeeSchedule::employeeId,
                            Collectors.mapping(EmployeeSchedule::workday, Collectors.toList())));
            return staff.stream().map(employee -> new EmployeeView(employee.id(), employee.name(),
                    employee.specialization(), employee.active(), assignedServices.getOrDefault(employee.id(), List.of()),
                    schedules.getOrDefault(employee.id(), List.of()))).toList();
        });
    }

    void saveEmployee(String database, long account, OperationsController.Employee employee) {
        persistence.write(database, () -> {
            employees.upsert(account, employee.name(), employee.specialization());
            return null;
        });
    }

    List<CategoryView> categories(String database) {
        return persistence.read(database, () -> categories.findAllByOrderById().stream()
                .map(category -> new CategoryView(category.id(), category.name())).toList());
    }

    void deleteCategory(String database, long id) {
        persistence.write(database, () -> {
            var category = categories.findById(id)
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Category not found"));
            categories.delete(category);
            return null;
        });
    }

    void createCategory(String database, String name) {
        persistence.write(database, () -> categories.save(new ServiceCategoryEntity(name)));
    }

    void createService(String database, OperationsController.Service service) {
        persistence.write(database, () -> {
            var category = service.categoryId() == null ? null : categories.findById(service.categoryId())
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "Invalid category"));
            return services.save(new ServiceEntity(category, service.name(), service.price(), service.durationMinutes()));
        });
    }

    void updateService(String database, long id, OperationsController.Service input) {
        persistence.write(database, () -> {
            var service = services.findById(id)
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Service not found"));
            var category = input.categoryId() == null ? null : categories.findById(input.categoryId())
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "Invalid category"));
            service.update(category, input.name(), input.price(), input.durationMinutes());
            return null;
        });
    }

    void deleteService(String database, long id) {
        persistence.write(database, () -> {
            var service = services.findById(id)
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Service not found"));
            persistence.jdbc().sql("DELETE FROM employee_service WHERE service_id = ?").param(id).update();
            services.delete(service);
            services.flush();
            return null;
        });
    }

    List<ServiceView> services(String database) {
        return persistence.read(database, () -> services.findTop200ByOrderById().stream()
                .map(CatalogService::serviceView).toList());
    }

    List<ServiceView> allServices(String database) {
        return persistence.read(database, () -> services.findAllByOrderById().stream()
                .map(CatalogService::serviceView).toList());
    }

    private static ServiceView serviceView(ServiceEntity service) {
        return new ServiceView(service.id(), service.categoryName(), service.name(), service.price(),
                service.durationMinutes());
    }

    record CustomerView(long id, String name, String email, String phone) {}
    record EmployeeView(long id, String name, String specialization, boolean active,
                        List<OperationsController.AssignedService> services, List<Workday> schedule) {}
    record Workday(int weekday, String starts, String ends) {}
    private record EmployeeService(long employeeId, OperationsController.AssignedService service) {}
    private record EmployeeSchedule(long employeeId, Workday workday) {}
    record CategoryView(long id, String name) {}
    record ServiceView(long id, String category, String name, BigDecimal price,
                       @com.fasterxml.jackson.annotation.JsonProperty("duration_minutes") int durationMinutes) {}
}
