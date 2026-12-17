# Govorilka API

Простое HTTP-API на Java, которое оборачивает утилиту **`Govorilka_cp.exe`** и
позволяет получать синтезированную речь (WAV) по HTTP-запросу — в том числе
напрямую из браузера (включая фоновое воспроизведение и кросс-доменные запросы).

## 💡 Зачем это было реализовано

Проект — **мостик между браузером и Windows-утилитой синтеза речи**. В экосистеме `UniversalAgentProxy` клиент `ChatDemoNodeJS` работает в браузере и умеет «читать вслух» ответы LLM, но сам браузер синтезировать речь не умеет (точнее, `SpeechSynthesis` зависит от голосов ОС и не даёт нужного качества/голоса). А `Govorilka_cp.exe` — это **Windows-приложение с CLI-интерфейсом**, которое браузер напрямую вызвать не может.

Отсюда задача: **обернуть `Govorilka_cp.exe` в HTTP-API**, чтобы клиент мог получить готовый WAV по обычному запросу — в том числе из браузера, включая `file://`, фоновое воспроизведение и кросс-доменные запросы.

Ключевые требования, которые определили дизайн:

- **Один запрос — один WAV.** Никаких «сначала создай задачу, потом скачай результат». Клиент шлёт текст — получает `audio/wav`. Это ровно то, что нужно кнопке «прочитать вслух» в чате.
- **CORS из коробки.** `ChatDemoNodeJS` может быть открыт как `http://localhost:8090`, как статика с `file://`, с телефона в локальной сети — API должен отвечать на все origins и корректно обрабатывать preflight `OPTIONS`.
- **GET и POST.** GET удобен для `audio.src` (одна строка — и играет), POST — для длинных текстов и `fetch → blob()`.
- **Прямое воспроизведение без диска.** Ответ можно присвоить в `audio.src` или получить как `blob` и проиграть через `URL.createObjectURL` — никаких промежуточных файлов на клиенте.
- **Автоочистка.** WAV-файлы временные: удаляются сразу после отдачи, «осиротевшие» (старше суток) подчищаются при старте сервера.
- **Гибкие `voice` и `speed`.** Управляются параметрами запроса, чтобы клиент мог дать пользователю выбор голоса и скорости.

По сути это **адаптер «браузер → Windows CLI»**: минимальный HTTP-слой, который превращает локальную утилиту в сетевой сервис, пригодный для использования из веб-клиента. Без него функция «прочитать вслух» в `ChatDemoNodeJS` осталась бы либо за бортом, либо требовала бы отдельного нативного приложения на каждом устройстве.

Проект сознательно **локальный**: CORS `*`, без авторизации, рассчитан на запуск на той же машине (или в локальной сети), где стоит `Govorilka_cp.exe`. Для публичного размещения нужны аутентификация и ограничение origin — но это уже за рамками текущей задачи.

---

## Содержание

