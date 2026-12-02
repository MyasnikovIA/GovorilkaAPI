package ru.miacomsoft;

import java.sql.*;
import java.net.*;
import java.io.*;
import java.util.*;
import java.util.Date;
import java.util.concurrent.*;
import java.util.stream.Collectors;
import java.util.regex.Pattern;
import java.util.regex.Matcher;

import org.json.JSONArray;
import org.json.JSONObject;

public class OllamaRagPgSQL {

    private static String localHostOllama = "192.168.15.6";
    private static int localPortOllama = 11434;

    // Константы моделей
    private static final String EMBEDDING_MODEL = "all-minilm:22m";
    private static final String GENERATION_MODEL = "llama3.2";

    private static final String PROMPT_TEMPLATE = """
            Используй следующий контекст для ответа на вопрос. Отвечай только на основе предоставленного контекста.
            Если в контексте нет информации для ответа, поищи ответ в своих знаниях (модели). 
            Если информация найдена в контексте, отвечай на основе контекста.
            Если информация найдена в модели, начни ответ с фразы: "Информация из модели: ".
            Отвечай кратко и по сути, без лишних рассуждений и объяснений. Только факты.
            
            Контекст:
            {context}
            
            Вопрос: {query}
            
            Ответ:""";

    private final Properties dbParams;
    private String embeddingModel;
    private String generationModel;
    private Connection connection;
    private final double similarityThreshold;
    private Map<String, String> userPrompts; // Персональные промты пользователей
    private Map<String, List<Map<String, Object>>> chatHistory; // История чата по пользователям
    private Map<String, List<String>> contextHistory; // История контекста предыдущих запросов по пользователям

    // Для управления озвучиванием
    private volatile boolean speechEnabled = true;
    private volatile boolean stopGeneration = false;
    private Pattern sentencePattern = Pattern.compile("[^.!?]+[.!?]+");

    // Класс для хранения статистики пользователя
    private static class UserSession {
        public String username;
        public String model;
        public int sessionRequests;
        public int totalRequests;
        public long lastActivity;

        public UserSession(String username, String model) {
            this.username = username;
            this.model = model;
            this.sessionRequests = 0;
            this.totalRequests = 0;
            this.lastActivity = System.currentTimeMillis();
        }

        public void incrementRequests() {
            sessionRequests++;
            totalRequests++;
            lastActivity = System.currentTimeMillis();
        }

        public String getStats() {
            return String.format("Пользователь: %s, Модель: %s, Запросов в сессии: %d, Всего запросов: %d, Последняя активность: %s",
                    username, model, sessionRequests, totalRequests, new Date(lastActivity).toString());
        }
    }

    public OllamaRagPgSQL(Properties dbParams) {
        this(dbParams, EMBEDDING_MODEL, GENERATION_MODEL);
    }

    public OllamaRagPgSQL(Properties dbParams, String embeddingModel, String generationModel) {
        this.dbParams = dbParams;
        this.embeddingModel = embeddingModel;
        this.generationModel = generationModel;
        this.similarityThreshold = Double.parseDouble(dbParams.getProperty("similarity_threshold", "0.9"));
        if (dbParams.containsKey("ollama_host")) {
            localHostOllama = dbParams.getProperty("ollama_host");
        }
        if (dbParams.containsKey("ollama_port")) {
            localPortOllama = Integer.valueOf(dbParams.getProperty("ollama_port"));
        }

        // Инициализация промтов, истории чата и истории контекста
        this.userPrompts = new ConcurrentHashMap<>();
        this.chatHistory = new ConcurrentHashMap<>();
        this.contextHistory = new ConcurrentHashMap<>();

        // Инициализация очереди озвучивания
        ensureDatabaseExists();
        connect();
        initDatabase();
    }

    /**
     * Остановка всего озвучивания
     */
    private void stopAllSpeech() {
    }

    // ==================== КОНСОЛЬНЫЙ ЧАТ ====================

