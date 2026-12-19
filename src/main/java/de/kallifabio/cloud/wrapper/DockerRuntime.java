package de.kallifabio.cloud.wrapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Startet Backend-Server in Docker-Containern ({@code ServerGroup.X.Runtime: docker}). Der Serverordner wird
 * eingehaengt, die Konsole laeuft ueber {@code docker run -i}, der Port wird nur auf der Bind-Adresse veroeffentlicht.
 */
final class DockerRuntime {

    static final String DEFAULT_IMAGE = "eclipse-temurin:21-jre";
    /** Name, unter dem ein Container den Rechner erreicht, auf dem er laeuft. */
    static final String HOST_ALIAS = "host.docker.internal";

    private static final Pattern MEMORY = Pattern.compile("([0-9.]+)\\s*([KMG]i?B)");

    record Stats(double cpuPercent, long memoryMb) {
    }

    private DockerRuntime() {
    }

    static String containerName(String wrapperId, String serverName) {
        return ("kallicloud-" + wrapperId.replace("Wrapper-", "") + "-" + serverName).replaceAll("[^A-Za-z0-9_.-]", "_");
    }

    /**
     * @param javaCommand das Kommando, wie es ohne Docker liefe ("java", Optionen, "-jar", Jar, Argumente)
     * @param user        "uid:gid" oder leer (Windows)
     */
    static List<String> command(String docker, String name, Path serverDir, int memoryMb, String publishHost, int port,
                                Map<String, String> environment, String user, String image, List<String> javaCommand) {
        List<String> command = new ArrayList<>(List.of(docker, "run", "--rm", "-i", "--init",
                "--name", name, "--label", "kallicloud=true",
                "--add-host", HOST_ALIAS + ":host-gateway",
                "-v", serverDir.toAbsolutePath().normalize() + ":/server", "-w", "/server",
                // etwas Luft fuer Metaspace und Netzwerkpuffer ueber dem Java-Heap
                "--memory", (memoryMb + Math.max(512, memoryMb / 2)) + "m",
                "-p", publishHost + ":" + port + ":" + port));
        if (user != null && !user.isBlank()) {
            command.add("--user");
            command.add(user);
        }
        environment.forEach((key, value) -> {
            command.add("-e");
            command.add(key + "=" + value);
        });
        command.add(image);
        command.addAll(javaCommand);
        return command;
    }

    /** Unter Linux sollen die Dateien im Serverordner dem Wrapper-Benutzer gehoeren, nicht root. */
    static String currentUser(Path serverDir) {
        try {
            Object uid = Files.getAttribute(serverDir, "unix:uid");
            Object gid = Files.getAttribute(serverDir, "unix:gid");
            return uid + ":" + gid;
        } catch (IOException | UnsupportedOperationException | IllegalArgumentException e) {
            return "";
        }
    }

    /** null, wenn der Docker-Dienst antwortet, sonst die Fehlermeldung. */
    static String unavailableReason(String docker) {
        Result result = run(20, docker, "version", "--format", "{{.Server.Version}}");
        return result.exit == 0 ? null : result.output.isBlank() ? "keine Antwort von Docker" : result.output;
    }

    /** Laedt das Image vorab, damit der erste Start nicht in den Start-Timeout laeuft. */
    static boolean ensureImage(String docker, String image) {
        if (run(30, docker, "image", "inspect", "--format", "{{.Id}}", image).exit == 0) {
            return true;
        }
        return run(600, docker, "pull", "--quiet", image).exit == 0;
    }

    /** Entfernt auch einen nach einem Wrapper-Absturz liegen gebliebenen Container dieses Namens. */
    static void remove(String docker, String name) {
        run(30, docker, "rm", "--force", name);
    }

    static void kill(String docker, String name) {
        run(30, docker, "kill", name);
    }

    static Stats stats(String docker, String name) {
        Result result = run(15, docker, "stats", "--no-stream", "--format", "{{.CPUPerc}};{{.MemUsage}}", name);
        return result.exit == 0 ? parseStats(result.output) : null;
    }

    /** Format "12.34%;512.3MiB / 1.5GiB". */
    static Stats parseStats(String line) {
        String[] parts = line.trim().split(";");
        if (parts.length != 2) {
            return null;
        }
        try {
            double cpu = Double.parseDouble(parts[0].replace("%", "").trim());
            Matcher matcher = MEMORY.matcher(parts[1]);
            if (!matcher.find()) {
                return null;
            }
            double value = Double.parseDouble(matcher.group(1));
            double factor = switch (matcher.group(2).substring(0, 1).toUpperCase(Locale.ROOT)) {
                case "G" -> 1024;
                case "K" -> 1.0 / 1024;
                default -> 1;
            };
            return new Stats(cpu, Math.round(value * factor));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private record Result(int exit, String output) {
    }

    private static Result run(int timeoutSeconds, String... command) {
        Path out = null;
        try {
            out = Files.createTempFile("docker-", ".log");
            Process process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(out.toFile()).start();
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return new Result(-1, "Zeitueberschreitung");
            }
            return new Result(process.exitValue(), new String(Files.readAllBytes(out), StandardCharsets.UTF_8).trim());
        } catch (IOException e) {
            return new Result(-1, String.valueOf(e.getMessage()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Result(-1, "abgebrochen");
        } finally {
            if (out != null) {
                try {
                    Files.deleteIfExists(out);
                } catch (IOException ignored) {
                    // Temp-Datei
                }
            }
        }
    }
}
