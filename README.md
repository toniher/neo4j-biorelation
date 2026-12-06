# Biorelation Neo4j unmanaged extension

[![DOI](https://zenodo.org/badge/27435268.svg)](https://zenodo.org/badge/latestdoi/27435268)

Neo4j 5.x unmanaged extension exposing biological graph queries (NCBI Taxonomy, Gene Ontology, UniProt/GOA annotations, IntAct interactions) over HTTP.

## Requirements

* Java 17 or 21
* Maven >= 3.6
* Neo4j 5.x (built and tested against **5.26.34 LTS**)

> For the legacy Neo4j 3.5.x build, see the `master` branch.

## Build & Test

```bash
mvn clean test package
```

- `mvn test` runs embedded Neo4j `5.26.34` integration tests (`neo4j-harness`) against all `/biodb/*` endpoints.
- `mvn package` builds the self-contained shaded jar `target/neo4j-biorelation-0.3.0.jar` (bundling and relocating `minimal-json`).

## Install on an existing Neo4j 5 server

1. Copy `target/neo4j-biorelation-0.3.0.jar` to Neo4j's `plugins/` directory.
2. Add to `conf/neo4j.conf`:
   ```
   server.unmanaged_extension_classes=cat.cau.neo4j.biorelation.rest=/biodb
   ```
3. Start Neo4j and query over HTTP:
   * `curl http://localhost:7474/biodb/helloworld`
   * `curl http://localhost:7474/biodb/distance/tax/9606/10114` (append `/direction` for directed child→parent hops; supports `root` as second ID)
   * `curl http://localhost:7474/biodb/path/tax/9606/10114` (or `/root`)
   * `curl http://localhost:7474/biodb/common/tax/9606-10114` (LCA over `-`-separated IDs)
   * `curl http://localhost:7474/biodb/distance/go/GO:0004180/GO:0004866` (supports `/direction` and `root`)
   * `curl http://localhost:7474/biodb/path/go/GO:0004180/GO:0004866` (or `/root`)
   * `curl http://localhost:7474/biodb/common/go/GO:0004180-GO:0004866`
   * `curl http://localhost:7474/biodb/leafnodes/go/GO:0003674` (append `/distance` to include hop distance)
   * `curl http://localhost:7474/biodb/rels/go/Q96IY4` (supports `-`-separated lists and `/all`, `/nonred`, `/ancestor`, or majority-vote method suffix)
   * `curl http://localhost:7474/biodb/rels/tax/Q96IY4`

## Docker Compose & Data Population

The root `Dockerfile` builds the extension from local source onto `neo4j:5.26.34-community` and bundles `populate/populate.py` and `populate/indexes.cypher`:

```bash
docker compose build
DATASET_PROFILE=human docker compose --profile populate run --rm populate --skip-intact
docker compose up -d neo4j
docker compose exec neo4j cypher-shell -f /opt/biorelation/populate/indexes.cypher
```

See [populate/README.md](populate/README.md) for dataset profiles (`full`, `gcrp`, `human`), optional XREF loading, and schema details, and [singularity/README.md](singularity/README.md) for Singularity/Apptainer deployments.