    /**
     * Запуск бесконечного консольного чата
     */
    public void startConsoleChat() {
        Scanner scanner = new Scanner(System.in);
        System.out.println("=== RAG ЧАТ СИСТЕМА ===");
        System.out.println("Для выхода введите 'exit'");
        System.out.println("Для добавления документа введите 'doc: ваш текст'");
        System.out.println("Для изменения промта введите 'promt: новый промт'");
        System.out.println("Для просмотра промта введите 'promt'");
        System.out.println("Для просмотра истории введите 'history'");
        System.out.println("Для просмотра истории контекста введите 'context history'");
        System.out.println("Для очистки истории введите 'clear history'");
        System.out.println("Для очистки истории контекста введите 'clear context'");
        System.out.println("Для включения/выключения озвучивания введите 'voice on/off'");
        System.out.println("Для остановки генерации нажмите ESC");
        System.out.println("========================");

        // Создаем сессию для консольного пользователя
        UserSession consoleSession = new UserSession("console", generationModel);

        while (true) {
            System.out.print("\nВаш запрос: ");
            String input = scanner.nextLine().trim();

            if ("exit".equalsIgnoreCase(input)) {
                System.out.println("До свидания!");
                break;
            }

            if (input.startsWith("doc:")) {
                // Добавление документа
                String document = input.substring(4).trim();
                if (!document.isEmpty()) {
                    JSONObject metadata = new JSONObject()
                            .put("source", "console_chat")
                            .put("added_at", new Date().toString());

                    int docId = addDocument(document, metadata);
                    if (docId != -1) {
                        System.out.println("✓ Документ добавлен с ID: " + docId);
                    } else {
                        System.out.println("✗ Документ уже существует или произошла ошибка");
                    }
                }
            } else if (input.startsWith("models:")) {
                String newModel = input.substring("models".length() + 1).trim();
                // Получение списка доступных моделей с деталями
                List<Map<String, Object>> availableModels = getAvailableModelsWithDetails();
                if (availableModels.isEmpty()) {
                    System.out.println("Не найдено доступных моделей Ollama. Убедитесь, что Ollama запущен и модели загружены.");
                    return;
                }
                // Вывод списка моделей для выбора с размерами
                System.out.println("Доступные модели Ollama:");
                for (int i = 0; i < availableModels.size(); i++) {
                    Map<String, Object> model = availableModels.get(i);
                    String name = (String) model.get("name");
                    long sizeBytes = (Long) model.get("size");
                    String sizeFormatted = formatFileSize(sizeBytes);
                    System.out.printf("%d. %s (%s)%n", (i + 1), name, sizeFormatted);
                }
                Scanner scanner2 = new Scanner(System.in);
                System.out.print("\nВыберите модель для генерации (введите номер): ");
                int modelChoice = scanner2.nextInt();
                scanner2.nextLine(); // Очистка буфера

                if (modelChoice < 1 || modelChoice > availableModels.size()) {
                    System.out.println("Неверный выбор. Используется модель по умолчанию: " + getGenerationModel());
                } else {
                    String selectedModel = (String) availableModels.get(modelChoice - 1).get("name");
                    setGenerationModel(selectedModel);
                    System.out.println("Выбрана модель: " + selectedModel);
                }
            } else if (input.startsWith("promt:")) {
                // Изменение промта
                String newPrompt = input.substring(6).trim();

                if (!newPrompt.isEmpty()) {
                    userPrompts.put("console", newPrompt);
                    System.out.println("✓ Промт успешно изменен для консольного пользователя");
                } else {
                    userPrompts.put("console", "Вопрос: {query}\nОтвет:");
                }

            } else if ("promt".equalsIgnoreCase(input)) {
                // Показать промт
                String userPrompt = userPrompts.getOrDefault("console", PROMPT_TEMPLATE);
                System.out.println("Текущий промт для консольного пользователя:");
                System.out.println(userPrompt);
            } else if ("history".equalsIgnoreCase(input)) {
                // Показать историю
                showChatHistory("console");
            } else if ("context history".equalsIgnoreCase(input)) {
                // Показать историю контекста
                showContextHistory("console");
            } else if ("clear history".equalsIgnoreCase(input)) {
                // Очистить историю
                clearChatHistory("console");
                System.out.println("✓ История чата очищена");
            } else if ("clear context".equalsIgnoreCase(input)) {
                // Очистить историю контекста
                clearContextHistory("console");
                System.out.println("✓ История контекста очищена");
            } else if ("voice on".equalsIgnoreCase(input)) {
                speechEnabled = true;
                System.out.println("✓ Озвучивание включено");
            } else if ("voice off".equalsIgnoreCase(input)) {
                speechEnabled = false;
                stopAllSpeech();
                System.out.println("✓ Озвучивание выключено");
            } else {
                // Обычный запрос
                consoleSession.incrementRequests();
                processQuery(input, "console", scanner);
            }
        }
    }

