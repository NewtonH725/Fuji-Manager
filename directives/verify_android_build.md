# Direttiva DOE: Verifica Deterministica Build, Test e Lint Android

## Obiettivo
Eseguire in modo ripetibile la pipeline di build, unit test e analisi statica Android per **FujiManager**, salvando il log integrale in `.tmp/last_build.log` e mostrando un riepilogo sintetico di esito, artifact prodotti ed eventuali errori.

## Prerequisiti
- Gradle Wrapper (`./gradlew`) presente nella root del progetto.
- `local.properties` configurato con `sdk.dir` valido oppure variabile `ANDROID_SDK_ROOT` / `ANDROID_HOME` (eventualmente caricata da `.env`).
- SDK Android 35, Build Tools, NDK `28.2.13676358` e CMake `3.22.1` installati.

## Strumento di Esecuzione
- Script: `execution/verify_android_build.py`
- Comandi principali:
  ```bash
  # Build debug + unit test
  python3 execution/verify_android_build.py

  # Build debug + unit test + Android Lint
  python3 execution/verify_android_build.py --with-lint

  # Clean build completo + test + lint
  python3 execution/verify_android_build.py --clean --with-lint
  ```

## Task Eseguiti
1. (Opzionale `--clean`) `./gradlew clean --console=plain`
2. `./gradlew assembleDebug --console=plain` (verifica compilazione Kotlin, Jetpack Compose, risorse, AndroidManifest e build nativa CMake/NDK `arm64-v8a` con `-DANDROID_STL=none`)
3. (Salvo `--skip-tests`) `./gradlew testDebugUnitTest --console=plain`
4. (Con `--with-lint`) `./gradlew lintDebug --console=plain`

## Output Attesi
- `.tmp/last_build.log`: output completo (stdout + stderr) di tutti i task Gradle eseguiti, con separatori chiari per fase.
- Riepilogo a console con:
  - esito di ogni task (`PASS` / `FAIL`) e durata in secondi;
  - percorso e dimensione di `app/build/outputs/apk/debug/app-debug.apk` (se generato);
  - righe salienti di errore in caso di fallimento (errori Kotlin, CMake/Clang, Gradle, Lint).

## Loop di Auto-correzione DOE
- In caso di uscita non-zero:
  1. Leggere le righe di errore stampate dallo script e ispezionare `.tmp/last_build.log`.
  2. Verificare errori comuni: plugin Gradle/AGP incompatibili (es. non applicare `org.jetbrains.kotlin.android` su AGP 9.x), path NDK/CMake mancanti in `local.properties`, flag C `-std=c11`/`-Wall` o header mancanti, regole Manifest/Lint.
  3. Applicare la correzione minima e rieseguire `python3 execution/verify_android_build.py --with-lint` fino a esito verde.
