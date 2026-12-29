# CamX

Aplicación Android que captura la cámara trasera en segundo plano (incluso con la pantalla apagada), graba localmente en MP4, toma fotos JPG silenciosas en máxima calidad y, de forma opcional, transmite video en vivo a una PC Windows o a un reloj Wear OS (enlace directo reloj ↔ teléfono, sin PC de por medio) para supervisar la cámara, ajustar el zoom y controlar la grabación y las fotos de forma remota.

## Características

- **Captura en segundo plano y con pantalla apagada**: `StreamingService` corre como servicio en primer plano tipo `camera` con notificación persistente, `PARTIAL_WAKE_LOCK` y `WifiLock`.
- **Grabación local independiente y carpeta configurable**: por defecto guarda archivos `CamX_YYYYMMDD_HHmmss.mp4` en `Android/data/com.camx.app/files/Movies/CamX`, y podés **cambiar la carpeta** (vía selector nativo de Android) y **abrir/ver/compartir** los videos directo desde la app. Soporta **Iniciar**, **Pausar**, **Reanudar** y **Detener**.
- **Fotos silenciosas en máxima calidad**: botón **Tomar foto** en la app, el widget, la PC y el reloj. Usa CameraX `ImageCapture` con modo de máxima calidad (`CAPTURE_MODE_MAXIMIZE_QUALITY`), JPG al 100 % (`setJpegQuality(100)`), resolución máxima disponible y flash apagado. No reproduce sonido de obturador ni vibra. Se guardan como `CamX_YYYYMMDD_HHmmss.jpg` en la misma carpeta configurable que los MP4, listas para abrir y ampliar.
- **Sin atajos de botones de volumen**: CamX ya no usa botones físicos de volumen ni `MediaSession`; no requiere permisos de Accesibilidad ni `VIBRATE`. El control remoto es por app, widget, página web o reloj.
- **Sin grabación automática al transmitir**: iniciar la transmisión o conectar la PC/reloj nunca comienza a grabar solo; requiere acción explícita (salvo el botón **Grabar** del widget o **Tomar foto** del widget, cuyo fin es capturar directamente).
- **Zoom configurable en vivo**: control deslizante, botones `−`/`+` y accesos rápidos (`0.5×`, `1×`, `2×`, `3×`, etc., según lo que soporte la cámara) en Android, en Windows y en el reloj, sincronizados en tiempo real y aplicados tanto al video en vivo como al MP4.
- **Widget de inicio (1 toque)**: widget `CamX` para la pantalla de inicio con **Grabar** (enciende la cámara y comienza a grabar en un solo toque si está inactiva), **Pausar/Reanudar**, **Detener**, **Apagar**, **Foto** y una fila de **zoom** (`−` / etiqueta `Zoom X.X×` / `+`) para elegir el zoom con la cámara activa; ese zoom se aplica a la grabación y a las fotos.
- **Visor local de cámara en la app (opcional, desactivado por defecto)**: interruptor **Visor de cámara** en Android para ver dentro de la app lo que captura la cámara, con el mismo zoom y encuadre que la grabación y las fotos. Se guarda la preferencia, solo se muestra con la app abierta en primer plano (al salir o apagar la pantalla se libera) y si hay una grabación en curso el visor se activa o desactiva al terminar para no interrumpirla. La cámara sigue funcionando en segundo plano con el visor apagado.
- **Visor para Wear OS (enlace directo con el teléfono)**: app `CamX` para reloj (`android/wear`) que muestra el video en vivo a pantalla completa y permite **Grabar/Pausar/Seguir/Detener**, **Tomar foto** y ajustar el **zoom**. No usa la PC ni necesita IP, puerto ni token: señaliza con el teléfono por Wear Data Layer (`/camx/wear/link`, capacidad `camx_phone`) y recibe video y control directo por WebRTC. No tiene pantalla de Ajustes: al abrir la app conecta sola y, si se corta, reintenta con espera creciente; el botón **Reconectar** fuerza una sesión nueva. La PC y el reloj pueden ver el video al mismo tiempo.
- **Conexión en red local y entre redes distintas**:
  - En red local: IP + puerto + token (o escaneo directo de **QR** desde la app).
  - En redes distintas (ej. celular en Wi-Fi/4G y PC en la red del trabajo): soporte de **URL HTTPS/WSS** (túnel `cloudflared` integrado opcional o URL manual de `ngrok`/túnel propio), **QR remoto**, y **servidores STUN/TURN** configurados en Windows y distribuidos automáticamente a Android al conectar.
