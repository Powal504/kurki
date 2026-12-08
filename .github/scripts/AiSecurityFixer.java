import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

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
                2. Zaktualizuj wersje zależności w pom.xml (np. io.jsonwebtoken, google-api-services-gmail, springdoc lub dodaj sekcję <dependencyManagement> nadpisującą podatne biblioteki przechodnie jak netty, jackson, tomcat, postgresql).
                3. Zwróć odpowiedź DOKŁADNIE w poniższym formacie przy użyciu znaczników XML (nie używaj bloków ```):
                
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
                .uri(URI.create("[https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent?key=](https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent?key=)" + apiKey))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(requestBody))
                .build();

        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new RuntimeException("Błąd Gemini API (" + response.statusCode() + "): " + response.body());
        }

        String aiText = extractTextFromGeminiResponse(response.body());

        String newExplanation = extractTagContent(aiText, "EXPLANATION");
        String newDockerfile = extractTagContent(aiText, "DOCKERFILE");
        String newPom = extractTagContent(aiText, "POM");

        Files.writeString(Path.of("ai-explanation.md"), newExplanation.trim());
        Files.writeString(Path.of("Dockerfile"), newDockerfile.trim() + "\n");
        Files.writeString(Path.of("pom.xml"), newPom.trim() + "\n");

        System.out.println("Pomyślnie zapisano poprawiony Dockerfile oraz pom.xml!");
    }

    private static void writeGithubOutput(String line) throws IOException {
        String githubOutput = System.getenv("GITHUB_OUTPUT");
        if (githubOutput != null) {
            Files.writeString(Path.of(githubOutput), line + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        }
    }

    private static String escapeJson(String input) {
        return input.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\r", "\\r")
                .replace("\n", "\\n")
                .replace("\t", "\\t");
    }

    private static String extractTextFromGeminiResponse(String json) {
        Pattern pattern = Pattern.compile("\"text\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"");
        Matcher matcher = pattern.matcher(json);
        if (matcher.find()) {
            return matcher.group(1)
                    .replace("\\n", "\n")
                    .replace("\\r", "\r")
                    .replace("\\t", "\t")
                    .replace("\\\"", "\"")
                    .replace("\\\\", "\\");
        }
        throw new RuntimeException("Nie udało się odczytać pola 'text' z odpowiedzi Gemini: " + json);
    }

    private static String extractTagContent(String text, String tag) {
        Pattern pattern = Pattern.compile("<" + tag + ">([\\s\\S]*?)</" + tag + ">");
        Matcher matcher = pattern.matcher(text);
        if (matcher.find()) {
            return matcher.group(1);
        }
        throw new RuntimeException("Brak znacznika <" + tag + "> w odpowiedzi AI!");
    }
}