# Root File Manager for Android

[![Android build](https://github.com/plusminusios/Root-File-Manager/actions/workflows/android.yml/badge.svg)](https://github.com/plusminusios/Root-File-Manager/actions/workflows/android.yml) [![Latest release](https://img.shields.io/github/v/release/plusminusios/Root-File-Manager?display_name=tag)](https://github.com/plusminusios/Root-File-Manager/releases) [![Downloads](https://img.shields.io/github/downloads/plusminusios/Root-File-Manager/total)](https://github.com/plusminusios/Root-File-Manager/releases)

**Root File Manager** is an Android file manager with optional root access, built in Kotlin and Jetpack Compose. Browse files, edit text, manage APKs and archives, and use advanced device tools when root is available.

[Download APK 2.1](https://github.com/plusminusios/Root-File-Manager/releases/download/2.1/root-file-manager-2.1.apk) · [All releases](https://github.com/plusminusios/Root-File-Manager/releases) · [Русская версия](#root-file-manager-менеджер-файлов-для-android)

If this project is useful, a ⭐ on GitHub helps other Android and root users discover it. Bug reports, feature ideas and focused pull requests are welcome.

> The release APK is signed with a local test key. Android will not accept it as an update to an installation signed with another key.

## Features

- Browse, search, create, rename and delete files and folders.
- Use ordinary shared storage without root; grant Android's **All files access** permission for broader storage access.
- Use optional root access for protected locations, permission changes, APK installation and reboot tools.
- Edit text files with comment highlighting and adjustable text size.
- Create ZIP archives and extract ZIP, TAR, TAR.GZ, TGZ and GZIP files. Extraction checks paths, rejects symbolic links and limits archive size and entry count.
- Inspect installed applications and use Gemini for log analysis and chat after configuring Google Sign-In and a Gemini API key.
- Customize theme, accent color, sorting, hidden files and the starting folder.

Archive support currently excludes ZIP64 and extended PAX/GNU TAR entries. Root-only features require a rooted device and a root manager that grants access.

## Download and install

Download the APK from [GitHub Releases](https://github.com/plusminusios/Root-File-Manager/releases). The release is intended for testing because it uses a local test signing key. To publish an update for an existing installation, build and sign the APK with the same private key used for that installation.

## Build from source

Requirements: JDK 17 and Android SDK platform 35. Android Studio Hedgehog or later is recommended.

```bash
git clone https://github.com/plusminusios/Root-File-Manager.git
cd Root-File-Manager
./gradlew assembleDebug
```

The debug APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

## Configure Google Sign-In and Gemini

The AI tab requires your own Google OAuth configuration and Gemini API key:

1. Create an Android OAuth client for package `com.example` and the SHA-1 fingerprint of your signing key.
2. Create a Web OAuth client and put its client ID in `app/src/main/res/values/strings.xml` as `default_web_client_id`.
3. Get a Gemini API key from [Google AI Studio](https://aistudio.google.com/) and enter it in the app.

Do not commit API keys, OAuth secrets or service account files.

## Русская версия: Root File Manager — менеджер файлов для Android

**Root File Manager** — файловый менеджер Android с необязательным root-доступом. Проект написан на Kotlin и Jetpack Compose. Без root доступны обычные файлы пользователя; на рутированном устройстве можно использовать дополнительные системные операции.

[Скачать APK 2.1](https://github.com/plusminusios/Root-File-Manager/releases/download/2.1/root-file-manager-2.1.apk) · [Все релизы](https://github.com/plusminusios/Root-File-Manager/releases)

- Просмотр, поиск, создание, переименование и удаление файлов и папок.
- Доступ к общему хранилищу Android; для широкого доступа выдайте приложению разрешение «Доступ ко всем файлам».
- Дополнительные root-функции: системные файлы, изменение разрешений, установка APK и перезагрузка устройства.
- Текстовый редактор с подсветкой комментариев и настройкой размера текста.
- Создание ZIP и распаковка ZIP, TAR, TAR.GZ, TGZ и GZIP с проверкой путей, запретом символических ссылок и ограничениями размера.
- Список установленных приложений, анализ логов и чат с Gemini после настройки собственных OAuth-данных и API-ключа.
- Настройка темы, цвета, сортировки, скрытых файлов и стартовой папки.

ZIP64 и расширенные PAX/GNU-записи TAR пока не поддерживаются. Root-функции требуют рутированного устройства и подтверждения доступа в root-менеджере.

### Установка APK

APK из релиза подписан локальным тестовым ключом. Он предназначен для тестирования; для обновления приложения с другой подписью используйте тот же ключ, которым подписана установленная версия.

### Сборка

Нужны JDK 17 и Android SDK Platform 35:

```bash
git clone https://github.com/plusminusios/Root-File-Manager.git
cd Root-File-Manager
./gradlew assembleDebug
```

Debug APK появится в `app/build/outputs/apk/debug/app-debug.apk`.

### Настройка Google Sign-In и Gemini

Для вкладки ИИ укажите OAuth-клиент Android для пакета `com.example`, Web client ID в `app/src/main/res/values/strings.xml` и собственный Gemini API key из [Google AI Studio](https://aistudio.google.com/). Не добавляйте ключи и OAuth-секреты в Git.

## Contributing

Bug reports, focused pull requests and documentation improvements are welcome. Please include Android version, device model and clear reproduction steps for bug reports. Never include private keys or API credentials.

## License

No license file is provided. Contact the repository owner before redistributing or using this project in a way that requires a license grant.
