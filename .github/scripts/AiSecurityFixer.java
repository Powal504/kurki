import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

public class AiSecurityFixer {

    public static void main(String[] args) throws Exception {
        Path reportPath = Path.of("trivy-report.json");
        if (!Files.exists(reportPath)) {
            System.out.println("Brak raportu Trivy.");
            writeGithubOutput("has_vulns=false");
            return;
        }

        String trivyJson = Files.readString(reportPath);
        if (!trivyJson.contains("\"VulnerabilityID\"")) {
            System.out.println("Brak podatności HIGH/CRITICAL! Obraz jest czysty.");
            writeGithubOutput("has_vulns=false");
            return;
        }

        System.out.println("Wykryto podatności! Wysyłam raport do Gemini AI...");
        writeGithubOutput("has_vulns=true");

        String dockerfile = Files.readString(Path.of("Dockerfile"));
        String pomXml = Files.readString(Path.of("pom.xml"));

        String prompt = """
                Jesteś ekspertem DevSecOps i Java Developerem.
                Skaner Trivy wykrył podatności w naszym projekcie Spring Boot (Java 21).
                
                RAPORT TRIVY:
                %s
                
                OBECNY DOCKERFILE:
                %s
                
                OBECNY POM.XML:
                %s
                
                ZADANIE:
                1. Zaktualizuj Dockerfile (np. dodaj 'RUN apk update && apk upgrade --no-cache' w obrazie runtime lub podbij tagi obrazów bazowych).
                2. Zaktualizuj wersje zależności w pom.xml (np. io.jsonwebtoken, google-api-services-gmail, springdoc lub dodaj sekcję <dependencyManagement> nadpisującą podatne biblioteki przechodnie jak netty, jackson, tomcat, postgresql). Nie podbijaj io.jsonwebtoken powyżej 0.11.5, aby nie zepsuć kompatybilności API w JwtService.
                3. Używaj wyłącznie rzeczywistych, istniejących wersji bibliotek w Maven Central.
                4. Zwróć odpowiedź DOKŁADNIE w poniższym formacie przy użyciu znaczników XML (nie używaj bloków ```):
                
                <EXPLANATION>
                Krótkie podsumowanie po polsku w Markdown: jakie CVE znaleziono i które pakiety w pom.xml / Dockerfile zostały zaktualizowane.
                </EXPLANATION>
                <DOCKERFILE>
                Pełna zawartość poprawionego pliku Dockerfile
                </DOCKERFILE>
                <POM>
                Pełna zawartość poprawionego pliku pom.xml
                </POM>
                """.formatted(trivyJson, dockerfile, pomXml);

        String apiKey = System.getenv("GEMINI_API_KEY");
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalStateException("Brak zmiennej środowiskowej GEMINI_API_KEY!");
        }

        String escapedPrompt = escapeJson(prompt);
        String requestBody = """
                {
                  "contents": [{
                    "parts": [{"text": "%s"}]
                  }]
                }
                """.formatted(escapedPrompt);

        HttpClient client = HttpClient.newHttpClient();

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(
                        "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent"
                ))
                .header("Content-Type", "application/json")
                .header("x-goog-api-key", apiKey)
                .POST(HttpRequest.BodyPublishers.ofString(requestBody))
                .build();

        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new RuntimeException("Błąd Gemini API (" + response.statusCode() + "): " + response.body());
        }

        String aiText = extractTextFromGeminiResponse(response.body());

        String newExplanation = extractTagContent(aiText, "EXPLANATION").trim();
        String newDockerfile = stripMarkdownFences(extractTagContent(aiText, "DOCKERFILE"));
        String newPom = stripMarkdownFences(extractTagContent(aiText, "POM"));

        Files.writeString(Path.of("ai-explanation.md"), newExplanation + "\n");
        Files.writeString(Path.of("Dockerfile"), newDockerfile + "\n");
        Files.writeString(Path.of("pom.xml"), newPom + "\n");

        System.out.println("Pomyślnie zapisano poprawiony Dockerfile oraz pom.xml!");
    }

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

            if (closed && sb.toString().contains("<POM>")) {
                return sb.toString();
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