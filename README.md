# CitaFlow Backend

Primera implementación del SaaS de reservas de Evolthia Technologies. La API usa Java 21, Maven, Spring Boot, Spring Security, Flyway y MySQL 8.4. Identidades, membresías, empresas y suscripciones se guardan en la base central. Clientes, empleados, catálogo, horarios y citas se guardan en la base de cada empresa.

## Ejecutar en local

1. Prepara MySQL 8.4 y crea una base `citaflow_master`. Configura un usuario con acceso **solo** a esa base y permisos para ejecutar las migraciones iniciales.
2. Configura una API en tu proveedor OIDC. El cliente web o móvil inicia sesión mediante Authorization Code con PKCE y envía el **access token JWT** como `Authorization: Bearer <token>`. El proveedor debe emitir el claim `sub` en el access token y usar una audiencia reservada para CitaFlow.
3. Exporta estas variables y ejecuta la aplicación con Java 21 y Maven.

```bash
export CITAFLOW_MASTER_URL='jdbc:mysql://127.0.0.1:3306/citaflow_master'
export CITAFLOW_MASTER_USER='citaflow_master_app'
export CITAFLOW_MASTER_PASSWORD='<contraseña>'
export CITAFLOW_OIDC_ISSUER='https://<proveedor>/<issuer>'
export CITAFLOW_OIDC_AUDIENCE='<audiencia>'
export CITAFLOW_SUPER_ADMIN_SUBJECT='<sub-del-super-admin>'
mvn clean verify
mvn spring-boot:run
```

Usa `GET /api/v1/me` con el access token para obtener el rol de plataforma o las membresías activas. Los permisos se resuelven en CitaFlow a partir del sujeto del proveedor. El client ID, las URLs de redirección y el registro de identidades se administran en el proveedor OIDC.

## Probar con Swagger UI

Antes de iniciar la aplicación, exporta `CITAFLOW_SWAGGER_ENABLED=true`. Abre [Swagger UI](http://localhost:8080/swagger-ui.html) o consulta el [contrato OpenAPI](http://localhost:8080/v3/api-docs).

- Para catálogo, disponibilidad y reservas de invitado, abre una operación bajo `/api/v1/public/` y usa **Try it out** y **Execute**.
- Para operaciones protegidas, selecciona **Authorize**, pega el access token JWT del proveedor OIDC sin el prefijo `Bearer` y prueba primero `GET /api/v1/me`. Después elige una operación permitida para ese usuario.
- Para el flujo completo, activa una empresa, crea una categoría y un servicio, registra un empleado, asígnale el servicio y configura su turno. Consulta disponibilidad antes de enviar la reserva pública de ejemplo de este documento.

Swagger UI y OpenAPI se habilitan con la misma variable. Los permisos de la API siguen aplicándose al ejecutar llamadas desde la interfaz.

## Persistencia JPA

Spring Data JPA usa dos unidades de persistencia. La base central expone los repositorios de empresas y cuentas. Los repositorios operativos usan el datasource de la empresa autorizada, con el contexto definido antes de abrir la transacción y retirado en el mismo hilo al terminar. Las entidades se convierten a DTO dentro de la transacción y Flyway sigue administrando el esquema.

El catálogo, los clientes, los empleados y la escritura de citas usan repositorios JPA. Reservar o reprogramar adquiere un bloqueo pesimista sobre el empleado. Las consultas específicas de disponibilidad e historial que participan en esa operación comparten la conexión de la transacción JPA. La asignación de servicios, los turnos, las ausencias y varias operaciones de aprovisionamiento conservan JDBC.

## Activar una empresa

Prepara la base vacía `citaflow_tenant_demo` y dos usuarios de MySQL con permisos únicamente sobre esa base. El usuario de migración necesita DDL y DML. El usuario de aplicación necesita DML. Para un slug con guiones, sustituye los guiones por guiones bajos en el nombre de la base.

Crea `application-local.yml` fuera del control de versiones y activa el perfil con `SPRING_PROFILES_ACTIVE=local`. La configuración siguiente aplica a la empresa con slug `demo`.

```yaml
citaflow:
  tenants:
    citaflow_tenant_demo:
      host: 127.0.0.1:3306
      user: citaflow_demo_app
      password: ${CITAFLOW_DEMO_APP_PASSWORD}
      migration-user: citaflow_demo_migration
      migration-password: ${CITAFLOW_DEMO_MIGRATION_PASSWORD}
      # Únicamente para MySQL local sin TLS
      ssl-mode: DISABLED
```

Envía esta solicitud con el access token del Super Admin. `adminSubject` debe ser el identificador exacto de una identidad verificada en el proveedor OIDC.

```http
POST /api/v1/platform/companies
Content-Type: application/json
Authorization: Bearer <access-token>

{
  "slug": "demo",
  "name": "CitaFlow Demo",
  "timeZone": "America/Bogota",
  "currency": "COP",
  "adminSubject": "<sub-del-company-admin>"
}
```

CitaFlow registra el intento, ejecuta Flyway para esa base y activa la empresa junto con su Company Admin inicial y una suscripción Free. Si falla antes de la activación, corrige la causa y repite la solicitud con los mismos datos. En esta primera implementación, el equipo de infraestructura crea la base y las credenciales. En despliegues remotos, conserva el modo TLS predeterminado `VERIFY_IDENTITY` y proporciona las credenciales desde la configuración protegida del entorno. Los pools se abren bajo demanda y el límite predeterminado es de 32 empresas por instancia.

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

Quedan pendientes las pruebas de integración con MySQL y OIDC, la creación automática de bases y usuarios, la lista de espera, las notificaciones, los pagos, los reportes, marketing e inteligencia artificial.
