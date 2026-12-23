# Cambios

Formato basado en [Keep a Changelog](https://keepachangelog.com/es-ES/1.1.0/); versiones según [SemVer](https://semver.org/lang/es/).

## [Sin publicar]

### Añadido
- Inicio de sesión de Nextcloud en el navegador (también con 2FA o SSO), sin crear ni copiar contraseñas de aplicación. Si la contraseña deja de valer se renueva con «Volver a iniciar sesión», y al desconectar se revoca.

### Corregido
- La app no se bloqueaba si se salía de ella con el diálogo «Confirma que eres tú» abierto: al volver se veían los códigos.
- Si la app se bloqueaba durante la primera subida a Nextcloud (o si el fichero del servidor había desaparecido), se subía una bóveda vacía y se daba por sincronizada.
- Con la contraseña de la app, un cambio hecho justo antes de bloquearse no se subía hasta el siguiente desbloqueo. Ahora se deja cifrado con la contraseña maestra y se sube con la app bloqueada (salvo que otro dispositivo haya cambiado algo: entonces se fusiona al desbloquear).
- Al conectar con la dirección WebDAV que muestra Nextcloud (`…/dav/files/usuario/`), la bóveda se guardaba fuera de la carpeta `Mis2FA` y no se sincronizaba con los demás dispositivos. También se aceptan direcciones copiadas del navegador. Quien ya se conectó así debe desconectar y volver a conectar.
- Hacer dos cambios seguidos o bloquear la app durante una sincronización mostraba un falso «No se ha podido sincronizar».
- Con servidores Apache que comprimen las respuestas (ETag terminado en `-gzip`), los cambios no se subían nunca.
- Si la dirección escrita redirige a otra (a `www.` o a `/nextcloud`), se usa la definitiva en lugar de dar un error genérico; la comprobación se hace sin enviar las credenciales. Si la redirección aparece más tarde, el error lo explica.
- Al escribir la nueva contraseña maestra sin conexión, el diálogo se cerraba como si se hubiera aceptado. Ahora muestra el error, y el botón para escribirla no desaparece hasta conseguirlo.
- Si la app se cerraba justo al quitar su contraseña, la sincronización quedaba parada sin avisar. A quien ya le haya pasado se le pide la contraseña maestra.
- El recordatorio de copia de seguridad también aparece si Nextcloud lleva más de 7 días sin poder sincronizar.

## [1.0.0] - Sin publicar

Primera versión (versionCode 2, con las correcciones de la revisión de seguridad).

### Segunda revisión de seguridad
- Cambiar la contraseña maestra exige la actual y volver a autenticarse; desconectar Nextcloud también pide autenticación.
- Aviso cuando el reloj del móvil difiere más de 15 s del de Nextcloud, con opción de usar la hora del servidor.
- Contraseña propia de la app (opcional, con desbloqueo por huella en Android 11+): segunda capa de cifrado de la bóveda y de la clave de sincronización que no depende del PIN del teléfono.
- Las modificaciones se fechan con la hora del servidor y al fusionar se recortan las fechas en el futuro.
- Detección de *rollback* del servidor con un número de revisión dentro de la bóveda cifrada.
- La clave secreta y los enlaces pendientes ya no se guardan en el estado de la actividad.
- Las pantallas con la clave o el QR de una cuenta impiden capturas aunque estén permitidas en Ajustes.
- Editar una cuenta ya no pisa los cambios que lleguen por sincronización mientras tanto.
- Aviso de clave secreta demasiado corta (menos de 80 bits).
- Las cuentas MD5 de Google Authenticator se omiten avisando, y Steam usa siempre periodo de 30 s.
- Al borrar definitivamente una cuenta, también desaparece de las instantáneas locales.
- La descarga de iconos rechaza direcciones de la red local y redirecciones a HTTP, y antes de descargarlos todos muestra los dominios.
- El portapapeles ya no lleva el nombre del servicio en la etiqueta.
- Aviso cuando un enlace `otpauth://` tiene un emisor distinto en la etiqueta y en el parámetro.
- Leer un QR de una imagen grande en Android 8 ya no agota la memoria.

### Utilidad y diseño
- Vista previa al importar para elegir qué cuentas añadir, con duplicados y claves cortas marcados.
- Importación de copias cifradas de Aegis y 2FAS.
- Recordatorio de hacer una copia si no hay Nextcloud y la última es de hace más de 30 días.
- Etiquetas para filtrar cuentas y orden manual.
- Búsqueda siempre visible en la parte de abajo, barra superior compacta; Intro copia el código si queda una sola cuenta.
- Escáner con linterna, zoom y análisis a 720p.
- HOTP: el código no se muestra hasta generarlo.
- Mosaico de Ajustes rápidos para abrir el escáner.
- Un único anillo de cuenta atrás cuando todas las cuentas comparten periodo, y modo compacto.
- Código en color neutro (rojo solo al final) y siguiente código solo en los últimos 10 segundos.
- Colores del fondo de pantalla (Material You) opcionales.
- Confirmación en la tarjeta al copiar, con vibración, y TalkBack anuncia los segundos que quedan.

### Corregido
- Importar una copia de seguridad después de editar una cuenta la duplicaba con el mismo id: la lista se cerraba y al sincronizar se perdía una de las dos. Ahora cada cuenta importada recibe un id nuevo.
- Una cuenta guardada con valores fuera de rango (periodo 0, más de 10 cifras) cerraba la app en cada arranque. Se corrigen al leerla; un secreto no válido se muestra como error en lugar de un código falso.
- Con el bloqueo activado y las capturas permitidas, los códigos se veían en la miniatura de "Recientes".
- Con la app bloqueada, TalkBack y otros servicios de accesibilidad podían leer los códigos de debajo del bloqueo, y un campo con foco seguía recibiendo lo tecleado.
- El portapapeles no se borraba si el sistema cerraba la app antes de tiempo (ahora hay un borrado de respaldo con WorkManager, que solo guarda la huella del código).
- Dos primeras escrituras simultáneas podían generar dos veces la clave del Keystore.
- La sincronización no terminaba nunca con servidores que no envían ETag.
- Se limita a 5 MB lo que se descarga de Nextcloud.
- El cifrado de la configuración de sincronización ya no se hace en el hilo principal.
- Los errores de sincronización se clasificaban mal ("dirección incorrecta" para errores de cifrado, entre otros).

### Seguridad
- Las GitHub Actions se fijan por SHA de commit.
- El diálogo de cambio de contraseña y SECURITY.md avisan de que las versiones antiguas de `vault.json` en Nextcloud siguen cifradas con la contraseña anterior, y SECURITY.md explica el riesgo de las CA de usuario para la contraseña de aplicación.

### Mejorado
- Conexión con Nextcloud para quien inicia sesión con su email o LDAP (se consulta el ID de usuario real).
- Mensaje claro cuando la copia del servidor o un fichero importado es de una versión más nueva de la app.
- Los QR de dos exportaciones distintas de Google Authenticator ya no se mezclan.
- Las lápidas de borrado de más de 180 días se descartan.
- El reloj de la pantalla de inicio se para en segundo plano y la sincronización al volver a la app se hace como mucho cada 30 s.
- Más tests: importación con ids repetidos, datos fuera de rango, rutas WebDAV, caducidad de lápidas y casos límite de la fusión.

### Añadido
- Iconos de los servicios, descargados a petición directamente de la web de cada servicio (en cada cuenta o todos a la vez desde Ajustes). Se guardan cifrados en la bóveda y se sincronizan.
- Códigos TOTP, HOTP y Steam Guard (SHA-1, SHA-256 y SHA-512; de 4 a 10 cifras; cualquier periodo).
- Añadir cuentas escaneando un QR (CameraX + ZXing, sin servicios de Google), desde una imagen, escribiendo la clave o abriendo un enlace `otpauth://` (con confirmación).
- Importar desde Google Authenticator (QR de transferencia, también en varios lotes), Aegis y 2FAS (sin cifrar), Ente Auth (texto) y listas de enlaces `otpauth://`.
- Exportar una copia cifrada con contraseña o en texto `otpauth://`.
- Sincronización cifrada de extremo a extremo con Nextcloud: un único fichero, subidas con `If-Match`, fusión que nunca borra por ausencia y cambio de contraseña maestra.
- Bóveda local cifrada con el Android Keystore (StrongBox si está disponible), escritura atómica e instantáneas automáticas con recuperación.
- Papelera sin vaciado automático y "Deshacer".
- Bloqueo con biometría fuerte o PIN (inmediato, 1 o 5 minutos), nueva autenticación antes de exportar o mostrar un QR, capturas bloqueadas, códigos ocultables y portapapeles sensible con borrado automático.
- Tutorial de bienvenida en la primera instalación (4 pantallas que se pueden saltar), que se puede volver a ver desde Ajustes; la app empieza sin cuentas.
- Siguiente código, anillo de cuenta atrás, búsqueda, cuentas fijadas y orden configurable.
- Exclusión total del autocompletado (las claves nunca se ofrecen a un gestor de contraseñas) y protección contra *tapjacking*.
- Tema claro, oscuro y negro puro; icono temático; español, inglés, francés, alemán e italiano.
