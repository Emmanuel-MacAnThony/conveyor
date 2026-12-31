# Build from the repo root:  docker build -f agent/Dockerfile -t conveyor/agent:dev .
# The root is the build context because the agent needs the root pom and the proto module.
# The agent runs next to customers' code in every runner pod, so it gets the same
# hardening as the platform image: layers, non-root, JRE only.

# ---------- Stage 1: build (thrown away) ----------
FROM maven:3.9-eclipse-temurin-25 AS build
WORKDIR /src

# Poms first, alone: Docker caches this layer, so a code-only change skips the slow
# dependency download. Maven reads every module listed in the root pom, so all module
# poms must be present even though we only build the agent.
COPY pom.xml .
COPY proto/pom.xml proto/
COPY agent/pom.xml agent/
COPY platform/pom.xml platform/
RUN mvn -q -pl agent -am dependency:go-offline

COPY proto/src proto/src
COPY agent/src agent/src
# -pl agent: build only the agent.  -am: also build what it needs (proto).
RUN mvn -q -pl agent -am package -DskipTests

# Unpack the jar into folders by how often they change (dependencies rarely, our classes
# every change), so a code change ships only the small last layer.
RUN java -Djarmode=tools -jar agent/target/agent.jar \
        extract --layers --launcher --destination /extracted

# ---------- Stage 2: run ----------
# JRE only: no Maven, no compiler, no source, no poms.
FROM eclipse-temurin:25-jre

# Non-root with a fixed numeric uid. If a malicious handler's reply ever got code running
# inside the agent, it would run as this powerless user: unable to change the agent's
# files, and far from root on the node. Numeric so runAsNonRoot can verify it.
RUN groupadd --system --gid 10001 conveyor \
 && useradd --system --uid 10001 --gid 10001 --no-create-home --home-dir /nonexistent conveyor

WORKDIR /app
# One COPY per layer, least-changing first. Files stay owned by root: readable, not writable.
COPY --from=build /extracted/dependencies/ ./
COPY --from=build /extracted/spring-boot-loader/ ./
COPY --from=build /extracted/snapshot-dependencies/ ./
COPY --from=build /extracted/application/ ./

USER 10001

# Exec form, so java is PID 1 and gets Kubernetes' SIGTERM; that's what makes Spring call
# AgentLoop.stop(). JarLauncher (not PropertiesLauncher): the agent has only one main.
ENTRYPOINT ["java", "-cp", "/app", "org.springframework.boot.loader.launch.JarLauncher"]
