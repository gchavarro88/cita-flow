package com.evolthia.citaflow;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;
import org.springframework.jdbc.core.simple.JdbcClient;

/** No names of people, contacts, account IDs, guest tokens, message text or attachments. */
final class ShowcaseView {
    private static final Set<String> SERVICES = Set.of("Corte Hombre","Corte Mujer","Corte Niño",
            "Cambio de Color","Rayitos","Uñas Mujer","Masaje Relajante","Masaje Terapeutico",
            "Corte y Cepillado","Masaje Reductor","Corte clásico","Perfilado de barba","Corte y barba","Diseño de cejas");

    static Map<String,Object> read(JdbcClient db) {
        var clients = new HashMap<Long,Integer>();
        var staff = new HashMap<Long,Integer>();
        var offerings = new HashMap<Long,Integer>();
        var customers = db.sql("SELECT id FROM customer ORDER BY id").query((r,i)-> {
            clients.put(r.getLong(1),i+1);
            return Map.of("id",i+1,"name","Cliente "+(i+1));
        }).list();
        var services = db.sql("SELECT id,name,price,duration_minutes FROM service ORDER BY id").query((r,i)-> {
            offerings.put(r.getLong(1),i+1);
            String label = r.getString(2);
            return Map.of("id",i+1,"name",SERVICES.contains(label)?label:"Servicio "+(i+1),
                    "price",r.getBigDecimal(3),"duration_minutes",r.getInt(4));
        }).list();
        var assignments = new HashMap<Long,List<Integer>>();
        db.sql("SELECT employee_id,service_id FROM employee_service").query(r-> {
            while(r.next()) assignments.computeIfAbsent(r.getLong(1),k->new ArrayList<>()).add(offerings.get(r.getLong(2)));
            return true;
        });
        var hours = new HashMap<Long,List<Map<String,Object>>>();
        db.sql("SELECT employee_id,weekday,starts,ends FROM employee_schedule ORDER BY weekday").query(r-> {
            while(r.next()) hours.computeIfAbsent(r.getLong(1),k->new ArrayList<>()).add(
                    Map.of("weekday",r.getInt(2),"starts",r.getString(3),"ends",r.getString(4)));
            return true;
        });
        var employees = db.sql("SELECT id,active FROM employee ORDER BY id").query((r,i)-> {
            long id = r.getLong(1);
            staff.put(id,i+1);
            return Map.of("id",i+1,"name","Profesional "+(i+1),"active",r.getBoolean(2),
                    "schedule",hours.getOrDefault(id,List.of()),"serviceIds",assignments.getOrDefault(id,List.of()));
        }).list();
        var appointments = db.sql("""
                SELECT customer_id,employee_id,service_id,starts,ends,status,price FROM appointment
                ORDER BY starts,employee_id,id
                """).query((r,i)-> Map.of("id",i+1,"customerId",clients.get(r.getLong(1)),
                "employeeId",staff.get(r.getLong(2)),"serviceId",offerings.get(r.getLong(3)),
                "start",r.getObject(4,LocalDateTime.class).toInstant(ZoneOffset.UTC),
                "end",r.getObject(5,LocalDateTime.class).toInstant(ZoneOffset.UTC),
                "state",r.getString(6),"price",r.getBigDecimal(7))).list();
        var reminders = db.sql("""
                SELECT customer_id,scheduled_at,status,COALESCE(whatsapp_status,'SKIPPED')
                FROM scheduled_reminder ORDER BY scheduled_at,id
                """).query((r,i)-> Map.of("id",i+1,"recipient","Cliente "+clients.getOrDefault(r.getLong(1),i+1),
                "start",r.getObject(2,LocalDateTime.class).toInstant(ZoneOffset.UTC),
                "state",r.getString(3),"whatsAppState",r.getString(4))).list();
        var closures = db.sql("SELECT closed_on,kind FROM business_closure ORDER BY closed_on")
                .query((r,i)->Map.of("date",r.getString(1),"kind",r.getString(2))).list();
        return Map.of("customers",customers,"employees",employees,"services",services,
                "appointments",appointments,"reminders",reminders,"closures",closures);
    }
}
