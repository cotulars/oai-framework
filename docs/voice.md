# Голосовые агенты

## Попробовать GPT-Live с микрофоном

Запустите [пример Clock](../examples/src/main/kotlin/dev/oai/examples/Voice.kt) в терминале с переменной окружения `OPENAI_API_KEY`. Используйте наушники и разрешите терминалу доступ к микрофону. Нужны устройства Java Sound, поддерживающие моно PCM16 LE с частотой 24 кГц.

```sh
./gradlew :examples:voice --console=plain
```

Спросите «Который сейчас час по UTC?» и попробуйте перебить ответ. GPT-Live решает, когда говорить и когда передать задачу. Kotlin-агент может вызвать `utc_time`, прочитать системные часы и вернуть результат в голосовой разговор. Чтобы завершить сессию, нажмите Enter. Пример передаёт звук микрофона, в том числе тишину, и выводит расшифровку речи в терминал.

Модели задаются через `OPENAI_LIVE_MODEL` и `OPENAI_MODEL`. По умолчанию используются `gpt-live-1.1` и `gpt-4.1-mini`. **Сессия Live и запросы агента оплачиваются отдельно** по [тарифам OpenAI](https://developers.openai.com/api/docs/pricing).

## Выбрать способ делегирования

- Для клиентского обработчика задайте `delegation.type = "client"` при запуске и читайте события через `Runner(client).streamLive(session, agent, context)`. Агент сохраняет историю, поддерживает передачу управления и возобновление после решения о подтверждении.
- Для сервера Responses укажите `delegation.type = "responses"`, модель в `delegation.responses.model` и `VoiceTools(tools, context).definitions()` в `delegation.responses.tools`. Читайте события через `voiceTools.stream(session)`. После завершения ответа обработчик возвращает результаты Kotlin-функций и запрашивает продолжение. Другие локальные инструменты и подтверждения серверных MCP-вызовов требуют собственного обработчика.

При клиентском делегировании событие содержит идентификатор и время, но в нём нет текста задания. `streamLive` группирует новые фрагменты расшифровки речи пользователя и ассистента до указанного времени и передаёт их агенту как данные пользователя. Сохраняются максимум 1024 последних фрагмента между заданиями. Если фрагменты пришли с задержкой, описание задания может оказаться неполным. Через аргумент `input` можно сформировать запрос из `LiveTask` и контекста приложения. Если вернуть пустую строку, агент попросит уточнить запрос без вызова инструментов.

Результат отправляется через `session.commentary.append` с исходным идентификатором делегирования. Модель может его перефразировать. Подтверждение приёма не гарантирует воспроизведения. Перебивание речи само по себе не отменяет уже запущенный инструмент. Для отмены или замены действий нужна логика приложения. Подробности описаны в [руководстве OpenAI по делегированию](https://developers.openai.com/api/docs/guides/live-delegation).

## Realtime

`RealtimeAgent` обновляет инструкции и функции в одной Realtime-сессии. `RealtimeHandoff` передаёт разговор другому голосовому агенту. Чтобы поручить работу обычному агенту с собственным циклом запуска, зарегистрируйте `agent.asTool(runner, name, description)`.

```kotlin
import dev.oai.agents.*
import dev.oai.client.*
import java.time.Instant
import kotlinx.serialization.json.*

suspend fun askForTime(client: OpenAIClient, model: String) {
    val time = FunctionTool<Unit>("utc_time", "Read the UTC clock") { _, _ ->
        Instant.now().toString()
    }
    val clock = RealtimeAgent("Clock", "Use utc_time to tell the UTC time.", listOf(time))
    client.realtime.connect(model).use { session ->
        clock.stream(session, Unit).collect { event ->
            when (event) {
                is RealtimeAgentEvent.Active -> session.createResponse()
                is RealtimeAgentEvent.Blocked -> error("Blocked by ${event.guardrail}")
                is RealtimeAgentEvent.Raw -> when (val raw = event.event) {
                    is RealtimeEvent.TranscriptDelta -> print(raw.delta)
                    is RealtimeEvent.ResponseDone -> {
                        val output = raw.response.getValue("output").jsonArray
                        if (output.none { it.jsonObject["type"] == JsonPrimitive("function_call") }) {
                            session.close()
                        }
                    }
                    is RealtimeEvent.Error -> error("Realtime command rejected")
                    else -> Unit
                }
                else -> Unit
            }
        }
    }
}
```

Сбор событий продолжается до закрытия сокета или отмены корутины. Начинайте ввод после первого `Active`. Последующие `Active` означают передачу управления, при которой обработчик сам запрашивает продолжение. Не меняйте конфигурацию параллельно с `RealtimeAgent`. Для самостоятельного управления сессией передайте `voiceTools.realtimeDefinitions()` в `session.update` и собирайте `voiceTools.stream(session)`.

При запуске и каждой передаче управления можно формировать инструкции из контекста с помощью `dynamicInstructions`. У `RealtimeHandoff` есть проверка доступности `enabled` и проверки аргументов `inputGuardrails`.

### Решение оператора

Включите `interactiveApprovals = true`, чтобы управлять подтверждениями через события. При получении `ApprovalRequired` передайте объект в интерфейс оператора. После проверки имени и аргументов вызовите `approve()` или `reject()`. Принимается только первое решение в действующей сессии. Пока оператор выбирает, чтение звука продолжается. Не блокируйте обработчик событий в ожидании решения.

Вместо интерактивного режима можно передать приостанавливаемую функцию `approve`. В обоих режимах `preApprovalChecks = true` включает проверки аргументов до запроса подтверждения. Во время выполнения инструмента они запускаются повторно. События `ToolStarted`, `ToolDenied` и `ToolFinished` содержат аргументы, а последнее также содержит результат. Учитывайте это при записи журналов.

### Перебивание и воспроизведение

Проверки `outputGuardrails` получают накопленный текст или расшифровку ответа каждые `checkInterval` символов и в конце. Проверка приостанавливает сбор событий. При блокировке обработчик отменяет активный ответ по ID, подавляет дальнейшие события этого ответа и сообщает `Blocked`. Часть речи уже могла прозвучать.

По умолчанию повторной генерации нет. Параметр `maxGuardrailCorrections = 1` разрешает один дополнительный запрос за сессию. После завершения заблокированного ответа обработчик отправляет сообщение пользователя с названием сработавшей проверки и запрашивает замену. Он пропускает запрос, если сокет уже получил уведомление о новом ответе или новой реплике пользователя. Проверка актуальности и постановка команд в очередь синхронизированы локально. Результат их обработки зависит от сервера. Повторная генерация оплачивается.

Для согласования истории Realtime с фактическим воспроизведением создайте `RealtimePlaybackTracker()` на время одной сессии и передайте его через `agent.stream(session, context, playback = tracker)`.

1. Во время воспроизведения регулярно вызывайте `tracker.played(itemId, audioEndMs, contentIndex)` с позицией от начала соответствующей части аудио. Начальная позиция равна нулю.
2. По завершении генерации и полного воспроизведения вызовите `tracker.finished(itemId, contentIndex)`.
3. При `RealtimeAgentEvent.AudioInterrupted` остановите проигрыватель и удалите локальный буфер указанного ответа. Обработчик отправляет `conversation.item.truncate` до последней сообщённой позиции. Это работает и после завершения генерации, если у пользователя ещё воспроизводится звук.

Чтобы остановить активную генерацию вручную, вызовите `session.cancelResponse(responseId)`. Для ручной остановки уже сгенерированного аудио остановите проигрыватель и вызовите `tracker.truncate(session, responseId)`. Без трекера приложение само обрабатывает `RealtimeEvent.SpeechStarted` и отправляет `session.truncateItem(itemId, audioEndMs)`.

## Обработка записей

```kotlin
val pipeline = VoicePipeline(client)
pipeline.stream(agent, AudioInput(wavBytes), context).collect { event ->
    if (event is VoiceEvent.Audio) outputStream.write(event.bytes)
}
```

Сначала обработчик распознаёт полную запись, затем запускает агента и синтезирует ответ после проверки его вывода. По умолчанию звук поступает частями в формате PCM. Для нескольких записей передайте `Flow<AudioInput>`. Для готовых реплик используйте `streamTranscripts`. Можно подставить собственные `Transcriber` и `SpeechSynthesizer`. Повторный сбор потока записей запускает обработку заново.

## Непрерывное распознавание речи

Для потока PCM-кадров используйте `StreamingTranscriber`. Передавайте моно PCM16 LE с частотой 24 кГц. Обработчик использует отдельный оплачиваемый Realtime-сокет и выдаёт окончательные расшифровки в порядке завершения реплик.

В режиме `streamVad` [сервер определяет границы речи по паузам](https://developers.openai.com/api/docs/guides/realtime-vad). По умолчанию используется `gpt-4o-mini-transcribe`. Передавайте кадры микрофона, включая тишину, как `Flow<ByteArray>`. Можно менять порог громкости, время тишины и длину участка перед началом речи.

```kotlin
val transcripts = StreamingTranscriber(client).streamVad(
    microphoneFrames, ServerVad(silenceDurationMillis = 700),
)
VoicePipeline(client).streamTranscripts(agent, transcripts, context).collect { event ->
    if (event is VoiceEvent.Audio) outputStream.write(event.bytes)
}
```

В конце потока обработчик добавляет тишину, отключает детектор и ждёт окончания расшифровки обнаруженных реплик. При отмене корутины сокет закрывается сразу. Тихую или слишком короткую речь детектор может пропустить.

В режиме `stream` границы задаёт приложение с помощью `TranscriptionInput.Commit`, например при отпускании кнопки записи. По завершении ввода остаток аудио отправляется автоматически.

```kotlin
val input = kotlinx.coroutines.flow.flowOf(
    TranscriptionInput.Audio(firstPhrasePcm),
    TranscriptionInput.Commit,
    TranscriptionInput.Audio(secondPhrasePcm),
)
val transcripts = StreamingTranscriber(client).stream(input)
VoicePipeline(client).streamTranscripts(agent, transcripts, context).collect { event ->
    if (event is VoiceEvent.Audio) outputStream.write(event.bytes)
}
```

В ручном режиме по умолчанию используется `gpt-live-transcribe`. [Эта модель не поддерживает серверное определение границ](https://developers.openai.com/api/docs/guides/realtime-transcription).

## Исполнение и ошибки

Собирайте поток событий WebSocket ровно один раз. Обработчик исполняет задания последовательно в отдельной корутине. Он останавливается при переполнении очереди из 16 задач, исключении инструмента или обрыве соединения. Повторные идентификаторы пропускаются в пределах одного запуска. Нет автоматического переподключения или повтора команд. Уже выполненные внешние действия не откатываются. Для важных операций обеспечьте идемпотентность в своём хранилище.

`VoiceTools` принимает функции для прямого вызова без пространства имён и отложенной загрузки. Инструменты с `needsApproval = true` по умолчанию отклоняются. Передайте `approve` для проверки прав и получения решения оператора. Расшифровка речи может содержать ошибки. Проверяйте аргументы и разрешения до изменения данных.
