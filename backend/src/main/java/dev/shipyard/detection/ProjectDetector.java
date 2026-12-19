package dev.shipyard.detection;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.shipyard.applications.ServiceConfig;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.springframework.stereotype.Component;

/**
 * Detects how to build and run a project. Layers are applied from lowest to
 * highest priority, so a higher layer overrides a lower one:
 *
 * <ol>
 *   <li>framework detection (package.json, pom.xml, go.mod, ...)</li>
 *   <li>Procfile {@code web:} startup command</li>
 *   <li>platform.yml</li>
 *   <li>Dockerfile (switches the build to {@code docker build})</li>
 *   <li>explicit configuration stored on the service</li>
 * </ol>
 *
 * If nothing matches, the result has no strategy and needs manual configuration.
 */
@Component
public class ProjectDetector {
    private static final Pattern EXPOSE = Pattern.compile("(?im)^\\s*EXPOSE\\s+(\\d+)");
    private static final Pattern VOLUME = Pattern.compile("(?im)^\\s*VOLUME\\s+(.+)$");
    // Recognize a simple production entry point without interpreting shell syntax.
    private static final Pattern WORKSPACE_ENTRY = Pattern.compile("^node\\s+([\\w./-]+\\.(?:[cm]?js))(?:\\s|$)");
    private static final Pattern WORKSPACE_PATH = Pattern.compile("[\\w./-]+");
    private final ObjectMapper mapper = new ObjectMapper();

