# Blind-llm

English description: [below](#english).

Универсальный прозрачный прокси для LLM с моделью Bring Your Own Key (BYOK).
Приложение не хранит адреса провайдеров и их API-ключи: клиент сам указывает хост
провайдера в пути запроса и передаёт свои заголовки авторизации. Прокси заменяет
чувствительные данные на плейсхолдеры вида `{{REPLACED_1}}` перед отправкой в LLM
и восстанавливает исходные значения в ответе.

Написан на Java 25 / Spring Boot 4.2. Правила замены читаются один раз при старте
из внешнего UTF-8-файла и хранятся в памяти. Базы данных и SQLite больше нет.

## Зачем это нужно

Бесплатные и сторонние LLM API могут логировать и анализировать запросы. Blind-llm
позволяет отправлять им обезличенный текст, а исходные имена, email, телефоны,
номера карт и другие данные возвращать только клиенту.

Прокси не привязан к одному провайдеру и не требует настройки `UPSTREAM_BASE_URL`
или `UPSTREAM_API_KEY`. Один экземпляр может проксировать OpenAI, Anthropic, Gemini,
OpenRouter, локальные Ollama/vLLM и любой другой HTTP API.

## Маршрутизация

Формат запроса:

```text
http://<proxy-host>:8080/<target-host>/<endpoint-path>[?query]
```

Прокси открывает:

```text
https://<target-host>/<endpoint-path>[?query]
```

Примеры:

| Запрос к прокси | Куда уходит |
| --- | --- |
| `POST /api.openai.com/v1/chat/completions` | `https://api.openai.com/v1/chat/completions` |
| `POST /api.anthropic.com/v1/messages` | `https://api.anthropic.com/v1/messages` |
| `POST /generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent` | `https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent` |
| `POST /openrouter.ai/api/v1/chat/completions` | `https://openrouter.ai/api/v1/chat/completions` |
| `POST /localhost:11434/api/chat` | `http://localhost:11434/api/chat` |

Для публичных хостов используется HTTPS, для `localhost` и `127.0.0.1` — HTTP.
Первый сегмент пути должен быть корректным именем хоста с точкой либо
`localhost`/`127.0.0.1`; иначе возвращается `400`.

Если клиент указал в качестве base URL только хост провайдера, прокси добавляет
стандартный префикс API:

| Хост | Добавляемый префикс |
| --- | --- |
| `api.openai.com` | `/v1` |
| `api.anthropic.com` | `/v1` |
| `generativelanguage.googleapis.com` | `/v1beta/openai` |
| `openrouter.ai` | `/api/v1` |

Например, `POST /generativelanguage.googleapis.com/chat/completions` уйдёт на
`https://generativelanguage.googleapis.com/v1beta/openai/chat/completions`.
Уже версионированные пути, такие как `/v1/...`, `/v1beta/...` или
`/v1beta/openai/...`, не переписываются, поэтому нативный Gemini API продолжает
работать.

Все заголовки клиента (`Authorization`, `x-api-key`, `x-goog-api-key`,
`anthropic-version` и другие) и query-параметры (`?key=...`, `?trace=1`)
передаются наверх без изменений. Ключи провайдеров остаются у клиента.

## Правила замены

Путь к файлу правил задаётся переменной `RULES_FILE_PATH` (обязательна).
Файл читается один раз при запуске; чтобы применить изменения, перезапустите
приложение.

Формат — одна запись на строку, UTF-8:

```text
# Комментарии и пустые строки игнорируются.

Иван Петров
Мария Сидорова
ivan.petrov@example.com
4111 1111 1111 1111
+7 999 123-45-67 = {{PHONE_1}}
```

- N-я активная строка по умолчанию заменяется на `{{REPLACED_N}}`.
- Явную замену можно задать после разделителя ` = `:
  `источник = замена`.
- Совпадения буквальные, с учётом регистра.
- Если источник начинается или заканчивается буквой/цифрой, он не матчится
  внутри более длинного слова (`Иван` не заменит `Иванов`).
- Если один источник является началом другого (`Иван` и `Иван Петров`),
  выбирается более длинный.
- Уже существующие плейсхолдеры вида `{{...}}` повторно не заменяются.
- Дубликаты источников и замен, а также ситуация, когда замена совпадает с
  источником, отклоняются при старте.
- Если `RULES_FILE_PATH` не задан, файл не найден или в нём нет активных правил,
  приложение не стартует и пишет понятную ошибку.

Добавляйте каждую словоформу, которую нужно скрыть, отдельной строкой. Например,
для русских ФИО имеет смысл перечислить именительный, родительный и другие падежи.

Пример файла: [`rules.example.txt`](rules.example.txt).

Проверить загруженные правила можно через `GET /api/rules`; изменить их через API
нельзя — единственный источник истины это файл.

## Запрещённые файлы и папки

Прокси может запрещать LLM доступ к выбранным файлам и папкам. Путь к файлу
правил задаётся `DENIED_PATHS_FILE_PATH` (необязательна). Файл читается один раз
при старте, UTF-8, правила хранятся в памяти. Если переменная не задана, проверка
выключена; если задана, но файла нет — приложение не стартует.

Формат — одна glob-строка на правило:

```text
**/secrets/**
/app/private/**
C:/keys/**
**/.env
**/.env.*
**/*.pem
**/id_rsa
```

- `/**` в конце означает папку (сама папка и всё внутри), остальные шаблоны —
  файлы. Полный путь к конкретному файлу можно указать как есть:
  `/opt/app/data/private.key` или `C:/Users/Alice/.ssh/id_rsa` — он заблокирует
  именно этот файл, но не соседние. Чтобы закрыть всю папку, добавьте `/**`.
- `**` пересекает границы папок, `*` и `?` — нет.
- Пути с пробелами распознаются в JSON-значении целиком, а в тексте или
  shell-команде — если путь взят в кавычки: `cat "/opt/My App/secret.key"`.
- Проверяются аргументы tool-вызовов в ответах OpenAI, Anthropic, Gemini и
  Responses API. Если вызов ссылается на запрещённый путь, сам вызов удаляется
  из ответа: для OpenAI `finish_reason` становится `stop`, для Anthropic
  `stop_reason` — `end_turn`, чтобы клиент не ждал вызова, которого нет.
  Обычный текст ответа не проверяется, поэтому модель может написать «у меня
  нет доступа к .env». Проверку ответов можно выключить через
  `DENIED_PATHS_CHECK_TOOL_CALLS=false`.
- В запросах от клиента запрещённые пути и команды заменяются на `[REDACTED]`
  после разбора JSON: в тексте сообщений, системных инструкциях и аргументах
  tool-вызовов. Запрос при этом не отклоняется, а JSON остаётся валидным. Поэтому
  история с упоминанием `.env`, например в выводе `ls -la`, не блокирует
  следующий ход: запрещённый путь просто не уходит провайдеру. Текстовые тела
  запросов очищаются так же.
- Совпадение проверяется после нормализации: `\/`, `\\` и `\` считаются
  разделителями, `%2f`, `%5c`, `%2e` декодируются, `//` схлопываются, а `.` и
  `..` разрешаются. Поэтому `src/../secrets/a.txt` и `C:\keys\a.pem` распознаются.
- Обычное слово без слэшей не блокируется: «keep my secrets safe» разрешено.
  Границы сегментов строгие: `my_secrets/a.txt` не попадает под `**/secrets/**`.
  При этом значение или ключ в аргументах tool-вызова, целиком равный имени
  папки, считается запрещённым: `{"directory": "secrets"}`.
- HTTP 403 для запрещённых путей не используется: запросы очищаются, а
  небезопасные tool-вызовы удаляются из ответа. Сам путь не попадает ни в лог,
  ни в ответ.

| Переменная | По умолчанию | Назначение |
| --- | --- | --- |
| `DENIED_PATHS_FILE_PATH` | пусто | UTF-8-файл правил; пусто — проверка выключена |
| `DENIED_PATHS_CASE_SENSITIVE` | `false` | Учитывать регистр при матчинге |
| `DENIED_PATHS_CHECK_TOOL_CALLS` | `true` | Удалять небезопасные tool-вызовы из ответов |

Пример файла: [`denied-paths.example.txt`](denied-paths.example.txt).

## Требования

- JDK 25. Gradle toolchain настроен на Java 25; при наличии сети Gradle скачает JDK
  через foojay. Без сети установите JDK 25 локально, например в `~/.jdks`.
- Отдельный Gradle не нужен: используется wrapper (Gradle 9.9.3).

## Запуск

```bash
cp rules.example.txt rules.txt
# отредактируйте rules.txt под свои данные

export RULES_FILE_PATH="$PWD/rules.txt"
./gradlew test
./gradlew bootRun
```

Приложение слушает `http://localhost:8080`.

Можно использовать `.env` (Spring Boot не читает его автоматически):

```bash
cp .env.example .env
set -a; . ./.env; set +a
./gradlew bootRun
```

## Примеры запросов

### OpenAI (curl)

```bash
curl -s http://localhost:8080/api.openai.com/v1/chat/completions \
  -H 'Content-Type: application/json' \
  -H "Authorization: Bearer $OPENAI_API_KEY" \
  -d '{
    "model": "gpt-4o-mini",
    "messages": [
      {"role": "user", "content": "Меня зовут Иван Петров, email ivan.petrov@example.com. Подтверди получение."}
    ]
  }'
```

Наверх уйдёт текст с `{{REPLACED_1}}` и `{{REPLACED_3}}` (номера зависят от файла
правил), клиент получит ответ с исходными значениями.

### OpenAI SDK

```python
from openai import OpenAI

client = OpenAI(
    base_url="http://localhost:8080/api.openai.com/v1",
    api_key="sk-...",  # ключ клиента, прокси его не хранит
)

response = client.chat.completions.create(
    model="gpt-4o-mini",
    messages=[{"role": "user", "content": "Меня зовут Иван Петров."}],
)
print(response.choices[0].message.content)
```

Тот же приём работает с любым OpenAI-совместимым SDK: в `base_url` добавьте
`/<host>/<api-prefix>`, например `http://localhost:8080/openrouter.ai/api/v1`.

### Anthropic

```bash
curl -s http://localhost:8080/api.anthropic.com/v1/messages \
  -H 'Content-Type: application/json' \
  -H "x-api-key: $ANTHROPIC_API_KEY" \
  -H 'anthropic-version: 2023-06-01' \
  -d '{
    "model": "claude-3-5-sonnet-latest",
    "max_tokens": 256,
    "messages": [
      {"role": "user", "content": "Меня зовут Иван Петров, email ivan.petrov@example.com."}
    ]
  }'
```

### Gemini

Ключ можно передать заголовком `x-goog-api-key` или query-параметром `key`.
Прокси не логирует query-строку, поэтому ключ не попадёт в access-логи.

```bash
curl -s "http://localhost:8080/generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent" \
  -H 'Content-Type: application/json' \
  -H "x-goog-api-key: $GEMINI_API_KEY" \
  -d '{
    "contents": [
      {"parts": [{"text": "Меня зовут Иван Петров, email ivan.petrov@example.com."}]}
    ]
  }'
```

Вариант с ключом в query:

```bash
curl -s "http://localhost:8080/generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent?key=$GEMINI_API_KEY" \
  -H 'Content-Type: application/json' \
  -d '{}'
```

## Поддерживаемые ответы

- JSON: строковые значения обходятся рекурсивно, включая вложенные объекты,
  массивы, `tool_calls` и `function_call.arguments`, в том числе JSON внутри строки.
- `text/event-stream`: если upstream всё же вернул SSE, тело обрабатывается
  целиком без построчного разбора.
- NDJSON/JSONL: тело ответа обрабатывается целиком.
- Остальные текстовые ответы: замена выполняется по всему телу.
- Бинарные ответы проходят без изменений.

Стриминг отключён на уровне прокси. Если в JSON-запросе есть поле `stream`, оно
принудительно заменяется на `false`, а `stream_options` удаляется. Поэтому
провайдер всегда возвращает один полный JSON-ответ. Ответ upstream читается
полностью, восстанавливается и возвращается клиенту **одним телом**; построчной
передачи и incremental flush нет.

Если клиент просил streaming, полный JSON-ответ упаковывается в **одно** SSE-
событие с `delta` и завершается `data: [DONE]`. Это нужно для OpenAI-совместимых
клиентов (например, OpenCode/OpenChamber): они всегда запрашивают SSE и иначе
показывают пустой ответ. Текст, reasoning и `tool_calls` сохраняются, так что
инструменты работают. Клиент получает весь ответ сразу, а не по токенам.
Если клиент не просил streaming, ему возвращается обычный JSON.

Сжатие (`Accept-Encoding`) принудительно отключено, иначе замены были бы скрыты
внутри gzip.

## API самого прокси

| Метод | Путь | Назначение |
| --- | --- | --- |
| `GET` | `/api/health` | Статус, число загруженных правил, путь к файлу |
| `GET` | `/api/version` | Версия приложения |
| `GET` | `/api/rules` | Загруженные правила (только чтение) |
| `GET` | `/<host>/<base>/api/tags` | Ollama-совместимый список моделей |
| `POST` | `/<host>/<base>/api/show` | Ollama-совместимые метаданные модели |
| `GET` | `/<host>/<base>/api/version`, `/api/ps` | Ollama-совместимые служебные ответы |

Пути `/api/**` зарезервированы за самим прокси. Хост провайдера не может быть
`api`, поэтому конфликта с прозрачной маршрутизацией нет.

### Ollama-совместимые клиенты

Некоторые клиенты (OpenChamber/OpenCode) при выборе типа провайдера `ollama`
добавляют к base URL служебные пути `/api/tags`, `/api/show`, `/api/version` и
`/api/ps`. У облачных провайдеров таких endpoint'ов нет, поэтому прокси отвечает
на них сам:

- `GET /<host>/<base>/api/tags` — запрашивает `<base>/models` с теми же
  заголовками и отдаёт список моделей в формате Ollama;
- `POST /<host>/<base>/api/show` — минимальные метаданные модели, включая
  `general.context_length`;
- `GET /<host>/<base>/api/version` и `/api/ps` — локальные совместимые ответы.

Для `localhost` и `127.0.0.1` эти пути не перехватываются: запрос уходит в
настоящий Ollama.

Если в логах видно `GET /generativelanguage.googleapis.com/v1beta/openai/api/tags`,
это не ошибка определения пути: клиент действительно опрашивает Ollama-endpoint.
Прокси теперь отвечает на него, но правильнее выбрать в клиенте
OpenAI-совместимый тип провайдера, а не `ollama`.

## Переменные окружения

| Переменная | Обязательна | Назначение |
| --- | --- | --- |
| `RULES_FILE_PATH` | да | Путь к UTF-8-файлу правил замены |
| `DENIED_PATHS_FILE_PATH` | нет | UTF-8-файл запрещённых путей; пусто — проверка выключена |
| `DENIED_PATHS_CASE_SENSITIVE` | нет | Учитывать регистр при матчинге, по умолчанию `false` |
| `DENIED_PATHS_CHECK_TOOL_CALLS` | нет | Удалять небезопасные tool-вызовы из ответов, по умолчанию `true` |
| `SERVER_PORT` | нет | Порт прокси, по умолчанию `8080` |
| `REQUEST_LOGGING_ENABLED` | нет | Включает access-лог запросов, по умолчанию `true` |
| `JAVA_OPTS` | нет | Дополнительные JVM-опции в Docker-образе |

Провайдеры и их ключи больше не настраиваются на стороне прокси.

## Docker

### Быстрый старт в Docker (`start.sh`)

Скрипт сначала предлагает выбрать язык интерфейса (русский/английский), затем
собирает образ локально, спрашивает путь к файлу правил анонимизации,
необязательному файлу запретов и настройку логирования, создаёт
`docker-compose.yml` и запускает контейнер. После успешного запуска он удаляет
из каталога всё, кроме `README.md` и `docker-compose.yml`: исходники, `.git`,
`Dockerfile` и сам `start.sh`. Запускайте установку в отдельной копии
репозитория, а не в рабочем клоне, который нужно сохранить.

```bash
git clone https://github.com/A192747/Blind-LLM.git blind-llm && cd blind-llm && chmod +x start.sh && ./start.sh
```

Нужен запущенный Docker с плагином Docker Compose v2. Файлы правил и запретов
должны лежать **вне** каталога проекта, потому что после установки каталог
очищается; в `docker-compose.yml` записываются их абсолютные пути.

Готовый `docker-compose.yml` использует только `image: blind-llm:local`
(без `build:`) и не зависит от `.env`, поэтому последующие
`docker compose restart`, `up -d` и `down` работают без исходников и
`Dockerfile`.

### Сборка вручную

```bash
docker build -t blind-llm .

docker run --rm -p 8080:8080 \
  -e RULES_FILE_PATH=/config/rules.txt \
  -v "$PWD/rules.txt:/config/rules.txt:ro" \
  blind-llm
```

Образ собирается в два этапа: JDK 25 для `bootJar` и JRE 25 для запуска. Тесты
запускает CI, приложение работает от непривилегированного пользователя. Файл
правил монтируется только для чтения. Без него контейнер намеренно не стартует,
чтобы PII не утекли из-за забытой конфигурации.

Чтобы включить запрет путей, создайте свой файл правил и смонтируйте его
(без `DENIED_PATHS_FILE_PATH` проверка выключена):

```bash
cat > my-denied-paths.txt <<'EOF'
# Папки: сама папка и всё внутри
**/secrets/**
/app/private/**
C:/keys/**

# Конкретный файл по полному пути
/opt/app/data/private.key
C:/Users/Alice/.ssh/id_rsa

# Файлы по имени
**/.env
**/*.pem
EOF

docker run --rm -p 8080:8080 \
  -e RULES_FILE_PATH=/config/rules.txt \
  -v "$PWD/rules.txt:/config/rules.txt:ro" \
  -e DENIED_PATHS_FILE_PATH=/config/my-denied-paths.txt \
  -v "$PWD/my-denied-paths.txt:/config/my-denied-paths.txt:ro" \
  blind-llm
```

Файл монтируется только для чтения и перечитывается при старте контейнера, так
что после правки правил перезапустите контейнер. Имя файла может быть любым:
важна пара `DENIED_PATHS_FILE_PATH` (путь внутри контейнера) и `-v`.

Логи пишутся в stdout:

```bash
docker logs -f --tail=200 blind-llm
```

Access-лог выключен по умолчанию. Включите его флагом
`REQUEST_LOGGING_ENABLED=true` (или `--proxy.request-logging.enabled=true`).
Лог содержит метод, путь, статус и длительность, но не тело запроса, не заголовки
и не query-строку. Если хотя бы одно правило заменило текст в запросе, в конце
строки добавляется `Edited`:

```text
HTTP POST /api.openai.com/v1/chat/completions -> 200 (123 ms) Edited
HTTP GET /api/health -> 200 (1 ms)
```

### Расширенное логирование (DEBUG)

Чтобы видеть, какой запрос пришёл и какой ушёл на провайдера, включите DEBUG для
`com.app.blindllm`:

```bash
java -jar blind-llm.jar --logging.level.com.app.blindllm=DEBUG
# или
LOGGING_LEVEL_COM_APP_BLINDLM=DEBUG java -jar blind-llm.jar
```

На уровне DEBUG прокси печатает входящий запрос с исходным телом (до замен) и
исходящий запрос с телом после замен:

```text
DEBUG ... ProxyController : Incoming request POST /api.openai.com/v1/chat/completions contentType=application/json headers=[authorization, content-type, host, user-agent]
body (87 bytes):
{"model":"gpt-4o-mini","messages":[{"role":"user","content":"Иван Петров"}]}
DEBUG ... ProxyController : Outgoing request POST https://api.openai.com/v1/chat/completions contentType=application/json headers=[accept, authorization, content-type]
body (89 bytes):
{"model":"gpt-4o-mini","messages":[{"role":"user","content":"{{REPLACED_1}}"}]}
```

Тела печатаются только для текстовых и JSON-запросов, обрезаются до 8 КиБ, а
вместо бинарных данных выводится только размер. Значения заголовков и
query-строка не логируются никогда: в них могут быть ключи провайдера.

> DEBUG-логи содержат PII из исходного запроса (имена, адреса, телефоны) и
> восстановленные данные в ответах. Включайте их только локально и не собирайте
> такие логи на постоянном стенде.

## Безопасность

Прокси по своей природе является открытым релеем: любой, кто до него дотянется,
может отправить запрос на произвольный хост. Это также поверхность для SSRF.
Запускайте его только локально либо за reverse proxy с аутентификацией и
сетевыми ограничениями. Не публикуйте порт в интернет.

- Прокси не хранит ключи, но видит их в заголовках и query-строке. Не включайте
  логирование заголовков и query на уровне reverse proxy.
- `GET /api/rules` показывает источники правил, то есть содержит PII. Не отдавайте
  этот endpoint наружу.
- Файл правил содержит чувствительные данные. Не коммитьте `rules.txt`; он уже
  добавлен в `.gitignore`.
- Ответы буферизуются, поэтому очень большие ответы занимают память.

## CI

`.github/workflows/ci.yml` на push в `main`/`master`, pull request и вручную:

- собирает проект и запускает все тесты (`./gradlew build`);
- сохраняет отчёты тестов как artifact;
- собирает Docker-образ, монтирует тестовый файл правил и проверяет, что контейнер
  отвечает на `/api/rules` и `/api/health`.

## Тесты

```bash
./gradlew test
```

Покрыты загрузка и валидация файла правил, матчинг и восстановление, JSON/SSE,
проксирование путей, заголовков и query-параметров, а также локальные endpoints.

## English

**Blind-llm** is a universal, transparent LLM proxy with Bring Your Own Key
(BYOK) built on Java 25 and Spring Boot 4.2. It stores neither provider URLs nor
provider API keys. The client names the target host in the request path and
passes its own credentials. The proxy replaces sensitive values with
`{{REPLACED_N}}` placeholders before forwarding a request and restores the
originals in the response.

Replacement rules are read once at startup from an external UTF-8 file and kept
in memory. There is no database and no SQLite storage.

### Why

Third-party and free LLM APIs may log or analyze requests. Blind-llm sends them
anonymized text while the client still receives the real names, emails, phone
numbers, card numbers and other values.

One instance can proxy OpenAI, Anthropic, Gemini, OpenRouter, local Ollama/vLLM
and any other HTTP API. No `UPSTREAM_BASE_URL` or `UPSTREAM_API_KEY` is needed.

### Routing

```text
http://<proxy-host>:8080/<target-host>/<endpoint-path>[?query]
```

is forwarded to:

```text
https://<target-host>/<endpoint-path>[?query]
```

Examples:

| Proxy request | Forwarded to |
| --- | --- |
| `POST /api.openai.com/v1/chat/completions` | `https://api.openai.com/v1/chat/completions` |
| `POST /api.anthropic.com/v1/messages` | `https://api.anthropic.com/v1/messages` |
| `POST /generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent` | `https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent` |
| `POST /openrouter.ai/api/v1/chat/completions` | `https://openrouter.ai/api/v1/chat/completions` |
| `POST /localhost:11434/api/chat` | `http://localhost:11434/api/chat` |

Public hosts use HTTPS; `localhost` and `127.0.0.1` use HTTP. The first path
segment must be a valid hostname containing a dot, or `localhost`/`127.0.0.1`;
otherwise the proxy returns `400`.

When a client provides only the provider host as its base URL, the proxy adds the
standard API prefix:

| Host | Added prefix |
| --- | --- |
| `api.openai.com` | `/v1` |
| `api.anthropic.com` | `/v1` |
| `generativelanguage.googleapis.com` | `/v1beta/openai` |
| `openrouter.ai` | `/api/v1` |

For example, `POST /generativelanguage.googleapis.com/chat/completions` is sent to
`https://generativelanguage.googleapis.com/v1beta/openai/chat/completions`.
Already versioned paths such as `/v1/...`, `/v1beta/...` or
`/v1beta/openai/...` are left untouched, so the native Gemini API keeps working.

All client headers (`Authorization`, `x-api-key`, `x-goog-api-key`,
`anthropic-version`, ...) and query parameters (`?key=...`, `?trace=1`) are
forwarded unchanged. Provider keys stay on the client side.

### Rules file

`RULES_FILE_PATH` (required) points to a UTF-8 file that is read once at startup.
Restart the application to apply changes.

```text
# Comments and blank lines are ignored.

Ivan Petrov
Maria Sidorova
ivan.petrov@example.com
4111 1111 1111 1111
+7 999 123-45-67 = {{PHONE_1}}
```

- The Nth active line defaults to `{{REPLACED_N}}`.
- An explicit replacement can be set after ` = `: `source = replacement`.
- Matching is literal and case-sensitive.
- Word boundaries are applied when a source starts or ends with a letter/digit, so
  `Иван` does not match inside `Иванов`.
- When one source is a prefix of another (`Иван` and `Иван Петров`), the longer
  one wins.
- Existing `{{...}}` placeholders are never rewritten.
- Duplicate sources, duplicate replacements and a replacement that is also a
  source are rejected at startup.
- If `RULES_FILE_PATH` is unset, the file is missing/unreadable, or it contains no
  active rules, the application fails to start with a clear message.

Add every spelling or inflection you want to hide as its own line. See
[`rules.example.txt`](rules.example.txt).

`GET /api/rules` returns the loaded rules. There are no mutation endpoints: the
file is the single source of truth.

### Denied files and directories

The proxy can block LLM access to selected files and directories. The rules file
path comes from `DENIED_PATHS_FILE_PATH` (optional). The UTF-8 file is read once
at startup and kept in memory. An unset variable disables the check; a configured
but missing file makes the application fail to start.

One glob per line:

```text
**/secrets/**
/app/private/**
C:/keys/**
**/.env
**/.env.*
**/*.pem
**/id_rsa
```

- A trailing `/**` describes a directory (the directory itself and everything
  below it); every other pattern describes a file. A full path to one file can
  be written as is: `/opt/app/data/private.key` or
  `C:/Users/Alice/.ssh/id_rsa` blocks exactly that file, not its neighbours.
  Add `/**` to cover a whole directory.
- `**` crosses directory boundaries, `*` and `?` do not.
- Paths with spaces are matched as one JSON value, or in text/shell commands when
  quoted: `cat "/opt/My App/secret.key"`.
- Tool-call arguments in OpenAI, Anthropic, Gemini and Responses API responses
  are checked. If a call references a denied path, the call itself is removed
  from the response: OpenAI `finish_reason` becomes `stop`, Anthropic
  `stop_reason` becomes `end_turn`, so a client does not wait for a call that
  will never arrive. Ordinary assistant text is not inspected, so the model may
  say it cannot access `.env`. Disable response checks with
  `DENIED_PATHS_CHECK_TOOL_CALLS=false`.
- In a client request, denied paths and commands are replaced with `[REDACTED]`
  after JSON parsing: in message text, system instructions and tool-call
  arguments. The request is not rejected and the JSON stays valid. A history
  that mentions `.env`, for example in an `ls -la` listing, therefore does not
  block the next turn: the denied path simply never reaches the provider.
  Plain-text request bodies are scrubbed the same way.
- Candidates are normalized first: `\/`, `\\` and `\` are separators,
  `%2f`, `%5c` and `%2e` are decoded, repeated slashes collapse, and `.`/`..`
  are resolved. `src/../secrets/a.txt` and `C:\keys\a.pem` are recognized.
- A plain word without a slash is allowed: "keep my secrets safe" is fine.
  Segment boundaries are strict: `my_secrets/a.txt` does not match
  `**/secrets/**`. A tool-argument value or key that is exactly a directory name
  is treated as denied, for example `{"directory": "secrets"}`.
- HTTP 403 is not used for denied paths: requests are scrubbed and unsafe
  tool calls are removed from responses. The path is not written to logs or the
  response.

| Variable | Default | Purpose |
| --- | --- | --- |
| `DENIED_PATHS_FILE_PATH` | empty | UTF-8 rules file; empty disables the check |
| `DENIED_PATHS_CASE_SENSITIVE` | `false` | Match letter case exactly |
| `DENIED_PATHS_CHECK_TOOL_CALLS` | `true` | Remove unsafe tool calls from responses |

Example: [`denied-paths.example.txt`](denied-paths.example.txt).

### Requirements

- JDK 25. The Gradle toolchain targets Java 25 and can download it through foojay
  when network access is available. Otherwise install JDK 25 locally (for example
  under `~/.jdks`).
- No separate Gradle installation: the wrapper (Gradle 9.9.3) is included.

### Quick start

```bash
cp rules.example.txt rules.txt
# edit rules.txt for your data

export RULES_FILE_PATH="$PWD/rules.txt"
./gradlew test
./gradlew bootRun
```

The application listens on `http://localhost:8080`.

An example `.env` is provided (Spring Boot does not load it automatically):

```bash
cp .env.example .env
set -a; . ./.env; set +a
./gradlew bootRun
```

### Request examples

#### OpenAI (curl)

```bash
curl -s http://localhost:8080/api.openai.com/v1/chat/completions \
  -H 'Content-Type: application/json' \
  -H "Authorization: Bearer $OPENAI_API_KEY" \
  -d '{
    "model": "gpt-4o-mini",
    "messages": [
      {"role": "user", "content": "My name is Ivan Petrov, email ivan.petrov@example.com."}
    ]
  }'
```

The upstream receives placeholders such as `{{REPLACED_1}}`; the client receives
the restored text.

#### OpenAI SDK

```python
from openai import OpenAI

client = OpenAI(
    base_url="http://localhost:8080/api.openai.com/v1",
    api_key="sk-...",  # client key; the proxy never stores it
)

response = client.chat.completions.create(
    model="gpt-4o-mini",
    messages=[{"role": "user", "content": "My name is Ivan Petrov."}],
)
print(response.choices[0].message.content)
```

The same approach works with any OpenAI-compatible SDK: put
`/<host>/<api-prefix>` into `base_url`, for example
`http://localhost:8080/openrouter.ai/api/v1`.

#### Anthropic

```bash
curl -s http://localhost:8080/api.anthropic.com/v1/messages \
  -H 'Content-Type: application/json' \
  -H "x-api-key: $ANTHROPIC_API_KEY" \
  -H 'anthropic-version: 2023-06-01' \
  -d '{
    "model": "claude-3-5-sonnet-latest",
    "max_tokens": 256,
    "messages": [
      {"role": "user", "content": "My name is Ivan Petrov, email ivan.petrov@example.com."}
    ]
  }'
```

#### Gemini

The key can be sent as `x-goog-api-key` or as the `key` query parameter. The proxy
does not log query strings, so the key does not end up in access logs.

```bash
curl -s "http://localhost:8080/generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent" \
  -H 'Content-Type: application/json' \
  -H "x-goog-api-key: $GEMINI_API_KEY" \
  -d '{
    "contents": [
      {"parts": [{"text": "My name is Ivan Petrov, email ivan.petrov@example.com."}]}
    ]
  }'
```

With the key in the query string:

```bash
curl -s "http://localhost:8080/generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent?key=$GEMINI_API_KEY" \
  -H 'Content-Type: application/json' \
  -d '{}'
```

### Response handling

- JSON: string values are traversed recursively, including nested objects,
  arrays, `tool_calls` and `function_call.arguments`, even when the arguments are
  JSON encoded as a string.
- `text/event-stream`: if the upstream still returns SSE, the whole body is
  processed at once without a line-by-line pass.
- NDJSON/JSONL: the whole response body is processed at once.
- Other text responses: replacement is applied to the whole body.
- Binary responses pass through untouched.

Streaming is disabled at the proxy level. When a JSON request contains a
`stream` field, it is forced to `false` and `stream_options` is removed, so the
provider always returns one complete JSON response. The upstream response is read
completely, restored, and returned to the client as **one body**; there is no
line-by-line relay and no incremental flush.

When the client asked for streaming, the complete JSON response is wrapped in
**one** SSE event with `delta` and terminated by `data: [DONE]`. This is required
for OpenAI-compatible clients (for example OpenCode/OpenChamber): they always
request SSE and otherwise render an empty answer. Text, reasoning and
`tool_calls` are preserved, so tools keep working. The client receives the whole
answer at once rather than token by token. Clients that did not request
streaming receive plain JSON.

Compression (`Accept-Encoding`) is forced off; otherwise replacements would be
hidden inside gzip.

### Proxy API

| Method | Path | Purpose |
| --- | --- | --- |
| `GET` | `/api/health` | Status, number of loaded rules, rules file path |
| `GET` | `/api/version` | Application version |
| `GET` | `/api/rules` | Loaded rules (read-only) |
| `GET` | `/<host>/<base>/api/tags` | Ollama-compatible model list |
| `POST` | `/<host>/<base>/api/show` | Ollama-compatible model metadata |
| `GET` | `/<host>/<base>/api/version`, `/api/ps` | Ollama-compatible utility responses |

`/api/**` is reserved for the proxy itself. A provider host cannot be `api`, so
there is no conflict with transparent routing.

### Ollama-compatible clients

Some clients (OpenChamber/OpenCode) append `/api/tags`, `/api/show`,
`/api/version` and `/api/ps` to the configured base URL when the provider type is
`ollama`. Cloud providers do not expose those endpoints, so the proxy answers
them locally:

- `GET /<host>/<base>/api/tags` calls `<base>/models` with the same headers and
  returns the model list in Ollama format;
- `POST /<host>/<base>/api/show` returns minimal model metadata, including
  `general.context_length`;
- `GET /<host>/<base>/api/version` and `/api/ps` return local compatibility
  responses.

For `localhost` and `127.0.0.1` these paths are not intercepted: the request goes
to the real Ollama instance.

A log line such as
`GET /generativelanguage.googleapis.com/v1beta/openai/api/tags` is not a routing
bug: the client is probing an Ollama endpoint. The proxy now answers it, but it is
still better to select an OpenAI-compatible provider type instead of `ollama` in
the client.

### Environment variables

| Variable | Required | Purpose |
| --- | --- | --- |
| `RULES_FILE_PATH` | yes | Path to the UTF-8 replacement rules file |
| `DENIED_PATHS_FILE_PATH` | no | UTF-8 denied-paths file; empty disables the check |
| `DENIED_PATHS_CASE_SENSITIVE` | no | Match letter case exactly, default `false` |
| `DENIED_PATHS_CHECK_TOOL_CALLS` | no | Remove unsafe tool calls from responses, default `true` |
| `SERVER_PORT` | no | Proxy port, default `8080` |
| `REQUEST_LOGGING_ENABLED` | no | Enables the per-request access log, default `true` |
| `JAVA_OPTS` | no | Extra JVM options in the Docker image |

Provider URLs and keys are no longer configured on the proxy.

### Docker

#### Docker quick start (`start.sh`)

The script first asks for the interface language (Russian/English), then builds
the image locally, asks for the anonymization rules file, an optional
denied-paths file and the logging preference, writes `docker-compose.yml` and
starts the container. After a successful start it
removes everything except `README.md` and `docker-compose.yml`: sources, `.git`,
`Dockerfile` and `start.sh` itself. Run it in a separate copy of the repository,
not in a working clone you want to keep.

```bash
git clone https://github.com/A192747/Blind-LLM.git blind-llm && cd blind-llm && chmod +x start.sh && ./start.sh
```

Docker must be running with the Docker Compose v2 plugin. The rules and
denied-paths files must live **outside** the project directory because the
directory is cleaned after installation; their absolute paths are written into
`docker-compose.yml`.

The generated `docker-compose.yml` uses only `image: blind-llm:local` (no
`build:` section) and does not depend on `.env`, so later
`docker compose restart`, `up -d` and `down` commands work without the sources
or the `Dockerfile`.

#### Manual build

```bash
docker build -t blind-llm .

docker run --rm -p 8080:8080 \
  -e RULES_FILE_PATH=/config/rules.txt \
  -v "$PWD/rules.txt:/config/rules.txt:ro" \
  blind-llm
```

The image has a JDK 25 build stage and a JRE 25 runtime stage. Tests run in CI,
and the application runs as an unprivileged user. The rules file is mounted
read-only. Without it the container intentionally refuses to start so PII cannot
leak because of missing configuration.

To enable path blocking, create your own rules file and mount it (without
`DENIED_PATHS_FILE_PATH` the check is disabled):

```bash
cat > my-denied-paths.txt <<'EOF'
# Directories: the directory itself and everything below
**/secrets/**
/app/private/**
C:/keys/**

# One exact file by full path
/opt/app/data/private.key
C:/Users/Alice/.ssh/id_rsa

# Files by name
**/.env
**/*.pem
EOF

docker run --rm -p 8080:8080 \
  -e RULES_FILE_PATH=/config/rules.txt \
  -v "$PWD/rules.txt:/config/rules.txt:ro" \
  -e DENIED_PATHS_FILE_PATH=/config/my-denied-paths.txt \
  -v "$PWD/my-denied-paths.txt:/config/my-denied-paths.txt:ro" \
  blind-llm
```

The file is mounted read-only and read at container startup, so restart the
container after editing the rules. The file name is arbitrary: the important part
is the `DENIED_PATHS_FILE_PATH` (path inside the container) and `-v` pair.

Logs go to stdout:

```bash
docker logs -f --tail=200 blind-llm
```

The access log is disabled by default. Enabled by default 
`REQUEST_LOGGING_ENABLED=true` (or `--proxy.request-logging.enabled=true`).
It contains the method, path, status and duration, but no request body, headers
or query string. When at least one rule replaced text in the request, the line
ends with `Edited`:

```text
HTTP POST /api.openai.com/v1/chat/completions -> 200 (123 ms) Edited
HTTP GET /api/health -> 200 (1 ms)
```

### Extended logging (DEBUG)

To see which request arrived and which one was sent upstream, enable DEBUG for
`com.app.blindllm`:

```bash
java -jar blind-llm.jar --logging.level.com.app.blindllm=DEBUG
# or
LOGGING_LEVEL_COM_APP_BLINDLM=DEBUG java -jar blind-llm.jar
```

At DEBUG level the proxy prints the incoming request with the original body
(before replacements) and the outgoing request with the anonymized body:

```text
DEBUG ... ProxyController : Incoming request POST /api.openai.com/v1/chat/completions contentType=application/json headers=[authorization, content-type, host, user-agent]
body (87 bytes):
{"model":"gpt-4o-mini","messages":[{"role":"user","content":"Иван Петров"}]}
DEBUG ... ProxyController : Outgoing request POST https://api.openai.com/v1/chat/completions contentType=application/json headers=[accept, authorization, content-type]
body (89 bytes):
{"model":"gpt-4o-mini","messages":[{"role":"user","content":"{{REPLACED_1}}"}]}
```

Bodies are printed only for text and JSON requests, are truncated at 8 KiB, and
binary payloads are shown as a byte count. Header values and the query string are
never logged because they may contain provider keys.

> DEBUG logs contain PII from the original request (names, addresses, phone
> numbers) and restored data from responses. Enable them locally only and never
> keep such logs on a shared environment.

### Security

By design this is an open relay: anyone who can reach it may send a request to an
arbitrary host. It is also an SSRF surface. Run it locally only, or behind a
reverse proxy with authentication and network restrictions. Never expose the port
to the public internet.

- The proxy does not store keys, but it sees them in headers and query strings.
  Do not log headers or query strings at the reverse proxy.
- `GET /api/rules` exposes rule sources, which are PII. Do not publish it.
- The rules file contains sensitive data. Do not commit `rules.txt`; it is
  already listed in `.gitignore`.
- Responses are buffered, so very large responses consume memory.

### CI

`.github/workflows/ci.yml` runs on push to `main`/`master`, on pull requests and
manually:

- builds the project and runs the full test suite (`./gradlew build`);
- uploads test reports as an artifact;
- builds the Docker image, mounts a test rules file and checks that the container
  answers on `/api/rules` and `/api/health`.

### Tests

```bash
./gradlew test
```

The suite covers rules loading and validation, matching and restoration,
JSON/SSE transformation, path/header/query proxying and the local endpoints.
