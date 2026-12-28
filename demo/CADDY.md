# Master Barber en el dominio actual

Guía para ensayo. No aplicada. Confirmar primero la configuración efectiva de Caddy y del CDN.
El GET de /demo-api/api/v1/public/master-barber/services devolvió el mismo HTML que la raíz.
El frontend espera JSON y presenta los errores de inicio como sesión no disponible.

## Preparación

1. Seguir los pasos de aislamiento de README.md. Comprobar si ya existe una segunda instancia.
   Usar un backend privado independiente con el JAR que incluye DemoAccess y DemoController,
   MySQL exclusivo citaflow_demo, tenant sintético, demo_instance y synthetic_demo_only.
   Verificar la membresía vigente, la cuenta dedicada sin contraseña y las claves independientes.
   Usar únicamente ejemplos ficticios. Nunca apuntar al tenant comercial ni copiar su base.
   Bloquear tráfico saliente a proveedores y desactivar los canales y tareas de renovación.
2. Solo para ese proceso, usar los argumentos del paso 5 de README.md con el origen HTTPS
   exacto de cada entorno. El ejemplo supone que escucha en 127.0.0.1:49187 en la misma máquina.
   Verificar antes el puerto y el aislamiento. Mantener ambas banderas apagadas en el comercial.
3. Integrar el siguiente fragmento dentro del sitio, antes del fallback HTML. Los manejadores
   comerciales existentes deben quedar en otro handle y el try_files de la SPA dentro del
   último handle. Si se deja try_files global, Caddy puede reescribir la URL antes del proxy.
   Mantener el root del build y el resto de controles de seguridad. La ruta demo conserva /api/v1.

```caddyfile
@demoPage {
    path /
    query demo=true
}
handle @demoPage {
    header Cache-Control "no-store"
    header Referrer-Policy "no-referrer"
    rewrite * /demo.html
    file_server
}
handle_path /demo-api/* {
    @allowedPost {
        method POST
        path /api/v1/auth/demo/start /api/v1/auth/demo/resume /api/v1/auth/demo/logout /api/v1/auth/demo/reserve
    }
    @allowedGet {
        method GET
        path_regexp demoReads ^/api/v1/(public/master-barber/(services|professionals|slots|availability|closures|theme|reviews)|companies/master-barber/(appointments(/report)?|employees(/[0-9]+/(schedule|services))?|customers|categories|services|profile|closures|reminders(/channels|/templates)?|appointment-email-templates))$
    }
    header Cache-Control "no-store"
    route {
        reverse_proxy @allowedPost 127.0.0.1:49187 {
            header_up X-CitaFlow-Demo 1
            header_up -Forwarded
            header_up -X-Forwarded-Prefix
        }
        reverse_proxy @allowedGet 127.0.0.1:49187 {
            header_up X-CitaFlow-Demo 1
            header_up -Forwarded
            header_up -X-Forwarded-Prefix
        }
        respond 403
    }
}
```

4. Excluir del caché del CDN las entradas con demo=true y /demo-api/*, conservar Origin,
   aplicar límites por IP y aceptar cabeceras de IP solo de proxies de confianza.
   Validar la copia completa con caddy validate --config ./Caddyfile --adapter caddyfile
   antes de cualquier cambio. No registrar cuerpos, tokens ni cookies.
5. Probar en ensayo. El catálogo de /demo-api/api/v1/public/master-barber/services debe
   devolver application/json con demo=true. El de /api/v1/public/master-barber/services
   debe conservar demo=false. Abrir /?demo=true y verificar que POST a
   /demo-api/api/v1/auth/demo/start devuelve JSON con rol COMPANY_ADMIN, master-barber
   y cookie HttpOnly Secure exclusiva de demo. Verificar recarga, cierre, rechazo de
   Suscripciones, otras empresas y escrituras. Probar /?demo=true&view=cliente solo con
   datos sintéticos. Confirmar que el login habitual sigue intacto.
6. Si falla, bloquear /demo-api/* con 503 sin fallback a la API comercial y retirar el
   acceso al proceso aislado. No habilitar las banderas de demo en el backend habitual.
