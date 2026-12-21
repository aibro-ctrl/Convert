# Convert Mesh — универсальная установка и федеративная инфраструктура

> **Статус: проектирование (Stage 0).** В этом репозитории пока нет федерации, E2EE, установщиков ConvertSetup.exe / ConvertServerInstaller.exe и полноценного mesh-рантайма. Документ фиксирует целевую архитектуру, честную матрицу готовности и этапы реализации. Ни один пункт не считается выполненным без интеграционных испытаний.

## Что уже есть в репозитории

- Kotlin-бэкенд (`backend/`) с REST API, PostgreSQL, локальным/файловым хранилищем, LiveKit-токенами, встроенным `DevServer` и тестами.
- Web-клиент (React/Vite, `src/`) и Compose-клиенты Android/Desktop (`composeApp/`), общий сетевой слой (`shared/`).
- Одноузловой установщик VPS `deployment/install.sh` (Ubuntu/Debian, Docker Compose + Supabase-стек, Caddy, LiveKit, TURN) и скрипты `update.sh`, `backup.sh`, `restore.sh`, `status.sh`, `uninstall.sh` в `deployment/`.
- Локальный LiveKit для разработки и проверенный тестовый видеозвонок ПК↔телефон (см. `PROGRESS.md`).

Эти скрипты **не являются** Convert Mesh: они не создают идентичность узла, не регистрируют его в директории, не поднимают федерацию и не реализуют E2EE.

## Целевая архитектура (кратко)

| Слой | Компоненты |
|---|---|
| Клиенты | Android (Kotlin/Compose), Windows (Compose Desktop), macOS (Compose Desktop), Web (TS/Vite) |
| Общий протокол | Federation Client Protocol v1 (Kotlin `shared` + TS `src/services/mesh`) |
| Узел | Backend API, PostgreSQL, Federation Service, медиасервис LiveKit, TURN, reverse proxy + TLS, локальный мониторинг |
| Сеть | Global Server Directory (подписанные записи), health-пробы, региональные gateway, relay для NAT-узлов |
| Криптография | Signal Protocol (1:1), MLS (группы), клиентское шифрование вложений, E2EE медиа поверх SFU |

## Матрица готовности

| Требование | Статус |
|---|---|
| Windows Desktop Installer (messenger / messenger+node) | не реализовано |
| Windows Service, автозапуск, восстановление, обновление, backup | не реализовано |
| Windows VPS Installer (GUI, SSH, 24 этапа, resume) | не реализовано |
| Linux/macOS установщик узла Convert Mesh | не реализовано (есть только `deployment/` для одноузлового стека) |
| Идентичность узла, подписанные записи директории | не реализовано |
| Федерация (маршрутизация, доставка, retry, replay protection) | не реализовано |
| Global Server Directory, health monitoring, geo-routing, failover | не реализовано |
| E2EE переписок (Signal/MLS) | **не реализовано; приложение не заявляет E2EE** |
| Шифрование вложений на клиенте | не реализовано |
| E2EE звонков через SFU | не реализовано (сейчас только транспортное шифрование WebRTC DTLS-SRTP) |
| Админ-панель сервера | не реализовано |
| Автотесты федерации/E2EE/установщиков | не реализованы |

## Этапы реализации

1. **Stage 0 — архитектура и контракты (этот коммит).** Документация, честная матрица, проект протокола.
2. **Stage 1 — ядро Discovery & Routing.** Идентичность узла (Ed25519), подписанные записи директории, `GET /api/v1/mesh/{node,directory,health}`, реальные health-пробы, `ServerSelectionEngine` (Kotlin + TS) с гистерезисом, offline-очередь и failover на уровне `ConnectionManager`, интеграционные тесты с 3 симулированными узлами.
3. **Stage 2 — Linux/macOS установщик узла.** `install.sh/update.sh/backup.sh/restore.sh/status.sh/uninstall.sh` в корне, systemd/launchd, генерация идентичности, регистрация в директории, relay-режим для NAT.
4. **Stage 3 — Windows Service + ConvertSetup.exe.** Отдельный сервисный процесс, WinSW/собственная обёртка, два режима установки, мониторинг, backup/restore, автообновление.
5. **Stage 4 — ConvertServerInstaller.exe.** SSH-развёртывание с проверкой host key, журналом этапов и resume; отдельный сценарий Windows Server.
6. **Stage 5 — E2EE мессенджинг.** Выбор и интеграция проверенных библиотек (libsignal/vodozemac для 1:1, OpenMLS для групп), управление устройствами, key transparency, шифрование вложений, независимый аудит. До аудита в UI сохраняется предупреждение об отсутствии E2EE.
7. **Stage 6 — E2EE звонков и федерация контента.** Frame encryption поверх LiveKit SFU, ключи участников, межсерверная доставка шифротекста и ключей.
8. **Stage 7 — админ-панель, conformance-тесты всех платформ, приёмочные испытания на Windows/VPS/Linux/macOS.**

## Правила

- Не заменять E2EE обычным TLS и не называть транспортное шифрование сквозным.
- Приватные ключи пользователей никогда не покидают доверенные устройства (кроме явно зашифрованного пользователем резервного бэкапа).
- Любая функция считается готовой только после автоматических тестов и ручной проверки на целевой платформе.
