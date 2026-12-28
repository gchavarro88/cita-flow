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

Abre http://127.0.0.1:5198/?demo=true o usa `python3 demo/local.py --open`.
`python3 demo/local.py --copy-links` copia únicamente ese enlace local. La reserva de
prueba queda desactivada para evitar escrituras en la agenda. La base local de ensayo es
sintética. En el entorno publicado se usará el tenant existente del mismo backend.
El modo histórico de invitaciones se conserva solo para pruebas con `--legacy`.
No se necesita la configuración de CADDY.md para esta versión.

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

Después de compilar, usa Chrome, Docker con mysql:8.4 y Playwright. Ajusta NODE_PATH
a la instalación de Playwright de tu Mac si cambia la ruta. Con el lanzador local
activo en 5198, la prueba rápida abre la demo y verifica el menú y el cierre.
La segunda prueba inicia un entorno desechable de dos empresas en el puerto 5199.
No usa conexiones ni credenciales de AWS.

```sh
export NODE_PATH="$HOME/.npm/_npx/e41f203b7505f1fb/node_modules"
cd ~/Documents/GitHub/cita-flow-ui
node tests/demo-public.cjs
cd ../cita-flow
python3 -B src/test/python/onboarding.py --showcase
```

## Publicación del visor en el backend existente

1. Revisar ambos PR y compilar el JAR y dist. Excluir archivos locales, binarios,
   archivos de escritorio y los stash de WhatsApp. Desplegar primero el backend
   con la opción de visor desactivada. No hay migración nueva ni se crea un usuario.
   No ejecutar Seed90, local.py ni verify.py en el servidor.
2. Verificar en master la asignación única de master-barber al ID 1 y a
   citaflow_tenant_master_barber, estado activo, membresía vigente, America/Bogota
   y COP. Verificar que solo se mostrarán datos de demostración. El enlace es público
   y reutilizable. Cualquier visitante podrá ver horarios, servicios aprobados, precios,
   importes, estados y estadísticas. Los alias de personas son seudónimos. Una fecha y
   un servicio pueden permitir inferencias si alguien ya conoce una cita. No habilitar
   el visor si hay citas cuya exposición no está autorizada.
3. En ensayo validar que el proxy HTTPS remite /api/* al backend actual y conserva
   Origin. Spring debe reconocer HTTPS detrás del proxy. Confiar únicamente en el proxy
   local, que debe sobrescribir las cabeceras reenviadas e impedir acceso directo a Java.
   Verificar la dirección del cliente para el límite por IP y excluir /api/v1/showcase/*
   del caché. No registrar cookies ni respuestas. No se requiere /demo-api ni otro DNS.
4. Usar estas propiedades del mismo servicio, sustituyendo el origen exacto y el ID
   verificado en ensayo. Para la publicación prevista son las siguientes.

```properties
citaflow.demo.enabled=false
citaflow.demo.public-entry=false
citaflow.showcase.enabled=true
citaflow.showcase.company-id=1
citaflow.showcase.origin=https://citaflow.evolthia.com
```

5. Publicar el contenido de dist del mismo cambio y renovar el caché del HTML.
   Abrir https://citaflow.evolthia.com/?demo=true en una ventana privada. Verificar
   POST /api/v1/showcase/start con JSON vacío y cabecera X-CitaFlow-Showcase 1,
   respuesta DEMO_VIEWER sin JWT, cookie cf_showcase HttpOnly Secure SameSite Strict
   exclusiva de /api/v1/showcase y GET /api/v1/showcase/snapshot. La respuesta no
   contiene cuentas, nombres personales, teléfonos, correos, mensajes ni plantillas.
   Verificar Agenda, Dashboard, Reportes, Recordatorios y ausencia de Suscripciones.
   Cerrar sesión y comprobar que la cookie anterior ya no obtiene datos. Comprobar el
   login habitual y que la agenda sigue sin cambios. Nunca probar una reserva real.
6. Las sesiones caducan a los 30 minutos y residen solo en memoria. Un reinicio
   las revoca. En varias réplicas se necesita afinidad de sesión. Cada inicio y lectura
   tiene un límite por IP de 20 por minuto por proceso. La vista se actualiza al volver
   a la pestaña, cada minuto y con Actualizar. Para retirar la demo, desactivar
   citaflow.showcase.enabled y reiniciar el servicio. No activar la bandera histórica.
