# Master Barber de demostración

## Prueba local en el Mac

Usa Docker Desktop, Java 25, Maven 3.9, Node y Python 3.10 o superior. El entorno usa exclusivamente
127.0.0.1, los puertos 5198 y 49187 y un contenedor propio de MySQL 8.4. No carga el archivo .env
del proyecto. No reutilices el entorno, bases ni credenciales de clientes.

Si ya está compilado, abre **Abrir-Master-Barber.command** desde Finder. El lanzador inicia los
servidores si hace falta y abre el acceso público de prueba. Deja la
ventana abierta. Vuelve a ejecutarlo para otra sesión. El lanzador es privado y no se distribuye.

Para reconstruir desde ambos repositorios contiguos en el Mac, con los servidores de demo detenidos,
ejecuta en Terminal

```sh
cd ~/Documents/GitHub/cita-flow-ui
npm ci
npm run build
cd ../cita-flow
export JAVA_HOME=$(/usr/libexec/java_home -v 25)
export PATH="$JAVA_HOME/bin:$PATH"
MVN=$(find "$HOME/.m2/wrapper" -path '*/apache-maven-3.9.16/bin/mvn' | head -1)
"$MVN" -o package
docker image inspect mysql:8.4 >/dev/null || docker pull mysql:8.4
python3 -u demo/local.py
```

La primera ejecución prepara un contenedor nuevo. La siguiente utiliza ese mismo contenedor.
La opción adicional `--seed` ejecuta una sola vez el lote de 90 citas descrito más abajo.
Si el servidor ya está iniciado, usa `python3 demo/seed_local.py` para simular y
`python3 demo/seed_local.py --apply` para aplicar al contenedor marcado. Ctrl+C en la terminal
detiene solo la aplicación de prueba y conserva el contenedor.

- Administración de solo lectura en http://127.0.0.1:5198/?demo=true
- Cliente de prueba en http://127.0.0.1:5198/?demo=true&view=cliente

Desde el repositorio backend, `python3 demo/local.py --open` abre la primera dirección y
`python3 demo/local.py --copy-links` copia ambas. Solo funcionan en este Mac. El enlace es
reutilizable. La sesión dura 30 minutos sin prórroga al recargar. Se usa una cookie HttpOnly
SameSite Strict limitada a /demo-api/api/v1/auth/demo. El cliente puede crear una reserva
de prueba con contactos sustituidos por el servidor. Comprueba su número en Agenda con
Actualizar. Los prospectos comparten la misma agenda de ejemplos.

## Lote para Master Barber existente

Seed90.java permite cargar la empresa existente sin crear empresas ni configurar el acceso
público. La agenda comercial de /?company=master-barber y la instalación aislada de
/?demo=true usan bases independientes. Nunca conectes la demo pública a la base comercial.

Usa Java 25 y Connector/J con una conexión autorizada a MySQL 8 donde master y tenant
estén en el mismo servidor. Verifica el certificado del servidor y la CA en Java. Usa una
cuenta limitada con lectura de company en master y de las tablas necesarias en el tenant,
visibilidad de triggers, permisos de bloqueo e INSERT solo para customer, appointment
y appointment_history. Antes de aplicar confirma por separado el ID de Master Barber en
Super Admin, que la empresa se usa para demostración, que no hay automatizaciones externas
que reaccionen a las inserciones y que tienes respaldo. No uses la contraseña de la aplicación.
El script pide la clave de MySQL sin eco en Terminal.

```sh
cd ~/Documents/GitHub/cita-flow
export JAVA_HOME=$(/usr/libexec/java_home -v 25)
export PATH="$JAVA_HOME/bin:$PATH"
read 'CF_DB_HOST?Host MySQL autorizado con puerto: '
read 'CF_MASTER?Nombre de la base master: '
read 'CF_DB_USER?Usuario MySQL limitado: '
export CF_DB_HOST CF_MASTER CF_DB_USER
JAR=$(find ~/.m2/repository/com/mysql/mysql-connector-j -name 'mysql-connector-j-[0-9]*.jar' ! -name '*-sources.jar' ! -name '*-javadoc.jar' | head -1)
java -cp "$JAR" demo/Seed90.java
# Tras revisar el resumen y comparar el ID independiente
read 'ID?ID verificado en Super Admin: '
java -cp "$JAR" demo/Seed90.java --apply-master-barber "$ID"
```

Sin argumentos solo calcula disponibilidad. Cada ejecución sortea los espacios de nuevo.
Se bloquea brevemente el calendario en la transacción. Se exige el slug master-barber,
nombre Master Barber, empresa activa en COP, America/Bogota y asignación exclusiva de
citaflow_tenant_master_barber. El lote requiere disponibilidad en ambos meses. Excluye
domingos, cierres registrados, 31 de diciembre y 1 de enero, ausencias y reservas ocupadas.
Usa empleados activos, servicios asignados, precio y duración existentes. Crea 90 clientes
@example.test sin teléfono, 90 citas confirmadas y su historial, sin llamar a proveedores.
Una repetición detecta el lote por su prefijo de correo y se detiene. Si falla una validación,
no se confirma la transacción. Comprueba los dos meses en Agenda con la vista de 30 días.
No vuelvas a ejecutar a ciegas si se pierde la conexión durante la confirmación.

## Verificación técnica

Usa una instancia de ensayo dedicada antes de repartir enlaces. `verify.py` revoca sesiones e invitaciones,
prueba expiración, inactividad y permisos, y restaura la empresa de prueba. La prueba de Chrome agrega
una reserva para el día siguiente y espera datos visibles en la semana actual. Requiere Playwright y Chrome.

