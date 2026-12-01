# ==============================================================================
# cce-protocol-service
# ==============================================================================
# IMPORTANT — the build context is the WORKSPACE directory, not this repository.
# This service depends on cce-common-util as a Gradle composite build
# (settings.gradle: includeBuild '../cce-common-util'), and Docker COPY cannot reach outside its
# build context. Build from the directory holding both repositories:
#
#     docker build -f cce-protocol-service/Dockerfile -t cce-protocol-service:2.0.0 .
#
# Building with this repository as the context fails in stage 1 with
# "Included build '/.../cce-common-util' does not exist".
# ==============================================================================

# ==============================================================================
# Stage 1: Build
# ==============================================================================
FROM eclipse-temurin:21-jdk-alpine AS builder

WORKDIR /workspace

# The shared library first — it changes less often than the service, so it layers better.
COPY cce-common-util/gradle/ cce-common-util/gradle/
COPY cce-common-util/gradlew cce-common-util/build.gradle cce-common-util/settings.gradle cce-common-util/
COPY cce-common-util/src/ cce-common-util/src/

# Service build files before source, for dependency-resolution layer caching
COPY cce-protocol-service/gradle/ cce-protocol-service/gradle/
COPY cce-protocol-service/gradlew cce-protocol-service/build.gradle cce-protocol-service/settings.gradle cce-protocol-service/

WORKDIR /workspace/cce-protocol-service
RUN chmod +x gradlew ../cce-common-util/gradlew \
    && ./gradlew dependencies --no-daemon 2>/dev/null || true

COPY cce-protocol-service/src/ src/

# Spring Boot's java plugin emits both the executable jar and a `-plain` jar, so a `*.jar` glob
# matches two files and a COPY into a single destination would fail. Resolve it here instead.
RUN ./gradlew build -x test --no-daemon \
    && find build/libs -name '*.jar' ! -name '*-plain.jar' -exec cp {} /workspace/app.jar \;

# Spring Boot's extracted layout (app.jar + lib/), which Class Data Sharing needs. See the runtime stage.
RUN java -Djarmode=tools -jar /workspace/app.jar extract --destination /workspace/application

# ==============================================================================
# Stage 2: Runtime
# ==============================================================================
FROM eclipse-temurin:21-jre-alpine

# wget: container healthcheck; bash: Portainer/shell exec (Alpine default is /bin/sh only)
RUN apk add --no-cache wget bash \
    && command -v wget >/dev/null

# Create non-root user
RUN addgroup -g 1001 cce && adduser -u 1001 -G cce -s /bin/sh -D cce

# Start fast on a small CPU limit (2026-12-01). At a 500m limit the service needed about 37 CPU
# seconds and 73 s to start, so on a busy node it outlasted its probes. Two changes, measured at 0.5 CPU:
#   - Class Data Sharing (CDS): a training run at build time records the loaded classes in
#     application.jsa; every start maps them in instead of loading them again. 37 s CPU -> 25 s.
#   - C1-only JIT (-XX:TieredStopAtLevel=1): skips the C2 compiler, which spent half the start-up CPU.
#     Together: 12 s CPU and 24 s to start. Nothing calls this service on a hot path (it is the
#     protocol admin API), so C2's peak speed is not needed. JAVA_OPTS comes last in the command and
#     can turn it back on: JAVA_OPTS="-XX:TieredStopAtLevel=4".
# The training run happens here, in the runtime image, because an archive is only used by the exact
# JVM that wrote it. It has no database, so it skips Flyway and Hibernate's JDBC metadata lookup; the
# classes it records are the same. The files are copied already owned by cce, so no chown layer
# doubles the image.
COPY --from=builder --chown=cce:cce /workspace/application /app/application

USER cce

WORKDIR /app/application

RUN java -XX:ArchiveClassesAtExit=application.jsa -Dspring.context.exit=onRefresh \
        -Dspring.flyway.enabled=false \
        -Dspring.jpa.properties.hibernate.boot.allow_jdbc_metadata_access=false \
        -Dspring.jpa.database-platform=org.hibernate.dialect.PostgreSQLDialect \
        -jar app.jar > /dev/null 2>&1 \
    && test -s application.jsa

# The application's own default is 8090; pin it to the port this image EXPOSEs and
# health-checks so the two cannot drift. Override both together if you need a different port.
ENV SERVER_PORT=8080

EXPOSE 8080

HEALTHCHECK --interval=30s --timeout=5s --start-period=30s --retries=3 \
    CMD ["/usr/bin/wget", "--no-verbose", "--tries=1", "--spider", "http://127.0.0.1:8080/actuator/health"]

ENTRYPOINT ["sh", "-c", "java -XX:SharedArchiveFile=application.jsa -XX:TieredStopAtLevel=1 $JAVA_OPTS -jar app.jar"]
