# Сессии WebSocket

Все сессии доступны в `openai-client`. При соединении клиент использует свой базовый URL и заголовки авторизации. Дополнительные заголовки, включая `OpenAI-Safety-Identifier`, передаются аргументом `headers`.

| Python | Kotlin | Когда возвращается сессия |
|---|---|---|
| `live.connect()` + `session.start(...)` | `live.connect(session)` | После `session.started` |
| `live.forks.connect(...)` + `session.start(...)` | `live.fork(sessionId, session)` | После `session.started` |
| `live.sideband.connect(...)` | `live.attach(sessionId)` | После подключения, без повторного запуска |
| `realtime.connect(model=...)` | `realtime.connect(model)` | После `session.created` |
| `realtime.connect(call_id=...)` | `realtime.attach(callId)` | После подключения |
| `realtime.connect(extra_query={"intent":"transcription"})` | `realtime.connectTranscription()` | После подключения |
| `responses.connect()` | `responses.connect()` | После подключения |
| `realtime.translations.connect(model=...)` | `realtime.translations.connect(model)` | После `session.created` |
| `beta.realtime.connect(model=...)` | `beta.realtime.connect(model)` | После `session.created` |
| `beta.responses.connect()` | `beta.responses.connect()` | После подключения |

## Несколько запросов в одном соединении

Используйте `receive()` для чтения по одному событию, если хотите продолжить диалог после завершения первого ответа.

```kotlin
import dev.oai.client.*
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*

suspend fun dialogue(client: OpenAIClient, model: String, questions: List<String>) {
    client.responses.connect().use { session ->
        var previous: String? = null
        for (question in questions) {
            withTimeout(60_000) {
                session.create(model, question, previous)
                while (true) {
                    when (val event = session.receive()) {
                        is ResponsesEvent.TextDelta -> print(event.delta)
                        is ResponsesEvent.Completed -> {
                            previous = event.response.getValue("id").jsonPrimitive.content
                            println()
                            break
                        }
                        is ResponsesEvent.Failed, is ResponsesEvent.Incomplete,
                        is ResponsesEvent.Error -> error(event.type)
                        else -> Unit
                    }
                }
            }
        }
    }
}
```

Для [Responses WebSocket](https://developers.openai.com/api/docs/guides/websocket-mode) можно передать тело запроса в `session.create(JsonObject)`, включая `stream_id` для параллельных запросов, или добавить указание к активному запросу через `steer(input, previousResponseId)`.

## Голос и завершение диалога

Для [Live](https://developers.openai.com/api/docs/guides/voice-websockets) задайте модель, формат аудио и режим делегирования в `LiveSessionCreateParams` или `JsonObject` при подключении. Отправляйте байты согласованного формата через `appendAudio(bytes)` параллельно с чтением `events`. Событие запуска тоже доступно читателю. При [клиентском делегировании](https://developers.openai.com/api/docs/guides/live-delegation) передайте идентификатор задачи из `LiveEvent.DelegationCreated.id` в `appendThinking` и `appendCommentary`. В режиме Responses вложенные события доступны через `LiveEvent.Response.event`.

Остановите отправку аудио и вызовите `finish()`, продолжая читать события. Метод отправит `session.close`, дождётся `session.closed` и вернёт окончательную статистику `usage`. При обрыве или тайм-ауте до этого события итоговая статистика неизвестна. На дополнительном соединении `finish()` завершает весь разговор. Чтобы только отключиться, вызовите `close()`.

В [Realtime](https://developers.openai.com/api/docs/guides/realtime-conversations) при прерывании остановите локальное воспроизведение и отбросьте непроигранный звук. Если сервер ещё генерирует ответ, отмените его через `cancelResponse()`. Вызовите `truncateItem(itemId, audioEndMs)` с фактически воспроизведённой длительностью, чтобы удалить из истории неуслышанную часть.

## Ошибки и время жизни

- Читайте события одним способом. Для непрерывного чтения собирайте `session.events` в одной корутине. Прекращение сбора, в том числе через `first()` или `take()`, закрывает соединение. При ручном чтении оберните сессию в `use`.
- В `event.raw` сохраняется полный JSON, в `event.variant` доступна модель из схемы, если тип известен. Через `send()` можно отправлять и модель, и JSON. Успешная отправка в очередь не гарантирует исполнение команды сервером.
- В `SocketOptions` настраиваются тайм-аут подключения, размер входной очереди в событиях, предел исходящей очереди в байтах и параметры URL. Переполнение входной очереди прерывает соединение. Переполнение исходящей очереди отклоняет команду.
- Ошибка установления соединения или обрыв вызывают `SocketException`, превышение тайм-аута — `TimeoutCancellationException`. Ошибки API в работающей сессии приходят как события. Автоматического переподключения и повторной отправки нет.
