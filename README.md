# Blind-llm
English description: [below](#english).

Локальный OpenAI-совместимый прокси на Java 25 / Spring Boot 4.2, который заменяет
чувствительные данные на плейсхолдеры вида `{{EMAIL_1}}` перед отправкой во внешнюю LLM
и восстанавливает исходные значения в ответе.
Это позволяет обезопасить приватную информацию, например, при использовании бесплатных API, которые могут хранить и анализировать переданные запросы.



## Требования

- JDK 25 (Gradle toolchain настроен на Java 25; при наличии сети Gradle сам скачает JDK через foojay.
  Если сеть недоступна, установите JDK 25 локально, например в `~/.jdks`)
- Gradle не нужен отдельно — используется wrapper (Gradle 9.9.3)

## Запуск

```bash
./gradlew test
./gradlew bootRun
```

Приложение слушает `http://localhost:8080`, база SQLite создаётся в `./anonymizer.db`.

Настройки внешнего LLM:

```bash
export UPSTREAM_BASE_URL=https://api.openai.com
export UPSTREAM_API_KEY=sk-...
./gradlew bootRun
```

Либо задайте `anonymizer.upstream.base-url` и `anonymizer.upstream.api-key` в
`src/main/resources/application.yml`. Если `UPSTREAM_API_KEY` задан, он имеет приоритет
над заголовком `Authorization` клиента. Это защищает от клиентов вроде OpenChamber,
которые отправляют фиктивный ключ, хотя настоящий ключ уже настроен в прокси.

Если нужно, чтобы каждый клиент использовал свой ключ, включите:

```yaml
anonymizer:
  upstream:
    prefer-client-authorization: true
```

Тогда заголовок `Authorization` клиента снова будет перекрывать ключ из конфига.

Base URL можно указывать двумя способами:

- только origin, например `https://api.openai.com` — прокси сам добавит `/v1`;
- полный префикс API с путём, например `https://generativelanguage.googleapis.com/v1beta/openai`
  или `https://openrouter.ai/api/v1` — путь используется как есть.

## Проверка провайдера при старте

После запуска приложение само вызывает `GET /models` с ключом из `UPSTREAM_API_KEY` и пишет
в лог health и список моделей:

```text
Provider health: UP (HTTP 200, 96 ms, 2 model(s))
Available models: gemini-2.5-flash, gemini-2.5-pro
```

Если ключ неверный или провайдер недоступен, приложение всё равно стартует (клиент может
передать свой `Authorization`), но в лог пишется `Provider health: DOWN` с причиной.
Проверку можно отключить или изменить таймаут:

```yaml
anonymizer:
  startup-check:
    enabled: true
    timeout: 10s
```

Результат проверки доступен через API:

```bash
# последний результат проверки: status, httpStatus, latencyMs, models, error
curl -s http://localhost:8080/api/health

# принудительно проверить креды ещё раз (например, после смены ключа)
curl -s -X POST http://localhost:8080/api/health/check

# только список моделей, полученный при последней проверке
curl -s http://localhost:8080/api/models
```

## Пример с Gemini

```bash
export UPSTREAM_BASE_URL=https://generativelanguage.googleapis.com/v1beta/openai
export UPSTREAM_API_KEY=AIza...
./gradlew bootRun
```

После старта в логе появится health и список моделей. Точное имя модели можно взять из
`curl -s http://localhost:8080/api/models`; ниже используется `gemini-2.5-flash`.

```bash
curl -s http://localhost:8080/v1/chat/completions \
  -H 'Content-Type: application/json' \
  -d '{
    "model": "gemini-2.5-flash",
    "messages": [
      {"role": "user", "content": "Меня зовут Иван Петров, email ivan@example.com. Подтверди получение."}
    ]
  }'
```

`Authorization` можно не передавать: прокси возьмёт ключ из `UPSTREAM_API_KEY`.
Если `UPSTREAM_API_KEY` не задан, можно передать клиентский ключ:
`-H 'Authorization: Bearer AIza...'`. При заданном `UPSTREAM_API_KEY` клиентский
заголовок по умолчанию игнорируется; чтобы вернуть ему приоритет, установите
`anonymizer.upstream.prefer-client-authorization: true`.

Gemini не принимает некоторые OpenAI-поля, например `store`. Прокси по умолчанию
удаляет их перед отправкой:

```yaml
anonymizer:
  upstream:
    drop-request-fields:
      - store
```

Если конкретный провайдер ругается на другие поля, добавьте их в этот список.

## Docker

```bash
docker build -t blind-llm .

docker run --rm -p 8080:8080 \
  -e UPSTREAM_BASE_URL=https://api.openai.com \
  -e UPSTREAM_API_KEY=sk-... \
  -v blind-llm-data:/app/data \
  blind-llm
```

Образ собирается в два этапа: JDK 25 для `bootJar` и JRE 25 для запуска. Тесты в образе
не запускаются (это делает CI), приложение работает от непривилегированного пользователя,
а SQLite-база хранится в `/app/data/anonymizer.db`. Без volume база будет удалена вместе
с контейнером.

## Логи запросов в Docker

Приложение пишет логи в stdout, поэтому Docker собирает их автоматически. На каждый HTTP-запрос
пишется одна строка без тела запроса (чтобы PII не попали в лог):

```text
HTTP POST /v1/chat/completions -> 200 (123 ms)
HTTP GET /api/health -> 200 (1 ms)
```

Запустите контейнер с именем и смотрите логи:

```bash
docker run -d --name blind-llm \
  -p 8080:8080 \
  -e UPSTREAM_BASE_URL=https://generativelanguage.googleapis.com/v1beta/openai \
  -e UPSTREAM_API_KEY=AIza... \
  -v blind-llm-data:/app/data \
  blind-llm

# live-логи
docker logs -f --tail=200 blind-llm

# только последние 10 минут
docker logs --since 10m blind-llm
```

Для диагностики upstream-вызовов включите DEBUG для приложения:

```bash
docker run -d --name blind-llm \
  -p 8080:8080 \
  -e UPSTREAM_BASE_URL=https://generativelanguage.googleapis.com/v1beta/openai \
  -e UPSTREAM_API_KEY=AIza... \
  -e JAVA_OPTS="-Dlogging.level.com.app.blindllm=DEBUG" \
  -e ANONYMIZER_DEBUG_LOG_RAW=true \
  -v blind-llm-data:/app/data \
  blind-llm

docker logs -f blind-llm
```

Тогда в логах появятся:

```text
Provider health: UP (HTTP 200, 96 ms, 12 model(s))
Available models: gemini-2.5-flash, gemini-2.5-pro, ...
Raw prompt:
Меня зовут Иван Петров, email ivan@example.com
Anonymized prompt:
Меня зовут {{PERSON_1}}, email {{EMAIL_1}}
HTTP POST /v1/chat/completions -> 200 (345 ms)
Outgoing anonymized request:
{
  "messages" : [ {
    "role" : "user",
    "content" : "Меня зовут {{PERSON_1}}, email {{EMAIL_1}}"
  } ]
}
Upstream POST https://generativelanguage.googleapis.com/v1beta/openai/chat/completions -> HTTP 200 (301 ms)
```

`ANONYMIZER_DEBUG_LOG_RAW=true` выводит и исходный промпт с PII, и анонимизированный вариант.
Используйте этот режим только локально для проверки и не включайте в production. Обычные
access-логи `HTTP METHOD /path -> status` тела запросов не содержат.

Если контейнер запущен через Docker Compose:

```bash
docker compose logs -f blind-llm
```

Проверить, что запрос дошёл и был обработан:

```bash
curl -s http://localhost:8080/api/health
curl -s http://localhost:8080/v1/chat/completions \
  -H 'Content-Type: application/json' \
  -d '{"model":"gemini-2.5-flash","messages":[{"role":"user","content":"test"}]}'
docker logs --since 2m blind-llm
```

## CI (GitHub Actions)

Workflow `.github/workflows/ci.yml` запускается на push в `main`/`master`, на pull request
и вручную. Он:

- собирает проект и запускает все тесты (`./gradlew build`);
- сохраняет отчёты тестов как artifact;
- собирает Docker-образ и проверяет, что контейнер стартует и отвечает на `/api/rules` и `/api/health`.

## Пример запроса

```bash
curl -s http://localhost:8080/v1/chat/completions \
  -H 'Content-Type: application/json' \
  -H 'Authorization: Bearer sk-your-key' \
  -d '{
    "model": "gpt-4o-mini",
    "messages": [
      {"role": "user", "content": "Меня зовут Иван Петров, карта 4111 1111 1111 1111, email ivan@example.com"}
    ]
  }'
```

Во внешнюю LLM уйдёт текст с `{{PERSON_1}}`, `{{CARD_1}}`, `{{EMAIL_1}}`,
а клиент получит ответ с исходными значениями.

Стриминг поддерживается: если клиент передал `"stream": true`, прокси всё равно
запросит у upstream полный ответ (`"stream": false`), восстановит данные и отдаст
клиенту корректный SSE-поток (`data: {...}` + `data: [DONE]`). Это сделано намеренно,
чтобы деанонимизация была атомарной и не зависела от разбиения текста на чанки.

## OpenChamber

В OpenChamber (через opencode) используйте OpenAI-совместимый провайдер:

```json
{
  "package": "aisdk:@ai-sdk/openai-compatible",
  "settings": {
    "baseURL": "http://localhost:8080/v1",
    "apiKey": "local"
  }
}
```

`baseURL` можно указать и без `/v1` — прокси принимает оба варианта:
`POST /v1/chat/completions` и `POST /chat/completions`, а также
`GET /v1/models` и `GET /models`.

Если провайдер в OpenChamber называется `ollama`, он дополнительно опрашивает
`GET /api/tags` и `POST /api/show`. Прокси отвечает на них списком моделей и
метаданными из последней проверки провайдера. Также поддерживаются
`GET /api/version` и `GET /api/ps`, поэтому такие проверки больше не приводят к
`NoResourceFoundException` и стектрейсам в логах.

`POST /api/show` сообщает `model_info.general.context_length` — по нему opencode
решает, когда автоматически сжимать историю (`/compact`). Если занизить значение,
opencode начинает компактить перед каждым сообщением ещё до первого ответа модели.
Раньше прокси отдавал жёстко зашитые 8192 токена: порог авто-компакции получался
около 7 тысяч токенов, меньше системного промпта и описаний инструментов opencode.

Для Gemini прокси автоматически забирает реальные `inputTokenLimit` и
`outputTokenLimit` из нативного `GET /v1beta/models` и отдаёт их в `/api/show`
для каждой модели (например, 1048576 и 65536 у `gemini-3.1-flash-lite`). Для
остальных провайдеров, где такой метаинформации нет, используются значения по
умолчанию — 200000 и 32768; их можно переопределить:

```bash
-e ANONYMIZER_OLLAMA_CONTEXT_LENGTH=1048576
-e ANONYMIZER_OLLAMA_MAX_OUTPUT_TOKENS=65536
```

Эти же значения можно задать в `application.yml` в блоке `anonymizer.ollama`.

Неизвестные пути теперь возвращают обычный JSON-ответ `404`, а не `500`.

## Obsidian

В плагине, который умеет OpenAI-совместимые endpoint'ы (например, Copilot или Text Generator):

- Base URL / API endpoint: `http://localhost:8080/v1`
- API key: любой непустой текст (например, `local`)
- Model: имя модели вашего upstream, например `gpt-4o-mini`

Список моделей проксируется через `GET /v1/models`, поэтому кнопка загрузки моделей
в Obsidian тоже работает.

## Управление правилами

```bash
# все правила
curl http://localhost:8080/api/rules

# добавить правило
curl -X POST http://localhost:8080/api/rules \
  -H 'Content-Type: application/json' \
  -d '{
    "name": "PASSPORT_RU",
    "placeholderPrefix": "PASSPORT",
    "pattern": "(?<!\\d)\\d{4}\\s?\\d{6}(?!\\d)",
    "priority": 15,
    "enabled": true
  }'

# выключить/включить
curl -X PATCH http://localhost:8080/api/rules/1/toggle

# удалить
curl -X DELETE http://localhost:8080/api/rules/1

# сохранённые замены (для отладки; содержит оригиналы!)
curl http://localhost:8080/api/mappings
```

Правила из `application.yml` синхронизируются в БД при старте (upsert по `name`).
Правила, добавленные через API, сохраняются в SQLite и не удаляются при рестарте.

## Отладка

- `anonymizer.debug-log-raw: true` — логировать исходный и анонимизированный промпты.
  По умолчанию `false`, чтобы чувствительные данные не попадали в лог.
- `anonymizer.inject-system-instruction: true` — добавлять system-сообщение с требованием
  сохранять плейсхолдеры без изменений.

Административные endpoint'ы `/api/**` не защищены аутентификацией — сервис рассчитан
на локальный запуск. Не публикуйте его в открытую сеть без reverse proxy и авторизации.

## English

**Blind-llm** is a local OpenAI-compatible proxy built with Java 25 and Spring Boot 4.2.
It replaces sensitive values with stable placeholders such as `{{EMAIL_1}}` before a
request is sent to an external LLM, and restores the original values in the model's
response. This keeps private data out of third-party APIs that may log or analyze
requests, while the client still sees the original text.

### Features

- OpenAI-compatible endpoints: `POST /v1/chat/completions`, `GET /v1/models`, and the
  unversioned aliases `POST /chat/completions` and `GET /models`.
- SSE streaming for clients that request `"stream": true`. The upstream call is made
  non-streaming so anonymization and de-anonymization stay atomic; the buffered answer
  is converted into a valid `data: {...}` / `data: [DONE]` stream.
- Regex-based anonymization with configurable rules, priorities and placeholder
  prefixes. Every match in a text is replaced, repeated values reuse the same
  placeholder, and existing `{{...}}` placeholders are never rewritten.
- De-anonymization covers regular message content, content arrays, and
  `tool_calls` / `function_call` arguments (including JSON encoded as a string), so
  agents never write placeholders into files or tool results.
- Rules are stored in SQLite. Rules declared in `application.yml` are upserted at
  startup; rules created through the REST API are preserved across restarts.
- Provider credential and model check at startup, cached status at `GET /api/health`,
  and available models at `GET /api/models`.
- Minimal Ollama-compatible endpoints `/api/tags`, `/api/show`, `/api/version` and
  `/api/ps` for clients such as OpenChamber/OpenCode that probe them.
- Real per-model context and output limits are read from Gemini's native
  `/v1beta/models` endpoint when available; other providers use configurable defaults.
- OpenAI-only request fields that some providers reject (for example `store` for
  Gemini) are dropped before the upstream call.
- A configured `UPSTREAM_API_KEY` takes precedence over the client's `Authorization`
  header by default, so dummy keys sent by local clients cannot override real
  credentials.
- Unknown paths return a JSON `404` instead of a `500` with a stack trace.

### Requirements

- JDK 25. The Gradle toolchain targets Java 25 and can download it through foojay when
  network access is available. Otherwise install JDK 25 locally (for example under
  `~/.jdks`).
- No separate Gradle installation: the wrapper (Gradle 9.9.3) is included.

### Quick start

```bash
./gradlew test

export UPSTREAM_BASE_URL=https://api.openai.com
export UPSTREAM_API_KEY=sk-...
./gradlew bootRun
```

The application listens on `http://localhost:8080` and creates `./anonymizer.db`.
For Gemini use the OpenAI-compatible base URL:

```bash
export UPSTREAM_BASE_URL=https://generativelanguage.googleapis.com/v1beta/openai
export UPSTREAM_API_KEY=AIza...
```

A base URL with an origin only (for example `https://api.openai.com`) gets `/v1`
appended automatically. A base URL that already contains a path (for example
`https://openrouter.ai/api/v1`) is used as-is.

```bash
curl -s http://localhost:8080/v1/chat/completions \
  -H 'Content-Type: application/json' \
  -d '{
    "model": "gemini-2.5-flash",
    "messages": [
      {"role": "user", "content": "My name is Ivan Petrov, email ivan@example.com."}
    ]
  }'
```

The upstream provider receives placeholders such as `{{PERSON_1}}` and
`{{EMAIL_1}}`; the client receives the restored values.

### API

| Method | Path | Purpose |
| --- | --- | --- |
| `POST` | `/v1/chat/completions` (also `/chat/completions`) | Anonymizing chat proxy, JSON or SSE |
| `GET` | `/v1/models` (also `/models`) | Upstream model list |
| `GET` | `/api/health` | Last provider check status, latency, models and limits |
| `POST` | `/api/health/check` | Re-run the provider check |
| `GET` | `/api/models` | Models cached by the last provider check |
| `GET` | `/api/rules` | All anonymization rules |
| `POST` | `/api/rules` | Create a rule |
| `PATCH` | `/api/rules/{id}/toggle` | Enable or disable a rule |
| `DELETE` | `/api/rules/{id}` | Delete a rule |
| `GET` | `/api/mappings` | Stored placeholder mappings (contains originals) |
| `GET` | `/api/tags`, `/api/version`, `/api/ps` | Ollama compatibility |
| `POST` | `/api/show` | Ollama model metadata, including context and tool support |

### Configuration

| Environment variable | Default | Purpose |
| --- | --- | --- |
| `UPSTREAM_BASE_URL` | `https://api.openai.com` | Upstream API base URL |
| `UPSTREAM_API_KEY` | empty | Upstream API key; wins over client auth by default |
| `ANONYMIZER_DEBUG_LOG_RAW` | `false` | Log raw and anonymized prompts (contains PII) |
| `ANONYMIZER_OLLAMA_CONTEXT_LENGTH` | `200000` | Fallback context window in `/api/show` |
| `ANONYMIZER_OLLAMA_MAX_OUTPUT_TOKENS` | `32768` | Fallback output limit in `/api/show` |

The same options are available in `application.yml` under `anonymizer`, including
`anonymizer.upstream.prefer-client-authorization` (default `false`) and
`anonymizer.upstream.drop-request-fields` (default `store`).

### OpenChamber and OpenCode

Use an OpenAI-compatible provider pointed at `http://localhost:8080/v1` (or
`http://localhost:8080`; both forms work). When the provider is named `ollama`,
OpenChamber/OpenCode also probes the Ollama endpoints above.

`POST /api/show` advertises `model_info.general.context_length`, which OpenCode uses
to decide when to auto-compact a session. Advertise a value close to the real upstream
window: an unrealistically small value makes OpenCode compact before every message.
For Gemini models the proxy reads `inputTokenLimit` and `outputTokenLimit` from the
native models endpoint and returns them per model. Other providers fall back to
`ANONYMIZER_OLLAMA_CONTEXT_LENGTH` and `ANONYMIZER_OLLAMA_MAX_OUTPUT_TOKENS`.

### Docker

```bash
docker build -t blind-llm .

docker run --rm -p 8080:8080 \
  -e UPSTREAM_BASE_URL=https://api.openai.com \
  -e UPSTREAM_API_KEY=sk-... \
  -v blind-llm-data:/app/data \
  blind-llm
```

The image runs on a JRE 25 as an unprivileged user, and SQLite data lives in
`/app/data/anonymizer.db`. Mount a volume to keep mappings and rules across container
restarts.

### Tests

```bash
./gradlew build
```

The suite covers anonymization and de-anonymization (including repeated values and
tool-call arguments), request/response proxying, streaming conversion, provider health,
Ollama metadata and Gemini model limits.

> The administrative `/api/**` endpoints are not authenticated. The service is designed
> for local use; do not expose it to the public internet without a reverse proxy and
> authentication.