- **Diagnóstico de conexión**: tarjeta en Android (con **Copiar** reporte) y tarjeta en la página de Windows con **Probar red** y **Copiar diagnóstico**. Muestra intentos y último fallo (token, DNS, TLS, timeout, firewall…), si el WebSocket está abierto, candidatos ICE locales/remotos (`host`, `srflx`, `relay`), par ICE seleccionado, errores ICE, estado del DataChannel, eventos del servidor y sugerencias para redes de trabajo.

## Estructura del proyecto

- `android/` — Proyecto Android con dos módulos: `:app` (teléfono) y `:wear` (reloj Wear OS).
  - `android/app/src/main/java/com/camx/app/capture/` — Pipeline CameraX (`CameraPipeline.kt`, con `ImageCapture` para fotos, `Preview` dinámico para el visor local y entrega de frames a varios visores por clave, `"pc"` y `"wear"`), puente UI↔pipeline del visor (`LocalPreviewBridge.kt`) y almacenamiento predeterminado / SAF para MP4 y JPG (`RecordingStorage.kt`).
  - `android/app/src/main/java/com/camx/app/service/` — Servicio en primer plano (`StreamingService.kt`), incluida la acción de notificación **Tomar foto**, la captura rápida desde el widget y la integración de los managers de PC y reloj.
  - `android/app/src/main/java/com/camx/app/widget/CamXWidgetProvider.kt` — Widget de inicio de 1 toque con Grabar, Pausar/Reanudar, Detener, Apagar, Foto y control de zoom (`−`/`+`); presets y pasos de zoom compartidos con la UI en `ZoomLevels.kt` (testeado en `ZoomLevelsTest.kt`).
  - `android/app/src/main/java/com/camx/app/stream/` — Cliente WebSocket `ws/wss` para la PC (`SignalingClient.kt`, con motivos de fallo clasificados), motor WebRTC con STUN/TURN (`WebRtcEngine.kt`, con estados/candidatos/errores ICE), coordinador y comandos remotos de PC (`PcStreamingManager.kt`), protocolo de control compartido (`ControlProtocol.kt`) y enlace directo con el reloj (`WearLinkManager.kt` + `WearLinkService.kt`, señalización por Wear Data Layer `/camx/wear/link` y WebRTC propio con STUN por defecto).
  - `android/app/src/main/AndroidManifest.xml` y `src/main/res/values/wear.xml` — Registro de `WearLinkService` para `MESSAGE_RECEIVED` en `/camx/wear` y capacidad `camx_phone` que el reloj usa para encontrar al teléfono.
  - `android/app/src/main/java/com/camx/app/ConnectionDiagnostics.kt` — Modelo de diagnóstico, formateo del reporte, sugerencias y clasificación de fallos (testeado en `app/src/test/.../ConnectionDiagnosticsTest.kt`).
  - `android/app/src/main/java/com/camx/app/ui/` — UI principal (`CamXScreen.kt`, con tarjetas de visor local, grabación, fotos, zoom, widget, reloj y diagnóstico de conexión), escáner QR offline (`QrScannerDialog.kt`) y carpeta de fotos/videos (`VideosFolderDialog.kt`).
- `android/wear/` — App visor Wear OS (namespace `com.camx.wear`, `applicationId` `com.camx.app` para Data Layer, Jetpack Compose Material 3 + WebRTC).
  - `WearViewerClient.kt` — Cliente del reloj: handshake directo con el teléfono por Data Layer (`viewer.hello`, `answer`, `candidate`, `viewer.close`), WebRTC de solo recepción de video, renderer y DataChannel `control` (envía comandos, recibe `recording.state`), con timeouts, watchdog de negociación, reintentos con espera creciente, `phone.idle` → espera y `replaced` → sesión reemplazada.
  - `WearLinkTransport.kt` — Transporte Wear Data Layer del reloj (`MessageClient` en `/camx/wear/link`, búsqueda del nodo del teléfono por capacidad `camx_phone` y en paralelo por nodos conectados, sondeo periódico, escucha de cambios de capacidad y diagnóstico de GMS/nodo/errores de envío que se muestra en pantalla).
  - `WearProtocol.kt` — Modelo de estado/control del reloj, parseo de `recording.state`, contador y formatos.
  - `WearApp.kt` — Expone el `WearViewerClient` único de la app.
  - `MainActivity.kt` — Pantalla del visor (video a pantalla completa, estado, controles por toque, zoom, aviso de foto y errores) con conexión automática al abrir y botón **Reconectar**; sin pantalla de Ajustes.
  - `android/wear/src/test/...` — Tests unitarios de protocolo y parseo de servidores ICE del reloj.
