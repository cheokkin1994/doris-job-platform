FROM node:22-alpine AS frontend
WORKDIR /build/frontend
COPY frontend/package*.json ./
RUN npm ci --no-audit --no-fund
COPY frontend/ ./
RUN npm run build

FROM maven:3.9-eclipse-temurin-21 AS backend
WORKDIR /build
COPY backend/pom.xml backend/pom.xml
RUN mvn -B -f backend/pom.xml dependency:go-offline
COPY backend/src backend/src
COPY --from=frontend /build/frontend/dist frontend/dist
RUN mvn -B -f backend/pom.xml package -DskipTests

FROM eclipse-temurin:21-jre
WORKDIR /app
RUN groupadd --gid 10001 platform && useradd --uid 10001 --gid platform --no-create-home platform && mkdir /app/data /app/config && chown -R platform:platform /app
COPY --from=backend --chown=platform:platform /build/backend/target/app.jar /app/app.jar
USER platform
ENV SERVER_ADDRESS=0.0.0.0
ENV SPRING_CONFIG_ADDITIONAL_LOCATION=optional:file:/app/config/
EXPOSE 8080
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=65", "-jar", "/app/app.jar"]
