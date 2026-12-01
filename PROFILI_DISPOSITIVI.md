# Profili dispositivo

Ogni telefono ha un file JSON in `app/src/main/assets/device_profiles/`.
All'avvio l'app legge `Build.MANUFACTURER` / `Build.MODEL` / `Build.DEVICE` e sceglie il primo profilo che corrisponde.
Se nessun profilo corrisponde usa `_fallback.json` (universale).

Per supportare un nuovo telefono: copia `motorola_edge_60_pro.json`, rinominalo e cambia i campi.
Marca, modello e codename del telefono si leggono in Impostazioni > Avanzate > Diagnostica.

## Campi

- `match`: `manufacturers` (marca), `modelContains` (testo contenuto nel modello), `modelPrefixes` (inizio del modello), `devices` (Build.DEVICE/PRODUCT). Servono marca E almeno uno fra modello/prefisso/device.
- `engine.camera2PhysicalEngine60fps`: true = video 60 FPS con motore Camera2 + OpenGL e cambio lente continuo (serve un sensore logico con sensori fisici esposti). Altrimenti usa CameraX standard.
- `engine.zoomCalibration`: true = converte lo zoom reale dell'HAL nei fattori nominali 0.5x/1x/3x.
- `lenses.ultraWideFactor` / `telephotoFactor`: fattori ottici dei tasti lente. 0 = rilevati dall'hardware.
- `lenses.macroLens`: `ULTRAWIDE`, `WIDE` o `TELEPHOTO` per forzare la lente macro (se assente: scelta automatica).
- `tuning`: parametri del motore zoom/transizioni (vedi `TransitionTuning.kt`).
- `defaults`: valori predefiniti delle impostazioni alla prima installazione e dopo "Ripristina" (chiavi = nomi in `CameraSettings.kt`, enum per nome, es. `"edgeMode": "HIGH_QUALITY"`).
- `ui.disabledModes`: modalita da nascondere (`PHOTO`, `PORTRAIT`, `MACRO`, `VIDEO`).

Pulsanti e impostazioni compaiono solo se l'hardware li espone davvero (flash, camera frontale, 60 FPS, risoluzioni, modalita ISP, stabilizzazione, AWB, HEVC, ecc.).
