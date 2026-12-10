FROM eclipse-temurin:21-jdk-jammy@sha256:d8f38a1b0dd10ea48bfdd161614157d29ef6154ca86371446dcd54cadcda8faf AS build
WORKDIR /workspace
COPY .mvn .mvn
COPY mvnw pom.xml ./
RUN sh mvnw -B -ntp dependency:go-offline
COPY src src
RUN sh mvnw -B -ntp -Dmaven.test.skip=true package

FROM eclipse-temurin:21-jre-jammy@sha256:a1f290685211bdddc1bae17d9de360807e6e2c21db84111d9420416786905e9c
RUN apt-get update \
    && apt-get install -y --no-install-recommends --only-upgrade libc6 libc-bin locales \
    && dpkg --compare-versions "$(dpkg-query -W -f='${Version}' libc6)" ge 2.35-0ubuntu3.19 \
    && rm -rf /var/lib/apt/lists/*
RUN groupadd --gid 10001 nexusdb && useradd --uid 10001 --gid 10001 --no-create-home nexusdb \
    && install -d -o nexusdb -g nexusdb /var/lib/nexusdb
WORKDIR /app
COPY --from=build /workspace/target/nexusdb-0.7.0-SNAPSHOT.jar nexusdb.jar
ENV NEXUS_STORAGE_ROOT=/var/lib/nexusdb
USER 10001:10001
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "nexusdb.jar", "server"]
