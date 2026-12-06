# Модели запросов и ответов

Типы в пакете `dev.oai.client.models` генерируются из [OpenAPI](../spec/openapi.json). Их имена соответствуют компонентам спецификации. Для вложенных объектов без имени генератор использует имя родительского типа и поля. Имена параметров и свойств записаны в camelCase. На сервер уходят оригинальные имена из JSON.

```kotlin
import dev.oai.client.OpenAIClient
import dev.oai.client.models.*
import kotlinx.serialization.json.*

suspend fun ask(client: OpenAIClient, model: String): String {
    val request = CreateResponse(
        model = model,
        input = InputParam("Чем отличаются SSE и WebSocket?"),
        additionalFields = buildJsonObject { put("instructions", JsonNull) }
    )
    check(request.isNull("instructions"))
    check(!request.has("temperature"))
    return client.responses.create(request).outputText
}
```

## Поля

По умолчанию необязательный параметр со значением Kotlin `null` отсутствует в запросе. Для явного JSON `null` задайте `JsonNull` через `additionalFields`. Если параметр обязателен по схеме и допускает `null`, Kotlin `null` у такого параметра записывается в JSON. При совпадении имён переданное типизированное значение имеет приоритет над `additionalFields`.

Классы объектов принимают и готовый `JsonObject`. Свойство `json` сохраняет все поля, в том числе неизвестные SDK. Большинство типизированных свойств допускают отсутствие значения. Методы `has` и `isNull` принимают оригинальные имена полей. У `Response.outputText` есть вычисляемое значение из текстовых элементов ответа.

Перечисления строк оставлены открытыми. Для целых чисел используется `Long`, для чисел с плавающей точкой — `Double`. Конструкторы и свойства не заменяют проверку JSON Schema. Сервер проверяет ограничения и допустимость комбинаций параметров. Если тип данных изменится, чтение типизированного свойства может вызвать исключение. Исходный JSON остаётся доступным.

## Объединения и события

`InputParam` принимает строку или список `InputItem`. Чтобы прочитать объединение примитивов и объектов, выберите соответствующий метод, например `asString()` или `asListOfInputItem()`. Выбор метода с несовместимым типом может вызвать исключение.

Если поле-дискриминатор однозначно определяет вариант объекта, свойство `variant` возвращает модель этого варианта. При неизвестном или неоднозначном значении оно возвращает `null`.

```kotlin
suspend fun show(client: OpenAIClient, request: CreateResponse) {
    client.responses.stream(request).collect { event ->
        when (val part = event.variant) {
            is ResponseTextDeltaEvent -> print(part.delta.orEmpty())
            else -> Unit
        }
    }
}
```

## Файлы окружений и артефакты

Методы расширения в `dev.oai.client` позволяют подготовить файлы перед созданием окружения или загрузить файл в существующее. Для `prepareDirectory` нужно явно указать шаблоны отбора. Сегмент `**` включает вложенные папки любой глубины. В остальных сегментах применяется glob-синтаксис файловой системы JVM. Одна загрузка целиком помещается в память. Используйте доверенную локальную папку, которую никто параллельно не изменяет.

```kotlin
import dev.oai.client.*
import java.nio.file.Path

suspend fun uploadExample(client: OpenAIClient, environmentId: String, file: Path): String {
    val staged = client.beta.agents.environments.files.upload(
        environmentId, file, "/workspace/notes.txt"
    )
    return staged.uploadedFileId
}
```

Загруженные объекты Files API остаются под управлением приложения. После частичного сбоя список известных ID доступен в `AgentFilePreparationException.prepared.uploadedFileIds` или `AgentFileStagingException.uploadedFileId`. При отмене соответствующее исключение добавляется в `suppressed` исходного исключения отмены. Когда файл больше не нужен, удалите его через `client.files.delete(id)`.

Для результата запуска вызовите `client.beta.agents.sessions.artifacts.forResult(result)`. Методы `content(path)` и `download(path, to)` требуют единственного точного совпадения идентификаторов сессии, хода и пути артефакта. `download` принимает явный локальный путь и заменяет существующий файл после успешной загрузки.