    /**
     * Показать историю чата пользователя
     */
    private void showChatHistory(String username) {
        List<Map<String, Object>> history = chatHistory.getOrDefault(username, new ArrayList<>());
        if (history.isEmpty()) {
            System.out.println("История чата пуста");
            return;
        }

        System.out.println("\n=== ИСТОРИЯ ЧАТА ===");
        for (int i = 0; i < history.size(); i++) {
            Map<String, Object> entry = history.get(i);
            System.out.printf("%d. [%s] Запрос: %s%n", i + 1,
                    entry.get("timestamp"), entry.get("query"));
            System.out.println("   Ответ: " +
                    (entry.get("response").toString().length() > 200 ?
                            entry.get("response").toString().substring(0, 200) + "..." :
                            entry.get("response").toString()));
            System.out.println("   Источники: " + entry.get("sources"));
            System.out.println();
        }
        System.out.println("====================");
    }

    /**
     * Показать историю контекста пользователя
     */
    private void showContextHistory(String username) {
        List<String> contextHistoryList = contextHistory.getOrDefault(username, new ArrayList<>());
        if (contextHistoryList.isEmpty()) {
            System.out.println("История контекста пуста");
            return;
        }

        System.out.println("\n=== ИСТОРИЯ КОНТЕКСТА ===");
        for (int i = 0; i < contextHistoryList.size(); i++) {
            System.out.printf("%d. %s%n", i + 1, contextHistoryList.get(i));
        }
        System.out.println("========================");
    }

    /**
     * Очистить историю чата пользователя
     */
    private void clearChatHistory(String username) {
        chatHistory.remove(username);
    }

    /**
     * Очистить историю контекста пользователя
     */
    private void clearContextHistory(String username) {
        contextHistory.remove(username);
    }

    /**
     * Добавить запись в историю чата
     */
    private void addToChatHistory(String username, String query, String response, List<Object[]> sources) {
        List<Map<String, Object>> history = chatHistory.computeIfAbsent(username, k -> new ArrayList<>());

        // Форматируем информацию об источниках
        String sourcesInfo = sources.stream()
                .map(doc -> String.format("Схожесть: %.3f", (Double) doc[3]))
                .collect(Collectors.joining(", "));

        if (sourcesInfo.isEmpty()) {
            sourcesInfo = "Нет релевантных источников";
        }

        Map<String, Object> entry = new HashMap<>();
        entry.put("timestamp", new Date().toString());
        entry.put("query", query);
        entry.put("response", response);
        entry.put("sources", sourcesInfo);

        history.add(entry);

        // Ограничиваем историю последними 50 сообщениями
        if (history.size() > 50) {
            history.remove(0);
        }
    }

    /**
     * Добавить контекст в историю контекста
     */
    private void addToContextHistory(String username, String context) {
        List<String> contextHistoryList = contextHistory.computeIfAbsent(username, k -> new ArrayList<>());

        // Добавляем новый контекст
        contextHistoryList.add(context);

        // Ограничиваем историю контекста последними 10 элементами
        if (contextHistoryList.size() > 10) {
            contextHistoryList.remove(0);
        }
    }

    /**
     * Получить объединенный контекст из истории
     */
    private String getCombinedContext(String username) {
        List<String> contextHistoryList = contextHistory.getOrDefault(username, new ArrayList<>());
        if (contextHistoryList.isEmpty()) {
            return "";
        }

        // Объединяем всю историю контекста
        return String.join("\n\n", contextHistoryList);
    }

