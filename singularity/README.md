# Singularity / Apptainer

## Build

```bash
sudo singularity build neo4j-5.26.34.sif Singularity
```

## Offline data population (while Neo4j is stopped)

```bash
mkdir -p scratch db logs run
singularity exec -e \
    -B "$(pwd)/scratch:/scratch" \
    -B "$(pwd)/db:/data" \
    neo4j-5.26.34.sif \
    python3 /opt/biorelation/populate/populate.py all --scratch /scratch --profile full
```

## Start Neo4j instance and create indexes

```bash
singularity instance start \
    -B "$(pwd)/scratch:/scratch" \
    -B "$(pwd)/neo4j.conf:/var/lib/neo4j/conf/neo4j.conf" \
    -B "$(pwd)/db:/data" \
    -B "$(pwd)/logs:/logs" \
    -B "$(pwd)/run:/run" \
    neo4j-5.26.34.sif neo4j

nohup singularity run instance://neo4j &> log &

# Once Neo4j is listening on Bolt (7687), apply schema indexes once:
singularity exec instance://neo4j /var/lib/neo4j/bin/cypher-shell -f /opt/biorelation/populate/indexes.cypher
```
