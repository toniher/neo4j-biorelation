# Singularity / Apptainer

## Build

[Singularity](Singularity) bootstraps from the Docker image `toniher/neo4j-biorelation:5.26.34` and copies [neo4j.conf](neo4j.conf) into `/var/lib/neo4j/conf/neo4j.conf`.

```bash
sudo singularity build neo4j-5.26.34.sif Singularity
```

To build from a locally built Docker image instead of Docker Hub, change `BootStrap: docker` / `From: ...` to `BootStrap: docker-daemon` and your local image tag.

## Offline data population

Run the bulk import while Neo4j is stopped:

```bash
mkdir -p scratch db logs run
singularity exec -e \
    -B "$(pwd)/scratch:/scratch" \
    -B "$(pwd)/db:/data" \
    neo4j-5.26.34.sif \
    python3 /opt/biorelation/populate/populate.py all --scratch /scratch --profile full
```

For a quick smoke test, pass `--profile human --skip-intact` instead of `--profile full`.

## Start Neo4j and create indexes

Before starting on a production host, uncomment and tune `server.memory.heap.*` and `server.memory.pagecache.size` in [neo4j.conf](neo4j.conf). The default database is `biorelation` (`initial.dbms.default_database=biorelation` in [neo4j.conf](neo4j.conf)); if you change it, pass the same name to `populate.py --database`.

```bash
singularity instance start \
    -B "$(pwd)/scratch:/scratch" \
    -B "$(pwd)/neo4j.conf:/var/lib/neo4j/conf/neo4j.conf" \
    -B "$(pwd)/db:/data" \
    -B "$(pwd)/logs:/logs" \
    -B "$(pwd)/run:/run" \
    neo4j-5.26.34.sif neo4j

nohup singularity run instance://neo4j &> log &

# Once Neo4j is listening on Bolt (7687), apply schema constraints and indexes once:
singularity exec instance://neo4j /var/lib/neo4j/bin/cypher-shell -f /opt/biorelation/populate/indexes.cypher
```
