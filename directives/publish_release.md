# Direttiva DOE — Pubblicazione Release Android (`publish_release.py`)

## Obiettivo
Pubblicare una nuova versione ufficiale di **FujiManager** su GitHub (`NewtonH725/Fuji-Manager`), garantendo:
1. Bump coerente di `versionCode` / `versionName` in `app/build.gradle.kts`.
2. Superamento dei test unitari (`testDebugUnitTest`) e build release firmata (`assembleRelease`) con la keystore condivisa in `.keystore/fujimanager-release.jks`.
3. Creazione/push del tag Git `v<version>` e pubblicazione della GitHub Release con asset `FujiManager-v<version>.apk` visibile dal monitor aggiornamenti in-app.

---

## Prerequisiti
1. Credenziali di firma configurate in `.env` (`SIGNING_KEYSTORE_PATH`, `SIGNING_STORE_PASSWORD`, `SIGNING_KEY_ALIAS`, `SIGNING_KEY_PASSWORD`) con file `.keystore/fujimanager-release.jks` presente.
   *(Mantenere la stessa keystore tra tutte le release e nei GitHub Secrets consente l'aggiornamento diretto sopra l'app già installata senza disinstallare.)*
2. `gh` CLI autenticato su `github.com` (`gh auth status`) e remoto `origin` configurato su `NewtonH725/Fuji-Manager`.

---

## Procedura Operativa (SOP)

### 1. Pubblicazione completa locale + upload immediato APK
```bash
python3 execution/publish_release.py --version 0.2.0 --notes "Miglioramenti BLE e USB-C OTG"
```
Lo script esegue in sequenza deterministica:
1. Verifica eventuali modifiche non committate (salvo `--allow-dirty`).
2. Se `versionName` in `app/build.gradle.kts` è diverso da `--version`, aggiorna `versionName`, incrementa `versionCode` di `+1` e crea il commit `chore: bump version to v<version>`.
3. Esegue `./gradlew testDebugUnitTest assembleRelease --console=plain`.
4. Verifica che `app/build/outputs/apk/release/app-release.apk` esista e lo copia in `.tmp/FujiManager-v<version>.apk`.
5. Crea (se assente) e pusha branch `main` + tag annotato `v<version>` su `origin`.
6. Crea la release su GitHub (o aggiorna l'asset con `--clobber` se la release esiste già) tramite `gh release create` / `gh release upload`.

### 2. Note di rilascio da file
```bash
python3 execution/publish_release.py --version 0.2.0 --notes-file .tmp/release_notes.md
```

---

## Casi Limite
- **APK `-unsigned.apk` prodotto da Gradle:** controllare che in `.env` tutte e 4 le variabili `SIGNING_*` siano valorizzate e che `.keystore/fujimanager-release.jks` esista. Lo script interrompe la pubblicazione se manca l'APK release firmato.
- **Sovrapposizione con GitHub Actions:** al push del tag `v*`, anche `.github/workflows/release.yml` compila e usa `gh release upload --clobber` in modo idempotente se la release è già stata creata dallo script locale.
- **Non committare mai** `.env`, `.keystore/`, o `.tmp/*.apk`.
