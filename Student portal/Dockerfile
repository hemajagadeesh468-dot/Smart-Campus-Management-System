FROM maven:3.9.9-eclipse-temurin-17 AS build

WORKDIR /build/backend

COPY backend/pom.xml .
COPY backend/src ./src

RUN mvn -B -DskipTests package

FROM eclipse-temurin:17-jre

WORKDIR /app/backend

COPY --from=build /build/backend/target/campusiq-backend-1.0.0-jar-with-dependencies.jar app.jar

COPY frontend /app/frontend

ENV PORT=8080

EXPOSE 8080

CMD ["java", "-jar", "app.jar"]
