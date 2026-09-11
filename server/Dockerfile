# Build from the repository root, for example:
#   docker build -f server/Dockerfile .
# The root Dockerfile is the canonical image definition; this file is kept as
# a compatibility entry point for existing commands that reference it.
FROM maven:3.9-eclipse-temurin-21 AS build

WORKDIR /build
COPY pom.xml .
COPY .mvn .mvn
COPY core/pom.xml core/pom.xml
COPY server/pom.xml server/pom.xml
COPY client/pom.xml client/pom.xml
COPY admin/pom.xml admin/pom.xml
COPY core/src core/src
COPY server/src server/src
COPY client/src client/src
COPY admin/src admin/src
RUN mvn -pl server -am package -DskipTests

FROM eclipse-temurin:21-jre
WORKDIR /app
RUN mkdir -p /data
COPY --from=build /build/server/target/server-1.0-jar-with-dependencies.jar /app/server.jar
COPY docker/single/server.properties /app/config/server.properties
VOLUME ["/data"]
EXPOSE 6666 6665
ENTRYPOINT ["java", "-jar", "/app/server.jar"]
CMD ["-c", "/app/config/server.properties"]
