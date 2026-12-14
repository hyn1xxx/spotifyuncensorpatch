# Верификация хуков Spotify Android `9.2.8.2987` (`149442989`) и Esperanto IPC

Этот документ фиксирует **подтверждённые на реальном APK** `com.spotify.music` `9.2.8.2987` (`versionCode=149442989`, 14 DEX-файлов `classes.dex`..`classes14.dex`, `resources.arsc` со сжатием `STORED`) точки перехвата, схемы Protobuf-сообщений Esperanto и ограничения DEX-бюджета.

> **Важно:** В модуле `spotify-patch` **нет** захардкоженных обфусцированных имён классов (`Lp/xyz;`). Все 5 фингерпринтов используют структурные признаки (имена/сигнатуры публичных или JNI/Rx/Esperanto-методов, строки и опкоды).

---

## 1. Подтверждённые 5 точек перехвата (`UncensorSpotifyPatch.kt`)

### Hook 1 — `AppInitFingerprint` (`classes8.dex`)
- **Найденный метод:** `Lp/uqg1;->onCreate()V` (суперкласс `Lcom/spotify/music/SpotifyApplication;`, наследуется от `Lp/arq;` -> `Landroid/app/Application;`).
- **Признаки фингерпринта:** `PUBLIC`, `()V`, строки `"content_providers_on_create"`, `"application_on_create"`, опкод `INVOKE_SUPER`.
- **Точка вставки:** сразу после вызова `Landroid/os/StrictMode;->setThreadPolicy(Landroid/os/StrictMode$ThreadPolicy;)V`, следующего за `invoke-super`:
  ```smali
  invoke-static {p0}, Ldev/spotifyuncensor/integrations/SpotifyPatchHooks;->onApplicationCreate(Landroid/content/Context;)V
  ```

### Hook 2 — `PlayUriRedirectFingerprint` (`classes.dex`)
- **Найденный метод:** `Lcom/spotify/esperanto/esperantoimpl/NativeTransport;->callSingle(Ljava/lang/String;Ljava/lang/String;[B)Lio/reactivex/rxjava3/core/Single;`
- **Признаки:** `PUBLIC`, точная сигнатура `(Ljava/lang/String;Ljava/lang/String;[B)Lio/reactivex/rxjava3/core/Single;`, ссылка на `NativeTransport$callSingle$1`.
- **Точка вставки (индекс `0`):**
  ```smali
  invoke-static {p0, p1, p2, p3}, Ldev/spotifyuncensor/integrations/SpotifyPatchHooks;->onEsperantoCallSingle(Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;[B)[B
  move-result-object p3
  ```

### Hook 3 — `NativeAudioGainFingerprint` (`classes.dex`)
- **Найденный метод:** `Lcom/spotify/esperanto/esperantoimpl/NativeCoroutineTransport;->callSingle(Ljava/lang/String;Ljava/lang/String;[BLp/g5o;)Ljava/lang/Object;`
- **Признаки:** `PUBLIC`, параметры `("Ljava/lang/String;", "Ljava/lang/String;", "[B", "L")`, возвращаемый тип `Ljava/lang/Object;`, строка `"call scheduled after invalidation: "`, ссылка на `access$startNativeSingle`, явный запрет `AudioManager`/`AudioTrack`.
- **Точка вставки (индекс `0`):** тот же вызов `SpotifyPatchHooks;->onEsperantoCallSingle(...)` + `move-result-object p3`.

### Hook 4 — `PlayerStateStreamFingerprint` (`classes.dex`)
- **Найденный метод:** `Lcom/spotify/esperanto/esperantoimpl/NativeTransport$callStream$1;->subscribe(Lio/reactivex/rxjava3/core/ObservableEmitter;)V`
- **Признаки:** `PUBLIC`, параметр `ObservableEmitter` (отличает от `NativeTransport$callSingle$1` с `SingleEmitter`, у которого совпадает строка!), строка `"callStream() subscription scheduled after invalidation: "`, 5-регистровая инструкция `access$handleStreamSubscription`.
- **Замена инструкции (сохраняя точные 5 регистров `{vA, vB, vC, vD, vE}`):**
  ```smali
  invoke-static {vA, vB, vC, vD, vE}, Ldev/spotifyuncensor/integrations/SpotifyPatchHooks;->startWrappedRxStream(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;[B)V
  ```

### Hook 5 — `ConnectAndCoroutineStreamFingerprint` (`classes.dex`)
- **Найденный метод:** `Lcom/spotify/esperanto/esperantoimpl/NativeCoroutineTransport$callStream$1;->invokeSuspend(Ljava/lang/Object;)Ljava/lang/Object;`
- **Признаки:** `PUBLIC`, `(Ljava/lang/Object;)Ljava/lang/Object;`, строка `"call scheduled after invalidation: "`, 5-регистровая инструкция `access$startNativeStream`.
- **Замена инструкции (сохраняя точные 5 регистров `{vA, vB, vC, vD, vE}`):**
  ```smali
  invoke-static {vA, vB, vC, vD, vE}, Ldev/spotifyuncensor/integrations/SpotifyPatchHooks;->startWrappedCoroutineStream(Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;[BLjava/lang/Object;)V
  ```
