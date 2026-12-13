# Biorelation Neo4j unmanaged extension

[![DOI](https://zenodo.org/badge/27435268.svg)](https://zenodo.org/badge/latestdoi/27435268)

Neo4j 5.x unmanaged extension serving HTTP queries over a biological graph of NCBI Taxonomy, Gene Ontology (GO), Molecular Interaction CV (MI), UniProt/GOA annotations, and IntAct interactions.

This branch (`neo4j5`) targets Neo4j 5.x, built and tested against **5.26.34 LTS**. For the legacy Neo4j 3.5.x build, see the `master` branch.

## Requirements

- Java 17 or 21
- Maven 3.6+
- Neo4j 5.x (5.26.34 LTS)

APOC is not required.

## Build and test

```bash
mvn clean test package
```

`mvn test` starts an embedded Neo4j 5.26.34 instance (`neo4j-harness`) and tests every `/biodb` route over HTTP. `mvn package` writes the shaded jar to `target/neo4j-biorelation-0.3.0.jar` with `minimal-json` relocated inside it.

Run the Python data-pipeline unit tests with:

```bash
python3 -m unittest discover -s populate -p 'test_*.py' -v
```

## Install on an existing Neo4j 5 server

1. Copy `target/neo4j-biorelation-0.3.0.jar` into Neo4j's `plugins/` directory.
2. Register the extension in `conf/neo4j.conf` (and set `initial.dbms.default_database` to match the populated database, default `biorelation`):
   ```properties
   initial.dbms.default_database=biorelation
   server.unmanaged_extension_classes=cat.cau.neo4j.biorelation.rest=/biodb
   ```
3. Start Neo4j and verify:
   ```bash
   curl http://localhost:7474/biodb/helloworld
   ```

## HTTP API (`/biodb`)

All endpoints return JSON (`application/json`) except `/helloworld` (`text/plain`). Invalid types, malformed taxonomy IDs, or mixed GO namespaces return HTTP `400` with `{"error": "..."}`. Missing databases, nodes, or ancestors return HTTP `404`.

By default the extension queries the `biorelation` database. Override it per request with `?db=<name>`, or at server startup via JVM property `-Dbiorelation.database=<name>`, environment variable `BIORELATION_DATABASE` / `NEO4J_DATABASE`, or `initial.dbms.default_database` in `neo4j.conf` (checked in that precedence order).

| Endpoint | Description | Example |
|---|---|---|
| `GET /biodb/helloworld` | Liveness check (`Hello World!`). | `/biodb/helloworld` |
| `GET /biodb/distance/{type}/{id1}/{id2}[/direction]` | Shortest hop count between two `go` or `tax` nodes (max depth 100). Append `/direction` for directed child-to-parent hops. `id2` may be `root`. | `/biodb/distance/tax/9606/10114` |
| `GET /biodb/path/tax/{id1}/{id2}` | Shortest path between two `TAXID` nodes (`id2` may be `root`, meaning taxid `1`). | `/biodb/path/tax/9606/root` |
| `GET /biodb/path/go/{acc1}/{acc2}` | Shortest path between two `GO` nodes (`acc2` may be `root` for `acc1`'s namespace root). | `/biodb/path/go/GO:0004180/GO:0004866` |
| `GET /biodb/common/tax/{list}` | Lowest common ancestor (LCA) of `-`-separated taxonomy IDs. | `/biodb/common/tax/9606-10114` |
| `GET /biodb/common/go/{list}` | LCA of `-`-separated GO accessions sharing the same `term_type`. | `/biodb/common/go/GO:0004180-GO:0004866` |
| `GET /biodb/leafnodes/go/{acc}` | Descendant GO leaf nodes under `acc` (nodes with no incoming `is_a` or `part_of` edge). | `/biodb/leafnodes/go/GO:0003674` |
| `GET /biodb/leafnodes/go/{acc}/distance` | Same as above, adding `distance` (hop count to `acc`) to each node object. | `/biodb/leafnodes/go/GO:0003674/distance` |
| `GET /biodb/rels/{type}/{list}[/{method}]` | Annotations linked to `-`-separated UniProt accessions (`MOL.id`), where `type` is `go` or `tax`. | `/biodb/rels/go/Q96IY4/nonred` |

`/rels/{type}/{list}` returns an object grouped by GO `term_type` (`biological_process`, `molecular_function`, `cellular_component`) for `go`, or a JSON array for `tax`. Supported `method` values:

- `all` (default): all linked nodes across the input list, including duplicates.
- `nonred`: deduplicated nodes (by Neo4j `elementId`).
- `ancestor`: lowest common ancestor per GO `term_type`, or a single taxonomy LCA.
- Any other value (e.g. `majority`): majority-vote filter keeping nodes present in at least `max(1, (N + 1) / 2)` inputs.

## Docker Compose and data population

The root [Dockerfile](Dockerfile) compiles the extension from the local checkout onto `neo4j:5.26.34-community` and bundles `populate/populate.py` and `populate/indexes.cypher`.

Run a fast human-only load locally (under 2 minutes with `--skip-intact`):

```bash
docker compose build
DATASET_PROFILE=human docker compose --profile populate run --rm populate all --skip-intact
docker compose up -d neo4j
docker compose exec neo4j cypher-shell -f /opt/biorelation/populate/indexes.cypher
```

For the full UniProtKB + IntAct database, run `DATASET_PROFILE=full docker compose --profile populate run --rm populate all` while the `neo4j` service is stopped.

Database name, memory, and auth settings can be overridden via environment variables (`NEO4J_DATABASE`, `NEO4J_AUTH`, `NEO4J_HEAP_INITIAL`, `NEO4J_HEAP_MAX`, `NEO4J_PAGECACHE`; defaults in [docker-compose.yml](docker-compose.yml)).

## Further documentation

- [populate/README.md](populate/README.md): dataset profiles (`full`, `gcrp`, `human`), CLI stages, optional XREF loading, and graph schema.
- [singularity/README.md](singularity/README.md): Singularity / Apptainer build and runtime commands.
- [todo.md](todo.md): pending verification tasks and follow-up items.
