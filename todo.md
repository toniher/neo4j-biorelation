# TODO

Pending verification tasks, open design questions, and follow-up work for the `neo4j5` branch.

## End-to-end verification

- [ ] **Docker Compose smoke test (`human` profile)**
  Run the full container workflow and confirm HTTP responses against real imported data:
  ```bash
  docker compose build
  DATASET_PROFILE=human docker compose --profile populate run --rm populate all --skip-intact
  docker compose up -d neo4j
  docker compose exec neo4j cypher-shell -f /opt/biorelation/populate/indexes.cypher
  curl -fsS http://localhost:7474/biodb/helloworld
  curl -fsS http://localhost:7474/biodb/distance/tax/9606/10114
  curl -fsS http://localhost:7474/biodb/common/go/GO:0004180-GO:0004866
  curl -fsS http://localhost:7474/biodb/rels/go/Q96IY4/ancestor
  ```
- [ ] **`gcrp` and `full` import benchmark**
  Run `DATASET_PROFILE=gcrp` and `DATASET_PROFILE=full` (including `intact.zip`) on target hardware. Record wall-clock time, peak RAM, and `/scratch` + `/data` disk footprint, and tune `neo4j-admin database import full` memory flags (`--max-off-heap-memory`, `--read-buffer-size`) if needed.
- [ ] **XREF bulk and online loading**
  Test both paths:
  - Offline: `DATASET_PROFILE=human docker compose --profile populate run --rm populate all --skip-intact --include-xrefs --xref-sources GeneID,Ensembl,PDB`
  - Online: mount a TSV under Neo4j's import directory and run `populate.py xref-online --tsv-uri file:///...`. Verify `server.directories.import` permissions in Docker and Singularity.
- [ ] **Singularity / Apptainer build and run**
  Build `neo4j-5.26.34.sif` (either after publishing `toniher/neo4j-biorelation:5.26.34` or via `docker-daemon://`), run `populate.py all --profile human --skip-intact` via `singularity exec`, start the instance, and verify `cypher-shell -f /opt/biorelation/populate/indexes.cypher` and `/biodb/*` endpoints.
- [ ] **Permission check on mounted volumes**
  `docker-compose.yml` runs the `populate` service as `user: "7474:7474"`. Verify on fresh hosts that `./data` and `./scratch` are writable by UID/GID `7474` without manual `chown`, or document the required `mkdir`/`chown` step.

## Extension behavior to review

- [x] **Configurable database name**
  Default changed from `neo4j` to `biorelation` across `BioRelation.java`, `populate.py`, `Dockerfile`, `docker-compose.yml`, and `singularity/neo4j.conf`. `BioRelation.java` resolves the database via `?db=` query parameter, `-Dbiorelation.database`, `BIORELATION_DATABASE`, `NEO4J_DATABASE`, or `initial.dbms.default_database` (falling back to `biorelation`) and returns HTTP `404` when a database is missing.
- [ ] **MI ontology endpoints**
  `populate.py` now imports `MI` nodes and hierarchy edges from `mi.obo`, while `/biodb` only accepts `go` and `tax`. Decide whether to expose `mi` in `/distance`, `/path`, and `/common` or keep MI for direct Cypher queries.
- [ ] **GO `alt_id` and obsolete terms**
  `populate.py` parses `go-basic.obo` (acyclic `is_a`/`part_of`, skipping obsolete terms). Check whether downstream callers query deprecated GO `alt_id` accessions and need alias lookup or remapping.
- [ ] **Isoform annotation fallback in `/rels/{type}/{list}`**
  Isoform nodes (`MOL` with `id` like `P12345-2`) link to canonical proteins via `isoform_of`. Check whether `/rels/go/...` and `/rels/tax/...` should stay direct-only or fall back to the canonical `MOL` when an isoform has no direct `has_go`/`has_taxon` edges.
- [ ] **Authentication and network hardening**
  `docker-compose.yml` and `singularity/neo4j.conf` disable auth (`NEO4J_AUTH=none`, `dbms.security.auth_enabled=false`) for read-only internal use. Document a locked-down config (auth enabled, read-only role, or reverse proxy) before exposing `/biodb` on a shared network.
- [ ] **MCP server integration (`neo4j/mcp`)**
  Integrate the official [neo4j/mcp](https://github.com/neo4j/mcp) server (GPLv3, Go / `mcp/neo4j` image) against Bolt (`bolt://localhost:7687`) with `NEO4J_MCP_DATABASE=biorelation` and `NEO4J_MCP_READ_ONLY=true`. Evaluate enabling the APOC plugin (`NEO4J_PLUGINS='["apoc"]'`) required by `get-schema`, verify auth behavior with `NEO4J_AUTH=none` vs enabled auth, and decide whether to add an optional `mcp` service profile to `docker-compose.yml`.

## CI and release

- [ ] **GitHub Actions workflow**
  Add CI running `mvn -B test package` on Java 17 and 21, `python3 -m unittest discover -s populate -p 'test_*.py' -v`, and `docker build .` on pull requests and pushes to `neo4j5`.
- [ ] **Publish container image and tag release**
  Build and push `toniher/neo4j-biorelation:5.26.34` so `singularity/Singularity` resolves cleanly, tag `0.3.0`, and verify Zenodo DOI metadata if cutting a release.