    /**
     * Обработка запроса с выводом в консоль
     */
    private void processQuery(String query, String username, Scanner scanner) {
        try {
            List<Object[]> similarDocs = searchSimilar(query, 3, 0.6);

            // Получаем промт пользователя или используем дефолтный
            String userPrompt = userPrompts.getOrDefault(username, PROMPT_TEMPLATE);

            // Формирование контекста из найденных документов
            String currentContext;
            if (similarDocs.isEmpty()) {
                currentContext = "В базе знаний нет релевантной информации.";
            } else {
                currentContext = similarDocs.stream().map(doc -> String.format("Источник (схожесть: %.3f): %s", (Double) doc[3], doc[1].toString())).collect(Collectors.joining("\n\n"));
            }

            // Добавляем текущий контекст в историю
            addToContextHistory(username, currentContext);

            // Получаем объединенный контекст из истории
            String combinedContext = getCombinedContext(username);

            // Если есть история контекста, добавляем ее к текущему контексту
            String finalContext;
            if (!combinedContext.isEmpty()) {
                finalContext = "Предыдущий контекст:\n" + combinedContext +
                        "\n\nТекущий контекст:\n" + currentContext;
            } else {
                finalContext = currentContext;
            }

            System.out.println("\nОтвет: ");

            // Сбрасываем флаг остановки
            stopGeneration = false;

            // Запускаем поток для отслеживания нажатия ESC
            Thread escListener = new Thread(() -> {
                try {
                    while (!stopGeneration && System.in.available() == 0) {
                        Thread.sleep(100);
                    }
                    if (System.in.available() > 0) {
                        int key = System.in.read();
                        if (key == 27) { // ESC key
                            stopGeneration = true;
                            stopAllSpeech();
                            System.out.println("\n\nГенерация остановлена пользователем");
                        }
                    }
                } catch (IOException | InterruptedException e) {
                    // Ignore
                }
            });
            escListener.setDaemon(true);
            escListener.start();

            // Stream генерация ответа
            Iterator<String> responseStream = generateResponseStream(query, finalContext, userPrompt);
            StringBuilder fullResponse = new StringBuilder();
            StringBuilder currentSentence = new StringBuilder();

            boolean isThink = false;
            while (responseStream.hasNext() && !stopGeneration) {
                String token = responseStream.next();
                if (token.equals("<think>")) {
                    isThink = true;
                } else if (token.equals("</think>")) {
                    isThink = false;
                }
                System.out.print(token);
                fullResponse.append(token);
                if (!isThink) {
                    currentSentence.append(token);
                    // Проверяем, закончилось ли предложение
                    String currentText = currentSentence.toString();
                    if (token.matches(".*[.!?,:;]$")) {
                        runCommand("Govorilka_cp.exe", "-E", "irina", currentText, "-s90");
                        currentSentence.setLength(0);
                    }
                }
            }

            if (!stopGeneration) {
                System.out.println("\n\nГенерация завершена!");
            }

            // Сохраняем в историю
            addToChatHistory(username, query, fullResponse.toString(), similarDocs);

            // Вывод информации об источниках
            if (!similarDocs.isEmpty() && !stopGeneration) {
                System.out.println("\nИсточники:");
                for (int i = 0; i < similarDocs.size(); i++) {
                    Object[] doc = similarDocs.get(i);
                    System.out.printf("%d. Схожесть: %.3f%n", i + 1, (Double) doc[3]);
                    System.out.println("   Документ: " +
                            (doc[1].toString().length() > 200 ?
                                    doc[1].toString().substring(0, 200) + "..." :
                                    doc[1].toString()));
                    System.out.println("   Метаданные: " + doc[2]);
                    System.out.println();
                }
            }

        } catch (Exception e) {
            System.err.println("Ошибка обработки запроса: " + e.getMessage());
        }
    }

    private static void runCommand(String... command) throws IOException, InterruptedException {
        ProcessBuilder processBuilder = new ProcessBuilder(command);
        Process process = processBuilder.start();
        process.waitFor();
    }
    // ==================== ОСНОВНЫЕ МЕТОДЫ RAG ====================

    // Новый метод для получения списка доступных моделей Ollama с размерами
    public List<Map<String, Object>> getAvailableModelsWithDetails() {
        List<Map<String, Object>> models = new ArrayList<>();
        try {
            URL url = new URL(String.format("http://%s:%d/api/tags", localHostOllama, localPortOllama));
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(3000);

            if (conn.getResponseCode() == 200) {
                try (BufferedReader br = new BufferedReader(
                        new InputStreamReader(conn.getInputStream(), "utf-8"))) {
                    String response = br.lines().collect(Collectors.joining());
                    JSONObject jsonResponse = new JSONObject(response);
                    JSONArray modelsArray = jsonResponse.getJSONArray("models");

                    for (int i = 0; i < modelsArray.length(); i++) {
                        JSONObject model = modelsArray.getJSONObject(i);
                        Map<String, Object> modelInfo = new HashMap<>();
                        modelInfo.put("name", model.getString("name"));
                        modelInfo.put("size", model.optLong("size", 0)); // размер в байтах
                        modelInfo.put("modified", model.optString("modified_at", ""));
                        models.add(modelInfo);
                    }
                }
            }
        } catch (Exception e) {
            System.err.println("Ошибка получения списка моделей: " + e.getMessage());
        }
        return models;
    }

    // Сохраните старый метод для обратной совместимости
    public List<String> getAvailableModels() {
        List<Map<String, Object>> modelsWithDetails = getAvailableModelsWithDetails();
        return modelsWithDetails.stream()
                .map(model -> (String) model.get("name"))
                .collect(Collectors.toList());
    }

    // Метод для установки модели генерации
    public void setGenerationModel(String modelName) {
        this.generationModel = modelName;
        System.out.println("Модель генерации установлена: " + modelName);
    }

