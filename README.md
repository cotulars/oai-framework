# OpenAI для Kotlin/JVM

Независимый SDK для публичного OpenAI API и локального запуска агентов. Работает на JVM 17+ без Python. Доступ к модели и тарификация зависят от проекта OpenAI API. Авторизация через аккаунт ChatGPT не поддерживается.

## Подключение

Для версий в [Maven Central](https://central.sonatype.com/artifact/io.github.cotulars/openai-agents) достаточно `mavenCentral()`. Дополнительный [Maven-репозиторий на GitHub Pages](https://cotulars.github.io/oai-framework/) доступен без авторизации, в том числе пока Central проверяет новый выпуск. Номер последней стабильной версии указан в [GitHub Releases](https://github.com/cotulars/oai-framework/releases/latest). Для Kotlin 2.4.21 добавьте в Gradle-проект приложения следующую конфигурацию.

```kotlin
repositories {
    mavenCentral()
    maven("https://cotulars.github.io/oai-framework/") {
        content { includeGroup("io.github.cotulars") }
    }
}

dependencies {
    implementation("io.github.cotulars:openai-agents:0.1.0") // включает клиент
    // Для одного клиента используйте implementation("io.github.cotulars:openai-client:0.1.0")
}
```

Для локального репозитория выполните `./gradlew build checkKotlinAbi publish` и укажите путь к `build/maven`. Ключ для сборки не нужен. Пакеты Kotlin по-прежнему импортируются из `dev.oai.*`.

Клиент читает `OPENAI_API_KEY` из окружения. Создайте один экземпляр на время работы приложения и закройте его при остановке. В отдельной программе удобно использовать `use`.

## Потоковый ответ и агент

```kotlin
import dev.oai.agents.*
import dev.oai.client.*
import java.time.Instant

suspend fun main() {
    OpenAIClient().use { client ->
        client.responses.stream("gpt-4.1-mini", "Привет!").collect { event ->
            if (event is ResponsesEvent.TextDelta) print(event.delta)
        }

        val clock = agent<Unit>("Clock", "gpt-4.1-mini") {
            instructions = "Для ответа используй utc_time."
            tool("utc_time", "Узнать время в UTC") { _, _ -> Instant.now().toString() }
        }
        when (val result = Runner(client).run(clock, "Который час?", Unit)) {
            is RunResult.Completed -> println(result.output)
            is RunResult.Pending -> println("Нужно подтверждение")
        }
    }
}
```

## Запуск примеров

**Эти команды отправляют платные запросы.** Для локального запуска в zsh можно загрузить собственный доверенный файл `.env.local` командой `set -a; source .env.local; set +a`. Gradle и библиотека не читают файл автоматически.

| Команда | Сценарий |
|---|---|
| `./gradlew :examples:run` | Ответ по SSE |
| `./gradlew :examples:run --args=agent` | Агент с инструментом чтения даты |
| `./gradlew :examples:voice --console=plain` | Разговор с GPT-Live через микрофон и динамики |
| `./gradlew :examples:smoke` | Ограниченные проверки SSE, инструмента и трёх WebSocket-протоколов без микрофона |
| `./gradlew :examples:smoke --args="live-agent /path/status.pcm"` | Отправка указанного аудиофайла в GPT-Live для проверки делегирования |

Также можно проверить распознавание этой же записи через `--args="stt /path/status.pcm"` или `--args="vad /path/status.pcm"`. Обе команды отправляют указанный файл в OpenAI.

Для проверки голосового агента нужен вопрос «What is the current status? Please look it up.» в моно PCM16LE, 24 кГц, без заголовка, до 10 секунд. Проверка ожидает один вызов инструмента и устный ответ со словом «green». Тесты smoke ограничивают время, число ходов и токены. Денежного лимита на ключ или приложение они не устанавливают.

## Руководства

- [HTTP, SSE и структурированные ответы](docs/http.md) · [типизированные модели и файлы](docs/models.md) · [ресурсы и облачные агенты](docs/resources.md)
- [Live, Realtime и Responses WebSocket](docs/websockets.md) · [голосовые агенты](docs/voice.md)
- [Агенты и инструменты](docs/agents.md) · [MCP](docs/mcp.md) · [трассировка и история](docs/tracing.md)

Для локальной истории доступны `InMemorySession` и `SQLiteSession(id, path)`. Для SQLite добавьте `runtimeOnly("org.xerial:sqlite-jdbc:3.51.3.0")`. Для удалённой истории используйте `ConversationsSession.create(client)`. Запуски с общей историей выполняйте последовательно. Трассировка по умолчанию выключена.

## Совместимость и проверка

Эталоны — [openai-python 3.65.0](https://github.com/openai/openai-python/tree/v3.65.0), [openai-agents 0.26.2](https://github.com/openai/openai-agents-python/tree/v0.26.2) и [OpenAPI](https://github.com/openai/openai-openapi) в ревизии `d7c0e715ec6c6a06f9eb8d20cc3d5a0949a7096a`. SDK сохраняет и устаревшие методы из схемы. Их присутствие не гарантирует доступность на сервере.

- [HTTP-операции](spec/operations.tsv) — 421 путь с методом и 8 дополнительных имён. Шесть операций есть только в OpenAPI. На каждый метод приходится один контрольный запрос.
- [Функции Python-клиента](spec/helpers.tsv) — соответствия, тесты и пределы покрытия.
- [Agents SDK](spec/agents.tsv) — покрытие по сценариям. Строки `partial` отмечают различия в поведении. Сторонние провайдеры и внешние среды исполнения исключены.

Проверенные сценарии не гарантируют совпадения всех параметров, ошибок и последовательностей событий. Для проверки снимков Python нужен отдельный Python 3.13. Сами тесты используют локальные серверы и фиктивные ключи.

```sh
python3 -m venv .venv
. .venv/bin/activate
pip install -r tools/requirements.txt
python tools/reference.py --check
python tools/socket_reference.py --check
python tools/agents_reference.py
python tools/models.py --check
python tools/resources.py --check
./gradlew build checkKotlinAbi
python tools/check_helpers.py --strict
python tools/check_agents.py --strict
```

Сгенерированные исходники включены в проект. После изменения схемы выполните `python tools/models.py` и `python tools/resources.py`. После проверки изменений публичных сигнатур обновите эталон через `./gradlew updateKotlinAbi`. CI сверяет исходники, снимки запросов, сигнатуры и результаты JUnit. Флаг `--strict` запрещает непокрытые и частично покрытые сценарии в реестрах.

Команда `./gradlew sdkArchive` создаёт ZIP в `build/distributions`. В архив входят исходники, Gradle Wrapper, тесты, документация и локальный Maven-репозиторий с двумя пакетами. Локальные файлы `.env*` исключены.

[Результаты локальных и реальных проверок версии 0.1.0](docs/verification.md)

## Выпуск версий

В `dev` ведётся разработка, в `beta` проверяется кандидат, в `release` публикуется стабильная версия. Перенос изменений между ветками выполняется вручную через pull request. CI проверяет push в эти три ветки и pull request. Публикация запускается только из `release` после успешных тестов.

Нижняя граница версии задаётся в `gradle.properties` через `sdkVersion`. Если она не выше последнего тега, CI повышает patch-номер. Для minor- или major-релиза укажите новую версию явно. При повторном запуске для того же тега или изменении только README и скриптов выпуска CI сохраняет тег и исходные архивы, повторно разворачивает Pages и сверяет артефакты Central. GitHub Pages восстанавливает предыдущие версии из GitHub Releases, поэтому удаление релизов может убрать пакеты из репозитория.

Maven Central получает подписанный архив через Central Publisher Portal, когда в GitHub настроены `CENTRAL_USERNAME` и `CENTRAL_PASSWORD` для подтверждённого namespace `io.github.cotulars`. Если версия ещё не опубликована и токена нет, задание Central завершится ошибкой. Публикация на Pages выполняется независимо. После подключения токена перезапустите задание `central` нужного выпуска. Подпись выполняется отдельным ключом в окружении `maven-central`. Для проверки подписи используйте отпечаток `EC8AE4B61368AA2BD72DE5FE311960619F697571`.

[Лицензия MIT](LICENSE) · [Лицензия схемы OpenAI](spec/LICENSE-openapi)
