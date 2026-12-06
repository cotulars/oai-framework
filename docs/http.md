# HTTP и потоковые ответы

`OpenAIClient` можно использовать для нескольких одновременных запросов. Закрывайте его после завершения корутин и сессий. По умолчанию клиент читает `OPENAI_API_KEY`, `OPENAI_BASE_URL`, `OPENAI_ORG_ID`, `OPENAI_PROJECT_ID` и `OPENAI_ADMIN_KEY`. Передавайте ключи только доверенному серверу. Перенаправления отключены.

## Потоковый ответ

```kotlin
import dev.oai.client.*
import kotlinx.coroutines.flow.onEach

suspend fun answer(model: String, question: String) = OpenAIClient().use { client ->
    val response = client.responses.stream(model, question)
        .onEach { event -> if (event is ResponsesEvent.TextDelta) print(event.delta) }
        .finalResponse()
    response.outputText
}
```

Каждый сбор холодного `Flow` отправляет новый запрос. Используйте `onEach` перед `finalResponse()`, чтобы читать события и получить итог за один запрос. Итогом может быть и ответ со статусом `failed` или `incomplete`. Если поток оборвался без завершающего события, `finalResponse()` выбросит исключение. Для Chat Completions есть `finalCompletion()`, который собирает варианты ответа, фрагменты вызовов инструментов и статистику использования.

## Структурированный результат

Для генерации сериализаторов в проекте приложения нужен плагин Kotlin Serialization.

```kotlin
import dev.oai.client.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable
data class Translation(val text: String, val notes: List<String>?)

suspend fun translate(client: OpenAIClient, model: String, input: String): Translation {
    val body = buildJsonObject {
        put("model", model)
        put("instructions", "Translate the input to Russian.")
        put("input", input)
    }
    return client.responses.parse(body, Translation.serializer()).value
}
```

`parse` отправляет строгую JSON Schema и возвращает разобранное значение вместе с исходным ответом. Для Chat Completions значение содержит список вариантов. Автоматическая схема поддерживает классы, примитивы, перечисления и списки. Все поля обязательны, nullable-поля допускают явный `null`. Для рекурсивных, полиморфных и нестандартных типов укажите собственный аргумент `schema`. Отказ модели и незавершённый ответ дают `OutputRefusedException` и `IncompleteOutputException`.

## Файлы и страницы

```kotlin
suspend fun files(client: OpenAIClient, contents: ByteArray) {
    val file = client.files.create(
        body = buildJsonObject { put("purpose", "assistants") },
        files = listOf(FilePart("file", "notes.txt", contents, "text/plain")),
    )
    client.files.listPages().collect { page -> println(page.json["has_more"]) }
    client.files.contentBytes(requireNotNull(file.id)).collect { bytes ->
        println("Received ${bytes.size} bytes")
    }
}
```

Файлы для отправки хранятся в памяти. Для скачивания доступны `contentBytes` с потоковым чтением и `content` с полным телом и заголовками. Методы `listPages` запрашивают следующую страницу только после обработки предыдущей.

## Ошибки и повторы

По умолчанию клиент допускает две повторные попытки при сбое соединения или HTTP 408, 409, 429, 5xx. Он учитывает `x-should-retry` и `Retry-After`. При указанной сервером задержке свыше двух минут ошибка сразу возвращается вызывающему коду. После получения успешных заголовков клиент не повторяет запрос при обрыве потока.

При сбое до получения заголовков сервер уже мог выполнить действие. Для операций с побочными эффектами можно отключить повторы через `RequestOptions(maxRetries = 0)`. Настройка `timeoutMillis` задаёт предел ожидания сетевых данных, по умолчанию 10 минут. Установление соединения ограничено пятью секундами. Для ограничения общей длительности используйте `withTimeout`.

Исключение `ApiException` содержит `status`, `requestId`, `code`, `type`, `param` и `detail`. Низкоуровневый `client.request` возвращает `ApiResponse` с HTTP-заголовками, идентификатором запроса и телом. Полное тело ответа может содержать приватные данные.

## Промежуточные результаты и функции

`stream(…).snapshots()` выдаёт состояние после каждого события вместе с исходными данными. В Responses накапливаются текст, отказы и аргументы функций. Прочие события доступны через `event.raw`. Полные объекты от сервера заменяют промежуточные. В Chat Completions доступны накопленные варианты ответа и вызовы инструментов. В Assistants сохраняются сообщения и шаги выполнения. Метод `finalRun()` возвращает итог, включая состояние `requires_action`.

Методы `partialOutput()` и `partialArguments(index)` извлекают завершённые поля JSON-объекта для показа в интерфейсе. Промежуточные поля могут измениться. Для проверок и действий используйте полный ответ. Если нужен только итог, `finalResponse()` и `finalCompletion()` обходятся без создания копии на каждое событие.

```kotlin
@Serializable
data class City(val name: String)

suspend fun requestedCities(client: OpenAIClient, body: JsonObject): List<City> {
    val forecast = FunctionSpec("forecast", City.serializer(), "Look up the weather in a city")
    val calls = client.responses.parse(body, tools = listOf(forecast)).value
    return calls.map { it.argumentsFor(forecast) }
}
```

В этой перегрузке `parse` клиент отправляет определения функций и разбирает аргументы, не вызывая функции. Вызов содержит идентификатор `callId` и ссылку на зарегистрированную функцию. Для потока передайте определения `responsesTool()` или `chatTool()` в массиве `tools` запроса и вызовите `parseCalls(tools)` у итогового ответа.

## Вебхуки и фоновые задачи

Передайте в `client.webhooks.unwrapEvent(rawBytes, headers)` исходные байты HTTP-тела без повторной сериализации. Метод проверит подпись и время, затем вернёт `WebhookEvent`. Свойство `variant` содержит модель известного события, `json` сохраняет все поля. Для получения одного JSON-объекта используйте `unwrap`. Секрет передают явно или задают в `OPENAI_WEBHOOK_SECRET`. Приложению нужно отдельно отслеживать повторные доставки по `webhook-id`.

Методы `poll` и `createAndPoll` используют интервал из ответа сервера или заданный в `Polling`. Проверяйте итоговый статус задачи, включая ошибки и ожидание действий. Ограничить время ожидания можно с помощью `withTimeout`. Отмена ожидания не отменяет задачу на сервере. `uploads.uploadFileChunked(path, purpose, mimeType)` читает файл частями размером до 64 МиБ.