    // Метод для установки модели эмбеддингов
    public void setEmbeddingModel(String modelName) {
        this.embeddingModel = modelName;
        System.out.println("Модель эмбеддингов установлена: " + modelName);
    }

    // Геттер для текущей модели генерации
    public String getGenerationModel() {
        return generationModel;
    }

    // Геттер для текущей модели эмбеддингов
    public String getEmbeddingModel() {
        return embeddingModel;
    }

    private void ensureDatabaseExists() {
        String dbName = dbParams.getProperty("dbname");
        Properties tempParams = new Properties();
        tempParams.putAll(dbParams);
        tempParams.setProperty("dbname", "postgres");

        try (Connection tempConn = DriverManager.getConnection(
                "jdbc:postgresql://" + tempParams.getProperty("host") + ":" + tempParams.getProperty("port") + "/postgres",
                tempParams)) {

            try (Statement stmt = tempConn.createStatement()) {
                ResultSet rs = stmt.executeQuery(
                        "SELECT 1 FROM pg_database WHERE datname = '" + dbName + "'");

                if (!rs.next()) {
                    stmt.executeUpdate("CREATE DATABASE " + dbName);
                    System.out.println("База данных " + dbName + " успешно создана");
                } else {
                    System.out.println("База данных " + dbName + " уже существует");
                }
            }
        } catch (SQLException e) {
            System.err.println("Ошибка при создании базы данных: " + e.getMessage());
        }
    }

    private void connect() {
        try {
            String url = "jdbc:postgresql://" + dbParams.getProperty("host") + ":" + dbParams.getProperty("port") + "/" + dbParams.getProperty("dbname");
            connection = DriverManager.getConnection(url, dbParams);
            connection.setAutoCommit(false);
            System.out.println("Успешное подключение к PostgreSQL");
        } catch (SQLException e) {
            System.err.println("Ошибка подключения к PostgreSQL: " + e.getMessage());
            throw new RuntimeException(e);
        }
    }

    private void initDatabase() {
        try (Statement stmt = connection.createStatement()) {
            System.out.println("Создание таблицы documents...");
            stmt.execute("""
                        CREATE TABLE IF NOT EXISTS documents (
                            id SERIAL PRIMARY KEY,
                            content TEXT NOT NULL,
                            metadata JSONB,
                            created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                            updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
                        )
                    """);

            System.out.println("Создание таблицы embeddings...");
            stmt.execute("""
                        CREATE TABLE IF NOT EXISTS embeddings (
                            id SERIAL PRIMARY KEY,
                            document_id INTEGER REFERENCES documents(id) ON DELETE CASCADE,
                            embedding JSONB NOT NULL,
                            embedding_norm DOUBLE PRECISION,
                            created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                            UNIQUE(document_id)
                        )
                    """);

            // Проверяем существование таблиц
            ResultSet rs = stmt.executeQuery("""
                        SELECT EXISTS (
                            SELECT FROM information_schema.tables 
                            WHERE table_name = 'documents'
                        ) as documents_exists,
                        EXISTS (
                            SELECT FROM information_schema.tables 
                            WHERE table_name = 'embeddings'
                        ) as embeddings_exists
                    """);

            if (rs.next()) {
                System.out.println("Таблица documents существует: " + rs.getBoolean("documents_exists"));
                System.out.println("Таблица embeddings существует: " + rs.getBoolean("embeddings_exists"));
            }

            connection.commit();
            System.out.println("Таблицы успешно инициализированы");

        } catch (SQLException e) {
            try {
                connection.rollback();
            } catch (SQLException ex) {
                System.err.println("Ошибка отката транзакции: " + ex.getMessage());
            }
            System.err.println("Ошибка инициализации базы данных: " + e.getMessage());
            e.printStackTrace();
        }
    }

