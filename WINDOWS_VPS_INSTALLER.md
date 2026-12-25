# ConvertServerInstaller.exe — Windows VPS Installer

> **Статус: исходник и сборка `ConvertServerInstaller.exe` реализованы; требуется проверка на Windows.** Проект: `installer/windows/ConvertServerInstaller` (.NET 8 WinForms). Умеет: ввод хоста/порта/пользователя/SSH private key/домена/email/IP/пароля администратора, показ host key через `ssh-keyscan`, копирование `deployment/` и `installer/` по `scp`, формирование `deployment/.env` во временном файле, запуск `deployment/install.sh --non-interactive` по SSH с потоковым логом. Пароль администратора передаётся через `.env` на сервере; SSH-аутентификация по ключу (пароль SSH не поддерживается). Сборка: workflow `Windows server installer` или вручную `dotnet publish installer/windows/ConvertServerInstaller -c Release -r win-x64 --self-contained true -p:PublishSingleFile=true`. Resume-журнал и Windows Server-ветка без Docker не реализованы.

## Назначение

Графическое Windows-приложение (WinUI 3 или WPF, .NET 8) для развёртывания серверного узла Convert Mesh на удалённом VPS по SSH, с отображением этапов, процента, логов, ошибок и рекомендаций.

## Входные данные

- IP/домен, SSH-порт (по умолчанию 22), логин.
- Авторизация: **SSH private key предпочтительно**; пароль — только в памяти на время сессии, не сохраняется на диск и не пишется в логи.
- Домен будущего сервера, контактный email для ACME/SSL.
- Целевая ОС (автоопределение): Ubuntu, Debian, совместимые Linux; Windows Server — отдельная ветка.

## Проверки и этапы

1. Соединение и баннер SSH; 2. fingerprint host key: показ SHA256, сверка с введённым/сохранённым значением, отказ при несовпадении; 3. права (sudo/root); 4. ОС и версия; 5–8. CPU, RAM, диск, занятость портов; 9. DNS домена; 10. подготовка окружения; 11–18. пакеты, PostgreSQL, backend, federation service, LiveKit, TURN, reverse proxy, HTTPS; 19. ключи узла; 20. подключение к Convert Mesh; 21–23. проверки федерации, E2EE, звонков; 24. итоговый отчёт.

## Надёжность и безопасность

- Скрипты установки поставляются внутри установщика или подписанного пакета и проверяются по SHA-256; никаких `curl | bash` с публичных URL.
- Секреты не попадают в лог (маскирование, фильтр параметров); приватный ключ узла генерируется на сервере и не пересылается в UI.
- Административные порты (PostgreSQL, LiveKit API, TURN management) не открываются в интернет; наружу — только 443, при необходимости TURN/медиапорты.
- **Resume**: журнал этапов и идемпотентные шаги на сервере (`/var/lib/convert-mesh/install-state.json`), повторный запуск продолжает с незавершённого этапа после переподключения.
- Windows Server: отдельный сценарий (службы Windows, PostgreSQL/backend как службы, без Linux Docker Compose; LiveKit/TURN — только если есть официально поддерживаемая сборка, иначе узел без медиасервиса/через внешний медиасервер).

## Не реализовано / не проверено

- Resume-журнал этапов и продолжение после переподключения.
- Windows Server-ветка без Docker Compose.
- Приёмочная проверка на реальной Windows (сборка в workflow `Windows server installer`).
- Подпись итогового EXE сертификатом владельца.
