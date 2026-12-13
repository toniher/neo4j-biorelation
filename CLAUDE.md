# CLAUDE.md

Guidance for coding agents working in this repository.

## Overview

Neo4j unmanaged extension (server plugin) serving biological graph queries over HTTP. The graph holds NCBI Taxonomy, Gene Ontology (GO), Molecular Interaction CV (MI), and UniProt proteins with GO annotations, splice isoforms, IntAct interactions, and optional XREFs. The extension answers shortest distance/path, lowest common ancestor (LCA), leaf node, and protein annotation queries.

This branch (`neo4j5`) targets Neo4j 5.x (built and tested against `5.26.34` LTS) and Java 17+ (`neo4j.version` in `pom.xml`). The `master` branch is the legacy Neo4j 3.5.x build.

Neo4j 5 API constraints in this codebase:
- Use `Label.label()` and `RelationshipType.withName()` (3.5 `DynamicLabel` / `DynamicRelationshipType` were removed).
- All reads and writes go through `Transaction`: `tx.findNode()`, `tx.execute(query, params)`, and `tx.commit()`.
- `Node` instances are transaction-scoped. Each endpoint opens one `try (Transaction tx = db.beginTx())` covering lookup, traversal, and JSON serialization, then calls `tx.commit()`.
- Path finding requires an `EvaluationContext`: `GraphAlgoFactory.shortestPath(new BasicEvaluationContext(tx, db), expander, depth)`.
- Identify nodes with `Node.getElementId()` (`String`), not deprecated `getId()` / `getNodeById(long)`.
- JAX-RS imports stay under `javax.ws.rs` because Neo4j 5.26 ships `jakarta.ws.rs:jakarta.ws.rs-api:2.1.x`.
- Obtain the database via `@Context DatabaseManagementService dbms` and `@Context Config config` -> `BioRelation.resolveDatabaseName(config, dbParam)` (defaults to `"biorelation"`; overridden by `?db=`, `-Dbiorelation.database`, `BIORELATION_DATABASE`, `NEO4J_DATABASE`, or explicit `initial.dbms.default_database`).

## Build and test

```bash
mvn clean test package     # runs neo4j-harness integration tests + builds shaded jar
python3 -m unittest discover -s populate -p 'test_*.py' -v
```

- `maven-shade-plugin` relocates `com.eclipsesource.json` to `cat.cau.neo4j.biorelation.shaded.json` inside `target/neo4j-biorelation-<version>.jar`. `org.neo4j:neo4j` and `jakarta.ws.rs-api` are `provided` and excluded.
- `maven-surefire-plugin` passes `--add-opens` (`java.nio`, `java.io`, `sun.nio.ch`) required by embedded `neo4j-harness` on Java 17/21+.
- `src/test/java/cat/cau/neo4j/biorelation/rest/BioRelationExtensionTest.java` mounts `/biodb` on an in-process Neo4j 5.26.34 server and tests every REST route over HTTP.

Server deployment: copy the shaded jar to Neo4j `plugins/` and add to `conf/neo4j.conf`:

```properties
initial.dbms.default_database=biorelation
server.unmanaged_extension_classes=cat.cau.neo4j.biorelation.rest=/biodb
```

All endpoints mount under `/biodb` (for example `http://localhost:7474/biodb/distance/tax/9606/10114`). Neither the extension nor the population pipeline requires APOC.

## Extension architecture (`src/main/java/cat/cau/neo4j/biorelation/rest/`)

Three classes with distinct responsibilities:

- `BioRelation.java`: JAX-RS resource owning transaction lifecycle, input validation (JSON `400`/`404` on invalid types, malformed taxids, mixed GO namespaces, or missing nodes), and HTTP responses:
  - `/helloworld`: liveness text (`Hello World!`).
  - `/distance/{type}/{acc1}/{acc2}` (+ optional `/direction`): shortest hop count (max depth 100); `/direction` restricts traversal to `Direction.OUTGOING` (child to parent); accepts `acc2 == "root"`.
  - `/path/go/{acc1}/{acc2}` and `/path/tax/{acc1}/{acc2}`: shortest path node arrays; both accept `acc2 == "root"` (`"1"` for tax, `getBaseGO(node1)` per `term_type` for GO).
  - `/common/go/{list}` and `/common/tax/{list}`: LCA over `-`-separated IDs via `BioRelationFunction.findLCA`. GO inputs must share `term_type`.
  - `/leafnodes/go/{acc}` and `/leafnodes/go/{acc}/distance`: GO leaf descendants (`WHERE NOT ((:GO)-[:is_a|part_of]->(m))`), optionally with hop distance.
  - `/rels/{type}/{list}` (+ optional `/{method}`): traverses `(MOL {id})-[has_go|has_taxon]->(GO|TAXID)` for `-`-separated UniProt IDs; returns `JsonObject` grouped by `term_type` for `go` and `JsonArray` for `tax`. Methods: `all` (default), `nonred`, `ancestor` (LCA per GO `term_type` or single taxon LCA), and majority-vote fallback (`min = max(1, (N+1)/2)`).
