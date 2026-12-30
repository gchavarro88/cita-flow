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
docker compose up -d --wait mysql
mvn -Dspring-boot.run.profiles=local spring-boot:run
```

Los primeros dos comandos seleccionan Java 21 en macOS para esta sesión. Comprueba que `mvn -v` indique Java 21. En IntelliJ IDEA, selecciona el JDK 21 en **Settings → Build, Execution, Deployment → Build Tools → Maven → Runner → JRE** cuando ejecutes Maven desde el IDE.

MySQL inicializa `citaflow_master` y prepara la base vacía `citaflow_tenant_demo` con usuarios separados para la aplicación y Flyway. Si reutilizas un volumen MySQL inicializado antes de este cambio, ejecuta `docker compose exec mysql bash /docker-entrypoint-initdb.d/01-demo.sh` para preparar la base demo.

El modo predeterminado usa cuentas de CitaFlow. Configura `CITAFLOW_AUTH_SIGNING_KEY` con al menos 32 bytes en Base64 y define `CITAFLOW_SUPER_ADMIN_EMAIL` y `CITAFLOW_SUPER_ADMIN_PASSWORD` para insertar el Super Admin en el primer arranque. Conserva la clave de firma para mantener la validez de los tokens emitidos.

En alpha, configura las variables `CITAFLOW_MASTER_*` y los secretos de autenticación. El modo anterior sigue disponible con `CITAFLOW_AUTH_MODE=oidc`, `CITAFLOW_OIDC_ISSUER`, `CITAFLOW_OIDC_AUDIENCE` y `CITAFLOW_SUPER_ADMIN_SUBJECT`.

### Correo de notificaciones en staging

En staging, el servicio `citaflow-api` carga su configuración desde un archivo de entorno.
En EC2, consulta la ruta con `sudo systemctl show citaflow-api -p EnvironmentFiles`.
Para enviar desde `info@evolthia.com` por Microsoft Graph, configura:

```dotenv
CITAFLOW_GRAPH_MAIL_ENABLED=true
CITAFLOW_GRAPH_TENANT_ID=
CITAFLOW_GRAPH_CLIENT_ID=
CITAFLOW_GRAPH_CLIENT_SECRET=
```

Asigna a la aplicación el rol `Application Mail.Send` de Exchange limitado al buzón de
notificaciones. Guarda el secreto fuera de Git y del artefacto. GitHub Actions actualiza el JAR
mediante Systems Manager. Tras desplegar, comprueba la entrega en **Envío de Notificaciones → Probar plantilla**.

Para entornos que usan SMTP con STARTTLS, conserva `CITAFLOW_GRAPH_MAIL_ENABLED=false` y
configura `SPRING_MAIL_PASSWORD` y las variables del proveedor indicadas en `.env.example`.

### WhatsApp para reservas del portal público

El portal envía `guest.whatsAppOptIn` cuando el cliente acepta recibir WhatsApp. El aviso
se prepara después de guardar la cita y se dirige al número internacional autorizado.

En WhatsApp Manager crea una plantilla **Utility** llamada `citaflow_reserva_agendada_v2`
en **Español (Colombia)** (`es_CO`), sin encabezado, pie ni botones. Usa variables posicionales
y copia este cuerpo exacto.

```text
Hola, {{1}}:

Tu reserva está pendiente de confirmación. Puedes gestionarla mediante los siguientes enlaces.

Datos de la reserva:

Empresa: {{2}}
Profesional: {{3}}
Cita: #{{4}}
Día: {{5}}
Horario: {{6}} ({{7}})

Para confirmar click aquí: {{8}}
Para cancelar click aquí: {{9}}
Para reprogramar click aquí: {{10}}

