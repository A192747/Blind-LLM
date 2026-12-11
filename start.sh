#!/usr/bin/env bash
#
# Blind-llm one-shot installer.
#
# Asks for the installation language (Russian/English), then builds the Docker
# image locally, asks for the anonymization rules and an optional denied-paths
# file, writes a self-contained docker-compose.yml and starts the container.
# After a successful start it removes every project file except README.md (any
# case) and docker-compose.yml.
#
# The resulting compose file uses an already-built image and absolute host
# paths for the read-only mounts, so it keeps working after the sources,
# Dockerfile and this script are gone.
#
set -euo pipefail

IMAGE_TAG="blind-llm:local"
CONTAINER_NAME="blind-llm"
HOST_PORT="8080"
RULES_CONTAINER_PATH="/app/rules.txt"
DENIED_CONTAINER_PATH="/app/denied-paths.txt"
HEALTH_TIMEOUT_SECONDS=120

if [[ -t 1 ]]; then
    BOLD=$'\033[1m'
    RED=$'\033[0;31m'
    GREEN=$'\033[0;32m'
    YELLOW=$'\033[0;33m'
    BLUE=$'\033[0;34m'
    CYAN=$'\033[0;36m'
    NC=$'\033[0m'
else
    BOLD=""
    RED=""
    GREEN=""
    YELLOW=""
    BLUE=""
    CYAN=""
    NC=""
fi

info()    { printf '%s[*]%s %s\n' "$BLUE" "$NC" "$*"; }
step()    { printf '\n%s==>%s %s%s%s\n' "$CYAN" "$NC" "$BOLD" "$*" "$NC"; }
success() { printf '%s[+]%s %s\n' "$GREEN" "$NC" "$*"; }
warn()    { printf '%s[!]%s %s\n' "$YELLOW" "$NC" "$*" >&2; }
die()     { printf '%s[x]%s %s\n' "$RED" "$NC" "$*" >&2; exit 1; }

fmt() {
    local format="$1"
    shift
    # Formats are controlled message constants, never user input.
    printf "$format" "$@"
}

# ---------------------------------------------------------------------------
# Language
# ---------------------------------------------------------------------------

select_language() {
    local input lower

    step "1/4. Language / Язык"
    printf '  1) Русский\n'
    printf '  2) English\n'

    while true; do
        read -r -p "Выберите язык / Choose language [1]: " input \
            || die "Input closed / Ввод прерван."

        if [[ -z "${input//[[:space:]]/}" ]]; then
            UI_LANG="ru"
            return 0
        fi

        lower="$(printf '%s' "$input" | tr '[:upper:]' '[:lower:]')"
        case "$lower" in
            1|ru|russian|русский|Русский)
                UI_LANG="ru"
                return 0
                ;;
            2|en|english|английский|Английский)
                UI_LANG="en"
                return 0
                ;;
            *)
                printf '%s\n' "Введите 1 или 2 / Enter 1 or 2." >&2
                ;;
        esac
    done
}

