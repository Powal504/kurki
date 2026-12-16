import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.TimeUnit;

public class AiSecurityFixer {

    private static final int MAX_ATTEMPTS = 3;
    private static final String[] MODELS = {
            "gemini-2.5-flash",
            "gemini-3.5-flash-lite"
    };

    public static void main(String[] args) throws Exception {
        Path reportPath = Path.of("trivy-report.txt");
        if (!Files.exists(reportPath)) {
            System.out.println("Brak raportu Trivy.");
            writeGithubOutput("has_vulns=false");
            return;
        }

        String trivyReport = Files.readString(reportPath);
        if (!trivyReport.contains("CVE-") && !trivyReport.contains("GHSA-")) {
            System.out.println("Brak podatności HIGH/CRITICAL! Obraz jest czysty.");
            writeGithubOutput("has_vulns=false");
            return;
        }

        String apiKey = System.getenv("GEMINI_API_KEY");
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalStateException("Brak zmiennej środowiskowej GEMINI_API_KEY!");
        }

        System.out.println("Wykryto podatności! Rozpoczynam proces AI Remediation...");

        String originalDockerfile = Files.readString(Path.of("Dockerfile"));
        String originalPomXml = Files.readString(Path.of("pom.xml"));
        String lastErrorFeedback = null;

        HttpClient client = HttpClient.newHttpClient();

        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            String model = MODELS[Math.min(attempt - 1, MODELS.length - 1)];
            System.out.printf("=== Próba %d/%d generowania poprawki (model: %s) ===%n", attempt, MAX_ATTEMPTS, model);

            String prompt = buildPrompt(trivyReport, originalDockerfile, originalPomXml, lastErrorFeedback);
            String requestBody = buildRequestBody(model, prompt);

            HttpResponse<String> response = sendWithRetry(client, apiKey, model, prompt, requestBody);
            if (response.statusCode() != 200) {
                throw new RuntimeException("Błąd Gemini API (" + response.statusCode() + "): " + response.body());
            }

            try {
                String aiText = extractTextFromGeminiResponse(response.body());

                String newExplanation = extractTagContent(aiText, "EXPLANATION").trim();
                String newDockerfile = stripMarkdownFences(extractTagContent(aiText, "DOCKERFILE"));
                String newPom = stripMarkdownFences(extractTagContent(aiText, "POM"));

                newPom = ensureSpringBootManagedProperties(newPom, trivyReport);

                Files.writeString(Path.of("ai-explanation.md"), newExplanation + "\n");
                Files.writeString(Path.of("Dockerfile"), newDockerfile + "\n");
                Files.writeString(Path.of("pom.xml"), newPom + "\n");

                System.out.println("Weryfikuję poprawność zależności Mavena (mvn dependency:resolve -B)...");
                MavenResult mvnResult = verifyMavenDependencies();

                if (mvnResult.success) {
                    System.out.println("Sukces! Zależności Mavena rozwiązały się poprawnie.");
                    writeGithubOutput("has_vulns=true");
                    return;
                }

                System.err.println("Błąd rozwiązywania zależności w próbie #" + attempt + ":\n" + mvnResult.errorTail);
                lastErrorFeedback = mvnResult.errorTail;
            } catch (Exception parseEx) {
                System.err.println("Błąd parsowania odpowiedzi AI w próbie #" + attempt + ": " + parseEx.getMessage());
                lastErrorFeedback = "Poprzednia odpowiedź nie zawierała poprawnych znaczników <EXPLANATION>...</EXPLANATION>, <DOCKERFILE>...</DOCKERFILE> i <POM>...</POM>. Zwróć dokładnie te trzy bloki w całości, bez skracania pliku pom.xml.";
            }

