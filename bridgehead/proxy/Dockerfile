FROM gradle:8.11.1-jdk21-alpine AS builder
WORKDIR /work

COPY settings.gradle build.gradle ./
COPY src ./src

RUN gradle --no-daemon test installDist

FROM eclipse-temurin:21-jre-alpine
WORKDIR /opt/proxy

COPY --from=builder /work/build/install/bridgehead-proxy /opt/proxy

ENTRYPOINT ["/opt/proxy/bin/bridgehead-proxy"]
