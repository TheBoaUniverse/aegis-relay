# Aegis online relay for Render (free web service, Docker runtime)
FROM eclipse-temurin:21-jdk AS build
WORKDIR /src
COPY RelayServer.java .
RUN javac -d /out RelayServer.java

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /out /app
ENV JAVA_TOOL_OPTIONS="-Xmx256m"
CMD ["java", "-cp", "/app", "RelayServer"]
