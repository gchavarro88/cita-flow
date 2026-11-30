# CitaFlow Backend

Primera implementación del SaaS de reservas de Evolthia Technologies. La API usa Java 21, Maven, Spring Boot, Spring Security, Flyway y MySQL 8.4. Identidades, membresías, empresas y suscripciones se guardan en la base central. Clientes, empleados, catálogo, horarios y citas se guardan en la base de cada empresa.

## Ejecutar en local

Necesitas Java 21, Maven y Docker Compose. Si todavía no tienes un archivo `.env`, copia `.env.example` a `.env` y asigna valores a todas sus variables. Si ya tienes un archivo, conserva las credenciales de tus contenedores y añade las variables faltantes. Usa sintaxis compatible con tu shell para poder cargar el archivo al ejecutar Maven.

```bash
export JAVA_HOME="$(/usr/libexec/java_home -v 21)"
export PATH="$JAVA_HOME/bin:$PATH"
mvn -v

set -a
. ./.env
set +a
docker compose up -d --wait
mvn -Dspring-boot.run.profiles=local spring-boot:run
```

Los primeros dos comandos seleccionan Java 21 en macOS para esta sesión. Comprueba que `mvn -v` indique Java 21. En IntelliJ IDEA, selecciona el JDK 21 en **Settings → Build, Execution, Deployment → Build Tools → Maven → Runner → JRE** cuando ejecutes Maven desde el IDE.

