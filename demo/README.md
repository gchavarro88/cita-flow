# Master Barber de demostración

## Prueba local en el Mac

Usa Docker Desktop, Java 25, Maven 3.9, Node y Python 3.10 o superior. El entorno usa exclusivamente
127.0.0.1, los puertos 5198 y 49187 y un contenedor propio de MySQL 8.4. No carga el archivo .env
del proyecto. No reutilices el entorno, bases ni credenciales de clientes.

Si ya está compilado, abre **Abrir-Master-Barber.command** desde Finder. El lanzador inicia los
servidores si hace falta y pide una invitación con el Super Admin sintético del Mac. Deja la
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
La opción adicional `--seed` completa las reservas futuras de diciembre de 2026 hasta la cantidad
objetivo a través de la API pública de reservas. Omite fechas cerradas y pasadas. No es necesaria
si la agenda ya está cargada. Los recordatorios de ejemplo se insertan sin canal operativo.
Ctrl+C en la terminal del servidor detiene solo la aplicación de prueba. Conserva el contenedor.

En una segunda terminal, desde `~/Documents/GitHub/cita-flow`, se puede elegir una de estas opciones.

- `python3 demo/local.py --open` genera un acceso nuevo e intenta abrirlo en el navegador predeterminado.
- `python3 demo/local.py --copy-links` copia los dos enlaces locales al portapapeles.
- `python3 demo/local.py --copy-password` copia la contraseña aleatoria del presentador local.
  Entra a http://127.0.0.1:5198/superadmin/ con `presentador@example.test` y pega la contraseña.
  Limpia después el portapapeles. En Empresas, Master Barber, Enlaces de demo, genera y copia un
  acceso distinto por persona. El botón de abrir consume esa invitación. Revocar invalida todas las
  invitaciones y sesiones administrativas de la demo. Las credenciales locales se guardan fuera del
  repositorio en ~/Library/Application Support/CitaFlowDemo, con permisos privados. No compartas esa carpeta.

La administración se abre en /demo.html con un código aleatorio de un solo uso en el fragmento, válido
24 h. El navegador lo quita del historial al abrir, lo canjea por POST y recibe una cookie HttpOnly
SameSite Strict de 30 minutos que no prolonga al recargar. El servidor guarda solamente el hash del código.
El enlace sin código solo reanuda una sesión ya abierta. El enlace de cliente es
http://127.0.0.1:5198/demo.html?company=master-barber . Reserva un turno y verifica el número en Agenda
con Actualizar o al volver a la pestaña. El servidor reemplaza cualquier contacto introducido por
una identidad sintética. Los dos enlaces locales funcionan únicamente en el Mac.

## Verificación técnica

Usa una instancia de ensayo dedicada antes de repartir enlaces. `verify.py` revoca sesiones e invitaciones,
prueba expiración, inactividad y permisos, y restaura la empresa de prueba. La prueba de Chrome agrega
una reserva para el día siguiente y espera datos visibles en la semana actual. Requiere Playwright y Chrome.

```sh
cd ~/Documents/GitHub/cita-flow
python3 demo/verify.py
cd ../cita-flow-ui
NODE_PATH="$HOME/.npm/_npx/e41f203b7505f1fb/node_modules" node tests/demo.cjs
```

## Publicación posterior

1. Revisa ambos árboles y los cambios archivo por archivo. Conserva separados los dos stash de WhatsApp.
   Excluye las credenciales, los binarios locales, las pruebas de presentación y los archivos de escritorio
   del paquete web. Genera el JAR con Maven y el frontend con npm ci y npm run build. Publica solo el JAR
   y el contenido de dist. No uses Vite Preview ni demo/local.py en Internet.
2. Prueba primero en staging. Respalda el master, aplica Flyway master V8 y verifica que demo_instance
   y demo_invitation estén vacías en instalaciones normales. No hay migraciones nuevas de tenant.
   Despliega backend antes de frontend con CITAFLOW_DEMO_ENABLED=false en el entorno real.
3. Crea una instalación **separada** para prospectos, con DNS y TLS propios y sin conectividad a producción.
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
5. Sirve demo.html y assets en el mismo origen que /api. Separa el acceso al Super Admin con un control
   adicional, por ejemplo VPN. No cargues analítica en la demo o en el generador de invitaciones. Configura
   CSP, no-store, no-referrer y límites de frecuencia para login, canje y reservas públicas. Evita registrar
   cuerpos, cookies, cabeceras de autorización o invitaciones. Verifica que el frontend servido corresponde al
   mismo build del backend y que los orígenes no comparten cookies.
6. Solo tras verificar el aislamiento activa CITAFLOW_DEMO_ENABLED=true en la instalación de demostración.
   El indicador restringe las escrituras de toda esa instancia. Nunca se activa en la instalación comercial.
   Comprueba en móvil y escritorio la generación, consumo único, expiración, rechazo de cambios, empresa
   inactiva, visibilidad de citas y recordatorios, reserva del cliente y ausencia de envíos. Haz también
   una comprobación normal de login y reserva en staging sin la bandera.
7. Para WhatsApp, copia el enlace individual que genera el Super Admin en el dominio HTTPS de demo
   y el enlace de cliente del mismo dominio terminado en /demo.html?company=master-barber. Los prospectos
   ven la misma agenda de ejemplos. Evita información personal en todo el entorno. El enlace de cliente
   sigue disponible mientras el entorno de demo esté activo.
8. Para retirar el acceso, revoca primero las invitaciones y sesiones, bloquea el dominio de demo en el
   proxy y detén el servicio aislado. Desactivar la bandera por sí sola restaura el comportamiento ordinario
   del servidor. Ante una regresión revierte los artefactos conservando las tablas aditivas y el historial Flyway.
