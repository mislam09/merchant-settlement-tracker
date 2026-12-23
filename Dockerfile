FROM eclipse-temurin:21-jdk-jammy AS build
WORKDIR /build
COPY mvnw pom.xml ./
COPY .mvn .mvn
COPY src/main src/main
RUN --mount=type=cache,target=/root/.m2 ./mvnw -q -B package -Dmaven.test.skip=true

FROM eclipse-temurin:21-jre-jammy
RUN useradd --system --uid 10001 tracker
COPY --from=build /build/target/*.jar /app/tracker.jar
USER tracker
EXPOSE 18100
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=70", "-jar", "/app/tracker.jar"]
