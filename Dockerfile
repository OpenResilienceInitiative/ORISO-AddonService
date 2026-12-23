FROM eclipse-temurin:21-jdk AS build
WORKDIR /src
COPY .mvn .mvn
COPY mvnw pom.xml ./
RUN ./mvnw -q -B dependency:go-offline
COPY src src
RUN ./mvnw -q -B package -DskipTests

FROM eclipse-temurin:21-jre
# Same fixes as the other Java services: pebble (Canonical's service manager) is unused and carries
# fixable Go CVEs; glibc needs the fix for CVE-2026-136270, shadow (login.defs, passwd) for CVE-2026-150246.
RUN rm -f /usr/bin/pebble
RUN apt-get -o Acquire::Retries=0 update \
    && apt-get -o Acquire::Retries=0 install -y --no-install-recommends --only-upgrade \
       libc6 libc-bin libc-gconv-modules-extra locales login.defs passwd \
    && dpkg --compare-versions "$(dpkg-query -W -f='${Version}' libc6)" ge 2.43-2ubuntu2.8 \
    && dpkg --compare-versions "$(dpkg-query -W -f='${Version}' passwd)" ge 1:4.17.4-2ubuntu3.2 \
    && dpkg --compare-versions "$(dpkg-query -W -f='${Version}' login.defs)" ge 1:4.17.4-2ubuntu3.2 \
    && rm -rf /var/lib/apt/lists/*
RUN useradd --uid 10001 --no-create-home addonservice
COPY --from=build /src/target/AddonService.jar /app.jar
USER 10001
EXPOSE 8090
ENTRYPOINT ["java","-XX:MaxRAMPercentage=75","-jar","/app.jar"]
