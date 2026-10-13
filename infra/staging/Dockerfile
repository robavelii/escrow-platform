# Runtime image only: the boot jar is built off the server (locally or in CI) and shipped by deploy.sh.
FROM eclipse-temurin:21.0.12_8-jre-noble

WORKDIR /app
COPY app.jar app.jar
USER 10001:10001
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