    public List<Double> getEmbeddings(String text) {
        try {
            if (!isOllamaAvailable()) {
                throw new RuntimeException("Ollama недоступен. Запустите: ollama serve");
            }
            URL url = new URL(String.format("http://%s:%d/api/embeddings", localHostOllama, localPortOllama));
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setDoOutput(true);
            JSONObject payload = new JSONObject();
            payload.put("model", embeddingModel);
            payload.put("prompt", text);
            try (OutputStream os = conn.getOutputStream()) {
                byte[] input = payload.toString().getBytes("utf-8");
                os.write(input, 0, input.length);
            }
            if (conn.getResponseCode() == 200) {
                try (BufferedReader br = new BufferedReader(
                        new InputStreamReader(conn.getInputStream(), "utf-8"))) {
                    String response = br.lines().collect(Collectors.joining());
                    JSONObject jsonResponse = new JSONObject(response);
                    JSONArray embeddingArray = jsonResponse.getJSONArray("embedding");
                    List<Double> embeddings = new ArrayList<>();
                    for (int i = 0; i < embeddingArray.length(); i++) {
                        embeddings.add(embeddingArray.getDouble(i));
                    }
                    return embeddings;
                }
            } else {
                throw new RuntimeException("HTTP Error: " + conn.getResponseCode());
            }
        } catch (Exception e) {
            System.err.println("Ошибка получения эмбеддингов: " + e.getMessage());
            throw new RuntimeException(e);
        }
    }

    private boolean isOllamaAvailable() {
        try {
            URL url = new URL(String.format("http://%s:%d/api/tags", localHostOllama, localPortOllama));
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(3000);
            return conn.getResponseCode() == 200;
        } catch (Exception e) {
            return false;
        }
    }

    private double cosineSimilarity(List<Double> vec1, List<Double> vec2) {
        double dotProduct = 0.0;
        double norm1 = 0.0;
        double norm2 = 0.0;

        for (int i = 0; i < vec1.size(); i++) {
            dotProduct += vec1.get(i) * vec2.get(i);
            norm1 += vec1.get(i) * vec1.get(i);
            norm2 += vec2.get(i) * vec2.get(i);
        }

        if (norm1 == 0 || norm2 == 0) {
            return 0.0;
        }

        return dotProduct / (Math.sqrt(norm1) * Math.sqrt(norm2));
    }

    public int addDocument(String content, JSONObject metadata) {
        int documentId = -1;

        try {
            // Проверяем уникальность документа перед добавлением
            List<Object[]> similarDocs = searchSimilar(content, 1, similarityThreshold);
            if (!similarDocs.isEmpty()) {
                double maxSimilarity = (Double) similarDocs.get(0)[3];
                System.out.printf("Документ уже существует (схожесть: %.3f). Пропускаем добавление.%n", maxSimilarity);
                return -1; // Возвращаем -1 для обозначения пропущенного документа
            }

            // Вставляем документ и получаем ID
            try (PreparedStatement docStmt = connection.prepareStatement(
                    "INSERT INTO documents (content, metadata) VALUES (?, ?::jsonb)",
                    Statement.RETURN_GENERATED_KEYS)) {

                docStmt.setString(1, content);
                docStmt.setString(2, metadata != null ? metadata.toString() : "{}");
                docStmt.executeUpdate();

                // Получаем сгенерированный ID
                ResultSet rs = docStmt.getGeneratedKeys();
                if (rs.next()) {
                    documentId = rs.getInt(1);
                } else {
                    throw new SQLException("Не удалось получить ID документа");
                }
            }

            // Получаем эмбеддинги
            List<Double> embedding = getEmbeddings(content);
            double embeddingNorm = Math.sqrt(embedding.stream()
                    .mapToDouble(d -> d * d)
                    .sum());

            JSONArray embeddingJson = new JSONArray(embedding);

            // Вставляем эмбеддинг
            try (PreparedStatement embStmt = connection.prepareStatement(
                    "INSERT INTO embeddings (document_id, embedding, embedding_norm) VALUES (?, ?::jsonb, ?)")) {

                embStmt.setInt(1, documentId);
                embStmt.setString(2, embeddingJson.toString());
                embStmt.setDouble(3, embeddingNorm);
                embStmt.executeUpdate();
            }

            connection.commit();
            System.out.println("Документ добавлен с ID: " + documentId);
            return documentId;

        } catch (SQLException e) {
            try {
                connection.rollback();
            } catch (SQLException ex) {
                System.err.println("Ошибка отката транзакции: " + ex.getMessage());
            }
            System.err.println("Ошибка добавления документа: " + e.getMessage());
            throw new RuntimeException(e);
        } catch (Exception e) {
            try {
                connection.rollback();
            } catch (SQLException ex) {
                System.err.println("Ошибка отката транзакции: " + ex.getMessage());
            }
            System.err.println("Ошибка при обработке документа: " + e.getMessage());
            throw new RuntimeException(e);
        }
    }

