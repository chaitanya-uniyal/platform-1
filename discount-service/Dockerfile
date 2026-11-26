# discount-service image. Build the jar first (mvn -B package), then:
#   docker build -t platform1/discount-service:local discount-service
# Maven is the single build: the image only re-packages its jar, so it never resolves dependencies itself and the
# jar in the image is the one the tests ran against.

# Stage 1: split the Boot jar into layers (dependencies change rarely, our classes often), so a code change
# rebuilds only the last, small layer.
FROM eclipse-temurin:21.0.8_9-jre-noble AS layers
WORKDIR /build
ARG JAR=target/discount-service-0.1.0-SNAPSHOT.jar
COPY ${JAR} app.jar
RUN java -Djarmode=tools -jar app.jar extract --layers --launcher --destination extracted

# Stage 2: the runtime. Same JRE as the build (21.0.8), glibc (Ubuntu noble) rather than musl.
FROM eclipse-temurin:21.0.8_9-jre-noble
# Which commit this image was built from (infra/load/run.sh passes it), so a measurement can name the code it measured.
ARG GIT_SHA=unknown
LABEL org.opencontainers.image.revision=$GIT_SHA
RUN groupadd --system --gid 10001 app && useradd --system --uid 10001 --gid app --no-create-home app
WORKDIR /app
COPY --from=layers /build/extracted/dependencies/ ./
COPY --from=layers /build/extracted/spring-boot-loader/ ./
COPY --from=layers /build/extracted/snapshot-dependencies/ ./
COPY --from=layers /build/extracted/application/ ./
USER 10001:10001
EXPOSE 8080
# Container-aware heap; die on OOM so the orchestrator restarts a clean JVM instead of a half-broken one.
# Deployments add their own flags through JAVA_TOOL_OPTIONS (see infra/docker-compose.yml).
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=70 -XX:+ExitOnOutOfMemoryError"
# Exec form: java is PID 1 and receives SIGTERM directly, so graceful shutdown runs.
ENTRYPOINT ["java", "org.springframework.boot.loader.launch.JarLauncher"]
