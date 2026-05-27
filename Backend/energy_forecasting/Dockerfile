# Use eclipse-temurin Java 21 JRE base image (Debian-based for native glibc compatibility)
FROM eclipse-temurin:21-jre

# Install OpenMP (libgomp1) required by XGBoost native library
RUN apt-get update && apt-get install -y libgomp1 && rm -rf /var/lib/apt/lists/*

WORKDIR /app

# Copy the pre-built JAR file from target directory into the container
COPY target/energy_forecasting-0.0.1-SNAPSHOT.jar app.jar

# Expose Spring Boot's default port 8080
EXPOSE 8080

# Execute the application
ENTRYPOINT ["java", "-jar", "app.jar"]
