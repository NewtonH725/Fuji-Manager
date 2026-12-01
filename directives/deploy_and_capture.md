# Direttiva DOE — Deploy APK Debug e Cattura Logcat (`adb_deploy_capture.py`)

## Obiettivo
Installare rapidamente la build debug di **FujiManager** su uno smartphone Android collegato via ADB, avviare `com.fujimanager/.MainActivity` e registrare in modo deterministico il log filtrato della sessione in `.tmp/logcat_session.txt`.

---

## Prerequisiti
1. **Debug USB** abilitato sul telefono (con autorizzazione ADB accettata).
2. Opzionale in `.env`:
   - `ANDROID_SDK_ROOT` (se `adb` non è nel `PATH` di sistema)
   - `ADB_SERIAL` (utile se sono collegati più telefoni o emulatori)
3. APK debug già compilato (`app/build/outputs/apk/debug/app-debug.apk`), oppure usare il flag `--build`.

---

## Procedura Operativa (SOP)

### 1. Deploy + Avvio + Cattura continua (consigliato per test sul campo)
```bash
python3 execution/adb_deploy_capture.py
```
- Pulisce il buffer precedente (`adb logcat -c`).
- Installa `app/build/outputs/apk/debug/app-debug.apk` con `adb install -r`.
- Avvia `com.fujimanager/.MainActivity`.
- Scrive in tempo reale in `.tmp/logcat_session.txt` filtrando i tag rilevanti:
  `FujiSocket`, `FujiBoundSocket`, `FujiManager`, `FujiJNI`, `FujiUsbTransport`, `CameraSessionController`, `BleWakeManager`, `CameraWifiManager`, `CameraUsbManager`, `CameraSessionService`, `BluetoothGatt`, `UsbManager`, `AndroidRuntime:E`.
- Premi `Ctrl+C` al termine del test per chiudere pulitamente lo stream e salvare il file.

### 2. Opzioni utili
- Ricompilare prima di installare:
  ```bash
  python3 execution/adb_deploy_capture.py --build
  ```
- Cattura a tempo determinato (es. 45 secondi):
  ```bash
  python3 execution/adb_deploy_capture.py --duration 45
  ```
- Solo cattura log su app già installata (es. quando testi l'avvio automatico da cavo USB-C OTG già collegato):
  ```bash
  python3 execution/adb_deploy_capture.py --skip-install --skip-launch
  ```

---

## Casi Limite
- **`more than one device/emulator`**: imposta `ADB_SERIAL=<serial>` in `.env` (da `adb devices`) oppure passa `--serial <serial>`.
- **Permessi USB non concessi prima del test**: se premi `adb logcat -c` mentre il cavo USB-C verso il PC è occupato, ricorda che **per il test USB-C OTG** verso la X-T5 devi poi scollegare il PC (a meno di usare **ADB over Wi-Fi** con `adb tcpip 5555`). In alternativa al cavo verso il PC durante il test OTG, usa il pannello **Diagnostica `DEBUG`** integrato nella `TopAppBar` di FujiManager.