- `pc/` — Servidor y cliente web para Windows (Node.js ESM + `ws` + `qrcode`).
  - `pc/src/server.js` — Servidor HTTP, `/api/session`, `/api/config`, `/api/qr.svg`, `/api/tunnel/*`, `/api/diagnostics`, `/api/diagnostics/check` y señalización WebSocket `/ws`.
  - `pc/src/tunnel.js` — Integración opcional con túnel rápido de `cloudflared`.
  - `pc/public/` — Visor WebRTC, control de grabación, zoom, foto remota, QR, panel de red remota y tarjeta de diagnóstico de conexión (`index.html`, `app.js`, `styles.css`).
  - `pc/test/signaling.test.js` — Pruebas automatizadas del servidor HTTP/WebSocket/QR/config/diagnóstico.

## Requisitos

- **Android**: Android 10+ (`minSdk 29`), JDK 17 y Android SDK (`compileSdk`/`targetSdk` `36`).
- **Reloj Wear OS**: Wear OS 3+ (Android 11, `minSdk 30`) emparejado con el teléfono por el asistente Wear OS/Galaxy Wearable, con **Google Play Services activo y actualizado en ambos dispositivos** (Wear Data Layer lo requiere), con la app CamX instalada en ambos y conectividad IP en el reloj (Wi-Fi o LTE) para el video WebRTC directo. Wear Data Layer exige que la app del reloj tenga **el mismo package name y la misma firma** que la del teléfono; por eso el módulo `:wear` usa `applicationId = "com.camx.app"` (su `namespace` sigue siendo `com.camx.wear`) y ambos APK debug se firman con la misma clave de depuración. Un reloj o teléfono sin Google Play Services (por ejemplo, algunas variantes chinas) no puede usar Wear Data Layer.
- **PC Windows**: Node.js 20+ (probado con Node.js 22) y navegador moderno (Chrome o Edge).
- **Opcional (redes distintas con túnel automático)**: `cloudflared` (`winget install Cloudflare.cloudflared`).

## 1. Compilar e instalar Android (teléfono y reloj)

Desde PowerShell en la raíz del proyecto (ajustá `JAVA_HOME` y `ANDROID_HOME` según tu equipo):

```powershell
$env:JAVA_HOME = 'C:\Program Files\Zulu\zulu-17'
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
cd android
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug :wear:testDebugUnitTest :wear:assembleDebug
```

> `android/gradle.properties` fija `org.gradle.java.home=C:/Program Files/Zulu/zulu-17` para que Gradle use JDK 17 aunque `JAVA_HOME` no esté definido o el `java` del PATH sea Java 8. Si tu JDK 17 está en otra ruta, ajustá esa línea (o definí `JAVA_HOME` antes de ejecutar `gradlew.bat`).

Los APK quedan en:
- Teléfono: `android/app/build/outputs/apk/debug/app-debug.apk`
- Reloj: `android/wear/build/outputs/apk/debug/wear-debug.apk`

Para instalarlos por ADB, **indicando siempre el serial de cada dispositivo** (`adb devices` muestra los seriales). Es importante porque ahora el APK del teléfono y el del reloj comparten el package `com.camx.app`: si instalás el archivo equivocado en un dispositivo, reemplaza la app buena por la del otro rol.

```powershell
adb -s <serial-del-telefono> install -r android\app\build\outputs\apk\debug\app-debug.apk
adb -s <serial-del-reloj> install -r android\wear\build\outputs\apk\debug\wear-debug.apk
```

> **Reloj — cambio de package name**: versiones anteriores del reloj se instalaban como `com.camx.wear`. Como Wear Data Layer solo comunica apps con el mismo package name y firma, ahora el APK del reloj es `com.camx.app` igual que el del teléfono. Si ya tenías instalada la versión vieja en el reloj, desinstalala antes de instalar la nueva:
>
> ```powershell
> adb -s <serial-del-reloj> uninstall com.camx.wear
> adb -s <serial-del-reloj> install -r android\wear\build\outputs\apk\debug\wear-debug.apk
> ```
>
> Ambos APK deben estar firmados con la misma clave (los builds `debug` de este proyecto usan la misma clave de depuración). Si generás un release, firmá teléfono y reloj con el mismo keystore.
>
> **Verificar que quedaron instaladas las versiones nuevas (0.2.3) en el dispositivo correcto**: el teléfono debe tener la app con cámara/transmisión y el reloj la app visor. En ambos debe figurar `versionName=0.2.3` y `versionCode=5`:
>
> ```powershell
> adb -s <serial-del-telefono> shell dumpsys package com.camx.app | Select-String "versionName|versionCode"
> adb -s <serial-del-reloj> shell dumpsys package com.camx.app | Select-String "versionName|versionCode"
> ```
>
> Si el teléfono mostrara la pantalla de visor del reloj (o el reloj no muestra la pantalla de conexión con diagnóstico), se instaló el APK equivocado: reinstalá el APK que corresponde a cada serial.

