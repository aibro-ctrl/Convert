# Convert Mesh — универсальная установка и федеративная инфраструктура

> **Статус: ядро Convert Mesh, федеративная доставка, E2EE, установщики и hot-standby реализованы.** Часть установщиков требует приёмочной проверки на целевых ОС (Windows/macOS). Матрица ниже отражает фактическое состояние; нереализованное собрано в конце.

## Что есть в репозитории

- Kotlin/Ktor backend (`backend/`) с PostgreSQL, Flyway, RLS, REST/realtime, LiveKit-токенами, федерацией, gateway и встроенным `DevServer`.
- Web (React/Vite), Android/Desktop (Compose Multiplatform), общий слой (`shared/`).
- E2EE `convert.e2ee.v1` для переписок, вложений и ключей звонков (Web/Compose); независимый аудит не проводился.
- Convert Mesh: идентичность узла Ed25519, подписанные записи директории, health-пробы, `/sync`, gateway HTTP/WebSocket/LiveKit, федеративные конверты, федеративные личные чаты и группы, федеративные друзья, trust anchors/allow-list.
- Hot-standby: потоковая реплика PostgreSQL, синхронная репликация, self-fencing, auto-promote, `scripts/hot-standby.sh recover`.
- Установка узла: `deployment/install.sh` (Linux, Docker Compose + Supabase + LiveKit + Caddy + TURN), `installer/linux/install.sh`, `installer/macos/install.sh` (Lima), Windows-служба WinSW, `ConvertServerInstaller.exe` (.NET 8 WinForms).
- Нативные функции комнаты: игры по правилам бота (анаграммы, викторина, крокодил), тамагочи, гороскоп, дни рождения, капча, Тайный Санта; полное отключение помощника.
- Обновления приложений: `/api/v1/app/updates`, Web-баннер по `/version.json`, Compose-диалог обновления.

## Матрица готовности

| Требование | Статус |
|---|---|
| Windows Desktop Installer (MSI/EXE) | Реализован в Compose/GitHub Actions; локально на Windows не проверялся |
| Windows Service, автозапуск, восстановление | Реализовано скриптами WinSW (`installer/windows/*`); требуется проверка на реальной Windows |
| Windows VPS Installer (`ConvertServerInstaller.exe`) | Исходник и сборка реализованы; требуется проверка на Windows; resume-журнала нет |
| Linux установщик узла | Реализован (`deployment/install.sh`, `installer/linux/install.sh`) |
| macOS установщик узла | Реализован через Lima VM; требуется проверка на macOS; launchd-варианта нет |
| Идентичность узла, подписанные записи директории, health | Реализовано (backend/shared/Web, тесты) |
| Федерация (доставка, retry, replay protection, общие чаты/группы) | Реализовано (подписанные конверты, outbox, дедупликация, медиа-релей) |
| Global Server Directory, geo-routing, failover | Реализовано: выбор сервера, `/sync`, gateway HTTP/WS/LiveKit, hot-standby |
| E2EE переписок и групп | Реализовано (`convert.e2ee.v1`), независимый аудит не проводился |
| Шифрование вложений на клиенте | Реализовано AES-256-GCM, ключ внутри E2EE-конверта |
| E2EE звонков через SFU | Реализовано через LiveKit E2EE Worker и wrapped call key; автотестов перехвата нет |
| Админ-панель сервера | Базовая: «Настройки → Администрирование → Узел и федерация» |
| Автотесты федерации/E2EE/установщиков | Федерация/E2EE/mesh покрыты тестами; установщики — только синтаксис/сборка |

## Не реализовано / не проверено

- Независимый криптоаудит E2EE; safety number/QR и key transparency.
- Потоковое шифрование вложений чанками, отмена/докачка загрузки.
- Windows Server-ветка установщика без Docker; resume-журнал этапов `ConvertServerInstaller`.
- Нативный macOS-узел с launchd (сейчас Lima VM).
- GUI-интеграция «мессенджер + серверный узел» в один Windows-установщик.
- Приёмочная проверка Windows-службы, MSI/EXE, Lima-установщика на целевых ОС.
- Мгновенный авто-failback после hot-standby (есть плановый `recover`).

## Правила

- Не заменять E2EE обычным TLS и не называть транспортное шифрование сквозным.
- Приватные ключи пользователей не покидают устройства (кроме явно зашифрованного бэкапа).
- Функция считается готовой после автотестов и ручной проверки на целевой платформе.