            Files.writeString(Path.of("Dockerfile"), originalDockerfile);
            Files.writeString(Path.of("pom.xml"), originalPomXml);
            Files.deleteIfExists(Path.of("ai-explanation.md"));
        }

        throw new RuntimeException("Nie udało się wygenerować poprawnego pliku pom.xml po " + MAX_ATTEMPTS + " próbach. Ostatni błąd:\n" + lastErrorFeedback);
    }

    private static String ensureSpringBootManagedProperties(String pom, String trivyReport) {
        if (!pom.contains("<properties>")) {
            return pom;
        }
        StringBuilder propsToInject = new StringBuilder();
        if (trivyReport.contains("spring-webmvc") || trivyReport.contains("spring-webflux") || trivyReport.contains("spring-expression")) {
            if (!pom.contains("<spring-framework.version>")) {
                propsToInject.append("\n        <spring-framework.version>6.2.19</spring-framework.version>");
            }
        }
        if (trivyReport.contains("tomcat-embed-core") && !pom.contains("<tomcat.version>")) {
            propsToInject.append("\n        <tomcat.version>10.1.59</tomcat.version>");
        }
        if (trivyReport.contains("netty-") && !pom.contains("<netty.version>")) {
            propsToInject.append("\n        <netty.version>4.1.137.Final</netty.version>");
        }
        if (trivyReport.contains("jackson-") && !pom.contains("<jackson-bom.version>")) {
            propsToInject.append("\n        <jackson-bom.version>2.21.7</jackson-bom.version>");
        }
        if (trivyReport.contains("org.postgresql:postgresql") && !pom.contains("<postgresql.version>")) {
            propsToInject.append("\n        <postgresql.version>42.7.12</postgresql.version>");
        }
        if (trivyReport.contains("micrometer-core") && !pom.contains("<micrometer.version>")) {
            propsToInject.append("\n        <micrometer.version>1.15.12</micrometer.version>");
        }
        if (trivyReport.contains("spring-data-commons") && !pom.contains("<spring-data-bom.version>")) {
            propsToInject.append("\n        <spring-data-bom.version>2025.0.12</spring-data-bom.version>");
        }

        if (!propsToInject.isEmpty()) {
            return pom.replace("<properties>", "<properties>" + propsToInject);
        }
        return pom;
    }

    private static String buildRequestBody(String model, String prompt) {
        String generationConfig;
        if (model.startsWith("gemini-2.5")) {
            generationConfig = """
                    "generationConfig": {
                      "temperature": 0.2,
                      "maxOutputTokens": 16384,
                      "thinkingConfig": {
                        "thinkingBudget": 0
                      }
                    }
                    """;
        } else {
            generationConfig = """
                    "generationConfig": {
                      "temperature": 0.2,
                      "maxOutputTokens": 16384
                    }
                    """;
        }

        return """
                {
                  "contents": [{
                    "parts": [{"text": "%s"}]
                  }],
                  %s
                }
                """.formatted(escapeJson(prompt), generationConfig);
    }

    private static HttpResponse<String> sendWithRetry(HttpClient client, String apiKey, String model, String prompt, String initialRequestBody) throws Exception {
        String currentModel = model;
        String currentBody = initialRequestBody;
        HttpResponse<String> lastResponse = null;

        for (int i = 0; i < 4; i++) {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create("https://generativelanguage.googleapis.com/v1beta/models/" + currentModel + ":generateContent"))
                    .header("Content-Type", "application/json")
                    .header("x-goog-api-key", apiKey)
                    .POST(HttpRequest.BodyPublishers.ofString(currentBody))
                    .build();

            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            lastResponse = response;
            int code = response.statusCode();

            if (code == 200) {
                return response;
            }

            if (code == 429 || code == 500 || code == 502 || code == 503 || code == 504) {
                System.out.printf("Otrzymano HTTP %d dla %s. Czekam 15s i przełączam na gemini-3.5-flash-lite...%n", code, currentModel);
                currentModel = "gemini-3.5-flash-lite";
                currentBody = buildRequestBody(currentModel, prompt);
                Thread.sleep(15_000);
                continue;
            }

            return response;
        }
        return lastResponse;
    }

    private static String buildPrompt(String trivyReport, String dockerfile, String pomXml, String lastErrorFeedback) {
        String retryFeedback = "";
        if (lastErrorFeedback != null && !lastErrorFeedback.isBlank()) {
            retryFeedback = """
                    
                    UWAGA — POPRZEDNIA PRÓBA ZAKOŃCZYŁA SIĘ BŁĘDEM:
                    %s
                    Popraw ten błąd, użyj wyłącznie istniejących wersji w Maven Central i zachowaj wszystkie trzy znaczniki XML w całości!
                    """.formatted(lastErrorFeedback);
        }

        return """
                Jesteś ekspertem DevSecOps i Java Developerem.
                Skaner Trivy wykrył podatności w naszym projekcie Spring Boot (Java 21).
                
                RAPORT TRIVY:
                %s
                
                OBECNY DOCKERFILE:
                %s
                
                OBECNY POM.XML:
                %s
                %s
                ZADANIE:
                1. Zaktualizuj Dockerfile (dodaj 'RUN apk update && apk upgrade --no-cache' w obrazie runtime lub podbij tagi obrazów bazowych).
                2. Aby załatać podatności w bibliotekach zarządzanych przez Spring Boot, podbij wersję `spring-boot-starter-parent` (do najnowszej wersji patchowej z linii 3.5.x), ORAZ jawnie nadpisz w sekcji `<properties>` pliku `pom.xml` właściwości odpowiadające bibliotekom z raportu Trivy (np. `<spring-framework.version>6.2.19</spring-framework.version>`, `<tomcat.version>`, `<netty.version>`, `<jackson-bom.version>`, `<postgresql.version>`, `<micrometer.version>`) do ich wersji `FixedVersion` z odpowiedniej gałęzi. Nie zmieniaj major wersji Spring Boota na 4.x ani Spring Framework na 7.x.
                3. Zaktualizuj wersje bezpośrednich zależności w pom.xml (np. io.jsonwebtoken, google-api-services-gmail, springdoc, postgresql, commons-text), jeśli raport Trivy wskazuje na ich podatności. Nie podbijaj `io.jsonwebtoken` powyżej `0.11.5`.
                4. Zwróć odpowiedź DOKŁADNIE w poniższym formacie przy użyciu znaczników XML (bez bloków ``` oraz bez pomijania fragmentów pliku pom.xml):
                
                <EXPLANATION>
                Krótkie podsumowanie po polsku w Markdown: jakie CVE znaleziono i które pakiety w pom.xml / Dockerfile zostały zaktualizowane.
                </EXPLANATION>
                <DOCKERFILE>
                Pełna zawartość poprawionego pliku Dockerfile
                </DOCKERFILE>
                <POM>
                Pełna zawartość poprawionego pliku pom.xml
                </POM>
                """.formatted(trivyReport, dockerfile, pomXml, retryFeedback);
    }

    private static MavenResult verifyMavenDependencies() {
        try {
            boolean isWindows = System.getProperty("os.name").toLowerCase().contains("win");
            ProcessBuilder pb = isWindows
                    ? new ProcessBuilder("cmd.exe", "/c", "mvn", "dependency:resolve", "-B", "-ntp")
                    : new ProcessBuilder("mvn", "dependency:resolve", "-B", "-ntp");

            pb.redirectErrorStream(true);
            Process process = pb.start();
            String output = new String(process.getInputStream().readAllBytes());
            boolean finished = process.waitFor(5, TimeUnit.MINUTES);

            if (!finished) {
                process.destroyForcibly();
                return new MavenResult(false, "Przekroczono limit czasu (5 minut) podczas wykonywania mvn dependency:resolve.");
            }

            if (process.exitValue() == 0) {
                return new MavenResult(true, "");
            }

            String[] lines = output.split("\\R");
            int start = Math.max(0, lines.length - 35);
            StringBuilder tail = new StringBuilder();
            for (int i = start; i < lines.length; i++) {
                tail.append(lines[i]).append("\n");
            }
            return new MavenResult(false, tail.toString());
        } catch (Exception e) {
            return new MavenResult(false, "Wyjątek podczas uruchamiania Mavena: " + e.getMessage());
        }
    }

    private record MavenResult(boolean success, String errorTail) {}

    private static void writeGithubOutput(String line) throws IOException {
        String githubOutput = System.getenv("GITHUB_OUTPUT");
        if (githubOutput != null) {
            Files.writeString(Path.of(githubOutput), line + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        }
    }

    private static String escapeJson(String input) {
        return input
                .replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\b", "\\b")
                .replace("\f", "\\f")
                .replace("\n", "\\n")
                .replace("\r", "\\r")
                .replace("\t", "\\t");
    }

    private static String extractTextFromGeminiResponse(String json) {
        String key = "\"text\"";
        int keyIdx = json.indexOf(key);
        while (keyIdx != -1) {
            int colonIdx = json.indexOf(':', keyIdx + key.length());
            if (colonIdx == -1) break;
            int startQuote = json.indexOf('"', colonIdx + 1);
            if (startQuote == -1) break;

            StringBuilder sb = new StringBuilder();
            boolean escaped = false;
            boolean closed = false;

            for (int i = startQuote + 1; i < json.length(); i++) {
                char c = json.charAt(i);
                if (escaped) {
                    if (c == 'u' && i + 4 < json.length()) {
                        String hex = json.substring(i + 1, i + 5);
                        sb.append((char) Integer.parseInt(hex, 16));
                        i += 4;
                    } else {
                        switch (c) {
                            case 'n' -> sb.append('\n');
                            case 'r' -> sb.append('\r');
                            case 't' -> sb.append('\t');
                            case '\\' -> sb.append('\\');
                            case '"' -> sb.append('"');
                            default -> sb.append(c);
                        }
                    }
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == '"') {
                    closed = true;
                    break;
                } else {
                    sb.append(c);
                }
            }

            String candidate = sb.toString();
            if (closed
                    && candidate.contains("<EXPLANATION>")
                    && candidate.contains("<DOCKERFILE>")
                    && candidate.contains("<POM>")) {
                return candidate;
            }
            keyIdx = json.indexOf(key, startQuote + 1);
        }
        throw new RuntimeException("Nie udało się odczytać poprawnej odpowiedzi z Gemini: " + json);
    }

    private static String extractTagContent(String text, String tag) {
        String openTag = "<" + tag + ">";
        String closeTag = "</" + tag + ">";
        int start = text.indexOf(openTag);
        if (start == -1) {
            throw new RuntimeException("Brak znacznika " + openTag + " w odpowiedzi AI!");
        }
        start += openTag.length();
        int end = text.indexOf(closeTag, start);
        if (end == -1) {
            throw new RuntimeException("Brak zamykającego znacznika " + closeTag + " w odpowiedzi AI!");
        }
        return text.substring(start, end);
    }

    private static String stripMarkdownFences(String content) {
        String trimmed = content.trim();
        if (trimmed.startsWith("```")) {
            int firstNewline = trimmed.indexOf('\n');
            if (firstNewline != -1) {
                trimmed = trimmed.substring(firstNewline + 1);
            }
        }
        if (trimmed.endsWith("```")) {
            trimmed = trimmed.substring(0, trimmed.length() - 3);
        }
        return trimmed.trim();
    }
}