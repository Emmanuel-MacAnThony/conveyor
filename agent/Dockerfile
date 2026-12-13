# Build from the repo root:  docker build -f agent/Dockerfile -t conveyor/agent .
# The root pom is needed because it pins every version the agent inherits.

# ---------- Stage 1: build (thrown away) ----------
FROM maven:3.9-eclipse-temurin-25 AS build
WORKDIR /src

# Poms first, alone: Docker caches this layer, so a code-only change skips
# the slow dependency download. Maven reads every module listed in the root
# pom, so all module poms must be present even though we only build the agent.
COPY pom.xml .
COPY proto/pom.xml proto/
COPY agent/pom.xml agent/
COPY platform/pom.xml platform/
RUN mvn -q -pl agent -am dependency:go-offline

COPY proto/src proto/src
COPY agent/src agent/src
# -pl agent: build only the agent.  -am: also build what it needs (proto).
RUN mvn -q -pl agent -am package -DskipTests

# ---------- Stage 2: run ----------
# JRE only: no Maven, no compiler, no source, no poms.
FROM eclipse-temurin:25-jre
COPY --from=build /src/agent/target/agent.jar /app/agent.jar
ENTRYPOINT ["java", "-jar", "/app/agent.jar"]