```sh
cd ~/Documents/GitHub/cita-flow
python3 demo/verify.py
cd ../cita-flow-ui
NODE_PATH="$HOME/.npm/_npx/e41f203b7505f1fb/node_modules" node tests/demo-public.cjs
```

## Publicación posterior

1. Revisa ambos árboles y los cambios archivo por archivo. Conserva separados los dos stash de WhatsApp.
   Excluye las credenciales, los binarios locales, las pruebas de presentación y los archivos de escritorio
   del paquete web. Genera el JAR con Maven y el frontend con npm ci y npm run build. Publica solo el JAR
   y el contenido de dist. No uses Vite Preview ni demo/local.py en Internet.
2. Prueba primero en staging. Respalda el master, aplica Flyway master V8 y verifica que demo_instance
   y demo_invitation estén vacías en instalaciones normales. No hay migraciones nuevas de tenant.
   Despliega backend antes de frontend con CITAFLOW_DEMO_ENABLED=false en el entorno real.
3. Crea una instalación **separada** para prospectos, detrás del mismo host HTTPS y sin conectividad a producción.
   Usa MySQL independiente, master citaflow_demo y tenant citaflow_tenant_master_barber. Aplica Flyway master
   V1 a V8 y tenant V1 a V14. Usa secretos, usuarios de BD de mínimo privilegio, credenciales del Super Admin
   y clave de firma exclusivos. No copies datos ni copias de seguridad reales. Revisa la función setup de
   local.py como referencia de los registros sintéticos. Aprovisiona el marcador synthetic_demo_only en la
   base ficticia, la cuenta sin contraseña citaflow:demo:master-barber, su único rol COMPANY_ADMIN, la empresa
   activa, la suscripción vigente y demo_instance. Verifica los datos manualmente antes de habilitar la demo.
4. Configura exclusivamente en esa instalación CITAFLOW_AUTH_MODE=local, CITAFLOW_DEMO_ORIGIN con el origen
   HTTPS exacto sin barra final, CITAFLOW_AUTH_SECURE_SESSION_COOKIE=true, CITAFLOW_GRAPH_MAIL_ENABLED=false,
   CITAFLOW_WHATSAPP_BOOKING_ENABLED=false, CITAFLOW_WHATSAPP_REMINDER_ENABLED=false,
   CITAFLOW_RENEWALS_ENABLED=false y SPRING_MAIL_HOST vacío. No instales tokens de proveedores. Bloquea
   correo y mensajería salientes por red. Impide accesos externos al backend y a MySQL. El proxy debe
   preservar Origin, terminar TLS y comunicar el esquema seguro a Spring solo desde proxies confiables.
5. Mantén ambas opciones desactivadas en el backend comercial. Solo en el servicio aislado,
   tras verificar los datos y bloquear salidas, añade estos argumentos al JAR de la demo.

```sh
--citaflow.demo.enabled=true --citaflow.demo.public-entry=true --citaflow.demo.origin=https://citaflow.evolthia.com --server.forward-headers-strategy=framework
```

6. En el host actual sirve demo.html sin analítica para el parámetro demo. Mantén el resto
   de la navegación y /api/ en su destino actual. El ejemplo Nginx requiere definir el upstream
   citaflow_demo_backend en la red privada. Configura límites por IP del cliente en el ingreso
   y excluye las rutas de demo del caché. No registres cookies, cuerpos ni autorización.
   Configura real_ip solo para balanceadores de confianza. No permitas acceso directo al upstream.

```nginx
# Dentro de location = /, antes del manejo habitual de la SPA
if ($arg_demo = true) { rewrite ^ /demo.html last; }

# Dentro de server
location = /demo.html {
    add_header Cache-Control "no-store" always;
    add_header Referrer-Policy "no-referrer" always;
    add_header Content-Security-Policy "default-src 'self'; img-src 'self' data: blob:; style-src 'self' 'unsafe-inline'; frame-ancestors 'none'" always;
    try_files /demo.html =404;
}
location ^~ /demo-api/ {
    if ($uri !~ "^/demo-api/api/v1/(auth/demo/(start|resume|logout|reserve)|companies/master-barber/[a-z0-9/-]+|public/master-barber/(services|professionals|slots|availability|closures|theme|reviews))$") { return 403; }
    proxy_set_header Host $host;
    proxy_set_header Forwarded "";
    proxy_set_header X-Forwarded-Prefix "";
    proxy_set_header X-Forwarded-Host $host;
    proxy_set_header X-Forwarded-Port 443;
    proxy_set_header X-Forwarded-Proto https;
    proxy_set_header X-Forwarded-For $remote_addr;
    proxy_set_header X-CitaFlow-Demo 1;
    add_header Cache-Control "no-store" always;
    proxy_pass http://citaflow_demo_backend/;
}
```

7. Valida nginx -t y prueba en staging con el origen correspondiente. Comprueba en Chrome
   móvil y escritorio los enlaces, ausencia de solicitudes comerciales, sesión independiente,
   denegación de Suscripciones, escrituras y otros tenants, y reserva visible sin envíos.
   Comprueba también login y reserva normales. Los límites de respaldo por minuto por instancia
   son 20 inicios y 8 reservas por IP, 600 operaciones combinadas en total.
   Solo tras esas comprobaciones comparte https://citaflow.evolthia.com/?demo=true y
   https://citaflow.evolthia.com/?demo=true&view=cliente . No hace falta otro DNS.
8. Para retirar el acceso bloquea /demo-api/ en el proxy y detén el backend aislado.
   Revocar sesiones no inutiliza un enlace público reutilizable. Ante una regresión revierte
   los artefactos conservando las tablas aditivas y el historial Flyway.