> Si el reloj no aparece por USB, activá **Depuración ADB** en el reloj y conectalo por ADB inalámbrico (`adb connect IP-del-reloj:PUERTO`) o usá `adb forward` según tu configuración.

## 2. Iniciar el receptor en Windows

```powershell
cd pc
npm install
npm start
```

Para arrancarlo directamente con un túnel HTTPS de `cloudflared`:

```powershell
cd pc
npm run start:tunnel
```

Luego abrí `http://localhost:8080` en Chrome o Edge.

Variables de entorno opcionales:
- `CAMX_PORT` (por defecto `8080`)
- `CAMX_HOST` (por defecto `0.0.0.0`)
- `CAMX_TOKEN` (sobrescribe `pc/data/token.txt`)
- `CAMX_PUBLIC_URL` (URL HTTPS pública manual, ej. de `cloudflared` o `ngrok`)
- `CAMX_TUNNEL=1` (inicia `cloudflared` automáticamente al arrancar)
- `CAMX_USE_STUN=1`, `CAMX_TURN_URL`, `CAMX_TURN_USERNAME`, `CAMX_TURN_CREDENTIAL`, o `CAMX_ICE_SERVERS` (JSON)

> **Firewall de Windows**: en red local, la primera vez que se inicie Node.js permití conexiones entrantes en redes privadas para el puerto `8080`. Con túnel HTTPS (`cloudflared`) no hace falta abrir puertos entrantes.

### Ejecutar tests del servidor PC

```powershell
cd pc
npm test
```

## 3. Uso

### Solo en Android (sin PC)
1. Abrí **CamX** y concedé los permisos de **Cámara** y **Notificaciones**.
2. Tocá **Iniciar transmisión** (enciende la cámara sin empezar a grabar) y usá **Iniciar grabación**, **Pausar**, **Reanudar**, **Detener** y el control de **Zoom**.
3. **Fotos silenciosas**: con la cámara activa, tocá **Tomar foto** en la tarjeta *Fotos silenciosas* (o en la notificación persistente). La foto se guarda como JPG en máxima calidad y sin sonido; la tarjeta muestra el nombre y la ruta del último archivo.
4. **Visor local (opcional)**: en la tarjeta *Visor de cámara* activá el interruptor (viene desactivado por defecto y la preferencia queda guardada). Con **Iniciar transmisión** activo verás la vista previa en la app con la etiqueta `En vivo · Zoom X.X×`; comparte zoom y encuadre con la grabación y las fotos. Si activás o desactivás el visor mientras grabás, el cambio se aplica al detener la grabación para no interrumpirla. Al salir de la app o apagar la pantalla el visor se libera solo: la captura en segundo plano continúa.
5. **Widget de 1 toque**: mantené pulsada la pantalla de inicio → **Widgets** → **CamX**.
   - **Grabar** enciende la cámara y empieza a grabar de inmediato; si la cámara ya está activa, comienza la grabación.
   - **Pausar/Reanudar** y **Detener** controlan la grabación en curso.
   - **Foto** enciende la cámara si hace falta y toma una foto en un solo toque (muestra `…` mientras captura).
   - **Apagar** detiene la cámara; **Abrir** lleva a la app.
   - **Zoom** (fila inferior): con la cámara activa muestra `−`, el valor actual (`Zoom X.X×`) y `+`. Cada toque avanza o retrocede por los mismos presets de la app (`1×`, `2×`, `3×`, `5×`, `8×`, máximo de la cámara, etc., según el rango soportado); los extremos se atenúan al llegar al mínimo/máximo. El zoom se aplica en vivo al MP4 en curso y a las fotos siguientes, igual que el zoom de la app. Si la cámara no está iniciada la fila indica `Zoom al iniciar cámara`; con la cámara activa pero sin zoom ajustable indica `Zoom no disponible`. Tocá la etiqueta para abrir CamX.
6. **Fotos y videos**: dentro de *Grabación local* tocá **Abrir carpeta** para ver, reproducir/ampliar, compartir o abrir en el gestor ambos tipos de archivo, y **Cambiar carpeta** para elegir cualquier carpeta del teléfono (por ejemplo `Movies/CamX` o `DCIM/CamX`).
7. Para sesiones largas con pantalla apagada, configurá CamX como **Sin restricciones** en **Ajustes → Aplicaciones → CamX → Batería**.

