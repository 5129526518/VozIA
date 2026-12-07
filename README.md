# Traductor de pantalla (versión de prueba 0.1)

App de Android para uso personal. Traduce al español lo que hay en pantalla y lo que escuchas.

## Qué hace
- Botón flotante con dos funciones:
  - **文A**: congela la pantalla, lee el texto, detecta el idioma y lo reemplaza por su traducción al español. Toca la pantalla para cerrarla.
  - **Micrófono**: escucha y muestra subtítulos en español. Toca el nombre del idioma en el subtítulo para cambiarlo.
- El texto de pantalla se lee y se traduce dentro del teléfono (ML Kit). Solo se descargan los modelos de idioma, una vez.
- No tiene cuentas, anuncios ni servidores propios.

## Limitaciones conocidas
- Nunca se ha compilado ni probado. Es normal que falle la primera vez.
- La traducción del teléfono es buena, pero no es tan fina como una IA grande.
- La voz usa el reconocimiento de voz de Android/Google. Intenta usarlo sin conexión; si no hay modelo para el idioma, usa el de Google en línea.
- Al reiniciar el reconocimiento de voz, Android puede hacer un pequeño sonido.
- Si la app se cierra sola en segundo plano, desactiva el límite de batería (botón 4 de la app).
- Aún no lee en voz alta.

## Cómo conseguir el APK con GitHub (gratis)
1. Crea un repositorio nuevo en GitHub (privado está bien).
2. Sube todo el contenido de esta carpeta, incluida la carpeta oculta `.github`.
3. En el repositorio, abre la pestaña **Actions**. La compilación arranca sola. Si no, abre **Compilar APK** y toca **Run workflow**.
4. Cuando termine (unos 5 a 10 minutos), abre la ejecución y descarga **TraductorPantalla-apk** al final de la página. Dentro está `app-debug.apk`.
5. Si la compilación falla, copia el error que aparezca en rojo y envíaselo a Claude.

## Instalar
1. Abre `app-debug.apk` en el teléfono y permite instalar desde esa fuente si lo pide.
2. Abre la app y sigue los pasos 1 a 5 en orden.
3. Al activar, elige **Toda la pantalla** cuando Android pregunte.
