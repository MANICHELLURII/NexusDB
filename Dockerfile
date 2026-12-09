FROM eclipse-temurin:21-jdk-jammy AS build
WORKDIR /workspace
COPY .mvn .mvn
COPY mvnw pom.xml ./
RUN sh mvnw -B -ntp dependency:go-offline
COPY src src
RUN sh mvnw -B -ntp -Dmaven.test.skip=true package

FROM eclipse-temurin:21-jre-jammy
RUN groupadd --gid 10001 nexusdb && useradd --uid 10001 --gid 10001 --no-create-home nexusdb \
    && install -d -o nexusdb -g nexusdb /var/lib/nexusdb
WORKDIR /app
COPY --from=build /workspace/target/nexusdb-0.3.0-SNAPSHOT.jar nexusdb.jar
ENV NEXUS_STORAGE_ROOT=/var/lib/nexusdb
USER 10001:10001
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "nexusdb.jar", "server"]
