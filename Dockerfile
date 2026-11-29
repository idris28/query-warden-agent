# QueryWarden demo image: builds the app with Maven, then runs it on a small Java runtime.
# Used by `docker compose --profile app up --build` (see README: "Run it with Docker only").
FROM maven:3.9-eclipse-temurin-21-alpine AS build
WORKDIR /src
COPY pom.xml .
RUN mvn -q -B dependency:go-offline
COPY src ./src
RUN mvn -q -B -DskipTests package

FROM eclipse-temurin:21-jre-alpine
RUN addgroup -S qw && adduser -S qw -G qw
WORKDIR /app
COPY --from=build /src/target/querywarden.jar ./querywarden.jar
COPY policy.yaml ./policy.yaml
RUN mkdir -p /app/.querywarden && chown -R qw:qw /app
USER qw
# lets the page listen on the container's addresses; compose publishes it on 127.0.0.1 only
ENV QW_CONTAINER=1
EXPOSE 8080
# demo only: `setup` creates the sample data (and refuses any database that isn't a demo database)
ENTRYPOINT ["sh", "-c", "java -jar querywarden.jar setup && exec java -jar querywarden.jar serve --port 8080"]