Desde {{11}} te recordamos llegar 10 minutos antes de tu cita.
```

Las variables 1 a 7 corresponden al cliente, empresa, profesional, número, día, horario y zona horaria.
Las variables 8, 9 y 10 reciben las URL completas de confirmación, cancelación y reprogramación,
en ese orden. La variable 11 repite la empresa. Para la revisión de Meta utiliza ejemplos ficticios.
Las URL incluyen el correo y el número en el fragmento privado del navegador. Evita compartirlas
o registrarlas en logs. Abrir un enlace prepara el formulario y requiere una acción explícita.

Espera la aprobación antes de cambiar el entorno privado del backend. Configura
`CITAFLOW_WHATSAPP_BOOKING_TEMPLATE=citaflow_reserva_agendada_v2`,
`CITAFLOW_WHATSAPP_BOOKING_LANGUAGE=es_CO` y las credenciales indicadas en `.env.example`.
Activa `CITAFLOW_WHATSAPP_BOOKING_ENABLED=true` solo con la plantilla aprobada.
Para usar temporalmente la cuenta anterior, configura en el entorno privado el remitente, token,
secreto de aplicación y token de verificación de esa cuenta junto con
`CITAFLOW_WHATSAPP_BOOKING_TEMPLATE=citaflow_reserva_agendada_v1`. En este modo se envían
ocho variables y seis botones de respuesta rápida firmados; verifica el webhook de la cuenta
anterior. El recordatorio v1 incluye su encabezado de imagen (logo público por defecto).
En la cuenta anterior también está aprobada la plantilla Utility `citaflow_reserva_enlaces_v3`
(es_CO, 11 variables posicionales, sin botones ni encabezado). Selecciona ese nombre para usar
los tres enlaces directos, sin cambiar el remitente ni las credenciales de la cuenta anterior.
Conserva el secreto de aplicación para atender las respuestas de botones ya enviados.
Los recordatorios general y de cita conservan sus formatos. Para volver al modo anterior,
restaura solo `CITAFLOW_WHATSAPP_BOOKING_TEMPLATE=citaflow_reserva_agendada_v1`.
Para volver a la nueva cuenta restaura sus credenciales y selecciona v2. Nunca publiques tokens.

La plantilla aprobada `citaflow_recordatorio_cita_v1` usa **Español (Colombia)** (`es_CO`),
una sola variable posicional `{{1}}` en el cuerpo y ningún encabezado, imagen, pie ni botón:

```text
*Recordatorio de CitaFlow:* {{1}}
Gracias por tu atención.

