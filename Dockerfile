FROM eclipse-temurin:21-jre-noble
WORKDIR /app
RUN groupadd -r ggp && useradd -r -g ggp ggp
COPY ggp-tiltyard-2.0.0.jar /app/app.jar
COPY ui/dist /app/static
USER ggp
ENV PORT=8080
ENV GGP_STATIC_DIR=/app/static
EXPOSE 8080
ENTRYPOINT ["java", "-Djava.awt.headless=true", "-XX:+UseContainerSupport", "-XX:MaxRAMPercentage=50.0", "-XX:ReservedCodeCacheSize=32m", "-jar", "/app/app.jar"]
