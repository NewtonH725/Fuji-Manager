# Checklist di Collaudo sul Campo — Fujifilm X-T5 (`FujiManager`)

Questa guida operativa riepiloga i passaggi per testare **FujiManager** su una **Fujifilm X-T5** reale e raccogliere i dati necessari al loop di auto-correzione (**Self-Annealing DOE**) in caso di anomalie firmware.

---

## 0. Preparazione e Deploy Debug sullo Smartphone

1. Collega lo smartphone Android al PC via USB con **Debug USB** attivo (o configura `.env` con `ADB_SERIAL`).
2. Compila, installa la build `DEBUG` e avvia la cattura logcat in un solo comando:
   ```bash
   python3 execution/adb_deploy_capture.py --build
   ```
   *(L'APK installato è la variante `debug`, quindi nella `TopAppBar` in alto a destra troverai l'icona discreta **ⓘ** per aprire il log diagnostico live in-app e copiarlo negli appunti con un tap, anche quando il telefono è scollegato dal PC.)*

---

## 1. Test 1 — Trasporto Cavo USB-C OTG

### Configurazione sulla Fujifilm X-T5
1. Accendi la fotocamera ed entra in:
   **Menu Chiave Inglese (Impostazioni utente)** → **Impostazioni di connessione** → **Modo di connessione** (oppure *Impostazioni Rete/USB → Modo Connessione USB*).
2. Seleziona **Lettore di schede USB** (o **USB CARD READER / MTP** — evita *Tethering PC* o *Webcam USB* che cambiano i descrittori PTP).
3. Assicurati di usare un **cavo USB-C ↔ USB-C dati** (molti cavi di ricarica economici non hanno le linee dati `D+/D-` o SuperSpeed).