No necesitas responder este mensaje 🟢
```

La variable recibe el cuerpo del recordatorio convertido en una línea de hasta 950 caracteres.
La plantilla actual está clasificada por Meta como Marketing; verifica sus condiciones y tarifas
antes de habilitar envíos externos. En modo v2 esta plantilla se envía sin encabezado, aunque quede
una URL de imagen de la cuenta anterior; en modo v1 o enlaces_v3 se incluye el encabezado aprobado. `CITAFLOW_WHATSAPP_REMINDER_IMAGE_URL` solo se usa para
otras plantillas previamente aprobadas con encabezado de imagen.
Configura `CITAFLOW_WHATSAPP_REMINDER_LANGUAGE=es_CO` y activa `CITAFLOW_WHATSAPP_REMINDER_ENABLED=true`
cuando la cuenta y las pruebas estén listas. El nuevo remitente tiene Phone Number ID `1566311883228072`.
Configura `CITAFLOW_WHATSAPP_PHONE_NUMBER_ID` y `CITAFLOW_WHATSAPP_ACCESS_TOKEN` en el entorno privado;
no incluyas tokens en Git. Para enviar avisos no se necesita activar el webhook; para recibir respuestas
sigue siendo necesario configurar y verificar su firma con el secreto de aplicación correspondiente.

Si el cliente confirma con al menos una hora de anticipación, se programa un recordatorio automático
para una hora antes de la cita. El envío a WhatsApp utiliza el número autorizado al reservar.
Los recordatorios manuales usan la hora programada y permiten elegir correo, WhatsApp o ambos.
Cada canal exige sus datos de contacto y su propia configuración. Un empleado puede programarlos
para sus citas asignadas. La lista muestra el resultado de cada canal por separado.

### Avisos de cambios de cita por WhatsApp

La plantilla `citaflow_estado_cita_v1` (Utility, Español Colombia `es_CO`, solo cuerpo)
recibe siete variables: cliente, número de cita, empresa, estado, profesional, fecha y horario.
Estados notificados: Confirmada, Cancelada, Reprogramada y Completada. Usa la zona horaria de la empresa;
las reprogramaciones incluyen el nuevo horario. Solo se envía para citas con consentimiento de WhatsApp
vigente y teléfono coincidente, después de confirmar la transacción. No se envía por consultas,
errores, cambios sin efecto ni citas sin consentimiento.

Solo tras verificar en Meta que la plantilla está aprobada para el número emisor configurado y confirmar la entrega de una prueba autorizada, configura `CITAFLOW_WHATSAPP_STATUS_ENABLED=true`,
`CITAFLOW_WHATSAPP_STATUS_TEMPLATE=citaflow_estado_cita_v1` y `CITAFLOW_WHATSAPP_STATUS_LANGUAGE=es_CO`.
Mientras la plantilla esté pendiente, conserva el indicador en `false` (valor predeterminado).
La integración utiliza las credenciales y el remitente ya configurados; no requiere una nueva cuenta.

Para el recordatorio general (no asociado a una cita) de retención, configura
`CITAFLOW_WHATSAPP_GENERAL_REMINDER_TEXT_TEMPLATE=citaflow_recordatorio_general_texto_v2`
solo cuando la plantilla Marketing es_CO de una variable en el cuerpo, sin cabecera ni corchetes,
esté aprobada en la cuenta remitente y la entrega sea verificada. Úsala únicamente para contactos
que hayan aceptado recibir comunicaciones comerciales y respetando sus solicitudes de baja.
El valor vacío conserva el comportamiento anterior; los recordatorios de cita y las reservas
no utilizan esta plantilla.

## Probar con Swagger UI

Abre [Swagger UI](http://localhost:8080/swagger-ui.html) o el [contrato OpenAPI](http://localhost:8080/v3/api-docs). Swagger está habilitado en local. Para habilitarlo en alpha, configura `CITAFLOW_SWAGGER_ENABLED=true`.

1. Ejecuta `POST /api/v1/auth/login` con `email`, `password` y `role`. Usa `SUPER_ADMIN` para el administrador global. Para `COMPANY_ADMIN` o `EMPLOYEE`, agrega `company` con el slug.
2. Copia `accessToken` de la respuesta y pégalo en **Authorize → bearerAuth**. El JWT vence 24 horas después de iniciar sesión, o antes si se cierra la sesión.
3. Ejecuta `GET /api/v1/me` para confirmar el acceso y luego prueba las operaciones permitidas.

### Crear usuarios y habilitar Master Barber existente

- `POST /api/v1/companies/{slug}/users` crea un usuario con `role` igual a `EMPLOYEE` o `COMPANY_ADMIN` y un objeto `credentials` con `email`, `name` y `password`. Para empleados puedes incluir `specialization` en el cuerpo. Requiere autorización de administrador de la empresa o Super Admin.
- Para habilitar el administrador inicial de `master-barber` existente, aplica primero las migraciones arrancando CitaFlow. Genera un hash por cada cuenta con `python3 sql/password_hash.py`. En una sesión de MySQL sobre `citaflow_master`, define `@super_email`, `@super_hash`, `@barber_email` y `@barber_hash`, y ejecuta `SOURCE sql/bootstrap-admins.sql` desde la raíz del proyecto. Si el Super Admin ya se creó por configuración, puedes dejar sus variables SQL sin definir. El script conserva las credenciales ya existentes.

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

Envía esta solicitud con el access token del Super Admin. Proporciona el correo, el nombre y una contraseña de al menos 8 caracteres para el administrador inicial. En el modo OIDC anterior, se usa `adminSubject` en lugar de `admin`.

```http
POST /api/v1/platform/companies
Content-Type: application/json
Authorization: Bearer <access-token>

