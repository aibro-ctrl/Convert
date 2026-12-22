# macOS Installer — установка узла Convert Mesh

> **Статус: не реализовано как отдельный установщик.** Backend Convert требует Supabase Auth/Storage и PostgreSQL; нативное развёртывание на macOS без Docker не поддерживается. Для локального узла на Mac используйте Linux-установщик (`deployment/install.sh`) в виртуальной машине Linux (Docker Desktop/UTM) либо удалённый VPS. Приватный ключ узла Ed25519 хранится только внутри узла (`MESH_IDENTITY_FILE`, том `convert_mesh_data`). Код launchd-установщика не создан.

## Особенности платформы

- Управление службами через `launchd` (`~/Library/LaunchAgents` для пользовательского режима или `/Library/LaunchDaemons` для системного).
- Конфигурация и данные: `~/Library/Application Support/ConvertMesh/` (или `/usr/local/var/convert-mesh` при системной установке).
- Идентичность узла Ed25519 в файле с правами 0600; приватный ключ не публикуется.
- Компоненты: PostgreSQL (нативный или через контейнер), backend, federation service, LiveKit/TURN — в зависимости от архитектуры (`arm64`/`x86_64`).
- Домашние Mac обычно за NAT: по умолчанию **relay-режим** (только исходящие соединения) с явным статусом доступности; публичный режим — при наличии домена/проброса портов.
- Проверки: архитектура, зависимости (`brew` или встроенные бинарники), порты, место на диске, сеть.
- Те же `install.sh`, `update.sh`, `backup.sh`, `restore.sh`, `status.sh`, `uninstall.sh` определяют ОС и используют launchd вместо systemd.
- Self-check и регистрация в директории — как в Linux-версии.

Реализация запланирована после Stage 1; до этого установка узла на macOS не поддерживается.
