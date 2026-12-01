# FujiManager

Applicazione Android nativa, minimalista e ad alta affidabilità per trasferire rapidamente foto **JPEG** (`Ridotto 3M` / `Full-Res`) e **RAW (`.RAF`)** da una **Fujifilm X-T5** (X-Processor 5) verso smartphone Android (12+), sostituendo Fujifilm XApp senza richiedere permessi di localizzazione.

## Scaricare e Aggiornare l'App
- **Download diretto APK:** visita la sezione [**Releases**](https://github.com/NewtonH725/Fuji-Manager/releases/latest) e scarica il file `FujiManager-v*.apk`.
- **Aggiornamenti automatici in-app:** all'avvio **FujiManager** controlla in background `https://api.github.com/repos/NewtonH725/Fuji-Manager/releases/latest` (fallendo silenziosamente se offline o connesso all'AP della fotocamera). Quando è disponibile una release più recente, mostra un banner nella schermata principale con note di rilascio e download diretto tramite `DownloadManager` di sistema.

## Funzionalità Principali
- **Doppio trasporto unificato (`TransportMode`):**
  - **Cavo USB-C OTG (`UsbOtg`):** connessione PTP/Still Image diretta tramite `UsbManager` (VID `0x04CB`, classe `6`) per massima velocità e stabilità sui batch `.RAF` + JPEG.
  - **Wireless (`WifiBle`):** risveglio Wi-Fi della fotocamera via **BLE GATT** su dispositivo già bondato (zero permessi di localizzazione, solo `BLUETOOTH_SCAN` con `neverForLocation` e `BLUETOOTH_CONNECT`), join tramite `WifiNetworkSpecifier` senza internet e binding per-socket (`android_setsocknetwork`) verso `192.168.0.1:55740`.
- **Griglia veloce in ordine inverso:** gli scatti più recenti appaiono subito in alto, con filtri rapidi **`Tutti`**, **`JPEG`**, **`RAW`** e cache persistente delle miniature su disco (`ThumbDiskCache` LRU 64 MiB).
- **Scrittura atomica su MediaStore (`IS_PENDING`):** validazione in streaming senza bufferizzare interi file in RAM (`SOI`/`EOI` per JPEG, header `"FUJIFILMCCD-RAW "` + `totalBytes == expectedSize` per `.RAF`).

## Build Locale
Il progetto integra [`petabyt/libfuji`](https://github.com/petabyt/libfuji) come submodule Git (e il suo submodule annidato `camlib`/`libpict`). Poiché `libfuji/.gitmodules` referenzia `lib/camlib` tramite SSH, configura il rewrite HTTPS prima di clonare o aggiornare i submodule:

```bash
git config --global url."https://github.com/".insteadOf "git@github.com:"
git clone --recursive https://github.com/NewtonH725/Fuji-Manager.git
cd Fuji-Manager
```

### Verifica Build, Test e Lint (DOE)
```bash
python3 execution/verify_android_build.py --assemble --test --lint
```

### Pubblicazione di una Nuova Release
Consulta [directives/publish_release.md](directives/publish_release.md) oppure esegui:
```bash
python3 execution/publish_release.py --version 0.2.0 --notes "Descrizione delle novità"
```
Il push di un tag `v*` avvia inoltre automaticamente il workflow [`.github/workflows/release.yml`](.github/workflows/release.yml).

## Documentazione Aggiuntiva
- Checklist collaudo sul campo con Fujifilm X-T5: [TESTING_XT5.md](TESTING_XT5.md)
- Architettura & regole del progetto: [AGENTS.md](AGENTS.md)