- `BioRelationFunction.java`: graph algorithms (`shortestDistance`, `shortestPathNodes`, `findLCA`, `getAllLeafNodes`, `getLinkedNodes`, `getRootGO`, `getBaseGO`, `calcDistanceNodes`). GO paths follow `is_a` and `part_of`; taxonomy follows `has_parent`. All Cypher queries use parameterized maps (`$val`) and allowlisted labels and relationships.
- `BioRelationHelper.java`: stateless JSON serialization (`nodeToJson`, `arrayListNodes2JSON`, `arrayListNodes2JSONkeyRoot`, `arrayListNodes2JSONextraInt`, dispatching on native Java `Number`, `Boolean`, and array types) and `elementId`-based set operations (`nonRedundantArrayNodeList`, `minArrayNodeList`, `ancestorArrayNodeList`, `allElementsTheSame`).

## Data population architecture (`populate/`)

Zero-`pip`-dependency Python 3 CLI (`populate/populate.py`), declarative Neo4j 5 DDL (`populate/indexes.cypher`), and unit tests (`populate/test_populate.py`).

- Stages: `download`, `prepare`, `import`, `index`, `xref-online`, and `all` (`download` -> `prepare` -> `import`, run offline while Neo4j is stopped).
- Profiles (`--profile`): `full` (UniProtKB `goa_uniprot_all`), `gcrp` (reference proteomes), `human` (`goa_human`, ~10 MB; pair with `--skip-intact` for fast smoke tests).
- Streaming: reads `go-basic.obo`, `mi.obo`, `taxdump.tar.gz`, `goa_*.gpi.gz`, `goa_*.gpa.gz`, `uniprot_sprot_varsplic.fasta.gz`, `intact.zip` (`intact.txt` via `zipfile`), and optional `idmapping*.dat.gz` directly into TAB-delimited Neo4j 5 typed-ID-space TSVs (`--array-delimiter=$`, `--skip-duplicate-nodes=true`, `--skip-bad-relationships=true`, `--overwrite-destination=true`). Writes provenance metadata to `<scratch>/manifest.json`.
- Indexes: apply once against a running server with `cypher-shell -f populate/indexes.cypher`.
- Optional XREFs: bulk-load via `--include-xrefs` (with optional `--xref-sources GeneID,Ensembl,PDB`), or load incrementally onto a live server via `populate.py xref-online --tsv-uri file:///...` using native Neo4j 5 `LOAD CSV ... CALL { ... } IN TRANSACTIONS`.

### Graph schema

- Node labels:
  - `GO`: `acc` (`:ID(GO)`, `"GO:xxxxxxx"`), `id` (aliased to `acc`), `term_type`, `name`, `definition`
  - `MI`: `id` (`:ID(MI)`, `"MI:xxxx"`), `name`, `definition`
  - `TAXID`: `taxid` (`int`, `:ID(TAXID)`), `rank`, `scientific_name`, `name` (`string[]`)
  - `MOL`: `id` (`:ID(MOL)`, UniProt accession or `ACC-n`), `name`, `type`
  - `XREF` (optional): `id`, `source` (`:ID(XREF)` = `<source>:<id>`)
- Relationships:
  - GO hierarchy: `is_a`, `part_of`, `regulates`, `positively_regulates`, `negatively_regulates` (`GO` -> `GO`, child to parent)
  - MI hierarchy: `is_a`, `part_of`, and other OBO relation types (`MI` -> `MI`)
  - `has_parent` (`TAXID` -> `TAXID`, root `1 -> 1` self-loop skipped)
  - `has_taxon` (`MOL` -> `TAXID`)
  - `has_go` (`MOL` -> `GO`; props `qualifier`, `ref`, `evidence`)
  - `isoform_of` (`MOL` -> `MOL`)
  - `interacts_with` (`MOL` -> `MOL`, from IntAct; props `method`, `intype`, `confidence`, `update` (`date`), `source`)
  - `has_xref` (optional, `MOL` -> `XREF`)

The Java extension depends on this exact schema. Changing labels, relationship types (`is_a`, `part_of`, `has_parent`, `has_go`, `has_taxon`), or property names (`acc`, `taxid`, `term_type`, `scientific_name`, `rank`, `id`) in `populate.py` will break the HTTP endpoints, and vice versa.

## Deployment images

- `Dockerfile` and `docker-compose.yml` (repo root): multi-stage build (`maven:3.9-eclipse-temurin-21` -> `neo4j:5.26.34-community`) compiling the local checkout into `/var/lib/neo4j/plugins/` and installing `python3` plus `/opt/biorelation/populate/`. `docker-compose.yml` defines a one-shot `populate` profile service (offline import) and the `neo4j` runtime service with a `/biodb/helloworld` healthcheck.
- `singularity/`: `Singularity` bootstraps from `toniher/neo4j-biorelation:5.26.34` with Neo4j 5 `neo4j.conf`; `singularity/README.md` covers offline `populate.py` execution via `singularity exec`, starting the instance, and applying `indexes.cypher`.
