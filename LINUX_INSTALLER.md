# Linux Installer — установка узла Convert Mesh

> **Статус: реализовано через `deployment/install.sh` и обёртку `installer/linux/install.sh`.** Установщик разворачивает стек Convert 2.0 (Supabase + PostgreSQL + LiveKit + TURN + Caddy + backend) в Docker Compose; backend работает как узел Convert Mesh (`MESH_ENABLED=true`), идентичность Ed25519 хранится в томе `convert_mesh_data` (`/app/var/mesh/node-identity.json`) и переживает пересоздание контейнеров. Федерация настраивается переменными `MESH_*` в `deployment/.env` (см. `.env.example`). Нативные systemd-юниты для отдельных процессов не используются: управление контейнерами выполняет Docker (`restart: unless-stopped`). Скрипты обслуживания: `deployment/{status,logs,backup,restore,update,uninstall}.sh`.

## Целевой набор скриптов (корень репозитория)

`install.sh`, `update.sh`, `backup.sh`, `restore.sh`, `status.sh`, `uninstall.sh`.

## Установка

- Проверка архитектуры (x86_64/aarch64), ОС (Ubuntu/Debian и совместимые), systemd, зависимостей (Docker/Compose или нативные пакеты, openssl, curl, jq).
- Генерация идентичности узла Ed25519 в `/etc/convert-mesh/identity/` (права 0600, владелец сервиса).
- Развёртывание PostgreSQL, backend, federation service, LiveKit, TURN, reverse proxy (Caddy) и HTTPS (ACME по домену).
- Регион, ёмкость, политика обнаружения (публичная/приватная федерация), relay-режим при NAT.
- Регистрация в Global Server Directory, self-check (БД, API, федерация, медиа, HTTPS, идентичность).
- systemd-юниты: `convert-mesh.target`, `convert-mesh-backend.service`, `convert-mesh-federation.service`, `convert-mesh-media.service` с `Restart=on-failure`.

## Обслуживание

- `status.sh` — статус юнитов, health endpoint, доступность извне, ресурсы, версия.
- `backup.sh` / `restore.sh` — дамп БД + конфиг + идентичность узла (приватный ключ — в зашифрованном виде), проверка целостности.
- `update.sh` — бэкап, проверка подписи пакета, миграции, self-check, откат.
- `uninstall.sh` — остановка и удаление юнитов, опциональное удаление данных, дерегистрация узла в директории.

Реализация начнётся после Stage 1 (ядро директории/health/маршрутизации), чтобы установщик сразу регистрировал узел в федерации.