### Esecuzione del Test USB-C
1. Scollega il telefono dal PC (oppure usa ADB over Wi-Fi `adb tcpip 5555` se vuoi comunque `.tmp/logcat_session.txt` live).
2. Collega il cavo USB-C tra smartphone e X-T5 e accendi la fotocamera.
3. **Verifica rilevamento:**
   - Android deve mostrare il prompt di permesso USB per `FujiManager` (oppure l'app si aggiorna mostrando il badge **`USB-C`** nella `TopAppBar` e il pulsante primario **`Connetti USB-C`**).
   - Tocca **`Connetti USB-C`** e accetta il permesso USB runtime.
4. **Verifica griglia & filtri:**
   - Controlla che le anteprime si carichino in ordine inverso (scatto più recente in alto a sinistra).
   - Prova i filtri **`Tutti`**, **`JPEG`** e **`RAW`**.
5. **Verifica download batch & validazione atomica:**
   - Seleziona un mix di **JPEG** + **`.RAF`** e prova entrambe le modalità JPEG:
     - **`Ridotto 3M`** (su USB-C deve applicare `JpegLocalResizer` lato Android: lato lungo max `2048 px` mantenendo i tag EXIF)
     - **`Full-Res`** (stream diretto con verifica SOI + EOI + `totalBytes == expectedSize`)
     - **`.RAF`** (stream diretto con verifica magic header `"FUJIFILMCCD-RAW "` + `totalBytes == expectedSize`)
   - Controlla nella Galleria / File Manager Android i file salvati in:
     - `Pictures/FujiManager` (JPEG)
     - `Download/FujiManager/RAW` (`.RAF`)
6. **Test scollegamento improvviso del cavo:**
   - Avvia un download di un batch di file `.RAF` pesanti e **scollega fisicamente il cavo USB-C a metà trasferimento**.
   - Verifica che l'app **non vada in crash**, annulli pulitamente l'eventuale file `IS_PENDING` incompleto su MediaStore e torni nello stato disconnesso/pronto senza bloccarsi.
7. Apri l'icona **ⓘ** nella `TopAppBar`, controlla la velocità media in `MB/s` registrata per ogni file e tocca **`Copia`** se vuoi conservare il report della sessione.

---

## 2. Test 2 — Trasporto Wireless (BLE + Wi-Fi 5 GHz)

### Configurazione sulla Fujifilm X-T5 & Android
1. Nel menu **Impostazioni Rete/USB** della X-T5 imposta:
   - **Banda Wi-Fi / Comunicazione wireless:** **`5 GHz`** (raccomandato per velocità e stabilità; disattiva eventuali modalità risparmio energetico estreme se interrompono BLE).
   - **Bluetooth:** **ON**.
2. Esegui una sola volta l'associazione (**Pairing Bluetooth**) della X-T5 dalle **Impostazioni Bluetooth di sistema Android** (la fotocamera deve comparire tra i dispositivi associati, es. `FUJIFILM X-T5`).

### Esecuzione del Test Wireless
1. Avvia la cattura logcat (qui puoi lasciare il PC collegato o usare ADB over Wi-Fi):
   ```bash
   python3 execution/adb_deploy_capture.py --skip-install --skip-launch
   ```
2. In `FujiManager` verifica che la X-T5 bondata venga auto-rilevata (`Pronta: ...`) e tocca **`Connetti X-T5`** (oppure **`Wi-Fi`** se hai anche un cavo collegato).
3. Osserva gli stati sequenziali:
   - `BleConnecting` → `BleWifiWake` (risveglio AP via BLE GATT)
   - `WifiJoining` (prompt di sistema Android `WifiNetworkSpecifier` per unirsi all'AP della fotocamera: tocca **Connetti**)
   - `PtpHandshaking` (`connect_bound_tcp_socket` su `192.168.0.1:55740`) → `Ready`
4. Testa il download di:
   - **JPEG `Ridotto 3M`** (resize lato fotocamera `CompressSmall_D226` / `EnableCorrectFileSize_D227`)
   - **JPEG `Full-Res`**
   - **RAW `.RAF`**
5. Verifica il pulsante **`Annulla`** durante un trasferimento `.RAF` e poi tocca **`Disconnetti`** controllando che la X-T5 chiuda correttamente la sessione (`CloseSession` + pacchetto goodbye PTP/IP).

---

## 3. Procedura di Self-Annealing con Antigravity (In Caso di Errori)

Se qualsiasi fase fallisce sulla tua X-T5 reale, raccogli i dati deterministici prima di chiedere la correzione:

1. **Incolla il Log in-app (`DEBUG`):**
   - Tocca **ⓘ** nella `TopAppBar` di `FujiManager` → **`Copia`** e incollalo nella chat (contiene gli ultimi 300 eventi `[BLE]`, `[WIFI]`, `[USB]`, `[SOCKET]`, `[PTP]`, `[XFER]` e `[STATE]`).
2. **Allega la cattura ADB (se usata):**
   - Passa il file `.tmp/logcat_session.txt` generato da `execution/adb_deploy_capture.py`.
3. **Se il problema è nel risveglio BLE / parsing credenziali Wi-Fi X-T5:**
   - Attiva *Log snoop HCI Bluetooth* nelle Opzioni sviluppatore, riproduci il tentativo (sia su `FujiManager` sia, se necessario, su Fujifilm XApp per confronto) ed esegui la SOP descritta in [directives/debug_xt5_ble.md](directives/debug_xt5_ble.md):
     ```bash
     adb bugreport .tmp/bugreport_xt5.zip
     python3 execution/parse_btsnoop_fuji.py --input .tmp/bugreport_xt5.zip
     ```
   - Chiedi ad Antigravity di leggere `.tmp/ble_trace_summary.md` e `.tmp/logcat_session.txt`: aggiorneremo le costanti marcate `TODO_VERIFY_WITH_BTSNOOP` in [FujiBleProtocol.kt](app/src/main/java/com/fujimanager/transport/FujiBleProtocol.kt) o il layer JNI e consolideremo la scoperta nelle direttive in `directives/`.
