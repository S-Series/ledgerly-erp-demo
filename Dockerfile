# One image, one service: Spring Boot serves the API and the built Vue application.
# Build from the repository root:  docker build -t ledgerly .

# 1. Frontend: type-check and build the Vue application.
FROM node:24-alpine AS frontend
WORKDIR /app/frontend
COPY frontend/package.json frontend/package-lock.json ./
RUN npm ci
COPY frontend/ ./
RUN npm run build

# 2. Backend: package the jar with the frontend build inside it as static resources.
#    Tests are not run here: they need a database, and CI runs them before this image is built.
FROM eclipse-temurin:21-jdk AS backend
WORKDIR /app/backend
COPY backend/.mvn .mvn
COPY backend/mvnw backend/pom.xml ./
COPY backend/src src
COPY --from=frontend /app/frontend/dist src/main/resources/static
RUN chmod +x mvnw && ./mvnw -B -q -DskipTests package

# 3. Runtime: a JRE, the jar, and a user that owns nothing.
FROM eclipse-temurin:21-jre
RUN useradd --system --uid 10001 --no-create-home --shell /usr/sbin/nologin ledgerly
WORKDIR /app
COPY --from=backend /app/backend/target/ledgerly-0.1.0.jar /app/app.jar
USER 10001
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75 -Duser.timezone=Asia/Seoul"
# The server listens on $PORT (8080 when the platform does not set one).
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/app.jar"]