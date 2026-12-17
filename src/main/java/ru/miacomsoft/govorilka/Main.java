package ru.miacomsoft.govorilka;

import io.javalin.Javalin;
import io.javalin.http.Context;
import org.json.JSONObject;

import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.CodeSource;
import java.util.HashMap;
import java.util.Map;

public class Main {

    private static final int DEFAULT_PORT = 8086;
    private static final int MAX_TEXT_LENGTH = 4000;
    private static final long WAV_WAIT_TIMEOUT_MS = 3000L;
    private static final long WAV_WAIT_STEP_MS   = 100L;

    public static void main(String[] args) {

        String exePathRaw = System.getProperty("govorilka.exe");
        if (exePathRaw == null || exePathRaw.isBlank()) {
            exePathRaw = resolveDefaultExe();
        }

        final String exePath = exePathRaw;
        final Path   exeFile = Paths.get(exePath);
        final int port = Integer.parseInt(System.getProperty("server.port", String.valueOf(DEFAULT_PORT)));

        final GovorilkaService service = new GovorilkaService(exePath);

        Javalin app = Javalin.create(config -> {
            config.bundledPlugins.enableCors(cors -> cors.addRule(it -> it.anyHost()));
        });

        app.exception(Exception.class, (e, ctx) -> {
            System.err.println("=== UNHANDLED EXCEPTION ===");
            e.printStackTrace();
            Map<String, Object> errResp = new HashMap<>();
            errResp.put("status", "error");
            errResp.put("message", e.getClass().getName() + ": " + String.valueOf(e.getMessage()));
            sendJson(ctx, 500, errResp);
        });

        app.get("/api/ping", ctx -> {
            Map<String, Object> resp = new HashMap<>();
            resp.put("status", "ok");
            resp.put("exe", exePath);
            resp.put("exeExists", Files.exists(exeFile));
            sendJson(ctx, 200, resp);
        });

        // --- Эндпоинт для остановки текущего процесса ---
        app.post("/api/stop", ctx -> {
            service.stop();
            Map<String, Object> resp = new HashMap<>();
            resp.put("status", "ok");
            resp.put("message", "stopped");
            sendJson(ctx, 200, resp);
        });
        app.get("/api/stop", ctx -> {
            service.stop();
            sendJson(ctx, 200, Map.of("status", "ok"));
        });

        app.post("/api/say", ctx -> {
            try { handleSay(ctx, service, extractRequest(ctx)); }
            catch (Throwable t) { sendJson(ctx, 500, errorResponse("Unhandled: " + t.getMessage())); }
        });

        app.post("/api/say/wav", ctx -> {
            try { handleSayWav(ctx, service, extractRequest(ctx)); }
            catch (Throwable t) { sendJson(ctx, 500, errorResponse("Unhandled: " + t.getMessage())); }
        });

        app.get("/api/say/wav", ctx -> {
            try { handleSayWav(ctx, service, extractRequest(ctx)); }
            catch (Throwable t) { sendJson(ctx, 500, errorResponse("Unhandled: " + t.getMessage())); }
        });

        // =====================================================================
        // НОВЫЙ ФУНКЦИОНАЛ: Совместимость с API DeepSeek (Проект 1)
        // =====================================================================

        // Проект 1 делает запросы на /v1/tools/tts
        app.post("/v1/tools/tts", Main::handleProject1Tts);

        // На случай, если клиент использует префикс /anthropic
        app.post("/anthropic/v1/tools/tts", Main::handleProject1Tts);

        // =====================================================================

        app.start("0.0.0.0", port);
        System.out.println("Govorilka API запущен на http://0.0.0.0:" + port);
    }

