# syntax=docker/dockerfile:1.7
# One build for the three applications; compose.yaml picks one with `target`.

FROM eclipse-temurin:21-jdk AS build
WORKDIR /src
COPY gradlew settings.gradle.kts build.gradle.kts ./
COPY gradle ./gradle
# a checkout on Windows may have given the script CRLF line endings
RUN sed -i 's/\r$//' gradlew gradle/wrapper/gradle-wrapper.properties && chmod +x gradlew
# Gradle itself is fetched with curl. The wrapper uses Java, which here tried only one of the download host's
# addresses and failed when that one was unreachable; curl moves on to the next. The wrapper then reads the
# local file, and still checks it against the checksum pinned in gradle-wrapper.properties.
RUN url=$(sed -n 's/^distributionUrl=//p' gradle/wrapper/gradle-wrapper.properties | sed 's/\\:/:/g') \
    && curl -fsSL --connect-timeout 30 --retry 3 -o /tmp/gradle.zip "$url" \
    && sed -i 's|^distributionUrl=.*|distributionUrl=file\\:///tmp/gradle.zip|' gradle/wrapper/gradle-wrapper.properties
COPY rules-core ./rules-core
COPY gateway ./gateway
COPY mock-service ./mock-service
COPY policy-service ./policy-service
# jars only: tests need Docker themselves, and run outside the image
RUN --mount=type=cache,target=/root/.gradle ./gradlew --no-daemon --console=plain bootJar

FROM eclipse-temurin:21-jre-alpine AS runtime
RUN addgroup -S app && adduser -S app -G app && mkdir -p /app/config /app/data && chown -R app:app /app
WORKDIR /app
USER app
ENTRYPOINT ["java", "-jar", "/app/app.jar"]

FROM runtime AS gateway
COPY --from=build /src/gateway/build/libs/gateway-0.1.0-SNAPSHOT.jar /app/app.jar

FROM runtime AS policy-service
COPY --from=build /src/policy-service/build/libs/policy-service-0.1.0-SNAPSHOT.jar /app/app.jar

FROM runtime AS mock-service
COPY --from=build /src/mock-service/build/libs/mock-service-0.1.0-SNAPSHOT.jar /app/app.jar