- **Критично для верификатора ART:** регистр `vE` (`v11` в `9.2.8.2987`) сохраняет исходный конкретный тип `NativeCoroutineTransport$callStream$1$callback$1`, который передаётся дальше в `$callStream$1$2.<init>`. Прокси `StreamCallback` создаётся уже внутри `SpotifyPatchHooks.startWrappedCoroutineStream`.

---

## 2. Подтверждённые схемы Protobuf Esperanto (`EsperantoProtoCodec.kt`)

| Сервис / Метод | Protobuf-сообщение | Поля (wire format) |
|---|---|---|
| `spotify.playback_esperanto.proto.PlaybackService` -> `Duck` | `PlaybackEsperanto$DuckRequest` | `2`: `action` (`0=START`, `1=STOP`, varint); `3`: `volume` (`double`, wire type 1: `0.0` mute, `1.0` unmute); `4`: `fade_duration_ms` (`int32`, varint: `0` mute, `180` fade-in) |
| `spotify.player.esperanto.proto.ContextPlayer` -> `GetState` | `EsContextPlayerState$ContextPlayerState` | `1`: `timestamp` (`int64`); `2`: `context_uri` (`string`); `7`: `track` (`EsProvidedTrack$ProvidedTrack` -> `1=EsContextTrack` [`1=uri`, `3=metadata` с ключом `"isrc"`]); `11`: `position_as_of_timestamp` (`EsOptional$OptionalInt64` -> `1=value`); `12`: `duration` (`OptionalInt64` -> `1=value`); `13`: `is_playing` (`bool`); `14`: `is_paused` (`bool`); `15`: `is_buffering` (`bool`); `21`: `next_tracks` (repeated `EsProvidedTrack$ProvidedTrack`) |
| `spotify.connect.esperanto.proto.ConnectService` -> `State` | `ConnectMessages$StateResponse` | `4`: `should_use_local_playback` (`bool`); `6`: `is_active` (`bool`); `7`: `is_active_on_same_device` (`bool`) |
| `spotify.player.esperanto.proto.ContextPlayer` -> `Play` / `PreparePlay` / `Pause` / `SkipNext` | `EsPlay$PlayRequest` / `EsPreparePlay$PreparePlayRequest` / empty `ByteArray(0)` | `PlayRequest.1` = `PreparePlayRequest`: `1=context` (`1=pages` -> `1=tracks` -> `1=uri`, `3=uri`, `4=url`), `2=options` (`3=skip_to` -> `4=track_uri`), `3=play_origin` (`1=feature_identifier`, `2=feature_version`). Для `Pause` и `SkipNext` передаётся `ByteArray(0)`. |

---

## 3. Ограничения DEX и устранение коллизий

1. **Бюджет методов `classes.dex`:** в стоковом `classes.dex` занято ~`65,508`–`65,510` из `65,535` слотов методов. В `classes.dex` добавляются только **3** метода `SpotifyPatchHooks` (`onEsperantoCallSingle`, `startWrappedRxStream`, `startWrappedCoroutineStream`), а `onApplicationCreate` уходит в `classes8.dex`.
2. **Полное затенение сторонних пакетов в `.rve`:** Spotify `9.2.8.2987` содержит R8-усечённые классы `androidx.media3` (229), `androidx.core` (14), `com.google.common` (11), `okhttp3` (5). Задача `relocateIntegrationsJar` переносит **все** сторонние пакеты (`androidx.media3`, `androidx.core`, `androidx.collection`, `androidx.concurrent`, `androidx.lifecycle`, `androidx.arch`, `androidx.annotation`, `androidx.versionedparcelable`, `androidx.exifinterface`, `com.google.common`, `com.google.thirdparty`, `okhttp3`, `okio`, `kotlin`, `kotlinx.coroutines`, `_COROUTINE`, `org.jetbrains.annotations`, `org.intellij`) в `dev.spotifyuncensor.shaded.*` и исключает `META-INF/versions/**` и `**/module-info.class`, после чего `packageRveDex` компилирует DEX через `d8 --release --min-api 26` в `spotify-uncensor.rve`.
3. **Упаковка APK (`:spotify-patch:apk-patcher-cli`):** пересобираются только изменённые DEX-файлы (`classes.dex`, `classes8.dex`), остальные копируются побайтово; проверяется отсутствие коллизий классов между `classes.dex`..`classes14.dex` и `classes15+.dex`; сохраняется `STORED` для `resources.arsc`; выполняется `zipalign -p -f 4` и `apksigner`.