    /**
     * Обработчик TTS-запроса от Проекта 1 (Web-клиент).
     * Принимает JSON: {"text": "...", "voice_id": "stella", "format": "pcm"}
     * Возвращает сырой PCM-поток (24000 Гц, 16 бит, моно).
     */
    private static void handleProject1Tts(Context ctx) {
        try {
            String body = ctx.body();
            if (body == null || body.isBlank()) {
                sendJson(ctx, 400, errorResponse("Empty body"));
                return;
            }

            JSONObject req = new JSONObject(body);
            String text = req.optString("text", "").trim();

            if (text.isEmpty()) {
                sendJson(ctx, 400, errorResponse("Field 'text' is required"));
                return;
            }

            if (text.length() > MAX_TEXT_LENGTH) {
                sendJson(ctx, 413, errorResponse("Text too long (max " + MAX_TEXT_LENGTH + " chars)"));
                return;
            }

            // Проект 1 отправляет voice_id "stella" (женский) или "tide" (мужской).
            // Мапим их на голоса Говорилки. Если пришел другой ID - используем дефолт.
            String requestedVoice = req.optString("voice_id", "").toLowerCase();
            String govVoice = "irina"; // Женский по умолчанию
            if (requestedVoice.contains("tide")) {
                govVoice = "alexandr"; // Мужской
            }

            // Генерируем PCM напрямую
            byte[] pcmBytes = GovorilkaServiceInstance.getInstance().sayToPcm(text, govVoice, null);

            // Настраиваем заголовки для отдачи бинарного потока
            ctx.status(200);
            ctx.contentType("application/octet-stream");
            ctx.header("Cache-Control", "no-store");
            ctx.header("Content-Length", String.valueOf(pcmBytes.length));
            ctx.result(pcmBytes);

        } catch (Exception e) {
            e.printStackTrace();
            sendJson(ctx, 500, errorResponse("TTS generation failed: " + e.getMessage()));
        }
    }

    // Вспомогательный синглтон для доступа к сервису из статических методов (если нужно)
    // или можно передавать service через лямбду, но для Javalin-хэндлера так проще.
    private static class GovorilkaServiceInstance {
        private static GovorilkaService instance;
        public static GovorilkaService getInstance() {
            if (instance == null) {
                String exePathRaw = System.getProperty("govorilka.exe");
                if (exePathRaw == null || exePathRaw.isBlank()) {
                    exePathRaw = resolveDefaultExe();
                }
                instance = new GovorilkaService(exePathRaw);
            }
            return instance;
        }
    }

    private static Map<String, Object> errorResponse(String message) {
        Map<String, Object> map = new HashMap<>();
        map.put("status", "error");
        map.put("message", message != null ? message : "Unknown error");
        return map;
    }

