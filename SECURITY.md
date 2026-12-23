# Seguridad

## Informar de una vulnerabilidad

**No abras una incidencia pública** para fallos de seguridad. Usa el aviso privado de GitHub:
pestaña **Security → Report a vulnerability** del repositorio
([enlace directo](https://github.com/MisApps-labs/mis_2fa/security/advisories/new)).

Indica la versión de la app, los pasos para reproducirlo y el impacto. Intentaré responder en un plazo de 7 días.

Este es un proyecto personal mantenido en el tiempo libre y **no ha pasado una auditoría de seguridad independiente**.

## Modelo de amenazas

Mis 2FA protege tus claves secretas frente a:

| Amenaza | Protección |
|---------|------------|
| Quien controla o accede al servidor Nextcloud (administrador, atacante, intercepción del tráfico) | La bóveda viaja y se guarda cifrada de extremo a extremo con tu contraseña maestra. El servidor no ve ni el número de cuentas ni sus nombres. |
| Quien copia los ficheros de la app (copia de seguridad, otro dispositivo, análisis forense sin desbloquear el Keystore) | Todo lo guardado en el dispositivo está cifrado con una clave del Android Keystore que no se puede extraer. |
| Quien coge tu teléfono desbloqueado | Bloqueo de la app con biometría fuerte, PIN del dispositivo o contraseña propia de la app; nueva autenticación antes de exportar, mostrar un QR, cambiar la contraseña maestra o desconectar Nextcloud. |
| Quien sabe el PIN del teléfono, o lo extrae con el Keystore desbloqueado | Con la **contraseña de la app** activada, la bóveda tiene una segunda capa cifrada con una clave derivada de esa contraseña, que solo está en memoria mientras la app está desbloqueada. |
| Un servidor que devuelve una versión antigua de `vault.json` (*rollback*) | Contador de revisión dentro de la parte cifrada: si baja, se avisa y se vuelve a subir la versión buena. |
| Reloj del móvil adelantado o atrasado | Se compara con la hora del servidor de Nextcloud; si difiere más de 15 s se avisa y se pueden generar los códigos con la hora del servidor. |
| Capturas de pantalla, grabación y vista de "Recientes" | `FLAG_SECURE` activado por defecto. |
| Otras apps que leen el portapapeles | Códigos marcados como sensibles y borrado automático (también si el sistema cierra la app antes de tiempo). |
| Una web que abre un enlace `otpauth://` para colarte una cuenta suya | Los enlaces externos se confirman antes de añadirse. |
| Gestores de contraseñas que ofrecen guardar lo que escribes (p. ej. el de Google) | Toda la app, incluidos los diálogos, está excluida del autocompletado: ni las claves secretas ni las contraseñas salen hacia ellos. |
| Apps que dibujan encima para engañarte a pulsar algo (*tapjacking*) | Se ignoran los toques cuando la ventana está tapada por otra app. |
| Pérdida de datos por fallos, borrados por error o conflictos | Ver "Integridad y disponibilidad". |

**No protege** frente a un teléfono comprometido (root, malware con permisos de accesibilidad) mientras la app está desbloqueada, ni frente a quien conozca tu contraseña maestra y tenga acceso a tu Nextcloud.

## Diseño criptográfico

### Almacenamiento en el dispositivo

- Las cuentas se guardan en un único fichero (`files/vault/vault.bin`) cifrado con **AES-256-GCM** con una clave del **Android Keystore** (alias `mis2fa_local_key`), generada en **StrongBox** cuando el dispositivo lo tiene y, si no, en el TEE. La clave no es exportable.
- AAD: `mis2fa:local-vault` (la bóveda) y `mis2fa:sync-config` (credenciales de Nextcloud y clave de sincronización, en `files/secure/sync.bin`).
- No se usa `EncryptedSharedPreferences` (obsoleto): el cifrado lo hace la app directamente con el Keystore.
- La clave no está ligada a la autenticación del usuario para que la sincronización en segundo plano pueda funcionar. La protección frente a quien tiene el teléfono desbloqueado la da el bloqueo de la app.

### Contraseña de la app (opcional)

- Al activarla se genera una **clave de bóveda** aleatoria de 256 bits. Se guarda envuelta con `PBKDF2WithHmacSHA256` (600.000 iteraciones) de la contraseña, con AAD `mis2fa-lock:password`, dentro de `files/secure/vault-lock.bin` (a su vez cifrado con el Keystore, AAD `mis2fa:vault-lock`).
- La bóveda y la clave de sincronización llevan una **capa interior** AES-256-GCM con esa clave (cabecera `M2FL1`). Sin la contraseña no se pueden leer aunque se tenga el Keystore del teléfono.
- La clave solo vive en memoria mientras la app está desbloqueada; se borra al bloquear (también si la app sigue en segundo plano al vencer el tiempo de bloqueo).
- **Huella opcional** (Android 11+): una segunda copia de la clave de bóveda envuelta con una clave del Keystore que exige biometría fuerte (`BIOMETRIC_STRONG`) en cada uso y se invalida si se añaden huellas nuevas.
- Mientras está bloqueada, la app no puede leer la bóveda, así que no trae ni fusiona cambios. Lo que se cambió antes de bloquear queda en `files/secure/outbox.bin`, ya cifrado con la contraseña maestra (el mismo contenido que recibe Nextcloud) y además con el Keystore, y se sube con `If-Match` solo si nadie ha tocado el fichero del servidor.
- Al activar o desactivar la contraseña se recifran la bóveda y las instantáneas; al desactivarla se recifra primero y se borra la configuración después, para que un cierre a medias no deje datos ilegibles.
- `allowBackup=false` y reglas de extracción que excluyen todo: los datos nunca van a la copia de Google ni a la transferencia entre dispositivos (además serían ilegibles fuera de este Keystore).

### Cifrado con contraseña (sincronización y copias exportadas)

- Derivación: `PBKDF2WithHmacSHA256`, **600.000 iteraciones**, salt aleatorio de 16 bytes, clave de 256 bits.
- Cifrado: `AES/GCM/NoPadding`, IV aleatorio de 12 bytes por operación, etiqueta de 128 bits.
- El fichero incluye un **verificador** (`mis2fa-key-check-v1` cifrado) para distinguir una contraseña incorrecta de un fichero dañado, y para que un dispositivo con una contraseña equivocada no pueda subir nada.
- AAD distinto para el verificador y los datos, y distinto para la bóveda de Nextcloud (`mis2fa-vault:*`) y las copias exportadas (`mis2fa-backup:*`): un bloque no se puede trasplantar de un fichero a otro.
- Al desbloquear se prueban las formas Unicode equivalentes de la contraseña (NFC/NFD, espacio final), para que una contraseña correcta escrita con otro teclado no deje fuera al usuario.
- Formato completo en [docs/SYNC_FORMAT.md](docs/SYNC_FORMAT.md).

### Transporte

- Solo **HTTPS** (`cleartextTrafficPermitted=false` y rechazo de URLs `http://`).
- Se confía en las autoridades del sistema y en las **instaladas por el usuario**, para permitir un Nextcloud propio con CA privada. Aunque alguien interceptara el TLS, la bóveda va cifrada de extremo a extremo; lo único expuesto sería la contraseña de aplicación de Nextcloud. Ojo: esa contraseña da acceso a **todos** tus archivos de Nextcloud, no solo a `Mis2FA/`. Una CA instalada por una app maliciosa, por tu empresa (perfil de trabajo, MDM) o por un proxy de inspección podría capturarla. Si no usas una CA privada, no instales certificados de usuario; y si sospechas que la contraseña de aplicación se ha expuesto, revócala en Nextcloud (Ajustes → Seguridad → Dispositivos y sesiones).
- Las redirecciones HTTP no se siguen (las credenciales nunca se envían a otro sitio).
- Autenticación con *contraseña de aplicación* de Nextcloud (HTTP Basic sobre TLS). Lo habitual es obtenerla con el inicio de sesión en el navegador (*Login Flow v2*): la app no ve la contraseña de la cuenta, exige HTTPS en todas las direcciones que da el servidor y revoca la contraseña al desconectar o si no se llega a usar. Las creadas a mano no se revocan, porque pueden usarse en más sitios.

### Iconos de los servicios

- Solo se descargan cuando el usuario lo pide (en una cuenta o en Ajustes, con confirmación), **directamente de la web del servicio**: no se usa ningún servicio de favicons de terceros, que vería la lista completa de cuentas. La web del servicio ve la IP y que se pide su icono; no se envía nada de la cuenta.
- Cliente HTTP aparte, sin credenciales ni cookies. Aquí sí se siguen las redirecciones (muchas webs mandan a `www.`), pero nunca de HTTPS a HTTP.
- El DNS de este cliente descarta direcciones privadas, de bucle local, de enlace local y similares: una web no puede usar la descarga para sondear la red local del usuario.
- Antes de descargar todos los iconos desde Ajustes se muestra la lista de dominios que se van a contactar.
- Límites: 512 KB de HTML, 1 MB por imagen, como mucho 8 imágenes por dominio y 4096 px de lado. La imagen se decodifica con `BitmapFactory` del sistema (no se aceptan SVG) y se vuelve a codificar como PNG de 96 px, así que a la bóveda nunca llega el fichero original.
- El icono (PNG en Base64, máximo 48 KB) va dentro de la bóveda cifrada; al leerla se descarta cualquier icono de más de 64 KB.

## Integridad y disponibilidad

- **Escritura atómica** de la bóveda local e **instantáneas cifradas** automáticas (máx. 15, una por hora). Si la bóveda no se puede leer, se restaura la instantánea legible más reciente; si ninguna lo es, la app no escribe nada hasta que el problema se resuelva.
- **Concurrencia**: la subida usa `If-Match` con el ETag descargado. Si otro dispositivo subió antes, el servidor responde 412 y se repite descarga + fusión.
- **Fusión que solo suma**: la ausencia de una cuenta nunca la borra. Solo una lápida (borrado definitivo desde la papelera) elimina una cuenta, y solo si no se ha modificado después. Si una cuenta cambia en dos sitios gana la modificación más reciente; en HOTP se conserva siempre el contador más alto.
- Esto también limita el efecto de un **rollback** del servidor (devolver una versión antigua del fichero): lo antiguo pierde frente a lo local, y los borrados locales se mantienen. Además, la bóveda lleva un número de **revisión** que solo crece; si el servidor devuelve una revisión menor que la última vista, se avisa en la pantalla principal y se sube de nuevo la versión fusionada con una revisión mayor.
- **Marcas de tiempo**: las modificaciones se fechan con la hora del servidor cuando se conoce, y al fusionar se recortan las fechas de más de una hora en el futuro, para que un reloj adelantado no haga ganar siempre a un dispositivo.
- Al editar una cuenta solo se aplican los campos cambiados sobre la versión actual, así que una sincronización que llegue mientras se edita (icono, contador HOTP, fijada…) no se pierde.
- Un fichero del servidor dañado o de otra versión **no se sobrescribe**: la sincronización se detiene y se avisa.

## Limitaciones conocidas

- **Versiones antiguas en Nextcloud.** Nextcloud guarda versiones anteriores de `Mis2FA/vault.json` (y una copia en la papelera si se borra). Al cambiar la contraseña maestra, esas versiones siguen cifradas con la contraseña **antigua**: si la cambias porque alguien podría conocerla, borra también las versiones (pestaña *Versiones* del fichero) y vacía *Archivos eliminados*. La app lo recuerda en el diálogo de cambio de contraseña.
- PBKDF2 es más débil frente a ataques con GPU que Argon2. Se eligió por estar disponible en Android sin código nativo; usa una contraseña maestra larga.
- Las lápidas de borrado van dentro del bloque cifrado, pero el tamaño del fichero y las fechas de modificación de WebDAV son visibles para el servidor.
- Se importan las exportaciones **cifradas** de Aegis (scrypt) y 2FAS (PBKDF2), pero no las de Ente Auth (Argon2): esa hay que exportarla sin cifrar y borrar el fichero después.
- No se importan cuentas con MD5 (Google Authenticator lo permite): se cuentan como omitidas.
- Mientras la app está bloqueada con contraseña propia no se reciben cambios de otros dispositivos; solo se suben los hechos antes de bloquear.