load_messages() {
    if [[ "$UI_LANG" == "en" ]]; then
        T_ERR_ROOT="Refusing to run from the filesystem root."
        T_ERR_DOCKERFILE="Dockerfile not found in %s."
        T_ERR_GRADLEW="Gradle wrapper not found in %s."
        T_ERR_BUILD_FILE="build.gradle.kts not found in %s."

        T_STEP_ENV="Checking the environment"
        T_ERR_DOCKER_MISSING="Docker not found in PATH. Install Docker Desktop or Docker Engine."
        T_ERR_COMPOSE_MISSING="The 'docker compose' plugin is unavailable. Docker Compose v2 is required."
        T_ERR_DAEMON="The Docker daemon is not running or is not accessible to the current user."
        T_ENV_OK="Docker and Docker Compose are ready."

        T_TITLE_RULES="2/4. Anonymization rules file (required)"
        T_HINT_RULES="UTF-8 file: one value per line; 'value = {{PLACEHOLDER}}' is also allowed."
        T_EXAMPLE_RULES="/Users/user/configs/anonymize.txt  or  /home/user/anonymize.txt"
        T_TITLE_DENIED="3/4. Tool denied-paths file (optional)"
        T_HINT_DENIED="UTF-8 file with glob paths the LLM must not read or modify."
        T_EXAMPLE_DENIED="/Users/user/configs/denied-paths.txt  or  /home/user/denied-paths.txt"

        T_PROMPT_PATH="    Path: "
        T_PROMPT_PATH_OPTIONAL="    Path (Enter to skip): "
        T_ERR_INPUT="Input closed."
        T_ERR_PATH_EMPTY="The path cannot be empty."
        T_ERR_PATH_PARSE="Could not resolve the path: %s"
        T_ERR_FILE_NOT_FOUND="File not found: %s"
        T_ERR_NOT_FILE="Not a regular file: %s"
        T_ERR_NOT_READABLE="No read permission: %s"
        T_ERR_INSIDE_1="The file is inside the project directory: %s"
        T_ERR_INSIDE_2="The sources are removed after installation. Put the file outside %s."

        T_TITLE_LOGGING="4/4. Replacement logging in Docker logs (optional)"
        T_HINT_LOGGING_1='Enables the request access log: a line gets the "Edited" mark'
        T_HINT_LOGGING_2="when at least one anonymization rule matched."
        T_HINT_LOGGING_3="false disables the access log entirely."
        T_HINT_LOGGING_4="Allowed values: true / false. Default: true."
        T_PROMPT_LOGGING="    Log replacements? [true]: "
        T_ERR_BOOL="Enter true or false (or press Enter for true)."

        T_STEP_BUILD="Building Docker image %s"
        T_INFO_CONTEXT="Build context: %s"
        T_INFO_BUILD_TIME="This may take a few minutes: Gradle dependencies are downloaded first."
        T_ERR_BUILD="Docker image build failed. Sources were not removed."
        T_BUILD_OK="Image %s built."

        T_STEP_MOUNT_CHECK="Checking container access to configuration files"
        T_ERR_CANNOT_READ_1="The container (UID 10001) cannot read: %s"
        T_ERR_CANNOT_READ_2='Allow reading, for example: chmod o+r "%s", then run ./start.sh again.'
        T_MOUNT_OK="Configuration files are readable by the container."

        T_STEP_COMPOSE="Generating docker-compose.yml"
        T_COMPOSE_OK="docker-compose.yml written."
        T_STEP_START="Starting container %s"
        T_ERR_UP="docker compose up failed. Sources were not removed."
        T_ERR_HEALTH="The container did not become healthy within %ss."
        T_ERR_HEALTH_HINT="Sources were NOT removed. Fix the error and run ./start.sh again."
        T_HEALTH_OK="Container is running and passes the healthcheck."

        T_STEP_CLEANUP="Cleaning the project directory"
        T_CLEANUP_INFO="Keeping only README.md and docker-compose.yml."
        T_CLEANUP_OK="Sources, .git, Dockerfile and start.sh removed."

        T_DONE="Installation complete."
        T_FINAL_PROXY="Proxy:         http://localhost:%s"
        T_FINAL_CLIENT="Client URL:    http://localhost:%s/<provider-host>/<path>"
        T_FINAL_LOGS="Logs:          docker compose logs -f"
        T_FINAL_RESTART="Restart:       docker compose restart"
        T_FINAL_STOP="Stop:          docker compose down"
        T_FINAL_START="Start again:   docker compose up -d"
        T_FINAL_FILES="Configuration files and docker-compose.yml are still in place."
        T_FINAL_RULES="After editing the rules run: docker compose restart"
    else
        T_ERR_ROOT="Отказ: скрипт запущен из корня файловой системы."
        T_ERR_DOCKERFILE="Dockerfile не найден в %s."
        T_ERR_GRADLEW="Gradle wrapper не найден в %s."
        T_ERR_BUILD_FILE="build.gradle.kts не найден в %s."

        T_STEP_ENV="Проверка окружения"
        T_ERR_DOCKER_MISSING="Docker не найден в PATH. Установите Docker Desktop или Docker Engine."
        T_ERR_COMPOSE_MISSING="Плагин 'docker compose' недоступен. Нужен Docker Compose v2."
        T_ERR_DAEMON="Docker-демон не запущен или недоступен текущему пользователю."
        T_ENV_OK="Docker и Docker Compose готовы."

        T_TITLE_RULES="2/4. Файл правил анонимизации (обязательный)"
        T_HINT_RULES="UTF-8-файл: одно значение на строку, можно 'значение = {{PLACEHOLDER}}'."
        T_EXAMPLE_RULES="/Users/user/configs/anonymize.txt  или  /home/user/anonymize.txt"
        T_TITLE_DENIED="3/4. Файл запретов для tools (необязательный)"
        T_HINT_DENIED="UTF-8-файл с glob-путями, которые LLM не должен читать или менять."
        T_EXAMPLE_DENIED="/Users/user/configs/denied-paths.txt  или  /home/user/denied-paths.txt"

        T_PROMPT_PATH="    Путь: "
        T_PROMPT_PATH_OPTIONAL="    Путь (Enter — пропустить): "
        T_ERR_INPUT="Ввод прерван."
        T_ERR_PATH_EMPTY="Путь не может быть пустым."
        T_ERR_PATH_PARSE="Не удалось разобрать путь: %s"
        T_ERR_FILE_NOT_FOUND="Файл не найден: %s"
        T_ERR_NOT_FILE="Это не обычный файл: %s"
        T_ERR_NOT_READABLE="Нет прав на чтение: %s"
        T_ERR_INSIDE_1="Файл находится внутри каталога проекта: %s"
        T_ERR_INSIDE_2="После установки исходники будут удалены. Положите файл вне %s."

        T_TITLE_LOGGING="4/4. Логирование замен в Docker-логах (необязательный)"
        T_HINT_LOGGING_1='Включает access-лог запросов: строка получает пометку "Edited",'
        T_HINT_LOGGING_2="если сработало хотя бы одно правило анонимизации."
        T_HINT_LOGGING_3="false отключает access-лог целиком."
        T_HINT_LOGGING_4="Допустимые значения: true / false. По умолчанию: true."
        T_PROMPT_LOGGING="    Логировать замены? [true]: "
        T_ERR_BOOL="Введите true или false (или нажмите Enter для true)."

        T_STEP_BUILD="Сборка Docker-образа %s"
        T_INFO_CONTEXT="Каталог сборки: %s"
        T_INFO_BUILD_TIME="Это может занять несколько минут: сначала скачиваются Gradle-зависимости."
        T_ERR_BUILD="Сборка Docker-образа не удалась. Исходники не удалены."
        T_BUILD_OK="Образ %s собран."

        T_STEP_MOUNT_CHECK="Проверка доступа контейнера к файлам конфигурации"
        T_ERR_CANNOT_READ_1="Контейнер (UID 10001) не может прочитать: %s"
        T_ERR_CANNOT_READ_2='Разрешите чтение, например: chmod o+r "%s", и запустите ./start.sh снова.'
        T_MOUNT_OK="Файлы конфигурации доступны контейнеру."

        T_STEP_COMPOSE="Генерация docker-compose.yml"
        T_COMPOSE_OK="docker-compose.yml записан."
        T_STEP_START="Запуск контейнера %s"
        T_ERR_UP="docker compose up завершился ошибкой. Исходники не удалены."
        T_ERR_HEALTH="Контейнер не перешёл в состояние healthy за %ss."
        T_ERR_HEALTH_HINT="Исходники НЕ удалены. Исправьте ошибку и запустите ./start.sh снова."
        T_HEALTH_OK="Контейнер запущен и отвечает на healthcheck."

        T_STEP_CLEANUP="Очистка каталога проекта"
        T_CLEANUP_INFO="Оставляем только README.md и docker-compose.yml."
        T_CLEANUP_OK="Исходники, .git, Dockerfile и start.sh удалены."

        T_DONE="Установка завершена."
        T_FINAL_PROXY="Прокси:        http://localhost:%s"
        T_FINAL_CLIENT="Клиентский URL: http://localhost:%s/<host-провайдера>/<path>"
        T_FINAL_LOGS="Логи:          docker compose logs -f"
        T_FINAL_RESTART="Перезапуск:    docker compose restart"
        T_FINAL_STOP="Остановка:     docker compose down"
        T_FINAL_START="Повторный старт: docker compose up -d"
        T_FINAL_FILES="Файлы конфигурации и docker-compose.yml остались на месте."
        T_FINAL_RULES="После правки правил выполните: docker compose restart"
    fi
}