    private static void sendJson(Context ctx, int status, Map<String, Object> body) {
        if (ctx.res().isCommitted()) return;
        try {
            ctx.status(status);
            ctx.contentType("application/json; charset=utf-8");
            ctx.result(new JSONObject(body).toString());
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    private static void handleSay(Context ctx, GovorilkaService service, SayRequest req) {
        if (!validateText(ctx, req.text())) return;
        try {
            GovorilkaService.Result r = service.say(req.text(), req.voice(), req.speed());
            Map<String, Object> resp = new HashMap<>();
            resp.put("status", r.exitCode() == 0 ? "ok" : "error");
            resp.put("exitCode", r.exitCode());

            if (r.exitCode() != 0) {
                resp.put("message", "Govorilka_cp завершилась с кодом " + r.exitCode() + " (возможно, нет звукового устройства)");
            }
            sendJson(ctx, r.exitCode() == 0 ? 200 : 500, resp);
        } catch (Exception e) {
            sendJson(ctx, 500, errorResponse("Ошибка сервиса: " + e.getMessage()));
        }
    }

    private static void handleSayWav(Context ctx, GovorilkaService service, SayRequest req) {
        if (!validateText(ctx, req.text())) return;

        Path wavFile = null;
        try {
            Path tempDir = getSafeTempDir();
            wavFile = tempDir.resolve("speech_" + System.currentTimeMillis() + ".wav");

            GovorilkaService.Result r = service.sayToWav(req.text(), wavFile, req.voice(), req.speed());
            boolean wavReady = waitForWavFile(wavFile, WAV_WAIT_TIMEOUT_MS);

            // Игнорируем exitCode, если WAV успешно создан!
            if (!wavReady) {
                Map<String, Object> err = new HashMap<>();
                err.put("status", "error");
                err.put("message", "Не удалось создать WAV (код " + r.exitCode() + ")");
                sendJson(ctx, 500, err);
                return;
            }

            byte[] wavBytes = Files.readAllBytes(wavFile);
            ctx.contentType("audio/wav");
            ctx.header("Content-Disposition", "inline; filename=\"speech.wav\"");
            ctx.result(wavBytes);

        } catch (Exception e) {
            sendJson(ctx, 500, errorResponse("Ошибка WAV: " + e.getMessage()));
        } finally {
            if (wavFile != null) {
                try { Files.deleteIfExists(wavFile); } catch (Exception ignored) {}
            }
        }
    }

    private static boolean waitForWavFile(Path wavFile, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            try {
                if (Files.exists(wavFile) && Files.size(wavFile) > 44) return true;
            } catch (Exception ignored) { }
            try { Thread.sleep(WAV_WAIT_STEP_MS); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
        }
        try { return Files.exists(wavFile) && Files.size(wavFile) > 44; }
        catch (Exception e) { return false; }
    }

    private static boolean validateText(Context ctx, String text) {
        if (text == null || text.isBlank()) {
            sendJson(ctx, 400, errorResponse("Поле 'text' обязательно"));
            return false;
        }
        if (text.length() > MAX_TEXT_LENGTH) {
            sendJson(ctx, 413, errorResponse("Текст слишком длинный"));
            return false;
        }
        return true;
    }

    private record SayRequest(String text, String voice, Integer speed) {}

    private static SayRequest extractRequest(Context ctx) {
        String text = null; String voice = null; Integer speed = null;
        try {
            String body = ctx.body();
            if (body != null && !body.isBlank()) {
                JSONObject obj = new JSONObject(body);
                if (obj.has("text"))  text  = obj.optString("text", null);
                if (obj.has("voice")) voice = obj.optString("voice", null);
                if (obj.has("speed")) speed = obj.optInt("speed", 90);
            }
        } catch (Exception ignored) { }
        if (text  == null) text  = ctx.queryParam("text");
        return new SayRequest(text, voice, speed);
    }

    private static String resolveDefaultExe() {
        Path baseDir = getJarDirectory();
        Path candidate1 = baseDir.resolve("Govorilka_cp").resolve("Govorilka_cp.exe");
        if (Files.exists(candidate1)) return candidate1.toString();
        Path candidate2 = baseDir.resolve("Govorilka_cp.exe");
        if (Files.exists(candidate2)) return candidate2.toString();
        return candidate1.toString();
    }

    private static Path getJarDirectory() {
        try {
            CodeSource cs = Main.class.getProtectionDomain().getCodeSource();
            if (cs != null) {
                URL loc = cs.getLocation();
                if (loc != null && "file".equalsIgnoreCase(loc.getProtocol())) {
                    Path p = Paths.get(loc.toURI());
                    return p.getParent() != null ? p.getParent().toAbsolutePath().normalize() : p.toAbsolutePath().normalize();
                }
            }
        } catch (URISyntaxException | RuntimeException ignored) { }
        return Paths.get(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
    }

    private static Path getSafeTempDir() {
        Path baseDir = getJarDirectory().resolve("temp_wav");
        try { Files.createDirectories(baseDir); if (isAscii(baseDir.toAbsolutePath().toString())) return baseDir; } catch (Exception ignored) {}
        Path sysTemp = Paths.get(System.getProperty("java.io.tmpdir", "C:\\Temp")).resolve("GovorilkaWav");
        try { Files.createDirectories(sysTemp); if (isAscii(sysTemp.toAbsolutePath().toString())) return sysTemp; } catch (Exception ignored) {}
        return Paths.get("C:\\Temp\\GovorilkaWav");
    }

    private static boolean isAscii(String s) {
        for (int i = 0; i < s.length(); i++) { if (s.charAt(i) > 127) return false; }
        return true;
    }
}