### Con PC Windows (misma red local)
1. Ejecutá `npm start` dentro de `pc/` y abrí `http://localhost:8080`.
2. En CamX Android tocá **Escanear QR** (en la tarjeta *Conexión con la PC*) y apuntá al QR de la página web, o cargá manualmente IP, puerto y token.
3. Tocá **Iniciar transmisión**. Desde Windows podrás ver el video en directo, ajustar el **Zoom**, controlar la grabación local (**Iniciar**, **Pausar**, **Reanudar**, **Detener**) y tocar **Tomar foto**. La última foto guardada y los errores aparecen en la página.

### Con reloj Wear OS (enlace directo, sin PC)
1. Instalá `wear-debug.apk` en el reloj (ver paso 1). El reloj debe estar emparejado con el teléfono por la app Wear OS y ambos deben tener CamX instalada.
2. En el teléfono, abrí **CamX** y tocá **Iniciar transmisión** (o encendé la cámara desde el widget). El reloj no usa la PC: no hace falta configurar IP, puerto ni token en ningún lado, ni que la PC esté encendida.
3. Abrí **CamX** en el reloj. La app conecta automáticamente con el teléfono y muestra el video a pantalla completa. Un toque en la pantalla muestra u oculta los controles superpuestos:
   - **Grabar**, **Pausar**, **Seguir** y **Detener** (según el estado de la grabación).
   - **Tomar foto** (muestra el avance y avisa cuando se guarda).
   - **Zoom −/+** sincronizado con el teléfono, la PC y el MP4.
4. **Teléfono sin cámara activa**: si la cámara del teléfono no está encendida, el reloj muestra *“El teléfono no tiene la cámara activa. Abrí CamX en el teléfono.”* (fase *Esperando al teléfono*) y reintenta automáticamente con espera creciente; al activar la cámara en el teléfono, el video aparece solo.
5. **Cortes y reintentos**: si la conexión se corta, el reloj reintenta automáticamente con espera creciente; **Reconectar** solicita una sesión de video nueva (UUID nuevo) de inmediato.
6. **PC y reloj a la vez**: el teléfono atiende ambos visores con motores WebRTC independientes y reparte el mismo frame de cámara. Entre relojes hay **un solo reloj activo a la vez**: si otro reloj toma el enlace, el anterior recibe `replaced`, pasa a **Sesión reemplazada** y ofrece **Reconectar** (no reintenta solo hasta que lo toques).
7. **Si el reloj se queda en “Conectando…”**: mientras no hay video, la pantalla del reloj muestra un **diagnóstico del enlace** con cuatro líneas (GMS, Teléfono, Saludo, Recibido) y, si hay error, una línea adicional. Tocá **Reconectar** para forzar un intento nuevo y mirá qué línea falla:
   - `GMS: OK` — Google Play Services está disponible. Si dice `GMS: no instalado`, `GMS: desactivado`, `GMS: actualizar` o `GMS: inválido`, Wear Data Layer no puede funcionar en el reloj: hay que activar/actualizar Google Play Services en el reloj (si el modelo no tiene GMS, no es compatible con este enlace).
   - `Teléfono: nodo …xxxx (cap.)` — el reloj encontró al teléfono por Wear Data Layer (`cap.` = capacidad `camx_phone`, `conect.` = nodos conectados, `rem.` = remitente de un mensaje). Si dice `Teléfono: sin nodo (0)` o `Teléfono: Data Layer no disponible`, el reloj no ve al teléfono: verificá que ambos estén emparejados por el asistente Wear OS/Galaxy Wearable (Bluetooth encendido y cerca), que Google Play Services esté activo en el teléfono y el reloj, que ambos tengan instalada la app `com.camx.app` con la misma firma y que no quede la app vieja `com.camx.wear` en el reloj. Reabrí la app del reloj después de emparejar o de instalar.
   - `Saludo: enviado` / `Saludo: respondido` / `Saludo: falló` — indica si el reloj pudo encolar el `viewer.hello` y si el teléfono contestó. Si queda en `Saludo: enviado` y `Recibido: —`, el mensaje salió del reloj pero el teléfono no respondió: revisá en el teléfono que CamX esté con **Iniciar transmisión** activo (cámara encendida) y mirá el logcat del teléfono. Si dice `Saludo: falló` con `ApiException …`, abajo aparece el código de error de Data Layer.
   - `Recibido: config offer …` — el teléfono ya respondió por Data Layer; si no pasa a video, el problema es la negociación WebRTC (el reloj necesita Wi-Fi o LTE con red IP y el teléfono no debe bloquear el P2P; el teléfono solo usa STUN para el reloj). Si aparece un error como `No se pudo aplicar la respuesta SDP del visor: SessionDescription is NULL.`, el SDP recibido no era parseable; desde 0.2.1 el teléfono no recorta el SDP y muestra en el error que la respuesta era inválida/vacía con su tamaño, sin confundir el JSON `null` con el texto `null`.
   
   Logs útiles:
   ```powershell
   adb -s <serial-del-telefono> logcat -s CamXWearLink CamXWearLinkSvc
   adb -s <serial-del-reloj> logcat -s CamXWearTransport CamXWearViewer
   ```
   En el teléfono debería verse `CamXWearLinkSvc: Mensaje Wear recibido de …` y luego `CamXWearLink: Mensaje del reloj: viewer.hello …`, `Sesión de reloj … desde nodo …`, `Enviado config al reloj`, `Enviado offer al reloj` y, cuando el reloj contesta, `Respuesta SDP del reloj recibida (len=…, líneas=…)`. Si no aparece `Mensaje Wear recibido`, el problema es de Data Layer (GMS, emparejamiento, package/firma); si aparece `Sesión de reloj …` pero el reloj no muestra `Recibido: config/offer`, revisá los `No se pudo enviar … al reloj` en el logcat del teléfono. Si aparece `Respuesta SDP inválida del reloj`, el mensaje `answer` llegó vacío o sin cabecera `v=0`/sección `m=`.