select_language
load_messages

# ---------------------------------------------------------------------------
# Project location
# ---------------------------------------------------------------------------

SCRIPT_SOURCE="${BASH_SOURCE[0]}"
while [[ -L "$SCRIPT_SOURCE" ]]; do
    LINK_DIR="$(cd "$(dirname "$SCRIPT_SOURCE")" && pwd -P)"
    SCRIPT_SOURCE="$(readlink "$SCRIPT_SOURCE")"
    [[ "$SCRIPT_SOURCE" == /* ]] || SCRIPT_SOURCE="$LINK_DIR/$SCRIPT_SOURCE"
done
PROJECT_DIR="$(cd "$(dirname "$SCRIPT_SOURCE")" && pwd -P)"

[[ "$PROJECT_DIR" != "/" ]] || die "$T_ERR_ROOT"
[[ -f "$PROJECT_DIR/Dockerfile" ]] || die "$(fmt "$T_ERR_DOCKERFILE" "$PROJECT_DIR")"
[[ -f "$PROJECT_DIR/gradlew" ]] || die "$(fmt "$T_ERR_GRADLEW" "$PROJECT_DIR")"
[[ -f "$PROJECT_DIR/build.gradle.kts" ]] || die "$(fmt "$T_ERR_BUILD_FILE" "$PROJECT_DIR")"

COMPOSE_FILE="$PROJECT_DIR/docker-compose.yml"

# ---------------------------------------------------------------------------
# Helpers
# ---------------------------------------------------------------------------

expand_tilde() {
    local path="$1"
    case "$path" in
        "~")   path="$HOME" ;;
        "~/")  path="$HOME/" ;;
        "~/"*) path="$HOME/${path:2}" ;;
    esac
    printf '%s\n' "$path"
}

# Resolve an existing path without realpath/readlink -f so it also works on
# macOS. The parent directory is canonicalized; the file name is kept as is.
normalize_existing_file() {
    local input dir base
    input="$(expand_tilde "$1")"

    while [[ "$input" == */ && "$input" != "/" ]]; do
        input="${input%/}"
    done
    [[ -n "$input" ]] || return 1

    [[ "$input" == /* ]] || input="$PWD/$input"

    dir="${input%/*}"
    base="${input##*/}"
    [[ -n "$dir" ]] || dir="/"
    [[ -n "$base" ]] || return 1
    [[ -d "$dir" ]] || return 1

    dir="$(cd "$dir" && pwd -P)" || return 1
    printf '%s/%s\n' "${dir%/}" "$base"
}

