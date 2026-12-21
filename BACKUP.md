# Резервное копирование и восстановление

## Что копируется

`deployment/backup.sh` создаёт в `BACKUP_DIR` (по умолчанию `deployment/backups`, можно задать в `.env`):

| Файл | Содержимое |
|---|---|
| `db-YYYYMMDD-HHMMSS.sql.gz` | Полный дамп PostgreSQL (`pg_dump --clean --if-exists`), включая Auth, Storage-метаданные, сообщения, RLS |
| `storage-YYYYMMDD-HHMMSS.tar.gz` | Файлы bucket’ов Supabase Storage (`deployment/volumes/storage`) |
| `env-YYYYMMDD-HHMMSS.env` | Конфигурация и секреты (права `600`) — без неё восстановление невозможно |

Старые копии удаляются через `BACKUP_RETENTION_DAYS` (по умолчанию 14 дней).

## Ручной запуск

```bash
cd /opt/convert/deployment
sudo ./backup.sh
```

Cron `/etc/cron.d/convert-backup` запускает копирование ежедневно в 03:30. Лог: `deployment/backups/backup.log`.

## Рекомендации для продакшена

- Храните копии вне сервера: `rclone`, `restic`, S3-совместимое хранилище или другой VPS.
- Шифруйте внешние копии (`age`, `gpg` или шифрование бакета).
- Проверяйте восстановление не реже раза в месяц на тестовом стенде.
- Ограничьте доступ к каталогу копий (`chmod 700`).
- Файл `env-*.env` содержит секреты — не пересылайте его в открытом виде.

Пример внешнего копирования (добавьте в cron):

```bash
rsync -a --delete /opt/convert/deployment/backups/ backup@backup-host:/srv/convert-backups/
```

## Восстановление

```bash
cd /opt/convert/deployment
sudo ./restore.sh                                  # последняя копия
sudo ./restore.sh /var/backups/convert/db-20261221-033000.sql.gz
```

Скрипт:

1. Просит ввести `RESTORE` (или используйте `--yes` в автоматизации).
2. Останавливает сервисы, использующие БД, кроме `db`.
3. Восстанавливает PostgreSQL и распаковывает Storage.
4. Поднимает сервисы, ждёт Supabase Auth и backend.
5. Проверяет bucket `convert-media`.

Если в дампе нет расширений/ролей, создаваемых Supabase при первом старте, они уже присутствуют в целевом томе `volumes/db/data`. Для восстановления на **чистом** сервере сначала выполните `install.sh` (создаст кластер и роли), затем `restore.sh`.

## Проверка восстановления на чистом стенде

1. Разверните тестовый VPS и запустите `install.sh`.
2. Скопируйте туда `db-*`, `storage-*` и `env-*`.
3. Остановите контейнеры и замените `deployment/.env` копией `env-*` (права `600`).
4. Выполните `sudo ./restore.sh <db-файл> --yes`.
5. Проверьте: `status.sh`, вход старым пользователем, историю чатов, скачивание файла, звонок.
6. Только после успешной проверки считайте резервную копию валидной.

## Аварийное восстановление без скрипта

```bash
docker compose -p convert --env-file .env \
  -f docker-compose.base.yml -f docker-compose.convert.yml stop backend web auth rest realtime storage api-gw
gunzip -c db-....sql.gz | docker compose ... exec -T db psql -U postgres -d postgres
docker compose ... up -d
```
