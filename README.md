# Blind-llm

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
`src/main/resources/application.yml`. Ключ из конфига используется только если клиент
не прислал собственный заголовок `Authorization`.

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
Если нужно использовать ключ конкретного клиента, добавьте
`-H 'Authorization: Bearer AIza...'` — он имеет приоритет над ключом из конфига.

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
