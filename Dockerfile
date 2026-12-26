FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /workspace
COPY pom.xml .
COPY core/pom.xml core/
COPY core/src/main core/src/main
# 本地开发库的连接信息不进入运行镜像。
RUN --mount=type=cache,target=/root/.m2 \
    sed -i '/^spring.datasource.\(url\|username\|password\)=/d' core/src/main/resources/application.properties && \
    mvn --batch-mode --no-transfer-progress -f core/pom.xml -DskipTests package

FROM eclipse-temurin:21-jre-jammy
WORKDIR /opt/litescheduler
COPY --from=build /workspace/core/target/core.jar app.jar
USER 10001:10001
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "app.jar"]
