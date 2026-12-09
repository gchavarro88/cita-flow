package com.evolthia.citaflow;

import com.evolthia.citaflow.persistence.tenant.*;
import java.util.List;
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
        return persistence.read(database, () -> employees.findTop200ByOrderById().stream()
                .map(employee -> new EmployeeView(employee.id(), employee.name(), employee.specialization()))
                .toList());
    }

    void saveEmployee(String database, long account, OperationsController.Employee employee) {
        persistence.write(database, () -> {
            employees.upsert(account, employee.name(), employee.specialization());
            return null;
        });
    }

    List<CategoryView> categories(String database) {
        return persistence.read(database, () -> categories.findTop200ByOrderById().stream()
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
                .map(service -> new ServiceView(service.id(), service.categoryName(), service.name(), service.price(),
                        service.durationMinutes())).toList());
    }

    record CustomerView(long id, String name, String email, String phone) {}
    record EmployeeView(long id, String name, String specialization) {}
    record CategoryView(long id, String name) {}
    record ServiceView(long id, String category, String name, BigDecimal price,
                       @com.fasterxml.jackson.annotation.JsonProperty("duration_minutes") int durationMinutes) {}
}
