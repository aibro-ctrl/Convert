# Linux Installer — установка узла Convert Mesh

> **Статус: проектирование, не реализовано.** В `deployment/` есть отдельный одноузловой установщик стека Convert 2.0 (Supabase + LiveKit + Caddy), но он не создаёт узел Convert Mesh и не поддерживает федерацию.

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
