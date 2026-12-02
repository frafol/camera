# Correzione universale del cambio lente

- Il cambio lente tramite zoom passa ora esplicitamente l'ID del sensore di destinazione al bind CameraX/Camera2.
- L'ID della lente attiva viene aggiornato soltanto dopo l'apertura riuscita della nuova camera, prima di riapplicare lo zoom.
- La modifica è generica: non aggiunge profili o valori dedicati al Redmi Note 11 Pro 4G.

## Limite hardware

Il Redmi Note 11 Pro 4G (2201116TG) dichiara registrazione posteriore fino a 1080p a 30 fps. L'assenza del percorso 60 fps nel diagnostico è quindi coerente con le specifiche e non viene aggirata forzando una modalità non supportata.

## Verifica

Sono stati controllati i collegamenti del nuovo ID nel percorso di cambio lente e la sintassi della firma callback sospesa. Non è stato possibile eseguire una build Android completa nell'ambiente di preparazione perché non sono presenti Android SDK e Gradle launcher.
