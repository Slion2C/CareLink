# syntax=docker/dockerfile:1
# CareLink 住院病历助手后端多阶段构建（构建上下文为仓库根目录）。
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /workspace
COPY backend/pom.xml ./pom.xml
COPY backend/inpatient-emr-service/pom.xml ./inpatient-emr-service/pom.xml
RUN mvn -B -pl inpatient-emr-service -am dependency:go-offline
COPY backend/inpatient-emr-service/src ./inpatient-emr-service/src
RUN mvn -B -pl inpatient-emr-service -am package -DskipTests

FROM eclipse-temurin:21-jre-alpine
RUN addgroup -S carelink && adduser -S -G carelink carelink
WORKDIR /app
COPY --from=build /workspace/inpatient-emr-service/target/inpatient-emr-service-*.jar /app/app.jar
USER carelink
EXPOSE 8082
ENV JAVA_OPTS=""
HEALTHCHECK --interval=30s --timeout=5s --start-period=60s --retries=5 \
  CMD wget -qO- http://127.0.0.1:8082/actuator/health | grep -q '"status":"UP"' || exit 1
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar"]