    public void batchAddDocuments(List<Map.Entry<String, JSONObject>> documents) {
        int successCount = 0;
        int skippedCount = 0;

        for (int i = 0; i < documents.size(); i++) {
            try {
                Map.Entry<String, JSONObject> entry = documents.get(i);
                String contentPreview = entry.getKey().substring(0, Math.min(50, entry.getKey().length())) + "...";
                System.out.println("Добавление документа " + (i + 1) + ": " + contentPreview);

                int docId = addDocument(entry.getKey(), entry.getValue());

                if (docId == -1) {
                    skippedCount++;
                    System.out.println("✗ Документ " + (i + 1) + " пропущен (дубликат)");
                } else {
                    successCount++;
                    System.out.println("✓ Документ " + (i + 1) + " добавлен с ID: " + docId);
                }

                // Пауза чтобы не перегружать Ollama
                try {
                    Thread.sleep(100);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            } catch (Exception e) {
                System.err.println("✗ Ошибка при добавлении документа " + (i + 1) + ": " + e.getMessage());
                // Продолжаем обработку остальных документов
            }
        }
        System.out.println("Итог: успешно добавлено " + successCount +
                ", пропущено " + skippedCount +
                " из " + documents.size() + " документов");
        System.out.println("Порог схожести для проверки уникальности: " + similarityThreshold);
    }

    public List<Object[]> searchSimilar(String query, int topK, double threshold) {
        try {
            List<Double> queryEmbedding = getEmbeddings(query);
            double queryNorm = Math.sqrt(queryEmbedding.stream()
                    .mapToDouble(d -> d * d)
                    .sum());

            List<Object[]> results = new ArrayList<>();

            try (Statement stmt = connection.createStatement();
                 ResultSet rs = stmt.executeQuery("""
                            SELECT e.document_id, e.embedding, e.embedding_norm, 
                                   d.content, d.metadata
                            FROM embeddings e
                            JOIN documents d ON e.document_id = d.id
                         """)) {

                while (rs.next()) {
                    int docId = rs.getInt("document_id");
                    String embJson = rs.getString("embedding");
                    double embNorm = rs.getDouble("embedding_norm");
                    String content = rs.getString("content");
                    String metadataStr = rs.getString("metadata");

                    JSONArray embeddingArray = new JSONArray(embJson);
                    List<Double> docEmbedding = new ArrayList<>();
                    for (int i = 0; i < embeddingArray.length(); i++) {
                        docEmbedding.add(embeddingArray.getDouble(i));
                    }

                    double similarity = cosineSimilarity(queryEmbedding, docEmbedding);

                    if (similarity >= threshold) {
                        JSONObject metadata = metadataStr != null ? new JSONObject(metadataStr) : null;
                        results.add(new Object[]{docId, content, metadata, similarity});
                    }
                }
            }

            // Сортировка по убыванию схожести
            results.sort((a, b) -> Double.compare((Double) b[3], (Double) a[3]));

            return results.subList(0, Math.min(topK, results.size()));

        } catch (Exception e) {
            System.err.println("Ошибка поиска: " + e.getMessage());
            throw new RuntimeException(e);
        }
    }

    public Iterator<String> generateResponseStream(String query, String context, String promptTemplate) {
        String prompt = promptTemplate
                .replace("{context}", context)
                .replace("{query}", query);

        return new Iterator<String>() {
            private HttpURLConnection conn;
            private BufferedReader reader;
            private String nextToken;

            {
                try {
                    URL url = new URL(String.format("http://%s:%d/api/generate", localHostOllama, localPortOllama));
                    conn = (HttpURLConnection) url.openConnection();
                    conn.setRequestMethod("POST");
                    conn.setRequestProperty("Content-Type", "application/json");
                    conn.setDoOutput(true);
                    conn.setDoInput(true);

                    JSONObject payload = new JSONObject();
                    payload.put("model", generationModel);
                    payload.put("prompt", "Отвечай только финальным ответом: " + prompt);
                    payload.put("stream", true);
                    // payload.put("raw", true);

                    JSONObject options = new JSONObject();
                    options.put("temperature", 0.1);
                    options.put("top_p", 0.9);
                    payload.put("options", options);

                    try (OutputStream os = conn.getOutputStream()) {
                        byte[] input = payload.toString().getBytes("utf-8");
                        os.write(input, 0, input.length);
                    }
                    reader = new BufferedReader(new InputStreamReader(conn.getInputStream()));
                    nextToken = readNextToken();
                } catch (Exception e) {
                    System.err.println("Ошибка инициализации stream: " + e.getMessage());
                    nextToken = null;
                }
            }

            private String readNextToken() {
                try {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        line = line.trim();
                        if (!line.isEmpty()) {
                            JSONObject data = new JSONObject(line);
                            if (data.has("response")) {
                                return data.getString("response");
                            }
                            if (data.optBoolean("done", false)) {
                                break;
                            }
                        }
                    }
                } catch (Exception e) {
                    System.err.println("Ошибка чтения токена: " + e.getMessage());
                }
                return null;
            }

            @Override
            public boolean hasNext() {
                return nextToken != null && !stopGeneration;
            }

            @Override
            public String next() {
                String current = nextToken;
                nextToken = readNextToken();
                if (current == null) {
                    throw new NoSuchElementException();
                }
                return current;
            }

            public void close() {
                try {
                    if (reader != null) reader.close();
                    if (conn != null) conn.disconnect();
                } catch (IOException e) {
                    System.err.println("Ошибка закрытия stream: " + e.getMessage());
                }
            }
        };
    }