    public DetectionResult detect(Path sourceRoot, ServiceConfig explicit) {
        Path root = explicit != null && explicit.rootDirectory() != null && !explicit.rootDirectory().isBlank()
                ? sourceRoot.resolve(explicit.rootDirectory()).normalize() : sourceRoot;
        if (!root.startsWith(sourceRoot)) throw new IllegalArgumentException("Root directory escapes the repository");
        try {
            DetectionResult.Builder b = detectFramework(root);
            applyProcfile(root, b, explicit);
            applyPlatformYml(root, b);
            applyDockerfile(sourceRoot, root, b, explicit);
            b.dockerfiles(findDockerfiles(sourceRoot));
            if (explicit != null) applyExplicit(explicit, b);
            if (b.buildStrategy == null) {
                b.source("MANUAL").note("Could not detect the project type. Add a Dockerfile or platform.yml, or configure the build manually.");
            }
            if (b.projectType == ProjectType.SERVER && b.port == null) b.port(8080);
            if (b.healthCheckPath == null) b.healthCheckPath("/");
            if (b.healthCheckType == null) b.healthCheckType(b.projectType == ProjectType.STATIC ? "HTTP" : "HTTP");
            return b.build();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    // ------------------------------------------------------------------ framework

    DetectionResult.Builder detectFramework(Path root) throws IOException {
        DetectionResult.Builder b = DetectionResult.builder();
        if (Files.isRegularFile(root.resolve("package.json"))) {
            detectNode(root, b);
        } else if (Files.isRegularFile(root.resolve("pom.xml"))) {
            boolean wrapper = Files.isRegularFile(root.resolve("mvnw"));
            String pom = Files.readString(root.resolve("pom.xml"));
            b.projectType(ProjectType.SERVER).buildStrategy(BuildStrategy.MAVEN)
                    .framework(pom.contains("spring-boot") ? "Spring Boot" : "Maven")
                    .packageManager("maven")
                    .buildCommand((wrapper ? "./mvnw" : "mvn") + " -B -DskipTests package")
                    .startCommand("java -jar /app/app.jar").runtime("eclipse-temurin:21-jre").port(8080);
            if (pom.contains("spring-boot-starter-actuator")) b.healthCheckPath("/actuator/health");
        } else if (exists(root, "build.gradle") || exists(root, "build.gradle.kts")) {
            boolean wrapper = Files.isRegularFile(root.resolve("gradlew"));
            String gradle = read(root, "build.gradle").orElseGet(() -> read(root, "build.gradle.kts").orElse(""));
            b.projectType(ProjectType.SERVER).buildStrategy(BuildStrategy.GRADLE)
                    .framework(gradle.contains("org.springframework.boot") ? "Spring Boot" : "Gradle")
                    .packageManager("gradle")
                    .buildCommand((wrapper ? "./gradlew" : "gradle") + " --no-daemon build -x test")
                    .startCommand("java -jar /app/app.jar").runtime("eclipse-temurin:21-jre").port(8080);
            if (gradle.contains("spring-boot-starter-actuator")) b.healthCheckPath("/actuator/health");
        } else if (exists(root, "go.mod")) {
            b.projectType(ProjectType.SERVER).buildStrategy(BuildStrategy.GO).framework("Go").packageManager("go")
                    .buildCommand("CGO_ENABLED=0 go build -o /out/server .").startCommand("/app/server")
                    .runtime("alpine:3").port(8080);
        } else if (exists(root, "Cargo.toml")) {
            String name = read(root, "Cargo.toml").flatMap(ProjectDetector::cargoName).orElse("app");
            b.projectType(ProjectType.SERVER).buildStrategy(BuildStrategy.RUST).framework("Rust").packageManager("cargo")
                    .buildCommand("cargo build --release").startCommand("/app/" + name)
                    .runtime("debian:bookworm-slim").port(8080);
        } else if (exists(root, "requirements.txt") || exists(root, "pyproject.toml")) {
            detectPython(root, b);
        } else if (findCsproj(root).isPresent()) {
            String project = findCsproj(root).get();
            String dll = project.replaceFirst("\\.csproj$", "") + ".dll";
            b.projectType(ProjectType.SERVER).buildStrategy(BuildStrategy.DOTNET).framework(".NET").packageManager("dotnet")
                    .buildCommand("dotnet publish -c Release -o /out").startCommand("dotnet /app/" + dll)
                    .runtime("mcr.microsoft.com/dotnet/aspnet:8.0").port(8080);
        } else if (exists(root, "composer.json") || exists(root, "index.php")) {
            b.projectType(ProjectType.SERVER).buildStrategy(BuildStrategy.PHP).framework("PHP")
                    .packageManager(exists(root, "composer.json") ? "composer" : null)
                    .installCommand(exists(root, "composer.json") ? "composer install --no-dev --optimize-autoloader" : null)
                    .runtime("php:8.3-apache").port(80);
        } else if (exists(root, "index.html")) {
            b.projectType(ProjectType.STATIC).buildStrategy(BuildStrategy.STATIC_FILES).framework("HTML").outputDirectory(".");
        }
        if (b.buildStrategy != null) b.source("FRAMEWORK");
        return b;
    }

    private void detectNode(Path root, DetectionResult.Builder b) throws IOException {
        JsonNode pkg = mapper.readTree(root.resolve("package.json").toFile());
        JsonNode scripts = pkg.path("scripts");
        String pm = exists(root, "pnpm-lock.yaml") ? "pnpm"
                : exists(root, "yarn.lock") ? "yarn"
                : exists(root, "bun.lockb") || exists(root, "bun.lock") ? "bun"
                : "npm";
        b.packageManager(pm).installCommand(installCommand(pm, root));
        String run = pm.equals("npm") ? "npm run " : pm + " run ";
        boolean hasBuild = scripts.hasNonNull("build");
        boolean hasStart = scripts.hasNonNull("start");
        if (scripts.hasNonNull("test") && !scripts.path("test").asText().contains("no test specified")) {
            b.note("A test script exists; set a test command to run it during builds.");
        }

        if (dep(pkg, "next")) {
            boolean export = Stream.of("next.config.js", "next.config.mjs", "next.config.ts", "next.config.cjs")
                    .map(f -> read(root, f).orElse(""))
                    .anyMatch(s -> s.matches("(?s).*output\\s*:\\s*['\"]export['\"].*"));
            b.framework("Next.js").buildCommand(run + "build");
            if (export) {
                b.projectType(ProjectType.STATIC).buildStrategy(BuildStrategy.NODE_STATIC).framework("Next.js (static export)").outputDirectory("out");
            } else {
                b.projectType(ProjectType.SERVER).buildStrategy(nodeServer(pm)).startCommand(run + "start").port(3000);
            }
        } else if (dep(pkg, "nuxt")) {
            b.projectType(ProjectType.SERVER).buildStrategy(nodeServer(pm)).framework("Nuxt").buildCommand(run + "build")
                    .startCommand("node .output/server/index.mjs").port(3000);
        } else if (dep(pkg, "@sveltejs/kit")) {
            if (dep(pkg, "@sveltejs/adapter-static")) {
                b.projectType(ProjectType.STATIC).buildStrategy(BuildStrategy.NODE_STATIC).framework("SvelteKit (static)")
                        .buildCommand(run + "build").outputDirectory("build");
            } else {
                b.projectType(ProjectType.SERVER).buildStrategy(nodeServer(pm)).framework("SvelteKit")
                        .buildCommand(run + "build").startCommand("node build").port(3000);
            }
        } else if (dep(pkg, "astro")) {
            if (dep(pkg, "@astrojs/node")) {
                b.projectType(ProjectType.SERVER).buildStrategy(nodeServer(pm)).framework("Astro (SSR)")
                        .buildCommand(run + "build").startCommand("node ./dist/server/entry.mjs").port(4321);
            } else {
                b.projectType(ProjectType.STATIC).buildStrategy(BuildStrategy.NODE_STATIC).framework("Astro")
                        .buildCommand(run + "build").outputDirectory("dist");
            }
        } else if (dep(pkg, "@angular/core") || exists(root, "angular.json")) {
            b.projectType(ProjectType.STATIC).buildStrategy(BuildStrategy.NODE_STATIC).framework("Angular")
                    .buildCommand(run + "build").outputDirectory(angularOutput(root));
        } else if (dep(pkg, "gatsby")) {
            b.projectType(ProjectType.STATIC).buildStrategy(BuildStrategy.NODE_STATIC).framework("Gatsby")
                    .buildCommand(run + "build").outputDirectory("public");
        } else if (dep(pkg, "react-scripts")) {
            b.projectType(ProjectType.STATIC).buildStrategy(BuildStrategy.NODE_STATIC).framework("React (Create React App)")
                    .buildCommand(run + "build").outputDirectory("build");
        } else if (dep(pkg, "vite") || Stream.of("vite.config.js", "vite.config.ts", "vite.config.mjs", "vite.config.mts").anyMatch(f -> exists(root, f))) {
            String ui = dep(pkg, "react") ? "React" : dep(pkg, "vue") ? "Vue" : dep(pkg, "svelte") ? "Svelte"
                    : dep(pkg, "solid-js") ? "Solid" : dep(pkg, "preact") ? "Preact" : null;
            b.projectType(ProjectType.STATIC).buildStrategy(BuildStrategy.NODE_STATIC)
                    .framework(ui == null ? "Vite" : ui + " + Vite")
                    .buildCommand(run + "build").outputDirectory("dist");
        } else if (dep(pkg, "@vue/cli-service")) {
            b.projectType(ProjectType.STATIC).buildStrategy(BuildStrategy.NODE_STATIC).framework("Vue CLI")
                    .buildCommand(run + "build").outputDirectory("dist");
        } else if (pm.equals("npm") && detectNpmWorkspaceServer(root, pkg, b, hasBuild, hasStart)) {
            // Workspace detection keeps installation and builds in the repository root.
        } else if (hasStart || pkg.hasNonNull("main")) {
            String fw = serverFramework(pkg);
            if (fw == null) fw = pm.equals("bun") ? "Bun" : "Node.js";
            b.projectType(ProjectType.SERVER).buildStrategy(nodeServer(pm)).framework(fw)
                    .buildCommand(hasBuild ? run + "build" : null)
                    .startCommand(hasStart ? (pm.equals("npm") ? "npm start" : pm + " run start") : "node " + pkg.path("main").asText())
                    .port(3000);
        } else if (hasBuild) {
            b.projectType(ProjectType.STATIC).buildStrategy(BuildStrategy.NODE_STATIC).framework("JavaScript")
                    .buildCommand(run + "build").outputDirectory("dist")
                    .note("Assumed a static build into dist/; adjust the output directory if needed.");
        } else if (exists(root, "index.html")) {
            b.projectType(ProjectType.STATIC).buildStrategy(BuildStrategy.STATIC_FILES).framework("HTML").outputDirectory(".");
        }
        b.runtime(pm.equals("bun") ? "oven/bun:1" : "node:lts-alpine");
    }

    private record ServerWorkspace(Path directory, String framework, boolean hasStart) {}

    private boolean detectNpmWorkspaceServer(Path root, JsonNode pkg, DetectionResult.Builder b,
                                             boolean hasBuild, boolean hasStart) throws IOException {
        JsonNode workspaces = pkg.path("workspaces");
        if (!workspaces.isArray()) return false;
        // Without a root start script, require a root build and no conflicting entry point.
        if (!hasStart && (!hasBuild || pkg.hasNonNull("main"))) return false;
        Matcher entry = WORKSPACE_ENTRY.matcher(pkg.path("scripts").path("start").asText().strip());
        Path entryPath = hasStart && entry.find() ? root.resolve(entry.group(1)).normalize() : null;
        if (hasStart && (entryPath == null || !entryPath.startsWith(root))) return false;

        Path realRoot = root.toRealPath();
        var directories = new LinkedHashSet<Path>();
        for (JsonNode declaration : workspaces) {
            String pattern = declaration.asText();
            boolean glob = pattern.endsWith("/*");
            String dir = glob ? pattern.substring(0, pattern.length() - 2) : pattern;
            if (!WORKSPACE_PATH.matcher(dir).matches() || dir.startsWith("/")) continue;
            Path base = root.resolve(dir).normalize();
            if (!base.startsWith(root) || !Files.isDirectory(base, LinkOption.NOFOLLOW_LINKS)
                    || !base.toRealPath().startsWith(realRoot)) continue;
            if (glob) {
                try (Stream<Path> children = Files.list(base)) {
                    children.filter(p -> WORKSPACE_PATH.matcher(p.getFileName().toString()).matches())
                            .filter(p -> Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)).forEach(directories::add);
                }
            } else {
                directories.add(base);
            }
        }

        List<ServerWorkspace> servers = new ArrayList<>();
        for (Path directory : directories) {
            if (directory.equals(root) || (entryPath != null && !entryPath.startsWith(directory))) continue;
            Path manifest = directory.resolve("package.json");
            if (!Files.isRegularFile(manifest, LinkOption.NOFOLLOW_LINKS)) continue;
            try {
                JsonNode child = mapper.readTree(manifest.toFile());
                if (child == null) continue;
                String framework = serverFramework(child);
                boolean childStart = !child.path("scripts").path("start").asText().isBlank();
                if (framework != null) servers.add(new ServerWorkspace(directory, framework, childStart));
            } catch (IOException ignored) {
                // An unreadable workspace manifest is not evidence of a server.
            }
        }
        if (servers.isEmpty()) return false;
        if (servers.size() != 1 || (!hasStart && !servers.getFirst().hasStart())) {
            if (hasStart) return false; // Fall back to the root's explicit start command.
            b.note("Found server workspaces without one unambiguous start target. Add a root start script or configure the server manually.");
            return true;
        }
        ServerWorkspace server = servers.getFirst();
        String workspace = root.relativize(server.directory()).toString();
        b.projectType(ProjectType.SERVER).buildStrategy(BuildStrategy.NODE_SERVER).framework(server.framework())
                .buildCommand(hasBuild ? "npm run build" : null)
                .startCommand(hasStart ? "npm start" : "npm run start --workspace=./" + workspace).port(3000)
                .note("Detected a server in npm workspace " + workspace + "; install and build run from the repository root.");
        return true;
    }

    private static String serverFramework(JsonNode pkg) {
        return dep(pkg, "express") ? "Express" : dep(pkg, "fastify") ? "Fastify" : dep(pkg, "@nestjs/core") ? "NestJS"
                : dep(pkg, "hono") ? "Hono" : dep(pkg, "koa") ? "Koa" : null;
    }

    private static BuildStrategy nodeServer(String pm) {
        return pm.equals("bun") ? BuildStrategy.BUN_SERVER : BuildStrategy.NODE_SERVER;
    }

    private static String installCommand(String pm, Path root) {
        return switch (pm) {
            case "pnpm" -> "corepack enable && pnpm install --frozen-lockfile";
            case "yarn" -> "corepack enable && yarn install";
            case "bun" -> "bun install";
            default -> exists(root, "package-lock.json") ? "npm ci" : "npm install";
        };
    }

    private String angularOutput(Path root) {
        try {
            if (!exists(root, "angular.json")) return "dist";
            JsonNode a = mapper.readTree(root.resolve("angular.json").toFile());
            var projects = a.path("projects");
            if (!projects.fields().hasNext()) return "dist";
            var first = projects.fields().next();
            JsonNode opts = first.getValue().path("architect").path("build").path("options");
            JsonNode out = opts.path("outputPath");
            String builder = first.getValue().path("architect").path("build").path("builder").asText("");
            String base = out.isTextual() ? out.asText() : out.path("base").asText("dist/" + first.getKey());
            // The application builder (Angular 17+) writes the browser bundle into a "browser" subfolder.
            return builder.contains(":application") ? base + "/browser" : base;
        } catch (IOException e) {
            return "dist";
        }
    }

    private void detectPython(Path root, DetectionResult.Builder b) {
        String reqs = (read(root, "requirements.txt").orElse("") + "\n" + read(root, "pyproject.toml").orElse("")).toLowerCase(Locale.ROOT);
        b.projectType(ProjectType.SERVER).buildStrategy(BuildStrategy.PYTHON).packageManager("pip")
                .installCommand(exists(root, "requirements.txt") ? "pip install --no-cache-dir -r requirements.txt" : "pip install --no-cache-dir .")
                .runtime("python:3.12-slim").port(8000);
        String module = exists(root, "main.py") ? "main" : exists(root, "app.py") ? "app" : "app";
        if (exists(root, "manage.py")) {
            b.framework("Django").startCommand(reqs.contains("gunicorn")
                    ? "gunicorn --bind 0.0.0.0:8000 $(basename $(dirname $(ls */wsgi.py | head -n1))).wsgi"
                    : "python manage.py runserver 0.0.0.0:8000");
        } else if (reqs.contains("fastapi")) {
            b.framework("FastAPI").startCommand("uvicorn " + module + ":app --host 0.0.0.0 --port 8000");
        } else if (reqs.contains("flask")) {
            b.framework("Flask").startCommand(reqs.contains("gunicorn")
                    ? "gunicorn --bind 0.0.0.0:8000 " + module + ":app"
                    : "flask --app " + module + " run --host 0.0.0.0 --port 8000");
        } else {
            b.framework("Python").startCommand("python " + module + ".py");
        }
        b.note("Verify the Python start command; it was inferred from the project layout.");
    }

    // ------------------------------------------------------------------ Procfile / platform.yml / Dockerfile / explicit

    /** A Procfile's web process is a convenient startup override for generated server images. */
    private void applyProcfile(Path root, DetectionResult.Builder b, ServiceConfig explicit) throws IOException {
        Path procfile = root.resolve("Procfile");
        // A Dockerfile's CMD/ENTRYPOINT owns startup for Dockerfile builds, including a Dockerfile chosen elsewhere in the repository.
        boolean chosenDockerfile = explicit != null && explicit.dockerfilePath() != null && !explicit.dockerfilePath().isBlank();
        if (!Files.isRegularFile(procfile) || exists(root, "Dockerfile") || chosenDockerfile) return;
        for (String line : Files.readAllLines(procfile)) {
            String entry = line.strip();
            if (entry.isEmpty() || entry.startsWith("#")) continue;
            int colon = entry.indexOf(':');
            if (colon < 0 || !"web".equals(entry.substring(0, colon).strip())) continue;
            String command = entry.substring(colon + 1).strip();
            if (command.isEmpty()) continue;
            b.startCommand(command).projectType(ProjectType.SERVER).source("PROCFILE")
                    .note("Startup command loaded from Procfile (web process).");
            if (b.buildStrategy == null || isStaticStrategy(b.buildStrategy)) {
                if (b.packageManager != null && (b.packageManager.equals("npm") || b.packageManager.equals("pnpm")
                        || b.packageManager.equals("yarn") || b.packageManager.equals("bun"))) {
                    b.buildStrategy(nodeServer(b.packageManager)).runtime(b.packageManager.equals("bun") ? "oven/bun:1" : "node:lts-alpine");
                } else {
                    b.buildStrategy(null).note("Procfile found, but Shipyard could not infer a server build strategy; configure the build in Settings.");
                }
            }
            return;
        }
    }

    private void applyPlatformYml(Path root, DetectionResult.Builder b) throws IOException {
        PlatformConfig c = PlatformConfig.load(root);
        if (c == null) return;
        b.source("PLATFORM_YML").note("Configuration loaded from platform.yml");
        if (c.type() != null) {
            ProjectType t = ProjectType.valueOf(c.type().toUpperCase(Locale.ROOT));
            b.projectType(t);
            if (t == ProjectType.STATIC && (b.buildStrategy == null || !isStaticStrategy(b.buildStrategy))) {
                b.buildStrategy(c.buildCommand() == null ? BuildStrategy.STATIC_FILES : BuildStrategy.NODE_STATIC);
            }
        }
        if (c.install() != null) b.installCommand(c.install());
        if (c.buildCommand() != null) b.buildCommand(c.buildCommand());
        if (c.test() != null) b.testCommand(c.test());
        if (c.output() != null) {
            b.outputDirectory(c.output());
            if (c.type() == null && c.startCommand() == null) {
                b.projectType(ProjectType.STATIC);
                if (b.buildStrategy == null || !isStaticStrategy(b.buildStrategy)) b.buildStrategy(BuildStrategy.NODE_STATIC);
            }
        }
        if (c.startCommand() != null) {
            b.startCommand(c.startCommand());
            if (c.type() == null) b.projectType(ProjectType.SERVER);
            if (b.buildStrategy == null || isStaticStrategy(b.buildStrategy)) b.buildStrategy(BuildStrategy.NODE_SERVER);
        }
        if (c.port() != null) b.port(c.port());
        if (c.image() != null) b.runtime(c.image());
        if (c.healthPath() != null) b.healthCheckPath(c.healthPath());
        if (c.healthType() != null) b.healthCheckType(c.healthType().toUpperCase(Locale.ROOT));
        // Relative to the root directory, where platform.yml lives; applyDockerfile checks it exists.
        if (c.dockerfile() != null) b.dockerfile(c.dockerfile().strip());
    }

    /**
     * Applies the Dockerfile the application builds with, in this order: the service's Dockerfile path
     * (relative to the repository root), platform.yml's {@code build.dockerfile} (relative to the root
     * directory), {@code <root directory>/Dockerfile}. The root directory stays the build context.
     */
    private void applyDockerfile(Path sourceRoot, Path root, DetectionResult.Builder b, ServiceConfig explicit) throws IOException {
        String configured = explicit == null || explicit.dockerfilePath() == null || explicit.dockerfilePath().isBlank()
                ? null : explicit.dockerfilePath().strip();
        Path file;
        if (configured != null) {
            file = sourceRoot.resolve(configured).normalize();
            if (!file.startsWith(sourceRoot)) throw new IllegalArgumentException("Dockerfile path escapes the repository: " + configured);
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw new IllegalArgumentException("Dockerfile not found: " + configured);
        } else {
            if (explicit != null && explicit.buildStrategy() != null && !"DOCKERFILE".equals(explicit.buildStrategy())) {
                b.dockerfile(null);
                return;
            }
            String fromYml = b.dockerfile;
            file = root.resolve(fromYml == null ? "Dockerfile" : fromYml).normalize();
            if (!file.startsWith(sourceRoot)) throw new IllegalArgumentException("platform.yml dockerfile escapes the repository: " + fromYml);
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                if (fromYml != null) b.note("platform.yml names the Dockerfile " + fromYml + ", which does not exist; it was ignored.");
                b.dockerfile(null);
                return;
            }
            if (b.buildStrategy != null && isStaticStrategy(b.buildStrategy) && "PLATFORM_YML".equals(b.source)) {
                b.note("Dockerfile ignored because platform.yml declares a static application.");
                b.dockerfile(null);
                return;
            }
        }
        String dockerfile = Files.readString(file);
        String fw = b.framework;
        String relative = root.relativize(file).toString().replace('\\', '/');
        b.projectType(ProjectType.SERVER).buildStrategy(BuildStrategy.DOCKERFILE).source("DOCKERFILE").dockerfile(relative)
                .framework(fw == null ? "Dockerfile" : "Dockerfile (" + fw + ")")
                .installCommand(null).buildCommand("docker build").runtime("Dockerfile").outputDirectory(null);
        if (!relative.equals("Dockerfile")) {
            String context = sourceRoot.relativize(root).toString().replace('\\', '/');
            b.note("Builds with " + sourceRoot.relativize(file).toString().replace('\\', '/') + ", using "
                    + (context.isEmpty() ? "the repository root" : context) + " as the build context.");
        }
        Matcher m = EXPOSE.matcher(dockerfile);
        if (m.find()) b.port(Integer.parseInt(m.group(1)));
        List<String> declared = dockerfileVolumes(dockerfile);
        b.volumes(declared);
        if (!declared.isEmpty()) {
            b.note("The Dockerfile declares VOLUME " + String.join(", ", declared)
                    + ". Add " + (declared.size() == 1 ? "it" : "them") + " under Volumes to keep the data across deployments.");
        }
    }