path_is_inside_project() {
    case "$1" in
        "$PROJECT_DIR"/*) return 0 ;;
        *) return 1 ;;
    esac
}

yaml_quote() {
    local value="$1"
    value="${value//\'/\'\'}"
    printf "'%s'" "$value"
}

# Ask for a file and store the absolute path in ASK_RESULT.
# A non-required prompt returns an empty ASK_RESULT when Enter is pressed.
ask_file() {
    local required="$1" title="$2" hint="$3" example="$4"
    local input normalized

    while true; do
        step "$title"
        printf '    %s\n' "$hint"
        printf '    %s\n' "$example"

        if [[ "$required" == "yes" ]]; then
            read -r -p "$T_PROMPT_PATH" input || die "$T_ERR_INPUT"
            if [[ -z "${input//[[:space:]]/}" ]]; then
                warn "$T_ERR_PATH_EMPTY"
                continue
            fi
        else
            read -r -p "$T_PROMPT_PATH_OPTIONAL" input || die "$T_ERR_INPUT"
            if [[ -z "${input//[[:space:]]/}" ]]; then
                ASK_RESULT=""
                return 0
            fi
        fi

        normalized="$(normalize_existing_file "$input" || true)"
        if [[ -z "$normalized" ]]; then
            warn "$(fmt "$T_ERR_PATH_PARSE" "$input")"
            continue
        fi
        if [[ ! -e "$normalized" ]]; then
            warn "$(fmt "$T_ERR_FILE_NOT_FOUND" "$normalized")"
            continue
        fi
        if [[ ! -f "$normalized" ]]; then
            warn "$(fmt "$T_ERR_NOT_FILE" "$normalized")"
            continue
        fi
        if [[ ! -r "$normalized" ]]; then
            warn "$(fmt "$T_ERR_NOT_READABLE" "$normalized")"
            continue
        fi
        if path_is_inside_project "$normalized"; then
            warn "$(fmt "$T_ERR_INSIDE_1" "$normalized")"
            warn "$(fmt "$T_ERR_INSIDE_2" "$PROJECT_DIR")"
            continue
        fi

        ASK_RESULT="$normalized"
        return 0
    done
}

# Ask for a boolean and store "true" or "false" in ASK_RESULT.
ask_bool() {
    local input lower

    step "$T_TITLE_LOGGING"
    printf '    %s\n' "$T_HINT_LOGGING_1"
    printf '    %s\n' "$T_HINT_LOGGING_2"
    printf '    %s\n' "$T_HINT_LOGGING_3"
    printf '    %s\n' "$T_HINT_LOGGING_4"

    while true; do
        read -r -p "$T_PROMPT_LOGGING" input || die "$T_ERR_INPUT"
        if [[ -z "${input//[[:space:]]/}" ]]; then
            ASK_RESULT="true"
            return 0
        fi
        lower="$(printf '%s' "$input" | tr '[:upper:]' '[:lower:]')"
        case "$lower" in
            true|false)
                ASK_RESULT="$lower"
                return 0
                ;;
            *)
                warn "$T_ERR_BOOL"
                ;;
        esac
    done
}

container_can_read() {
    docker run --rm --entrypoint sh \
        -v "$1:/tmp/blind-llm-config-check:ro" \
        "$IMAGE_TAG" -c 'test -r /tmp/blind-llm-config-check' >/dev/null 2>&1
}

wait_for_container() {
    local elapsed=0 state health
    while [[ "$elapsed" -lt "$HEALTH_TIMEOUT_SECONDS" ]]; do
        state="$(docker inspect -f '{{.State.Status}}' "$CONTAINER_NAME" 2>/dev/null || true)"
        health="$(docker inspect -f '{{if .State.Health}}{{.State.Health.Status}}{{else}}none{{end}}' "$CONTAINER_NAME" 2>/dev/null || true)"

        case "$state" in
            running)
                case "$health" in
                    healthy|none) return 0 ;;
                    unhealthy) return 1 ;;
                esac
                ;;
            exited|dead)
                return 1
                ;;
        esac

        sleep 2
        elapsed=$((elapsed + 2))
    done
    return 1
}

write_compose_file() {
    local tmp="$PROJECT_DIR/.docker-compose.yml.tmp"

    {
        printf '# Generated by start.sh. The image is built locally, so this file\n'
        printf '# has no build section and survives removal of the sources.\n'
        printf 'services:\n'
        printf '  blind-llm:\n'
        printf '    image: "%s"\n' "$IMAGE_TAG"
        printf '    container_name: "%s"\n' "$CONTAINER_NAME"
        printf '    restart: unless-stopped\n'
        printf '    ports:\n'
        printf '      - "%s:%s"\n' "$HOST_PORT" "$HOST_PORT"
        printf '    environment:\n'
        printf '      RULES_FILE_PATH: "%s"\n' "$RULES_CONTAINER_PATH"
        printf '      REQUEST_LOGGING_ENABLED: "%s"\n' "$REQUEST_LOGGING"
        if [[ -n "$DENIED_FILE" ]]; then
            printf '      DENIED_PATHS_FILE_PATH: "%s"\n' "$DENIED_CONTAINER_PATH"
        fi
        printf '    volumes:\n'
        printf '      - type: bind\n'
        printf '        source: '
        yaml_quote "$RULES_FILE"
        printf '\n'
        printf '        target: %s\n' "$RULES_CONTAINER_PATH"
        printf '        read_only: true\n'
        if [[ -n "$DENIED_FILE" ]]; then
            printf '      - type: bind\n'
            printf '        source: '
            yaml_quote "$DENIED_FILE"
            printf '\n'
            printf '        target: %s\n' "$DENIED_CONTAINER_PATH"
            printf '        read_only: true\n'
        fi
    } > "$tmp"

    mv "$tmp" "$COMPOSE_FILE"
}

cleanup_project() {
    local entry base lower

    # The script removes itself; ignore interrupts while the tree is wiped.
    trap '' INT TERM
    shopt -s dotglob nullglob
    for entry in "$PROJECT_DIR"/*; do
        base="${entry##*/}"
        lower="$(printf '%s' "$base" | tr '[:upper:]' '[:lower:]')"
        if [[ "$lower" == "readme.md" || "$base" == "docker-compose.yml" ]]; then
            continue
        fi
        rm -rf "$entry"
    done
    shopt -u dotglob nullglob
}

