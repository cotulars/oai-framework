import java.io.*;
import java.nio.file.*;
import java.util.regex.Pattern;

// Launched in JDK source-file mode. No Python, package installation or shell required.
class McpFixture {
    public static void main(String[] args) throws Exception {
        Files.writeString(Path.of(args[0]), Long.toString(ProcessHandle.current().pid()));
        var input = new BufferedReader(new InputStreamReader(System.in));
        var id = Pattern.compile("\"id\"\\s*:\\s*(\"[a-zA-Z0-9-]+\"|\\d+)");
        for (String line; (line = input.readLine()) != null; ) {
            var match = id.matcher(line);
            if (!match.find()) continue;
            var result = line.contains("initialize") ?
                "{\"protocolVersion\":\"2025-11-25\",\"capabilities\":{\"tools\":{}},\"serverInfo\":{\"name\":\"fixture\",\"version\":\"1\"}}" :
                line.contains("tools/list") ?
                "{\"tools\":[{\"name\":\"echo\",\"inputSchema\":{\"type\":\"object\"}}]}" :
                "{\"content\":[{\"type\":\"text\",\"text\":\"" + System.getenv("ECHO_VALUE") + "\"}]}";
            System.out.printf("{\"jsonrpc\":\"2.0\",\"id\":%s,\"result\":%s}%n", match.group(1), result);
        }
    }
}
