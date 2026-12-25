# OpenCode Local

**Programa en Android con un terminal y un agente de IA.** Abre una carpeta, elige el modelo y sigue los cambios en el chat.

## OpenCode Local 2.0 beta 3

En [Actions de firma permanente](https://github.com/taldoshawn/Opencode-local/actions/workflows/beta3.yml), abre una ejecución completada de `main` y descarga el artefacto terminado en **ARM64-Permanente**. Extrae el ZIP y elige **Android10plus** para Android 10 a 12 o **Android13plus** para Android 13 en adelante. Ignora el paquete intermedio sin firma.

Para actualizar, mantén la misma edición y el certificado permanente. La Beta 2 usa otros identificadores. Si instalaste la Beta 3 con una clave temporal, haz una copia de seguridad antes de cambiar de firma.

En **Shizuku y root**, autoriza solo el método que quieras usar. El ADB queda en las opciones avanzadas.

## Versión anterior · OpenCode Local 2.0 beta 2

### ¿Qué archivo descargar?

Revisa la versión en **Configuración → Acerca del teléfono → Versión de Android**. Elige un solo APK para tu teléfono ARM64.

| Versión de Android | Descarga sin inicio de sesión |
| --- | --- |
| **Android 10, 11 o 12** | [Descargar APK de compatibilidad](https://github.com/taldoshawn/Opencode-local/releases/download/v2.0.0-beta.2/OpenCode-Local-2.0-Beta-2-Android-10-11-12-ARM64.apk) |
| **Android 13 o superior** | [Descargar APK para Android 13+](https://github.com/taldoshawn/Opencode-local/releases/download/v2.0.0-beta.2/OpenCode-Local-2.0-Beta-2-Android-13-ou-superior-ARM64.apk) |
| Para guardar o compartir las dos ediciones | [Descargar el ZIP con los dos APKs e instrucciones](https://github.com/taldoshawn/Opencode-local/releases/download/v2.0.0-beta.2/OpenCode-Local-2.0-Beta-2-Ambas-as-versoes-ARM64.zip) |

En Android 13, prefiere el APK **13 o superior**. Si descargas el ZIP, extráelo antes de instalar. El nombre que se muestra en el dispositivo es **OpenCode Local** en las dos ediciones.

Los APKs tienen la misma firma de la compilación original de la beta 2. Quien ya instaló esta beta no necesita reinstalar. Las ediciones tienen datos separados. Conserva los chats y proyectos antes de eliminar una instalación antigua.

[Guía de la beta 2](docs/releases/2.0.0-beta.2.md) · [Recursos de la serie 2.0](docs/BETA-2.md) · [Comprobar SHA-256](https://github.com/taldoshawn/Opencode-local/releases/download/v2.0.0-beta.2/SHA256SUMS.txt)

- El aviso de root abre la página ADB y root. La app verifica el UID del acceso local al volver a la pantalla. Autorízalo solo si quieres permitir que el agente ejecute comandos de administrador.
- La búsqueda empieza activada. El navegador integrado puede usar DuckDuckGo sin clave de API.
- WARP pide aceptación para registrar un perfil en la primera configuración.

[Compilación y firma](https://github.com/taldoshawn/Opencode-local/actions/runs/51413269274) · [17 pruebas de integración y unidad](https://github.com/taldoshawn/Opencode-local/actions/runs/51413269313)

## Versión estable 1.4.0

| Android del teléfono | Descarga para ARM64 |
| --- | --- |
| **10, 11 o 12** | [**Descargar Android 10+** · Compatibilidad](https://github.com/taldoshawn/Opencode-local/releases/download/v1.4.0/OpenCode-1.4.0-Android10plus-ARM64.apk) |
| **13 o superior** | [**Descargar Android 13+** · Original](https://github.com/taldoshawn/Opencode-local/releases/download/v1.4.0/OpenCode-1.4.0-arm64.apk) |

Las dos ediciones son de la versión **1.4.0** (código interno 104), para sistemas ARM64. Revisa la versión en **Configuración → Acerca del teléfono → Versión de Android**.

**Actualización en esta versión** · La 1.4.0 usa una clave de firma nueva, generada exclusivamente para esta versión. Por eso ningún APK 1.4.0 actualiza sobre los APKs 1.3.0, incluido Android 13+. Exporta tus proyectos, desinstala la versión antigua e instala la 1.4.0. La desinstalación borra los datos privados de la app antigua.

[Todos los archivos y versiones](https://github.com/taldoshawn/Opencode-local/releases) · [Guía de compatibilidad](docs/ANDROID-10.md) · [Português](README.md) · [English](README.en.md)

## Instalación

1. Comprueba si el teléfono usa Android 10 o superior y sistema ARM64. Descarga el **.apk** de la fila que corresponda arriba.
2. Abre el APK desde el administrador de archivos. Si Android lo pide, autoriza la instalación desde esa app. Puedes revocar el permiso después.
3. Abre **Proyectos → Nuevo proyecto** y elige una carpeta de prueba. Configura el proveedor y el modelo. Empieza con **Plan** para planificar, **Build** para editar o **Jailbreak** para usar el agente integrado con las instrucciones adjuntas.
4. En la primera apertura, la app explica el acceso a todos los archivos y ofrece el botón para abrir la configuración de Android. En Android 11+, concédelo solo si quieres leer y editar archivos fuera de la carpeta privada. Android 10 usa la carpeta privada y la importación mediante el selector de documentos.

**Actualización** · La edición 13+ usa `ai.opencode.standalone.shared`. La edición 10+ usa `ai.opencode.standalone.compat10`. Aparecen por separado en el teléfono y no comparten datos automáticamente. Haz una copia de seguridad de los proyectos antes de cambiar de edición. Para actualizar sobre la instalación existente, la firma debe ser compatible.

**Privacidad** · La app permite acceder a rutas fuera de la carpeta de la conversación dentro de los permisos concedidos. Revisa los comandos y archivos antes de aprobar acciones. El motor funciona en el dispositivo, pero el proveedor puede recibir código y mensajes y cobrar por las consultas. El APK no incluye créditos de IA.

## Lo que puedes hacer

| Recurso | Cómo usarlo |
| --- | --- |
| Proyectos | Guarda instrucciones, memoria y rutinas por proyecto. |
| Editor | Recupera borradores de hasta seis pestañas por conversación. Usa Guardar para escribir en el archivo. |
| Búsqueda | Pon expresiones entre comillas dobles para buscar una frase. |
| Chat | Sigue la respuesta mientras el proveedor envía el texto. |
| Jailbreak | Agente integrado, junto a Build, Plan y Codex, que recibe automáticamente el prompt adjunto de esta versión. No necesitas un archivo manual en `.config/opencode`. |
| Acceso a archivos | Aviso al abrir con los riesgos y acceso directo a la Configuración de Android. En Android 10, importa mediante el selector de documentos. |
| Root y ADB | Aviso de root detectado con botón para abrir el administrador, además de **Configuración local → Motor y red → Abrir configuración del administrador de root**. Las rutas autorizadas de ADB y root ejecutan comandos sin el antiguo límite de diagnóstico. |
| Codex experimental | En **Configuración → Motor y red**, usa **Probar Codex en este dispositivo**. Si falla, continúa con Build. |

<details>
<summary>Ver la interfaz de las ediciones anteriores (Lab 0.9.8 y 0.9.7)</summary>

<img src="docs/media/chat-098.png" width="280" alt="Chat en la versión Lab 0.9.8"> <img src="docs/media/chat-097.png" width="280" alt="Chat en la versión Lab 0.9.7">

</details>

## Descargas y verificación

| Archivo de la [versión 1.4.0](https://github.com/taldoshawn/Opencode-local/releases/tag/v1.4.0) | Uso |
| --- | --- |
| [APK Android 10+](https://github.com/taldoshawn/Opencode-local/releases/download/v1.4.0/OpenCode-1.4.0-Android10plus-ARM64.apk) · [SHA-256](https://github.com/taldoshawn/Opencode-local/releases/download/v1.4.0/OpenCode-1.4.0-Android10plus-ARM64.apk.sha256) | Edición de compatibilidad, API 29 |
| [APK Android 13+](https://github.com/taldoshawn/Opencode-local/releases/download/v1.4.0/OpenCode-1.4.0-arm64.apk) · [SHA-256](https://github.com/taldoshawn/Opencode-local/releases/download/v1.4.0/OpenCode-1.4.0-arm64.apk.sha256) | Edición original, API 33 |
| [SHA256SUMS](https://github.com/taldoshawn/Opencode-local/releases/download/v1.4.0/SHA256SUMS) | Comprobar los dos APKs con `sha256sum -c SHA256SUMS` |
| [Certificado 1.4.0](https://github.com/taldoshawn/Opencode-local/releases/download/v1.4.0/OpenCode-1.4.0-certificado.txt) | SHA-256 y certificado público de la clave nueva |
| [Notas, guía y pendientes](https://github.com/taldoshawn/Opencode-local/releases/tag/v1.4.0) | Documentación adjunta a la versión |
| [Fuentes con runtime ARM64](https://github.com/taldoshawn/Opencode-local/releases/download/v1.3.0-pastas/OpenCode-1.3.0-Pastas-source.zip) | Paquete original 13+ con las ocho bibliotecas usadas en la compilación |

El ZIP automático de GitHub contiene el código de Git. Para reponer los componentes nativos en un clon, sigue la [guía de compilación](docs/BUILD.md).

## Documentación

- [Uso, configuración y pruebas](GUIA.md) · [Configuración local y root](docs/CONFIGURACOES_LOCAIS.md) · [Limitaciones conocidas](PENDENCIAS.md)
- [Historial](CHANGELOG.md) · [Próximos pasos](ROADMAP.md) · [Arquitectura](ARCHITECTURE.md)
- [Publicar](docs/RELEASING.md) · [Contribuir](CONTRIBUTING.md) · [Informar de un problema](https://github.com/taldoshawn/Opencode-local/issues/new/choose) · [Seguridad](SECURITY.md)

Proyecto independiente basado en [OpenCode](https://github.com/anomalyco/opencode). Consulta la [licencia MIT](LICENSE) y los [avisos de los componentes distribuidos](app/src/main/assets/licenses/STANDALONE-NOTICE.txt).
