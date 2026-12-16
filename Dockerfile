# syntax=docker/dockerfile:1.7
# Build stage: dependencies are resolved in their own layer so code changes do not re-download them.
FROM eclipse-temurin:21-jdk AS build
WORKDIR /src
COPY .mvn .mvn
COPY mvnw pom.xml ./
RUN --mount=type=cache,target=/root/.m2 chmod +x mvnw && ./mvnw -B -ntp dependency:go-offline
COPY src src
RUN --mount=type=cache,target=/root/.m2 ./mvnw -B -ntp package -DskipTests \
    && cp target/dsa-ledger-*.jar app.jar \
    && java -Djarmode=tools -jar app.jar extract --layers --launcher --destination extracted

# Model stage: the embedder all-MiniLM-L6-v2 and the reranker ms-marco-MiniLM-L6-v2 (both Apache-2.0), checked
# against pinned SHA-256 hashes. Their own layer, so they are downloaded once and cached across code changes.
FROM eclipse-temurin:21-jdk AS model
COPY scripts/fetch-model.sh /fetch-model.sh
RUN bash /fetch-model.sh /models

FROM eclipse-temurin:21-jre
# Take Ubuntu's security fixes released since the base image was built (glibc and others), and drop pebble, a Go
# service manager the base image ships that this app never runs (its Go runtime carries its own CVEs).
RUN apt-get update \
    && apt-get upgrade -y --no-install-recommends \
    && rm -rf /var/lib/apt/lists/* /usr/bin/pebble \
    && groupadd --system --gid 10001 app && useradd --system --uid 10001 --gid 10001 app
WORKDIR /app
COPY --from=model /models /app/models
# Spring Boot layers, least to most often changed, so a code change pushes only the last one.
COPY --from=build /src/extracted/dependencies/ ./
COPY --from=build /src/extracted/spring-boot-loader/ ./
COPY --from=build /src/extracted/snapshot-dependencies/ ./
COPY --from=build /src/extracted/application/ ./
ENV EMBEDDING_MODEL_DIR=/app/models/all-MiniLM-L6-v2 \
    RERANKER_MODEL_DIR=/app/models/ms-marco-MiniLM-L6-v2 \
    JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=55 -XX:+ExitOnOutOfMemoryError"
USER 10001
EXPOSE 8080
# JVM flags live in JAVA_TOOL_OPTIONS, so a Deployment can override them (a command-line flag would win).
ENTRYPOINT ["java", "org.springframework.boot.loader.launch.JarLauncher"]
