FROM node:22-alpine AS frontend
WORKDIR /build/frontend
COPY frontend/package*.json ./
RUN npm ci --no-audit --no-fund
COPY frontend/ ./
RUN npm run build

FROM maven:3.9-eclipse-temurin-21 AS backend
WORKDIR /build
COPY backend/pom.xml backend/pom.xml
COPY backend/platform-common backend/platform-common
COPY backend/platform-web/pom.xml backend/platform-web/pom.xml
COPY backend/platform-scheduler/pom.xml backend/platform-scheduler/pom.xml

FROM backend AS scheduler-build
COPY backend/platform-scheduler/src backend/platform-scheduler/src
RUN mvn -B -f backend/pom.xml -pl platform-scheduler -am package -DskipTests

FROM backend AS web-build
COPY backend/platform-web/src backend/platform-web/src
COPY --from=frontend /build/frontend/dist frontend/dist
RUN mvn -B -f backend/pom.xml -pl platform-web -am package -DskipTests

FROM eclipse-temurin:21-jre AS runtime
WORKDIR /app
RUN groupadd --gid 10001 platform && useradd --uid 10001 --gid platform --no-create-home platform && mkdir /app/data /app/config && chown -R platform:platform /app
USER platform
ENV SPRING_CONFIG_ADDITIONAL_LOCATION=optional:file:/app/config/
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=65", "-jar", "/app/app.jar"]

FROM runtime AS scheduler
COPY --from=scheduler-build --chown=platform:platform /build/backend/platform-scheduler/target/platform-scheduler.jar /app/app.jar

FROM runtime AS web
COPY --from=web-build --chown=platform:platform /build/backend/target/app.jar /app/app.jar
ENV SERVER_ADDRESS=0.0.0.0
EXPOSE 8080
