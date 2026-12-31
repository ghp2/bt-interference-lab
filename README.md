# BT Interference Lab

Aplicación Android y PWA para diagnóstico de anuncios Bluetooth Low Energy (BLE).

## Funciones implementadas
- Escaneo BLE nativo en Android con dirección, nombre y RSSI recibidos.
- Gráfico de intensidad y lista de dispositivos de la sesión.
- Transmisión de anuncios BLE estándar no conectables, a potencia y frecuencia de anuncios moderadas. No bloquea ni interfiere intencionalmente con otros equipos.
- Historial local de sesiones y exportación CSV desde la interfaz web.
- Comprobación y descarga de actualizaciones Android desde GitHub Releases.

## Limitaciones
- Android no expone a esta aplicación el canal físico BLE usado por cada anuncio ni medición de ocupación espectral.
- La PWA en navegador no tiene el mismo acceso que la APK al escaneo BLE pasivo.
- No se implementa un ensayo entre dos dispositivos para medir pérdida de paquetes o latencia; esas métricas no deben considerarse disponibles.
- No es un inhibidor/jammer ni una herramienta de interferencia RF.

## Compilación Android
El workflow de GitHub Actions compila la APK firmada al cambiar el código Android, los archivos Gradle, gradle.properties o el propio workflow. También admite ejecución manual.
