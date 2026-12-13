# Build from the repo root:  docker build -f platform/Dockerfile -t conveyor/platform .
# One image for every platform role. Each Deployment chooses its main, e.g.
#   java -Dloader.main=dev.conveyor.apps.queue.QueueApplication -jar /app/platform.jar

# ---------- Stage 1: build (thrown away) ----------
FROM maven:3.9-eclipse-temurin-25 AS build
WORKDIR /src

# Poms first so dependency downloads are cached across code-only changes.
COPY pom.xml .
COPY proto/pom.xml proto/
COPY agent/pom.xml agent/
COPY platform/pom.xml platform/
RUN mvn -q -pl platform -am dependency:go-offline

COPY proto/src proto/src
COPY platform/src platform/src
RUN mvn -q -pl platform -am package -DskipTests

# ---------- Stage 2: run ----------
FROM eclipse-temurin:25-jre
COPY --from=build /src/platform/target/platform.jar /app/platform.jar
ENTRYPOINT ["java", "-jar", "/app/platform.jar"]