### Con PC Windows en redes distintas (ej. celular en Wi-Fi/4G y PC en red del trabajo)
1. En `http://localhost:8080` (en la PC Windows), abrí la sección **Conexión en redes distintas (Túnel + STUN/TURN)**.
2. Tocá **Iniciar túnel (cloudflared)** (o pegá una URL `https://...` de tu propio túnel, como `ngrok`, y tocá **Guardar red**).
   - Al activar un túnel HTTPS, CamX habilita STUN automáticamente para atravesar NAT.
   - Si el firewall corporativo bloquea tráfico UDP saliente P2P, completá también los campos opcionales de **Servidor TURN** (URL `turn:`/`turns:`, usuario y credencial) y guardá. Android los recibe automáticamente al conectarse.
3. En la tarjeta **Conectar Android** de Windows seleccioná **Remoto** (se selecciona solo al activar el túnel) y escaneá ese **QR** desde la app Android.
4. El reloj no usa el túnel ni la PC: su enlace con el teléfono es siempre directo (Wear Data Layer + WebRTC con STUN por defecto). Para que el video reloj ↔ teléfono funcione, el reloj necesita conectividad IP (Wi-Fi o LTE); con solo Bluetooth puede no haber red IP.
5. Por seguridad, las solicitudes que llegan a través de un túnel/proxy externo no pueden modificar `/api/config` ni `/api/tunnel/*` y tampoco reciben el token en `/api/session` sin autenticación.

### Diagnóstico de conexión (especialmente en redes de trabajo)

Si el teléfono no conecta con la PC (por ejemplo, en el Wi-Fi corporativo del trabajo), revisá ambas tarjetas:

1. **En la página de Windows** (`http://localhost:8080`), sección **Diagnóstico de conexión**:
   - Muestra si el servidor está escuchando, las IP locales detectadas, la URL del túnel, los servidores ICE anunciados y si **Android** y el **Visor** están conectados (con origen y hora).
   - Muestra también el estado WebRTC **del navegador de la PC**: estados de conexión/ICE/recolección, candidatos ICE locales y remotos con su tipo (`host`/`srflx`/`prflx`/`relay`) y dirección, el par ICE seleccionado, los errores ICE (`onicecandidateerror`, p. ej. STUN/TURN inalcanzable) y un resumen de la sesión anterior si hubo un reinicio.
   - **Probar red** ejecuta pruebas desde la PC: HTTP local, cada IP de red local, la URL pública del túnel (si existe), la configuración STUN/TURN y una **prueba ICE real del navegador** que informa si se obtuvieron candidatos `host`, `srflx` y `relay` (y si TURN respondió o dio error). Un fallo en la URL pública sugiere túnel vencido/cambiado o proxy corporativo; un fallo de `srflx`/`relay` indica UDP/STUN/TURN bloqueado o mal configurado.
   - **Eventos recientes** registra conexiones, desconexiones, reemplazos, reinicios de sesión y rechazos de WebSocket (token inválido, rol inválido, ruta incorrecta).
   - **Copiar diagnóstico** genera un reporte de texto para compartir. Nunca incluye el token ni la credencial TURN.
