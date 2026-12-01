# FujiManager — Workspace Rules, Framework DOE & Technical Architecture

---

## PARTE A — Framework Operativo DOE (Direttive, Orchestrazione, Esecuzione)

Operi all'interno di un'architettura a **3 livelli (DOE)** che separa le responsabilità per massimizzare l'affidabilità. I modelli LLM sono probabilistici, mentre la logica ingegneristica, di build, di parsing e di verifica è deterministica e richiede coerenza. Questo sistema risolve quel disallineamento.

### 1. L'Architettura a 3 Livelli
- **Livello 1: Direttive (`directives/`) — Cosa fare**
  - SOP scritte in Markdown che risiedono in `directives/`.
  - Definiscono obiettivi, input, strumenti/script da usare, output attesi e casi limite.
  - Istruzioni in linguaggio naturale, chiare come quelle che daresti a un collaboratore di medio livello.
- **Livello 2: Orchestrazione (Tu, l'Agente) — Presa di decisioni**
  - Il tuo compito è l'instradamento intelligente tra intenzione e codice deterministico.
  - Leggi le direttive, esegui gli strumenti in `execution/` nell'ordine corretto, gestisci gli errori, chiedi chiarimenti e aggiorna le direttive con quanto appreso.
  - Sei il collante tra intenzione ed esecuzione: non fare manualmente attività ripetitive o soggette ad errore (es. parsing di header C, analisi di log `btsnoop_hci.log`, pipeline di build/test/deploy ADB, preparazione asset) quando esiste o va creato uno script deterministico in `execution/`.
- **Livello 3: Esecuzione (`execution/`) — Fare il lavoro**
  - Script Python deterministici e ben commentati in `execution/`.
  - Variabili d'ambiente, token API o configurazioni locali sono memorizzati in `.env`.
  - Gestiscono chiamate API, elaborazione dati/file binari, automazione build/test/ADB, verifiche di integrità e generazione report.
  - Affidabili, testabili, veloci. Usa sempre gli script invece del lavoro manuale.

**Perché funziona:** se fai tutto da solo passo-passo, gli errori si accumulano ($90\%$ di accuratezza per step $= 59\%$ di successo su 5 step). Spostando la complessità nel codice deterministico ti concentri esclusivamente sul processo decisionale.

### 2. Principi Operativi DOE
1. **Controlla prima gli strumenti disponibili:** prima di scrivere un nuovo script, verifica `execution/` secondo la tua direttiva. Crea nuovi script solo se non ne esistono già di adatti.
2. **Auto-correzione quando qualcosa si rompe (Self-Annealing):**
   - Leggi il messaggio di errore e lo stack trace completi.
   - Correggi lo script o il codice e testalo di nuovo (**se l'operazione consuma token/crediti a pagamento, consulta prima l'utente**).
   - Aggiorna la direttiva pertinente con quanto appreso (vincoli NDK/CMake, quirks del firmware X-T5, tempistiche, casi limite).
3. **Aggiorna le direttive man mano che impari:**
   - Le direttive sono documenti vivi che rendono il sistema più robusto nel tempo.
   - **Vincolo importante:** non creare o sovrascrivere direttive senza chiedere prima all'utente, a meno che non ti sia stato esplicitamente richiesto nel prompt corrente. Le direttive vanno preservate e raffinate, mai scartate.

### 3. Loop di Auto-correzione
Gli errori sono opportunità di apprendimento. Quando qualcosa si rompe:
1. Correggilo.
2. Aggiorna lo strumento in `execution/` (o il modulo Android coinvolto).
3. Testa lo strumento e assicurati che funzioni.
4. Aggiorna la direttiva in `directives/` includendo il nuovo flusso o vincolo scoperto.
5. Il sistema è ora più robusto.

### 4. Organizzazione dei File (DOE + Progetto Android)
**Deliverable vs Intermedi:**
- **Deliverable:** il codice applicativo Android (`app/`, `gradle/`), gli APK di build verificati e gli eventuali output cloud/documentali condivisi con l'utente (Google Sheets, Slides, report finali).
- **Intermedi:** file temporanei prodotti durante analisi, ispezioni o build (dump binari, estratti `btsnoop_hci.log`, logcat, report intermedi, asset non finali).

**Struttura obbligatoria della root del workspace:**
- `directives/` — SOP in Markdown (l'insieme di istruzioni operative).
- `execution/` — Script Python deterministici (gli strumenti di lavoro).
- `.tmp/` — Tutti i file intermedi (dump, analisi, export temporanei). **Non committare mai** (in `.gitignore`), sempre eliminabili e rigenerabili.
- `.env` — Variabili d'ambiente locali (es. percorso SDK/NDK, MAC di test X-T5, chiavi API). **Mai committare** (in `.gitignore`); fornire un `.env.example` privo di segreti.
- `credentials.json`, `token.json` — Eventuali credenziali OAuth Google per deliverable cloud (obbligatoriamente in `.gitignore`).
- `app/`, `gradle/`, `settings.gradle.kts` — Codice sorgente del progetto Android **FujiManager**.

---

## PARTE B — Architettura Tecnica di FujiManager

### 1. Obiettivo del progetto
**FujiManager** è un'app Android nativa, minimalista e ad alta affidabilità per comunicare direttamente con una **Fujifilm X-T5** (X-Processor 5), sostituendo Fujifilm XApp per il trasferimento foto.
Funzionalità supportate:
- **Doppio trasporto unificato:**
  - **Wireless (BLE + Wi-Fi):** risveglio Wi-Fi della fotocamera via **BLE GATT** (dispositivo già associato/bondato in Android) e sessione PTP/IP su `192.168.0.1:55740`.
  - **Cavo USB-C OTG (USB Host):** connessione diretta via `UsbManager` (Vendor ID Fujifilm `0x04CB`, classe Still Image/PTP `0x06`) che bypassa completamente BLE e Wi-Fi offrendo massima stabilità e velocità per batch di JPEG Full e `.RAF`.
- Navigazione rapida delle anteprime (thumbnail) sulla SD in **ordine inverso** (dallo scatto più recente al più vecchio).
- Filtro rapido per formato (**Tutti**, **JPEG**, **RAW**).
- Download batch efficiente e verificato di **JPEG ridotti (3M)**, **JPEG Full-Res** e **RAW (`.RAF`)**.

### 2. Stack e vincoli non negoziabili
- **Nome app:** `FujiManager`
- **Package / Namespace:** `com.fujimanager`
- **Linguaggio UI/App:** Kotlin + Jetpack Compose (Material 3, tema scuro)
- **SDK:** `minSdk = 31` (Android 12+), `compileSdk = 35`, `targetSdk = 35`
- **NDK / Native:** C + CMake (`fujijni`), ABI `arm64-v8a`, `-DANDROID_STL=none`
- **Backend protocollo:** `petabyt/libfuji` integrato come submodule Git in `app/src/main/cpp/third_party/libfuji` (riferimenti ausiliari per BLE X-T5 e USB Android: `gkoh/furble`, `petabyt/fudge`).
- **Zero permessi di localizzazione:** usare esclusivamente `BLUETOOTH_SCAN` con `android:usesPermissionFlags="neverForLocation"`, `BLUETOOTH_CONNECT`, `INTERNET`, `ACCESS_NETWORK_STATE`, `CHANGE_NETWORK_STATE`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_CONNECTED_DEVICE`, `POST_NOTIFICATIONS`.
- **Feature hardware opzionali:** dichiarare `android.hardware.usb.host` con `android:required="false"` così l'app resta installabile e utilizzabile anche solo via Wi-Fi.

### 3. Regole critiche di trasporto (BLE/Wi-Fi, USB-C OTG) e PTP
1. **Astrazione del trasporto (`TransportMode`):**
   - `TransportMode.WifiBle(cameraMacAddress: String)`
   - `TransportMode.UsbOtg(deviceName: String, vendorId: Int, productId: Int)`
   - Sia il canale Wi-Fi sia il canale USB-C convergono nello stesso `CameraSessionController`, negli stessi stati post-connessione (`PtpHandshaking` -> `Ready` -> `Transferring` -> `Disconnecting`) e nella stessa UI.
2. **BLE GATT (`BleWakeManager`):**
   - Usare sempre `BluetoothDevice.TRANSPORT_LE` su `connectGatt()`.
   - Gestire compatibilità API 31–32 vs API 33+ per `writeDescriptor`, `writeCharacteristic` e `onCharacteristicChanged`.
   - Abilitare notifiche tramite descrittore CCCD `00002902-0000-1000-8000-00805f9b34fb`.
   - Non inventare mai UUID GATT o payload binari: estrarli dai sorgenti reali di `petabyt/libfuji` tramite gli script in `execution/` (o isolarli chiaramente in `FujiBleProtocol` marcato `TODO_VERIFY_WITH_BTSNOOP` se assenti per il firmware X-T5).
3. **Wi-Fi Android (`CameraWifiManager`) & Socket Binding POSIX (`bound_socket.c`):**
   - Usare `WifiNetworkSpecifier` + `NetworkRequest.Builder().addTransportType(TRANSPORT_WIFI).removeCapability(NET_CAPABILITY_INTERNET)`.
   - Evitare falsi `onNetworkLost` quando `release()` viene chiamato manualmente.
   - Legare il socket TCP **per-socket** prima di `connect()` tramite `android_setsocknetwork((net_handle_t)net_handle, fd)` da `<android/multinetwork.h>` (linkando `android` in CMake).
   - Eseguire `connect()` non bloccante con `poll()` (timeout 4000 ms), poi ripristinare bloccante con `SO_RCVTIMEO` e `SO_SNDTIMEO` a 6000 ms.
   - Applicare un settling delay post-`onAvailable` (350 ms) con max 3 tentativi (400 ms di intervallo) verso `192.168.0.1:55740`.
4. **USB-C OTG (`CameraUsbManager`):**
   - Filtrare i dispositivi con Vendor ID Fujifilm `0x04CB` (`1227`) e interfaccia `UsbConstants.USB_CLASS_STILL_IMAGE` (`6`).
   - Richiedere il permesso runtime USB tramite `UsbManager.requestPermission()` usando un `Intent` esplicito con `setPackage(context.packageName)` e `PendingIntent.FLAG_MUTABLE` (obbligatorio su Android 14+).
   - Aprire `UsbDeviceConnection`, eseguire `claimInterface(ptpInterface, true)`, estrarre gli endpoint `BULK_IN`, `BULK_OUT` e `INT_IN` e collegarli al backend USB di `libfuji` (via file descriptor `connection.fileDescriptor` o callback `bulkTransfer` in base all'API reale del commit clonato di `libfuji`).
   - Osservare `ACTION_USB_DEVICE_ATTACHED` e `ACTION_USB_DEVICE_DETACHED`: in caso di scollegamento improvviso del cavo, attivare immediatamente `teardownInternal()` senza crash o deadlock JNI.
   - Rilasciare sempre `releaseInterface()` e `connection.close()` nel teardown.
5. **Serializzazione PTP (`CameraSessionController`):**
   - Il protocollo PTP Fujifilm è strettamente sincrono su entrambi i trasporti: **tutte** le chiamate JNI verso `libfuji` devono girare su un unico dispatcher serializzato `Dispatchers.IO.limitedParallelism(1)`. Mai chiamare `libfuji` in parallelo.
   - Handshake Wi-Fi su `192.168.0.1:55740`: `InitCommandRequest/Ack` -> `OpenSession (0x1002)` -> `SetDevicePropValue (0x1016)` su `InitSequence (0xDF01)` -> `Get/SetDevicePropValue` su `AppVersion (0xDF24)`. Non chiamare `GetDevicePropDesc (0x1014)` fuori sequenza su X-Processor 5.
   - Handshake USB-C OTG: `OpenSession (0x1002)` e lista oggetti secondo il backend USB di `libfuji` (gestendo sia indicizzazione progressiva sia `GetObjectHandles` standard PTP in base a quanto esposto dalla X-T5 in modalità USB).
   - `GetPartialObject (0x101B)` deve usare chunk da `0x100000` (1 MiB) con buffer preallocato e riutilizzato (zero allocazioni GC per chunk) e 1 retry sullo stesso offset in caso di errore transitorio.
   - **Gestione `JPEG_RESIZED` (3M) tra Wi-Fi e USB-C:**
     - Su **Wi-Fi**, attivare/disattivare dinamicamente il resize lato fotocamera via `nativeSetResizeForMobile`.
     - Su **USB-C**, non inviare il flag wireless `nativeSetResizeForMobile`: trasferire il JPEG nativo alla massima velocità USB e, se l'utente ha selezionato `Ridotto 3M`, eseguire un downscale locale veloce su Android (lato lungo max `2048 px`, qualità `88%`) prima del salvataggio atomico.
   - Il teardown (`teardownInternal`) deve girare in `NonCancellable` ed eseguire sempre la chiusura pulita in ordine inverso: `CloseSession (0x1003)` -> `nativeDestroy` -> rilascio trasporto attivo (`wifiManager.release()` + `bleWakeManager.close()` oppure `usbManager.release()`).
6. **Priorità coda comandi:**
   - Priorità `HIGH`: `GetPartialObject` (download file).
   - Priorità `LOW`: `GetObjectInfo (0x1008)` / `GetThumb (0x100A)` (prefetch griglia e indicizzazione filtri).
   - Appena parte un download, `LOW` si sospende immediatamente e riprende solo al termine o su annullamento.

### 4. Storage e integrità file
- **`MediaStoreSaver` (scrittura atomica `IS_PENDING = 1 -> 0` con validazione in streaming senza bufferizzare file grandi in RAM):**
  - `JPEG_RESIZED`: `MediaStore.Images`, `Pictures/FujiManager`, valida header SOI (`0xFF 0xD8`) + trailer EOI (`0xFF 0xD9`), imposta `DATE_TAKEN`.
  - `JPEG_FULL`: `MediaStore.Images`, `Pictures/FujiManager`, valida SOI + EOI + corrispondenza esatta `totalBytes == expectedSize`.
  - `RAF`: `MediaStore.Downloads`, `Download/FujiManager/RAW`, MIME `image/x-fuji-raf`, valida magic header ASCII 16 byte `"FUJIFILMCCD-RAW "` + corrispondenza esatta `totalBytes == expectedSize`.
  - In caso di errore o annullamento, eliminare sempre l'URI pending.
- **`JpegLocalResizer` (solo per `TransportMode.UsbOtg` + `JPEG_RESIZED`):**
  - Ridimensiona in memoria/file temporaneo il JPEG scaricato via USB portando il lato lungo a max `2048 px` (qualità `88%`), preservando i tag EXIF principali (orientamento e data scatto) prima di consegnarlo a `MediaStoreSaver`.
- **`ThumbDiskCache`:**
  - Cache LRU persistente su disco in `cacheDir/fuji_thumbs` (default 64 MiB).
  - Chiave SHA-256 di `(cameraId, filename, captureDate, fileSize)` (indipendente dagli `ObjectHandle` volatili e condivisa tra sessioni Wi-Fi e USB-C della stessa fotocamera).
  - Scrittura atomica `.tmp -> .jpg`, ricostruzione LRU da `lastModified()` all'avvio, throttling aggiornamento `mtime` a 60 s.

### 5. Architettura moduli e Lifecycle
- `FujiManagerApp` (`Application`): possiede il grafo singleton (`CameraSessionController`, `CameraUsbManager`, `ThumbDiskCache`, `MediaStoreSaver`) e sincronizza automaticamente `CameraSessionService` (`foregroundServiceType="connectedDevice"`) con throttling notifiche a 600 ms durante il trasferimento.
- `MainActivity`: permessi runtime BLE/notifiche, auto-rilevamento sia di una X-T5 collegata via **USB-C OTG** (prioritaria se connessa al cavo, bypassando anche la schermata Bluetooth se non ancora configurata) sia della X-T5 bondata via Bluetooth (`SharedPreferences` + match `X-T5`/`FUJIFILM`).
- `GalleryViewModel`: cache bitmap in RAM (`LruCache` 18 MiB), prefetch inverso (`+18` avanti, `-6` indietro), indicizzazione lazy solo-metadati quando l'utente attiva i filtri `JPEG`/`RAW`, gestione stato trasporto attivo (`Wi-Fi` vs `USB-C`).
- `GalleryScreen`: Material 3 dark theme (sfondo `#111311`, accento primario verde salvia `#A8C7A5`), badge trasporto attivo nella `TopAppBar`, pulsante di connessione contestuale (`Connetti USB-C` se cavo rilevato, altrimenti `Connetti X-T5` Wi-Fi, con switch manuale quando disconnessa), griglia 3 colonne, badge `RAW` (selezionabile), badge `OK`/`ERR`, barra selezione con toggle `Ridotto 3M | Full-Res` visibile solo se c'è almeno un JPEG selezionato, barra progresso batch con byte trasferiti / totali e tasto `Annulla`.

### 6. Convenzioni di lavoro per l'Agente
- Prima di modificare più di 3 file (o creare/aggiornare direttive non esplicitamente richieste), genera sempre un **Implementation Plan Artifact** e attendi approvazione.
- Dopo ogni milestone esegui la verifica tramite lo script deterministico di build/test in `execution/` (che incapsula `./gradlew assembleDebug`, `./gradlew testDebugUnitTest` e lint) e applica il **Loop di Auto-correzione DOE** fino a esito verde.
- Non rimuovere né semplificare la gestione `NonCancellable`, i timeout POSIX, la gestione `ACTION_USB_DEVICE_DETACHED` o la validazione JPEG/RAF.