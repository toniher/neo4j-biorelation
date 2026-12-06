# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## What this is

A Neo4j **unmanaged extension** (server plugin) that exposes biological graph queries over HTTP. The graph holds biomedical datasets — NCBI taxonomy, Gene Ontology (GO), Molecular Interaction CV (MI), and UniProt proteins with their GO annotations, splice isoforms, IntAct interactions, and optional XREFs — and the extension answers relationship questions across them (shortest distance/path, lowest common ancestor, leaf nodes, annotation lookups).

This branch (`neo4j5`) targets **Neo4j 5.x (built and tested against `5.26.34` LTS) / Java 17+** (see `pom.xml` `neo4j.version`). The `master` branch is the legacy Neo4j 3.5.x build. Key Neo4j 5 API facts that are load-bearing here:

- `Label.label()` / `RelationshipType.withName()` (the 3.5 `DynamicLabel` / `DynamicRelationshipType` are gone).
- Reads/writes go through the `Transaction` object: `tx.findNode()`, `tx.execute(query, params)`, and `tx.commit()`.
- Entities are **transaction-scoped**: a `Node` is only valid inside the transaction that produced it. Every endpoint opens **one** `try (Transaction tx = db.beginTx())` spanning lookup → traversal → JSON serialization, then `tx.commit()`.
- Path finding needs an `EvaluationContext`: `GraphAlgoFactory.shortestPath(new BasicEvaluationContext(tx, db), expander, depth)`.
- Entity identity uses `Node.getElementId()` (`String`), avoiding deprecated-for-removal `getId()` / `getNodeById(long)`.
- JAX-RS imports are **`javax.ws.rs`** even on Neo4j 5: the server ships `jakarta.ws.rs:jakarta.ws.rs-api:2.1.x`, whose Java package is still `javax.ws.rs`.
- The DB is obtained via `@Context DatabaseManagementService dbms` → `dbms.database("neo4j")` (constant `DATABASE_NAME` in `BioRelation`).

## Build & Test

```bash
mvn clean test package     # runs neo4j-harness integration tests + builds shaded jar
python3 -m unittest discover -s populate -p 'test_*.py' -v
```

- `maven-shade-plugin` bundles and relocates `com.eclipsesource.json` → `cat.cau.neo4j.biorelation.shaded.json` into `target/neo4j-biorelation-<version>.jar`; `org.neo4j:neo4j` and `jakarta.ws.rs-api` are `provided` and not bundled.
- `maven-surefire-plugin` configures `--add-opens` (`java.nio`, `java.io`, `sun.nio.ch`) required by embedded `neo4j-harness` on Java 17/21+.
- `src/test/java/cat/cau/neo4j/biorelation/rest/BioRelationExtensionTest.java` starts an in-process Neo4j `5.26.34` server with `/biodb` mounted and exercises every REST route over HTTP.

Deploy on an existing server: copy the shaded jar to Neo4j `plugins/`, add to `conf/neo4j.conf`:

```
server.unmanaged_extension_classes=cat.cau.neo4j.biorelation.rest=/biodb
```

All endpoints are served under `/biodb` (e.g. `http://localhost:7474/biodb/distance/tax/9606/10114`). APOC is **not** required by either the extension or the data-population pipeline.

## Architecture — the extension (`src/main/java/cat/cau/neo4j/biorelation/rest/`)

Three classes, strict separation of concerns:

- **`BioRelation.java`** — JAX-RS resource. Owns transaction lifecycle, input validation (returning JSON `400`/`404` on invalid types, malformed taxids, mixed GO namespaces, or missing nodes), and HTTP responses:
  - `/helloworld` — liveness string.
  - `/distance/{type}/{acc1}/{acc2}` (+ optional `/direction`) — shortest hop count (max depth 100); `/direction` restricts traversal to `Direction.OUTGOING` (child→parent), otherwise bidirectional; supports `acc2 == "root"`.
  - `/path/go/{acc1}/{acc2}` and `/path/tax/{acc1}/{acc2}` — shortest path node arrays; both accept `acc2 == "root"` (`"1"` for tax, `getBaseGO(node1)` per `term_type` for GO).
  - `/common/go/{list}` and `/common/tax/{list}` — LCA over `-`-separated IDs via `BioRelationFunction.findLCA`. GO inputs must share `term_type`.
  - `/leafnodes/go/{acc}` and `/leafnodes/go/{acc}/distance` — GO leaf descendants (`WHERE NOT ((:GO)-[:is_a|part_of]->(m))`), optionally annotated with hop distance.
  - `/rels/{type}/{list}` (+ optional `/{method}`) — traverses `(MOL {id})-[has_go|has_taxon]->(GO|TAXID)` for `-`-separated UniProt IDs; returns `JsonObject` grouped by `term_type` for `go` vs `JsonArray` for `tax`. Methods: `all` (default), `nonred`, `ancestor` (LCA per GO `term_type` or single taxon LCA), and majority-vote fallback (`min = max(1, (N+1)/2)`).