2. **En Android**, tarjeta **Diagnóstico de conexión**:
   - Muestra el endpoint sin token, la fase de señalización, intentos, último fallo clasificado (HTTP 401/404, DNS, TLS/certificado, timeout, conexión rechazada, red inalcanzable), próximo reintento y el estado WebRTC: candidatos ICE locales/remotos (`host`/`srflx`/`relay`), estados ICE, par seleccionado, errores ICE y DataChannel.
   - **Qué revisar** sugiere la causa probable y **Copiar** comparte el reporte completo.
3. **Qué suele indicar cada síntoma en una red de trabajo**:
   - *Token rechazado (HTTP 401)*: el token de la PC cambió o se pegó mal; reescaneá el QR actual.
   - *Tiempo de espera / No se pudo alcanzar / conexión rechazada*: el teléfono no llega a la PC; el Wi-Fi corporativo suele aislar dispositivos entre sí o el Firewall de Windows bloquea Node.js. Verificá que ambos estén en la misma red, permití Node.js en el Firewall, o usá el **túnel HTTPS + QR remoto**.
   - *Fallo de TLS/certificado o proxy corporativo*: la red intercepta HTTPS; probá con datos móviles u otro túnel.
   - *La señalización conecta pero ICE falla, no hay candidatos `srflx`/`relay` o solo aparecen candidatos `host`*: el video P2P no atraviesa la red; activá **STUN** y, si el firewall bloquea UDP, configurá **TURN** en la PC y guardá la configuración para que Android la reciba.
   - *La PC conectada al hotspot del teléfono tampoco muestra video*: la señalización puede funcionar, pero Android WebRTC normalmente no anuncia un candidato `host` en la interfaz del hotspot (`192.168.43.1`), así que la PC no tiene una ruta ICE directa al teléfono. En el diagnóstico de la PC se ve como ICE `failed` sin candidatos `relay` (y en Android, candidatos locales solo en la interfaz de datos móviles/srflx). La solución es cargar un **TURN** (`turn:`/`turns:`) en la PC y guardar: Android lo recibe al conectar y el video pasa por el relay.
   - *Tormenta de ofertas/reset cada ~15 s*: desde esta versión el servidor deduplica los pedidos de reinicio casi simultáneos de Android y de la página PC (ventana de 2,5 s), para que ambos extremos no queden con ofertas/respuestas SDP cruzadas.
   - *Android conectado pero sin visor*: abrí la página de Windows o el visor del reloj para iniciar el video; la PC y el reloj pueden ver a la vez (solo un reloj activo a la vez).
   - *Sin conexión desde el túnel*: en la PC mirá los eventos del servidor; si alguien intentó con una URL incorrecta o un token viejo, quedará registrado. También podés probar rápido compartiendo Internet desde el teléfono a la PC.

> **Seguridad del diagnóstico**: `/api/diagnostics` solo entrega datos completos a pedidos locales directos o con el token (`?token=...`) si llegan a través de un proxy/túnel; `/api/diagnostics/check` solo puede ejecutarse desde `localhost`. El detalle de clientes incluye origen, si vino por proxy y `User-Agent`, pero no expone tokens ni credenciales TURN.

### Notas para pruebas en emulador Android
- En la app dentro del emulador, usá la IP **`10.0.2.2`** para alcanzar el servidor Node de Windows.
- Como el emulador corre detrás de NAT (`10.0.2.15/16`), en red local sin STUN el navegador de Windows necesita `--disable-features=WebRtcHideLocalIpsWithMdns` para exponer su IP LAN al emulador. En un teléfono físico y PC en la misma red no hace falta ningún flag adicional.

## Dónde se guardan las fotos y grabaciones

```text
Android/data/com.camx.app/files/Movies/CamX/
  CamX_20261223_101500.mp4   (video)
  CamX_20261223_101505.jpg   (foto silenciosa)
```

Ambos tipos comparten la carpeta configurable (interna de la app o la que elijas con el selector SAF). Para copiar los archivos a Windows por ADB:

```powershell
adb pull /sdcard/Android/data/com.camx.app/files/Movies/CamX/ .
```

## Protocolo de control (resumen)

