import java.sql.*;
import java.time.*;
import java.util.*;

// Run with Connector/J. No application events, triggers, outbound messages or reminder jobs.
class Seed90 {
    static final String TENANT = "citaflow_tenant_master_barber";
    static final String PREFIX = "cf-demo-202612-202701-";
    static final String BATCH = " FROM appointment a JOIN customer c ON a.customer_id=c.id WHERE c.email LIKE '"+PREFIX+"%@example.test'";
    record Slot(long employee, long service, LocalDateTime start, LocalDateTime end) {}
    static void check(boolean ok, String message) {
        if (!ok) throw new IllegalStateException(message);
    }
    static long number(Statement s, String sql) throws SQLException {
        try (var r=s.executeQuery(sql)) {
            check(r.next(), "Falta registro requerido");
            long value=r.getLong(1);
            check(!r.next(), "Resultado ambiguo");
            return value;
        }
    }
    static String env(String key) {
        String value=System.getenv(key);
        check(value!=null && !value.isBlank(),key+" requerido");
        return value;
    }
    public static void main(String[] args) throws Exception {
        String master=env("CF_MASTER"), host=env("CF_DB_HOST");
        boolean local=host.matches("127[.]0[.]0[.]1:[0-9]+") && master.equals("citaflow_demo");
        check(master.matches("[a-zA-Z0-9_]+") && host.matches("[a-zA-Z0-9.-]+(:[0-9]+)?"),"Servidor inválido");
        boolean apply=args.length==2 && args[0].equals("--apply-master-barber");
        check(apply || args.length==0,"Sin argumentos para simulación");
        String password=local?env("CF_LOCAL_SECRET"):new String(System.console().readPassword("Contraseña MySQL: "));
        try(var db=DriverManager.getConnection("jdbc:mysql://"+host+"/"+master+"?sslMode="+
                (local?"REQUIRED":"VERIFY_IDENTITY")+"&connectionTimeZone=UTC",env("CF_DB_USER"),password);
            var s=db.createStatement()) {
            s.execute("SET innodb_lock_wait_timeout=5");
            s.execute("SET time_zone='+00:00'");
            db.setTransactionIsolation(Connection.TRANSACTION_SERIALIZABLE);
            db.setAutoCommit(false);
            try {
                long id=number(s,"SELECT id FROM company WHERE BINARY slug='master-barber' AND LOWER(TRIM(name))='master barber' "+
                        "AND BINARY database_name='"+TENANT+"' AND status='ACTIVE' AND zone_id='America/Bogota' AND currency='COP' FOR SHARE");
                check(number(s,"SELECT COUNT(*) FROM company WHERE database_name='"+TENANT+"'")==1,"Base compartida");
                System.out.println("Master Barber · master-barber · "+TENANT+" · companyId="+id);
                check(!apply || (id>0 && Long.toString(id).equals(args[1])),"ID incorrecto");
                s.execute("USE "+TENANT);
                if(local) number(s,"SELECT COUNT(*) FROM synthetic_demo_only");
                check(number(s,"SELECT COUNT(*) FROM information_schema.triggers WHERE trigger_schema=DATABASE()")==0,"Revisar triggers");
                check(number(s,"SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND engine='InnoDB' AND table_name IN ('customer','appointment','appointment_history')")==3,"Se requiere InnoDB");
                check(number(s,"SELECT id FROM calendar_guard WHERE id=1 FOR UPDATE")==1,"Calendario sin protección");
                long previous=number(s,"SELECT COUNT(*) FROM customer WHERE email LIKE '"+PREFIX+"%@example.test'");
                if(previous!=0) {
                    check(previous==90 && number(s,"SELECT COUNT(*)"+BATCH)==90 && number(s,"SELECT COUNT(DISTINCT c.email)"+BATCH)==90,"Lote parcial, revisar");
                    System.out.println("Lote existente. Sin cambios.");
                    return;
                }
                long reminders=number(s,"SELECT COUNT(*) FROM scheduled_reminder");
                var days=new TreeMap<LocalDate,List<Slot>>();
                try(var r=s.executeQuery("""
                    WITH RECURSIVE dates(d) AS (
                      SELECT DATE('2026-12-01') UNION ALL SELECT d+INTERVAL 1 DAY FROM dates WHERE d<'2027-01-31'
                    ), ticks(n) AS (SELECT 0 UNION ALL SELECT n+30 FROM ticks WHERE n<1410),
                    slots AS (
                      SELECT e.id emp,v.id svc,TIMESTAMP(d,h.starts)+INTERVAL 5 HOUR+INTERVAL n MINUTE t,
                             v.duration_minutes duration
                      FROM dates JOIN employee_schedule h ON h.weekday=WEEKDAY(d)+1
                      JOIN employee e ON e.id=h.employee_id AND e.active
                      JOIN employee_service es ON es.employee_id=e.id JOIN service v ON v.id=es.service_id
                      CROSS JOIN ticks
                      WHERE d NOT IN ('2026-12-31','2027-01-01') AND WEEKDAY(d)<6
                        AND NOT EXISTS(SELECT 1 FROM business_closure WHERE closed_on=d)
                        AND v.duration_minutes>0 AND v.price>=0 AND SECOND(h.starts)=0
                        AND TIME_TO_SEC(h.starts)+60*(n+v.duration_minutes)<=TIME_TO_SEC(h.ends)
                    )
                    SELECT emp,svc,t,t+INTERVAL duration MINUTE FROM slots
                    WHERE t>UTC_TIMESTAMP()+INTERVAL 10 MINUTE AND t<UTC_TIMESTAMP()+INTERVAL 365 DAY
                    AND NOT EXISTS(SELECT 1 FROM appointment WHERE employee_id=emp AND status<>'CANCELLED'
                        AND starts<t+INTERVAL duration MINUTE AND ends>t)
                    AND NOT EXISTS(SELECT 1 FROM employee_time_off WHERE employee_id=emp
                        AND starts<t+INTERVAL duration MINUTE AND ends>t)
                    """)) {
                    while(r.next()) {
                        var slot=new Slot(r.getLong(1),r.getLong(2),r.getObject(3,LocalDateTime.class),r.getObject(4,LocalDateTime.class));
                        days.computeIfAbsent(slot.start.minusHours(5).toLocalDate(),k->new ArrayList<>()).add(slot);
                    }
                }
                var chosen=new ArrayList<Slot>();
                var dates=new ArrayList<>(days.keySet());
                days.values().forEach(Collections::shuffle);
                while(chosen.size()<90) {
                    Collections.shuffle(dates);
                    int before=chosen.size();
                    for(var date:dates) {
                        var slots=days.get(date);
                        if(slots.isEmpty()) continue;
                        var pick=slots.getFirst();
                        chosen.add(pick);
                        slots.removeIf(x->x.employee==pick.employee && x.start.isBefore(pick.end) && x.end.isAfter(pick.start));
                        if(chosen.size()==90) break;
                    }
                    check(chosen.size()>before,"No hay 90 espacios disponibles");
                }
                var counts=new TreeMap<String,Integer>();
                for(var x:chosen) counts.merge(x.start.minusHours(5).toLocalDate()+" profesional "+x.employee,1,Integer::sum);
                System.out.println(counts);
                check(chosen.stream().anyMatch(x->x.start.minusHours(5).getMonthValue()==12) &&
                      chosen.stream().anyMatch(x->x.start.minusHours(5).getMonthValue()==1),"Se requieren ambos meses");
                if(!apply) { System.out.println("Simulación: 90 citas posibles. Sin escrituras."); return; }
                try(var p=db.prepareStatement("""
                    INSERT INTO appointment(customer_id,employee_id,service_id,starts,ends,price,status,guest_token_hash)
                    SELECT LAST_INSERT_ID(),?,?,?, ?,price,'CONFIRMED',RANDOM_BYTES(32) FROM service WHERE id=?
                    """)) {
                    int i=0;
                    for(var x:chosen) {
                        ++i;
                        s.executeUpdate("INSERT INTO customer(name,email) VALUES ('Cliente Demo "+i+"','"+PREFIX+i+"@example.test')");
                        p.setLong(1,x.employee); p.setLong(2,x.service); p.setObject(3,x.start); p.setObject(4,x.end); p.setLong(5,x.service);
                        check(p.executeUpdate()==1,"Reserva fallida");
                        check(s.executeUpdate("INSERT INTO appointment_history(appointment_id,action,starts) SELECT id,'BOOKED',starts FROM appointment WHERE id=LAST_INSERT_ID()")==1,"Historial");
                    }
                }
                check(number(s,"SELECT COUNT(DISTINCT a.guest_token_hash)"+BATCH+" AND c.phone IS NULL AND a.whatsapp_opt_in_phone IS NULL AND a.starts>UTC_TIMESTAMP()")==90,"Cantidad o contacto inválido");
                check(number(s,"SELECT COUNT(*)"+BATCH+" AND EXISTS(SELECT 1 FROM appointment b WHERE b.id<>a.id AND b.employee_id=a.employee_id AND b.status<>'CANCELLED' AND b.starts<a.ends AND b.ends>a.starts)")==0,"Cruce");
                check(number(s,"SELECT COUNT(*) FROM scheduled_reminder")==reminders,"Recordatorios inesperados");
                db.commit();
                System.out.println("90 citas confirmadas, 0 cruces, 0 recordatorios nuevos.");
            } finally { db.rollback(); }
        }
    }
}
