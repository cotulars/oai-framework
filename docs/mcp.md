# MCP в Kotlin/JVM

`McpServer` подключает инструменты MCP к `Runner` через [официальный Kotlin SDK](https://github.com/modelcontextprotocol/kotlin-sdk). JVM вызывает сервер напрямую. Описания выбранных инструментов и результаты вызовов попадут в контекст модели. Выбирайте доверенные серверы и задавайте явный список разрешённых инструментов.

## Streamable HTTP и подтверждение действий

В примере сервер предоставляет инструмент `lookup`. Функция `confirm` должна показать пользователю имя и аргументы каждого вызова и вернуть решение.

```kotlin
import dev.oai.agents.*
import dev.oai.client.OpenAIClient

suspend fun search(
    client: OpenAIClient,
    model: String,
    endpoint: String,
    token: String,
    query: String,
    confirm: suspend (Approval) -> Boolean
): String = McpServer.withHttp(
    endpoint,
    headers = mapOf("Authorization" to "Bearer $token")
) { server ->
    val lookup = server.tools<Unit>(
        include = { it.name == "lookup" },
        name = { "directory_${it.name}" }
    )
    check(lookup.isNotEmpty())
    val assistant = agent<Unit>("Directory", model) { tools += lookup }
    val runner = Runner(client)
    var result = runner.run(assistant, query, Unit)
    while (result is RunResult.Pending) {
        val decisions = result.approvals.associate { it.id to confirm(it) }
        result = runner.resume(result, decisions)
    }
    (result as RunResult.Completed).output
}
```

- Серверу передаются исходное имя инструмента и JSON-аргументы. Используйте псевдонимы, если имена на разных серверах совпадают.
- Подтверждение включено для всех инструментов. Чтобы разрешить автоматическое выполнение проверенного инструмента, передайте `needsApproval = { it.name != "lookup" }`. Аннотации сервера сами по себе разрешений не дают.
- Используйте HTTPS вне локальной разработки и отдельный токен MCP. Библиотека не берёт ключ у `OpenAIClient`. Для старых серверов доступен `legacySse = true`.
- `timeout` по умолчанию равен 60 секундам. Он применяется отдельно к подключению, получению списка и вызову. После тайм-аута результат действия может быть неизвестен. Перед повтором проверьте состояние на сервере.

## Локальный процесс

```kotlin
McpServer.withStdio(
    command = listOf("/opt/tools/directory", "--stdio"),
    environment = mapOf("DIRECTORY_PATH" to "/srv/directory")
) { server ->
    val names = server.listTools().map { it.name }
    println(names)
}
```

Команда запускается напрямую. Наследуется ограниченный набор переменных окружения, включая `PATH` и `HOME`. Ключи передавайте явно. Стандартный поток ошибок отбрасывается. Процесс работает с правами приложения, поэтому не позволяйте модели выбирать исполняемый файл или его аргументы.

## Срок жизни и данные

Выполняйте и возобновляйте запуск внутри блока подключения. При выходе из блока, в том числе при отмене, библиотека завершает дочерний процесс или закрывает HTTP-клиент. Для сохранённого запуска создайте новое подключение и восстановите агента с теми же доверенными инструментами и правилами подтверждения.

`tools()` получает список со всех страниц. Для повторного использования последнего списка укажите `useCache = true`. `invalidateToolsCache()` сбрасывает кэш. Набор инструментов в уже созданном агенте сам не обновляется.

Одиночный текстовый результат передаётся как строка. Несколько блоков, `structuredContent` и `isError` передаются строкой JSON. Поле `_meta` результата и его блоков удаляется. Для обработки изображений, больших данных или ошибок задайте собственную функцию `render`. Бинарные блоки автоматически в мультимодальные сообщения не преобразуются.

`server.client` даёт доступ к ресурсам и подсказкам MCP. Можно передать уже подключённый клиент в `McpServer(client)` и управлять его жизненным циклом самостоятельно. Прямые вызовы `server.client` обходят подтверждения `Runner`.

Версия MCP SDK 0.16.0 использует протокол до `2025-11-25` включительно. Его тип `ToolSchema` сохраняет `properties`, `required`, `$schema` и `$defs`. Прочие ограничения верхнего уровня исходной схемы могут потеряться. Передаваемые определения используют `strict = false`. Проверяйте аргументы на сервере.

## Соответствие Python

| [Agents SDK для Python](https://openai.github.io/openai-agents-python/mcp/) | Kotlin |
|---|---|
| `MCPServerStdio` | `McpServer.withStdio` |
| `MCPServerStreamableHttp` | `McpServer.withHttp` |
| `MCPServerSse` | `McpServer.withHttp(legacySse = true)` |
| `Agent.mcp_servers` | `server.tools<C>()` → `Agent.tools` |
| `HostedMCPTool` | `hostedMcp(MCPTool(...))`. Запросы на подтверждение возвращаются в `RunResult.Pending`. |

Локальные проверки транспорта и подтверждений доступны через `./gradlew :openai-agents:test --tests '*McpServerTest'`.

## Серверные инструменты Responses

При использовании `hostedMcp` запросы к серверу MCP выполняет OpenAI. В этом случае переданные в конфигурации `authorization` и `headers` уходят в Responses API. Серверные инструменты могут повлечь дополнительные расходы.

```kotlin
import dev.oai.agents.*
import dev.oai.client.models.FileSearchTool
import dev.oai.client.models.MCPTool

fun researchAgent(model: String, storeId: String, endpoint: String) =
    agent<Unit>("Research", model) {
        hostedMcp(MCPTool(serverLabel = "catalog", serverUrl = endpoint))
        fileSearch(FileSearchTool(vectorStoreIds = listOf(storeId)), includeSearchResults = true)
        webSearch(searchContentTypes = listOf("text", "image"), imageSettings = WebSearchImageSettings(caption = true))
    }
```

`fileSearch` с `includeSearchResults` и поиск изображений включают выдачу поиска в ответ модели. Результаты доступны в `RunResult.responses`. Настройки поиска объединяются с `settings["include"]`.

Также доступны `imageGeneration()`, `codeInterpreter()`, `toolSearch()` для отложенной загрузки инструментов и `programmaticToolCalling()` для инструментов с разрешённым вызывающим `programmatic`. Настройки берутся из моделей `dev.oai.client.models`. Для ручного описания можно положить JSON-объект напрямую в `hostedTools`.