MySQL inicializa `citaflow_master` y prepara la base vacía `citaflow_tenant_demo` con usuarios separados para la aplicación y Flyway. Keycloak importa el realm `citaflow` y el cliente `citaflow-swagger`. Si reutilizas un volumen MySQL inicializado antes de este cambio, ejecuta `docker compose exec mysql bash /docker-entrypoint-initdb.d/01-demo.sh` para preparar la base demo. Keycloak conserva un realm `citaflow` que ya exista. En ese caso, configura el cliente y las identidades en el [panel de administración](http://localhost:8081/admin/) a partir de `docker/keycloak/citaflow-realm.json` y configura `CITAFLOW_SUPER_ADMIN_SUBJECT` con el ID real del administrador.

En alpha, configura `CITAFLOW_MASTER_URL`, `CITAFLOW_MASTER_USER`, `CITAFLOW_MASTER_PASSWORD`, `CITAFLOW_OIDC_ISSUER`, `CITAFLOW_OIDC_AUDIENCE` y `CITAFLOW_SUPER_ADMIN_SUBJECT`. Arranca con `mvn -Dspring-boot.run.profiles=alpha spring-boot:run`.

## Probar con Swagger UI

Abre [Swagger UI](http://localhost:8080/swagger-ui.html) o el [contrato OpenAPI](http://localhost:8080/v3/api-docs). Swagger está habilitado en local. Para habilitarlo en alpha, configura `CITAFLOW_SWAGGER_ENABLED=true`.

- Para operaciones protegidas en local, selecciona **Authorize**, elige **keycloak**, marca `openid` e inicia sesión como `super-admin` con la contraseña `CITAFLOW_DEMO_LOGIN_PASSWORD` de tu `.env`. Ejecuta `GET /api/v1/me` y comprueba que devuelve `SUPER_ADMIN`. La opción **bearerAuth** permite pegar un access token existente.
- Para catálogo, disponibilidad y reservas de invitado, abre una operación bajo `/api/v1/public/` y usa **Try it out** y **Execute**.
- Para el flujo completo, activa la empresa demo con el usuario `super-admin`. Luego inicia sesión como `company-admin`, crea un servicio, registra un empleado, asígnale el servicio y configura su turno. En la importación inicial, el `subject` de `employee` es `8d4de62e-4658-4ce5-ad67-c1f21df5c103` y el de `customer` es `8d4de62e-4658-4ce5-ad67-c1f21df5c104`. Los cuatro usuarios locales usan la contraseña demo.

Si Swagger muestra **Invalid username or password**, comprueba que la página de login esté en `/realms/citaflow/` y que uses `super-admin` con `CITAFLOW_DEMO_LOGIN_PASSWORD`. La consola de Keycloak usa `admin` y `KEYCLOAK_ADMIN_PASSWORD` en el realm `master`. Si cambiaste la contraseña demo tras la primera importación, entra a la consola y actualiza la credencial del usuario en **citaflow → Users → super-admin → Credentials**.

## Persistencia JPA

Spring Data JPA usa dos unidades de persistencia. La base central expone los repositorios de empresas y cuentas. Los repositorios operativos usan el datasource de la empresa autorizada, con el contexto definido antes de abrir la transacción y retirado en el mismo hilo al terminar. Las entidades se convierten a DTO dentro de la transacción y Flyway sigue administrando el esquema.

El catálogo, los clientes, los empleados y la escritura de citas usan repositorios JPA. Reservar o reprogramar adquiere un bloqueo pesimista sobre el empleado. Las consultas específicas de disponibilidad e historial que participan en esa operación comparten la conexión de la transacción JPA. La asignación de servicios, los turnos, las ausencias y varias operaciones de aprovisionamiento conservan JDBC.

## Activar una empresa

El endpoint aprovisiona automáticamente la base y sus usuarios cuando el tenant carece de una conexión explícita bajo `citaflow.tenants`. En Docker Compose, prepara una vez el acceso de aprovisionamiento.

- Define `CITAFLOW_PROVISIONER_PASSWORD` y `CITAFLOW_TENANT_CREDENTIAL_KEY` en `.env`. Usa una clave aleatoria de al menos 32 bytes y mantenla estable entre reinicios. CitaFlow la usa para recuperar las mismas credenciales de los tenants creados.
- Con un volumen MySQL nuevo, Compose instala el procedimiento en el primer arranque. Si ya tienes un volumen, ejecuta estos comandos una vez para instalarlo sin reinicializar tus datos.

```bash
docker compose up -d --wait mysql
docker compose exec mysql bash /docker-entrypoint-initdb.d/02-provisioning.sh
```

Reinicia CitaFlow con el perfil `local` y las variables de `.env` cargadas. La cuenta de aprovisionamiento solo puede ejecutar el procedimiento MySQL que crea bases con el prefijo de tenants y concede permisos específicos para la aplicación y Flyway. El tenant `demo` y las conexiones declaradas en `citaflow.tenants` siguen usando sus bases y credenciales preconfiguradas.

Envía esta solicitud con el access token del Super Admin. `adminSubject` debe ser el identificador exacto de una identidad verificada en el proveedor OIDC.

```http
POST /api/v1/platform/companies
Content-Type: application/json
Authorization: Bearer <access-token>

{
  "slug": "master-barber",
  "name": "Master Barber",
  "timeZone": "America/Bogota",
  "currency": "COP",
  "adminSubject": "8d4de62e-4658-4ce5-ad67-c1f21df5c102"
}
```

CitaFlow registra el intento, crea `citaflow_tenant_master_barber` y sus usuarios de MySQL, ejecuta Flyway y activa la empresa con su Company Admin inicial y una suscripción Free. Si falla antes de la activación, corrige la causa y repite la solicitud con los mismos datos. En despliegues remotos, conserva el modo TLS predeterminado `VERIFY_IDENTITY` y proporciona las credenciales desde la configuración protegida del entorno. Los pools se abren bajo demanda y el límite predeterminado es de 32 empresas por instancia.

## API disponible

Todas las rutas tienen el prefijo `/api/v1`. Las horas de citas y ausencias usan instantes ISO 8601 con zona, por ejemplo `2027-01-15T15:30:00Z`. Los turnos usan hora local de la empresa y días ISO del 1 al 7, de lunes a domingo.

| Método y ruta | Acceso y operación |
| --- | --- |
| `GET /me` | Usuario autenticado. Devuelve roles y membresías. |
| `GET /platform/companies`, `POST /platform/companies` | Super Admin. Lista y activa empresas. |
| `GET /companies/{slug}/customers`, `POST /companies/{slug}/customers` | Admin. Lista clientes y registra perfiles manuales o asociados a un `subject` verificado. Campos `name`, `email`, `phone`, `subject` opcional. |
| `GET /companies/{slug}/employees`, `POST /companies/{slug}/employees` | Admin. Lista empleados y registra `subject`, `name` y `specialization` opcional. |
| `GET /companies/{slug}/categories`, `POST /companies/{slug}/categories` | Admin. Lista y crea categorías con `name`. |
| `POST /companies/{slug}/services` | Admin. Crea servicio con `name`, `price`, `durationMinutes` y `categoryId` opcional. |
| `PUT /companies/{slug}/employees/{id}/services/{serviceId}` | Admin. Asigna un servicio a un empleado. |
| `GET /companies/{slug}/employees/{id}/schedule`, `PUT /companies/{slug}/employees/{id}/schedule/{day}` | Admin o empleado titular. Consulta o configura un turno con `start` y `end`. |
| `POST /companies/{slug}/employees/{id}/time-off` | Admin o empleado titular. Bloquea un intervalo indicado por `start` y `end`. |
| `GET /public/{slug}/services` | Público. Catálogo, moneda y zona horaria. |
| `GET /public/{slug}/availability?serviceId=1&start=<instante>` | Público. IDs de empleados disponibles para el servicio y la hora solicitados. |
| `GET /companies/{slug}/appointments` | Admin, empleado asignado o cliente titular. Lista las citas según el rol. |
| `POST /companies/{slug}/appointments` | Admin o cliente titular. Crea una cita con `employeeId`, `serviceId`, `start` y `customerId` para el admin. |
| `POST /public/{slug}/appointments` | Invitado. Crea una cita con `guest` y `booking`. Devuelve el token de gestión una sola vez. |
| `POST /public/{slug}/appointments/{id}/manage` | Invitado. Consulta, cancela o reprograma con su token. |
| `POST /companies/{slug}/appointments/{id}/manage` | Admin, empleado asignado o cliente titular. Gestiona la cita según su permiso. |

Ejemplo de reserva pública después de crear y asignar un servicio y un turno compatible.

```json
{
  "guest": { "name": "Ana", "email": "ana@example.com" },
  "booking": { "employeeId": 1, "serviceId": 1, "start": "2027-01-15T15:30:00Z" }
}
```

Para gestionar la cita, envía `action` con `VIEW`, `CANCEL` o `RESCHEDULE`, incluye `start` al reprogramar y añade `token` si la cita es de invitado. Admin y empleado asignado también pueden informar `COMPLETE` o `NO_SHOW`. La reserva bloquea la fila del empleado antes de comprobar solapamientos, y guarda la cita y su historial en la misma transacción.

## Alcance de la primera entrega

Una cita tiene un empleado y un servicio. Cada empleado puede configurar un turno por día y ausencias individuales. La disponibilidad se consulta para una hora concreta. Los identificadores OIDC se asocian explícitamente al registrar un perfil. Incorporar el vínculo entre una reserva de invitado existente y una cuenta requiere un flujo de verificación adicional.

Quedan pendientes las pruebas de integración con MySQL y OIDC, la lista de espera, las notificaciones, los pagos, los reportes, marketing e inteligencia artificial.
