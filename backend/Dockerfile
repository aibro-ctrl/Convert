# syntax=docker/dockerfile:1
# Build context: repository root. Build with: docker build -f backend/Dockerfile -t convert-backend .
FROM gradle:8.14.3-jdk21 AS build
WORKDIR /workspace/backend
COPY backend/ ./
COPY supabase/migrations /workspace/supabase/migrations
RUN gradle -c settings.standalone.gradle.kts installDist --no-daemon --console=plain

FROM eclipse-temurin:21-jre-jammy
RUN apt-get update && apt-get install -y --no-install-recommends curl ca-certificates && rm -rf /var/lib/apt/lists/* \
    && useradd --system --uid 10001 --create-home convert \
    && mkdir -p /app/var/mesh /var/lib/convert/uploads && chown -R convert:convert /app /var/lib/convert
WORKDIR /app
COPY --from=build /workspace/backend/build/install/backend/ /app/
USER convert
ENV PORT=8080 LOCAL_STORAGE_DIR=/var/lib/convert/uploads STORAGE_MODE=supabase
EXPOSE 8080
HEALTHCHECK --interval=15s --timeout=5s --start-period=40s --retries=10 CMD curl -fsS http://127.0.0.1:8080/health || exit 1
ENTRYPOINT ["/app/bin/backend"]