    public String generateResponse(String query, String context, String promptTemplate) {
        String prompt = promptTemplate
                .replace("{context}", context)
                .replace("{query}", query);

        try {
            URL url = new URL(String.format("http://%s:%d/api/generate", localHostOllama, localPortOllama));
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setDoOutput(true);

            JSONObject payload = new JSONObject();
            payload.put("model", generationModel);
            payload.put("prompt", prompt);
            payload.put("stream", false);

            JSONObject options = new JSONObject();
            options.put("temperature", 0.1);
            options.put("top_p", 0.9);
            payload.put("options", options);

            try (OutputStream os = conn.getOutputStream()) {
                byte[] input = payload.toString().getBytes("utf-8");
                os.write(input, 0, input.length);
            }

            if (conn.getResponseCode() == 200) {
                try (BufferedReader br = new BufferedReader(
                        new InputStreamReader(conn.getInputStream(), "utf-8"))) {
                    String response = br.lines().collect(Collectors.joining());
                    JSONObject jsonResponse = new JSONObject(response);
                    return jsonResponse.getString("response");
                }
            } else {
                throw new RuntimeException("HTTP Error: " + conn.getResponseCode());
            }
        } catch (Exception e) {
            System.err.println("Ошибка генерации ответа: " + e.getMessage());
            throw new RuntimeException(e);
        }
    }

    public String ragQuery(String query, String username) {
        try {
            List<Object[]> similarDocs = searchSimilar(query, 3, 0.6);

            // Получаем промт пользователя или используем дефолтный
            String userPrompt = userPrompts.getOrDefault(username, PROMPT_TEMPLATE);

            // Формирование контекста
            String context;
            if (similarDocs.isEmpty()) {
                context = "В базе знаний нет релевантной информации.";
            } else {
                context = similarDocs.stream().map(doc -> String.format("Источник (схожесть: %.3f): %s", (Double) doc[3], doc[1].toString())).collect(Collectors.joining("\n\n"));
            }

            // Добавляем контекст в историю
            addToContextHistory(username, context);

            // Получаем объединенный контекст из истории
            String combinedContext = getCombinedContext(username);

            // Если есть история контекста, добавляем ее к текущему контексту
            String finalContext;
            if (!combinedContext.isEmpty()) {
                finalContext = "Предыдущий контекст:\n" + combinedContext +
                        "\n\nТекущий контекст:\n" + context;
            } else {
                finalContext = context;
            }

            String response = generateResponse(query, finalContext, userPrompt);

            // Сохраняем в историю
            addToChatHistory(username, query, response, similarDocs);

            return response;

        } catch (Exception e) {
            System.err.println("Ошибка RAG запроса: " + e.getMessage());
            return "Извините, произошла ошибка при обработке вашего запроса: " + e.getMessage();
        }
    }

    // ==================== УТИЛИТЫ ====================
    // ==================== УТИЛИТЫ ====================

    public String formatFileSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        int exp = (int) (Math.log(bytes) / Math.log(1024));
        String pre = "KMGTPE".charAt(exp - 1) + "i";
        return String.format("%.1f %sB", bytes / Math.pow(1024, exp), pre);
    }

    // ==================== ОСНОВНАЯ ФУНКЦИЯ ====================

    public static void main(String[] args) {
        Properties dbParams = new Properties();
        dbParams.setProperty("host", "localhost");
        dbParams.setProperty("port", "5432");
        dbParams.setProperty("dbname", "rag_db");
        dbParams.setProperty("user", "postgres");
        dbParams.setProperty("password", "password");
        dbParams.setProperty("similarity_threshold", "0.9");

        OllamaRagPgSQL rag = new OllamaRagPgSQL(dbParams);
        rag.startConsoleChat();
    }
}