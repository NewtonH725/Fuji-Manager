# Direttiva DOE: UI Galleria e Avvio App

## Obiettivo
Definire le regole architetturali e comportamentali per l'interfaccia Galleria (`GalleryScreen`, `GalleryViewModel`) e la sequenza di avvio di **FujiManager** (`MainActivity`, tema Android 12+), garantendo zero impatti sul layer nativo `libfuji`, sui trasporti BLE/Wi-Fi e USB-C OTG e sulle pipeline di salvataggio e caching.

## Ordinamento Cronologico Galleria (`GallerySortOrder`)
- **Enum supportato:** `GallerySortOrder.NEWEST_FIRST` (`"Più recenti"`, default) e `GallerySortOrder.OLDEST_FIRST` (`"Meno recenti"`).
- **Persistenza preferenza:** salvata in `SharedPreferences` (`fujimanager_prefs`, chiave `gallery_sort_order`) e ripristinata all'avvio di `GalleryViewModel`.
- **Logica deterministica (`GalleryViewModel.sortHandles`):**
  1. Quando tutti gli elementi visualizzati espongono un timestamp PTP valido (`MediaStoreSaver.parsePtpCaptureDateMillis(captureDate) > 0`), ordina per data/ora di scatto (`DESC` per `NEWEST_FIRST`, `ASC` per `OLDEST_FIRST`), con tie-breaker su sequenza numerica del nome file (`DSCFxxxx`), confronto lessicografico del nome file e `objectHandle` PTP (fondamentale per raffiche nello stesso secondo).
  2. Quando i metadati sono assenti o caricati solo parzialmente in modalità lazy (`MediaFilter.ALL`), usa come fallback deterministico l'ordine cronologico nativo della fotocamera (`handles` per `NEWEST_FIRST`, `handles.asReversed()` per `OLDEST_FIRST`), evitando riordini improvvisi della griglia durante lo scroll e violazioni del contratto TimSort.
- **Invarianti UI e Cache:**
  - `LazyVerticalGrid` usa sempre `key = { it }` (`objectHandle` univoco).
  - La selezione multipla (`selectedHandles`) è indicizzata per `objectHandle`, mai per indice di riga.
  - Il cambio esplicito utente di `sortOrder` esegue `gridState.scrollToItem(0)` (saltando la prima composizione) e avvia il prefetch delle prime 12 miniature visibili.
  - Le chiavi di `ThumbDiskCache` (SHA-256) e il salvataggio atomico di `MediaStoreSaver` restano indipendenti dall'ordine di visualizzazione.

## Splash Screen Nativo Android 12+ (`750 ms` Cold-Start)
- **Nessuna dipendenza extra (`minSdk = 31`):** configurato nativamente in `app/src/main/res/values/themes.xml` (`Theme.FujiManager`) tramite:
  - `android:windowSplashScreenBackground` impostato a `#202020` (sfondo identico a `@drawable/ic_launcher_background`).
  - `android:windowSplashScreenAnimatedIcon` impostato a `@drawable/ic_splash_logo` (vettoriale dedicato `108dp` con i path di `ic_launcher_foreground.xml` scalati `1.28x` attorno al centro `(54, 54)` per riempire la safe-zone circolare `2/3` di Android 12+ senza alterare l'icona launcher).
- **Durata esatta e transizione (`MainActivity.kt`):**
  - Attivo **esclusivamente** su avvio a freddo (`savedInstanceState == null`); non deve mai rieseguirsi su rotazione schermo, cambio tema o `onResume`.
  - Mantiene lo splash tramite `ViewTreeObserver.OnPreDrawListener` fino a `750 ms` (`SPLASH_DURATION_MS = 750L` con `SystemClock.elapsedRealtime()`), seguito da un fade-out di `150 ms` (`SPLASH_EXIT_FADE_MS = 150L`) via `splashScreen.setOnExitAnimationListener`.
  - **Zero doppio splash:** nessun overlay Jetpack Compose duplicato.
  - **Sequenza permessi runtime:** i prompt dei permessi BLE/notifiche attendono il completamento dello splash (`isSplashFinished`) per non sovrapporsi al logo.

## Versione Dinamica in Impostazioni (`CameraPickerScreen.kt`)
- Il numero di versione mostrato in fondo alla schermata Impostazioni / Configurazione fotocamera (`v${BuildConfig.VERSION_NAME}`) è letto **esclusivamente** da `BuildConfig.VERSION_NAME` (unica fonte di verità in `app/build.gradle.kts`, zero stringhe hardcoded).

## Navigazione Back e Gesture Android (Predictive Back)
- `AndroidManifest.xml` abilita `android:enableOnBackInvokedCallback="true"` su `<application>` (zero override legacy di `onBackPressed()` in `MainActivity.kt`).
- Gerarchia `BackHandler`:
  1. Overlay/sheet/dialog aperti (`ModalBottomSheet`, `AlertDialog`).
  2. Schermata secondaria Impostazioni (`showCameraPicker` in `MainActivity.kt`) → torna alla Galleria senza disconnettere né interrompere trasferimenti.
  3. Selezione multipla attiva in Galleria (`uiState.selectedHandles.isNotEmpty()`) → `onClearSelection()`.
  4. Galleria pulita (`enabled = false`) → delega al sistema operativo la chiusura con animazione Predictive Back.

## Verifica
- Eseguire `python3 execution/verify_android_build.py --clean --assemble --test --lint` e `./gradlew assembleRelease --console=plain`, verificando `GalleryViewModelTest` e l'integrità delle risorse tema/manifest.
