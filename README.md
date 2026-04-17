# Spirt VPN

Отказоустойчивый VPN-клиент для Android. Использует Hysteria2 как основной транспорт и Yggdrasil (mesh) как fallback. Оба туннеля маршрутизируют трафик через локальный SOCKS5-прокси в TUN-устройство.

## Структура проекта

```
spirt/
├── android/app/       — Android-клиент (Kotlin)
├── server/            — Provisioning-сервер (Python / FastAPI)
├── ygg-proxy/         — Yggdrasil SOCKS5 proxy (Go)
└── yggdrasil.aar      — Yggdrasil mobile library (gomobile build)
```

## Требования для сборки

### Android-клиент (`android/app/`)

| Компонент | Версия |
|-----------|--------|
| **JDK** | 17 |
| **Android Gradle Plugin** | 8.2.2 |
| **Gradle** | 8.5 |
| **Kotlin** | 1.9.22 |
| **compileSdk / targetSdk** | 34 |
| **minSdk** | 26 (Android 8.0) |
| **NDK** | r27+ (CMake 3.22.1) |
| **ABI** | `arm64-v8a`, `armeabi-v7a` |

**Важные настройки** (`build.gradle.kts`):
- `packaging.jniLibs.useLegacyPackaging = true` — обязательно, иначе native-бинарники не извлекаются из APK и `ProcessBuilder`/`exec()` не работает
- `android:extractNativeLibs="true"` в `AndroidManifest.xml` — дублирующая защита

**Нативные бинарники** (в `app/src/main/jniLibs/<abi>/`):
- `libhysteria2.so` — клиент Hysteria2 (subprocess → SOCKS5 на `127.0.0.1:1080`)
- `libygg-proxy.so` — Yggdrasil proxy (mesh → SOCKS5 на `127.0.0.1:10800`)
- `libtun2socks.so` — мост между TUN fd и SOCKS5
- `tun2socks_helper` (JNI, собирается через CMake) — fork+exec с передачей VPN fd

### Provisioning-сервер (`server/`)

| Компонент | Версия |
|-----------|--------|
| **Python** | 3.11+ |
| **FastAPI** | см. `requirements.txt` |
| **SQLite** | встроено |

Установка:
```bash
cd server
python -m venv venv
source venv/bin/activate   # Windows: venv\Scripts\activate
pip install -r requirements.txt
cp .env.example .env       # заполнить ADMIN_TOKEN и прочее
uvicorn app.main:app --host 0.0.0.0 --port 8080
```

API: `POST /api/v1/provision` — 8-значные коды, bcrypt-хеш, rate limit 5/10 мин.

### ygg-proxy (`ygg-proxy/`)

| Компонент | Версия |
|-----------|--------|
| **Go** | 1.24+ |

Сборка нативного бинарника для Android через gomobile:
```bash
cd ygg-proxy
go mod download
# Для встраивания в Android-клиент нужно пересобирать .so через NDK-toolchain
# и класть в android/app/src/main/jniLibs/<abi>/libygg-proxy.so
```

## Сборка APK

```bash
cd android
./gradlew assembleDebug
# Результат: android/app/build/outputs/apk/debug/app-debug.apk
```

**Установка на устройство**: обязательно удалить старую версию перед установкой новой — `adb install -r` может не перезапустить извлечение нативных библиотек.

## Архитектура транспортов

```
приложение
    ↓
TUN (VPN fd)
    ↓
tun2socks ──→ SOCKS5 ──→ Hysteria2 ──→ VPS (основной путь)
                 │
                 └──────→ ygg-proxy ──→ Yggdrasil mesh ──→ VPS (fallback)
```

- Hysteria2: `127.0.0.1:1080`
- Yggdrasil SOCKS5 (локально): `127.0.0.1:10800`
- Yggdrasil SOCKS5 (на VPS): `[200:d396:715:d46f:28b9:5147:2def:8285]:1080`

`VpnSupervisor.kt` запускает Hysteria2 → если FAIL, переключается на Yggdrasil.
Watchdog каждые 5 секунд проверяет живость процессов и перезапускает всю цепь при падении.

## VPS

- Адрес: `176.96.136.253`
- Hysteria2 и Yggdrasil уже настроены на сервере
- Provisioning-сервер: `http://176.96.136.253:8080` (настраивается через `buildConfigField PROVISION_URL` в `build.gradle.kts`)

## Локальные секреты

Файлы, которые **НЕ** должны попадать в git (уже в `.gitignore`):
- `server/.env` — `ADMIN_TOKEN`, URL базы, прочие ключи
- `server/data/provision.db` — пользовательские коды
- `android/local.properties` — путь к SDK
- `android/app/local.properties`

Для настройки локального окружения скопируй `server/.env.example` → `server/.env` и заполни свои значения.