# ---------------------------------------------------------------------------
# Preflight
# ---------------------------------------------------------------------------

step "$T_STEP_ENV"

command -v docker >/dev/null 2>&1 || die "$T_ERR_DOCKER_MISSING"

docker compose version >/dev/null 2>&1 || die "$T_ERR_COMPOSE_MISSING"

docker info >/dev/null 2>&1 || die "$T_ERR_DAEMON"

success "$T_ENV_OK"

# ---------------------------------------------------------------------------
# Questions
# ---------------------------------------------------------------------------

ask_file "yes" "$T_TITLE_RULES" "$T_HINT_RULES" "$T_EXAMPLE_RULES"
RULES_FILE="$ASK_RESULT"

ask_file "no" "$T_TITLE_DENIED" "$T_HINT_DENIED" "$T_EXAMPLE_DENIED"
DENIED_FILE="$ASK_RESULT"

ask_bool
REQUEST_LOGGING="$ASK_RESULT"

# ---------------------------------------------------------------------------
# Build
# ---------------------------------------------------------------------------

step "$(fmt "$T_STEP_BUILD" "$IMAGE_TAG")"
info "$(fmt "$T_INFO_CONTEXT" "$PROJECT_DIR")"
info "$T_INFO_BUILD_TIME"
if ! docker build --tag "$IMAGE_TAG" "$PROJECT_DIR"; then
    die "$T_ERR_BUILD"
