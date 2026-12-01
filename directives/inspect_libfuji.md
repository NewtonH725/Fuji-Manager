# Direttiva DOE: Ispezione Deterministica di `libfuji` e `libpict`

## Obiettivo
Analizzare in modo ripetibile il submodule `app/src/main/cpp/third_party/libfuji` (inclusi `fp/` e `libpict/`) per estrarre:
- l'elenco esatto di file `.c` e `.h` core compilabili su Android NDK (`arm64-v8a`, `-DANDROID_STL=none`) e i file esclusi (CLI, test, moduli `libpak`, backend desktop/stub);
- le firme delle funzioni C rilevanti per **PTP/IP (Wi-Fi)** e **USB PTP (Android)**, più le callback frontend obbligatorie (`app.h`, `libpict.h`);
- tutti gli **UUID GATT BLE 128-bit** presenti nei sorgenti `libfuji` (in particolare `lib/bluetooth.c`);
- i codici proprietà Fujifilm (`PTP_DPC_FUJI_*`, `0xDF00`..`0xDF2A`, `0xD226` resize JPEG 3M, `0xD227`, `0xD16E`) e i vendor opcode (`0x90xx`).

## Input Richiesti
- Submodule inizializzato in `app/src/main/cpp/third_party/libfuji`.
- Submodule interno `app/src/main/cpp/third_party/libfuji/libpict` popolato.

> **Vincolo noto per l'inizializzazione di `libpict`:** `libfuji/.gitmodules` dichiara `git@github.com:petabyt/camlib.git` (SSH). Su macchine senza chiave SSH GitHub configurata, impostare l'URL HTTPS prima dell'update:
> ```bash
> git -C app/src/main/cpp/third_party/libfuji submodule init
> git -C app/src/main/cpp/third_party/libfuji config submodule."lib/camlib".url https://github.com/petabyt/camlib.git
> git -C app/src/main/cpp/third_party/libfuji submodule update --init --recursive
> ```

## Strumento di Esecuzione
- Script: `execution/inspect_libfuji.py` (Python 3 standard library, nessuna dipendenza esterna).
- Comando:
  ```bash
  python3 execution/inspect_libfuji.py
  ```

## Output Attesi (File Intermedi in `.tmp/`)
- `.tmp/libfuji_analysis.md`: report completo leggibile con inventario file, configurazione CMake consigliata, firme C PTP/IP e USB, callback richieste, tabella UUID BLE GATT e tabella proprietà/opcode Fujifilm.
- `.tmp/libfuji_analysis.json`: dump strutturato equivalente per elaborazioni automatiche successive.

## Criteri di Classificazione per Android (`fujijni`)
1. **Includere nel build Android (`fujijni`):**
   - `libfuji/lib/`: `fuji.c`, `data.c`, `discovery.c`, `fuji_usb.c`, `exif.c`.
   - `libfuji/fp/src/`: `d185.c`, `data.c`, `xml.c`, `ezxml.c` (compilato con `-DEZXML_NOMMAP`).
   - `libfuji/libpict/src/`: i file di `PICT_CORE` + `ip.c` + `bind.c` + `stuff.c` (escludendo `libusb.c`, `libwpd.c`, `no_usb.c`, `no_ip.c`, `log.c` se sostituito dal logger Android).
2. **Escludere dal build Android:**
   - File CLI, test ed esempi (`cli.c`, `jank.c`, `dec.c`, `examples/`, `test/`).
   - `lib/module.c` e `lib/bluetooth.c` (dipendono da `libpak` / `<runtime.h>` / `<bluetooth.h>`, non presenti su Android; `lib/bluetooth.c` viene comunque scansionato in sola lettura per estrarre gli UUID GATT BLE).
   - Backend USB desktop (`libpict/src/libusb.c`, `libpict/src/libwpd.c`, `libpict/src/wpd.cpp`) e stub `no_usb.c`: su Android vengono sostituiti dal backend nativo USB Host basato su `fileDescriptor` + `USBDEVFS_BULK`.
   - **Nota CMake:** disabilitare `PTP_USE_LIBUSB` (`OFF`) perché in CMake Android `UNIX` è `TRUE` e `libpict/CMakeLists.txt` tenterebbe altrimenti di cercare `libusb-1.0`.

## Casi Limite e Verifiche
- Se `libpict/src/libpict.h` è assente, lo script fallisce con codice di uscita non-zero indicando il comando di inizializzazione del submodule.
- Gli UUID BLE estratti da `lib/bluetooth.c` rappresentano la base nota in `libfuji`; eventuali differenze su firmware Fujifilm X-T5 recenti (es. UUID secondari o ordine CCCD `NOTIFY`/`INDICATE`) vanno isolate in `FujiBleProtocol` e marcate `TODO_VERIFY_WITH_BTSNOOP` fino a riscontro su `btsnoop_hci.log`.