- **Enlace teléfono ↔ PC**: el teléfono publica la oferta WebRTC; la PC se conecta al WebSocket `/ws` con `role=viewer`, recibe `config`, `publisher-ready` y `signal` (oferta SDP y candidatos ICE) y responde con `answer`. El servidor mantiene un único `viewer` de PC activo: al entrar otro envía `replaced` y cierra con código `4001`.
- **Enlace directo teléfono ↔ reloj (sin PC ni WebSocket)**: señalización por Wear Data Layer en `/camx/wear/link`:
  - Reloj → teléfono: `viewer.hello {session}`, `answer {session, sdp}`, `candidate {session, candidate, sdpMLineIndex, sdpMid?}`, `viewer.close {session}`.
  - Teléfono → reloj: `config {session, iceServers}`, `offer {session, sdp}`, `candidate {...}`, `replaced {session}`, `phone.idle {session}`, `error {session, message}`.
  - El teléfono declara la capacidad `camx_phone` (y `WearLinkService` recibe `MESSAGE_RECEIVED` en `/camx/wear`); el reloj busca el nodo del teléfono por esa capacidad con respaldo en los nodos conectados. Cada intento del reloj usa una sesión UUID nueva; si el teléfono no tiene la cámara activa (o el servicio no encuentra manager), responde `phone.idle`. Si entra otro reloj, el teléfono envía `replaced` al anterior. El teléfono usa STUN de Google y Cloudflare por defecto (sin TURN para el reloj).
- **DataChannel `control`** (JSON, compartido por PC y reloj):
  - Teléfono → visor: `recording.state` con `cameraActive`, `state` (`idle`, `starting`, `recording`, `paused`, `stopping`, `error`), `durationMs`, `file`, `error`, `zoom {ratio,min,max}` y `photo {inProgress,file,error}`. El visor puede pedir el estado con `state.request`.
  - Visor → teléfono: `record.start`, `record.pause`, `record.resume`, `record.stop`, `camera.photo` y `camera.zoom {ratio}`. Los rechazos vuelven como `command.error`.

## Limitaciones conocidas

- **Solo video (sin audio)**: no captura ni graba micrófono. Las fotos son silenciosas: CamX no emite sonido, vibración ni flash; si el fabricante fuerza por sistema un sonido de obturador, podría no ser silenciable por la app.
- **Disponibilidad de fotos durante el video**: CameraX `ImageCapture` va acoplado a la sesión de cámara. Si el dispositivo no permite mantener video y captura de imagen juntos, la app muestra *"Esta cámara no permite fotos mientras el video está activo."* (o el error equivalente) en lugar de fallar en silencio.
- **Calidad de foto según hardware**: se solicita JPG 100, máxima calidad y resolución máxima; la resolución final y el detalle dependen del sensor y los límites de cada teléfono.
- **Visor local según hardware y primer plano**: el visor local usa CameraX `Preview` con `PreviewView` en modo compatible; está desactivado por defecto y solo se muestra con la app abierta en primer plano (no funciona en segundo plano ni con la pantalla apagada, donde la captura/grabación continúa normalmente). Algunas cámaras no admiten `Preview` junto con video, análisis y foto simultáneos: en ese caso la app prioriza fotos y grabación y muestra un aviso en la tarjeta del visor. Los cambios del visor durante una grabación se aplican al finalizarla.
- **PC y reloj a la vez; un solo reloj**: la PC y el reloj pueden ver el video simultáneamente (sesiones WebRTC independientes en el teléfono). En la PC sigue habiendo una única pestaña visor (la segunda reemplaza a la primera, `replaced`/cierre `4001`). Entre relojes solo hay **un reloj activo**: si entra otro, el anterior pasa a **Sesión reemplazada** y hay que tocar **Reconectar**.
- **Enlace directo con Wear OS**: depende de Google Play Services activo en ambos dispositivos, del emparejamiento Wear OS/Galaxy Wearable y de Wear Data Layer; un reloj o teléfono sin Google Play Services no puede usar este enlace. La señalización viaja por `MessageClient`, pero el video WebRTC directo necesita conectividad IP en el reloj (Wi-Fi o LTE); con solo Bluetooth probablemente no haya red IP y el video no conecte. El teléfono solo usa STUN por defecto para el reloj (no TURN), así que NAT restrictivos o redes que bloquean UDP pueden impedir el P2P. Si el teléfono no tiene la cámara activa, el reloj queda en *Esperando al teléfono* y reintenta. El diagnóstico de conexión de la app y de la página web corresponde al enlace teléfono ↔ PC; el reloj muestra su propio estado (conectando, esperando teléfono, negociando, reemplazada, error) y, mientras no hay video, un diagnóstico en pantalla de GMS, nodo del teléfono, saludo enviado y mensajes recibidos.
- **Notificación persistente visible**: obligatoria por Android para mantener la cámara activa en primer plano con la pantalla apagada.
- **Optimización de batería**: se configura manualmente desde los ajustes del sistema.