    private static final java.util.Set<String> SKIP_DIRS = java.util.Set.of(".git", "node_modules", "vendor", "target", "dist", "build",
            ".venv", "venv", "__pycache__", ".next", ".nuxt", "out");

    /**
     * Dockerfiles in the repository (Dockerfile, Dockerfile.*, *.Dockerfile, *.dockerfile, Containerfile),
     * up to five directories deep, relative to its root. Symbolic links are not followed.
     */
    static List<String> findDockerfiles(Path sourceRoot) {
        List<String> out = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(sourceRoot, 6)) {
            walk.filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS))
                    .filter(p -> {
                        Path rel = sourceRoot.relativize(p);
                        for (Path part : rel) if (SKIP_DIRS.contains(part.toString())) return false;
                        String n = p.getFileName().toString();
                        String lower = n.toLowerCase(Locale.ROOT);
                        return n.equals("Dockerfile") || n.startsWith("Dockerfile.") || lower.endsWith(".dockerfile") || n.equals("Containerfile");
                    })
                    .map(p -> sourceRoot.relativize(p).toString().replace('\\', '/'))
                    .sorted((a, c) -> a.chars().filter(ch -> ch == '/').count() != c.chars().filter(ch -> ch == '/').count()
                            ? Long.compare(a.chars().filter(ch -> ch == '/').count(), c.chars().filter(ch -> ch == '/').count()) : a.compareTo(c))
                    .limit(50)
                    .forEach(out::add);
        } catch (IOException | UncheckedIOException e) {
            // unreadable directories: list what was found
        }
        return out;
    }

    /** Paths from VOLUME instructions (shell or JSON form). */
    static List<String> dockerfileVolumes(String dockerfile) {
        List<String> out = new java.util.ArrayList<>();
        Matcher m = VOLUME.matcher(dockerfile);
        while (m.find()) {
            for (String part : m.group(1).replaceAll("[\\[\\]\",]", " ").strip().split("\\s+")) {
                if (part.startsWith("/") && !out.contains(part)) out.add(part);
            }
        }
        return out;
    }

    private static void applyExplicit(ServiceConfig s, DetectionResult.Builder b) {
        boolean any = false;
        if (s.buildStrategy() != null) { b.buildStrategy(BuildStrategy.valueOf(s.buildStrategy())); any = true; }
        if (s.projectType() != null) { b.projectType(ProjectType.valueOf(s.projectType())); any = true; }
        if (s.framework() != null) b.framework(s.framework());
        if (s.installCommand() != null) { b.installCommand(blankToNull(s.installCommand())); any = true; }
        if (s.buildCommand() != null) { b.buildCommand(blankToNull(s.buildCommand())); any = true; }
        if (s.testCommand() != null) { b.testCommand(blankToNull(s.testCommand())); any = true; }
        if (s.startCommand() != null) { b.startCommand(blankToNull(s.startCommand())); any = true; }
        if (s.outputDirectory() != null) { b.outputDirectory(blankToNull(s.outputDirectory())); any = true; }
        if (s.packageManager() != null) b.packageManager(s.packageManager());
        if (s.runtimeImage() != null) { b.runtime(s.runtimeImage()); any = true; }
        if (s.internalPort() != null) { b.port(s.internalPort()); any = true; }
        if (s.healthCheckPath() != null) b.healthCheckPath(s.healthCheckPath());
        if (s.healthCheckType() != null) b.healthCheckType(s.healthCheckType());
        if (any) b.source("EXPLICIT");
    }

    static boolean isStaticStrategy(BuildStrategy s) {
        return s == BuildStrategy.NODE_STATIC || s == BuildStrategy.STATIC_FILES;
    }

    // ------------------------------------------------------------------ helpers

    private static boolean dep(JsonNode pkg, String name) {
        return pkg.path("dependencies").has(name) || pkg.path("devDependencies").has(name);
    }

    private static boolean exists(Path root, String file) {
        return Files.exists(root.resolve(file));
    }

    private static Optional<String> read(Path root, String file) {
        try {
            Path p = root.resolve(file);
            return Files.isRegularFile(p) ? Optional.of(Files.readString(p)) : Optional.empty();
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    private static Optional<String> cargoName(String toml) {
        Matcher m = Pattern.compile("(?s)\\[package\\].*?\\bname\\s*=\\s*\"([^\"]+)\"").matcher(toml);
        return m.find() ? Optional.of(m.group(1)) : Optional.empty();
    }

    private static Optional<String> findCsproj(Path root) {
        try (Stream<Path> s = Files.list(root)) {
            return s.map(p -> p.getFileName().toString()).filter(n -> n.endsWith(".csproj")).sorted().findFirst();
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }
}
