# BT Interference Lab Web

PWA estática para diagnóstico Bluetooth BLE y simulación local de degradación. No transmite interferencia RF.

## Funciones
- Selección explícita de dispositivo BLE mediante Web Bluetooth (navegador compatible y HTTPS).
- Estado de conexión GATT.
- Simulador local de pérdida de paquetes y latencia.
- Registro de sesiones y exportación CSV.
- PWA básica con caché offline.

## Límites
Web Bluetooth no ofrece escaneo pasivo universal, RSSI en todos los navegadores, Bluetooth Classic ni captura de espectro/FHSS. Para canales RF y análisis FHSS se necesita receptor SDR compatible. No emite señales de interferencia.

## Render
Static Site. Build command: `echo static`; Publish directory: `public`.
