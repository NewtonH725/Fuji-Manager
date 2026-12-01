# Direttiva DOE — Acquisizione e Analisi BLE GATT Fujifilm X-T5 (`btsnoop_hci.log`)

## Obiettivo
Catturare il traffico reale Bluetooth Low Energy (ATT/GATT) tra smartphone Android e **Fujifilm X-T5** tramite `adb bugreport` ed estrarre in modo deterministico servizi, handle, UUID GATT e payload di attivazione Wi-Fi per verificare le costanti in `FujiBleProtocol.kt` (marcatori `TODO_VERIFY_WITH_BTSNOOP`).

---

## Prerequisiti sullo Smartphone Android
1. Attiva le **Opzioni sviluppatore**.
2. Abilita **Log snoop HCI Bluetooth** (*Enable Bluetooth HCI snoop log*): impostare su **Abilitato** (o *Filtered/Full* se presente).
3. Disattiva e riattiva il Bluetooth sullo smartphone affinché il logger HCI inizi una sessione pulita.
4. Accertati che `adb` veda il dispositivo (`adb devices`) o che `ADB_SERIAL` sia impostato in `.env`.

---

## Procedura Operativa (SOP)

### 1. Riprodurre lo scenario BLE desiderato
- Esegui il tentativo di connessione Wi-Fi con `FujiManager` (oppure con l'app ufficiale Fujifilm XApp per registrare il flusso di riferimento).
- Annota l'ora esatta (secondi) del tentativo per individuare rapidamente la sequenza di wake-up.

### 2. Acquisire `adb bugreport` in `.tmp/`
Esegui dalla root del workspace (l'operazione può richiedere 30–90 secondi):
```bash
mkdir -p .tmp
adb bugreport .tmp/bugreport_xt5.zip
```
*(Se è collegato più di un dispositivo, aggiungi `-s <ADB_SERIAL>`.)*

### 3. Estrarre `btsnoop_hci.log` (opzionale — `parse_btsnoop_fuji.py` supporta anche lo ZIP diretto)
In Android 12–15 il log si trova tipicamente in uno di questi percorsi dentro lo ZIP:
- `FS/data/misc/bluetooth/logs/btsnoop_hci.log`
- `FS/data/misc/bluetooth/logs/btsnoop_hci.log.last`

Per estrarlo esplicitamente in `.tmp/`:
```bash
unzip -j .tmp/bugreport_xt5.zip "FS/data/misc/bluetooth/logs/btsnoop_hci.log*" -d .tmp/
```

### 4. Analizzare deterministicamente con `execution/parse_btsnoop_fuji.py`
Analisi completa (genera `.tmp/ble_trace_summary.md`):
```bash
python3 execution/parse_btsnoop_fuji.py --input .tmp/btsnoop_hci.log
```
Oppure direttamente dall'archivio bugreport:
```bash
python3 execution/parse_btsnoop_fuji.py --input .tmp/bugreport_xt5.zip
```
Filtri mirati per UUID o handle specifico (es. `CHR_WIFI_TRIGGER_UUID` o handle `0x002A`):
```bash
python3 execution/parse_btsnoop_fuji.py --input .tmp/btsnoop_hci.log --uuid 600655e6
python3 execution/parse_btsnoop_fuji.py --input .tmp/btsnoop_hci.log --handle 0x002a
```

---

## Interpretazione del Report `.tmp/ble_trace_summary.md`
1. **Tabella Mappa Handle <-> UUID GATT**: verifica che i servizi/caratteristiche della X-T5 corrispondano a quelli in [`FujiBleProtocol.kt`](../app/src/main/java/com/fujimanager/transport/FujiBleProtocol.kt).
2. **Sequenza Scambi ATT**:
   - Cerca le `Write Request (0x12)` / `Write Command (0x52)` su `CHR_SECURE_STATUS_UUID` (`f557d96b-...`), `CHR_IDEN_UUID` (`85b9163e-...`), `CHR_SHUTTER_UUID` (`7fcf49c6-...`) e `CHR_WIFI_TRIGGER_UUID` (`600655e6-...`, es. `04 00`).
   - Cerca le `Handle Value Notification (0x1B)` / `Indication (0x1D)` su `CHR_WIFI_AP_STATE_IND_UUID` (`a68e3f66-...`, es. `02 00` poi `01 00`).
   - Verifica eventuali prefissi di lunghezza nelle letture di `CHR_WIFI_SSID_UUID` (`bf6dc9cf-...`) e `CHR_WIFI_PASSWORD_UUID` (`e809256a-...`).

---

## Casi Limite & Self-Annealing
- Se `.tmp/btsnoop_hci.log` ha 0 pacchetti ATT: disattiva/riattiva il Bluetooth dopo aver abilitato *Log snoop HCI Bluetooth* oppure verifica la presenza di `btsnoop_hci.log.last`.
- Se un UUID o payload su firmware X-T5 reale differisce dal codice attuale, aggiorna **solo** [`FujiBleProtocol.kt`](../app/src/main/java/com/fujimanager/transport/FujiBleProtocol.kt) (dove presenti i marcatori `TODO_VERIFY_WITH_BTSNOOP`) e annota la revisione firmware qui in direttiva.
- Non committare mai `.tmp/bugreport_xt5.zip`, `.tmp/btsnoop_hci.log` o `.tmp/ble_trace_summary.md` (contengono MAC e passphrase Wi-Fi della sessione).