- [Возможности](#возможности)
- [Требования](#требования)
- [Структура проекта](#структура-проекта)
- [Установка и запуск](#установка-и-запуск)
- [HTTP API](#http-api)
  - [GET /api/tts](#get-apitts)
  - [POST /api/tts](#post-apitts)
  - [GET /api/health](#get-apihealth)
  - [GET /api/voices](#get-apivoices)
- [Примеры вызова](#примеры-вызова)
- [Интеграция с веб-страницей](#интеграция-с-веб-страницей)
- [Как это работает](#как-это-работает)
- [Настройка](#настройка)
- [Ограничения и известные особенности](#ограничения-и-известные-особенности)
- [Устранение неполадок](#устранение-неполадок)
- [Лицензия](#лицензия)

---

## Возможности

- 🎙️ **Один запрос — один WAV.** Текст отправляется в запросе, аудио приходит в ответе
  (`Content-Type: audio/wav`). Никаких «сначала создай, потом скачай».
- 🌐 **CORS из коробки.** Работает с любой веб-страницы, включая `file://`,
  `http://localhost:*` и другие origins. Поддержан preflight (`OPTIONS`).
- 🖱️ **GET и POST.** Текст можно передавать как параметром URL, так и в теле
  запроса (JSON, form-urlencoded или чистый `text/plain`).
- 🔊 **Прямое воспроизведение.** Ответ можно присвоить в `audio.src` (GET) или
  получить через `fetch` → `blob()` (POST) и проиграть без сохранения на диск.
- 🧹 **Автоочистка.** Временные WAV-файлы удаляются сразу после отдачи ответа,
  а «осиротевшие» (старше суток) — при следующем старте сервера.
- ⚙️ **Конфигурируемые `voice` и `speed`.** Управляются параметрами запроса.

---

## Требования

| Компонент | Версия |
|-----------|--------|
| JDK       | 21+    |
| Maven     | 3.8+   |
| ОС        | Windows (для `Govorilka_cp.exe`) |
| Govorilka | `Govorilka_cp.exe` в каталоге `Govorilka_cp/` |

---

## Структура проекта

```
GovorilkaAPI/
├── pom.xml
├── README.md
├── Govorilka_cp/
│   └── Govorilka_cp.exe          ← положите сюда
├── output/                       ← создаётся автоматически
└── src/main/java/ru/miacomsoft/govorilka/
    ├── Main.java                 ← запуск HttpServer, константы
    ├── GovorilkaService.java     ← обёртка над ProcessBuilder
    └── ApiHandlers.java          ← HTTP-обработчики
```

---

## Установка и запуск

1. **Склонируйте проект** и положите `Govorilka_cp.exe` (со всеми зависимыми
   файлами, если они есть) в каталог `Govorilka_cp/` рядом с `pom.xml`.

2. **Соберите исполняемый jar:**

   ```bash
   mvn clean package
   ```

3. **Запустите:**

   ```bash
   java -jar target/GovorilkaAPI-1.0-SNAPSHOT.jar
   ```

   По умолчанию сервер слушает **`http://localhost:8080`**. В логе при старте
   видно путь к `Govorilka_cp.exe` и признак его существования:

   ```
   =================================================
    Govorilka API
    EXE:        C:\...\Govorilka_cp\Govorilka_cp.exe
    OUTPUT_DIR: C:\...\output
    EXISTS:     true
   =================================================
   API запущен: http://localhost:8080
   ```

4. (Опционально) Из IDE (IntelliJ IDEA / Eclipse) — запустите класс `Main`.

---

## HTTP API

Базовый URL: `http://localhost:8080`

### GET /api/tts

Синтез речи, текст передаётся в query-параметрах.

| Параметр | Тип     | Обяз. | По умолчанию | Описание |
|----------|---------|:-----:|--------------|----------|
| `text`   | string  | **да**| —            | Текст для озвучки (URL-encoded) |
| `voice`  | string  | нет   | `irina`      | Название голоса Govorilka |
| `speed`  | integer | нет   | `90`         | Скорость речи (1–500) |

**Ответ 200** — `audio/wav` (тело ответа — готовый WAV).

**Ошибки** — `application/json`:

```json
{ "success": false, "error": "Field 'text' is required" }
```

Коды ошибок:
- `400` — неверные параметры;
- `405` — метод не GET/POST/OPTIONS;
- `500` — ошибка при запуске `Govorilka_cp.exe` или таймаут.

### POST /api/tts

Синтез речи, текст в теле запроса. Поддерживаются три формата:

| Content-Type                       | Тело запроса |
|------------------------------------|--------------|
| `application/json`                 | `{"text":"Привет","voice":"irina","speed":90}` |
| `application/x-www-form-urlencoded`| `text=Привет&voice=irina&speed=90` |
| `text/plain`                       | просто текст |

**Ответ** — те же `audio/wav` или JSON-ошибка, что и у GET.

### GET /api/health

Проверка живости и наличия `Govorilka_cp.exe`.

```json
{ "status": "ok", "exeExists": true }
```

### GET /api/voices

Справочная информация о голосах.

```json
{
  "voices": ["irina", "alexandr", "yuri", "elena"],
  "note": "Список зависит от версии Govorilka; уточняйте: Govorilka_cp.exe -?"
}
```

> Список голосов в коде — «подсказка». Реально доступные голоса зависят от
> установленной версии `Govorilka_cp.exe` (проверяйте через `Govorilka_cp.exe -?`).

---

## Примеры вызова

### curl — GET, сохранить в файл

```bash
curl "http://localhost:8080/api/tts?text=%D0%9F%D1%80%D0%B8%D0%B2%D0%B5%D1%82&voice=irina&speed=90" -o hello.wav
```

### curl — POST JSON, сохранить в файл

```bash
curl -X POST "http://localhost:8080/api/tts" ^
     -H "Content-Type: application/json" ^
     -d "{\"text\":\"Привет, мир!\",\"voice\":\"irina\",\"speed\":90}" ^
     -o hello.wav
```

### curl — POST text/plain

```bash
curl -X POST "http://localhost:8080/api/tts" ^
     -H "Content-Type: text/plain; charset=utf-8" ^
     --data-binary "Привет из командной строки" ^
     -o hello.wav
```

### Браузер — просто открыть GET-URL

```
http://localhost:8080/api/tts?text=Привет&voice=irina&speed=90
http://www.smwrap.ru:8086/api/say/wav?text=запуск голоса прям в браузере
```

Браузер скачает WAV (или откроет встроенный плеер — зависит от настроек).

---

## Интеграция с веб-страницей

Минимальная HTML-страница (`demo.html`) — её можно открыть даже двойным
кликом с диска (`file://`), CORS не помешает:

```html
<!DOCTYPE html>
<html lang="ru">
<head><meta charset="utf-8"><title>Govorilka Demo</title></head>
<body>
<textarea id="text" rows="3" cols="60">Привет! Это тест озвучки.</textarea><br>
<label>Voice: <input id="voice" value="irina"></label>
<label>Speed: <input id="speed" type="number" value="90" min="1" max="500"></label><br>
<button onclick="playGet()">▶ GET (audio.src)</button>
<button onclick="playPost()">▶ POST (fetch → blob)</button>
<audio id="player" controls crossorigin="anonymous"></audio>

<script>
const API = 'http://localhost:8080';

// Вариант 1: простой GET — браузер сам подгрузит и проиграет
function playGet() {
    const t = encodeURIComponent(text.value);
    const v = encodeURIComponent(voice.value);
    const s = speed.value;
    const audio = document.getElementById('player');
    audio.src = `${API}/api/tts?text=${t}&voice=${v}&speed=${s}&_=${Date.now()}`;
    audio.play();
}

// Вариант 2: POST — забираем blob и играем через object URL
async function playPost() {
    const resp = await fetch(`${API}/api/tts`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
            text:  document.getElementById('text').value,
            voice: document.getElementById('voice').value,
            speed: parseInt(document.getElementById('speed').value, 10)
        })
    });
    if (!resp.ok) {
        const e = await resp.json().catch(() => ({error: 'HTTP ' + resp.status}));
        alert('Ошибка: ' + e.error);
        return;
    }
    const blob  = await resp.blob();               // audio/wav
    const url   = URL.createObjectURL(blob);
    const audio = document.getElementById('player');
    audio.src = url;
    audio.play();
    audio.onended = () => URL.revokeObjectURL(url);
}
</script>
</body>
</html>
```

### Фоновое воспроизведение — что важно

1. **Autoplay policy.** Браузеры блокируют автозапуск звука без предшествующего
   действия пользователя. Если озвучка стартует по клику — работает всегда.
   Если «в фоне» — нужен один жест (кнопка «Разрешить звук»), после этого
   `audio.play()` без жеста разрешён.
2. **Один общий `<audio>`.** Держите в приложении один экземпляр (`new Audio()`)
   и меняйте ему `src` — браузер не будет терять «разрешение» на воспроизведение.
3. **`fetch` для POST.** Для POST нельзя просто присвоить URL в `audio.src`
   (браузер сделает GET). Используйте `fetch` → `blob()` →
   `URL.createObjectURL(blob)`. Не забудьте `revokeObjectURL` после `ended`.
4. **Кеш.** На ответе стоит `Cache-Control: no-store`, а на клиенте
   добавляется `_=${Date.now()}` — иначе можно получить закешированный WAV
   с другим текстом.

---

## Как это работает

1. Клиент вызывает `/api/tts` с текстом.
2. Сервер создаёт временный файл `output/tts_<uuid>.wav`.
3. Запускается процесс:

   ```
   Govorilka_cp.exe -I -E <voice> -s<speed> -TO <output.wav> <text>
   ```

   - `-I` — режим вывода в файл (включён, т.к. присутствовал в рабочем примере);
   - `-E <voice>` — имя голоса;
   - `-s<speed>` — скорость (слитно, как в документации Govorilka);
   - `-TO <path>` — путь к выходному WAV;
   - последний аргумент — текст.

4. Сервер ждёт завершения процесса (таймаут 60 с).
5. Файл читается в память, отдаётся клиенту с `Content-Type: audio/wav`,
   затем удаляется.
6. Все ответы получают CORS-заголовки; `OPTIONS` обрабатывается отдельно
   (`204` + `Access-Control-Allow-*`).

---

## Настройка

Все константы — в `Main.java`:

| Константа       | По умолчанию  | Назначение |
|-----------------|---------------|------------|
| `PORT`          | `8080`        | TCP-порт сервера |
| `GOVORILKA_DIR` | `./Govorilka_cp` | Папка с `.exe` |
| `GOVORILKA_EXE` | `./Govorilka_cp/Govorilka_cp.exe` | Путь к исполняемому файлу |
| `OUTPUT_DIR`    | `./output`    | Папка для временных WAV |

Размер пула обработчиков задаётся в `Main`:

```java
server.setExecutor(Executors.newFixedThreadPool(4));
```

Если Govorilka не любит параллельных запусков — уменьшите до `1`.

---

## Ограничения и известные особенности

- **Кодировка.** `Govorilka_cp.exe` — Windows-приложение, параметры командной
  строки оно получает в ANSI-кодировке системы. На русской Windows это `cp1251`,
  и Java передаст кириллицу корректно. На английской локали возможны
  «кракозябры» — либо смените системную локаль на русскую, либо включите
  UTF-8 в региональных настройках Windows.
- **Флаг `-s`.** В примерах Govorilka используется слитный вариант (`-s90`),
  код ему соответствует. Если ваша версия принимает `-s 90` через пробел —
  поправьте `GovorilkaService`.
- **Таймаут.** 60 секунд на генерацию одного файла. Для очень длинных текстов
  увеличьте `TIMEOUT_SECONDS`.
- **Память.** WAV читается в память целиком. Для коротких сообщений
  (уведомления, фразы) это оптимально. Для длинных аудио (>10 МБ) стоит
  перейти на потоковую отдачу + поддержку `Range` — иначе `<audio>` не сможет
  перематывать.
- **Безопасность.** CORS стоит `*`, авторизации нет. Проект рассчитан на
  локальную эксплуатацию. Для публичного размещения обязательно добавьте
  аутентификацию и ограничьте origin.
- **Параллелизм.** `Govorilka_cp.exe` может не поддерживать одновременные
  запуски. При ошибках «файл занят» или некорректных WAV уменьшите пул потоков
  до 1.

---

## Устранение неполадок

| Симптом | Причина / решение |
|---------|-------------------|
| `EXISTS: false` в логе | `Govorilka_cp.exe` не найден. Проверьте путь и положите `.exe` в `Govorilka_cp/`. |
| `Govorilka_cp.exe failed, exit=...` | Смотрите лог процесса: `[Govorilka] cmd = ...`, `[Govorilka] exit=... log=...`. Возможно, неверное имя голоса или аргументы. |
| Кириллица превращается в «кракозябры» в WAV | Проблема кодировки Windows. Смените локаль системы или настройте UTF-8 в региональных параметрах. |
| Браузер: `CORS error` | Проверьте, что запрос идёт на `http://localhost:8080` (порт совпадает) и в ответе есть `Access-Control-Allow-Origin: *`. Для POST — что сервер отвечает на `OPTIONS` с `204`. |
| `play()` ничего не делает | Сработала autoplay policy. Нужен жест пользователя, либо вызовите `audio.play()` после клика. |
| WAV приходит «старый» | Добавьте `_=${Date.now()}` к URL или проверьте, что `Cache-Control: no-store` реально в ответе. |
| `Address already in use` | Порт 8080 занят. Поменяйте `PORT` в `Main.java`. |
| Процесс «висит» | Увеличьте `TIMEOUT_SECONDS`, либо проверьте, не ждёт ли Govorilka ввода (например, диалог об ошибке лицензии). |

---

## Лицензия

Внутренний проект `ru.miacomsoft.govorilka`. Условия использования
определяются владельцем проекта и лицензией на `Govorilka_cp.exe`.