{
  "slug": "master-barber",
  "name": "Master Barber",
  "timeZone": "America/Bogota",
  "currency": "COP",
  "admin": { "email": "admin@masterbarber.example", "name": "Master Barber Admin", "password": "<contraseña-de-al-menos-12-caracteres>" }
}
```

CitaFlow registra el intento, crea `citaflow_tenant_master_barber` y sus usuarios de MySQL, ejecuta Flyway y activa la empresa con su Company Admin inicial y una suscripción Free. Si falla antes de la activación, corrige la causa y repite la solicitud con los mismos datos. En despliegues remotos, conserva el modo TLS predeterminado `VERIFY_IDENTITY` y proporciona las credenciales desde la configuración protegida del entorno. Los pools se abren bajo demanda y el límite predeterminado es de 32 empresas por instancia.

## API disponible

Todas las rutas tienen el prefijo `/api/v1`. Las horas de citas y ausencias usan instantes ISO 8601 con zona, por ejemplo `2027-01-15T15:30:00Z`. Los turnos usan hora local de la empresa y días ISO del 1 al 7, de lunes a domingo.

| Método y ruta | Acceso y operación |
| --- | --- |
| `POST /auth/login` | Público. Autentica una cuenta de CitaFlow y devuelve el token. |
| `POST /companies/{slug}/users` | Admin. Crea un Company Admin o un empleado. |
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
| `PATCH /companies/{slug}/appointments/{id}/status` | Admin o empleado asignado. Cambia solo el estado. Cuerpo `{"state":"CONFIRMED"}`. |
| `POST /companies/{slug}/appointments/{id}/manage` | Admin, empleado asignado o cliente titular. Gestiona la cita según su permiso. |

Las citas nuevas se crean como `PENDING` y bloquean el horario al igual que las confirmadas.

| Estado actual | Estados siguientes |
| --- | --- |
| `PENDING` | `CONFIRMED`, `NO_SHOW`, `CANCELLED` |
| `CONFIRMED` | `COMPLETED`, `CANCELLED` |
| `NO_SHOW` | `CONFIRMED`, `CANCELLED` |
| `COMPLETED`, `CANCELLED` | Estado final |

El administrador puede ejecutar todas las transiciones de la tabla. El empleado asignado solo puede ejecutar las que terminan en `COMPLETED` o `CANCELLED`. Una transición inválida devuelve `409 Conflict`.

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

### Avisos de renovación de CitaFlow

El panel del administrador y Suscripciones consultan la fecha de la membresía al abrir la pantalla, al recuperar el foco y cada minuto. La fecha y «vence hoy» usan la zona de la empresa. Los días restantes siguen el contador de la membresía (fracciones de 24 horas redondeadas hacia arriba). Las ventanas son 7 a 4 días, 3 a 2, último día y las primeras 24 horas tras vencer. Se procesa solo la ventana vigente. Se incluyen pruebas gratuitas. Se excluyen empresas inactivas, planes desconocidos y períodos sin vencimiento.

El envío automático está apagado por defecto y es independiente del aviso visual. Para habilitarlo en una instalación de producción autorizada:

1. Aplicar Flyway del esquema maestro hasta V6. Verificar que el administrador principal tenga una cuenta local habilitada, rol COMPANY_ADMIN en la empresa y correo de contacto autorizado. Se prioriza el administrador inicial y, en su ausencia, el primero habilitado por ID. Se requiere dirección válida y se excluye al Super Admin. No se usan contactos del catálogo, empleados ni clientes.
2. Verificar el remitente de plataforma info@evolthia.com con permiso de envío. Usar Microsoft Graph con CITAFLOW_GRAPH_MAIL_ENABLED=true, CITAFLOW_GRAPH_TENANT_ID, CITAFLOW_GRAPH_CLIENT_ID y CITAFLOW_GRAPH_CLIENT_SECRET, o SMTP STARTTLS con Graph apagado y SPRING_MAIL_HOST, SPRING_MAIL_PORT, SPRING_MAIL_USERNAME y SPRING_MAIL_PASSWORD. Usar el gestor de secretos del entorno.
3. Solo en producción, con perfil Spring prod o production y sin perfiles local, staging, alpha ni test, establecer CITAFLOW_RENEWALS_ENABLED=true. El primer ciclo espera 60 segundos. El intervalo predeterminado es 900000 ms (CITAFLOW_RENEWALS_INTERVAL_MS). Para desactivar el proceso, quitar la bandera y reiniciar. Las plantillas de citas no intervienen en estos avisos.

WhatsApp ofrece contacto manual con el asesor al +57 300 149 0502. No se reutiliza la autorización de reservas. El envío automático de renovación por WhatsApp queda UNAVAILABLE hasta disponer de un teléfono de administrador verificado, consentimiento específico y una plantilla de renovación aprobada.

La tabla maestra membership_notice registra empresa, vencimiento UTC, umbral, canal, intentos, estado y motivo, sin guardar destinatarios ni textos. SENT indica aceptación por el proveedor. Un rechazo explícito admite dos reintentos a partir de 15 y 30 minutos después de cada fallo, solo mientras siga vigente la ventana. FAILED indica que se agotaron. UNAVAILABLE indica ausencia de canal o de destinatario válido. SKIPPED indica que el período cambió antes de enviar. Los resultados inciertos quedan en REVIEW o, si se interrumpió el proceso, en SENDING. Revisar esos casos con el proveedor antes de cualquier intervención manual. El envío externo y la base de datos no comparten una transacción atómica.

Para la prueba opcional de concurrencia, usar exclusivamente un MySQL 8.4 desechable en 127.0.0.1:49201 con base vacía cf_renewal_test. Definir CF_RENEWAL_TEST_PASSWORD con la contraseña root de esa instancia temporal. Ejecutar `CF_RENEWAL_MYSQL_TEST=true mvn -Dtest=RenewalNoticesTest test`. La prueba exige un esquema vacío, crea datos sintéticos y usa un proveedor falso. No habilitar envíos reales para probarla.

### Recuperación de contraseña

Los perfiles Administrador y Empleado pueden solicitar recuperación desde el formulario de acceso.
`POST /api/v1/auth/password-recovery` recibe el correo, slug de empresa y rol;
devuelve una respuesta genérica, aunque la cuenta o la membresía no existan.
El correo se envía por el canal SMTP/Graph ya configurado de CitaFlow al correo registrado, no a
una dirección alternativa. Cada mensaje contiene un código temporal del tipo `CitaFlow364` y un
enlace aleatorio de 256 bits. El código por sí solo **no permite iniciar sesión**.
No se altera la contraseña al solicitar el correo; se reemplaza únicamente al validar el enlace,
código y nueva contraseña (mínimo 12 caracteres) en
`POST /api/v1/auth/password-recovery/confirm`. Esto evita bloquear o tomar una cuenta simplemente
conociendo su correo. Los enlaces caducan a los 15 minutos, son de un solo uso, permiten cinco
intentos, y existe una espera de dos minutos por cuenta antes de solicitar otro. La recuperación
revoca las sesiones de esa identidad en todas sus empresas; Super Admin queda excluido.
Los códigos y enlaces no se registran en logs ni se almacenan en texto plano en la base de datos.
El backend debe desplegarse antes que el frontend (migración master V9).

### Recordatorios de citas con plantilla Utility (cuenta anterior)

Con el remitente que dispone de la plantilla aprobada `citaflow_recordatorio_reserva_v2`,
configura `CITAFLOW_WHATSAPP_APPOINTMENT_REMINDER_TEMPLATE=citaflow_recordatorio_reserva_v2`.
Para recordatorios asociados a citas existentes se usan seis parámetros posicionales: cliente,
empresa, fecha local, hora local, servicio y número de cita. No se envía encabezado ni botones.
La reserva y los recordatorios generales sin cita mantienen sus plantillas previas; no se
utiliza una plantilla Utility de cita para comunicaciones sin una cita real. El correo conserva
la plantilla personalizada. Una respuesta HTTP exitosa de Meta confirma aceptación, no entrega.


### Campañas de marketing por correo

El administrador de empresa puede escribir un asunto y mensaje, elegir clientes existentes de su propio negocio, seleccionar todos los elegibles y confirmar el envío únicamente por correo. No se permiten direcciones libres ni acceso desde empleados, Super Admin o sesiones de demostración. Cada envío requiere confirmar la autorización comercial de los clientes; los correos inválidos, duplicados y dados de baja no son elegibles.

Se admite un JPG/PNG de hasta 20 MiB (multipart, solicitud de hasta 22 MB). Se valida el formato real, se limitan las dimensiones de decodificación y se genera una imagen JPEG sin metadata de hasta 1 MB para reducir el tamaño MIME del correo. Cualquier proxy de producción debe permitir solicitudes multipart de hasta 22 MB.

La migración tenant V16 crea el historial, la cola de destinatarios y las bajas de marketing. La cola admite hasta 2000 clientes por campaña; el proceso cada 30 segundos (`citaflow.marketing.poll-ms`) toma hasta 10 pendientes por empresa activa con membresía vigente. Las solicitudes repetidas con el mismo UUID no duplican la campaña. Se verifica nuevamente el cliente y la baja antes de enviar; cada correo tiene un único destinatario y enlace individual de baja, sin afectar avisos de citas. El GET del enlace es de solo lectura, el cliente confirma con POST. El historial distingue pendiente, aceptado por proveedor (no equivale a entrega), fallido/no confirmado y omitido. No se reintenta automáticamente un envío de confirmación incierta.

Se reutiliza el transporte de correo Graph/SMTP configurado. No se habilita el envío si el proveedor de correo no está configurado. Verificar las condiciones de volumen y políticas comerciales del proveedor antes de habilitar campañas reales. Pruebas de imagen, permisos e integración MySQL con un proveedor de correo simulado: `MarketingCampaignsTest`. La prueba MySQL se habilita con `MARKETING_TEST_MYSQL` apuntando a una instancia MySQL desechable local cuyo usuario root tenga la clave de prueba indicada en el test; nunca usar producción.


### Identidad de clientes por correo (V17)

El correo se registra sin espacios externos y en minúsculas, y se garantiza unicidad dentro de cada base tenant mediante índice único. La reserva pública reutiliza el cliente por correo mediante UPSERT atómico; actualiza nombre y teléfono no vacío en perfiles sin cuenta asociada. No modifica cuentas vinculadas ni la autorización de envío, y no devuelve el ID del cliente al visitante. Un correo nuevo (aunque nombre/teléfono coincidan) crea otro cliente; los clientes sin correo siguen siendo independientes. Crear/editar manualmente usando un correo de otro registro devuelve conflicto.

**Antes de desplegar V17:** efectuar backup de cada tenant, detener escritores de versiones anteriores y ejecutar comprobación de duplicados, especialmente cuentas vinculadas: `SELECT COUNT(*) FROM (SELECT CAST(LOWER(TRIM(email)) AS BINARY) AS identity FROM customer WHERE email IS NOT NULL AND TRIM(email) <> '' AND account_id IS NOT NULL GROUP BY identity HAVING COUNT(*) > 1) conflicts;`. Si hay conflictos de cuentas, revisarlos antes de migrar; el script rechaza su combinación sin cambiar sus datos. Revisar cantidades de citas, recordatorios y campañas antes/después. La migración es por tenant en el arranque/acceso; V17 conserva cada fila duplicada original en customer_email_merge_archive y la referencia previa en customer_email_merge_reference, remapea todas las citas, recordatorios y envíos sin eliminar ninguno, mantiene preferentemente la cuenta asociada o el ID más reciente y luego crea el índice único. Los registros archivados conservan la trazabilidad; no se modifica marketing_opt_out. No ejecutar manualmente contra producción sin el plan de backup y mantenimiento aprobado. Prueba `CustomerIdentityTest` con MySQL desechable local, dos tenants y concurrencia (variable CUSTOMER_ID_TEST_MYSQL).

### Activación de empresas (Super Admin)
- `GET /api/v1/platform/companies/{slug}/activation?kit=false` consulta la empresa registrada usando conexión de solo lectura, sin provisionar ni migrar el tenant. Agrupa por 0, 1–4 y 5+ citas registradas históricas (todos los estados); la BD no tiene un indicador de cita real/de prueba. `master-barber` se identifica como demostración y no recibe recordatorios de activación.
- `kit=true` incorpora el logo configurado y el PNG de un QR generado desde el enlace público verificado por slug. Las comprobaciones distinguen pasos requeridos para configurar reservas (incluidos servicios asignados a profesionales activos y horarios suficientes) de mejoras opcionales.
- `GET /api/v1/platform/companies/{slug}/setup-reminder/preview` genera el correo individual para el administrador activo, con sugerencias según configuración y actividad, enlace y QR. No se envía hasta el POST explícito con `{confirmation, confirmed:true}`; el token de vista previa caduca a los 10 minutos, está ligado a empresa/usuario/contenido y es de un solo uso. Ante reinicio o cambio de configuración se requiere una nueva vista previa. Se mantiene el mecanismo de envío manual e informe de aceptación del proveedor; no hay seguimiento automático ni correo masivo.


### Avisos de nuevas reservas al profesional asignado

Al confirmar la transacción de una nueva reserva, se notifica únicamente al empleado asignado
(no al administrador por su rol). El correo utiliza la dirección de acceso local de su cuenta
activa en la empresa y el diseño existente de CitaFlow. El profesional configura una sola vez
su WhatsApp desde el panel, autorizando avisos operativos; puede retirar el número cuando quiera.
No se notifica al contacto comercial de la empresa de forma automática, no se alteran los avisos
del cliente y no se envían enlaces de gestión del cliente al profesional. Se excluye el entorno demo.

WhatsApp permanece desactivado de forma predeterminada. Tras verificar que la plantilla Utility
`citaflow_reserva_profesional_v1` (es_CO, seis parámetros: profesional, cliente, servicio, fecha,
horario y empresa) está APPROVED en la cuenta emisora configurada, usar
`CITAFLOW_WHATSAPP_PROFESSIONAL_ENABLED=true`. No usar plantillas de recordatorios o marketing
como reemplazo mientras se revisa la plantilla. El correo no depende de la aprobación de WhatsApp.


### Avisos de reservas al WhatsApp comercial

Se envía correo al profesional asignado y al administrador inicial activo de la propia
empresa (sin duplicar destinatarios ni enviar copia a una cuenta de Super Admin).
WhatsApp comercial utiliza exclusivamente el número de contacto de la empresa en
Configuración, una vez que un administrador de la empresa lo autoriza. El cambio
de teléfono invalida la autorización, que puede revocarse en cualquier momento.
No hay fallback al número personal de profesionales/clientes. Demo, datos
sintéticos con correo .test y duplicados del teléfono del cliente se excluyen del
WhatsApp comercial. Los perfiles sanitarios, otros sensibles o desconocidos no
exponen nombre del cliente ni servicio en WhatsApp: estos detalles se consultan
en la agenda autenticada.

Solo tras verificar la plantilla Utility `citaflow_reserva_empresa_v1` (es_CO,
orden empresa/profesional/cliente/servicio/fecha/horario) APROBADA en la cuenta
emisora, habilitar `CITAFLOW_WHATSAPP_COMPANY_BOOKING_ENABLED=true` y mantener
`CITAFLOW_WHATSAPP_PROFESSIONAL_ENABLED=false`. Ambos están desactivados por
defecto; si se habilita la empresa, se suprime el WhatsApp personal.
Mientras se aprueba la plantilla de empresa, se admite únicamente la alternativa
Utility previamente aprobada `citaflow_reserva_profesional_v1` mediante
`CITAFLOW_WHATSAPP_COMPANY_BOOKING_TEMPLATE=citaflow_reserva_profesional_v1`.
El destino sigue siendo siempre el número comercial optado y los parámetros
respetan el orden de esa plantilla. No se admite ninguna plantilla Marketing.