- **`BioRelationFunction.java`** — graph algorithms (`shortestDistance`, `shortestPathNodes`, `findLCA`, `getAllLeafNodes`, `getLinkedNodes`, `getRootGO`/`getBaseGO`, `calcDistanceNodes`). GO paths follow `is_a` and `part_of`; taxonomy follows `has_parent`. All Cypher queries use parameterized maps (`$val`) and allowlisted labels/relationships.
- **`BioRelationHelper.java`** — stateless JSON serialization (`nodeToJson`, `arrayListNodes2JSON`, `arrayListNodes2JSONkeyRoot`, `arrayListNodes2JSONextraInt`, dispatching directly on native Java `Number`/`Boolean`/array types) plus `elementId`-based set operations (`nonRedundantArrayNodeList`, `minArrayNodeList`, `ancestorArrayNodeList`, `allElementsTheSame`).

## Architecture — data population (`populate/`)

Single zero-`pip`-dependency Python 3 CLI (**`populate/populate.py`**) + declarative Neo4j 5 DDL (**`populate/indexes.cypher`**) + unit tests (**`populate/test_populate.py`**).

- **Stages**: `download`, `prepare`, `import`, `index`, `xref-online`, `all` (`download` → `prepare` → `import`, run offline while Neo4j is stopped).
- **Profiles (`--profile`)**: `full` (UniProtKB `goa_uniprot_all`), `gcrp` (reference proteomes), `human` (`goa_human`, ~10 MB, fast smoke tests; pair with `--skip-intact`).
- **Streaming**: parses `go-basic.obo`, `mi.obo`, `taxdump.tar.gz`, `goa_*.gpi.gz`, `goa_*.gpa.gz`, `uniprot_sprot_varsplic.fasta.gz`, `intact.zip` (`intact.txt` streamed via `zipfile`), and optional `idmapping*.dat.gz` directly from compressed archives into TAB-delimited Neo4j 5 typed-ID-space TSVs (`--array-delimiter=$`, `--skip-duplicate-nodes=true`, `--skip-bad-relationships=true`, `--overwrite-destination=true`). Writes provenance metadata to `<scratch>/manifest.json`.
- **Indexes**: apply once against a running server with `cypher-shell -f populate/indexes.cypher`.
- **Optional XREFs**: bulk-loaded via `--include-xrefs` (with optional `--xref-sources GeneID,Ensembl,PDB`), or loaded incrementally onto a live server via `populate.py xref-online --tsv-uri file:///...` using native Neo4j 5 `LOAD CSV ... CALL { ... } IN TRANSACTIONS` (no APOC).

### Graph schema produced

- Node labels:
  - `GO` — `acc` (`:ID(GO)`, `"GO:xxxxxxx"`), `id` (aliased to `acc`), `term_type`, `name`, `definition`
  - `MI` — `id` (`:ID(MI)`, `"MI:xxxx"`), `name`, `definition`
  - `TAXID` — `taxid` (`int`, `:ID(TAXID)`), `rank`, `scientific_name`, `name` (`string[]`)
  - `MOL` — `id` (`:ID(MOL)`, UniProt accession or `ACC-n`), `name`, `type`
  - `XREF` *(optional)* — `id`, `source` (`:ID(XREF)` = `<source>:<id>`)
- Relationships:
  - GO hierarchy: `is_a`, `part_of`, `regulates`, `positively_regulates`, `negatively_regulates` (`GO`→`GO`, child→parent)
  - MI hierarchy: `is_a`, `part_of`, … (`MI`→`MI`)
  - `has_parent` (`TAXID`→`TAXID`, root `1→1` self-loop skipped)
  - `has_taxon` (`MOL`→`TAXID`)
  - `has_go` (`MOL`→`GO`; props `qualifier`, `ref`, `evidence`)
  - `isoform_of` (`MOL`→`MOL`)
  - `interacts_with` (`MOL`→`MOL`, from IntAct; props `method`, `intype`, `confidence`, `update` (`date`), `source`)
  - `has_xref` *(optional)* (`MOL`→`XREF`)

The extension's queries assume this exact schema — changing labels, relationship types (`is_a`, `part_of`, `has_parent`, `has_go`, `has_taxon`), or property names (`acc`, `taxid`, `term_type`, `scientific_name`, `rank`, `id`) in `populate.py` will break the Java endpoints and vice versa.

## Deployment images

- **`Dockerfile` + `docker-compose.yml`** (repo root) — multi-stage build (`maven:3.9-eclipse-temurin-21` → `neo4j:5.26.34-community`) compiling the local checkout into `/var/lib/neo4j/plugins/` and installing `python3` + `/opt/biorelation/populate/`. `docker-compose.yml` provides a one-shot `populate` profile service (offline import) and the `neo4j` runtime service with `/biodb/helloworld` healthcheck.
- **`singularity/`** — `Singularity` bootstraps from `toniher/neo4j-biorelation:5.26.34` with Neo4j 5 `neo4j.conf`; `singularity/README.md` documents offline `populate.py` execution via `singularity exec`, starting the instance, and applying `indexes.cypher`.
