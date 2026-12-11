# Build stage: dependencies are resolved in their own layer so code changes do not re-download them.
FROM eclipse-temurin:21-jdk AS build
WORKDIR /src
COPY .mvn .mvn
COPY mvnw pom.xml ./
RUN chmod +x mvnw && ./mvnw -B -ntp dependency:go-offline
COPY src src
RUN ./mvnw -B -ntp package -DskipTests

# Model stage: the embedder all-MiniLM-L6-v2 and the reranker ms-marco-MiniLM-L6-v2 (both Apache-2.0), checked
# against pinned SHA-256 hashes. Their own layer, so they are downloaded once and cached across code changes.
FROM eclipse-temurin:21-jdk AS model
COPY scripts/fetch-model.sh /fetch-model.sh
RUN bash /fetch-model.sh /models

FROM eclipse-temurin:21-jre
RUN useradd --system --uid 10001 app
WORKDIR /app
COPY --from=model /models /app/models
COPY --from=build /src/target/dsa-ledger-*.jar app.jar
ENV EMBEDDING_MODEL_DIR=/app/models/all-MiniLM-L6-v2 \
    RERANKER_MODEL_DIR=/app/models/ms-marco-MiniLM-L6-v2
USER 10001
EXPOSE 8080
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "/app/app.jar"]
