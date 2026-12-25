FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /app
COPY . .
# The cache mount keeps downloaded jars between attempts, so a dropped connection resumes instead of starting over.
RUN --mount=type=cache,target=/root/.m2 mvn -q -B -Daether.connector.basic.threads=2 -Daether.connector.http.retryHandler.count=5 package -DskipTests
FROM eclipse-temurin:21-jre
COPY --from=build /app/target/api-1.0.jar /api.jar
CMD ["java","-jar","/api.jar"]
