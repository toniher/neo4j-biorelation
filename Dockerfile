# Stage 1: build the shaded unmanaged extension jar from the local checkout
FROM maven:3.9-eclipse-temurin-21 AS builder

WORKDIR /build
COPY pom.xml .
COPY src ./src
RUN mvn -B clean package -DskipTests

# Stage 2: official Neo4j 5.26.34 Community runtime + Python 3 stdlib for populate.py
FROM neo4j:5.26.34-community

RUN apt-get update \
    && apt-get install -y --no-install-recommends python3 ca-certificates curl \
    && rm -rf /var/lib/apt/lists/*

COPY --from=builder /build/target/neo4j-biorelation-*.jar /var/lib/neo4j/plugins/
COPY populate/populate.py populate/indexes.cypher /opt/biorelation/populate/
RUN chmod +x /opt/biorelation/populate/populate.py

ENV NEO4J_AUTH=none \
    NEO4J_initial_dbms_default__database=biorelation \
    NEO4J_server_unmanaged__extension__classes=cat.cau.neo4j.biorelation.rest=/biodb