fi
success "$(fmt "$T_BUILD_OK" "$IMAGE_TAG")"

# The application runs as UID 10001. Bind mounts keep host permissions, so a
# file readable by the current user may still be unreadable inside the container.
step "$T_STEP_MOUNT_CHECK"
if ! container_can_read "$RULES_FILE"; then
    warn "$(fmt "$T_ERR_CANNOT_READ_1" "$RULES_FILE")"
    die "$(fmt "$T_ERR_CANNOT_READ_2" "$RULES_FILE")"
fi
if [[ -n "$DENIED_FILE" ]] && ! container_can_read "$DENIED_FILE"; then
    warn "$(fmt "$T_ERR_CANNOT_READ_1" "$DENIED_FILE")"
    die "$(fmt "$T_ERR_CANNOT_READ_2" "$DENIED_FILE")"
fi
success "$T_MOUNT_OK"

# ---------------------------------------------------------------------------
# Compose file and start
# ---------------------------------------------------------------------------

step "$T_STEP_COMPOSE"
write_compose_file
docker compose -f "$COMPOSE_FILE" config >/dev/null
success "$T_COMPOSE_OK"

step "$(fmt "$T_STEP_START" "$CONTAINER_NAME")"
if ! docker compose -f "$COMPOSE_FILE" up -d --remove-orphans; then
    die "$T_ERR_UP"
fi

if ! wait_for_container; then
    warn "$(fmt "$T_ERR_HEALTH" "$HEALTH_TIMEOUT_SECONDS")"
    docker compose -f "$COMPOSE_FILE" logs --tail=120 || true
    die "$T_ERR_HEALTH_HINT"
fi
success "$T_HEALTH_OK"

# ---------------------------------------------------------------------------
# Cleanup and final message
# ---------------------------------------------------------------------------

step "$T_STEP_CLEANUP"
info "$T_CLEANUP_INFO"
cleanup_project
success "$T_CLEANUP_OK"

printf '\n%s%s%s\n\n' "$BOLD" "$T_DONE" "$NC"
printf '  %s\n' "$(fmt "$T_FINAL_PROXY" "$HOST_PORT")"
printf '  %s\n' "$(fmt "$T_FINAL_CLIENT" "$HOST_PORT")"
printf '  %s\n' "$T_FINAL_LOGS"
printf '  %s\n' "$T_FINAL_RESTART"
printf '  %s\n' "$T_FINAL_STOP"
printf '  %s\n\n' "$T_FINAL_START"
printf '  %s\n' "$T_FINAL_FILES"
printf '  %s\n' "$T_FINAL_RULES"
