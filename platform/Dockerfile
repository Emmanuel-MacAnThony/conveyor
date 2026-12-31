# Build from the repo root:  docker build -f platform/Dockerfile -t conveyor/platform:dev .
# The root is the build context because platform needs the root pom and the proto module.
#
# One image for every platform role. With nothing set it starts the api; a Deployment
# picks another role with an env var, e.g.
#   LOADER_MAIN=dev.conveyor.apps.reaper.ReaperApplication

# ---------- Stage 1: build (thrown away) ----------
FROM maven:3.9-eclipse-temurin-25 AS build
WORKDIR /src

# Poms first, alone: Docker caches this layer, so a code-only change skips the slow
# dependency download. Maven reads every module listed in the root pom, so all module
# poms must be present even though we only build platform.
COPY pom.xml .
COPY proto/pom.xml proto/
COPY agent/pom.xml agent/
COPY platform/pom.xml platform/
RUN mvn -q -pl platform -am dependency:go-offline

COPY proto/src proto/src
COPY platform/src platform/src
# -pl platform: build only platform.  -am: also build what it needs (proto).
# Tests run in `make test`, not here.
RUN mvn -q -pl platform -am package -DskipTests

# Unpack the jar into folders by how often they change (the jar's layers.idx decides):
# dependencies (~28 MB, rarely), spring-boot-loader (almost never), snapshot-dependencies,
# application (our classes, ~100 KB, every change). --launcher keeps the launcher classes
# so the folders can be started without the jar.
RUN java -Djarmode=tools -jar platform/target/platform.jar \
        extract --layers --launcher --destination /extracted

# ---------- Stage 2: run ----------
# JRE only: no Maven, no compiler, no source, no poms.
FROM eclipse-temurin:25-jre

# A fixed numeric uid, so Kubernetes' runAsNonRoot can check it: it can verify a number,
# not a name. The passwd entry keeps tools that look up the user (and Java's user.home)
# from tripping over an unknown uid.
RUN groupadd --system --gid 10001 conveyor \
 && useradd --system --uid 10001 --gid 10001 --no-create-home --home-dir /nonexistent conveyor

WORKDIR /app
# One COPY per layer, least-changing first. Docker reuses every layer above the first one
# that changed, so a code change rebuilds and ships only the last, small one.
# The files stay owned by root: the app can read its own code but never change it.
COPY --from=build /extracted/dependencies/ ./
COPY --from=build /extracted/spring-boot-loader/ ./
COPY --from=build /extracted/snapshot-dependencies/ ./
COPY --from=build /extracted/application/ ./

USER 10001
EXPOSE 8080

# Exec form (a JSON list), so java itself is PID 1 and gets Kubernetes' SIGTERM directly.
# Shell form would start sh as PID 1, and sh doesn't pass the signal on.
# PropertiesLauncher because the jar uses the ZIP layout: it reads LOADER_MAIN to choose
# the role, and falls back to the Start-Class in the manifest (the api).
ENTRYPOINT ["java", "-cp", "/app", "org.springframework.boot.loader.launch.PropertiesLauncher"]
